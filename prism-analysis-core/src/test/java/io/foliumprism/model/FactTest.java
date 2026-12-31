package io.foliumprism.model;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.identity.StableIds;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static io.foliumprism.api.task.enums.ResourceLimit.*;
import static org.junit.jupiter.api.Assertions.*;

class FactTest {

    @Test
    void repositoryKeepsItsIdentityAcrossCommitsButChangesItsRevision() {
        UUID workspace = UUID.randomUUID();
        ModelVersion version = new ModelVersion(workspace, "0".repeat(64));
        SemanticRecord first = version.record(new Repository("demo", "GIT", "1".repeat(40), false));
        SemanticRecord second = version.record(new Repository("demo", "GIT", "2".repeat(40), false));
        assertEquals(StableIds.repository(workspace, "demo"), first.id());
        assertEquals(first.id(), second.id());
        assertNotEquals(first.revision().semanticHash(), second.revision().semanticHash());
        assertEquals(first.revision().locationHash(), second.revision().locationHash());
        assertEquals(first.revision().basisHash(), second.revision().basisHash());
    }

    @Test
    void graphLimitsArePartOfTheTaskBudget() {
        TaskBudget budget = TaskBudget.defaults();
        assertEquals(300_000, budget.limit(RECORDS));
        assertEquals(100_000, budget.limit(RELATIONS));
        assertEquals(1_000, budget.limit(OPTIONS));
    }
}
