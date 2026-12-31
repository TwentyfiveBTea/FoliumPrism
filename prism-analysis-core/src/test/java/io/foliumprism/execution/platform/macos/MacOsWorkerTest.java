package io.foliumprism.execution.platform.macos;

import io.foliumprism.execution.ExecutionResources;
import io.foliumprism.execution.exception.WorkerException;
import io.foliumprism.execution.policy.ExecutionPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.io.IOException;
import java.lang.ref.Reference;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static io.foliumprism.api.task.enums.TaskCode.RESOURCE_LIMIT;
import static io.foliumprism.api.task.enums.TaskCode.UNSUPPORTED;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class MacOsWorkerTest {

    private static final long TIMEOUT = TimeUnit.SECONDS.toNanos(6);
    private static final long GRACE = TimeUnit.SECONDS.toNanos(2);
    private Process child;

    @Test
    void observesActualProcessAndRejectsUnknownOrExcessiveMemory() throws Exception {
        if ("Mac OS X".equals(System.getProperty("os.name"))) {
            assertTrue(MacOsWorker.residentBytes(ProcessHandle.current().pid()) > 0);
        }
        long limit = 1L << 30;
        MacOsWorker.checkMemory(limit - 1);
        MacOsWorker.checkMemory(limit);
        assertEquals(RESOURCE_LIMIT, assertThrows(WorkerException.class, () -> MacOsWorker.checkMemory(limit + 1)).code());
        assertEquals(UNSUPPORTED, assertThrows(WorkerException.class, () -> MacOsWorker.checkMemory(-1)).code());
    }

    @ParameterizedTest
    @ValueSource(longs = {1_073_741_823L, 1_073_741_824L, 1_073_741_825L, 0, -1, MacOsWorker.PROCESS_GONE})
    void requiresAnInBudgetSampleBeforeAuthorizingInput(long rss) throws Exception {
        AtomicBoolean sent = new AtomicBoolean();
        ExecutionResources host = new ExecutionResources(ExecutionPolicy.defaults());
        try (host) {
            if (rss > 0 && rss <= 1_073_741_824L) {
                MacOsWorker.supervise(host, () -> launch("echo"), (input, output) -> {
                    output.write(1);
                    output.flush();
                    assertEquals(1, input.read());
                }, () -> {}, TIMEOUT, GRACE, 0, pid -> rss);
                assertEquals(0, child.exitValue());
            } else {
                WorkerException failure = assertThrows(WorkerException.class, () -> MacOsWorker.supervise(host,
                        () -> launch("echo"), (input, output) -> sent.set(true), () -> {}, TIMEOUT, GRACE, 0, pid -> rss));
                assertEquals(rss <= 0 ? UNSUPPORTED : RESOURCE_LIMIT, failure.code());
                assertFalse(sent.get());
                assertFalse(child.isAlive());
            }
        }
        assertTrue(host.isTerminated());
    }

    @Test
    void refusesAWorkerThatExitedBeforeTheFirstSample() {
        AtomicBoolean sent = new AtomicBoolean();
        try (ExecutionResources host = new ExecutionResources(ExecutionPolicy.defaults())) {
            WorkerException failure = assertThrows(WorkerException.class, () -> MacOsWorker.supervise(host, () -> {
                Process process = launch("exit");
                return process.onExit().orTimeout(3, TimeUnit.SECONDS).join();
            }, (input, output) -> sent.set(true), () -> {}, TIMEOUT, GRACE, 0, pid -> fail()));
            assertEquals(0, child.exitValue());
            assertEquals(UNSUPPORTED, failure.code());
            assertFalse(sent.get());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"heap", "direct"})
    void reportsJvmAllocationLimitsAndReleasesTheProcess(String mode) {
        AtomicLong peak = new AtomicLong();
        ExecutionResources host = new ExecutionResources(ExecutionPolicy.defaults());
        try (host) {
            WorkerException failure = assertThrows(WorkerException.class, () -> MacOsWorker.supervise(host,
                    () -> launch(mode), (input, output) -> {
                        output.write(1);
                        output.flush();
                        input.readAllBytes();
                        // 模拟退出时收到不完整的协议尾帧
                        throw new IOException();
                    }, () -> {}, TIMEOUT, GRACE, 1024, pid -> {
                        long sample = "Mac OS X".equals(System.getProperty("os.name")) ? MacOsWorker.residentBytes(pid) : 1;
                        peak.accumulateAndGet(sample, Math::max);
                        return sample;
                    }));
            assertTrue(peak.get() > 0);
            assertEquals(3, child.exitValue());
            assertEquals(RESOURCE_LIMIT, failure.code());
        }
        assertTrue(host.isTerminated());
    }

    @ParameterizedTest
    @ValueSource(strings = {"unavailable", "missing", "unconfirmedExit", "exception", "excess", "afterExchange"})
    void terminatesOnFirstFailedObservationAndReleasesTheHost(String mode) throws Exception {
        AtomicReference<Thread> channel = new AtomicReference<>();
        AtomicBoolean sent = new AtomicBoolean();
        ExecutionResources host = new ExecutionResources(ExecutionPolicy.defaults());
        try (host) {
            WorkerException failure = assertThrows(WorkerException.class, () -> MacOsWorker.supervise(host,
                    () -> launch("wait"), (input, output) -> {
                        channel.set(Thread.currentThread());
                        output.write(1);
                        output.flush();
                        assertEquals(1, input.read());
                        sent.set(true);
                        if (!"afterExchange".equals(mode)) {
                            input.read();
                        }
                    }, () -> {}, TIMEOUT, GRACE, 0, pid -> {
                        if ("unavailable".equals(mode)) {
                            throw new UnsatisfiedLinkError("SYNTHETIC_PRIVATE");
                        }
                        if (!sent.get() || "afterExchange".equals(mode) && channel.get().isAlive()) {
                            return 1;
                        }
                        return switch (mode) {
                            case "missing" -> -1;
                            case "unconfirmedExit" -> MacOsWorker.PROCESS_GONE;
                            case "exception" -> throw new IllegalStateException("SYNTHETIC_PRIVATE");
                            default -> 1_073_741_825L;
                        };
                    }));
            boolean over = "excess".equals(mode) || "afterExchange".equals(mode);
            assertEquals(over ? RESOURCE_LIMIT : UNSUPPORTED, failure.code());
            assertNull(failure.getCause());
            assertFalse(child.isAlive());
            assertEquals(!"unavailable".equals(mode), sent.get());
            if (channel.get() != null) {
                assertFalse(channel.get().isAlive());
            }
            MacOsWorker.supervise(host, () -> launch("echo"), (input, output) -> {}, () -> {},
                    TIMEOUT, GRACE, 0, pid -> 1L);
            assertEquals(0, child.exitValue());
        }
        assertTrue(host.isTerminated());
    }

    @Test
    void acceptsConfirmedNormalExitWhenTheLastProcessLookupFindsNoProcess() throws Exception {
        CompletableFuture<Void> sampling = new CompletableFuture<>();
        AtomicBoolean sampled = new AtomicBoolean();
        try (ExecutionResources host = new ExecutionResources(ExecutionPolicy.defaults())) {
            MacOsWorker.supervise(host, () -> launch("echo"), (input, output) -> {
                sampling.orTimeout(3, TimeUnit.SECONDS).join();
                output.write(1);
                output.flush();
                assertEquals(1, input.read());
                assertEquals(-1, input.read());
            }, () -> {}, TIMEOUT, GRACE, 0, pid -> {
                if (!sampled.getAndSet(true)) {
                    return 1;
                }
                sampling.complete(null);
                child.onExit().orTimeout(3, TimeUnit.SECONDS).join();
                return "Mac OS X".equals(System.getProperty("os.name"))
                        ? MacOsWorker.residentBytes(pid) : MacOsWorker.PROCESS_GONE;
            });
            assertEquals(0, child.exitValue());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"echo", "heap", "direct"})
    void reconcilesTheLastSampleAndAConcurrentExit(String mode) {
        AtomicBoolean running = new AtomicBoolean();
        CompletableFuture<Void> sampled = new CompletableFuture<>();
        try (ExecutionResources host = new ExecutionResources(ExecutionPolicy.defaults())) {
            WorkerException failure = assertThrows(WorkerException.class, () -> MacOsWorker.supervise(host,
                    () -> launch(mode), (input, output) -> {
                        running.set(true);
                        sampled.orTimeout(3, TimeUnit.SECONDS).join();
                        output.write(1);
                        output.flush();
                        input.readAllBytes();
                    }, () -> {}, TIMEOUT, GRACE, 1024, pid -> {
                        if (!running.get()) {
                            return 1;
                        }
                        sampled.complete(null);
                        child.onExit().orTimeout(3, TimeUnit.SECONDS).join();
                        // 进程退出与采样交叠时，最后一次内存查询可能已丢失常驻集
                        return switch (mode) {
                            case "echo" -> 1_073_741_825L;
                            case "direct" -> 0L;
                            default -> 1L;
                        };
                    }));
            assertEquals("echo".equals(mode) ? 0 : 3, child.exitValue());
            assertEquals(RESOURCE_LIMIT, failure.code());
        }
    }

    private Process launch(String mode) throws IOException {
        String executable = File.separatorChar == '\\' ? "java.exe" : "java";
        ProcessBuilder builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", executable).toString(),
                "-Xmx32m", "-XX:MaxDirectMemorySize=8m", "-XX:+ExitOnOutOfMemoryError", "-XX:-UsePerfData",
                "-cp", Path.of("target/test-classes").toAbsolutePath().toString(),
                Fixture.class.getName(), mode);
        builder.environment().clear();
        child = builder.start();
        return child;
    }

    static final class Fixture {

        private static final int MIB = 1024 * 1024;

        public static void main(String[] args) throws Exception {
            if ("exit".equals(args[0])) {
                return;
            }
            int message = System.in.read();
            if ("heap".equals(args[0])) {
                byte[] retained = new byte[16 * MIB];
                byte[] extra = new byte[20 * MIB];
                System.out.write(extra[0]);
                Reference.reachabilityFence(retained);
            }
            if ("direct".equals(args[0])) {
                ByteBuffer retained = ByteBuffer.allocateDirect(6 * MIB);
                try {
                    ByteBuffer.allocateDirect(4 * MIB);
                } catch (OutOfMemoryError refused) {
                    System.exit(3);
                }
                Reference.reachabilityFence(retained);
            }
            System.out.write(message);
            System.out.flush();
            if ("wait".equals(args[0])) {
                Thread.sleep(10_000);
            }
        }
    }
}
