package io.foliumprism.application.task;

import io.foliumprism.api.task.AnalysisRequest;
import io.foliumprism.api.task.TaskReceipt;
import io.foliumprism.api.task.TaskReceipt.Version;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.api.task.enums.TaskStage;
import io.foliumprism.application.task.TaskSource.Contribution;
import io.foliumprism.application.task.TaskSource.Item;
import io.foliumprism.application.task.TaskSource.Plan;
import io.foliumprism.application.task.TaskSource.Revision;
import io.foliumprism.application.task.exception.TaskException;
import io.foliumprism.workspace.exception.WorkspaceException;

import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import static io.foliumprism.api.task.enums.ResourceLimit.*;
import static io.foliumprism.api.task.enums.TaskCode.*;

/**
 * 每个受信宿主共享一个协调器。登记、取消和生效决定使用同一把锁，耗时工作在锁外执行
 * 只保留会话内回执与结果引用，不提供仓库准入或持久发布
 */
public final class TaskCoordinator implements AutoCloseable {

    private static final int MAX_IN_FLIGHT = 2;
    private static final Version EMPTY = new Version(0, null);

    private record Scope(UUID workspace, UUID key) {

        Scope(AnalysisRequest request) {
            this(request.workspaceId(), request.scopeKey());
        }
    }

    private record AuthorizedVersion(UUID grant, Version version) {}

    private final TaskSource source;
    private final Map<UUID, TaskRun> runs = new HashMap<>();
    private final Map<Scope, AuthorizedVersion> versions = new HashMap<>();
    private final Set<Scope> uncertain = new HashSet<>();
    private final Map<UUID, Integer> active = new HashMap<>();
    private final Semaphore parser = new Semaphore(1, true);
    private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().inheritInheritableThreadLocals(false).daemon().name("prism-deadline").factory());
    private long reservedMemory;
    private long reservedTemp;
    private boolean closed;

    /**
     * 绑定宿主控制的输入和处理能力，禁止使用目标仓库提供的实现
     */
    public TaskCoordinator(TaskSource source) {
        this.source = Objects.requireNonNull(source);
        timer.setRemoveOnCancelPolicy(true);
    }

    /**
     * 预检通过后返回独立任务号，拒绝时不登记任务
     */
    public synchronized UUID start(AnalysisRequest request) {
        return submit(request, null);
    }

    /**
     * 按原意图重新鉴权和发现输入，原任务回执保持不变
     */
    public synchronized UUID retry(UUID workspace, UUID id) {
        TaskRun previous = find(workspace, id);
        if (!previous.retryable()) {
            throw new TaskException(INVALID_STATE);
        }
        return submit(previous.request, previous.id);
    }

    /**
     * 查询当前进度。无权查看其他工作区的任务或已撤权的回执
     */
    public synchronized TaskReceipt status(UUID workspace, UUID id) {
        return find(workspace, id).receipt();
    }

    /**
     * 等待至任务终态。调用线程被中断时不改变任务的提交决定
     */
    public synchronized TaskReceipt await(UUID workspace, UUID id) throws InterruptedException {
        TaskRun run = find(workspace, id);
        while (!run.state.terminal()) {
            wait();
        }
        return status(workspace, id);
    }

    /**
     * 幂等地请求取消，返回前可能仍在回收。已经完成的任务保持原终态
     */
    public synchronized TaskReceipt cancel(UUID workspace, UUID id) {
        TaskRun run = find(workspace, id);
        stop(run, CANCELLED);
        return run.receipt();
    }

    /**
     * 显式释放已结束且已回收的任务回执。此后不能按该编号查看或重试，完整基准保持有效
     */
    public synchronized void releaseReceipt(UUID workspace, UUID id) {
        TaskRun run = find(workspace, id);
        if (!run.state.terminal() || run.thread != null) {
            throw new TaskException(INVALID_STATE);
        }
        runs.remove(id);
    }

    /**
     * 返回同一工作区及所选范围内最近一次完整提交的会话引用
     */
    public synchronized Optional<Version> lastSuccess(AnalysisRequest request) {
        return Optional.ofNullable(visibleVersion(new Scope(request), authorize(request)));
    }

    private Version visibleVersion(Scope scope, Revision revision) {
        AuthorizedVersion latest = versions.get(scope);
        return latest != null && latest.grant().equals(revision.grant()) ? latest.version() : null;
    }

    private Version base(AnalysisRequest request, Revision revision) {
        Scope scope = new Scope(request);
        if (uncertain.contains(scope)) {
            throw new TaskException(COMMIT_UNKNOWN);
        }
        return Objects.requireNonNullElse(visibleVersion(scope, revision), EMPTY);
    }

    private UUID submit(AnalysisRequest request, UUID parent) {
        if (closed) {
            throw new TaskException(INVALID_STATE);
        }
        Revision revision = authorize(request);
        if (active.getOrDefault(request.workspaceId(), 0) >= MAX_IN_FLIGHT) {
            throw new TaskException(BUSY);
        }
        TaskRun run = new TaskRun(request, parent, revision, base(request, revision));
        run.thread = Thread.ofVirtual().inheritInheritableThreadLocals(false)
                .name("prism-task-" + run.id).unstarted(() -> execute(run));
        runs.put(run.id, run);
        active.merge(request.workspaceId(), 1, Integer::sum);
        try {
            schedule(run, remaining(run), TIMEOUT);
            run.thread.start();
        } catch (RuntimeException | Error failure) {
            runs.remove(run.id);
            release(run);
            throw failure;
        }
        return run.id;
    }

    private TaskRun find(UUID workspace, UUID id) {
        TaskRun run = runs.get(id);
        if (run == null || !run.request.workspaceId().equals(workspace)) {
            throw new TaskException(NOT_FOUND);
        }
        if (!run.revision.grant().equals(authorize(run.request).grant())) {
            throw new TaskException(DENIED);
        }
        return run;
    }

    private Revision authorize(AnalysisRequest request) {
        Revision current;
        try {
            current = source.current(request);
        } catch (TaskException exception) {
            throw exception;
        } catch (RuntimeException failure) {
            throw new TaskException(INTERNAL_ERROR);
        }
        if (current == null) {
            throw new TaskException(DENIED);
        }
        return current;
    }

    private void check(TaskRun run) {
        if (run.stop != null) {
            throw new TaskException(run.stop);
        }
        if (remaining(run) <= 0) {
            throw new TaskException(TIMEOUT);
        }
        Revision current = authorize(run.request);
        if (!run.revision.grant().equals(current.grant())) {
            throw new TaskException(DENIED);
        }
        if (!run.revision.input().equals(current.input())) {
            throw new TaskException(INPUT_CHANGED);
        }
    }

    private void execute(TaskRun run) {
        TaskCode failure = INTERNAL_ERROR;
        UUID result = null;
        try {
            parser.acquire();
            try {
                synchronized (this) {
                    check(run);
                    run.begin();
                }
                Plan plan = source.discover(run.attempt);
                process(run, plan);
            } finally {
                parser.release();
            }
            synchronized (this) {
                check(run);
                run.verify();
            }
            result = source.verify(run.attempt, List.copyOf(run.accepted));
            failure = null;
        } catch (TaskException exception) {
            failure = exception.code();
        } catch (WorkspaceException exception) {
            failure = classify(exception);
        } catch (IOException exception) {
            failure = IO_FAILURE;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        } catch (Exception exception) {
            // 受信执行端仍可能携带源码或路径，不向任务调用者转交原始异常
            failure = INTERNAL_ERROR;
        } finally {
            synchronized (this) {
                try {
                    complete(run, result, failure);
                } finally {
                    release(run);
                    notifyAll();
                }
            }
        }
    }

    /**
     * 提交决定和在途配额释放在同一临界区内完成，终态可见时可以安全地开始下一次尝试
     */
    private void complete(TaskRun run, UUID result, TaskCode failure) {
        if (failure == COMMIT_UNKNOWN) {
            uncertain.add(new Scope(run.request));
        }
        if (run.state.terminal()) {
            return;
        }
        if (run.stop != null && failure != COMMIT_UNKNOWN) {
            run.fail(run.stop);
        } else if (failure != null) {
            run.fail(failure);
        } else {
            try {
                commit(run, result);
            } catch (TaskException rejected) {
                run.fail(rejected.code());
            }
        }
    }

    /**
     * 先核对清单，再逐个预留。处理期间不持有任务锁，返回后重新检查权限与时限
     */
    private void process(TaskRun run, Plan plan) throws Exception {
        if (plan == null || plan.workspaceBytes() < 0) {
            throw new TaskException(INVALID_INPUT);
        }
        if (!run.budget.fits(WORKSPACE_BYTES, 0, plan.workspaceBytes())
                || !run.budget.fits(FILES, 0, plan.items().size())) {
            throw new TaskException(RESOURCE_LIMIT);
        }
        Set<UUID> seen = new HashSet<>();
        for (Item item : plan.items()) {
            if (!seen.add(item.id())) {
                throw new TaskException(INVALID_INPUT);
            }
        }
        synchronized (this) {
            check(run);
            run.total = plan.items().size();
            run.enter(TaskStage.PARSE);
        }
        for (Item item : plan.items()) {
            long started;
            synchronized (this) {
                check(run);
                if (!run.reserve(item, reservedMemory, reservedTemp)) {
                    continue;
                }
                reservedMemory += item.memoryBytes();
                reservedTemp += item.tempBytes();
                started = System.nanoTime();
                long module = moduleLimit(run) - run.moduleNanos.getOrDefault(item.moduleId(), 0L);
                if (module < remaining(run)) {
                    schedule(run, module, MODULE_TIMEOUT);
                }
            }
            processItem(run, item, started);
        }
    }

    private void processItem(TaskRun run, Item item, long started) throws Exception {
        Contribution contribution = null;
        TaskCode issue = null;
        try {
            contribution = source.process(run.attempt, item);
        } catch (WorkspaceException exception) {
            issue = classify(exception);
        } catch (IOException exception) {
            issue = IO_FAILURE;
        } catch (TaskException exception) {
            issue = exception.code();
        }
        synchronized (this) {
            check(run);
            long elapsed = run.moduleNanos.merge(item.moduleId(), System.nanoTime() - started, Long::sum);
            if (elapsed >= moduleLimit(run)) {
                throw new TaskException(MODULE_TIMEOUT);
            }
            schedule(run, remaining(run), TIMEOUT);
            if (issue == null) {
                run.accept(item, contribution);
            } else if (issue == MISSING_FILE || issue == IO_FAILURE || issue == WORKER_FAILED
                    || issue == SYNTAX_ERROR || issue == FILE_LIMIT) {
                run.fileFailure(item, issue);
            } else {
                throw new TaskException(issue);
            }
        }
    }

    private static TaskCode classify(WorkspaceException exception) {
        return switch (exception.reason()) {
            case UNSUPPORTED, ISOLATION_UNAVAILABLE -> UNSUPPORTED;
            case LIMIT_EXCEEDED -> FILE_LIMIT;
            case CHANGED -> INPUT_CHANGED;
            case IO_FAILURE -> IO_FAILURE;
            default -> DENIED;
        };
    }

    /**
     * 与取消互斥。完整结果比较代次与引用，局部结果只归属于该次尝试
     */
    private void commit(TaskRun run, UUID result) {
        check(run);
        if (result == null) {
            throw new TaskException(INVALID_RESULT);
        }
        if (run.incomplete()) {
            run.finish(result, null);
            return;
        }
        run.enter(TaskStage.COMMIT);
        Scope scope = new Scope(run.request);
        if (!run.base.equals(base(run.request, run.revision))) {
            throw new TaskException(STALE_BASE);
        }
        Version next = new Version(Math.incrementExact(run.base.generation()), result);
        versions.put(scope, new AuthorizedVersion(run.revision.grant(), next));
        run.finish(result, next);
    }

    private static long remaining(TaskRun run) {
        return TimeUnit.MILLISECONDS.toNanos(run.budget.limit(TASK_MILLIS)) - (System.nanoTime() - run.createdNanos);
    }

    private static long moduleLimit(TaskRun run) {
        return TimeUnit.MILLISECONDS.toNanos(run.budget.limit(MODULE_MILLIS));
    }

    private void schedule(TaskRun run, long delay, TaskCode code) {
        if (run.deadline != null) {
            run.deadline.cancel(false);
        }
        // 已开始回调的旧定时器仍可能在等待本锁，不能让它终止下一阶段
        long alarm = ++run.alarm;
        run.deadline = timer.schedule(() -> {
            synchronized (this) {
                if (alarm == run.alarm) {
                    stop(run, code);
                }
            }
        }, delay, TimeUnit.NANOSECONDS);
    }

    /**
     * 先禁止采纳后续贡献，再中断执行线程。宽限结束只报告回收失败，资源由实际退出路径释放
     */
    private void stop(TaskRun run, TaskCode cause) {
        if (run.state.terminal() || run.stop != null) {
            return;
        }
        run.stop = cause;
        run.deadline.cancel(false);
        run.deadline = timer.schedule(() -> {
            synchronized (this) {
                if (!run.state.terminal()) {
                    run.enter(TaskStage.CLEANUP);
                    run.fail(CLEANUP_TIMEOUT);
                    notifyAll();
                }
            }
        }, run.budget.limit(CLEANUP_MILLIS), TimeUnit.MILLISECONDS);
        run.thread.interrupt();
    }

    private void release(TaskRun run) {
        if (run.deadline != null) {
            run.deadline.cancel(false);
        }
        reservedMemory -= run.memoryBytes;
        reservedTemp -= run.tempBytes;
        active.compute(run.request.workspaceId(), (key, count) -> count == 1 ? null : count - 1);
        run.moduleNanos.clear();
        run.thread = null;
        run.deadline = null;
    }

    /**
     * 禁止新任务并中断尚未提交的尝试。未退出的工作单元继续占用额度，不伪造回收成功
     */
    @Override
    public synchronized void close() {
        if (!closed) {
            closed = true;
            runs.values().forEach(run -> stop(run, CANCELLED));
            timer.shutdown();
        }
    }
}
