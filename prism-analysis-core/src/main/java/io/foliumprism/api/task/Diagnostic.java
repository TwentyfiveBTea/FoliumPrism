package io.foliumprism.api.task;

import io.foliumprism.api.task.enums.Impact;
import io.foliumprism.api.task.enums.Recovery;
import io.foliumprism.api.task.enums.Severity;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.api.task.enums.TaskStage;

import java.util.UUID;

/**
 * 仅携带获准的逻辑标识和位置。位置缺失用 null 表示，不接受异常文案、路径或源码
 */
public record Diagnostic(TaskCode code, TaskStage stage, UUID subjectId, Location location,
                         Severity severity, Impact impact, Recovery recovery, boolean retryable) {

    public Diagnostic(TaskCode code, TaskStage stage, UUID subjectId, Location location) {
        this(code, stage, subjectId, location, code.severity(), code.impact(), code.recovery(), code.retryable());
    }

    /**
     * 授权文件内从零开始的 UTF-16 半开区间
     */
    public record Location(UUID fileId, int startUtf16, int endUtf16) {}
}
