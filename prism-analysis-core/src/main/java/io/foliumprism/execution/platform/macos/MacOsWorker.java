package io.foliumprism.execution.platform.macos;

import com.sun.jna.Native;
import com.sun.jna.platform.mac.SystemB;
import com.sun.jna.platform.mac.SystemB.ProcTaskInfo;
import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.application.task.exception.TaskException;
import io.foliumprism.execution.ExecutionResources;
import io.foliumprism.execution.WorkerProcess;
import io.foliumprism.execution.exception.WorkerException;
import io.foliumprism.execution.protocol.WorkerProtocol;
import io.foliumprism.execution.protocol.WorkerProtocol.Delivery;
import io.foliumprism.execution.protocol.WorkerProtocol.Module;
import io.foliumprism.workspace.input.FileFingerprint;

import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.LongPredicate;
import java.util.function.LongUnaryOperator;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static io.foliumprism.api.task.enums.ResourceLimit.CLEANUP_MILLIS;
import static io.foliumprism.api.task.enums.TaskCode.RESOURCE_LIMIT;
import static io.foliumprism.api.task.enums.TaskCode.UNSUPPORTED;

/**
 * 只启动与 Core 一同分发的固定签名应用。宿主核验包、运行中进程和资源用量，
 * 启动器核实沙盒并设置进程限额，任一步失败都不能改用本机 java 命令
 */
public final class MacOsWorker {

    public static final String POLICY = "macos-app-sandbox-v3";
    private static final String DIGEST_ENTRY = "META-INF/foliumprism/worker-macos-v3.cdhash";
    private static final long MAX_RESIDENT_BYTES = 1024L * 1024 * 1024;

    /**
     * 内核找不到指定进程。只用于区分退出交叠和一般查询失败
     *
     * @see <a href="https://github.com/apple-oss-distributions/xnu/blob/main/bsd/sys/errno.h">
     *     Apple sys/errno.h — ESRCH</a>
     */
    private static final int ESRCH = 3;

    /**
     * 仅表示系统查询时进程已不存在，不能当作成功的内存样本
     */
    static final long PROCESS_GONE = -2;

    private static final long EXIT_CONFIRM_MILLIS = 20;

    /**
     * 本策略配套的 HotSpot 在堆耗尽时退出，Worker 也以相同状态报告直接内存分配被拒
     */
    private static final int MEMORY_LIMIT_EXIT = 3;

    private volatile Process child;

    private MacOsWorker() {}

    /**
     * 静态签名检查计入启动时限。动态核验在发送第一帧之前，宿主监督在另一个线程运行
     */
    public static long execute(String hash, ExecutionResources resources, TaskBudget budget, Module module,
                               Runnable check, long remainingNanos, long logRemaining)
            throws IOException, InterruptedException {
        return collect(hash, resources, budget, module, check, remainingNanos, logRemaining, bytes -> true).logBytes();
    }

    /**
     * 通信线程私有的暂存映射只在进程监督成功、线程回收后交付。异常退出不提供部分事实
     */
    public static Delivery collect(String hash, ExecutionResources resources, TaskBudget budget, Module module,
                                   Runnable check, long remainingNanos, long logRemaining, LongPredicate reserve)
            throws IOException, InterruptedException {
        MacOsWorker worker = new MacOsWorker();
        Map<String, FileFingerprint> projections = new HashMap<>();
        long used = supervise(resources, () -> worker.start(hash), (input, output) -> {
            try {
                MacCodeSignature.verifyProcess(worker.child.pid(), hash);
            } catch (IOException | LinkageError failure) {
                throw new WorkerException(UNSUPPORTED);
            }
            try {
                projections.putAll(WorkerProtocol.collect(module, input, output, check, budget, reserve));
            } catch (TaskException rejected) {
                throw new WorkerException(rejected.code());
            }
        }, check, remainingNanos, TimeUnit.MILLISECONDS.toNanos(budget.limit(CLEANUP_MILLIS)), logRemaining);
        return new Delivery(used, projections);
    }

    private Process start(String hash) throws IOException {
        Path app = installedBundle();
        try {
            MacCodeSignature.verifyBundle(app, hash);
        } catch (LinkageError unavailable) {
            throw new WorkerException(UNSUPPORTED);
        }
        Path directory = app.resolve("Contents/Resources/empty");
        Path program = app.resolve("Contents/MacOS/FoliumPrismWorker");
        if (!directory.toRealPath().equals(directory) || !program.toRealPath().equals(program)
                || !Files.isRegularFile(program, LinkOption.NOFOLLOW_LINKS) || Files.isWritable(directory)) {
            throw new WorkerException(UNSUPPORTED);
        }
        try (DirectoryStream<Path> children = Files.newDirectoryStream(directory)) {
            if (children.iterator().hasNext()) {
                throw new WorkerException(UNSUPPORTED);
            }
        }
        ProcessBuilder builder = new ProcessBuilder(program.toString()).directory(directory.toFile());
        builder.environment().clear();
        child = builder.start();
        return child;
    }

    /**
     * 仅从实际加载的受信 Core 包读取构建时绑定的程序摘要，不搜索工作目录、类路径或用户配置
     * 开发散装类、未绑定应用的自检分装及损坏的发行物均不可用于分析
     */
    public static String installedDigest() {
        try {
            return readDigest(installedCore());
        } catch (IOException | RuntimeException unavailable) {
            return null;
        }
    }

    static String readDigest(Path core) {
        if (!Files.isRegularFile(core, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        try (ZipFile jar = new ZipFile(core.toFile())) {
            ZipEntry entry = jar.getEntry(DIGEST_ENTRY);
            if (entry == null || entry.getSize() != 40
                    || jar.stream().filter(item -> DIGEST_ENTRY.equals(item.getName())).limit(2).count() != 1) {
                return null;
            }
            try (InputStream input = jar.getInputStream(entry)) {
                String hash = new String(input.readNBytes(41), StandardCharsets.US_ASCII);
                return hash.matches("[0-9a-f]{40}") ? hash : null;
            }
        } catch (IOException | IllegalArgumentException unavailable) {
            return null;
        }
    }

    private static Path installedCore() throws IOException {
        try {
            Path core = Path.of(MacOsWorker.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (!Files.isRegularFile(core, LinkOption.NOFOLLOW_LINKS) || !core.getParent().endsWith("lib")
                    || !core.toRealPath().equals(core)) {
                throw new WorkerException(UNSUPPORTED);
            }
            return core;
        } catch (URISyntaxException failure) {
            throw new WorkerException(UNSUPPORTED);
        }
    }

    private static Path installedBundle() throws IOException {
        Path app = installedCore().getParent().resolveSibling("worker/FoliumPrismWorker.app");
        if (!app.toRealPath().equals(app)) {
            throw new WorkerException(UNSUPPORTED);
        }
        return app;
    }

    static long supervise(ExecutionResources resources, WorkerProcess.Launcher launcher, WorkerProcess.Exchange exchange,
                          Runnable check, long remainingNanos, long cleanupNanos, long logRemaining)
            throws IOException, InterruptedException {
        return supervise(resources, launcher, exchange, check, remainingNanos, cleanupNanos, logRemaining,
                MacOsWorker::residentBytes);
    }

    /**
     * 预检和模块处理共用同一监督路径。按字节核验首次及后续 RSS 样本，采样间的短时峰值可能不可见
     * 计量接口仅在平台内部替换，用于以同一启动和回收流程执行受控对照
     */
    static long supervise(ExecutionResources resources, WorkerProcess.Launcher launcher, WorkerProcess.Exchange exchange,
                          Runnable check, long remainingNanos, long cleanupNanos, long logRemaining, LongUnaryOperator rss)
            throws IOException, InterruptedException {
        WorkerProcess.Launcher monitored = new WorkerProcess.Launcher() {

            private boolean sampled;

            @Override
            public Process start() throws IOException {
                return launcher.start();
            }

            @Override
            public void inspect(Process process) throws WorkerException, InterruptedException {
                if (!process.isAlive()) {
                    if (!sampled && process.exitValue() == 0) {
                        throw new WorkerException(UNSUPPORTED);
                    }
                    return;
                }
                long bytes;
                try {
                    bytes = rss.applyAsLong(process.pid());
                } catch (RuntimeException | LinkageError unavailable) {
                    throw new WorkerException(UNSUPPORTED);
                }
                // 内核可能先于 JVM 的退出通知移除进程。仅在已有有效采样时等待确认，
                // 退出码、协议尾帧和通信回收仍由宿主核验，其他采样异常直接拒绝
                if (sampled && bytes == PROCESS_GONE && process.waitFor(EXIT_CONFIRM_MILLIS, TimeUnit.MILLISECONDS)) {
                    return;
                }
                checkMemory(bytes);
                sampled = true;
            }

            @Override
            public boolean memoryLimitExit(int status) {
                return status == MEMORY_LIMIT_EXIT;
            }
        };
        return WorkerProcess.run(resources, monitored, exchange, check, remainingNanos, cleanupNanos, logRemaining);
    }

    static long residentBytes(long pid) {
        ProcTaskInfo info = new ProcTaskInfo();
        int size = SystemB.INSTANCE.proc_pidinfo(Math.toIntExact(pid), SystemB.PROC_PIDTASKINFO, 0, info, info.size());
        if (size == 0 && Native.getLastError() == ESRCH) {
            return PROCESS_GONE;
        }
        return size == info.size() ? info.pti_resident_size : -1;
    }

    static void checkMemory(long bytes) throws WorkerException {
        // 存活进程的常驻集不应为空，拒绝将缺失样本计为零
        if (bytes <= 0) {
            throw new WorkerException(UNSUPPORTED);
        }
        if (bytes > MAX_RESIDENT_BYTES) {
            throw new WorkerException(RESOURCE_LIMIT);
        }
    }
}
