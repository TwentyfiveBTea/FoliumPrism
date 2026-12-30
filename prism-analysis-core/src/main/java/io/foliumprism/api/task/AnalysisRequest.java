package io.foliumprism.api.task;

import java.util.Objects;
import java.util.UUID;

/**
 * 受信宿主登记的任务意图。范围键仅用于隔离任务，不代表授权、输入指纹或正式快照标识
 */
public record AnalysisRequest(UUID workspaceId, UUID scopeKey, TaskBudget budget) {

    public AnalysisRequest {
        Objects.requireNonNull(workspaceId);
        Objects.requireNonNull(scopeKey);
        Objects.requireNonNull(budget);
    }
}
