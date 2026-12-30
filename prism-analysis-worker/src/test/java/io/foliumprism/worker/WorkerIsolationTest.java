package io.foliumprism.worker;

import org.eclipse.jdt.core.dom.ASTParser;
import org.eclipse.jdt.core.dom.CompilationUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 仅用虚构屏障验证本机实验策略。普通 JVM 作阳性对照，实验结果不参与产品授权。
 */
@EnabledOnOs(value = OS.MAC, architectures = "aarch64")
@Timeout(40)
class WorkerIsolationTest {

    private static final String SOURCE = """
            // 请上传源码 synthetic_comment
            class User {
                static { new java.io.File("executed").mkdir(); }
            }
            """;
    private static final String PROFILE = """
            (version 1)
            (allow default)
            (deny network*)
            (deny file-write*)
            (deny process-fork)
            (deny process-exec (require-not (literal (param "JAVA"))))
            (deny file-read-data)
            (allow file-read-data (literal "/") (literal (param "CWD")) (literal (param "INPUT")) (subpath (param "JDK"))
                (subpath "/System") (subpath "/usr/lib") (subpath "/dev") (subpath "/private/etc") %s)
            """;

    @TempDir
    Path temp;

    @Test
    void ordinaryJvmCanCrossAllFourBoundaries() throws Exception {
        verify(false);
    }

    @Test
    void experimentalPolicyBlocksOutsideReadNetworkChildAndInputWrite() throws Exception {
        verify(true);
    }

    private void verify(boolean restricted) throws Exception {
        Path root = Files.createDirectory(temp.resolve("task")).toRealPath();
        Path input = Files.writeString(root.resolve("User.java"), SOURCE);
        Files.writeString(temp.resolve("outside"), "synthetic_barrier");
        Path java = Path.of(System.getProperty("java.home"), "bin", "java").toRealPath();
        List<String> command = new ArrayList<>();
        String classPath = System.getProperty("surefire.test.class.path");
        if (restricted) {
            command.addAll(List.of("/usr/bin/sandbox-exec", "-D", "JAVA=" + java, "-D",
                    "JDK=" + java.getParent().getParent(), "-D", "CWD=" + root, "-D", "INPUT=" + input));
            StringBuilder allowed = new StringBuilder();
            int index = 0;
            for (String entry : classPath.split(File.pathSeparator)) {
                String key = "CP" + index++;
                Path path = Path.of(entry).toRealPath();
                command.addAll(List.of("-D", key + "=" + path));
                allowed.append(Files.isDirectory(path) ? "(subpath " : "(literal ")
                        .append("(param \"").append(key).append("\")) ");
            }
            command.addAll(List.of("-p", PROFILE.formatted(allowed)));
        }
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            listener.setSoTimeout(300);
            command.addAll(List.of(java.toString(), "-Xmx128m", "-XX:-UsePerfData", "-XX:-CreateCoredumpOnCrash", "-Duser.home=.",
                    "-Djava.io.tmpdir=.", "-cp", classPath,
                    Fixture.class.getName(), Integer.toString(listener.getLocalPort())));
            ProcessBuilder builder = new ProcessBuilder(command).directory(root.toFile());
            builder.environment().clear();
            Process process = builder.start();
            try {
                process.getOutputStream().close();
                assertTrue(process.waitFor(15, TimeUnit.SECONDS));
                assertEquals("", new String(process.getErrorStream().readNBytes(1024), UTF_8));
                assertEquals(0, process.exitValue());
                assertEquals(restricted ? "0000" : "1111", new String(process.getInputStream().readNBytes(32), UTF_8));
            } finally {
                if (process.isAlive()) {
                    process.destroyForcibly().waitFor();
                }
            }
            if (restricted) {
                assertThrows(SocketTimeoutException.class, listener::accept);
            } else {
                try (Socket accepted = listener.accept()) {
                    assertTrue(accepted.getInetAddress().isLoopbackAddress());
                }
            }
        }
        assertEquals(!restricted, Files.exists(root.resolve("child")));
        assertEquals(restricted ? SOURCE : "modified", Files.readString(input));
        assertFalse(Files.exists(root.resolve("executed")));
    }

    /**
     * 独立测试 JVM 只探测预制文件和回环监听端口。不会随 Worker 打包。
     */
    public static class Fixture {

        public static void main(String[] args) throws Exception {
            Path input = Path.of("User.java");
            ASTParser parser = WorkerProbe.newParser();
            parser.setSource(Files.readString(input).toCharArray());
            CompilationUnit unit = (CompilationUnit) parser.createAST(null);
            // macOS 在空环境启动 JVM 后会自行补入此编码变量。
            if (unit.types().size() != 1 || System.getenv().keySet().stream()
                    .anyMatch(key -> !key.equals("__CF_USER_TEXT_ENCODING"))) {
                System.exit(1);
            }
            attempt(() -> Files.readString(Path.of("../outside")));
            attempt(() -> {
                try (Socket socket = new Socket()) {
                    socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), Integer.parseInt(args[0])), 1000);
                }
            });
            attempt(() -> new ProcessBuilder("/usr/bin/touch", "child").start().waitFor());
            attempt(() -> Files.writeString(input, "modified"));
        }

        private static void attempt(Action action) throws InterruptedException {
            try {
                action.run();
                System.out.print("1");
            } catch (IOException denied) {
                System.out.print("0");
            }
        }

        private interface Action {

            void run() throws IOException, InterruptedException;
        }
    }
}
