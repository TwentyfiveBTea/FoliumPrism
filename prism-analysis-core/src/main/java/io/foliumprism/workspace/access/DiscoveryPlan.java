package io.foliumprism.workspace.access;

import io.foliumprism.api.task.AnalysisRequest;
import io.foliumprism.workspace.configuration.WorkspaceRequest;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.policy.DiscoveryPolicy;

import java.util.Objects;

/**
 * 将受信宿主的任务、来源和本次授权作为同一个意图提交。复用意图时必须重新执行物理预检
 */
public final class DiscoveryPlan {

    @FunctionalInterface
    interface Preflight {

        WorkspaceDiscovery prepare(Runnable check) throws WorkspaceException;
    }

    private final AnalysisRequest task;
    private final Preflight preflight;

    DiscoveryPlan(AnalysisRequest task, Preflight preflight) {
        this.task = Objects.requireNonNull(task);
        this.preflight = Objects.requireNonNull(preflight);
    }

    /**
     * 临时扫描无需状态或产物目录
     */
    public static DiscoveryPlan forScan(AnalysisRequest task, WorkspaceRequest request, DiscoveryPolicy policy) {
        return new DiscoveryPlan(task, check -> WorkspaceDiscovery.preflight(request, policy, task.budget(),
                null, check));
    }

    /**
     * 分析请求须提供已经选址的产物计划
     */
    public static DiscoveryPlan forAnalysis(AnalysisRequest task, WorkspaceRequest request, DiscoveryPolicy policy,
                                            OutputPlan output) {
        Objects.requireNonNull(output);
        return new DiscoveryPlan(task, check -> WorkspaceDiscovery.preflight(request, policy, task.budget(),
                output, check));
    }

    public AnalysisRequest task() {
        return task;
    }

    /**
     * 仅在宿主核实当前授权后执行，受理时还须复核相同的授权及修订
     */
    public WorkspaceDiscovery prepare() throws WorkspaceException {
        return prepare(() -> {});
    }

    /**
     * 在外置描述和项目根的实际访问边界复核宿主当前授权
     */
    public WorkspaceDiscovery prepare(Runnable check) throws WorkspaceException {
        return preflight.prepare(check);
    }
}
