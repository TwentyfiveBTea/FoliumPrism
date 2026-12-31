package io.foliumprism.execution;

import io.foliumprism.execution.enums.WorkerInput;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

import static io.foliumprism.api.task.enums.ResourceLimit.CLEANUP_MILLIS;
import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 只对可信构建目录执行一次固定自检。独立类路径和空环境不能替代操作系统沙箱
 */
public final class ProbeProcess {

    private static final int MAX_RESPONSE_BYTES = 1024;
    private static final int MAX_WORKER_HEAP_MIB = 128;
    private static final Duration WORKER_TIMEOUT = Duration.ofSeconds(15);
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();
    private static final String EXPECTED =
            """
            {"type":"UserService","method":"getUserName","returnType":"String","offset":41}""";

    private ProbeProcess() {}

    /**
     * 自检只允许 Core 所在受信分装目录的配套库，不接受工作区指定的类路径
     */
    public static String verify() throws IOException, InterruptedException {
        return launch(bundledLibrary());
    }

    private static Path bundledLibrary() throws IOException {
        try {
            Path jar = Path.of(ProbeProcess.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (!Files.isRegularFile(jar, LinkOption.NOFOLLOW_LINKS) || !jar.getParent().endsWith("lib")
                    || jar.toString().contains(File.pathSeparator)) {
                throw new IOException("仅允许随包工作进程");
            }
            return jar.getParent().resolveSibling("worker").resolve("lib");
        } catch (URISyntaxException e) {
            throw new IOException("无法定位自检目录");
        }
    }

    /**
     * 用宿主自身的 JDK 启动受信构建产物，禁止继承宿主类路径
     *
     * @param library 同一构建目录中的工作进程库目录
     * @return 通过检验的单行数据
     * @throws IOException 工作进程或返回数据异常
     * @throws InterruptedException 等待被中断
     */
    public static String verify(Path library) throws IOException, InterruptedException {
        Path trusted = bundledLibrary();
        if (!trusted.equals(library)) {
            throw new IOException("仅允许随包工作进程");
        }
        return launch(trusted);
    }

    static Path javaExecutable() {
        String executable = File.separatorChar == '\\' ? "java.exe" : "java";
        return Path.of(System.getProperty("java.home"), "bin", executable);
    }

    private static String launch(Path trusted) throws IOException, InterruptedException {
        if (!WorkerInput.BUILT_IN_SAMPLE.isSupported() || Files.isSymbolicLink(trusted.getParent())
                || !Files.isDirectory(trusted, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("缺少工作进程依赖");
        }
        return exchange(List.of(javaExecutable().toString(),
                "-Xmx" + MAX_WORKER_HEAP_MIB + "m", "-XX:-UsePerfData", "-Duser.home=.", "-Djava.io.tmpdir=.",
                "-cp", trusted.resolve("*").toString(),
                "io.foliumprism.worker.WorkerProbe"), WORKER_TIMEOUT);
    }

    /**
     * 输出有上限，错误流与协议分离。读取和进程退出共享同一个超时预算，
     * 即使子进程不关闭管道或提前关闭输出也能结束等待
     */
    static String exchange(List<String> command, Duration timeout) throws IOException, InterruptedException {
        try (Scratch scratch = Scratch.create()) {
            ProcessBuilder builder = new ProcessBuilder(command)
                    .directory(scratch.directory().toFile())
                    .redirectError(ProcessBuilder.Redirect.DISCARD);
            builder.environment().clear();
            Process child;
            try {
                child = builder.start();
            } catch (IOException e) {
                throw new IOException("无法启动工作进程");
            }
            return communicate(child, timeout);
        }
    }

    /**
     * 接管已启动的进程，通信失败时只向宿主返回脱敏后的错误
     */
    static String communicate(Process child, Duration timeout) throws IOException, InterruptedException {
        try (Communication communication = new Communication(child)) {
            return communication.awaitResponse(timeout);
        }
    }

    /**
     * 请求中断并强制结束仍在运行的进程，以解除管道读取阻塞
     * 结果就绪时线程可能尚未退出，进程和通信线程共享同一回收宽限
     */
    private static final class Communication implements AutoCloseable {

        private final Process child;
        private Thread thread;

        private Communication(Process child) {
            this.child = child;
        }

        private String awaitResponse(Duration timeout) throws IOException, InterruptedException {
            FutureTask<String> work = new FutureTask<>(() -> receive(child));
            thread = ExecutionResources.communicationThread(work);
            thread.start();
            try {
                return work.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
            } catch (TimeoutException e) {
                throw new IOException("工作进程自检超时", e);
            } catch (ExecutionException e) {
                throw new IOException("工作进程自检失败");
            }
        }

        @Override
        public void close() throws IOException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CLEANUP_MILLIS.maximum());
            if (thread != null) {
                thread.interrupt();
            }
            if (child.isAlive()) {
                child.destroyForcibly();
            }
            boolean interrupted = false;
            try {
                while (child.isAlive() || (thread != null && thread.isAlive())) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) {
                        throw new IOException("工作进程自检回收超时");
                    }
                    try {
                        if (child.isAlive()) {
                            child.waitFor(remaining, TimeUnit.NANOSECONDS);
                        } else if (thread != null) {
                            thread.join(Duration.ofNanos(remaining));
                        }
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    /**
     * 只清理本次创建的目录。默认不跟随符号链接，清理失败也保留原始异常
     */
    private record Scratch(Path directory) implements AutoCloseable {

        static Scratch create() throws IOException {
            try {
                return new Scratch(Files.createTempDirectory("folium-probe-"));
            } catch (IOException e) {
                throw new IOException("无法创建自检目录");
            }
        }

        @Override
        public void close() throws IOException {
            try (Stream<Path> entries = Files.walk(directory)) {
                for (Path entry : entries.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(entry);
                }
            } catch (IOException | UncheckedIOException e) {
                throw new IOException("无法清理自检目录");
            }
        }
    }

    /**
     * 读写和等待进程退出都在受同一时限约束的通信线程内执行
     */
    private static String receive(Process child) throws IOException, InterruptedException {
        byte[] bytes;
        InputStream errors = child.getErrorStream();
        try (errors; InputStream response = child.getInputStream()) {
            try (OutputStream request = child.getOutputStream()) {
                request.write("{\"op\":\"probe\"}\n".getBytes(UTF_8));
            }
            bytes = response.readNBytes(MAX_RESPONSE_BYTES + 1);
        }
        if (bytes.length > MAX_RESPONSE_BYTES || child.waitFor() != 0) {
            throw new IOException("工作进程输出超限或异常退出");
        }
        String row = new String(bytes, UTF_8);
        if (!row.endsWith("\n") || row.indexOf('\n') != row.length() - 1 || row.contains("\r")) {
            throw new IOException("需要完整的单行响应");
        }
        try {
            JsonNode result = JSON.readTree(row);
            if (!JSON.readTree(EXPECTED).equals(result)) {
                throw new IOException("样例结果不匹配");
            }
            return JSON.writeValueAsString(result);
        } catch (JacksonException e) {
            // 解析器的异常消息可能包含原始输入，不向宿主传播该内容
            throw new IOException("工作进程响应格式错误");
        }
    }
}
