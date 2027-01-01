package io.foliumprism.application.query;

import io.foliumprism.api.query.QueryResponse;
import io.foliumprism.api.query.enums.QueryStatus;
import io.foliumprism.api.query.exception.QueryException;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.identity.CanonicalJson;
import io.foliumprism.model.ModelVersion;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.diagnostic.ModelDiagnostic;
import io.foliumprism.model.enums.RecordType;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.foliumprism.api.query.enums.QueryStatus.*;

/**
 * 共享结果信封。分析覆盖和字段可见性独立，当前视图也必须另行核验源码
 */
final class QueryEnvelope {

    private final Map<String, Object> metadata = new HashMap<>();
    private final boolean partial;

    QueryEnvelope(QuerySnapshot snapshot, String operation, String view, UUID runId,
                  String source, QueryGuard guard) {
        ModelVersion version = snapshot.graph().version();
        metadata.put("api_version", "0.1.0");
        metadata.put("operation", operation);
        metadata.put("workspace_id", version.workspace().toString());
        metadata.put("scope_id", snapshot.scopeId());
        metadata.put("snapshot_id", snapshot.id());
        metadata.put("input_id", version.inputId());
        metadata.put("analysis_profile_id", snapshot.profileId());
        if (runId != null) {
            metadata.put("analysis_run_id", runId.toString());
        }
        metadata.put("selection", null);
        metadata.put("freshness", Map.of("view", view, "source", source));
        metadata.put("coverage", Map.of("state", snapshot.partial() ? "PARTIAL" : "COMPLETE",
                "gaps", snapshot.gaps().stream().filter(gap -> guard.visible(gap.getFirst())).toList()));
        metadata.put("diagnostics", dependencySummary(snapshot, guard));
        partial = snapshot.partial() || guard.restricted();
    }

    /**
     * 每条记录的诊断随明细展示。全局仅聚合可见缺失依赖，防止诊断淹没单页
     */
    private static List<Map<String, Object>> dependencySummary(QuerySnapshot snapshot, QueryGuard guard) {
        int count = 0;
        for (SemanticRecord record : snapshot.graph().records(RecordType.DIAGNOSTIC)) {
            guard.check();
            ModelDiagnostic diagnostic = (ModelDiagnostic) record.fact();
            if (diagnostic.code() == TaskCode.MISSING_DEPENDENCY && guard.visible(record.id())
                    && guard.visible(diagnostic.subjectId())) {
                count++;
            }
        }
        TaskCode code = TaskCode.MISSING_DEPENDENCY;
        return count == 0 ? List.of() : List.of(Map.of("code", code.name(), "stage", "RESOLVE",
                "severity", code.severity().name(), "impact", code.impact().name(), "count", count,
                "recovery", code.recovery().name(), "retryable", code.retryable()));
    }

    Map<String, Object> fields(QueryStatus status, Map<String, ?> result, Map<String, ?> page) {
        Map<String, Object> fields = new HashMap<>(metadata);
        QueryStatus actual = partial && (status == OK || status == NO_MATCH) ? PARTIAL : status;
        fields.put("status", actual.name());
        fields.put("code", actual.name());
        fields.put("result", result);
        if (page != null) {
            fields.put("page", page);
        }
        return fields;
    }

    static QueryResponse deliver(Map<String, Object> fields, int bytes, QueryGuard guard) {
        if (CanonicalJson.sizeWithin(fields, bytes - 1L) < 0) {
            throw new QueryException(RESOURCE_LIMIT);
        }
        QueryResponse response = new QueryResponse(QueryStatus.valueOf((String) fields.get("status")), fields);
        guard.verify();
        return response;
    }
}
