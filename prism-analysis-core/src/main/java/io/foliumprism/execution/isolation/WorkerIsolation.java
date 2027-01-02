package io.foliumprism.execution.isolation;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.application.task.exception.TaskException;
import io.foliumprism.execution.ExecutionResources;
import io.foliumprism.execution.capability.AnalysisPlan;
import io.foliumprism.execution.exception.WorkerException;
import io.foliumprism.execution.platform.macos.MacOsWorker;
import io.foliumprism.execution.protocol.WorkerProtocol.Delivery;
import io.foliumprism.execution.protocol.WorkerProtocol.Module;
import io.foliumprism.execution.protocol.WorkerProtocol.Slot;
import io.foliumprism.identity.CanonicalJson;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.input.FileFingerprint;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.LongPredicate;
import java.util.function.Supplier;

import static io.foliumprism.api.task.enums.ResourceLimit.*;
import static io.foliumprism.api.task.enums.TaskCode.*;
import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.ISOLATION_UNAVAILABLE;
import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 先核对平台能力与宿主绑定的程序摘要，再以无项目内容的受限进程完成预检
 * 只有本次握手、输入往返和回收均通过后才能签发会话，重试不能复用历史结果
 */
public final class WorkerIsolation {

    /**
     * 只检查运行平台和版本，不启动进程，不能替代逐次准入
     */
    public static boolean supportedPlatform() {
        return WorkerRuntime.current().supported();
    }

    @FunctionalInterface
    interface Runner {

        Delivery execute(String hash, ExecutionResources resources, TaskBudget budget, Module module,
                         Runnable check, long remainingNanos, long logRemaining, LongPredicate reserve)
                throws IOException, InterruptedException;
    }

    private final Supplier<WorkerRuntime> current;
    private final Supplier<String> digest;
    private final Runner runner;

    WorkerIsolation(Supplier<WorkerRuntime> current, Supplier<String> digest, Runner runner) {
        this.current = current;
        this.digest = digest;
        this.runner = runner;
    }

    /**
     * 仅受信宿主提供程序摘要。运行时不能通过环境变量、项目文件或待验应用自行授权
     */
    public static WorkerIsolation installed() {
        return new WorkerIsolation(WorkerRuntime::current, MacOsWorker::installedDigest, MacOsWorker::collect);
    }

    /**
     * 仅用于判断是否有可预检的发行物，不能代替受限启动
     */
    public boolean hasCandidate() {
        return current.get().supported() && validDigest(digest.get());
    }

    private static boolean validDigest(String hash) {
        return hash != null && hash.matches("[0-9a-f]{40}");
    }

    /**
     * 不接收任何项目路径。预检也占用宿主进程许可和本次总时限，每次调用创建独立通道
     */
    public Session open(ExecutionResources resources, TaskBudget budget, Runnable authority) throws WorkspaceException {
        return open(resources, budget, authority, AnalysisPlan.forTask(false));
    }

    /**
     * 用正式交付的协议和能力组合执行一次隔离正对照。不允许在会话中换用旧协议或改变执行范围
     */
    public Session open(ExecutionResources resources, TaskBudget budget, Runnable authority, AnalysisPlan plan)
            throws WorkspaceException {
        long start = System.nanoTime();
        authority.run();
        WorkerRuntime runtime = current.get();
        if (resources == null || resources.isClosed() || !runtime.supported()) {
            throw new WorkspaceException(ISOLATION_UNAVAILABLE);
        }
        if (!resources.permits(budget)) {
            throw new TaskException(RESOURCE_LIMIT);
        }
        String hash = digest.get();
        if (!validDigest(hash)) {
            throw new WorkspaceException(ISOLATION_UNAVAILABLE);
        }
        Session session = new Session(runtime, hash, resources, budget, authority, start, plan);
        // 空白编译单元占一个字节，最小输入预算也可执行正对照
        ByteBuffer bytes = UTF_8.encode(" ");
        String probeId = CanonicalJson.hash(List.of("worker-probe", UUID.randomUUID().toString()));
        Module probe = Module.prismLink(UUID.randomUUID(), "module_" + probeId,
                List.of(new Slot("file_" + probeId, "JAVA", bytes)), plan);
        try {
            session.analyze(probe, () -> {}, ignored -> true, true);
        } catch (TaskException failure) {
            switch (failure.code()) {
                case DENIED, CANCELLED, RESOURCE_LIMIT, TIMEOUT, CLEANUP_TIMEOUT, INPUT_CHANGED -> throw failure;
                default -> throw new WorkspaceException(ISOLATION_UNAVAILABLE);
            }
        }
        return session;
    }

    /**
     * 会话绑定原始请求的授权复核和宿主执行资源，操作期间不能更换组合或续期
     */
    public final class Session {

        private final AnalysisPlan plan;
        private final WorkerRuntime runtime;
        private final String hash;
        private final ExecutionResources resources;
        private final TaskBudget budget;
        private final Runnable authority;
        private final long deadline;
        private volatile TaskCode stopped;
        private long logBytes;
        private long inputBytes;
        private long files;

        private Session(WorkerRuntime runtime, String hash, ExecutionResources resources,
                        TaskBudget budget, Runnable authority, long start, AnalysisPlan plan) {
            this.plan = plan;
            this.runtime = runtime;
            this.hash = hash;
            this.resources = resources;
            this.budget = budget;
            this.authority = authority;
            deadline = start + TimeUnit.MILLISECONDS.toNanos(budget.limit(TASK_MILLIS));
        }

        public AnalysisPlan plan() {
            return plan;
        }

        /**
         * 累计所有已完成进程的错误流字节数，仅返回计量值
         */
        public long logBytes() {
            return logBytes;
        }

        /**
         * 每次访问均重查授权及会话环境，长操作另由进程监督线程定期复核
         */
        public void check() {
            authority.run();
            if (stopped != null) {
                throw new TaskException(stopped);
            }
            if (resources.isClosed() || Thread.currentThread().isInterrupted()) {
                throw stop(CANCELLED);
            }
            if (deadline - System.nanoTime() <= 0) {
                throw stop(TIMEOUT);
            }
            if (!runtime.equals(current.get())) {
                throw stop(UNSUPPORTED);
            }
        }

        private synchronized void chargeInput(int count, int bytes) {
            if (!budget.fits(FILES, files, count) || !budget.fits(INPUT_BYTES, inputBytes, bytes)) {
                throw new TaskException(RESOURCE_LIMIT);
            }
            files += count;
            inputBytes += bytes;
        }

        private TaskException stop(TaskCode cause) {
            stopped = cause;
            return new TaskException(cause);
        }

        /**
         * 只交付单个模块。调用方同时复核本次运行号、绑定、取消及模块时限
         * 监督或交接失败即终止本次会话，重试必须重新预检
         */
        public void transfer(Module module, Runnable taskCheck) {
            collect(module, taskCheck, bytes -> true);
        }

        /**
         * 在同一监督范围交付已封闭的配置事实，交付前再次检查授权、时限及日志额度
         */
        public Map<String, FileFingerprint> collect(Module module, Runnable taskCheck, LongPredicate reserve) {
            return analyze(module, taskCheck, reserve).projections();
        }

        /**
         * 只在监督与授权复核均通过后交付同一模块的完整结果
         */
        public Delivery analyze(Module module, Runnable taskCheck, LongPredicate reserve) {
            return analyze(module, taskCheck, reserve, false);
        }

        /**
         * 预检探针仍接受单模块校验，但不占项目文件数与净输入额度
         */
        private Delivery analyze(Module module, Runnable taskCheck, LongPredicate reserve, boolean probe) {
            Runnable check = () -> {
                taskCheck.run();
                check();
            };
            try {
                check.run();
                if (module.capability() != null || !plan.versions().equals(module.plan().versions())) {
                    throw new TaskException(PROTOCOL_ERROR);
                }
                int bytes = module.checkedInputBytes(budget);
                if (!probe) {
                    chargeInput(module.slots().size(), bytes);
                }
                long moduleLimit = TimeUnit.MILLISECONDS.toNanos(budget.limit(MODULE_MILLIS));
                long nanos = Math.min(deadline - System.nanoTime(), moduleLimit);
                Delivery delivery = runner.execute(hash, resources, budget, module, check, nanos,
                        budget.limit(LOG_BYTES) - logBytes, reserve);
                long used = delivery.logBytes();
                if (!budget.fits(LOG_BYTES, logBytes, used)) {
                    throw new TaskException(RESOURCE_LIMIT);
                }
                logBytes += used;
                check.run();
                return delivery;
            } catch (TaskException failure) {
                throw stop(failure.code());
            } catch (WorkerException failure) {
                throw stop(failure.code());
            } catch (IOException | LinkageError failure) {
                throw stop(UNSUPPORTED);
            } catch (InterruptedException cancelled) {
                Thread.currentThread().interrupt();
                throw stop(CANCELLED);
            }
        }
    }
}
