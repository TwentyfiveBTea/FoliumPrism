package io.foliumprism.model.graph;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.application.task.exception.TaskException;
import io.foliumprism.model.*;
import io.foliumprism.api.task.enums.TaskStage;
import io.foliumprism.model.diagnostic.ModelDiagnostic;
import io.foliumprism.model.evidence.SourceEvidence;
import io.foliumprism.workspace.enums.ProjectionState;
import io.foliumprism.workspace.input.FileFingerprint;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static io.foliumprism.api.task.enums.ResourceLimit.*;
import static io.foliumprism.model.enums.Dimension.*;
import static io.foliumprism.model.enums.RecordType.*;
import static org.junit.jupiter.api.Assertions.*;

class GraphTest {

    private final ModelVersion version = new ModelVersion(UUID.randomUUID(), "0".repeat(64));
    private final SemanticRecord workspace = version.record(new Workspace("demo"));
    private final SemanticRecord repo = version.record(new Repository("orders", "DIRECTORY", null, null));
    private final SemanticRecord module = version.record(new SourceModule(repo.id(), "app", List.of("src")));
    private final SemanticRecord binding = version.record(SourceEvidence.manual(repo.id(), "binding", 0,
            "orders", "service", version.inputId()));
    private final Service service = new Service(repo.id(), "app", List.of(module.id()), List.of("service"), "test");

    @Test
    void sealsTheReceiverEvenWhenTheProducerExitsAbnormally() {
        AtomicReference<Consumer<SemanticRecord>> receiver = new AtomicReference<>();
        IllegalStateException stopped = new IllegalStateException("停止贡献");
        assertSame(stopped, assertThrows(IllegalStateException.class, () ->
                SemanticGraph.assemble(version, add -> {
                    receiver.set(add);
                    add.accept(workspace);
                    throw stopped;
                }, TaskBudget.defaults(), () -> {}, bytes -> true)));
        assertThrows(IllegalStateException.class, () -> receiver.get().accept(repo));
    }

    @Test
    void aCaughtRejectionStillInvalidatesTheWholeGraph() {
        TaskBudget limit = TaskBudget.defaults().with(RECORDS, 1);
        AtomicReference<TaskException> first = new AtomicReference<>();
        TaskException failure = assertThrows(TaskException.class, () ->
                SemanticGraph.assemble(version, add -> {
                    add.accept(workspace);
                    first.set(assertThrows(TaskException.class, () -> add.accept(repo)));
                    assertSame(first.get(), assertThrows(TaskException.class, () -> add.accept(workspace)));
                }, limit, () -> {}, bytes -> true));
        assertSame(first.get(), failure);
        assertEquals(TaskCode.RESOURCE_LIMIT, failure.code());
    }

    @Test
    void aSuppressedReservationErrorCannotPublishEarlierRecords() {
        AssertionError stopped = new AssertionError("预留中断");
        AtomicBoolean reserved = new AtomicBoolean();
        assertSame(stopped, assertThrows(AssertionError.class, () ->
                SemanticGraph.assemble(version, add -> {
                    add.accept(workspace);
                    assertSame(stopped, assertThrows(AssertionError.class, () -> add.accept(repo)));
                }, TaskBudget.defaults(), () -> {}, bytes -> {
                    if (reserved.getAndSet(true)) {
                        throw stopped;
                    }
                    return true;
                })));
    }

    @Test
    void aCaughtInvalidContributionCannotLeaveAPartialGraph() {
        ModelVersion foreign = new ModelVersion(UUID.randomUUID(), version.inputId());
        assertThrows(IllegalArgumentException.class, () ->
                SemanticGraph.assemble(version, add -> {
                    add.accept(workspace);
                    assertThrows(IllegalArgumentException.class, () -> add.accept(foreign.record(repo.fact())));
                }, TaskBudget.defaults(), () -> {}, bytes -> true));
    }

    @Test
    void indexesEachVersionIndependentlyAndNeverOverwritesAConflictingRevision() {
        List<SemanticRecord> inputs = new ArrayList<>(List.of(workspace, repo, repo, module));
        SemanticGraph graph = build(inputs);
        inputs.clear();
        assertSame(repo, graph.get(repo.id()));
        assertEquals(List.of(repo), graph.records(REPOSITORY));
        assertThrows(UnsupportedOperationException.class, () -> graph.records(REPOSITORY).clear());
        assertThrows(IllegalArgumentException.class, () -> build(List.of(workspace, module)));
        assertThrows(IllegalArgumentException.class, () -> build(List.of(workspace, version.record(new Workspace("other")))));
        ModelVersion other = new ModelVersion(version.workspace(), "1".repeat(64));
        assertThrows(IllegalArgumentException.class, () -> build(List.of(workspace, other.record(repo.fact()))));
    }

    @Test
    void reversesTypedDependenciesAndRejectsStaleOrMissingEvidence() {
        SemanticRecord value = version.record(service, Basis.derive("service", "1", List.of(binding), List.of(module)));
        SemanticGraph graph = build(List.of(value, module, binding, repo, workspace));
        assertEquals(List.of(binding), graph.sources(value.id()));
        assertEquals(List.of(value), graph.dependents(binding.id(), LOCATION));
        assertEquals(List.of(value), graph.dependents(module.id(), SEMANTIC));
        assertTrue(graph.dependents(module.id(), LOCATION).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> build(List.of(value, module, repo, workspace)));
        SemanticRecord changed = version.record(SourceEvidence.manual(repo.id(), "binding", 0,
                "orders", "other", version.inputId()));
        assertThrows(IllegalArgumentException.class, () -> build(List.of(value, module, changed, repo, workspace)));
    }

    @Test
    void checksInclusiveBudgetAndStopsWhenTheTaskIsCancelledDuringValidation() {
        List<SemanticRecord> records = List.of(workspace, repo, module);
        TaskBudget budget = TaskBudget.defaults().with(RECORDS, 3);
        SemanticGraph.build(version, records, budget, () -> {});
        assertEquals(TaskCode.RESOURCE_LIMIT, assertThrows(TaskException.class, () ->
                SemanticGraph.build(version, records, budget.with(RECORDS, 2), () -> {})).code());
        AtomicBoolean exhausted = new AtomicBoolean();
        Iterable<SemanticRecord> source = () -> java.util.stream.Stream.concat(records.stream(),
                java.util.stream.Stream.of(workspace).filter(ignored -> {
                    exhausted.set(true);
                    return false;
                })).iterator();
        assertEquals(TaskCode.CANCELLED, assertThrows(TaskException.class, () -> SemanticGraph.build(version,
                source, budget, () -> {
                    if (exhausted.get()) {
                        throw new TaskException(TaskCode.CANCELLED);
                    }
                })).code());
    }

    @Test
    void neverAcceptsAnUnknownOrForeignRepositoryBinding() {
        SemanticRecord owner = version.record(service);
        SemanticRecord foreign = version.record(SourceEvidence.manual(owner.id(), "binding", 0,
                "products", "service", version.inputId()));
        SemanticRecord products = version.record(new Repository("products", "DIRECTORY", null, null));
        assertThrows(IllegalArgumentException.class, () -> build(List.of(workspace, repo, module, owner, foreign)));
        assertThrows(IllegalArgumentException.class, () ->
                build(List.of(workspace, repo, module, owner, foreign, products)));
    }

    @Test
    void manualSelectionReferencesAnApprovedRepositoryInsteadOfAFile() {
        SemanticRecord owner = version.record(service);
        Configuration selected = Configuration.binding(owner.id(), "orders", "service");
        SemanticRecord row = version.record(selected, Basis.direct(binding));
        SemanticGraph graph = build(List.of(workspace, repo, module, owner, binding, row));
        assertEquals(List.of("BINDING", "orders"), selected.data().get("origin_key"));
        assertEquals(List.of(binding), graph.sources(row.id()));
        SemanticRecord wrong = version.record(Configuration.binding(owner.id(), "orders", "another"), Basis.direct(binding));
        assertThrows(IllegalArgumentException.class, () -> build(List.of(workspace, repo, module, owner, binding, wrong)));
    }

    @Test
    void unavailableFileCannotEstablishAPublicValueOrCircularOverrides() {
        SemanticRecord owner = version.record(service);
        SemanticRecord file = version.record(new SourceFile(repo.id(), module.id(), "app.yml", FileFingerprint.unavailable()));
        SemanticRecord unsupported = version.record(new Configuration(owner.id(), file.id(), 0,
                ProjectionState.KNOWN, "service", List.of()));
        assertThrows(IllegalArgumentException.class, () ->
                build(List.of(workspace, repo, module, owner, file, unsupported)));
        SemanticRecord first = version.record(new Configuration(owner.id(), file.id(), 0,
                ProjectionState.UNKNOWN, null, List.of()));
        SemanticRecord second = version.record(new Configuration(owner.id(), file.id(), 1,
                ProjectionState.UNKNOWN, null, List.of(first.id())));
        build(List.of(workspace, repo, module, owner, file, first, second));
        SemanticRecord cycle = version.record(new Configuration(owner.id(), file.id(), 0,
                ProjectionState.UNKNOWN, null, List.of(second.id())));
        assertThrows(IllegalArgumentException.class, () ->
                build(List.of(workspace, repo, module, owner, file, cycle, second)));
    }

    @Test
    void visibilityLimitCannotDeleteDiagnosticsOrInvalidateTheUnderlyingGraph() {
        List<SemanticRecord> items = new ArrayList<>(List.of(workspace, repo));
        for (int i = 0; i < 2; i++) {
            items.add(version.record(new ModelDiagnostic(repo.id(), TaskCode.MISSING_SOURCE, TaskStage.RESOLVE, i)));
        }
        SemanticGraph graph = SemanticGraph.build(version, items, TaskBudget.defaults().with(DIAGNOSTICS, 1), () -> {});
        assertEquals(2, graph.records(DIAGNOSTIC).size());
        assertEquals(1, graph.diagnostics().size());
        assertEquals(2, graph.diagnosticCounts().get(TaskCode.MISSING_SOURCE));
    }

    private SemanticGraph build(List<SemanticRecord> records) {
        return SemanticGraph.build(version, records, TaskBudget.defaults(), () -> {});
    }

    @Test
    void graphUsageFollowsUniqueAcceptedRowsAndChargedBytes() {
        List<Long> charges = new ArrayList<>();
        SemanticGraph graph = SemanticGraph.assemble(version, add -> List.of(workspace, repo, repo).forEach(add),
                TaskBudget.defaults(), () -> {}, charges::add);
        assertEquals(2, graph.usage().records());
        assertEquals(0, graph.usage().relations());
        assertEquals(2, charges.size());
        assertEquals(charges.getFirst() + charges.getLast(), graph.usage().chargedBytes());
    }
}
