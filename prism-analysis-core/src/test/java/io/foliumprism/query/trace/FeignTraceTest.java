package io.foliumprism.query.trace;

import io.foliumprism.api.query.TraceQuery;
import io.foliumprism.identity.CanonicalJson;
import io.foliumprism.identity.StableIds;
import io.foliumprism.model.*;
import io.foliumprism.model.entity.Condition;
import io.foliumprism.model.entity.Entity;
import io.foliumprism.model.entity.HttpMethods;
import io.foliumprism.model.evidence.EvidenceSource;
import io.foliumprism.model.evidence.SourceEvidence;
import io.foliumprism.model.relation.Relation;
import io.foliumprism.model.symbol.Symbol;
import io.foliumprism.resolution.Option;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.foliumprism.model.enums.RelationKind.*;
import static io.foliumprism.model.symbol.enums.Binding.VERIFIED;
import static io.foliumprism.model.symbol.enums.SymbolKind.*;
import static io.foliumprism.query.trace.TraceFacts.SLOT;
import static io.foliumprism.resolution.enums.Verdict.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 两仓人工事实，服务依赖人工绑定，同路径的 POST 映射只能用于解释排除依据
 */
class FeignTraceTest {

    @Test
    void tracesTheSameHttpMatchAndServiceDecisionInBothDirections() throws Exception {
        TraceFacts facts = new TraceFacts();
        SemanticRecord type = facts.add(new Symbol(facts.module.id(), facts.file.id(), TYPE,
                "<default>", "Client", List.of(), VERIFIED));
        SemanticRecord client = facts.add(Entity.client(type.id(), SLOT, "products", "/products", List.of()));
        SemanticRecord method = facts.method("find");
        SemanticRecord call = facts.call(facts.method("load"), 0, method);
        SemanticRecord request = facts.add(Entity.request(method.id(), SLOT, client.id(), "products",
                HttpMethods.of("GET"), List.of("/products"), List.of()));
        SemanticRecord mapping = facts.evidence(request, "void find()");
        facts.add(Relation.structure(DECLARES_REQUEST, method.id(), request.id(), request.id()), Basis.direct(mapping));

        SemanticRecord repo = facts.add(new Repository("target", "DIRECTORY", null, null));
        SemanticRecord module = facts.add(new SourceModule(repo.id(), "app", List.of("src")));
        Service target = new Service(repo.id(), "app", List.of(module.id()), List.of("products"), "local");
        String targetId = target.id(facts.version.workspace());
        SemanticRecord binding = facts.add(SourceEvidence.manual(targetId, "binding", 0, "target", "products",
                CanonicalJson.hash(List.of("target", "products"))));
        SemanticRecord config = facts.add(Configuration.binding(targetId, "target", "products"), Basis.direct(binding));
        SemanticRecord service = facts.add(target, Basis.derive("service", "1", List.of(), List.of(config)));
        facts.add(Relation.structure(CONFIGURES, config.id(), service.id(), config.id()), Basis.direct(binding));
        SemanticRecord selected = facts.decide(request, TARGET_SERVICE, "BINDING",
                List.of(new Option(targetId, ACCEPT, List.of("BINDING"), List.of(binding.id()))),
                List.of(mapping, binding), List.of(request, service));

        String path = "src/Api.java";
        EvidenceSource source = EvidenceSource.javaSource(StableIds.file(facts.version.workspace(), repo.id(), path),
                UTF_8.encode("class Api { void read() {} void save() {} }"));
        SemanticRecord file = facts.add(new SourceFile(repo.id(), module.id(), path, source.fingerprint()));
        SemanticRecord api = facts.add(new Symbol(module.id(), file.id(), TYPE, "<default>", "Api", List.of(), VERIFIED));
        SemanticRecord controller = facts.add(Entity.controller(api.id(), SLOT, targetId, "RestController", "/products"));
        SemanticRecord read = facts.add(new Symbol(module.id(), file.id(), METHOD, "Api", "read", List.of(), VERIFIED));
        SemanticRecord save = facts.add(new Symbol(module.id(), file.id(), METHOD, "Api", "save", List.of(), VERIFIED));
        SemanticRecord get = facts.add(source.evidence(read.id(), "mapping", 0, 17, 21));
        SemanticRecord post = facts.add(source.evidence(save.id(), "mapping", 0, 32, 36));
        Condition condition = new Condition("HEADER.X-Mode", "=", "detail", true, get.id());
        SemanticRecord a = facts.add(Entity.endpoint(read.id(), SLOT, controller.id(), targetId, HttpMethods.of("GET"),
                List.of("/products"), List.of(condition)));
        SemanticRecord p = facts.add(Entity.endpoint(save.id(), SLOT, controller.id(), targetId, HttpMethods.of("POST"),
                List.of("/products"), List.of()));
        facts.add(Relation.structure(HANDLED_BY, a.id(), read.id(), a.id()), Basis.direct(get));
        facts.add(Relation.structure(HANDLED_BY, p.id(), save.id(), p.id()), Basis.direct(post));
        facts.decide(request, HTTP_MATCH, "UNKNOWN_HEADER", List.of(
                new Option(a.id(), POSSIBLE, List.of("UNKNOWN_HEADER"), List.of(get.id())),
                new Option(p.id(), EXCLUDE, List.of("METHOD"), List.of(post.id()))),
                List.of(mapping, get, post), List.of(request, a, p, selected));

        List<Map<String, Object>> forward = facts.trace(call, false, 4);
        assertEquals(List.of("JAVA_CALL", "DECLARES_REQUEST", "HTTP_MATCH", "TARGET_SERVICE", "HANDLED_BY"),
                forward.stream().map(row -> row.get("kind")).toList());
        assertEquals(read.id(), forward.getLast().get("to_id"));
        Map<String, Object> http = forward.get(2);
        assertEquals("CANDIDATE", http.get("state"));
        assertEquals(List.of(condition.tuple()), http.get("conditions"));
        assertEquals(a.id(), http.get("to_id"));
        assertTrue(((List<?>) http.get("options")).contains(Map.of("target_id", p.id(), "verdict", "EXCLUDE",
                "reasons", List.of("METHOD"), "source_evidence_ids", List.of(post.id()))));
        Map<?, ?> identity = (Map<?, ?>) http.get("service_decision");
        assertEquals(selected.id(), identity.get("decision_id"));
        assertEquals(List.of(config.id()), identity.get("config_ids"));
        assertEquals("BINDING", identity.get("reason"));
        assertEquals("RESOLVED", identity.get("state"));
        assertEquals("CANDIDATE", forward.getLast().get("path_state"));
        List<Map<String, Object>> reverse = facts.trace(read, true, 5);
        assertEquals(List.of("HANDLED_BY", "HTTP_MATCH", "DECLARES_REQUEST", "JAVA_CALL", "CONTAINS"),
                reverse.stream().map(row -> row.get("kind")).toList());
        assertEquals(http.get("id"), reverse.get(1).get("id"));
        assertEquals(identity, reverse.get(1).get("service_decision"));
        assertEquals(call.id(), reverse.getLast().get("site_id"));
        assertEquals("CANDIDATE", reverse.getLast().get("path_state"));
        assertTrue(facts.trace(new TraceQuery(p.id(), true, 1, Set.of(HTTP_MATCH), Set.of())).isEmpty());
        assertEquals(List.of("CONFIGURES", "TARGET_SERVICE"), facts.trace(service, true, 1).stream()
                .map(row -> row.get("kind")).toList());

        facts.hidden = Set.of(get.id(), selected.id(), p.id());
        Map<String, Object> restricted = facts.trace(a, true, 1).getFirst();
        assertFalse(restricted.containsKey("service_decision"));
        assertFalse(restricted.toString().contains("detail"));
        assertFalse(restricted.toString().contains(get.id()));
        assertFalse(restricted.toString().contains(p.id()));
        assertEquals("CANDIDATE", restricted.get("state"));
    }
}
