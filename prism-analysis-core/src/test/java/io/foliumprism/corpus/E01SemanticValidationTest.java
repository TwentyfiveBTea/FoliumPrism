package io.foliumprism.corpus;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.application.task.exception.TaskException;
import io.foliumprism.model.Basis;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.SourceFile;
import io.foliumprism.model.diagnostic.ModelDiagnostic;
import io.foliumprism.model.entity.Entity;
import io.foliumprism.model.entity.HttpMethods;
import io.foliumprism.model.enums.RelationKind;
import io.foliumprism.model.relation.Relation;
import io.foliumprism.model.graph.SemanticGraph;
import io.foliumprism.model.symbol.Occurrence;
import io.foliumprism.resolution.Decision;
import io.foliumprism.resolution.Option;
import io.foliumprism.workspace.input.FileFingerprint;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static io.foliumprism.api.task.enums.ResourceLimit.*;
import static io.foliumprism.model.enums.RecordType.*;
import static io.foliumprism.model.enums.RelationKind.*;
import static org.junit.jupiter.api.Assertions.*;

class E01SemanticValidationTest {

    private E01SemanticFacts sample;
    private List<SemanticRecord> inputs;
    private final TaskBudget defaults = TaskBudget.defaults();

    @BeforeEach
    void prepare(@TempDir Path root) throws Exception {
        sample = new E01SemanticFacts(root, "F01");
        inputs = new ArrayList<>(sample.inputs());
    }

    @Test
    void cannotConfirmAnHttpTargetWithOnlyAServiceDecision() {
        SemanticRecord http = decision(HTTP_MATCH);
        Decision original = (Decision) http.fact();
        List<Option> bare = original.options().stream().map(option ->
                new Option(option.targetId(), option.verdict(), option.reasons(), List.of())).toList();
        Decision missing = Decision.resolve(original.subjectId(), HTTP_MATCH, original.contextKey(), true,
                "MATCH", bare, defaults);
        inputs.remove(http);
        inputs.add(sample.version.record(missing, Basis.derive("http", "1", List.of(), List.of(decision(TARGET_SERVICE)))));
        assertThrows(IllegalArgumentException.class, () -> build(defaults));
    }

    @Test
    void bothTheRequestAndEndpointMustBeAmongTheRecordedInputs() {
        SemanticRecord http = decision(HTTP_MATCH);
        String endpoint = sample.endpoints.get("A").id();
        Basis original = http.basis();
        Basis stale = new Basis(original.evidence(), original.dependencies().stream()
                .filter(item -> !item.id().equals(endpoint)).toList(), original.rules());
        inputs.remove(http);
        inputs.add(sample.version.record(http.fact(), stale));
        assertThrows(IllegalArgumentException.class, () -> build(defaults));
    }

    @Test
    void unknownArgumentCannotSupportAnAlreadyConfirmedCallEvenWhenTheMethodExists() {
        SemanticRecord decision = decision(JAVA_CALL);
        SemanticRecord call = sample.graph.get(((Decision) decision.fact()).subjectId());
        Occurrence site = (Occurrence) call.fact();
        SemanticRecord changed = sample.version.record(new Occurrence(site.callerId(), site.fileId(),
                site.anchor(), site.ordinal(), new Occurrence.Reference("sample.order.ProductClient", "find",
                List.of("?"), "MISSING_TYPE")));
        inputs.remove(call);
        inputs.add(changed);
        List<Basis.Dependency> dependencies = decision.basis().dependencies().stream()
                .map(item -> item.id().equals(call.id()) ? new Basis.Dependency(changed, item.dimension()) : item).toList();
        inputs.remove(decision);
        inputs.add(sample.version.record(decision.fact(),
                new Basis(decision.basis().evidence(), dependencies, decision.basis().rules())));
        assertThrows(IllegalArgumentException.class, () -> build(defaults));
    }

    @Test
    void externalAddressNeverSuggestsInstallingAMissingDependency() {
        inputs.remove(decision(HTTP_MATCH));
        SemanticRecord service = decision(TARGET_SERVICE);
        Decision original = (Decision) service.fact();
        inputs.remove(service);
        Decision direct = Decision.resolve(sample.request.id(), TARGET_SERVICE, original.contextKey(),
                true, "DIRECT_EXTERNAL", List.of(), defaults);
        inputs.add(sample.version.record(direct, service.basis()));
        ModelDiagnostic diagnostic = (ModelDiagnostic) build(defaults).records(DIAGNOSTIC).getFirst().fact();
        assertEquals("DIRECT_EXTERNAL", diagnostic.code().name());
    }

    @Test
    void checksProjectedRelationCountOptionsAndTotalPayloadBeforeReturningIndexes() {
        assertEquals(11, build(defaults.with(RELATIONS, 11)).records(RELATION).size());
        for (TaskBudget budget : List.of(defaults.with(RELATIONS, 10), defaults.with(OPTIONS, 2),
                defaults.with(MEMORY_BYTES, 1))) {
            assertEquals(TaskCode.RESOURCE_LIMIT, assertThrows(TaskException.class, () -> build(budget)).code());
        }
    }

    @Test
    void keepsTwoEndpointsOnOneDeclarationAndRejectsForeignSiteOrUnrelatedEvidence() {
        Entity first = (Entity) sample.endpoints.get("A").fact();
        SemanticRecord second = sample.version.record(Entity.endpoint(first.ownerId(), List.of(0, 1),
                first.controllerId(), first.serviceId(), HttpMethods.of("GET"), List.of("/goods"), List.of()));
        inputs.add(second);
        Relation edge = Relation.structure(HANDLED_BY, second.id(), first.ownerId(), second.id());
        inputs.add(sample.version.record(edge, Basis.direct(sample.evidence.get("A"))));
        SemanticGraph graph = build(defaults);
        assertEquals(2, graph.incoming(first.ownerId(), HANDLED_BY).size());
        assertEquals(List.of(sample.evidence.get("A")), graph.evidenceFor(first.ownerId()));
        inputs.removeLast();
        inputs.add(sample.version.record(edge, Basis.direct(sample.evidence.get("P"))));
        assertThrows(IllegalArgumentException.class, () -> build(defaults));
        inputs.removeLast();
        Relation wrong = Relation.structure(HANDLED_BY, second.id(), first.ownerId(), sample.request.id());
        inputs.add(sample.version.record(wrong, Basis.direct(sample.evidence.get("A"))));
        assertThrows(IllegalArgumentException.class, () -> build(defaults));
    }

    @Test
    void mismatchedFileVersionOrMissingContainmentCannotEnterIndexes() {
        SemanticRecord file = sample.graph.get(((Occurrence) sample.graph.records(OCCURRENCE).getFirst().fact()).fileId());
        SourceFile original = (SourceFile) file.fact();
        inputs.remove(file);
        inputs.add(sample.version.record(new SourceFile(original.repositoryId(),
                original.moduleId(), original.path(), FileFingerprint.javaSource(
                ByteBuffer.allocate(0)))));
        assertThrows(IllegalArgumentException.class, () -> build(defaults));
        inputs.removeLast();
        inputs.add(file);
        inputs.removeIf(row -> row.fact() instanceof Relation edge && edge.kind() == CONTAINS);
        assertThrows(IllegalArgumentException.class, () -> build(defaults));
    }

    @Test
    void bothIndexesContainExactlyTheSameEdgesIncludingParallelCalls() {
        for (SemanticRecord row : sample.graph.records(RELATION)) {
            Relation edge = (Relation) row.fact();
            assertTrue(sample.graph.incoming(edge.toId(), edge.kind()).contains(edge));
            assertTrue(sample.graph.outgoing(edge.fromId(), edge.kind()).contains(edge));
        }
    }

    private SemanticGraph build(TaskBudget budget) {
        return SemanticGraph.build(sample.version, inputs, budget, () -> {});
    }

    private SemanticRecord decision(RelationKind kind) {
        return sample.graph.records(DECISION).stream()
                .filter(row -> ((Decision) row.fact()).predicate() == kind).findFirst().orElseThrow();
    }
}
