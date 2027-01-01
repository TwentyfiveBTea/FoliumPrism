package io.foliumprism.workspace.access;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.enums.ResourceLimit;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.application.task.exception.TaskException;
import io.foliumprism.identity.StableIds;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.entity.Entity;
import io.foliumprism.model.entity.HttpMethods;
import io.foliumprism.model.entity.enums.AddressKind;
import io.foliumprism.model.entity.enums.EntityKind;
import io.foliumprism.model.enums.RecordType;
import io.foliumprism.model.enums.RelationKind;
import io.foliumprism.model.evidence.EvidenceSource;
import io.foliumprism.model.evidence.EvidenceSource.Location;
import io.foliumprism.model.evidence.SourceEvidence;
import io.foliumprism.model.graph.SemanticGraph;
import io.foliumprism.model.relation.Relation;
import io.foliumprism.model.symbol.enums.Binding;
import io.foliumprism.model.symbol.enums.SymbolKind;
import io.foliumprism.workspace.access.WorkspaceDiscovery.Source;
import io.foliumprism.workspace.access.WorkspaceDiscovery.Survey;
import io.foliumprism.workspace.configuration.WorkspaceDescription;
import io.foliumprism.workspace.discovery.DiscoveryInventory.Coverage;
import io.foliumprism.workspace.discovery.DiscoveryResult;
import io.foliumprism.workspace.discovery.DiscoveryResult.File;
import io.foliumprism.workspace.discovery.DiscoveryResult.Project;
import io.foliumprism.workspace.enums.ConfigCoverage;
import io.foliumprism.workspace.enums.DiscoveryReason;
import io.foliumprism.workspace.enums.Inclusion;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.git.GitState;
import io.foliumprism.workspace.input.FileFingerprint;
import io.foliumprism.workspace.input.InputManifest;
import io.foliumprism.workspace.input.JavaFacts;
import io.foliumprism.workspace.input.JavaFacts.Annotation;
import io.foliumprism.workspace.input.JavaFacts.Attribute;
import io.foliumprism.workspace.input.JavaFacts.Call;
import io.foliumprism.workspace.input.JavaFacts.Declaration;
import io.foliumprism.workspace.input.JavaFacts.Step;
import io.foliumprism.workspace.input.JavaFacts.Target;
import io.foliumprism.workspace.project.ProjectIndex;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static io.foliumprism.model.entity.enums.EntityKind.*;
import static io.foliumprism.model.enums.RecordType.*;
import static io.foliumprism.model.enums.RelationKind.*;
import static io.foliumprism.resolution.enums.State.CANDIDATE;
import static io.foliumprism.resolution.enums.State.RESOLVED;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 从固定的声明与属性位置核对工程内的 Feign 契约，调用点与目标服务分别提供
 */
class FeignProjectTest {

    private static final UUID WORKSPACE = UUID.fromString("00000000-0000-4000-8000-000000000001");
    private static final Project ORDERS = new Project(1, "orders", "app", "src/main/java");
    private static final Project PRODUCTS = new Project(2, "products", "app", "src/main/java");
    private static final String PATH = "src/main/java/Catalog.java";
    private static final String FILE_ID = StableIds.file(WORKSPACE, StableIds.repository(WORKSPACE, "orders"), PATH);
    private static final String TARGET_ID = StableIds.file(WORKSPACE, StableIds.repository(WORKSPACE, "products"), PATH);
    private static final String CLIENT = "@FeignClient(value=\"products\", contextId=\"inventory\", path=\"/products\")";
    private static final String GET = "@GetMapping(\"/{id}\")";

    private String text;
    private EvidenceSource source;

    @Test
    void unusedContractKeepsTheClientItsMethodAndTheMappingEvidence() throws Exception {
        SemanticGraph graph = build(CLIENT, GET).graph();
        assertEquals(0, graph.count(OCCURRENCE));
        assertEquals(1, entities(graph, FEIGN_CLIENT).size());
        SemanticRecord client = entities(graph, FEIGN_CLIENT).getFirst();
        SemanticRecord request = entities(graph, FEIGN_REQUEST).getFirst();
        Entity item = (Entity) request.fact();
        assertEquals(client.id(), item.clientId());
        assertEquals(List.of(1, 0), item.slot());
        assertEquals(List.of("/products", "/{id}"), item.pathParts());
        assertEquals(HttpMethods.of("GET"), item.methods());
        assertFalse(item.uncertain());
        Relation edge = graph.incoming(request.id(), DECLARES_REQUEST).getFirst();
        assertEquals(List.of(edge), graph.outgoing(item.ownerId(), DECLARES_REQUEST));
        List<String> evidence = graph.sources(edge.id(WORKSPACE)).stream().map(record -> {
            SourceEvidence location = (SourceEvidence) record.fact();
            return text.substring(location.range().startUtf16(), location.range().endUtf16());
        }).toList();
        assertTrue(evidence.containsAll(List.of(CLIENT, GET, "\"products\"", "\"/products\"", "\"/{id}\"",
                "Catalog", "void read()", "import org.springframework.cloud.openfeign.FeignClient;")));
    }

    @Test
    void clientAliasesNeverUseContextAsTheTargetOrAnAddressAsFallback() throws Exception {
        Entity client = client(build(CLIENT, GET).graph());
        assertEquals("products", client.nameRef());
        assertEquals("inventory", client.contextKey());
        assertEquals("/products", client.prefix());
        assertEquals(AddressKind.SERVICE, client.addressKind());
        Entity same = client(build("@FeignClient(name=\"products\", value=\"products\")", GET).graph());
        assertEquals("products", same.nameRef());
        SemanticGraph conflict = build("@FeignClient(name=\"products\", value=\"other\")", GET).graph();
        assertTrue(client(conflict).nameRef().startsWith("${"));
        assertTrue(conflict.diagnosticCounts().containsKey(TaskCode.BINDING_CONFLICT));
        assertEquals("${catalog.name}", client(build("@FeignClient(\"${catalog.name}\")", GET).graph()).nameRef());
        assertEquals("${***}", client(build("@FeignClient(CATALOG)", GET).graph()).nameRef());
        Entity unknown = client(build("@FeignClient(name=\"products\", url=URL)", GET).graph());
        assertEquals(AddressKind.UNKNOWN, unknown.addressKind());
        Entity direct = client(build("@FeignClient(name=\"products\", url=\"https://invalid.example\")", GET).graph());
        assertEquals(AddressKind.DIRECT, direct.addressKind());
        assertFalse(direct.data().toString().contains("invalid.example"));
    }

    @Test
    void differentContextsStillSelectTheSameServiceAndUnknownAliasesCannotSelectIt() throws Exception {
        String serviceId = null;
        for (String context : List.of("inventory", "shipping")) {
            JavaFacts client = clientFile(CLIENT.replace("inventory", context), GET, 0);
            SemanticGraph graph = ProjectIndex.build(prepare(client, true), TaskBudget.defaults(), () -> {}).graph();
            SemanticRecord request = entities(graph, FEIGN_REQUEST).getFirst();
            Relation target = graph.outgoing(request.id(), TARGET_SERVICE).getFirst();
            assertEquals(RESOLVED, target.state());
            assertEquals(context, client(graph).contextKey());
            if (serviceId != null) {
                assertEquals(serviceId, target.toId());
            }
            serviceId = target.toId();
        }
        for (String annotation : List.of("@FeignClient(name=NAME, value=\"products\")",
                "@FeignClient(name=\"products\", value=NAME)", "@FeignClient(name=\"products\", url=URL)",
                "@FeignClient(name=\"products\", url=\"https://invalid.example\")")) {
            JavaFacts client = clientFile(annotation, GET, 0);
            SemanticGraph graph = ProjectIndex.build(prepare(client, true), TaskBudget.defaults(), () -> {}).graph();
            String request = entities(graph, FEIGN_REQUEST).getFirst().id();
            assertTrue(graph.outgoing(request, TARGET_SERVICE).isEmpty());
            assertTrue(graph.outgoing(request, HTTP_MATCH).isEmpty());
        }
    }

    @Test
    void defaultMethodHasAnExplicitRuleWhileAnUnresolvedMethodRemainsUnknown() throws Exception {
        SemanticRecord implicit = entities(build(CLIENT, "@RequestMapping(\"/read\")").graph(), FEIGN_REQUEST).getFirst();
        assertEquals(HttpMethods.of("GET"), ((Entity) implicit.fact()).methods());
        assertTrue(implicit.basis().rules().contains(List.of("feign.default.get", "1")));
        Entity unknown = request("@RequestMapping(method=VERB)");
        assertEquals(HttpMethods.unknown(), unknown.methods());
        assertTrue(unknown.uncertain());
        for (String method : List.of("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS", "TRACE")) {
            Entity explicit = request("@RequestMapping(method=RequestMethod." + method + ")");
            assertEquals(HttpMethods.of(method), explicit.methods());
            assertFalse(explicit.uncertain());
        }
        assertEquals(HttpMethods.of("PUT"), request("@PutMapping(\"/read\")").methods());
        assertEquals(HttpMethods.of("DELETE"), request("@DeleteMapping(\"/read\")").methods());
        assertEquals(HttpMethods.of("PATCH"), request("@PatchMapping(\"/read\")").methods());
        assertEquals(HttpMethods.of("POST"), request("@PostMapping(\"/read\")").methods());
    }

    @Test
    void multiplePathsOrMethodsKeepDeclarationsWithoutProvingAValidContract() throws Exception {
        SemanticGraph graph = build(CLIENT, "@GetMapping({\"/read\", \"/list\"})").graph();
        List<SemanticRecord> requests = entities(graph, FEIGN_REQUEST);
        assertEquals(2, requests.size());
        assertEquals(List.of("/products/list", "/products/read"), requests.stream()
                .map(record -> ((Entity) record.fact()).fullPath()).sorted().toList());
        assertTrue(requests.stream().allMatch(record -> ((Entity) record.fact()).uncertain()));
        Entity both = request("@RequestMapping(method={RequestMethod.GET, RequestMethod.POST})");
        assertEquals(HttpMethods.of("POST", "GET"), both.methods());
        assertTrue(both.uncertain());
        Entity restricted = request("@GetMapping(headers=\"Authorization=hidden\")");
        assertTrue(restricted.uncertain());
        assertFalse(restricted.data().toString().contains("hidden"));
        Entity dynamic = (Entity) entities(build("@FeignClient(value=\"products\", path=PREFIX)", GET).graph(),
                FEIGN_REQUEST).getFirst().fact();
        assertNull(dynamic.fullPath());
    }

    @Test
    void selectedServiceIsReachableFromBothCallsWithTheBindingAndClientEvidence() throws Exception {
        SemanticGraph graph = ProjectIndex.build(pair(2), TaskBudget.defaults(), () -> {}).graph();
        String request = entities(graph, FEIGN_REQUEST).getFirst().id();
        String service = ((Entity) entities(graph, HTTP_ENDPOINT).getFirst().fact()).serviceId();
        Relation selected = graph.outgoing(request, TARGET_SERVICE).getFirst();
        assertEquals(service, selected.toId());
        assertEquals(RESOLVED, selected.state());
        assertEquals(List.of(selected), graph.incoming(service, TARGET_SERVICE));
        List<SourceEvidence> sources = graph.sources(selected.id(WORKSPACE)).stream()
                .map(source -> (SourceEvidence) source.fact()).toList();
        assertTrue(sources.stream().anyMatch(item -> FILE_ID.equals(item.fileId())));
        assertTrue(sources.stream().anyMatch(item -> "products".equals(item.location().get("service_name"))));
        String method = graph.incoming(request, DECLARES_REQUEST).getFirst().fromId();
        List<Relation> calls = graph.incoming(method, JAVA_CALL);
        assertEquals(2, calls.size());
        for (Relation call : calls) {
            assertEquals(RESOLVED, call.state());
            assertEquals(List.of(call), graph.outgoing(call.fromId(), JAVA_CALL));
            assertEquals(1, graph.incoming(call.fromId(), CONTAINS).size());
        }
    }

    @Test
    void httpMatchTracesBothMappingsAndTheTargetMethodWithoutInventingACall() throws Exception {
        SemanticGraph graph = ProjectIndex.build(pair(0), TaskBudget.defaults(), () -> {}).graph();
        String request = entities(graph, FEIGN_REQUEST).getFirst().id();
        SemanticRecord endpoint = entities(graph, HTTP_ENDPOINT).getFirst();
        String handler = ((Entity) endpoint.fact()).ownerId();
        assertEquals(0, graph.count(OCCURRENCE));
        assertEquals(endpoint.id(), graph.incoming(handler, HANDLED_BY).getFirst().fromId());
        Relation match = graph.incoming(endpoint.id(), HTTP_MATCH).getFirst();
        assertEquals(RESOLVED, match.state());
        assertEquals(List.of(match), graph.outgoing(request, HTTP_MATCH));
        assertEquals(match.decisionId(), graph.decisions(request, HTTP_MATCH).getFirst().id(WORKSPACE));
        List<SourceEvidence> sources = graph.sources(match.id(WORKSPACE)).stream()
                .map(record -> (SourceEvidence) record.fact()).toList();
        for (String file : List.of(FILE_ID, TARGET_ID)) {
            assertTrue(sources.stream().anyMatch(item -> file.equals(item.fileId()) && item.role().equals("mvc.annotation")));
        }
        assertTrue(sources.stream().anyMatch(item -> handler.equals(item.ownerId())));
        assertTrue(sources.stream().anyMatch(item -> "products".equals(item.location().get("service_name"))));
        SemanticGraph missing = build(CLIENT, GET).graph();
        assertEquals("MISSING_SOURCE", missing.decisions(request, TARGET_SERVICE).getFirst().reason());
        assertTrue(missing.outgoing(request, HTTP_MATCH).isEmpty());
    }

    @Test
    void unavailableSelectedRootCanHideASecondServiceWithTheSameName() throws Exception {
        ProjectInput input = prepare(clientFile(CLIENT, GET, 1), true, Set.of(), false, true);
        SemanticGraph graph = ProjectIndex.build(input, TaskBudget.defaults(), () -> {}).graph();
        String request = entities(graph, FEIGN_REQUEST).getFirst().id();
        for (RelationKind kind : List.of(TARGET_SERVICE, HTTP_MATCH)) {
            assertEquals(CANDIDATE, graph.outgoing(request, kind).getFirst().state());
            assertFalse(graph.decisions(request, kind).getFirst().complete());
            assertEquals("INCOMPLETE_SOURCE", graph.decisions(request, kind).getFirst().reason());
        }
    }

    @Test
    void coverageGapsOrFailedJavaFilesCannotProveThatTheVisibleHandlerIsUnique() throws Exception {
        ProjectInput truncated = prepare(clientFile(CLIENT, GET, 1), true, Set.of(DiscoveryReason.DEPTH), false);
        ProjectInput failed = prepare(clientFile(CLIENT, GET, 1), true, Set.of(), true);
        for (ProjectInput input : List.of(truncated, failed)) {
            ProjectIndex partial = ProjectIndex.build(input, TaskBudget.defaults(), () -> {});
            SemanticGraph graph = partial.graph();
            String request = entities(graph, FEIGN_REQUEST).getFirst().id();
            assertEquals(RESOLVED, graph.outgoing(request, TARGET_SERVICE).getFirst().state());
            assertEquals(CANDIDATE, graph.outgoing(request, HTTP_MATCH).getFirst().state());
            assertFalse(graph.decisions(request, HTTP_MATCH).getFirst().complete());
            assertEquals("INCOMPLETE_SOURCE", graph.decisions(request, HTTP_MATCH).getFirst().reason());
            assertEquals(2, partial.usableFileCount());
        }
    }

    @Test
    void failedAssembliesCannotReplaceTheOriginalGraphOrContaminateARebuild() throws Exception {
        ProjectInput input = pair(2);
        TaskBudget budget = TaskBudget.defaults();
        SemanticGraph initial = ProjectIndex.build(input, budget, () -> {}).graph();
        String request = entities(initial, FEIGN_REQUEST).getFirst().id();
        String method = initial.incoming(request, DECLARES_REQUEST).getFirst().fromId();
        String endpoint = initial.outgoing(request, HTTP_MATCH).getFirst().toId();
        TaskException cancelled = assertThrows(TaskException.class, () -> ProjectIndex.build(input, budget,
                new ProjectIndex.Progress() {

                    private boolean resolving;

                    @Override
                    public void module(int index) {
                        resolving = index == 0;
                    }

                    @Override
                    public void check() {
                        if (resolving) {
                            throw new TaskException(TaskCode.CANCELLED);
                        }
                    }
                }));
        assertEquals(TaskCode.CANCELLED, cancelled.code());
        TaskBudget limited = budget.with(ResourceLimit.RELATIONS, initial.count(RELATION) - 1);
        TaskException exhausted = assertThrows(TaskException.class, () -> ProjectIndex.build(input, limited, () -> {}));
        assertEquals(TaskCode.RESOURCE_LIMIT, exhausted.code());
        for (int count : List.of(1, 0)) {
            SemanticGraph rebuilt = ProjectIndex.build(pair(count), budget, () -> {}).graph();
            assertEquals(count, rebuilt.incoming(method, JAVA_CALL).size());
            assertEquals(request, rebuilt.incoming(endpoint, HTTP_MATCH).getFirst().fromId());
        }
        assertEquals(2, initial.incoming(method, JAVA_CALL).size());
        for (int i = 0; i < 3; i++) {
            SemanticGraph replay = ProjectIndex.build(pair(2), budget, () -> {}).graph();
            for (RecordType type : RecordType.values()) {
                assertEquals(initial.records(type).stream().map(SemanticRecord::revision).toList(),
                        replay.records(type).stream().map(SemanticRecord::revision).toList());
            }
        }
    }

    private Entity client(SemanticGraph graph) {
        return (Entity) entities(graph, FEIGN_CLIENT).getFirst().fact();
    }

    private Entity request(String method) throws WorkspaceException {
        return (Entity) entities(build(CLIENT, method).graph(), FEIGN_REQUEST).getFirst().fact();
    }

    private List<SemanticRecord> entities(SemanticGraph graph, EntityKind kind) {
        return graph.records(ENTITY).stream().filter(record -> ((Entity) record.fact()).kind() == kind).toList();
    }

    private ProjectIndex build(String client, String method) throws WorkspaceException {
        return ProjectIndex.build(prepare(clientFile(client, method, 0), false), TaskBudget.defaults(), () -> {});
    }

    private JavaFacts clientFile(String client, String method, int count) throws WorkspaceException {
        String mapping = method.substring(1, method.indexOf('('));
        String clientImport = "import org.springframework.cloud.openfeign.FeignClient;";
        String mappingImport = "import org.springframework.web.bind.annotation." + mapping + ";";
        text = String.join("\n", clientImport, mappingImport, client, "interface Catalog {", "@Deprecated", method,
                "void read();", "}", "class Lookup { void load(Catalog item) { " + "item.read(); ".repeat(count) + "} }");
        source = EvidenceSource.javaSource(FILE_ID, UTF_8.encode(text));
        List<Declaration> declarations = List.of(
                new Declaration(SymbolKind.TYPE, "<default>", "Catalog", List.of(), Binding.VERIFIED, locate("Catalog")),
                new Declaration(SymbolKind.METHOD, "Catalog", "read", List.of(), Binding.VERIFIED, locate("void read()")),
                new Declaration(SymbolKind.METHOD, "Lookup", "load", List.of("Catalog"), Binding.VERIFIED,
                        locate("void load(Catalog item)")));
        List<Annotation> annotations = List.of(
                new Annotation(0, "FeignClient", locate(client), locate(clientImport), attributes(client), 0),
                new Annotation(1, mapping, locate(method), locate(mappingImport), attributes(method), 1));
        List<Call> calls = new ArrayList<>();
        int offset = 0;
        for (int i = 0; i < count; i++) {
            offset = text.indexOf("item.read()", offset);
            calls.add(new Call(2, List.of(new Step("statement", i)), 0, "Catalog", "read", List.of(), "",
                    List.of(new Target(FILE_ID, 1)), source.location(offset, offset + "item.read()".length())));
            offset++;
        }
        return new JavaFacts(declarations, calls, List.of(), false, annotations);
    }

    private List<Attribute> attributes(String expression) throws WorkspaceException {
        List<Attribute> attributes = new ArrayList<>();
        String body = expression.substring(expression.indexOf('(') + 1, expression.length() - 1);
        String key = "value";
        int offset = text.indexOf(expression);
        for (String field : body.split(", ")) {
            int equal = field.indexOf('=');
            if (!field.startsWith("\"") && equal > 0) {
                key = field.substring(0, equal);
                field = field.substring(equal + 1);
            }
            String literal = field.replaceFirst("^\\{", "").replaceFirst("}$", "");
            int start = text.indexOf(literal, offset);
            offset = start + literal.length();
            Location location = source.location(start, offset);
            String value = literal.startsWith("\"") ? literal.substring(1, literal.length() - 1) : null;
            if (literal.startsWith("RequestMethod.")) {
                value = literal.substring("RequestMethod.".length());
            }
            boolean restricted = key.equals("url") && value != null && !value.isEmpty() || key.equals("headers");
            attributes.add(new Attribute(key, restricted ? null : value, location, List.of(location), restricted));
        }
        return attributes;
    }

    private Location locate(String value) throws WorkspaceException {
        int offset = text.indexOf(value);
        return source.location(offset, offset + value.length());
    }

    private ProjectInput pair(int calls) throws WorkspaceException {
        return prepare(clientFile(CLIENT, GET, calls), true);
    }

    private JavaFacts serverFile() throws WorkspaceException {
        String controller = "@org.springframework.web.bind.annotation.RestController";
        String get = "@org.springframework.web.bind.annotation.GetMapping(\"/products/{sku}\")";
        text = String.join("\n", controller, "class Catalog {", get, "void show() {}", "}");
        source = EvidenceSource.javaSource(TARGET_ID, UTF_8.encode(text));
        List<Declaration> declarations = List.of(
                new Declaration(SymbolKind.TYPE, "<default>", "Catalog", List.of(), Binding.VERIFIED, locate("Catalog")),
                new Declaration(SymbolKind.METHOD, "Catalog", "show", List.of(), Binding.VERIFIED, locate("void show()")));
        List<Annotation> annotations = List.of(new Annotation(0, "RestController", locate(controller), null, List.of(), 0),
                new Annotation(1, "GetMapping", locate(get), null, attributes(get), 0));
        return new JavaFacts(declarations, List.of(), List.of(), false, annotations);
    }

    private ProjectInput prepare(JavaFacts client, boolean server) throws WorkspaceException {
        return prepare(client, server, Set.of(), false);
    }

    private ProjectInput prepare(JavaFacts client, boolean server, Set<DiscoveryReason> gaps, boolean failed)
            throws WorkspaceException {
        return prepare(client, server, gaps, failed, false);
    }

    private ProjectInput prepare(JavaFacts client, boolean server, Set<DiscoveryReason> gaps, boolean failed,
                                 boolean unavailable) throws WorkspaceException {
        File file = new File(ORDERS, PATH, Inclusion.JAVA, source.fingerprint().byteLength());
        List<File> files = new ArrayList<>(List.of(file));
        Map<File, FileFingerprint> fingerprints = new HashMap<>(Map.of(file, source.fingerprint()));
        Map<String, JavaFacts> facts = new HashMap<>(Map.of(FILE_ID, client));
        if (server) {
            facts.put(TARGET_ID, serverFile());
            File target = new File(PRODUCTS, PATH, Inclusion.JAVA, source.fingerprint().byteLength());
            files.add(target);
            fingerprints.put(target, source.fingerprint());
        }
        if (failed) {
            String path = "src/main/java/Other.java";
            String id = StableIds.file(WORKSPACE, StableIds.repository(WORKSPACE, "products"), path);
            EvidenceSource invalid = EvidenceSource.javaSource(id, UTF_8.encode("class Other {"));
            File broken = new File(PRODUCTS, path, Inclusion.JAVA, invalid.fingerprint().byteLength());
            files.add(broken);
            fingerprints.put(broken, invalid.fingerprint());
            facts.put(id, new JavaFacts(List.of(), List.of(), List.of("SYNTAX_ERROR"), true));
        }
        List<Project> projects = files.stream().map(File::project).distinct().toList();
        Map<String, String> bindings = new HashMap<>();
        Map<Project, GitState> states = new HashMap<>();
        Map<Project, Coverage> coverage = new HashMap<>();
        for (Project project : projects) {
            bindings.put(project.repoKey(), project.repoKey());
            states.put(project, GitState.directory());
            coverage.put(project, new Coverage(true, ConfigCoverage.COMPLETE, project.equals(PRODUCTS) ? gaps : Set.of()));
        }
        if (unavailable) {
            Project catalog = new Project(3, "catalog", "app", "src/main/java");
            projects = new ArrayList<>(projects);
            projects.add(catalog);
            bindings.put("catalog", "products");
            states.put(catalog, GitState.directory());
            coverage.put(catalog, new Coverage(false, ConfigCoverage.COMPLETE, Set.of(DiscoveryReason.SOURCE_ROOT_MISSING)));
        }
        WorkspaceDescription description = new WorkspaceDescription(WORKSPACE, "demo", "main", "local",
                List.of(), bindings, 0);
        DiscoveryResult result = new DiscoveryResult(projects, files, List.of(), Map.of(), files.size(),
                files.stream().mapToLong(File::bytes).sum(), 0);
        Survey survey = new Survey(result, Map.of(), coverage);
        String scope = StableIds.scope(WORKSPACE, "main", "local",
                projects.stream().map(project -> List.of(project.repoKey(), "app", "main")).toList(),
                Map.of("mode", "EXPLICIT_MAIN"), List.of("e01.direct"));
        InputManifest manifest = InputManifest.create(description, scope, projects, fingerprints, states);
        List<Source> roots = projects.stream().map(project -> new Source(null, null, List.of())).toList();
        return new ProjectInput(description, roots, survey, manifest, fingerprints, states, () -> {}, facts);
    }
}
