package io.foliumprism.workspace.access;

import io.foliumprism.api.task.AnalysisRequest;
import io.foliumprism.application.task.TaskCoordinator.InventoryPermit;
import io.foliumprism.execution.ExecutionResources;
import io.foliumprism.execution.capability.AnalysisPlan;
import io.foliumprism.execution.isolation.WorkerIsolation;
import io.foliumprism.workspace.configuration.WorkspaceRequest;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.policy.DiscoveryPolicy;

import java.util.Objects;

import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.DENIED;

/**
 * 将受信宿主的任务、来源和本次授权作为同一个意图提交。复用意图时必须重新执行物理预检
 */
public final class DiscoveryPlan {

    @FunctionalInterface
    interface Preflight {

        WorkspaceDiscovery prepare(ExecutionResources resources, Runnable check, AnalysisPlan plan)
                throws WorkspaceException;
    }

    private final AnalysisRequest task;
    private final Preflight preflight;
    private final boolean inventoryOnly;

    DiscoveryPlan(AnalysisRequest task, Preflight preflight) {
        this(task, preflight, false);
    }

    private DiscoveryPlan(AnalysisRequest task, Preflight preflight, boolean inventoryOnly) {
        this.inventoryOnly = inventoryOnly;
        this.task = Objects.requireNonNull(task);
        this.preflight = Objects.requireNonNull(preflight);
    }

    /**
     * 临时扫描无需状态或产物目录
     */
    public static DiscoveryPlan forScan(AnalysisRequest task, WorkspaceRequest request, DiscoveryPolicy policy) {
        return forScan(task, request, policy, InventoryAdmission.installed());
    }

    static DiscoveryPlan forScan(AnalysisRequest task, WorkspaceRequest request, DiscoveryPolicy policy,
                                 InventoryAdmission admission) {
        return new DiscoveryPlan(task, (resources, check, plan) -> WorkspaceDiscovery.inventory(request, policy,
                task.budget(), resources, admission, check), true);
    }

    /**
     * 分析请求须提供已经选址的产物计划
     */
    public static DiscoveryPlan forAnalysis(AnalysisRequest task, WorkspaceRequest request, DiscoveryPolicy policy,
                                            OutputPlan output) {
        Objects.requireNonNull(output);
        return new DiscoveryPlan(task, (resources, check, plan) -> WorkspaceDiscovery.preflight(request, policy, task.budget(),
                output, resources, WorkerIsolation.installed(), check, FileAccessProvider::current, plan));
    }

    public AnalysisRequest task() {
        return task;
    }

    /**
     * 仅为独立清单兑换本次宿主预留，分析意图不能降级返回清单
     */
    public WorkspaceDiscovery prepareDiscovery(InventoryPermit permit) throws WorkspaceException {
        if (!inventoryOnly || permit == null) {
            throw new WorkspaceException(DENIED);
        }
        return preflight.prepare(permit.resources(), permit, AnalysisPlan.forTask(false));
    }

    /**
     * 未提供共享执行资源时只允许校验意图，正式预检拒绝打开项目
     */
    public WorkspaceDiscovery prepare() throws WorkspaceException {
        return prepare(() -> {});
    }

    /**
     * 兼容仅传授权回调的调用者，正式预检仍须提供共享执行资源
     */
    public WorkspaceDiscovery prepare(Runnable check) throws WorkspaceException {
        return prepare(null, check);
    }

    /**
     * 正式请求与后续模块共用同一宿主的进程额度，禁止按请求创建新的执行资源
     */
    public WorkspaceDiscovery prepare(ExecutionResources resources, Runnable check) throws WorkspaceException {
        return prepare(resources, check, true);
    }

    /**
     * 在访问工作区前按本次任务的用途锁定解析范围
     */
    public WorkspaceDiscovery prepare(ExecutionResources resources, Runnable check, boolean identify)
            throws WorkspaceException {
        if (inventoryOnly) {
            throw new WorkspaceException(DENIED);
        }
        return preflight.prepare(resources, check, AnalysisPlan.forTask(identify));
    }
}
