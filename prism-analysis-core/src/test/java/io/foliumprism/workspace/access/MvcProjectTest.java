package io.foliumprism.workspace.access;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.enums.ResourceLimit;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.application.task.exception.TaskException;
import io.foliumprism.identity.StableIds;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.diagnostic.ModelDiagnostic;
import io.foliumprism.model.entity.Entity;
import io.foliumprism.model.entity.HttpMethods;
import io.foliumprism.model.evidence.EvidenceSource;
import io.foliumprism.model.evidence.EvidenceSource.Location;
import io.foliumprism.model.evidence.SourceEvidence;
import io.foliumprism.model.graph.SemanticGraph;
import io.foliumprism.model.relation.Relation;
import io.foliumprism.model.symbol.Symbol;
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
import io.foliumprism.workspace.enums.Inclusion;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.git.GitState;
import io.foliumprism.workspace.input.FileFingerprint;
import io.foliumprism.workspace.input.InputManifest;
import io.foliumprism.workspace.input.JavaFacts;
import io.foliumprism.workspace.input.JavaFacts.Annotation;
import io.foliumprism.workspace.input.JavaFacts.Attribute;
import io.foliumprism.workspace.input.JavaFacts.Declaration;
import io.foliumprism.workspace.project.ProjectIndex;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static io.foliumprism.model.enums.RecordType.*;
import static io.foliumprism.model.enums.RelationKind.HANDLED_BY;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 从虚构源码的已核验位置组装工程，独立验证服务目录和静态处理关系
 */
class MvcProjectTest {

    private static final UUID WORKSPACE = UUID.fromString("00000000-0000-4000-8000-000000000001");
    private static final Project PROJECT = new Project(1, "products", "app", "src/main/java");
    private static final String PATH = "src/main/java/Catalog.java";
    private static final String FILE_ID = StableIds.file(WORKSPACE, StableIds.repository(WORKSPACE, "products"), PATH);
    private static final String SOURCE = """
            import org.springframework.web.bind.annotation.RestController;
            import org.springframework.web.bind.annotation.RequestMapping;
            import org.springframework.web.bind.annotation.GetMapping;
            @RestController
            @RequestMapping("/products")
            class Catalog {
              static final String ITEM = "/{sku}";
              @GetMapping(ITEM)
              void read() {}
            }
            """;
    private String text;
    private EvidenceSource source;

    @Test
    void unnamedServiceAndDefaultPackageKeepTheUnusedEndpointAndBothSidesOfItsEvidence() throws Exception {
        ProjectIndex index = ProjectIndex.build(input(SOURCE, "/{sku}"), TaskBudget.defaults(), () -> {});
        SemanticGraph graph = index.graph();
        assertEquals(1, graph.diagnosticCounts().get(TaskCode.UNKNOWN_SERVICE));
        assertEquals(0, graph.count(OCCURRENCE));
        assertEquals(2, graph.count(ENTITY));
        String serviceId = graph.records(SERVICE).getFirst().id();
        SemanticRecord item = index.endpoints().find(serviceId, HttpMethods.of("GET"),
                List.of("products", "{}")).getFirst();
        Entity endpoint = (Entity) item.fact();
        assertEquals("/products/{sku}", endpoint.fullPath());
        assertEquals("read", ((Symbol) graph.get(endpoint.ownerId()).fact()).name());
        Relation edge = graph.outgoing(item.id(), HANDLED_BY).getFirst();
        assertEquals(endpoint.ownerId(), edge.toId());
        assertEquals(List.of(edge), graph.incoming(endpoint.ownerId(), HANDLED_BY));
        List<String> evidence = evidence(graph, edge.id(WORKSPACE));
        assertTrue(evidence.containsAll(List.of("@RestController", "@RequestMapping(\"/products\")",
                "@GetMapping(ITEM)", "void read()", "Catalog", "ITEM", "\"/{sku}\"",
                "import org.springframework.web.bind.annotation.GetMapping;")));
    }

    @Test
    void movingEditingAndRemovingAMappingRebuildsTheSameLogicalHandler() throws Exception {
        ProjectIndex initial = build(SOURCE, "/{sku}");
        String service = initial.graph().records(SERVICE).getFirst().id();
        SemanticRecord endpoint = initial.endpoints().list(service).getFirst();
        String method = ((Entity) endpoint.fact()).ownerId();
        SemanticRecord moved = build("\n" + SOURCE, "/{sku}").graph().get(endpoint.id());
        assertEquals(endpoint.revision().semanticHash(), moved.revision().semanticHash());
        assertNotEquals(endpoint.revision().basisHash(), moved.revision().basisHash());

        ProjectIndex edited = build(SOURCE.replace("/{sku}", "/new"), "/new");
        assertNotEquals(endpoint.revision().semanticHash(), edited.graph().get(endpoint.id()).revision().semanticHash());
        assertTrue(edited.endpoints().find(service, HttpMethods.of("GET"), List.of("products", "{}")).isEmpty());
        assertEquals(1, edited.endpoints().find(service, HttpMethods.of("GET"), List.of("products", "new")).size());

        ProjectIndex deleted = build(SOURCE.replace("@GetMapping(ITEM)", ""), "/{sku}");
        assertTrue(deleted.endpoints().list(service).isEmpty());
        assertNull(deleted.graph().get(endpoint.id()));
        assertNotNull(deleted.graph().get(method));
        assertTrue(deleted.graph().incoming(method, HANDLED_BY).isEmpty());
        assertTrue(deleted.graph().outgoing(endpoint.id(), HANDLED_BY).isEmpty());
        assertEquals(1, initial.graph().incoming(method, HANDLED_BY).size());
    }

    @Test
    void aClassPrefixAndMethodAnnotationAloneDoNotDeclareAController() throws Exception {
        ProjectIndex index = build(SOURCE.replace("@RestController", ""), "/{sku}");
        assertEquals(0, index.graph().count(ENTITY));
        assertEquals(0, index.graph().count(RELATION));
    }

    @Test
    void conflictsTraceBothHandlersDespiteTheDiagnosticDisplayLimit() throws Exception {
        String code = SOURCE.replace("void read() {}", """
                void read() {}
                @GetMapping("/{id}")
                void detail() {}
                """);
        ProjectInput input = input(code, "/{sku}");
        SemanticGraph graph = ProjectIndex.build(input, TaskBudget.defaults().with(ResourceLimit.DIAGNOSTICS, 1),
                () -> {}).graph();
        assertEquals(2, graph.diagnosticCounts().get(TaskCode.BINDING_CONFLICT));
        assertEquals(1, graph.diagnostics().size());
        for (SemanticRecord record : graph.records(DIAGNOSTIC)) {
            if (((ModelDiagnostic) record.fact()).code() == TaskCode.BINDING_CONFLICT) {
                assertTrue(evidence(graph, record.id()).containsAll(List.of("void read()", "void detail()")));
            }
        }
        TaskException failure = assertThrows(TaskException.class, () -> ProjectIndex.build(input,
                TaskBudget.defaults().with(ResourceLimit.RELATIONS, 1), () -> {}));
        assertEquals(TaskCode.RESOURCE_LIMIT, failure.code());
    }

    @Test
    void eachPrefixAndPathExpansionHasItsOwnIdentityAndSpecificLiteralEvidence() throws Exception {
        text = SOURCE.replace("(\"/products\")", "({\"/products\", \"/archive\"})")
                .replace("(ITEM)", "({\"/read\", \"/detail\"})");
        source = EvidenceSource.javaSource(FILE_ID, UTF_8.encode(text));
        List<Declaration> declarations = List.of(
                new Declaration(SymbolKind.TYPE, "<default>", "Catalog", List.of(), Binding.VERIFIED, locate("Catalog")),
                new Declaration(SymbolKind.METHOD, "Catalog", "read", List.of(), Binding.VERIFIED, locate("void read()")));
        List<Annotation> annotations = List.of(annotation(0, "RestController", "@RestController"),
                annotation(0, "RequestMapping", "@RequestMapping({\"/products\", \"/archive\"})",
                        literal("/products"), literal("/archive")),
                annotation(1, "GetMapping", "@GetMapping({\"/read\", \"/detail\"})", literal("/read"), literal("/detail")));
        ProjectInput input = prepare(new JavaFacts(declarations, List.of(), List.of(), false, annotations));
        ProjectIndex index = ProjectIndex.build(input, TaskBudget.defaults(), () -> {});
        SemanticGraph graph = index.graph();
        String serviceId = graph.records(SERVICE).getFirst().id();
        assertEquals(6, graph.count(ENTITY));
        assertEquals(4, index.endpoints().list(serviceId).size());
        SemanticRecord record = index.endpoints().find(serviceId, HttpMethods.of("GET"),
                List.of("archive", "read")).getFirst();
        Entity endpoint = (Entity) record.fact();
        assertEquals(List.of(0, 2), endpoint.slot());
        assertEquals(4, graph.incoming(endpoint.ownerId(), HANDLED_BY).size());
        List<String> sources = evidence(graph, record.id());
        assertTrue(sources.containsAll(List.of("\"/archive\"", "\"/read\"")));
        assertFalse(sources.contains("\"/products\""));
        assertFalse(sources.contains("\"/detail\""));
        assertEquals(1, sources.stream().filter("\"/archive\""::equals).count());
    }

    @Test
    void unresolvedClassMappingCannotCreateAnExactRoute() throws Exception {
        text = SOURCE.replace("import org.springframework.web.bind.annotation.RequestMapping;",
                "import org.springframework.web.bind.annotation.*;");
        source = EvidenceSource.javaSource(FILE_ID, UTF_8.encode(text));
        List<Declaration> declarations = List.of(
                new Declaration(SymbolKind.TYPE, "<default>", "Catalog", List.of(), Binding.VERIFIED, locate("Catalog")),
                new Declaration(SymbolKind.METHOD, "Catalog", "read", List.of(), Binding.VERIFIED, locate("void read()")));
        List<Annotation> annotations = List.of(annotation(0, "RestController", "@RestController"),
                new Annotation(0, "UNRESOLVED_MAPPING", locate("@RequestMapping(\"/products\")"), null, List.of(), 1),
                annotation(1, "GetMapping", "@GetMapping(ITEM)", literal("/{sku}")));
        ProjectInput input = prepare(new JavaFacts(declarations, List.of(), List.of(), false, annotations));
        ProjectIndex index = ProjectIndex.build(input, TaskBudget.defaults(), () -> {});
        String service = index.graph().records(SERVICE).getFirst().id();
        Entity entity = (Entity) index.endpoints().list(service).getFirst().fact();
        assertTrue(entity.uncertain());
        assertNull(entity.fullPath());
        assertTrue(index.endpoints().find(service, HttpMethods.of("GET"), List.of("{}")).isEmpty());
    }

    @Test
    void repeatedClassMappingsKeepBothPathsAndLocateTheAmbiguityOnTheClass() throws Exception {
        ProjectIndex index = build(SOURCE.replace("class Catalog", "@RequestMapping(\"/archive\")\nclass Catalog"),
                "/{sku}");
        SemanticGraph graph = index.graph();
        List<SemanticRecord> list = index.endpoints().list(graph.records(SERVICE).getFirst().id());
        assertEquals(2, list.size());
        for (SemanticRecord item : list) {
            Entity endpoint = (Entity) item.fact();
            assertTrue(endpoint.uncertain());
            SourceEvidence source = (SourceEvidence) graph.get(endpoint.conditions().getFirst().evidenceId()).fact();
            Entity controller = (Entity) graph.get(endpoint.controllerId()).fact();
            assertEquals(controller.ownerId(), source.ownerId());
        }
    }

    @Test
    void aDynamicPathKeepsAnUncertainEntryWithItsOwnDiagnostic() throws Exception {
        ProjectIndex index = build(SOURCE.replace("\"/{sku}\"", "dynamic()"), null);
        SemanticGraph graph = index.graph();
        SemanticRecord endpoint = index.endpoints().list(graph.records(SERVICE).getFirst().id()).getFirst();
        assertTrue(((Entity) endpoint.fact()).uncertain());
        assertNull(((Entity) endpoint.fact()).fullPath());
        assertTrue(graph.diagnostics().stream().anyMatch(diagnostic ->
                diagnostic.code() == TaskCode.UNRESOLVED_REFERENCE && diagnostic.subjectId().equals(endpoint.id())));
    }

    @Test
    void restrictedPathRemainsDistinctFromAnUnresolvedExpression() throws Exception {
        ProjectIndex index = build(SOURCE.replace("/{sku}", "/token"), null);
        SemanticGraph graph = index.graph();
        SemanticRecord record = index.endpoints().list(graph.records(SERVICE).getFirst().id()).getFirst();
        Entity endpoint = (Entity) record.fact();
        assertNull(endpoint.fullPath());
        assertEquals("RESTRICTED", endpoint.conditions().getFirst().operator());
        assertFalse(endpoint.data().toString().contains("/token"));
    }

    private List<String> evidence(SemanticGraph graph, String id) {
        return graph.sources(id).stream().map(record -> {
            SourceEvidence location = (SourceEvidence) record.fact();
            return text.substring(location.range().startUtf16(), location.range().endUtf16());
        }).toList();
    }

    private ProjectIndex build(String code, String item) throws WorkspaceException {
        return ProjectIndex.build(input(code, item), TaskBudget.defaults(), () -> {});
    }

    private ProjectInput input(String code, String item) throws WorkspaceException {
        text = code;
        source = EvidenceSource.javaSource(FILE_ID, UTF_8.encode(text));
        List<Declaration> declarations = new ArrayList<>();
        declarations.add(new Declaration(SymbolKind.TYPE, "<default>", "Catalog", List.of(),
                Binding.VERIFIED, locate("Catalog")));
        declarations.add(new Declaration(SymbolKind.METHOD, "Catalog", "read", List.of(),
                Binding.VERIFIED, locate("void read()")));
        List<Annotation> annotations = new ArrayList<>();
        if (code.contains("@RestController")) {
            annotations.add(annotation(0, "RestController", "@RestController"));
        }
        annotations.add(annotation(0, "RequestMapping", "@RequestMapping(\"/products\")", literal("/products")));
        if (code.contains("@RequestMapping(\"/archive\")")) {
            annotations.add(annotation(0, "RequestMapping", "@RequestMapping(\"/archive\")", literal("/archive")));
        }
        if (code.contains("@GetMapping(ITEM)")) {
            int offset = text.lastIndexOf("ITEM");
            List<Location> origins = item == null ? List.of() : List.of(locate("\"" + item + "\""));
            annotations.add(annotation(1, "GetMapping", "@GetMapping(ITEM)",
                    new Attribute("value", item, source.location(offset, offset + 4), origins, code.contains("/token"))));
        }
        if (code.contains("void detail()")) {
            declarations.add(new Declaration(SymbolKind.METHOD, "Catalog", "detail", List.of(),
                    Binding.VERIFIED, locate("void detail()")));
            annotations.add(annotation(2, "GetMapping", "@GetMapping(\"/{id}\")", literal("/{id}")));
        }
        return prepare(new JavaFacts(declarations, List.of(), List.of("MISSING_DEPENDENCY"), false, annotations));
    }

    private Attribute literal(String value) throws WorkspaceException {
        Location literal = locate("\"" + value + "\"");
        return new Attribute("value", value, literal, List.of(literal));
    }

    private Annotation annotation(int index, String name, String expression, Attribute... attributes)
            throws WorkspaceException {
        int ordinal = 0;
        if (index == 0) {
            ordinal = (int) text.substring(0, text.indexOf(expression)).chars().filter(ch -> ch == '@').count();
        }
        return new Annotation(index, name, locate(expression),
                locate("import org.springframework.web.bind.annotation." + name + ";"), List.of(attributes), ordinal);
    }

    private Location locate(String value) throws WorkspaceException {
        int offset = text.indexOf(value);
        return source.location(offset, offset + value.length());
    }

    private ProjectInput prepare(JavaFacts facts) {
        File file = new File(PROJECT, PATH, Inclusion.JAVA, source.fingerprint().byteLength());
        Map<File, FileFingerprint> files = Map.of(file, source.fingerprint());
        WorkspaceDescription description = new WorkspaceDescription(WORKSPACE, "demo", "main", "local",
                List.of(), Map.of(), 0);
        Map<Project, GitState> states = Map.of(PROJECT, GitState.directory());
        DiscoveryResult result = new DiscoveryResult(List.of(PROJECT), List.of(file),
                List.of(), Map.of(), 1, file.bytes(), 0);
        Survey survey = new Survey(result, Map.of(), Map.of(PROJECT, new Coverage(true, ConfigCoverage.COMPLETE, Set.of())));
        String scope = StableIds.scope(WORKSPACE, "main", "local", List.of(List.of("products", "app", "main")),
                Map.of("mode", "EXPLICIT_MAIN"), List.of("e01.direct"));
        InputManifest manifest = InputManifest.create(description, scope, result.projects(), files, states);
        return new ProjectInput(description, List.of(new Source(null, null, List.of())), survey,
                manifest, files, states, () -> {}, Map.of(FILE_ID, facts));
    }
}
