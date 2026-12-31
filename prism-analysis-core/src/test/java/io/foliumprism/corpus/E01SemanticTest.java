package io.foliumprism.corpus;

import io.foliumprism.identity.StableIds;
import io.foliumprism.model.Repository;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.SourceFile;
import io.foliumprism.model.diagnostic.ModelDiagnostic;
import io.foliumprism.model.entity.Condition;
import io.foliumprism.model.entity.Entity;
import io.foliumprism.model.entity.enums.EntityKind;
import io.foliumprism.model.enums.RecordType;
import io.foliumprism.model.enums.RelationKind;
import io.foliumprism.model.evidence.SourceEvidence;
import io.foliumprism.model.graph.SemanticGraph;
import io.foliumprism.model.relation.Relation;
import io.foliumprism.resolution.Decision;
import io.foliumprism.resolution.Option;
import io.foliumprism.resolution.enums.Verdict;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

import static io.foliumprism.model.enums.RecordType.*;
import static io.foliumprism.model.enums.RelationKind.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 以独立标准答案验证人工输入事实的组装和语义判定，自动提取和匹配留给后续步骤
 */
class E01SemanticTest {

    private record Answer(String id, List<String> selection, String state, List<String> targets,
                          Map<String, String> excluded, String reason, int calls) {}

    private record Evidence(String id, String repoKey, String path, int line,
                            int startUtf16, int endUtf16, String text) {}

    @Test
    void checksBaselineCardinalitiesAndBothPathsBackToTheCaller(@TempDir Path directory) throws Exception {
        E01SemanticFacts fixture = new E01SemanticFacts(directory, "F01");
        SemanticGraph graph = fixture.graph;
        JsonNode expected = new JsonMapper().readTree(E01Corpus.resource("expected/baseline.json"));
        JsonNode counts = expected.get("inventory");
        assertEquals(expected.get("input_id").asString(), fixture.version.inputId());
        assertEquals(counts.get("repositories").asInt(), graph.records(REPOSITORY).size());
        assertEquals(counts.get("modules").asInt(), graph.records(MODULE).size());
        assertEquals(counts.get("services").asInt(), graph.records(SERVICE).size());
        assertEquals(counts.get("java").asInt() + counts.get("config").asInt(), graph.records(FILE).size());
        assertEquals(counts.get("calls").asInt(), graph.records(OCCURRENCE).size());
        Map<EntityKind, Long> entities = graph.records(ENTITY).stream()
                .collect(Collectors.groupingBy(row -> ((Entity) row.fact()).kind(), Collectors.counting()));
        assertEquals(counts.get("clients").asLong(), entities.get(EntityKind.FEIGN_CLIENT));
        assertEquals(counts.get("requests").asLong(), entities.get(EntityKind.FEIGN_REQUEST));
        assertEquals(counts.get("controllers").asLong(), entities.get(EntityKind.CONTROLLER));
        assertEquals(counts.get("endpoints").asLong(), entities.get(EntityKind.HTTP_ENDPOINT));
        assertEquals(1, graph.records(CONFIG).size());
        assertEquals(1, graph.records(RELATION).stream()
                .filter(row -> ((Relation) row.fact()).kind() == CONFIGURES).count());
        for (RelationKind kind : RelationKind.values()) {
            if (kind != CONFIGURES) {
                assertEquals(expected.get("edges").get(kind.name()).asInt(), graph.records(RELATION).stream()
                        .filter(row -> ((Relation) row.fact()).kind() == kind).count(), kind.name());
            }
        }

        String endpoint = fixture.endpoints.get("A").id();
        List<Relation> matches = graph.incoming(endpoint, HTTP_MATCH);
        assertEquals(1, matches.size());
        assertEquals(matches, graph.outgoing(fixture.request.id(), HTTP_MATCH));
        List<Relation> declarations = graph.incoming(matches.getFirst().fromId(), DECLARES_REQUEST);
        assertEquals(1, declarations.size());
        List<Relation> calls = graph.incoming(declarations.getFirst().fromId(), JAVA_CALL);
        assertEquals(2, calls.size());
        assertNotEquals(calls.getFirst().siteId(), calls.getLast().siteId());
        for (Relation call : calls) {
            assertEquals(1, graph.incoming(call.fromId(), CONTAINS).size());
        }
        assertEquals(1, calls.stream().flatMap(call -> graph.incoming(call.fromId(), CONTAINS).stream())
                .map(Relation::fromId).distinct().count());
        assertTrue(graph.incoming(fixture.endpoints.get("P").id(), HTTP_MATCH).isEmpty());
        assertTrue(graph.incoming(fixture.endpoints.get("U").id(), HTTP_MATCH).isEmpty());

        String match = matches.getFirst().id(fixture.version.workspace());
        Set<String> sources = graph.sources(match).stream().map(SemanticRecord::id).collect(Collectors.toSet());
        for (String label : List.of("service", "F", "prefix", "A", "name")) {
            assertTrue(sources.contains(fixture.evidence.get(label).id()), label);
        }
    }

    @Test
    void checksEveryBaselineRangeOnItsOwnRepositoryFile(@TempDir Path directory) throws Exception {
        E01SemanticFacts fixture = new E01SemanticFacts(directory, "F01");
        List<Evidence> expected = ExpectedRecords.read("evidence.jsonl", Evidence.class);
        assertEquals(12, expected.size());
        for (Evidence row : expected) {
            String id = fixture.evidence.get(row.id()).id();
            SourceEvidence source = (SourceEvidence) fixture.graph.get(id).fact();
            SourceFile file = (SourceFile) fixture.graph.get(source.fileId()).fact();
            Repository repository = (Repository) fixture.graph.get(file.repositoryId()).fact();
            assertEquals(row.repoKey(), repository.repoKey());
            assertEquals(row.path(), file.path());
            assertEquals(row.startUtf16(), source.range().startUtf16());
            assertEquals(row.endUtf16(), source.range().endUtf16());
            assertEquals(row.line(), source.range().startLine());
            assertEquals(row.line(), source.range().endLine());
            String root = repository.repoKey().equals("orders") ? E01Corpus.ORDERS : E01Corpus.PRODUCTS;
            String text = Files.readString(directory.resolve("fixture").resolve(root).resolve(file.path()));
            assertEquals(row.text(), text.substring(source.range().startUtf16(), source.range().endUtf16()));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"F01", "F01-auto", "F02", "F03", "F05", "F07", "F09", "F09-unknown", "F14", "F15"})
    void checksDecisionAndBothIndexesAgainstIndependentAnswers(String scenario, @TempDir Path directory)
            throws Exception {
        E01SemanticFacts fixture = new E01SemanticFacts(directory, scenario);
        Answer expected = ExpectedRecords.read("cases.jsonl", Answer.class).stream()
                .filter(answer -> scenario.equals(answer.id())).findFirst().orElseThrow();
        SemanticGraph graph = fixture.graph;
        String request = fixture.request.id();
        RelationKind kind = scenario.equals("F03") ? TARGET_SERVICE : HTTP_MATCH;
        List<Decision> decisions = graph.decisions(request, kind);
        assertEquals(1, decisions.size());
        Decision decision = decisions.getFirst();
        assertEquals(expected.state(), decision.state().name());
        assertEquals(expected.calls(), graph.records(OCCURRENCE).size());
        assertEquals(expected.selection(), graph.records(REPOSITORY).stream()
                .map(row -> ((Repository) row.fact()).repoKey()).sorted().toList());
        Set<String> catalogue = new HashSet<>(expected.targets());
        catalogue.addAll(expected.excluded().keySet());
        assertEquals(catalogue, fixture.endpoints.keySet());
        assertEquals(catalogue.size(), decision.options().size());
        List<Relation> matches = graph.outgoing(request, HTTP_MATCH);
        assertEquals(expected.targets().size(), matches.size());
        if (expected.state().equals("UNRESOLVED") || expected.state().equals("CONFLICT")) {
            assertEquals(1, graph.records(DIAGNOSTIC).size());
            ModelDiagnostic diagnostic = (ModelDiagnostic) graph.records(DIAGNOSTIC).getFirst().fact();
            assertEquals(decision.id(fixture.version.workspace()), diagnostic.subjectId());
            assertEquals(expected.state().equals("CONFLICT") ? "BINDING_CONFLICT" : expected.reason(),
                    diagnostic.code().name());
        }
        if (expected.targets().isEmpty()) {
            assertEquals(expected.reason(), decision.reason());
        }
        if (scenario.equals("F03")) {
            assertTrue(graph.outgoing(request, TARGET_SERVICE).isEmpty());
            assertTrue(graph.decisions(request, HTTP_MATCH).isEmpty());
        }
        for (Map.Entry<String, SemanticRecord> entry : fixture.endpoints.entrySet()) {
            String label = entry.getKey();
            String endpoint = entry.getValue().id();
            List<Relation> reverse = graph.incoming(endpoint, HTTP_MATCH);
            if (expected.targets().contains(label)) {
                assertEquals(1, reverse.size(), label);
                assertTrue(matches.contains(reverse.getFirst()));
                assertEquals(decision.state(), reverse.getFirst().state());
                assertEquals(decision.id(fixture.version.workspace()), reverse.getFirst().decisionId());
                if ((scenario.equals("F02") && label.equals("B")) || scenario.equals("F09")) {
                    assertEquals(List.of(new Condition("HEADER.X-Mode", "=", "detail", true,
                            fixture.evidence.get(label).id())), reverse.getFirst().conditions());
                }
                assertTrue(graph.sources(reverse.getFirst().id(fixture.version.workspace())).stream()
                        .anyMatch(source -> source.id().equals(fixture.evidence.get(label).id())));
            } else {
                assertTrue(reverse.isEmpty(), label);
                Option excluded = decision.options().stream().filter(option -> option.targetId().equals(endpoint))
                        .findFirst().orElseThrow();
                assertEquals(Verdict.EXCLUDE, excluded.verdict());
                assertEquals(List.of(expected.excluded().get(label)), excluded.reasons());
            }
        }
    }

    @Test
    void changingOnlyTheServiceBindingChangesTheBasisWhilePreservingTheMatch(@TempDir Path directory) throws Exception {
        E01SemanticFacts bound = new E01SemanticFacts(Files.createDirectory(directory.resolve("bound")), "F01");
        E01SemanticFacts inferred = new E01SemanticFacts(Files.createDirectory(directory.resolve("auto")), "F01-auto");
        String request = bound.request.id();
        assertNotEquals(bound.version.inputId(), inferred.version.inputId());
        Decision target = bound.graph.decisions(request, TARGET_SERVICE).getFirst();
        String id = target.id(bound.version.workspace());
        assertEquals("BINDING", target.reason());
        assertEquals("APPLICATION_NAME", inferred.graph.decisions(request, TARGET_SERVICE).getFirst().reason());
        assertNotEquals(bound.graph.get(id).revision().basisHash(), inferred.graph.get(id).revision().basisHash());
        assertEquals(bound.graph.outgoing(request, HTTP_MATCH), inferred.graph.outgoing(request, HTTP_MATCH));
    }

    @Test
    void movingLinesRevisesEvidenceButNotCallIdentity(@TempDir Path directory) throws Exception {
        E01SemanticFacts original = new E01SemanticFacts(Files.createDirectory(directory.resolve("old")), "F01");
        E01SemanticFacts moved = new E01SemanticFacts(Files.createDirectory(directory.resolve("new")), "F14");
        assertNotEquals(original.version.inputId(), moved.version.inputId());
        for (String label : List.of("C1", "C2")) {
            SemanticRecord before = original.evidence.get(label);
            SemanticRecord after = moved.evidence.get(label);
            SourceEvidence first = (SourceEvidence) before.fact();
            SourceEvidence second = (SourceEvidence) after.fact();
            assertEquals(before.id(), after.id());
            assertEquals(first.ownerId(), second.ownerId());
            assertNotEquals(before.revision().locationHash(), after.revision().locationHash());
            assertEquals(first.range().startLine() + 1, second.range().startLine());
            assertEquals(first.range().startUtf16() + 2, second.range().startUtf16());
            assertEquals(first.range().endUtf16() + 2, second.range().endUtf16());
        }
    }

    @Test
    void reversingFactsAndOptionsKeepsEveryRevisionAcrossThreeRebuilds(@TempDir Path directory) throws Exception {
        E01SemanticFacts original = new E01SemanticFacts(Files.createDirectory(directory.resolve("normal")), "F01");
        Map<String, StableIds.Revision> expected = revisions(original.graph);
        for (int attempt = 0; attempt < 3; attempt++) {
            Path root = Files.createDirectory(directory.resolve("reversed" + attempt));
            E01SemanticFacts reversed = new E01SemanticFacts(root, "F15");
            assertEquals(original.version, reversed.version);
            assertEquals(expected, revisions(reversed.graph));
        }
    }

    private Map<String, StableIds.Revision> revisions(SemanticGraph graph) {
        Map<String, StableIds.Revision> result = new TreeMap<>();
        for (RecordType type : RecordType.values()) {
            for (SemanticRecord row : graph.records(type)) {
                assertNull(result.put(row.id(), row.revision()));
            }
        }
        return result;
    }
}
