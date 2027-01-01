package io.foliumprism.query.search;

import io.foliumprism.model.Basis.Dependency;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.entity.Condition;
import io.foliumprism.model.enums.Dimension;
import io.foliumprism.model.evidence.SourceEvidence;
import io.foliumprism.model.graph.SemanticGraph;
import io.foliumprism.query.QueryControl;
import io.foliumprism.resolution.Decision;
import io.foliumprism.resolution.Option;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 为同一版图的检索与追踪投影可见的候选、条件和出处
 * 仅在本次请求内使用，续查时必须重新绑定授权检查
 */
public final class VisibleDetails {

    private final SemanticGraph graph;
    private final QueryControl control;

    public VisibleDetails(SemanticGraph graph, QueryControl control) {
        this.graph = graph;
        this.control = control;
    }

    /**
     * 保留可见的排除项与原判定，不能根据裁剪后的集合重新判定
     */
    public List<Map<String, Object>> options(Decision decision) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Option option : decision.options()) {
            control.check();
            if (control.visible(option.targetId())) {
                result.add(Map.of("target_id", option.targetId(), "verdict", option.verdict().name(),
                        "reasons", option.reasons(), "source_evidence_ids",
                        option.sourceEvidenceIds().stream().filter(this::visibleEvidence).toList()));
            }
        }
        return List.copyOf(result);
    }

    /**
     * 隐藏条件来源时同时撤去操作数，保留未知约束
     */
    public List<List<?>> conditions(List<Condition> conditions) {
        List<List<?>> result = new ArrayList<>();
        for (Condition condition : conditions) {
            result.add(visibleEvidence(condition.evidenceId()) ? condition.tuple() :
                    Collections.unmodifiableList(Arrays.asList(condition.dimension(), condition.operator(),
                            null, false, null)));
        }
        return List.copyOf(result);
    }

    /**
     * 仅供已经核验可见的主体附带诊断，诊断本身也要可见
     */
    public List<Map<String, Object>> diagnostics(String subjectId) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (SemanticRecord record : graph.diagnosticsFor(subjectId)) {
            control.check();
            if (control.visible(record.id())) {
                Map<String, Object> fields = new HashMap<>(record.fact().data());
                fields.put("id", record.id());
                result.add(Map.copyOf(fields));
            }
        }
        return List.copyOf(result);
    }

    /**
     * 汇总当前对象的直接证据与实际推导依据，按标识稳定去重
     * 仅沿可见的依据依赖迭代展开，不穿过受限中间节点去寻找上游证据
     */
    public List<String> evidenceIds(String id) {
        if (!control.visible(id)) {
            return List.of();
        }
        Set<String> ids = new TreeSet<>();
        for (SemanticRecord source : graph.evidenceFor(id)) {
            if (visibleEvidence(source.id())) {
                ids.add(source.id());
            }
        }
        Set<String> visited = new HashSet<>();
        ArrayDeque<String> pending = new ArrayDeque<>();
        pending.add(id);
        visited.add(id);
        while (!pending.isEmpty()) {
            control.check();
            SemanticRecord record = graph.get(pending.remove());
            if (record.fact() instanceof SourceEvidence && visibleEvidence(record.id())) {
                ids.add(record.id());
            }
            record.basis().evidence().stream().filter(this::visibleEvidence).forEach(ids::add);
            for (Dependency input : record.basis().dependencies()) {
                control.check();
                if (input.dimension() == Dimension.BASIS && visited.add(input.id()) && control.visible(input.id())) {
                    pending.add(input.id());
                }
            }
        }
        return List.copyOf(ids);
    }

    boolean visibleEvidence(String id) {
        control.check();
        return control.visible(id) && control.visible(((SourceEvidence) graph.get(id).fact()).ownerId());
    }
}
