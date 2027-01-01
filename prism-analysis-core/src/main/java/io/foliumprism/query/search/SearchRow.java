package io.foliumprism.query.search;

import io.foliumprism.model.Configuration;
import io.foliumprism.model.Repository;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.Service;
import io.foliumprism.model.SourceFile;
import io.foliumprism.model.SourceModule;
import io.foliumprism.model.Workspace;
import io.foliumprism.model.diagnostic.ModelDiagnostic;
import io.foliumprism.model.entity.Entity;
import io.foliumprism.model.entity.HttpMethods;
import io.foliumprism.model.evidence.SourceEvidence;
import io.foliumprism.model.graph.SemanticGraph;
import io.foliumprism.model.relation.Relation;
import io.foliumprism.model.symbol.Occurrence;
import io.foliumprism.model.symbol.Symbol;
import io.foliumprism.query.QueryControl;
import io.foliumprism.resolution.Decision;
import io.foliumprism.workspace.policy.DisclosurePolicy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 单项检索详情。仅选择记录字典中的公开摘要字段，原文和物理位置不进入检索结果
 */
final class SearchRow {

    private final SemanticGraph graph;
    private final QueryControl control;
    private final VisibleDetails details;
    private final Map<String, Object> row = new HashMap<>();

    SearchRow(SemanticGraph graph, QueryControl control) {
        this.graph = graph;
        this.control = control;
        details = new VisibleDetails(graph, control);
    }

    Map<String, Object> project(SemanticRecord record) {
        row.put("id", record.id());
        row.put("kind", record.fact().type().name());
        switch (record.fact()) {
            case Symbol symbol -> {
                row.putAll(symbol.data());
                declaration(symbol);
            }
            case Service service -> {
                field("service_key", service.serviceKey());
                field("environment", service.environment());
                row.put("names", names(service));
                reference("repository_id", service.repositoryId());
                row.put("module_ids", visibleIds(service.moduleIds()));
            }
            case Entity entity -> entity(entity);
            case SourceModule module -> {
                field("module_key", module.moduleKey());
                Map<String, ?> data = module.data();
                row.put("source_set", data.get("source_set"));
                row.put("language", data.get("language"));
                reference("repository_id", module.repositoryId());
            }
            case SourceFile file -> {
                Map<String, ?> data = file.data();
                row.put("file_kind", data.get("file_kind"));
                row.put("encoding", data.get("encoding"));
                reference("module_id", file.moduleId());
                reference("repository_id", file.repositoryId());
            }
            case Configuration config -> {
                row.put("key", config.data().get("key"));
                row.put("ordinal", config.ordinal());
                row.put("state", config.state().name());
                row.put("overridden_ids", visibleIds(config.overriddenIds()));
                if (reference("service_id", config.serviceId()) && config.publicValue() != null) {
                    field("public_value", config.publicValue());
                }
                if (config.fileId() != null) {
                    reference("file_id", config.fileId());
                }
            }
            case Occurrence site -> {
                row.putAll(site.data());
                reference("caller_id", site.callerId());
                reference("file_id", site.fileId());
            }
            case Decision decision -> decision(record.id(), decision);
            case Relation edge -> {
                row.put("relation_kind", edge.kind().name());
                row.put("from_id", edge.fromId());
                row.put("to_id", edge.toId());
                row.put("site_id", edge.siteId());
                row.put("state", edge.state().name());
                row.put("conditions", details.conditions(edge.conditions()));
                if (edge.decisionId() != null) {
                    row.put("decision_id", edge.decisionId());
                }
            }
            case Workspace workspace -> field("name", workspace.name());
            case Repository repo -> {
                row.putAll(repo.data());
                if (DisclosurePolicy.restrictedMapping("value", repo.repoKey())) {
                    row.remove("repo_key");
                }
            }
            case SourceEvidence source -> {
                row.putAll(source.data());
                if (DisclosurePolicy.sensitive(source.role())) {
                    row.remove("role");
                }
            }
            case ModelDiagnostic diagnostic -> row.putAll(diagnostic.data());
            default -> throw new IllegalArgumentException("缺少对应的检索投影");
        }
        row.put("diagnostics", details.diagnostics(record.id()));
        row.put("source_evidence_ids", details.evidenceIds(record.id()));
        return Collections.unmodifiableMap(row);
    }

    /**
     * 判定可无投影边。仅返回同一判定与可见目标对应的边，保留完整范围上的原始状态
     */
    private void decision(String id, Decision decision) {
        row.put("subject_id", decision.subjectId());
        row.put("predicate", decision.predicate().name());
        row.put("context_key", decision.contextKey());
        row.put("state", decision.state().name());
        row.put("reason", decision.reason());
        row.put("complete", decision.complete());
        row.put("options", details.options(decision));
        List<String> edges = new ArrayList<>();
        for (Relation edge : graph.outgoing(decision.subjectId(), decision.predicate())) {
            control.visitEdge();
            if (id.equals(edge.decisionId()) && control.visible(edge.toId())) {
                String edgeId = edge.id(graph.version().workspace());
                if (control.visible(edgeId)) {
                    edges.add(edgeId);
                }
            }
        }
        row.put("relation_ids", List.copyOf(edges));
    }

    private void declaration(Symbol symbol) {
        row.put("qualified_signature", GraphSearch.signature(symbol));
        row.put("binding", symbol.binding().name());
        reference("file_id", symbol.fileId());
        if (reference("module_id", symbol.moduleId())) {
            SourceModule module = (SourceModule) graph.get(symbol.moduleId()).fact();
            reference("repository_id", module.repositoryId());
        }
    }

    private void entity(Entity entity) {
        row.put("kind", entity.kind().name());
        row.put("slot", entity.slot());
        if (reference("owner_id", entity.ownerId())) {
            declaration((Symbol) graph.get(entity.ownerId()).fact());
        }
        if (entity.serviceId() != null && reference("service_id", entity.serviceId())) {
            row.put("service_names", names((Service) graph.get(entity.serviceId()).fact()));
        }
        switch (entity.kind()) {
            case CONTROLLER -> {
                row.put("stereotype", entity.stereotype());
                row.put("prefix", entity.prefix());
            }
            case HTTP_ENDPOINT -> reference("controller_id", entity.controllerId());
            case FEIGN_CLIENT -> {
                field("name_ref", entity.nameRef());
                row.put("prefix", entity.prefix());
                row.put("address_kind", entity.addressKind().name());
                if (!entity.contextKey().equals(entity.ownerId())) {
                    field("context_key", entity.contextKey());
                } else if (row.containsKey("owner_id")) {
                    row.put("context_key", entity.contextKey());
                }
                row.put("config_ids", visibleIds(entity.configIds()));
            }
            case FEIGN_REQUEST -> {
                if (reference("client_id", entity.clientId())) {
                    field("target_ref", entity.targetRef());
                    Entity client = (Entity) graph.get(entity.clientId()).fact();
                    row.put("address_kind", client.addressKind().name());
                }
            }
        }
        HttpMethods methods = entity.methods();
        if (methods != null) {
            row.put("methods", Map.of("mode", methods.mode().name(), "values", methods.values()));
            row.put("path", entity.fullPath());
            row.put("path_parts", entity.pathParts());
            row.put("conditions", details.conditions(entity.conditions()));
        }
    }

    private static List<String> names(Service service) {
        return service.names().stream().filter(name -> !DisclosurePolicy.restrictedMapping("value", name)).toList();
    }

    private void field(String key, String value) {
        if (value == null || !DisclosurePolicy.restrictedMapping("value", value)) {
            row.put(key, value);
        }
    }

    private boolean reference(String field, String id) {
        if (control.visible(id)) {
            row.put(field, id);
            return true;
        }
        row.remove(field);
        return false;
    }

    private List<String> visibleIds(List<String> ids) {
        return ids.stream().filter(control::visible).toList();
    }
}
