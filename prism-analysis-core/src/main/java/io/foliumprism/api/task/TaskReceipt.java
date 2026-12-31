package io.foliumprism.api.task;

import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.api.task.enums.TaskStage;
import io.foliumprism.api.task.enums.TaskState;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 一次尝试的不可变回执。运行中可查询进度，局部结果仅随本次任务返回
 * 结果引用仅限本宿主会话，不作为持久化快照凭据
 */
public record TaskReceipt(UUID runId, UUID parentRunId, AnalysisRequest request,
                          TaskState state, TaskStage stage, Instant createdAt, Instant startedAt, Instant endedAt,
                          Progress progress, TaskCode reason, List<Diagnostic> diagnostics,
                          Map<TaskCode, Integer> diagnosticCounts, boolean truncated, boolean retryable,
                          Version base, Version committed, UUID resultId, List<UUID> verifiedFiles) {

    public TaskReceipt {
        diagnostics = List.copyOf(diagnostics);
        diagnosticCounts = Map.copyOf(diagnosticCounts);
        verifiedFiles = List.copyOf(verifiedFiles);
    }

    /**
     * 尚未完成发现时 total 为 null。结束后未处理数包含中断时在途的文件
     * 阶段耗时按单调时钟统计，未进入的阶段不填零
     * enumerated 含随后被排除的项，discovered 只计当前已纳入的文件，均不代表已解析
     */
    public record Progress(Integer total, int succeeded, int failed, int skipped, int unprocessed,
                           long inputBytes, long logBytes, Map<TaskStage, Long> stageNanos,
                           int enumerated, int discovered) {

        /**
         * 沿用尚未报告枚举进度的任务构造方式
         */
        public Progress(Integer total, int succeeded, int failed, int skipped, int unprocessed,
                        long inputBytes, long logBytes, Map<TaskStage, Long> stageNanos) {
            this(total, succeeded, failed, skipped, unprocessed, inputBytes, logBytes, stageNanos, 0, 0);
        }

        public Progress {
            stageNanos = Map.copyOf(stageNanos);
        }
    }

    /**
     * 代次随每次完整提交递增。初始代次为零，未提交或旧授权的结果引用不可见时为 null
     */
    public record Version(long generation, UUID resultId) {}
}
