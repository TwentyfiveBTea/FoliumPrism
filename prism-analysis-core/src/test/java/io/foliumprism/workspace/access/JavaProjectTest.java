package io.foliumprism.workspace.access;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.application.task.exception.TaskException;
import io.foliumprism.identity.StableIds;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.enums.RecordType;
import io.foliumprism.model.evidence.EvidenceSource;
import io.foliumprism.model.evidence.SourceEvidence;
import io.foliumprism.model.graph.SemanticGraph;
import io.foliumprism.model.relation.Relation;
import io.foliumprism.model.symbol.Occurrence;
import io.foliumprism.model.symbol.Symbol;
import io.foliumprism.model.symbol.enums.Binding;
import io.foliumprism.model.symbol.enums.SymbolKind;
import io.foliumprism.resolution.Decision;
import io.foliumprism.workspace.access.WorkspaceDiscovery.Source;
import io.foliumprism.workspace.access.WorkspaceDiscovery.Survey;
import io.foliumprism.workspace.configuration.WorkspaceDescription;
import io.foliumprism.workspace.discovery.DiscoveryInventory.Coverage;
import io.foliumprism.workspace.discovery.DiscoveryResult;
import io.foliumprism.workspace.discovery.DiscoveryResult.File;
import io.foliumprism.workspace.discovery.DiscoveryResult.Project;
import io.foliumprism.workspace.enums.ConfigCoverage;
import io.foliumprism.workspace.enums.ConfigIssue;
import io.foliumprism.workspace.enums.Inclusion;
import io.foliumprism.workspace.git.GitState;
import io.foliumprism.workspace.input.FileFingerprint;
import io.foliumprism.workspace.input.InputManifest;
import io.foliumprism.workspace.input.JavaFacts;
import io.foliumprism.workspace.input.JavaFacts.Call;
import io.foliumprism.workspace.input.JavaFacts.Declaration;
import io.foliumprism.workspace.input.JavaFacts.Step;
import io.foliumprism.workspace.input.JavaFacts.Target;
import io.foliumprism.workspace.input.SourceText;
import io.foliumprism.workspace.project.ProjectIndex;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static io.foliumprism.api.task.enums.ResourceLimit.OPTIONS;
import static io.foliumprism.model.enums.RecordType.*;
import static io.foliumprism.model.enums.RelationKind.*;
import static io.foliumprism.resolution.enums.State.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 只验宿主入图，语言事实由人工按订单仓的固定字节提供，不执行样例
 */
class JavaProjectTest {

    private static final UUID WORKSPACE = UUID.fromString("00000000-0000-4000-8000-000000000001");
    private static final Project ORDERS = new Project(1, "orders", "app", "src/main/java");
    private static final String LOOKUP = "src/main/java/sample/order/OrderLookup.java";
    private static final String CLIENT = "src/main/java/sample/order/ProductClient.java";
    private static final String CLIENT_TYPE = "sample.order.ProductClient";
    private final Map<File, FileFingerprint> files = new HashMap<>();
    private final Map<String, JavaFacts> facts = new HashMap<>();

    @Test
    void explicitConstructorIsAValidDirectTarget() throws Exception {
        String text = "class A { A() {} void go() { new A(); } }";
        EvidenceSource source = source(LOOKUP, text);
        String file = id(LOOKUP);
        int start = text.indexOf("new");
        Declaration constructor = new Declaration(SymbolKind.CONSTRUCTOR, "A", "A", List.of(), Binding.VERIFIED,
                source.location(10, 11));
        Declaration caller = new Declaration(SymbolKind.METHOD, "A", "go", List.of(), Binding.VERIFIED,
                source.location(17, 26));
        Call call = new Call(1, List.of(new Step("statement", 0)), 0, "A", "A", List.of(), "",
                List.of(new Target(file, 0)), source.location(start, start + 7));
        facts.put(file, new JavaFacts(List.of(constructor, caller), List.of(call), List.of(), false));
        SemanticGraph graph = ProjectIndex.build(input(), TaskBudget.defaults(), () -> {}).graph();
        assertEquals(RESOLVED, graph.incoming(symbol(graph, "A"), JAVA_CALL).getFirst().state());
    }

    @Test
    void identicalCallsResolveIndependentlyWithBothSourcesDespiteMissingFramework() throws Exception {
        SemanticGraph graph = orders(read(LOOKUP));
        assertEquals(2, graph.count(OCCURRENCE));
        assertEquals(2, graph.count(DECISION));
        assertEquals(1, graph.diagnosticCounts().get(TaskCode.MISSING_DEPENDENCY));
        String method = symbol(graph, "find");
        String caller = symbol(graph, "load");
        List<Relation> incoming = graph.incoming(method, JAVA_CALL);
        assertEquals(2, incoming.size());
        assertEquals(2, graph.outgoing(caller, CONTAINS).size());
        List<Integer> offsets = new ArrayList<>();
        for (Relation edge : incoming) {
            String site = edge.fromId();
            assertEquals(RESOLVED, edge.state());
            assertSame(edge, graph.outgoing(site, JAVA_CALL).getFirst());
            assertEquals(caller, graph.incoming(site, CONTAINS).getFirst().fromId());
            Decision decision = graph.decisions(site, JAVA_CALL).getFirst();
            assertEquals(method, decision.options().getFirst().targetId());
            assertTrue(decision.complete());
            assertEquals(2, graph.sources(edge.id(WORKSPACE)).size());
            assertEquals(2, decision.options().getFirst().sourceEvidenceIds().size());
            SourceText.Range range = evidence(graph, site).range();
            assertEquals(5, range.startLine());
            assertEquals(15, range.endUtf16() - range.startUtf16());
            offsets.add(range.startUtf16());
        }
        assertEquals(List.of(120, 137), offsets.stream().sorted().toList());
        assertEquals(new SourceText.Range(311, 352, 8, 8), evidence(graph, method).range());
    }

    private static String symbol(SemanticGraph graph, String name) {
        return graph.records(SYMBOL).stream().filter(record -> ((Symbol) record.fact()).name().equals(name))
                .findFirst().orElseThrow().id();
    }

    private static SourceEvidence evidence(SemanticGraph graph, String owner) {
        return (SourceEvidence) graph.evidenceFor(owner).getFirst().fact();
    }

    @Test
    void unknownArgumentPreservesCandidateButNestedMissingCallHasNoTarget() throws Exception {
        String text = read(LOOKUP).replace("client.find(id); client.find(id);", "client.find(Missing.id());");
        EvidenceSource lookup = source(LOOKUP, text);
        Call outer = new Call(0, List.of(new Step("statement", 0)), 0, CLIENT_TYPE, "find", List.of("?"),
                "UNKNOWN_ARGUMENT", List.of(new Target(id(CLIENT), 0)), lookup.location(120, 145));
        Call nested = new Call(0, List.of(new Step("statement", 0)), 1, "?", "id",
                List.of(), "MISSING_DEPENDENCY", List.of(), lookup.location(132, 144));
        SemanticGraph graph = orders(text, lookup, List.of(outer, nested));
        Relation edge = graph.incoming(symbol(graph, "find"), JAVA_CALL).getFirst();
        assertEquals(CANDIDATE, edge.state());
        assertEquals("UNKNOWN_ARGUMENT", ((Occurrence) graph.get(edge.fromId()).fact()).reference().unknownReason());
        assertTrue(graph.diagnostics().stream().anyMatch(item -> item.subjectId().equals(edge.decisionId())
                && item.code() == TaskCode.UNRESOLVED_REFERENCE));
        Decision missing = graph.records(DECISION).stream().map(record -> (Decision) record.fact())
                .filter(decision -> decision.reason().equals("MISSING_DEPENDENCY")).findFirst().orElseThrow();
        assertEquals(UNRESOLVED, missing.state());
        assertTrue(graph.outgoing(missing.subjectId(), JAVA_CALL).isEmpty());
        assertEquals(1, graph.sources(missing.id(WORKSPACE)).size());
        assertEquals(2, graph.outgoing(symbol(graph, "load"), CONTAINS).size());
    }

    @Test
    void changingCoordinatesPreservesIdentityWhileDeletingCallsRebuildsBothIndexes() throws Exception {
        String text = read(LOOKUP);
        SemanticGraph initial = orders(text);
        SemanticGraph moved = orders(text.replace("  public void load", "\r\n  public void load"));
        for (RecordType type : List.of(SYMBOL, OCCURRENCE, DECISION, RELATION, SOURCE_EVIDENCE)) {
            assertEquals(initial.records(type).stream().map(SemanticRecord::id).toList(),
                    moved.records(type).stream().map(SemanticRecord::id).toList());
        }
        for (SemanticRecord site : initial.records(OCCURRENCE)) {
            SourceText.Range oldRange = evidence(initial, site.id()).range();
            SourceText.Range newRange = evidence(moved, site.id()).range();
            assertEquals(oldRange.startLine() + 1, newRange.startLine());
            assertEquals(oldRange.startUtf16() + 2, newRange.startUtf16());
            assertEquals(site.revision().semanticHash(), moved.get(site.id()).revision().semanticHash());
            assertNotEquals(site.revision().basisHash(), moved.get(site.id()).revision().basisHash());
        }
        String method = symbol(initial, "find");
        String caller = symbol(initial, "load");
        SemanticGraph one = orders(text.replace("client.find(id); client.find(id);", "client.find(id);"));
        SemanticGraph none = orders(text.replace("    client.find(id); client.find(id);\r\n", ""));
        assertEquals(2, initial.incoming(method, JAVA_CALL).size());
        assertEquals(1, one.incoming(method, JAVA_CALL).size());
        assertEquals(0, none.incoming(method, JAVA_CALL).size());
        assertEquals(0, none.outgoing(caller, CONTAINS).size());
        assertEquals(0, none.count(DECISION));
        assertNotNull(none.get(method));
    }

    @Test
    void ambiguousOverloadsRemainPossibleAndBothLinkBackToTheCall() throws Exception {
        String text = "class C { void f(A a) {} void f(B b) {} void g() { f(null); } } class A {} class B {}";
        EvidenceSource source = source(LOOKUP, text);
        int first = text.indexOf("void f");
        int second = text.lastIndexOf("void f");
        int caller = text.indexOf("void g");
        List<Declaration> declarations = List.of(
                new Declaration(SymbolKind.METHOD, "C", "f", List.of("A"), Binding.VERIFIED, source.location(first, first + 11)),
                new Declaration(SymbolKind.METHOD, "C", "f", List.of("B"), Binding.VERIFIED, source.location(second, second + 11)),
                new Declaration(SymbolKind.METHOD, "C", "g", List.of(), Binding.VERIFIED, source.location(caller, caller + 8)));
        int start = text.indexOf("f(null)");
        List<Target> targets = List.of(new Target(id(LOOKUP), 0), new Target(id(LOOKUP), 1));
        Call call = new Call(2, List.of(new Step("statement", 0)), 0, "C", "f", List.of("?"), "AMBIGUOUS",
                targets, source.location(start, start + 7));
        facts.put(id(LOOKUP), new JavaFacts(declarations, List.of(call), List.of(), false));
        SemanticGraph graph = ProjectIndex.build(input(), TaskBudget.defaults(), () -> {}).graph();
        String site = graph.records(OCCURRENCE).getFirst().id();
        List<Relation> candidates = graph.outgoing(site, JAVA_CALL);
        assertEquals(2, candidates.size());
        for (Relation edge : candidates) {
            assertEquals(CANDIDATE, edge.state());
            assertSame(edge, graph.incoming(edge.toId(), JAVA_CALL).getFirst());
        }
    }

    @Test
    void conflictingDeclarationsRemainSeparateAndOptionBudgetNeverPicksTheFirst() throws Exception {
        String text = "class C { void f() {} void f() {} void g() { f(); } }";
        EvidenceSource source = source(LOOKUP, text);
        List<Declaration> declarations = new ArrayList<>();
        for (int start : List.of(text.indexOf("void f"), text.lastIndexOf("void f"))) {
            declarations.add(new Declaration(SymbolKind.METHOD, "C", "f", List.of(), Binding.CONFLICT,
                    source.location(start, start + 8)));
        }
        int caller = text.indexOf("void g");
        declarations.add(new Declaration(SymbolKind.METHOD, "C", "g", List.of(), Binding.VERIFIED,
                source.location(caller, caller + 8)));
        int start = text.lastIndexOf("f()");
        List<Target> targets = List.of(new Target(id(LOOKUP), 0), new Target(id(LOOKUP), 1));
        SemanticGraph previous = null;
        for (List<Target> order : List.of(targets, targets.reversed())) {
            Call call = new Call(2, List.of(new Step("statement", 0)), 0, "C", "f", List.of(), "BINDING_CONFLICT",
                    order, source.location(start, start + 3));
            facts.put(id(LOOKUP), new JavaFacts(declarations, List.of(call), List.of("BINDING_CONFLICT"), false));
            SemanticGraph graph = ProjectIndex.build(input(), TaskBudget.defaults(), () -> {}).graph();
            List<Symbol> conflicts = graph.records(SYMBOL).stream().map(item -> (Symbol) item.fact())
                    .filter(item -> item.binding() == Binding.CONFLICT).toList();
            assertEquals(2, conflicts.size());
            assertNotEquals(conflicts.getFirst().declarationPath(), conflicts.getLast().declarationPath());
            Decision decision = (Decision) graph.records(DECISION).getFirst().fact();
            assertEquals(CONFLICT, decision.state());
            assertEquals(2, decision.options().size());
            assertEquals(2, graph.outgoing(decision.subjectId(), JAVA_CALL).size());
            if (previous != null) {
                for (RecordType type : RecordType.values()) {
                    assertEquals(previous.records(type).stream().map(SemanticRecord::revision).toList(),
                            graph.records(type).stream().map(SemanticRecord::revision).toList());
                }
            }
            previous = graph;
        }
        assertEquals(TaskCode.RESOURCE_LIMIT, assertThrows(TaskException.class, () ->
                ProjectIndex.build(input(), TaskBudget.defaults().with(OPTIONS, 1), () -> {})).code());
    }

    @Test
    void refusesForeignFilesAndEvidenceFromAnotherRevision() throws Exception {
        String text = read(LOOKUP);
        EvidenceSource old = source(LOOKUP, text);
        Call call = new Call(0, List.of(new Step("statement", 0)), 0, CLIENT_TYPE, "find", List.of("long"),
                "", List.of(new Target(id(CLIENT), 0)), old.location(120, 135));
        String changed = text.replace("  public void load", "\r\n  public void load");
        assertThrows(IllegalArgumentException.class,
                () -> orders(changed, source(LOOKUP, changed), List.of(call)));
        String other = StableIds.file(WORKSPACE, StableIds.repository(WORKSPACE, "products"), CLIENT);
        Call foreign = new Call(0, call.anchor(), 0, CLIENT_TYPE, "find", List.of("long"),
                "", List.of(new Target(other, 0)), call.location());
        assertThrows(IllegalArgumentException.class, () -> orders(text, source(LOOKUP, text), List.of(foreign)));
        facts.put(id("src/main/java/Foreign.java"), new JavaFacts(List.of(), List.of(), List.of(), false));
        assertThrows(IllegalArgumentException.class, this::input);
    }

    private SemanticGraph orders(String text) throws Exception {
        EvidenceSource lookup = source(LOOKUP, text);
        List<Call> calls = new ArrayList<>();
        for (int at = text.indexOf("client.find(id)"); at >= 0; at = text.indexOf("client.find(id)", at + 1)) {
            calls.add(new Call(0, List.of(new Step("statement", calls.size())), 0, CLIENT_TYPE, "find",
                    List.of("long"), "", List.of(new Target(id(CLIENT), 0)), lookup.location(at, at + 15)));
        }
        return orders(text, lookup, calls);
    }

    private SemanticGraph orders(String text, EvidenceSource lookup, List<Call> calls) throws Exception {
        EvidenceSource client = source(CLIENT, read(CLIENT));
        Declaration target = new Declaration(SymbolKind.METHOD, CLIENT_TYPE, "find", List.of("long"), Binding.VERIFIED,
                client.location(311, 352));
        facts.put(id(CLIENT), new JavaFacts(List.of(target), List.of(), List.of("MISSING_DEPENDENCY"), false));
        Declaration caller = new Declaration(SymbolKind.METHOD, "sample.order.OrderLookup", "load", List.of(CLIENT_TYPE, "long"),
                Binding.VERIFIED, lookup.location(text.indexOf("void load"), text.indexOf(" {", text.indexOf("load"))));
        facts.put(id(LOOKUP), new JavaFacts(List.of(caller), calls, List.of(), false));
        return ProjectIndex.build(input(), TaskBudget.defaults(), () -> {}).graph();
    }

    @Test
    void countsWholeFileFailuresOnlyOncePerOwnedFile() throws Exception {
        source(LOOKUP, "package sample.order; class OrderLookup {");
        facts.put(id(LOOKUP), new JavaFacts(List.of(), List.of(), List.of("SYNTAX_ERROR"), true));
        source(CLIENT, read(CLIENT));
        facts.put(id(CLIENT), new JavaFacts(List.of(), List.of(), List.of("MISSING_DEPENDENCY"), false));
        files.put(new File(ORDERS, "src/main/resources/application.yaml", Inclusion.DEFAULT_CONFIG, 8),
                FileFingerprint.unavailable(ConfigIssue.INVALID));
        InputPlan.Prepared prepared = prepare();
        ProjectIndex index = ProjectIndex.build(prepared.project(), TaskBudget.defaults(), () -> {});
        assertEquals(3, index.ownedFileCount());
        assertEquals(1, index.usableFileCount());
        assertEquals(Map.of(TaskCode.SYNTAX_ERROR, 2), index.parseFailures());
        assertEquals(Map.of(TaskCode.SYNTAX_ERROR, 1), index.configurationFailures());
        InputPlan.Analysis analysis = new InputPlan.Analysis(prepared.result(), index);
        assertEquals(Map.of(TaskCode.SYNTAX_ERROR, 2), analysis.failures());
        assertEquals(2, index.graph().diagnosticCounts().get(TaskCode.SYNTAX_ERROR));
        assertEquals(1, index.graph().diagnosticCounts().get(TaskCode.MISSING_DEPENDENCY));
    }

    private static String read(String path) throws IOException {
        try (InputStream input = JavaProjectTest.class.getResourceAsStream(
                "/corpus/e01-mini-v1/input/Order Service/" + path)) {
            return new String(Objects.requireNonNull(input).readAllBytes(), UTF_8);
        }
    }

    private static String id(String path) {
        return StableIds.file(WORKSPACE, StableIds.repository(WORKSPACE, "orders"), path);
    }

    private EvidenceSource source(String path, String text) throws IOException {
        EvidenceSource source = EvidenceSource.javaSource(id(path), UTF_8.encode(text));
        files.keySet().removeIf(file -> file.path().equals(path));
        files.put(new File(ORDERS, path, Inclusion.JAVA, source.fingerprint().byteLength()), source.fingerprint());
        return source;
    }

    private ProjectInput input() {
        return prepare().project();
    }

    private InputPlan.Prepared prepare() {
        WorkspaceDescription description = new WorkspaceDescription(WORKSPACE, "demo", "main", "local",
                List.of(), Map.of("orders", "orders"), 0);
        Map<Project, GitState> states = Map.of(ORDERS, GitState.directory());
        DiscoveryResult result = new DiscoveryResult(List.of(ORDERS),
                files.keySet().stream().sorted(Comparator.comparing(File::path)).toList(),
                List.of(), Map.of(), files.size(), files.keySet().stream().mapToLong(File::bytes).sum(), 0);
        Survey survey = new Survey(result, Map.of(), Map.of(ORDERS, new Coverage(true, ConfigCoverage.COMPLETE, Set.of())));
        String scope = StableIds.scope(WORKSPACE, "main", "local", List.of(List.of("orders", "app", "main")),
                Map.of("mode", "EXPLICIT_MAIN"), List.of("e01.direct"));
        InputManifest manifest = InputManifest.create(description, scope, result.projects(), files, states);
        ProjectInput input = new ProjectInput(description, List.of(new Source(null, null, List.of())), survey,
                manifest, files, states, () -> {}, facts);
        return new InputPlan.Prepared(new InputPlan.Result(result, manifest), input);
    }
}
