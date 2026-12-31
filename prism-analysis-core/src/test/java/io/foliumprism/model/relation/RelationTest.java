package io.foliumprism.model.relation;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.model.ModelVersion;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.resolution.Decision;
import io.foliumprism.resolution.Option;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static io.foliumprism.model.enums.RelationKind.*;
import static io.foliumprism.resolution.enums.State.*;
import static io.foliumprism.resolution.enums.Verdict.*;
import static org.junit.jupiter.api.Assertions.*;

class RelationTest {

    @Test
    void onlyViableTargetsCanProduceEdgesAndTheirStateComesFromTheGroup() {
        ModelVersion version = new ModelVersion(UUID.randomUUID(), "0".repeat(64));
        String subject = "entity_" + "a".repeat(64);
        Option accepted = new Option("entity_" + "b".repeat(64), ACCEPT, List.of("MATCH"), List.of());
        Option excluded = new Option("entity_" + "c".repeat(64), EXCLUDE, List.of("METHOD"), List.of());
        Decision decision = Decision.resolve(subject, HTTP_MATCH, List.of("direct", List.of(0, 0)),
                false, "INCOMPLETE", List.of(accepted, excluded), TaskBudget.defaults());
        SemanticRecord record = version.record(decision);
        Relation projected = Relation.project(record, decision.options().getFirst(), List.of());
        assertEquals(CANDIDATE, projected.state());
        assertEquals(record.id(), projected.decisionId());
        assertEquals(subject, projected.fromId());
        assertEquals(accepted.targetId(), projected.toId());
        assertThrows(IllegalArgumentException.class, () -> Relation.project(record, excluded, List.of()));
        assertThrows(IllegalArgumentException.class, () -> Relation.project(record, accepted, List.of()));
        assertThrows(IllegalArgumentException.class, () -> Relation.structure(HTTP_MATCH, subject, accepted.targetId(), subject));
    }
}
