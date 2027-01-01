package io.foliumprism.query.search;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.enums.ResourceLimit;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.api.task.enums.TaskStage;
import io.foliumprism.model.Basis;
import io.foliumprism.model.ModelVersion;
import io.foliumprism.model.Repository;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.Workspace;
import io.foliumprism.model.diagnostic.ModelDiagnostic;
import io.foliumprism.model.entity.Condition;
import io.foliumprism.model.evidence.SourceEvidence;
import io.foliumprism.model.graph.SemanticGraph;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class VisibleDetailsTest {

    private final ModelVersion version = new ModelVersion(UUID.randomUUID(), "0".repeat(64));
    private final SemanticRecord workspace = version.record(new Workspace("sample"));

    @Test
    void diagnosticsBySubjectRemainCompleteAndReadOnlyWhenTheSummaryIsLimited() {
        SemanticRecord first = diagnostic(0);
        SemanticRecord second = diagnostic(1);
        SemanticGraph graph = SemanticGraph.build(version, List.of(workspace, first, second),
                TaskBudget.defaults().with(ResourceLimit.DIAGNOSTICS, 1), () -> {});
        assertEquals(1, graph.diagnostics().size());
        List<SemanticRecord> details = graph.diagnosticsFor(workspace.id());
        assertEquals(2, details.size());
        assertTrue(details.containsAll(List.of(first, second)));
        assertTrue(graph.diagnosticsFor(first.id()).isEmpty());
        assertThrows(UnsupportedOperationException.class, details::clear);
    }

    @Test
    void stopsAtHiddenDependenciesAndHidesOperandsWithTheirEvidence() {
        SemanticRecord repo = version.record(new Repository("shop", "DIRECTORY", null, null));
        SemanticRecord source = version.record(SourceEvidence.manual(repo.id(), "binding", 0,
                "shop", "orders", version.inputId()));
        SemanticRecord direct = version.record(diagnostic(0).fact(), Basis.direct(source));
        SemanticRecord derived = version.record(diagnostic(1).fact(),
                Basis.derive("binding", "1", List.of(), List.of(direct)));
        SemanticGraph graph = SemanticGraph.build(version, List.of(workspace, repo, source, direct, derived),
                TaskBudget.defaults(), () -> {});
        VisibleDetails allowed = new VisibleDetails(graph, new SearchAccess(Set.of()));
        assertEquals(List.of(source.id()), allowed.evidenceIds(derived.id()));
        for (String hidden : List.of(source.id(), direct.id(), repo.id())) {
            VisibleDetails restricted = new VisibleDetails(graph, new SearchAccess(Set.of(hidden)));
            assertTrue(restricted.evidenceIds(derived.id()).isEmpty());
        }
        VisibleDetails restricted = new VisibleDetails(graph, new SearchAccess(Set.of(repo.id(), direct.id())));
        List<Condition> conditions = List.of(new Condition("HEADER", "=", "retail", true, source.id()));
        assertEquals(List.of(conditions.getFirst().tuple()), allowed.conditions(conditions));
        assertFalse(restricted.conditions(conditions).toString().contains("retail"));
        assertFalse(restricted.conditions(conditions).toString().contains(source.id()));
        assertEquals(1, restricted.diagnostics(workspace.id()).size());
    }

    private SemanticRecord diagnostic(int ordinal) {
        return version.record(new ModelDiagnostic(workspace.id(), TaskCode.MISSING_SOURCE, TaskStage.RESOLVE, ordinal));
    }
}
