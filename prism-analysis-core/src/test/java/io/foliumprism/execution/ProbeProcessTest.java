package io.foliumprism.execution;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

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
    }

    @ParameterizedTest
    @ValueSource(strings = {"exit", "garbage", "extra", "partial", "huge", "duplicate", "wrong", "trailing"})
    void failedOrMalformedResponseIsNotAResult(String mode) {
        IOException failure = assertThrows(IOException.class, () -> run(mode, FIXTURE_TIMEOUT));
        assertFalse(failure.getMessage().contains("SYNTHETIC_PRIVATE"));
    }

    @Test
    void missingExecutableFailsClosed() {
        List<String> command = List.of(temp.resolve("missing-java").toString());
        assertThrows(IOException.class, () -> ProbeProcess.exchange(command, Duration.ofSeconds(5)));
    }

    @Test
    void timeoutReapsTheWorkerBeforeReturning() throws IOException {
        assertThrows(IOException.class, () -> run("hang", Duration.ofSeconds(2)));
        long pid = Long.parseLong(Files.readString(temp.resolve("pid")));
        assertTrue(ProcessHandle.of(pid).isEmpty());
    }

    @Test
    void cleanupPreservesTheFailureAndDoesNotFollowLinks() throws Exception {
        IOException failure = assertThrows(IOException.class, () -> run("leftovers", FIXTURE_TIMEOUT));
        Path scratch = Path.of(Files.readString(temp.resolve("pid")));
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
        List<String> command = List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", classes, Fixture.class.getName(), mode, temp.resolve("pid").toString());
        return ProbeProcess.exchange(command, limit);
    }

    /**
     * 独立 JVM 故障样例。正向的 JDT 调用另由真实分装目录验收。
     */
    public static class Fixture {

        public static void main(String[] args) throws Exception {
            String request = new String(System.in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            if (!"{\"op\":\"probe\"}\n".equals(request) || System.getenv("HOME") != null) {
                System.exit(2);
            }
            System.err.println("SYNTHETIC_PRIVATE");
            String row = RESPONSE;
            switch (args[0]) {
                case "valid" -> System.out.println(row);
                case "exit" -> {
                    System.out.println(row);
                    System.exit(3);
                }
                case "garbage" -> System.out.println("SYNTHETIC_PRIVATE");
                case "partial" -> System.out.print(row);
                case "huge" -> System.out.println("x".repeat(100_000));
                case "extra" -> System.out.println(row + "\n" + row);
                case "duplicate" -> System.out.println(row.replace("41", "41,\"offset\":41"));
                case "wrong" -> System.out.println(row.replace("41", "0"));
                case "trailing" -> System.out.println(row + " {}");
                case "leftovers" -> {
                    Files.writeString(Path.of(args[1]), Path.of("").toAbsolutePath().toString());
                    Files.createDirectory(Path.of("nested"));
                    Files.createSymbolicLink(Path.of("nested/link"), Path.of(args[1]));
                    System.exit(4);
                }
                case "hang" -> {
                    Files.writeString(Path.of(args[1]), Long.toString(ProcessHandle.current().pid()));
                    Thread.sleep(60_000);
                }
                default -> throw new AssertionError();
            }
        }
    }
}
