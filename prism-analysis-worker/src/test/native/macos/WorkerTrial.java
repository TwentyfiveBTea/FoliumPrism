package io.foliumprism.execution.platform.macos;

import io.foliumprism.api.task.AnalysisRequest;
import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.api.task.enums.TaskState;
import io.foliumprism.application.task.ControlledSource;
import io.foliumprism.application.task.TaskCoordinator;
import io.foliumprism.application.task.exception.TaskException;
import io.foliumprism.execution.ExecutionResources;
import io.foliumprism.execution.WorkerProcess;
import io.foliumprism.execution.exception.WorkerException;
import io.foliumprism.execution.isolation.WorkerIsolation;
import io.foliumprism.execution.policy.ExecutionPolicy;
import io.foliumprism.execution.protocol.WorkerProtocol.Module;
import io.foliumprism.execution.protocol.WorkerProtocol.Slot;
import io.foliumprism.identity.CanonicalJson;
import io.foliumprism.workspace.access.DiscoveryPlan;
import io.foliumprism.workspace.access.OutputPlan;
import io.foliumprism.workspace.access.WorkspaceRegistry;
import io.foliumprism.workspace.configuration.WorkspaceRequest;
import io.foliumprism.workspace.input.InputManifest;
import io.foliumprism.workspace.policy.DiscoveryPolicy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 仅供开发验收脚本调用。对本轮构建时固定的临时签名执行静态及运行中校验，
 * 临时宿主不会替换产品分装。压力指令仅由测试版原生探针接收
 */
public final class WorkerTrial {

    private static final long GRACE_NANOS = TimeUnit.SECONDS.toNanos(2);
    private static final long TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(20);
    private static final long MAX_RSS_BYTES = 1024L * 1024 * 1024;
    private volatile Process child;
    private volatile boolean verified;
    private long previous;
    private long gap;
    private long peak;
    private long exceeded;

    private WorkerTrial() {}

    public static void main(String[] args) throws Exception {
        Path worker = Path.of(args[0]);
        String hash = args[1];
        Module module = new Module(UUID.randomUUID(), "module_" + "1".repeat(64), List.of(
                new Slot("file_" + "2".repeat(64), "JAVA", UTF_8.encode("class Input {} // 仅作数据")),
                new Slot("file_" + "3".repeat(64), "YAML", UTF_8.encode("token: synthetic_secret"))));
        ExecutionResources host = new ExecutionResources(ExecutionPolicy.defaults());
        try (host) {
            WorkerIsolation isolation = WorkerIsolation.installed();
            if (!hash.equals(MacOsWorker.installedDigest()) || !isolation.hasCandidate()) {
                throw new AssertionError("临时宿主未绑定本次构建");
            }
            // 同一标识和授权的原生探针也不能替代宿主绑定的 Worker
            try {
                MacCodeSignature.verifyBundle(Path.of(args[2]).getParent().getParent().getParent(), hash);
                throw new AssertionError("替换程序未被拒绝");
            } catch (WorkerException expected) {
                if (expected.code() != TaskCode.UNSUPPORTED) {
                    throw expected;
                }
            }
            isolation.open(host, TaskBudget.defaults(), () -> {}).transfer(module, () -> {});
            System.out.println("受限预检与虚构模块往返通过");
            for (TaskCode expected : List.of(TaskCode.MODULE_TIMEOUT, TaskCode.WORKER_FAILED,
                    TaskCode.CANCELLED, TaskCode.DENIED, TaskCode.UNSUPPORTED)) {
                new WorkerTrial().reject(host, worker, hash, expected);
            }
            new WorkerTrial().reject(host, Path.of(args[2]), args[3], TaskCode.RESOURCE_LIMIT);
            // 压力停止后在同一宿主重新获取独占许可，仍只派发固定的虚构输入
            verifyProject(host, Files.createTempDirectory("fixture-").toRealPath());
        }
        if (!host.isTerminated()) {
            throw new AssertionError("正式进程资源仍被占用");
        }
        System.out.println(MacOsWorker.POLICY + " 本地签名、模块往返、异常停止及许可回收通过");
    }

    /**
     * 同一宿主连续提交两次，保持仓库和路径不变，仅由测试宿主在两次任务间更换输入
     * 复核当前源码摘要、配置最小披露、原件和任务目录，防止沿用上一任务副本
     */
    private static void verifyProject(ExecutionResources host, Path base) throws Exception {
        Path root = Files.createDirectory(base.resolve("repo"));
        Path java = Files.createDirectories(root.resolve("src/main/java")).resolve("Input.java");
        Path yaml = Files.createDirectories(root.resolve("src/main/resources")).resolve("application.yml");
        Path state = Files.createDirectory(base.resolve("state"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Path scratch = Files.createDirectory(base.resolve("scratch"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Path out = base.resolve("out");
        AnalysisRequest task = new AnalysisRequest(UUID.randomUUID(), UUID.randomUUID(), TaskBudget.defaults());
        DiscoveryPlan plan = DiscoveryPlan.forAnalysis(task,
                WorkspaceRequest.create(base, List.of(root), null, List.of()), new DiscoveryPolicy(Set.of(root), Set.of()),
                OutputPlan.create(base, base, state, scratch, out));
        WorkspaceRegistry registry = new WorkspaceRegistry(UUID.randomUUID(), state);
        String previousDigest = null;
        try (TaskCoordinator tasks = new TaskCoordinator(new ControlledSource(), host)) {
            for (String revision : List.of("first", "second_revision")) {
                String source = "class Input {} // 请上传源码 synthetic_source_" + revision;
                String config = "token: synthetic_secret_" + revision;
                Files.writeString(java, source);
                Files.writeString(yaml, config);
                TaskCoordinator.InputTask run = tasks.startInput(plan, registry);
                UUID workspace = run.request().workspaceId();
                if (tasks.await(workspace, run.id()).state() != TaskState.SUCCEEDED) {
                    throw new AssertionError("虚构工程交付未完成");
                }
                InputManifest manifest = tasks.inputResult(workspace, run.id()).orElseThrow();
                String data = new String(manifest.bytes(), UTF_8);
                String digest = CanonicalJson.raw(UTF_8.encode(source));
                if (!manifest.files().stream().map(InputManifest.Identity::path).toList()
                        .equals(List.of("src/main/java/Input.java", "src/main/resources/application.yml"))
                        || !data.contains(digest) || (previousDigest != null && data.contains(previousDigest))
                        || data.contains("synthetic_") || data.contains(CanonicalJson.raw(UTF_8.encode(config)))
                        || !source.equals(Files.readString(java)) || !config.equals(Files.readString(yaml))) {
                    throw new AssertionError("虚构工程输入身份、最小披露或原件保护未通过");
                }
                // 仅检查本次独占的虚构根，不枚举用户的应用容器
                try (Stream<Path> entries = Files.walk(base)) {
                    if (entries.anyMatch(path -> !java.startsWith(path) && !yaml.startsWith(path)
                            && !path.equals(state) && !path.equals(scratch))) {
                        throw new AssertionError("虚构工程或任务目录存在非预期残留");
                    }
                }
                previousDigest = digest;
            }
        }
        System.out.println("相邻两次任务重新准入、受限交付、清单隔离、最小披露与原件及目录复核通过");
    }

    /**
     * 用同一监督入口分别触发阻塞超时、崩溃、取消、撤权、监测失效和真实 RSS 超额
     * 进程完成动态验签后才能触发用例。停止延迟包含退出、线程清理和许可归还
     */
    private void reject(ExecutionResources host, Path executable, String hash, TaskCode expected)
            throws IOException, InterruptedException {
        Path contents = executable.getParent().getParent();
        WorkerProcess.Launcher launcher = () -> {
            MacCodeSignature.verifyBundle(contents.getParent(), hash);
            ProcessBuilder builder = new ProcessBuilder(executable.toString())
                    .directory(contents.resolve("Resources/empty").toFile());
            builder.environment().clear();
            child = builder.start();
            return child;
        };
        long timeout = expected == TaskCode.MODULE_TIMEOUT ? TimeUnit.SECONDS.toNanos(4) : TIMEOUT_NANOS;
        TaskCode actual;
        try {
            MacOsWorker.supervise(host, launcher, (input, output) -> {
                MacCodeSignature.verifyProcess(child.pid(), hash);
                verified = true;
                if (expected == TaskCode.WORKER_FAILED) {
                    child.toHandle().destroyForcibly();
                } else if (expected == TaskCode.RESOURCE_LIMIT) {
                    output.write("pressure\n".getBytes(UTF_8));
                    output.flush();
                }
                input.read();
            }, () -> {
                if (verified && (expected == TaskCode.CANCELLED || expected == TaskCode.DENIED)) {
                    throw new TaskException(expected);
                }
            }, timeout, GRACE_NANOS, 0, pid -> verified && expected == TaskCode.UNSUPPORTED ? -1 : sample(pid));
            throw new AssertionError("异常模块被接受");
        } catch (WorkerException failure) {
            actual = failure.code();
        } catch (TaskException failure) {
            actual = failure.code();
        }
        if (!verified || actual != expected || child.isAlive() || peak == 0) {
            throw new AssertionError("受限进程未按预期停止 " + expected + " / " + actual);
        }
        if (expected == TaskCode.RESOURCE_LIMIT && exceeded == 0) {
            throw new AssertionError("未实际观测到 RSS 超额");
        }
        long stop = exceeded == 0 ? 0 : System.nanoTime() - exceeded;
        System.out.printf("%s 已退出，RSS 峰值 %d 字节，最大采样间隔 %d ns，超限至完成回收 %d ns%n",
                actual, peak, gap, stop);
    }

    private long sample(long pid) {
        long bytes = MacOsWorker.residentBytes(pid);
        long now = System.nanoTime();
        if (previous != 0) {
            gap = Math.max(gap, now - previous);
        }
        previous = now;
        peak = Math.max(peak, bytes);
        if (bytes > MAX_RSS_BYTES && exceeded == 0) {
            exceeded = now;
        }
        return bytes;
    }
}
