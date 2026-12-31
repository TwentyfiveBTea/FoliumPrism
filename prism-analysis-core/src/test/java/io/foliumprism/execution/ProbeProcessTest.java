package io.foliumprism.execution;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class ProbeProcessTest {

    private static final Duration FIXTURE_TIMEOUT = Duration.ofSeconds(8);
    private static final String RESPONSE =
            """
            {"type":"UserService","method":"getUserName","returnType":"String","offset":41}""";

    @TempDir
    Path temp;

    @Test
    void neverTreatsStandardErrorAsProtocolData() throws Exception {
        String result = run("valid", FIXTURE_TIMEOUT);
        assertEquals(RESPONSE, result);
        assertReaped();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void interruptClosesPipesAndReportsAnySurvivingProcess(boolean ignoresKill) throws Exception {
        BlockedProcess child = new BlockedProcess(ignoresKill);
        try (PipedOutputStream writer = new PipedOutputStream(child.response)) {
            writer.write('{');
            FutureTask<String> exchange = new FutureTask<>(() -> {
                child.context.set("SYNTHETIC_PRIVATE");
                return ProbeProcess.communicate(child, FIXTURE_TIMEOUT);
            });
            Thread caller = Thread.ofPlatform().start(exchange);
            assertTrue(child.reading.await(5, TimeUnit.SECONDS));
            caller.interrupt();
            ExecutionException failure = assertThrows(ExecutionException.class, () -> exchange.get(5, TimeUnit.SECONDS));
            assertInstanceOf(InterruptedException.class, failure.getCause());
            assertEquals(ignoresKill, child.isAlive());
            Throwable[] cleanup = failure.getCause().getSuppressed();
            assertEquals(ignoresKill ? 1 : 0, cleanup.length);
            if (ignoresKill) {
                assertInstanceOf(IOException.class, cleanup[0]);
                assertEquals("工作进程自检回收超时", cleanup[0].getMessage());
            }
            assertFalse(child.reader.isAlive());
            assertTrue(child.reader.isVirtual());
            assertTrue(child.reader.getName().startsWith("prism-probe-io-"));
            assertNull(child.inherited);
            assertThrows(IOException.class, () -> child.request.write(0));
            assertThrows(IOException.class, child.error::read);
        } finally {
            child.exited.countDown();
        }
        assertThrows(IOException.class, child.response::read);
    }

    /**
     * 进程退出后仍有写端持有管道，仅读取线程中断才能及时结束等待
     */
    private static final class BlockedProcess extends Process {

        final InheritableThreadLocal<String> context = new InheritableThreadLocal<>();
        final CountDownLatch reading = new CountDownLatch(1);
        final CountDownLatch exited = new CountDownLatch(1);
        final OutputStream request = OutputStream.nullOutputStream();
        final PipedInputStream response = new PipedInputStream() {

            @Override
            public int read() throws IOException {
                reading.countDown();
                return super.read();
            }
        };
        final InputStream error = InputStream.nullInputStream();
        final boolean ignoresKill;
        Thread reader;
        String inherited;

        BlockedProcess(boolean ignoresKill) {
            this.ignoresKill = ignoresKill;
        }

        @Override
        public OutputStream getOutputStream() {
            return request;
        }

        @Override
        public InputStream getInputStream() {
            reader = Thread.currentThread();
            inherited = context.get();
            return response;
        }

        @Override
        public InputStream getErrorStream() {
            return error;
        }

        @Override
        public int waitFor() throws InterruptedException {
            exited.await();
            return 0;
        }

        @Override
        public int exitValue() {
            if (exited.getCount() != 0) {
                throw new IllegalThreadStateException();
            }
            return 0;
        }

        @Override
        public void destroy() {
            if (!ignoresKill) {
                exited.countDown();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"exit", "crlf", "garbage", "extra", "partial", "huge", "duplicate", "wrong", "trailing"})
    void failedOrMalformedResponseIsNotAResult(String mode) throws IOException {
        IOException failure = assertThrows(IOException.class, () -> run(mode, FIXTURE_TIMEOUT));
        assertEquals("工作进程自检失败", failure.getMessage());
        assertFalse(failure.getMessage().contains("SYNTHETIC_PRIVATE"));
        assertReaped();
    }

    @Test
    void missingExecutableFailsClosed() {
        List<String> command = List.of(temp.resolve("missing-java").toString());
        assertThrows(IOException.class, () -> ProbeProcess.exchange(command, Duration.ofSeconds(5)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"hang", "closed-output"})
    void timeoutReapsTheWorkerBeforeReturning(String mode) throws IOException {
        IOException failure = assertThrows(IOException.class, () -> run(mode, Duration.ofSeconds(2)));
        assertInstanceOf(TimeoutException.class, failure.getCause());
        assertReaped();
    }

    private void assertReaped() throws IOException {
        long pid = Long.parseLong(Files.readString(temp.resolve("pid")));
        assertTrue(ProcessHandle.of(pid).isEmpty());
        assertFalse(Files.exists(Path.of(Files.readString(temp.resolve("scratch")))));
    }

    @Test
    void cleanupPreservesTheFailureAndDoesNotFollowLinks() throws Exception {
        IOException failure = assertThrows(IOException.class, () -> run("leftovers", FIXTURE_TIMEOUT));
        Path scratch = Path.of(Files.readString(temp.resolve("scratch")));
        try {
            assertFalse(Files.exists(scratch));
            assertTrue(Files.isRegularFile(temp.resolve("pid")));
            assertEquals("工作进程自检失败", failure.getMessage());
        } finally {
            Files.deleteIfExists(scratch.resolve("nested/link"));
            Files.deleteIfExists(scratch.resolve("nested"));
            Files.deleteIfExists(scratch);
        }
    }

    private String run(String mode, Duration limit) throws Exception {
        String classes = Path.of(getClass().getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        List<String> command = List.of(ProbeProcess.javaExecutable().toString(),
                "-cp", classes, Fixture.class.getName(), mode, temp.resolve("pid").toString());
        return ProbeProcess.exchange(command, limit);
    }

    /**
     * 独立 JVM 故障样例。正向的 JDT 调用另由真实分装目录验收
     */
    public static class Fixture {

        public static void main(String[] args) throws Exception {
            String request = new String(System.in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            if (!"{\"op\":\"probe\"}\n".equals(request)
                    || System.getenv("HOME") != null || System.getenv("FOLIUM_TEST_TOKEN") != null) {
                System.exit(2);
            }
            Path marker = Path.of(args[1]);
            Files.writeString(marker, Long.toString(ProcessHandle.current().pid()));
            Files.writeString(marker.resolveSibling("scratch"), Path.of("").toAbsolutePath().toString());
            System.err.println("SYNTHETIC_PRIVATE");
            // Worker 协议固定使用 LF，不能让宿主的行分隔符改变测试帧
            String row = RESPONSE;
            switch (args[0]) {
                case "valid" -> System.out.print(row + "\n");
                case "exit" -> {
                    System.out.print(row + "\n");
                    System.exit(3);
                }
                case "crlf" -> System.out.print(row + "\r\n");
                case "garbage" -> System.out.print("SYNTHETIC_PRIVATE\n");
                case "partial" -> System.out.print(row);
                case "huge" -> System.out.println("x".repeat(100_000));
                case "extra" -> System.out.print(row + "\n" + row + "\n");
                case "duplicate" -> System.out.print(row.replace("41", "41,\"offset\":41") + "\n");
                case "wrong" -> System.out.print(row.replace("41", "0") + "\n");
                case "trailing" -> System.out.print(row + " {}\n");
                case "leftovers" -> {
                    Files.createDirectory(Path.of("nested"));
                    Files.createSymbolicLink(Path.of("nested/link"), marker);
                    System.exit(4);
                }
                case "hang", "closed-output" -> {
                    if ("closed-output".equals(args[0])) {
                        System.out.print(row + "\n");
                        System.out.close();
                    }
                    new CountDownLatch(1).await(60, TimeUnit.SECONDS);
                }
                default -> throw new AssertionError();
            }
        }
    }

    @Test
    void refusesAnUntrustedClasspathBeforeStartingTheWorker() throws IOException {
        Path library = Files.createDirectory(temp.resolve("lib"));
        IOException failure = assertThrows(IOException.class, () -> ProbeProcess.verify(library));
        assertEquals("仅允许随包工作进程", failure.getMessage());
    }

    @Test
    void executablePathsNeverSurviveInLaunchErrors() {
        String command = temp.resolve("SYNTHETIC_PRIVATE").toString();
        IOException failure = assertThrows(IOException.class,
                () -> ProbeProcess.exchange(List.of(command), FIXTURE_TIMEOUT));
        assertFalse(failure.toString().contains("SYNTHETIC_PRIVATE"));
        assertNull(failure.getCause());
    }
}
