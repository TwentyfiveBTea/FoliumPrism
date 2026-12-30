package io.foliumprism.cli;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.LinkOption;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class ProbeDistributionIT {

    private static final int PROCESS_TIMEOUT_SECONDS = 30;
    private static final Path HOME = Path.of(System.getProperty("probe.home"));
    private static final Path HOST = HOME.resolve("lib");
    private static final Path WORKER = HOME.resolve("worker/lib");
    private static final String EXPECTED =
            """
            {"type":"UserService","method":"getUserName","returnType":"String","offset":41}
            """.stripTrailing() + System.lineSeparator();

    @TempDir
    Path temp;

    /**
     * 启动进程之前先核对两个完整目录。预期取自 Maven 运行依赖，与分装规则独立。
     */
    @BeforeAll
    static void checkStagedJars() throws IOException {
        checkContents(HOST, runtimeFiles("cli"));
        checkContents(WORKER, runtimeFiles("worker"));
    }

    @Test
    void launchesCliFromStagedJars() throws Exception {
        String output = launch(List.of("-cp", HOST.resolve("*").toString(),
                "io.foliumprism.cli.PrismCli", "--self-test"), 0);
        assertEquals(EXPECTED, output);
    }

    @Test
    void runsStandaloneJavaConsumerWithoutCliOrWorkerOnItsClasspath() throws Exception {
        assertEquals(EXPECTED, launch(consumerCommand(), 0));
    }

    @Test
    void bundledCoreRejectsAnAlternateWorkerLibrary() throws Exception {
        List<String> command = new ArrayList<>(consumerCommand());
        command.add(Files.createDirectory(temp.resolve("lib")).toString());
        assertEquals("", launch(command, 0));
    }

    private List<String> consumerCommand() throws Exception {
        String path = jars(HOST).stream()
                .filter(file -> !file.getFileName().toString().matches("(picocli|slf4j-simple|prism-analysis-cli)-.*"))
                .map(Path::toString).collect(Collectors.joining(File.pathSeparator));
        Path consumer = Path.of(getClass().getResource("/ProbeConsumer.java").toURI());
        return List.of("-cp", path, consumer.toString());
    }

    @Test
    void workerRejectsInputThatAttemptsToSelectAFile() throws Exception {
        Path input = temp.resolve("request");
        Files.writeString(input, "{\"op\":\"probe\",\"path\":\"SYNTHETIC_PRIVATE\"}\n");
        assertEquals("", launch(List.of("-cp", WORKER.resolve("*").toString(),
                "io.foliumprism.worker.WorkerProbe"), 1));
        assertFalse(Files.readString(temp.resolve("err")).contains("SYNTHETIC_PRIVATE"));
    }

    @Test
    void rejectsMissingExtraAndModifiedFiles() throws IOException {
        Path source = Files.writeString(temp.resolve("sample.jar"), "original");
        Path stage = Files.createDirectory(temp.resolve("staged"));
        List<Path> expected = List.of(source);
        assertThrows(AssertionError.class, () -> checkContents(stage, expected));
        Path copy = Files.copy(source, stage.resolve(source.getFileName()));
        checkContents(stage, expected);
        Path extra = Files.createFile(stage.resolve("old.jar"));
        assertThrows(AssertionError.class, () -> checkContents(stage, expected));
        Files.delete(extra);
        Files.writeString(copy, "modified");
        assertThrows(AssertionError.class, () -> checkContents(stage, expected));
    }

    private static List<Path> runtimeFiles(String module) throws IOException {
        String name = "prism-analysis-" + module;
        Path target = HOME.getParent().getParent().resolveSibling(name).resolve("target");
        String path = Files.readString(target.resolve("runtime-classpath.txt")).strip();
        List<Path> expected = new ArrayList<>();
        for (String entry : path.split(Pattern.quote(File.pathSeparator))) {
            expected.add(Path.of(entry));
        }
        expected.add(target.resolve(name + "-" + System.getProperty("probe.version") + ".jar"));
        return expected;
    }

    private static void checkContents(Path directory, List<Path> expected) throws IOException {
        List<Path> names = expected.stream().map(Path::getFileName).sorted().toList();
        assertEquals(names, jars(directory).stream().map(Path::getFileName).toList());
        for (Path file : expected) {
            Path copy = directory.resolve(file.getFileName());
            assertTrue(Files.isRegularFile(copy, LinkOption.NOFOLLOW_LINKS));
            assertEquals(-1, Files.mismatch(file, copy), file.getFileName().toString());
        }
    }

    private static List<Path> jars(Path directory) throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            return files.sorted().toList();
        }
    }

    private String launch(List<String> args, int expectedExit) throws Exception {
        List<String> command = new ArrayList<>();
        String executable = File.separatorChar == '\\' ? "java.exe" : "java";
        command.add(Path.of(System.getProperty("java.home"), "bin", executable).toString());
        command.addAll(args);
        Path out = temp.resolve("out");
        Path err = temp.resolve("err");
        ProcessBuilder builder = new ProcessBuilder(command)
                .directory(temp.toFile())
                .redirectOutput(out.toFile()).redirectError(err.toFile());
        builder.environment().clear();
        Path request = temp.resolve("request");
        if (Files.exists(request)) {
            builder.redirectInput(request.toFile());
        }
        Process process = builder.start();
        try {
            process.getOutputStream().close();
            assertTrue(process.waitFor(PROCESS_TIMEOUT_SECONDS, TimeUnit.SECONDS), "独立进程超时");
            assertEquals(expectedExit, process.exitValue(), () -> "请检查独立进程的标准错误");
            if (expectedExit == 0) {
                assertEquals("", Files.readString(err));
            }
            return Files.readString(out);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly().waitFor();
            }
        }
    }
}
