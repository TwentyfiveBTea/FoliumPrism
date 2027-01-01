package io.foliumprism.query.search;

import io.foliumprism.api.query.SearchQuery;
import io.foliumprism.api.query.enums.QueryStatus;
import io.foliumprism.api.query.exception.QueryException;
import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.identity.CanonicalJson;
import io.foliumprism.model.Basis;
import io.foliumprism.model.Configuration;
import io.foliumprism.model.ModelVersion;
import io.foliumprism.model.Repository;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.Service;
import io.foliumprism.model.SourceFile;
import io.foliumprism.model.SourceModule;
import io.foliumprism.model.Workspace;
import io.foliumprism.model.entity.Condition;
import io.foliumprism.model.entity.Entity;
import io.foliumprism.model.entity.HttpMethods;
import io.foliumprism.model.entity.enums.AddressKind;
import io.foliumprism.model.enums.RelationKind;
import io.foliumprism.model.evidence.EvidenceSource;
import io.foliumprism.model.evidence.SourceEvidence;
import io.foliumprism.model.graph.SemanticGraph;
import io.foliumprism.model.relation.Relation;
import io.foliumprism.model.symbol.Occurrence;
import io.foliumprism.model.symbol.Symbol;
import io.foliumprism.model.symbol.enums.Binding;
import io.foliumprism.model.symbol.enums.SymbolKind;
import io.foliumprism.resolution.Decision;
import io.foliumprism.resolution.Option;
import io.foliumprism.resolution.enums.Verdict;
import io.foliumprism.workspace.input.FileFingerprint;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class GraphSearchTest {

    private static final String SOURCE = "class Products { void find(long id) { unknown(); } }";
    private final ModelVersion version = new ModelVersion(UUID.randomUUID(), "0".repeat(64));
    private final SemanticRecord repo = version.record(new Repository("shop", "DIRECTORY", null, null));
    private final SemanticRecord module = version.record(new SourceModule(repo.id(), "app", List.of("hidden/src")));
    private final SemanticRecord file = version.record(new SourceFile(repo.id(), module.id(),
            "hidden/src/Products.java", FileFingerprint.javaSource(StandardCharsets.UTF_8.encode(SOURCE))));
    private final SemanticRecord type = version.record(new Symbol(module.id(), file.id(), SymbolKind.TYPE,
            "sample", "Products", List.of(), Binding.VERIFIED));
    private final SemanticRecord method = method("long");
    private final SemanticRecord service = service("app");
    private final List<SemanticRecord> facts = new ArrayList<>(List.of(version.record(new Workspace("shop")),
            repo, module, file, type, method, service));

    @Test
    void searchCannotRevealRestrictedBindingOrRoleAndSupportsFullServiceName() {
        String restricted = "token-private-value";
        String longest = "a".repeat(8192);
        SemanticRecord custom = version.record(new Service(repo.id(), "other", List.of(module.id()),
                List.of(restricted, longest), "test"));
        SemanticRecord manual = version.record(SourceEvidence.manual(custom.id(), "apiKey", 0, "shop",
                restricted, version.inputId()));
        SemanticRecord config = version.record(Configuration.binding(custom.id(), "shop", restricted),
                Basis.direct(manual));
        facts.addAll(List.of(custom, manual, config));
        SemanticGraph graph = graph();
        assertFalse(results(graph, SearchQuery.byId(manual.id())).toString().contains("apiKey"));
        assertFalse(results(graph, SearchQuery.byId(config.id())).toString().contains(restricted));
        assertFalse(results(graph, SearchQuery.byId(custom.id())).toString().contains(restricted));
        for (String value : List.of(restricted, "token-absent")) {
            SearchQuery query = new SearchQuery(null, "SERVICE", value, null, null);
            assertEquals(QueryStatus.DENIED, assertThrows(QueryException.class, () -> results(graph, query)).status());
        }
        assertEquals(List.of(custom.id()), ids(results(graph, new SearchQuery(null, "SERVICE", longest, null, null))));
    }

    @Test
    void matchesOnlyQualifiedErasedSignaturesAndDistinguishesSameNamedServices() {
        SemanticRecord overload = method("java.lang.String");
        SemanticRecord other = service("other");
        facts.addAll(List.of(overload, other));
        SemanticGraph graph = graph();
        SearchQuery query = new SearchQuery(null, "SYMBOL", null, null, "sample.Products.find(long)");
        List<Map<String, Object>> hit = results(graph, query);
        assertEquals(List.of(method.id()), ids(hit));
        assertEquals(query.signature(), hit.getFirst().get("qualified_signature"));
        assertEquals(hit, results(graph, SearchQuery.byId(method.id())));
        for (String invalid : List.of("find(long)", "sample.products.find(long)", "sample.Products.find(.*)")) {
            assertTrue(results(graph, new SearchQuery(null, null, null, null, invalid)).isEmpty());
        }
        List<Map<String, Object>> services = results(graph, new SearchQuery(null, "SERVICE", "Items", null, null));
        assertEquals(List.of(service.id(), other.id()).stream().sorted().toList(), ids(services));
        assertEquals(Set.of("app", "other"), Set.of(services.getFirst().get("service_key"),
                services.getLast().get("service_key")));
        assertTrue(results(graph, new SearchQuery(null, "SERVICE", "items", null, null)).isEmpty());
        assertTrue(results(graph, new SearchQuery(null, "SERVICE", "app", null, null)).isEmpty());
    }

    @Test
    void intersectsServiceTemplateAndSignatureWithoutCollapsingMethodsOrRequiringCalls() {
        SemanticRecord controller = version.record(Entity.controller(type.id(), List.of(0, 0), service.id(),
                "RestController", "/items"));
        facts.add(controller);
        List<HttpMethods> methods = List.of(HttpMethods.of("GET"), HttpMethods.of("POST"),
                HttpMethods.any(), HttpMethods.unknown());
        for (int index = 0; index < methods.size(); index++) {
            facts.add(version.record(Entity.endpoint(method.id(), List.of(index, 0), controller.id(), service.id(),
                    methods.get(index), List.of("/items", "/{sku}"), List.of())));
        }
        SemanticGraph graph = graph();
        String signature = "sample.Products.find(long)";
        SearchQuery query = new SearchQuery(null, "HTTP_ENDPOINT", "Items", "/items/{sku}", signature);
        List<Map<String, Object>> rows = results(graph, query);
        assertEquals(4, rows.size());
        assertEquals(List.of("ANY", "SET", "SET", "UNKNOWN"), rows.stream()
                .map(row -> ((Map<?, ?>) row.get("methods")).get("mode").toString()).sorted().toList());
        assertTrue(rows.stream().anyMatch(row -> Map.of("mode", "SET", "values", List.of("GET"))
                .equals(row.get("methods"))));
        assertTrue(rows.stream().anyMatch(row -> Map.of("mode", "SET", "values", List.of("POST"))
                .equals(row.get("methods"))));
        for (Map<String, Object> row : rows) {
            assertEquals("HTTP_ENDPOINT", row.get("kind"));
            assertEquals("/items/{sku}", row.get("path"));
            assertEquals(signature, row.get("qualified_signature"));
            assertEquals(controller.id(), row.get("controller_id"));
            assertEquals(service.id(), row.get("service_id"));
            assertEquals(List.of("Items"), row.get("service_names"));
        }
        assertEquals(5, results(graph, SearchQuery.byKind("ENTITY")).size());
        assertEquals("RestController", results(graph, SearchQuery.byKind("CONTROLLER")).getFirst().get("stereotype"));
        assertEquals(rows, results(graph, new SearchQuery(null, null, null, "/items/{sku}", null)));
        for (String path : List.of("/items/{id}", "/Items/{sku}", "/items/{sku}/", "/items/5")) {
            assertTrue(results(graph, new SearchQuery(null, null, null, path, null)).isEmpty());
        }
        assertTrue(results(graph, new SearchQuery(null, null, "other", query.path(), signature)).isEmpty());
        assertTrue(results(graph, new SearchQuery(null, null, "Items", query.path(), "find(long)")).isEmpty());
        assertTrue(results(graph, query, service.id()).isEmpty());
        assertTrue(results(graph, query, method.id()).isEmpty());
    }

    @Test
    void distinguishesDeclaredFeignNamesFromServiceAddressesAndLookupTargets() {
        for (AddressKind address : AddressKind.values()) {
            SemanticRecord client = version.record(Entity.client(type.id(), List.of(address.ordinal(), 0),
                    "Items", address, type.id(), "/items", List.of()));
            facts.add(client);
            facts.add(version.record(Entity.request(method.id(), List.of(address.ordinal(), 0), client.id(), "Items",
                    HttpMethods.of("GET"), List.of("/items", "{id}"), List.of())));
        }
        SemanticGraph graph = graph();
        assertEquals(3, results(graph, SearchQuery.byKind("FEIGN_CLIENT")).size());
        assertEquals(3, results(graph, SearchQuery.byKind("FEIGN_REQUEST")).size());
        SearchQuery clientQuery = new SearchQuery(null, "FEIGN_CLIENT", "Items", null, null);
        Map<String, Object> client = results(graph, clientQuery).getFirst();
        assertEquals("Items", client.get("name_ref"));
        assertEquals("SERVICE", client.get("address_kind"));
        SearchQuery requestQuery = new SearchQuery(null, "FEIGN_REQUEST", "Items", "/items/{id}",
                "sample.Products.find(long)");
        List<Map<String, Object>> rows = results(graph, requestQuery);
        assertEquals(1, rows.size());
        assertEquals(client.get("id"), rows.getFirst().get("client_id"));
        assertEquals("Items", rows.getFirst().get("target_ref"));
    }

    @Test
    void keepsFieldsAndUnresolvedDeclarationsSeparateIncludingStructuralOrigins() {
        SemanticRecord field = version.record(new Symbol(module.id(), file.id(), SymbolKind.FIELD,
                "sample.Products", "sku", List.of(), Binding.SYNTAX_ONLY));
        facts.add(field);
        for (int index = 0; index < 3; index++) {
            facts.add(version.record(new Symbol(module.id(), file.id(), SymbolKind.METHOD, "sample.Products",
                    "get", List.of("?"), index == 0 ? Binding.INCOMPLETE : Binding.CONFLICT, List.of(index))));
        }
        SemanticGraph graph = graph();
        List<Map<String, Object>> rows = results(graph, new SearchQuery(null, "SYMBOL", null, null,
                "sample.Products.get(?)"));
        assertEquals(3, ids(rows).stream().distinct().count());
        assertEquals(List.of("CONFLICT", "CONFLICT", "INCOMPLETE"),
                rows.stream().map(row -> row.get("binding").toString()).sorted().toList());
        assertEquals(3, rows.stream().map(row -> row.get("declaration_path")).distinct().count());
        Map<String, Object> detail = results(graph, SearchQuery.byId(field.id())).getFirst();
        assertEquals("FIELD", detail.get("symbol_kind"));
        assertEquals("sample.Products.sku", detail.get("qualified_signature"));
        assertEquals(repo.id(), detail.get("repository_id"));
        assertEquals(module.id(), detail.get("module_id"));
        assertEquals(file.id(), detail.get("file_id"));
        assertFalse(results(graph, SearchQuery.byId(field.id()), file.id()).toString().contains(file.id()));
    }

    @Test
    void returnsUnresolvedDecisionsWithDiagnosticsAndDirectEvidenceWithoutFilePaths() throws Exception {
        SemanticRecord site = version.record(new Occurrence(method.id(), file.id(),
                List.of(new Occurrence.Step("statement", 0)), 0,
                new Occurrence.Reference("?", "unknown", List.of(), "MISSING_DEPENDENCY")));
        EvidenceSource source = EvidenceSource.javaSource(file.id(), StandardCharsets.UTF_8.encode(SOURCE));
        int offset = SOURCE.indexOf("unknown");
        SemanticRecord location = version.record(source.evidence(site.id(), "call", 0, offset, offset + 7));
        SemanticRecord edge = version.record(Relation.structure(RelationKind.CONTAINS, method.id(), site.id(),
                site.id()), Basis.direct(location));
        Decision unresolved = Decision.resolve(site.id(), RelationKind.JAVA_CALL, List.of("direct", List.of(0, 0)),
                false, "MISSING_DEPENDENCY", List.of(), TaskBudget.defaults());
        SemanticRecord decision = version.record(unresolved, Basis.derive("test", "1", List.of(location), List.of(site)));
        facts.addAll(List.of(site, location, edge, decision));
        SemanticGraph graph = graph();
        Map<String, Object> detail = results(graph, SearchQuery.byId(decision.id())).getFirst();
        assertEquals("UNRESOLVED", detail.get("state"));
        assertEquals(List.of(), detail.get("relation_ids"));
        assertEquals("MISSING_DEPENDENCY", detail.get("reason"));
        assertEquals(List.of(), detail.get("options"));
        assertEquals(List.of(location.id()), detail.get("source_evidence_ids"));
        assertTrue(detail.get("diagnostics").toString().contains("MISSING_DEPENDENCY"));
        assertEquals("CONTAINS", results(graph, SearchQuery.byId(edge.id())).getFirst().get("relation_kind"));
        assertEquals(site.id(), results(graph, SearchQuery.byId(location.id())).getFirst().get("owner_id"));
        assertTrue(results(graph, SearchQuery.byId(location.id()), site.id()).isEmpty());
        assertTrue(results(graph, SearchQuery.byId(edge.id()), method.id()).isEmpty());
        assertTrue(results(graph, SearchQuery.byId(decision.id()), site.id()).isEmpty());
        assertTrue(results(graph, SearchQuery.byKind("DIAGNOSTIC"), decision.id()).isEmpty());
        for (SemanticRecord record : facts) {
            Map<String, Object> row = results(graph, SearchQuery.byId(record.id())).getFirst();
            assertDoesNotThrow(() -> CanonicalJson.bytes(row));
            assertFalse(row.toString().contains("hidden/"));
            assertFalse(row.toString().contains(SOURCE));
        }
    }

    @Test
    void preservesConflictAfterFilteringCandidatesAndDoesNotExposeHiddenEvidence() throws Exception {
        SemanticRecord client = version.record(Entity.client(type.id(), List.of(0, 0), "Items", "", List.of()));
        SemanticRecord request = version.record(Entity.request(method.id(), List.of(0, 0), client.id(), "Items",
                HttpMethods.of("GET"), List.of("/items"), List.of()));
        EvidenceSource source = EvidenceSource.javaSource(file.id(), StandardCharsets.UTF_8.encode(SOURCE));
        SemanticRecord site = version.record(source.evidence(request.id(), "request", 0, 0, 5));
        SemanticRecord selected = version.record(SourceEvidence.manual(service.id(), "binding", 0, "shop", "Items",
                version.inputId()));
        SemanticRecord config = version.record(Configuration.binding(service.id(), "shop", "Items"),
                Basis.direct(selected));
        Option option = new Option(service.id(), Verdict.DISPUTED, List.of("CONFLICT"), List.of(selected.id()));
        Decision conflict = Decision.resolve(request.id(), RelationKind.TARGET_SERVICE, List.of("name", List.of(0, 0)),
                true, "CONFLICT", List.of(option), TaskBudget.defaults());
        SemanticRecord decision = version.record(conflict, Basis.derive("test", "1",
                List.of(site, selected), List.of(request, service)));
        facts.addAll(List.of(client, request, site, selected, config, decision));
        SemanticGraph graph = graph();
        SearchQuery query = SearchQuery.byId(decision.id());
        Map<String, Object> detail = results(graph, query).getFirst();
        assertEquals("CONFLICT", detail.get("state"));
        assertEquals(1, ((List<?>) detail.get("relation_ids")).size());
        assertTrue(detail.get("options").toString().contains("DISPUTED"));
        assertTrue(detail.get("options").toString().contains(selected.id()));
        assertEquals("Items", results(graph, SearchQuery.byId(config.id())).getFirst().get("public_value"));
        Map<String, Object> restricted = results(graph, query, service.id()).getFirst();
        assertEquals("CONFLICT", restricted.get("state"));
        assertEquals(List.of(), restricted.get("options"));
        assertFalse(restricted.toString().contains(service.id()));
        assertFalse(restricted.toString().contains(selected.id()));
    }

    @Test
    void unknownPathsNeverMatchTheRootAndHiddenOwnersCannotSupplySignatures() throws Exception {
        SemanticRecord controller = version.record(Entity.controller(type.id(), List.of(0, 0), service.id(),
                "Controller", ""));
        EvidenceSource source = EvidenceSource.javaSource(file.id(), StandardCharsets.UTF_8.encode(SOURCE));
        SemanticRecord location = version.record(source.evidence(method.id(), "request", 0, 0, 5));
        Condition unknown = new Condition("PATH", "UNKNOWN", null, false, location.id());
        SemanticRecord endpoint = version.record(Entity.endpoint(method.id(), List.of(0, 0), controller.id(),
                service.id(), HttpMethods.unknown(), List.of(""), List.of(unknown)), Basis.direct(location));
        facts.addAll(List.of(controller, location, endpoint));
        SemanticGraph graph = graph();
        assertTrue(results(graph, new SearchQuery(null, null, null, "/", null)).isEmpty());
        Map<String, Object> row = results(graph, SearchQuery.byId(endpoint.id()), method.id()).getFirst();
        assertNull(row.get("path"));
        assertFalse(row.containsKey("qualified_signature"));
        assertFalse(row.toString().contains(method.id()));
        assertFalse(row.toString().contains(location.id()));
        assertEquals(List.of(), row.get("source_evidence_ids"));
    }

    @Test
    void cursorsDoNotCacheAccessOrGrowWithResults() {
        for (int index = 0; index < 24; index++) {
            facts.add(service("store" + index));
        }
        SemanticGraph graph = graph();
        SearchQuery query = SearchQuery.byKind("SERVICE");
        List<Object> all = ids(results(graph, query));
        GraphSearch cursor = new GraphSearch(graph, query);
        long retained = cursor.retainedBytes();
        assertTrue(retained > 0);
        assertEquals(all.getFirst(), cursor.next(new SearchAccess(Set.of())).get("id"));
        SearchAccess changed = new SearchAccess(Set.of(all.get(1).toString()));
        for (Object id : all.subList(2, all.size())) {
            assertEquals(id, cursor.next(changed).get("id"));
            assertEquals(retained, cursor.retainedBytes());
        }
        assertNull(cursor.next(changed));
    }

    private SemanticRecord service(String key) {
        return version.record(new Service(repo.id(), key, List.of(module.id()), List.of("Items"), "test"));
    }

    private SemanticRecord method(String argument) {
        return version.record(new Symbol(module.id(), file.id(), SymbolKind.METHOD, "sample.Products",
                "find", List.of(argument), Binding.VERIFIED));
    }

    private SemanticGraph graph() {
        return SemanticGraph.build(version, facts, TaskBudget.defaults(), () -> {});
    }

    private static List<Object> ids(List<Map<String, Object>> rows) {
        return rows.stream().map(row -> row.get("id")).toList();
    }

    private static List<Map<String, Object>> results(SemanticGraph graph, SearchQuery query, String... hidden) {
        GraphSearch search = new GraphSearch(graph, query);
        SearchAccess control = new SearchAccess(Set.of(hidden));
        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, Object> row;
        while ((row = search.next(control)) != null) {
            rows.add(row);
        }
        assertNull(search.next(control));
        return rows;
    }
}
