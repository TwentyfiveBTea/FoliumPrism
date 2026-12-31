package io.foliumprism.model.diagnostic;

import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.api.task.enums.TaskStage;
import io.foliumprism.model.Fact;
import io.foliumprism.model.enums.RecordType;

import java.util.List;
import java.util.Map;

import static io.foliumprism.api.task.enums.Impact.*;

/**
 * 语义诊断只保留可复现的分类及逻辑来源，不引入任务号、重试次数和异常原文
 */
public record ModelDiagnostic(String subjectId, TaskCode code, TaskStage stage, int ordinal) implements Fact {

    public ModelDiagnostic {
        if (ordinal < 0 || code.impact() == TASK || code.impact() == SCOPE) {
            throw new IllegalArgumentException("运行故障不能充当语义诊断");
        }
    }

    @Override
    public RecordType type() {
        return RecordType.DIAGNOSTIC;
    }

    @Override
    public List<?> key() {
        return List.of(subjectId, code.name(), stage.name(), ordinal);
    }

    @Override
    public Map<String, ?> data() {
        return Map.of("subject_id", subjectId, "code", code.name(), "stage", stage.name(), "ordinal", ordinal,
                "severity", code.severity().name(), "impact", code.impact().name(),
                "recovery", code.recovery().name(), "retryable", code.retryable());
    }
}
