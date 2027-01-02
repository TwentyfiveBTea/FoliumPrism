package io.foliumprism.application.task;

import io.foliumprism.api.query.enums.QueryStatus;
import io.foliumprism.api.query.exception.QueryException;
import io.foliumprism.api.task.AnalysisRequest;
import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.application.budget.BudgetPlan;
import io.foliumprism.application.budget.BudgetPlanner;
import io.foliumprism.workspace.discovery.ProjectScale;
import io.foliumprism.api.task.TaskReceipt.Version;
import io.foliumprism.api.task.TaskReceipt;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.api.task.enums.TaskStage;
import io.foliumprism.api.task.enums.TaskState;
import io.foliumprism.application.query.QueryAccess;
import io.foliumprism.application.query.QuerySession;
import io.foliumprism.application.query.QueryWorkspace;
import io.foliumprism.application.task.TaskSource.Contribution;
import io.foliumprism.application.task.TaskSource.Item;
import io.foliumprism.application.task.TaskSource.Plan;
import io.foliumprism.application.task.TaskSource.Revision;
import io.foliumprism.application.task.exception.TaskException;
import io.foliumprism.execution.ExecutionResources.Reservation;
import io.foliumprism.execution.ExecutionResources;
import io.foliumprism.execution.policy.ExecutionPolicy;
import io.foliumprism.workspace.access.DiscoveryPlan;
import io.foliumprism.workspace.access.InputPlan;
import io.foliumprism.workspace.access.WorkspaceDiscovery;
import io.foliumprism.workspace.access.WorkspaceRegistry;
import io.foliumprism.workspace.discovery.DiscoveryResult;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.input.InputManifest;
import io.foliumprism.workspace.project.ProjectIndex;

import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static io.foliumprism.api.task.enums.ResourceLimit.*;
import static io.foliumprism.api.task.enums.TaskCode.*;

/**
 * 同一会话的任务和结果由一个协调器管理。登记、取消和生效决定使用同一把锁，耗时工作在锁外执行
 * 只保留会话内回执与结果引用。清单仅限获准元数据，分析先核验隔离环境再从固定副本派发
 */
public final class TaskCoordinator implements AutoCloseable {

    private static final Version EMPTY = new Version(0, null);

    private record Scope(UUID workspace, UUID key) {

        Scope(AnalysisRequest request) {
            this(request.workspaceId(), request.scopeKey());
        }
    }

    private record AuthorizedVersion(UUID grant, Version version) {}

    private final TaskSource source;
    private final Map<UUID, QueryWorkspace> queries = new HashMap<>();
    private final String platformDigest;
    private final Map<UUID, TaskRun> runs = new HashMap<>();
    private final Map<Scope, AuthorizedVersion> versions = new HashMap<>();
    private final Set<Scope> uncertain = new HashSet<>();
    private final ExecutionResources resources;
    private final boolean ownsResources;
    private boolean closed;

    /**
     * 独立宿主拥有并关闭自己的资源。禁止使用目标仓库提供的实现
     */
    public TaskCoordinator(TaskSource source) {
        this(source, new ExecutionResources(ExecutionPolicy.defaults()), true, null);
    }

    /**
     * 借用宿主的共享资源，关闭协调器只取消本会话的任务
     * 同一工作区的结果和生效代次仍由原协调器维护
     */
    public TaskCoordinator(TaskSource source, ExecutionResources resources) {
        this(source, resources, false, null);
    }

    /**
     * 提供本宿主受信 Worker 的平台类型库摘要时启用工程查询。未提供时保留原有分析行为
     */
    public TaskCoordinator(TaskSource source, ExecutionResources resources, String platformDigest) {
        this(source, resources, false, Objects.requireNonNull(platformDigest));
        if (!platformDigest.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("无效的平台类型库摘要");
        }
    }

    private TaskCoordinator(TaskSource source, ExecutionResources resources, boolean ownsResources,
                            String platformDigest) {
        this.platformDigest = platformDigest;
        this.source = Objects.requireNonNull(source);
        this.resources = Objects.requireNonNull(resources);
        this.ownsResources = ownsResources;
    }

    /**
     * 预检通过后返回独立任务号，拒绝时不登记任务
     */
    public synchronized UUID start(AnalysisRequest request) {
        return submit(request, null, null, null, null, null);
    }

    /**
     * 只有协调器能在鉴权并预留在途额度后创建此凭据。预检结果只交给持有扫描许可的任务
     */
    public final class InventoryPermit implements Runnable {

        private final Runnable check;

        private InventoryPermit(AnalysisRequest request, Revision revision, Reservation reservation) {
            check = guard(request, revision, reservation);
        }

        public ExecutionResources resources() {
            return resources;
        }

        @Override
        public void run() {
            check.run();
        }
    }

    /**
     * 预检在任务锁外执行，受理前复核原请求授权和输入代次。只执行发现，不解析或发布
     * 临时清单随回执释放，不创建持久工作区或推进分析代次
     */
    public UUID startDiscovery(DiscoveryPlan plan) throws WorkspaceException {
        AnalysisRequest request = plan.task();
        Revision revision = preflight(request);
        try (Reservation reservation = reserve(request)) {
            WorkspaceDiscovery discovery = plan.prepareDiscovery(new InventoryPermit(request, revision, reservation));
            synchronized (this) {
                discovery.checkAdmission();
                return submit(request, null, discovery, null, revision, reservation);
            }
        }
    }

    private Reservation reserve(AnalysisRequest request) {
        try {
            Reservation admission = resources.reserveAdmission(request.workspaceId());
            if (admission == null) {
                throw new TaskException(BUSY);
            }
            return admission;
        } catch (RejectedExecutionException closed) {
            throw new TaskException(INVALID_STATE);
        }
    }

    /**
     * 同一单调时钟覆盖排队、启动、预检和本次已登记的执行，禁止通过重新打开目录延长预算
     */
    private Runnable guard(AnalysisRequest request, Revision revision, Reservation reservation) {
        long deadline = reservation.startedNanos() + TimeUnit.MILLISECONDS.toNanos(request.budget().limit(TASK_MILLIS));
        return () -> {
            checkRevision(revision, preflight(request));
            if (System.nanoTime() - deadline >= 0) {
                throw new TaskException(TIMEOUT);
            }
        };
    }

    private synchronized Revision preflight(AnalysisRequest request) {
        if (closed || resources.isClosed()) {
            throw new TaskException(INVALID_STATE);
        }
        requireBudget(request);
        return authorize(request);
    }

    private void requireBudget(AnalysisRequest request) {
        if (!resources.permits(request.budget())) {
            throw new TaskException(RESOURCE_LIMIT);
        }
    }

    /**
     * 正式登记后使用的会话请求和本次运行号，调用者用该工作区查询回执
     */
    public record InputTask(UUID id, AnalysisRequest request) {}

    /**
     * 先按原意图鉴权并核验根，再按已登记范围复核同一授权和输入代次
     * 在排队前记录生效基准，固定输入不会推进该基准
     */
    public InputTask startInput(DiscoveryPlan plan, WorkspaceRegistry registry) throws WorkspaceException {
        return startInput(new InputIntent(plan, registry, false, null), null);
    }

    /**
     * 与固定输入使用相同的分析准入，继续识别工程归属，不推进持久版本
     */
    public InputTask startProject(DiscoveryPlan plan, WorkspaceRegistry registry) throws WorkspaceException {
        return startInput(new InputIntent(plan, registry, true, null), null);
    }

    /**
     * 使用同一次发现的统计调整后续预算，不复用独立清单的授权或项目内容
     */
    public InputTask startProject(DiscoveryPlan plan, WorkspaceRegistry registry, BudgetPlanner planner)
            throws WorkspaceException {
        if (!plan.task().budget().equals(planner.discovery())) {
            throw new TaskException(RESOURCE_LIMIT);
        }
        return startInput(new InputIntent(plan, registry, true, planner), null);
    }

    record InputIntent(DiscoveryPlan plan, WorkspaceRegistry registry, boolean identify, BudgetPlanner planner) {}

    private InputTask startInput(InputIntent intent, TaskRun previous) throws WorkspaceException {
        DiscoveryPlan plan = intent.plan();
        Revision revision = preflight(plan.task());
        try (Reservation reservation = reserve(previous == null ? plan.task() : previous.request)) {
            Runnable check = guard(plan.task(), revision, reservation);
            WorkspaceDiscovery workspace = plan.prepare(resources, check, intent.identify());
            if (intent.identify()) {
                workspace.checkProjectBindings();
            }
            InputPlan input = workspace.register(intent.registry(), check);
            if (previous != null && (!input.isolated() || !previous.request.equals(input.task()))) {
                throw new TaskException(INPUT_CHANGED);
            }
            synchronized (this) {
                check.run();
                input.checkBinding();
                UUID parent = previous == null ? null : previous.id;
                UUID id = submit(input.task(), parent, null, input, revision, reservation);
                if (intent.identify()) {
                    runs.get(id).projectRequest = plan.task();
                    runs.get(id).planner = intent.planner();
                }
                if (input.isolated()) {
                    runs.get(id).inputIntent = intent;
                }
                return new InputTask(id, input.task());
            }
        }
    }

    /**
     * 只交付已核验的输入清单，任务私有字节不进入回执
     */
    public synchronized Optional<InputManifest> inputResult(UUID workspace, UUID id) {
        return result(workspace, id, run -> run.manifest);
    }

    /**
     * 工程图随任务回执释放，只交给仍持有本次完整授权的宿主
     */
    public synchronized Optional<ProjectIndex> projectResult(UUID workspace, UUID id) {
        return result(workspace, id, run -> run.project);
    }

    /**
     * 按明确的任务号打开本次工程分析。只在锁内获取已终结的输入和结果，快照散列与查询在锁外执行
     */
    public QuerySession openQuery(UUID id, QueryAccess access) {
        UUID workspace = access.workspace();
        if (access.grant().get() == null) {
            throw new QueryException(QueryStatus.DENIED);
        }
        TaskRun run;
        QueryWorkspace queriesForWorkspace;
        TaskReceipt receipt;
        synchronized (this) {
            if (platformDigest == null) {
                throw new QueryException(QueryStatus.UNSUPPORTED);
            }
            run = queryRun(workspace, id);
            receipt = run.receipt();
            queriesForWorkspace = queries.computeIfAbsent(workspace, key -> new QueryWorkspace(key, resources.queryLimits()));
        }
        return queriesForWorkspace.openProject(run.project, receipt, run.manifest, run.evidenceAccess,
                () -> queryView(workspace, id), platformDigest, access);
    }

    private synchronized String queryView(UUID workspace, UUID id) {
        TaskRun run = queryRun(workspace, id);
        if (run.state == TaskState.PARTIAL) {
            return "PARTIAL_ONLY";
        }
        return run.currentProject ? "CURRENT" : "HISTORICAL";
    }

    private TaskRun queryRun(UUID workspace, UUID id) {
        if (closed) {
            throw new QueryException(QueryStatus.CANCELLED);
        }
        try {
            TaskRun run = result(workspace, id, candidate -> candidate)
                    .orElseThrow(() -> new QueryException(QueryStatus.NOT_FOUND));
            if (run.project == null) {
                throw new QueryException(QueryStatus.NOT_FOUND);
            }
            return run;
        } catch (TaskException failure) {
            throw new QueryException(switch (failure.code()) {
                case NOT_FOUND -> QueryStatus.NOT_FOUND;
                case DENIED -> QueryStatus.DENIED;
                case RESOURCE_LIMIT -> QueryStatus.RESOURCE_LIMIT;
                case CANCELLED -> QueryStatus.CANCELLED;
                default -> QueryStatus.FAILED;
            });
        }
    }

    /**
     * 重新核验会话授权后获取发现清单。进行中、取消或未经核验时没有清单
     */
    public synchronized Optional<DiscoveryResult> discoveryResult(UUID workspace, UUID id) {
        return result(workspace, id, run -> run.inventory);
    }

    /**
     * 工程任务的两份清单和语义图共用原请求与登记范围的授权，空结果不额外要求原请求仍有效
     */
    private <T> Optional<T> result(UUID workspace, UUID id, Function<TaskRun, T> read) {
        TaskRun run = find(workspace, id);
        T value = read.apply(run);
        if (value != null && run.projectRequest != null
                && !run.revision.grant().equals(authorize(run.projectRequest).grant())) {
            throw new TaskException(DENIED);
        }
        return Optional.ofNullable(value);
    }

    /**
     * 按原意图重新鉴权和发现输入，原任务回执保持不变
     */
    public UUID retry(UUID workspace, UUID id) {
        TaskRun previous;
        synchronized (this) {
            previous = find(workspace, id);
            if (!previous.retryable()) {
                throw new TaskException(INVALID_STATE);
            }
            if (previous.inputIntent == null) {
                return submit(previous.request, previous.id, null, null, null, null);
            }
        }
        // 重试不复用旧的隔离会话、已打开的输入或进程，预检期间不占任务锁
        try {
            InputIntent intent = previous.inputIntent;
            if (intent.planner() != null) {
                intent = new InputIntent(intent.plan(), intent.registry(), true, intent.planner().refreshed());
            }
            return startInput(intent, previous).id();
        } catch (WorkspaceException rejected) {
            throw new TaskException(classify(rejected));
        } catch (IOException unavailable) {
            throw new TaskException(RESOURCE_LIMIT);
        }
    }

    /**
     * 查询当前进度。无权查看其他工作区的任务或已撤权的回执
     */
    public synchronized TaskReceipt status(UUID workspace, UUID id) {
        return find(workspace, id).receipt();
    }

    /**
     * 等待至任务终态。正常完成后有界等待线程退出，已报告回收失败时直接返回回执
     * 调用线程被中断时不改变任务的提交决定
     */
    public TaskReceipt await(UUID workspace, UUID id) throws InterruptedException {
        synchronized (this) {
            TaskRun run = find(workspace, id);
            while (!run.state.terminal()) {
                wait();
            }
            // 回收超时已可见时立即返回，不能重复等待失去响应的工作
            if (run.lease != null) {
                return status(workspace, id);
            }
        }
        resources.awaitExit(id);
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
        if (!run.state.terminal() || resources.isActive(id)) {
            throw new TaskException(INVALID_STATE);
        }
        runs.remove(id);
        QueryWorkspace readers = queries.get(workspace);
        if (readers != null) {
            readers.releaseRun(id);
            if (runs.values().stream().noneMatch(other -> other.request.workspaceId().equals(workspace))) {
                queries.remove(workspace);
            }
        }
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

    private Version base(AnalysisRequest request) {
        Scope scope = new Scope(request);
        if (uncertain.contains(scope)) {
            throw new TaskException(COMMIT_UNKNOWN);
        }
        // 换授权只能隐藏旧引用，不能重置范围代次或改变内部比较基准
        AuthorizedVersion latest = versions.get(scope);
        return latest == null ? EMPTY : latest.version();
    }

    private UUID submit(AnalysisRequest request, UUID parent, WorkspaceDiscovery discovery,
                        InputPlan input, Revision expected, Reservation reservation) {
        if (closed || resources.isClosed()) {
            throw new TaskException(INVALID_STATE);
        }
        requireBudget(request);
        Revision revision = authorize(request);
        if (expected != null) {
            checkRevision(expected, revision);
        }
        TaskRun run = new TaskRun(request, parent, revision,
                discovery == null ? base(request) : EMPTY, discovery != null || input != null,
                visibleVersion(new Scope(request), revision) != null,
                reservation == null ? System.nanoTime() : reservation.startedNanos());
        try {
            run.lease = resources.tryAdmit(request.workspaceId(), run.id, () -> execute(run, discovery, input),
                    () -> stop(run, CANCELLED), () -> cleanupTimeout(run), reservation, request.budget());
            if (run.lease == null) {
                throw new TaskException(BUSY);
            }
            runs.put(run.id, run);
            schedule(run, remaining(run), TIMEOUT);
            run.lease.start();
            return run.id;
        } catch (RuntimeException | Error failure) {
            runs.remove(run.id);
            if (run.lease != null) {
                run.lease.rollback();
            }
            release(run);
            if (failure instanceof Error || failure instanceof TaskException) {
                throw failure;
            }
            throw new TaskException(resources.isClosed() ? INVALID_STATE : INTERNAL_ERROR);
        }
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

    /**
     * 返回本任务在宿主账本累计预留的字节数，任务退出后保留计量而释放实际额度
     */
    public synchronized ExecutionResources.Allocation usage(UUID workspace, UUID id) {
        return result(workspace, id, run -> run.lease == null ? run.allocation : run.lease.allocation()).orElseThrow();
    }

    /**
     * 复核授权后读取清单阶段的资源评估，未执行到该阶段时为空
     */
    public synchronized Optional<BudgetPlan> budgetResult(UUID workspace, UUID id) {
        return result(workspace, id, run -> run.assessment);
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
        if (closed || resources.isClosed()) {
            throw new TaskException(CANCELLED);
        }
        if (remaining(run) <= 0) {
            throw new TaskException(TIMEOUT);
        }
        checkRevision(run.revision, authorize(run.request));
    }

    private static void checkRevision(Revision expected, Revision current) {
        if (!expected.grant().equals(current.grant())) {
            throw new TaskException(DENIED);
        }
        if (!expected.input().equals(current.input())) {
            throw new TaskException(INPUT_CHANGED);
        }
    }

    private InputPlan.Progress progress(TaskRun run) {
        return new InputPlan.Progress() {

            private final long[] elapsed = new long[Math.toIntExact(run.budget.limit(REPOSITORIES)) + 1];
            private int active;
            private long since;

            @Override
            public void discovered(int total) {
                synchronized (TaskCoordinator.this) {
                    TaskCoordinator.this.check(run);
                    run.total = total;
                }
            }

            /**
             * 按首次清单收紧任务预算，已用时间仍计入本次时限
             */
            @Override
            public TaskBudget measured(ProjectScale scale, TaskBudget ceiling) {
                if (run.planner == null) {
                    return ceiling;
                }
                BudgetPlan plan = run.planner.estimate(scale, ceiling);
                synchronized (TaskCoordinator.this) {
                    TaskCoordinator.this.check(run);
                    run.assessment = plan;
                    if (!plan.blockers().isEmpty() || !ceiling.covers(plan.limits())) {
                        throw new TaskException(RESOURCE_LIMIT);
                    }
                    run.budget = plan.limits();
                    TaskCoordinator.this.check(run);
                    schedule(run, remaining(run), TIMEOUT);
                    return run.budget;
                }
            }

            /**
             * 文件拷贝、版本比对和复读累计在同一仓的模块时限内，不按文件重置
             */
            @Override
            public void reading(int project, long bytes) {
                synchronized (TaskCoordinator.this) {
                    TaskCoordinator.this.check(run);
                    run.reading(bytes);
                    if (active == project) {
                        return;
                    }
                    long now = System.nanoTime();
                    if (active != 0) {
                        elapsed[active] += now - since;
                        if (elapsed[active] >= moduleLimit(run)) {
                            throw new TaskException(MODULE_TIMEOUT);
                        }
                    }
                    active = project;
                    since = now;
                    long left = remaining(run);
                    long module = project == 0 ? left : moduleLimit(run) - elapsed[project];
                    schedule(run, Math.min(module, left), module < left ? MODULE_TIMEOUT : TIMEOUT);
                }
            }

            @Override
            public void check(int enumerated, int included) {
                synchronized (TaskCoordinator.this) {
                    TaskCoordinator.this.check(run);
                    run.enumerated = enumerated;
                    run.discovered = included;
                }
            }

            @Override
            public void dispatch() {
                synchronized (TaskCoordinator.this) {
                    TaskCoordinator.this.check(run);
                    run.lease.releaseProcessing();
                    run.dispatching = true;
                    run.enter(TaskStage.PARSE);
                }
            }

            @Override
            public void resolving() throws InterruptedException {
                // 派发前已归还扫描许可，等待时不能持有协调器锁或重置任务时限
                if (run.dispatching) {
                    if (!run.lease.acquireProcessing(remaining(run))) {
                        throw new TaskException(TIMEOUT);
                    }
                    run.dispatching = false;
                }
                synchronized (TaskCoordinator.this) {
                    TaskCoordinator.this.check(run);
                    run.enter(TaskStage.RESOLVE);
                }
            }

            @Override
            public boolean reserve(long bytes) {
                return run.lease.reserve(bytes, 0);
            }
        };
    }

    private void execute(TaskRun run, WorkspaceDiscovery discovery, InputPlan input) {
        TaskCode failure = INTERNAL_ERROR;
        UUID result = null;
        InputPlan.Result prepared = null;
        InputPlan.Analysis analysis = null;
        try {
            if (!run.lease.acquireProcessing(remaining(run))) {
                throw new TaskException(TIMEOUT);
            }
            try {
                synchronized (this) {
                    check(run);
                    run.begin();
                }
                if (input != null && run.projectRequest != null) {
                    analysis = run.planner == null ? input.identify(progress(run), run.id, resources)
                            : input.identifyPlanned(progress(run), run.id, resources, run.planner.naming());
                    prepared = analysis.result();
                } else if (input != null) {
                    prepared = input.freeze(progress(run), run.id);
                } else if (discovery != null) {
                    prepared = new InputPlan.Result(discovery.discover(progress(run)), null);
                    discovery.checkAdmission();
                } else {
                    process(run, source.discover(run.attempt));
                }
            } finally {
                if (!run.dispatching) {
                    run.lease.releaseProcessing();
                }
            }
            if (!run.inventoryOnly) {
                synchronized (this) {
                    check(run);
                    run.verify();
                }
                result = source.verify(run.attempt, List.copyOf(run.accepted));
            }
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
                    if (input != null) {
                        run.logBytes = input.logBytes();
                    }
                    complete(run, result, input, prepared, analysis, failure);
                } finally {
                    release(run);
                    notifyAll();
                }
            }
        }
    }

    /**
     * 提交与取消在同一临界区判断，宿主仍须确认线程退出后才能归还额度
     */
    private void complete(TaskRun run, UUID result, InputPlan input, InputPlan.Result prepared,
                          InputPlan.Analysis analysis, TaskCode failure) {
        if (failure == COMMIT_UNKNOWN) {
            uncertain.add(new Scope(run.request));
        }
        if (run.state.terminal()) {
            return;
        }
        if (failure == CLEANUP_TIMEOUT) {
            run.enter(TaskStage.CLEANUP);
            run.fail(CLEANUP_TIMEOUT);
        } else if (run.stop != null && failure != COMMIT_UNKNOWN) {
            run.fail(run.stop);
        } else if (failure != null) {
            run.fail(failure);
        } else {
            try {
                if (prepared != null) {
                    check(run);
                    if (input != null) {
                        input.checkBinding();
                        requireBase(run);
                    }
                    ProjectIndex project = analysis == null ? null : analysis.index();
                    int usable = prepared.inventory().files().size();
                    if (analysis != null) {
                        usable = project == null ? 0 : project.usableFileCount();
                    }
                    run.finishDiscovery(prepared.inventory(), usable, analysis == null ? Map.of() : analysis.failures());
                    if (usable > 0) {
                        run.manifest = prepared.manifest();
                        run.project = project;
                        if (project != null) {
                            run.evidenceAccess = analysis.evidenceAccess();
                            if (run.state == TaskState.SUCCEEDED) {
                                // 完整分析仅更新会话内同范围视图，局部结果和查询均不推进发布代次
                                for (TaskRun previous : runs.values()) {
                                    if (previous.currentProject && previous.manifest.scopeId().equals(run.manifest.scopeId())) {
                                        previous.currentProject = false;
                                    }
                                }
                                run.currentProject = true;
                            }
                        }
                    }
                } else {
                    commit(run, result);
                }
            } catch (WorkspaceException rejected) {
                run.fail(classify(rejected));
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
                if (!run.reserve(item)) {
                    continue;
                }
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
            case INVALID_INPUT -> INVALID_INPUT;
            case LIMIT_EXCEEDED -> FILE_LIMIT;
            case RESOURCE_LIMIT -> RESOURCE_LIMIT;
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
        requireBase(run);
        Version next = new Version(Math.incrementExact(run.base.generation()), result);
        versions.put(scope, new AuthorizedVersion(run.revision.grant(), next));
        run.finish(result, next);
    }

    private void requireBase(TaskRun run) {
        if (!run.base.equals(base(run.request))) {
            throw new TaskException(STALE_BASE);
        }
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
        run.deadline = run.lease.schedule(() -> {
            synchronized (this) {
                if (run.lease != null && alarm == run.alarm) {
                    stop(run, code);
                }
            }
        }, delay);
    }

    /**
     * 先禁止采纳后续贡献，再中断执行线程。宽限结束只报告回收失败，资源由实际退出路径释放
     */
    private synchronized void stop(TaskRun run, TaskCode cause) {
        if (run.lease == null || run.state.terminal() || run.stop != null) {
            return;
        }
        run.stop = cause;
        run.deadline.cancel(false);
        try {
            run.deadline = run.lease.schedule(() -> cleanupTimeout(run),
                    TimeUnit.MILLISECONDS.toNanos(run.budget.limit(CLEANUP_MILLIS)));
        } catch (RejectedExecutionException rejected) {
            // 监控失效时拒绝采纳结果，仍须中断工作并保留它占用的额度
            run.fail(INTERNAL_ERROR);
            notifyAll();
        } finally {
            run.lease.interrupt();
        }
    }

    private synchronized void cleanupTimeout(TaskRun run) {
        if (run.lease != null && !run.state.terminal()) {
            run.deadline.cancel(false);
            run.enter(TaskStage.CLEANUP);
            run.fail(CLEANUP_TIMEOUT);
            notifyAll();
        }
    }

    private void release(TaskRun run) {
        if (run.deadline != null) {
            run.deadline.cancel(false);
            run.deadline = null;
        }
        if (run.lease != null) {
            run.allocation = run.lease.allocation();
            run.lease = null;
        }
        run.moduleNanos.clear();
    }

    /**
     * 禁止新任务并取消本会话未提交的工作。等待自有资源退出时必须释放任务锁
     */
    @Override
    public void close() {
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            if (!ownsResources) {
                runs.values().forEach(run -> stop(run, CANCELLED));
                return;
            }
        }
        resources.close();
    }
}
