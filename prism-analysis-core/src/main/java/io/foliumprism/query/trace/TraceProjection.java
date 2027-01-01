package io.foliumprism.query.trace;

import io.foliumprism.model.Basis.Dependency;
import io.foliumprism.model.Configuration;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.enums.Dimension;
import io.foliumprism.model.enums.RelationKind;
import io.foliumprism.model.graph.SemanticGraph;
import io.foliumprism.model.relation.Relation;
import io.foliumprism.query.QueryControl;
import io.foliumprism.query.search.VisibleDetails;
import io.foliumprism.resolution.Decision;
import io.foliumprism.resolution.Option;
import io.foliumprism.resolution.enums.State;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 投影当前路径末端的可见关系或断点。只读取已核验的静态判定，不按可见目标重新计算状态
 */
final class TraceProjection {

    private final SemanticGraph graph;
    private final QueryControl control;
    private final VisibleDetails details;

    TraceProjection(SemanticGraph graph, QueryControl control) {
        this.graph = graph;
        this.control = control;
        details = new VisibleDetails(graph, control);
    }

    Map<String, Object> edge(String id, Relation edge, List<String> path, State pathState,
                             boolean recursive) {
        Map<String, Object> item = new HashMap<>();
        item.put("id", id);
        item.put("path", path);
        item.put("kind", edge.kind().name());
        item.put("state", edge.state().name());
        item.put("path_state", pathState.name());
        item.put("conditions", details.conditions(edge.conditions()));
        item.put("from_id", edge.fromId());
        item.put("to_id", edge.toId());
        item.put("site_id", edge.siteId());
        item.put("back_reference", recursive);
        item.put("source_evidence_ids", details.evidenceIds(id));
        if (edge.decisionId() != null) {
            explain(item, edge.decisionId(), (Decision) graph.get(edge.decisionId()).fact());
        }
        return Map.copyOf(item);
    }

    Map<String, Object> isolated(String id, boolean reverse) {
        return Map.of("id", id, "site_id", id, "state", State.UNRESOLVED.name(), "path", List.of(),
                "reason", reverse ? "NO_INCOMING" : "NO_OUTGOING",
                "source_evidence_ids", details.evidenceIds(id), "diagnostics", details.diagnostics(id));
    }

    Map<String, Object> stop(String id, Decision decision, List<String> path) {
        Map<String, Object> item = new HashMap<>();
        item.put("id", id);
        item.put("path", path);
        item.put("kind", decision.predicate().name());
        item.put("state", decision.state().name());
        item.put("site_id", decision.subjectId());
        item.put("source_evidence_ids", details.evidenceIds(id));
        explain(item, id, decision);
        return Map.copyOf(item);
    }

    private void explain(Map<String, Object> item, String id, Decision decision) {
        item.put("decision_id", id);
        item.put("reason", decision.reason());
        item.put("complete", decision.complete());
        item.put("options", details.options(decision));
        item.put("diagnostics", details.diagnostics(id));
        if (decision.predicate() == RelationKind.HTTP_MATCH) {
            attachService(item, id, decision.subjectId());
        } else if (decision.predicate() == RelationKind.TARGET_SERVICE) {
            item.put("config_ids", configurations(id, decision));
        }
    }

    /**
     * 只附上本次 HTTP 判定实际依赖的服务判定，不按请求名重新查找
     */
    private void attachService(Map<String, Object> item, String id, String request) {
        for (Dependency dependency : graph.get(id).basis().dependencies()) {
            control.check();
            if (dependency.dimension() == Dimension.BASIS
                    && graph.get(dependency.id()).fact() instanceof Decision service
                    && service.predicate() == RelationKind.TARGET_SERVICE && service.subjectId().equals(request)
                    && control.visible(dependency.id())) {
                Map<String, Object> summary = new HashMap<>();
                summary.put("state", service.state().name());
                summary.put("source_evidence_ids", details.evidenceIds(dependency.id()));
                explain(summary, dependency.id(), service);
                item.put("service_decision", Map.copyOf(summary));
                return;
            }
        }
    }

    private List<String> configurations(String id, Decision decision) {
        Set<String> result = new TreeSet<>();
        collectConfigurations(graph.get(id), result);
        for (Option option : decision.options()) {
            control.check();
            if (control.visible(option.targetId())) {
                collectConfigurations(graph.get(option.targetId()), result);
            }
        }
        return List.copyOf(result);
    }

    private void collectConfigurations(SemanticRecord record, Set<String> result) {
        for (Dependency input : record.basis().dependencies()) {
            control.check();
            if (input.dimension() == Dimension.SEMANTIC && graph.get(input.id()).fact() instanceof Configuration config
                    && control.visible(input.id()) && control.visible(config.serviceId())) {
                result.add(input.id());
            }
        }
    }
}
