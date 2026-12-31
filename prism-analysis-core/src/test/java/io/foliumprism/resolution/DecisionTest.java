package io.foliumprism.resolution;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.enums.ResourceLimit;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.application.task.exception.TaskException;
import io.foliumprism.model.enums.RelationKind;
import io.foliumprism.resolution.enums.Verdict;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static io.foliumprism.resolution.enums.State.*;
import static io.foliumprism.resolution.enums.Verdict.*;
import static org.junit.jupiter.api.Assertions.*;

class DecisionTest {

    private static final String REQUEST = "entity_" + "f".repeat(64);
    private static final String FIRST = "entity_" + "1".repeat(64);
    private static final String SECOND = "entity_" + "2".repeat(64);
    private static final String POST = "entity_" + "3".repeat(64);
    private static final String SOURCE = "source_evidence_" + "a".repeat(64);
    private static final List<?> CONTEXT = List.of("direct", List.of(0, 0));

    private Option option(String target, Verdict verdict, String reason) {
        return new Option(target, verdict, List.of(reason), List.of(SOURCE));
    }

    private Decision resolve(boolean complete, String reason, Option... options) {
        return Decision.resolve(REQUEST, RelationKind.HTTP_MATCH, CONTEXT, complete, reason, List.of(options),
                TaskBudget.defaults());
    }

    @Test
    void resolvesOneSupportedTargetAndKeepsExclusions() {
        Option accepted = option(FIRST, ACCEPT, "MATCH");
        Option excluded = option(POST, EXCLUDE, "METHOD");

        Decision decision = resolve(true, "UNIQUE", excluded, accepted);

        assertEquals(RESOLVED, decision.state());
        assertEquals(List.of(accepted, excluded), decision.options());
        assertEquals(List.of(REQUEST, "HTTP_MATCH", List.of("direct", List.of(0, 0))), decision.key());
        assertEquals("SINGLE", decision.data().get("cardinality"));
        assertEquals("RESOLVED", decision.data().get("state"));
    }

    @Test
    void downgradesSupportedTargetsWhenAnyKeyConditionRemainsOpen() {
        Option first = option(FIRST, ACCEPT, "MATCH");
        Option second = option(SECOND, POSSIBLE, "UNKNOWN_HEADER");
        Option excluded = option(POST, EXCLUDE, "METHOD");

        Decision decision = resolve(true, "UNKNOWN_HEADER", excluded, first, second);

        assertEquals(CANDIDATE, decision.state());
        assertEquals(List.of(option(FIRST, POSSIBLE, "MATCH"), second, excluded), decision.options());
        assertEquals(decision.data(), resolve(true, "UNKNOWN_HEADER", second, first, excluded).data());
        assertEquals(CANDIDATE, resolve(true, "UNKNOWN_HEADER", second).state());
        assertEquals(CANDIDATE, resolve(true, "AMBIGUOUS", first, option(SECOND, ACCEPT, "MATCH")).state());
        Decision partial = resolve(false, "INCOMPLETE_SCOPE", first);
        assertEquals(CANDIDATE, partial.state());
        assertEquals(POSSIBLE, partial.options().getFirst().verdict());
    }

    @Test
    void mergesEvidenceOfTheSameTargetWithoutCountingAnotherChoice() {
        String extra = "source_evidence_" + "2".repeat(64);
        Option first = option(FIRST, ACCEPT, "PATH");
        Option same = new Option(FIRST, ACCEPT, List.of("METHOD"), List.of(extra));

        Decision decision = resolve(true, "UNIQUE", first, same);

        assertEquals(RESOLVED, decision.state());
        assertEquals(List.of(new Option(FIRST, ACCEPT, List.of("METHOD", "PATH"),
                List.of(extra, SOURCE))), decision.options());
        assertEquals(decision.data(), resolve(true, "UNIQUE", same, first).data());
        Option incomplete = option(FIRST, POSSIBLE, "UNKNOWN_HEADER");
        assertEquals(CANDIDATE, resolve(true, "UNKNOWN_HEADER", incomplete, first).state());
    }

    @Test
    void disagreementOverridesMissingInformationAndNeverSilentlyAcceptsATarget() {
        Option supported = option(FIRST, ACCEPT, "MATCH");
        Option rejected = option(FIRST, EXCLUDE, "METHOD");
        Option second = option(SECOND, ACCEPT, "MATCH");
        Option post = option(POST, EXCLUDE, "METHOD");

        Decision decision = resolve(false, "BINDING_CONFLICT", second, supported, rejected, post);

        assertEquals(CONFLICT, decision.state());
        assertEquals(List.of(DISPUTED, DISPUTED, EXCLUDE),
                decision.options().stream().map(Option::verdict).toList());
        assertEquals(List.of("MATCH", "METHOD"), decision.options().getFirst().reasons());
        assertEquals(decision.data(), resolve(false, "BINDING_CONFLICT", post, rejected, supported, second).data());
        assertEquals(CONFLICT, resolve(true, "DUPLICATE_MAPPING", option(FIRST, DISPUTED, "DUPLICATE"),
                option(SECOND, DISPUTED, "DUPLICATE")).state());
    }

    @Test
    void preservesStoppingReasonAndConflictEvenWithoutATarget() {
        Decision missing = resolve(false, "MISSING_SOURCE");
        assertEquals(UNRESOLVED, missing.state());
        assertTrue(missing.options().isEmpty());
        assertEquals("MISSING_SOURCE", missing.reason());

        Option rejected = option(POST, EXCLUDE, "METHOD");
        Decision noRoute = resolve(true, "NO_ROUTE", rejected);
        assertEquals(UNRESOLVED, noRoute.state());
        assertEquals(List.of(rejected), noRoute.options());
        assertEquals("NO_ROUTE", noRoute.reason());

        Decision conflict = Decision.resolve(REQUEST, RelationKind.TARGET_SERVICE, CONTEXT, false,
                true, "BINDING_CONFLICT", List.of(), TaskBudget.defaults());
        assertEquals(CONFLICT, conflict.state());
        assertTrue(conflict.options().isEmpty());
    }

    @Test
    void checksBudgetBeforeGroupingOrDiscardingAnyCandidate() {
        TaskBudget budget = TaskBudget.defaults().with(ResourceLimit.OPTIONS, 1);
        Option first = option(FIRST, ACCEPT, "MATCH");
        assertEquals(RESOLVED, Decision.resolve(REQUEST, RelationKind.HTTP_MATCH, CONTEXT, true,
                "MATCH", List.of(first), budget).state());
        TaskException failure = assertThrows(TaskException.class, () ->
                Decision.resolve(REQUEST, RelationKind.HTTP_MATCH, CONTEXT, true, "AMBIGUOUS",
                        List.of(first, option(SECOND, ACCEPT, "MATCH")), budget));
        assertEquals(TaskCode.RESOURCE_LIMIT, failure.code());
    }

    @Test
    void copiesAllInputsAndKeepsTargetOutOfLogicalIdentity() {
        UUID workspace = UUID.fromString("00000000-0000-4000-8000-000000000001");
        List<String> reasons = new ArrayList<>(List.of("MATCH"));
        List<String> sources = new ArrayList<>(List.of(SOURCE));
        List<Option> options = new ArrayList<>(List.of(new Option(FIRST, ACCEPT, reasons, sources)));
        List<Integer> slot = new ArrayList<>(List.of(0, 0));
        Decision decision = Decision.resolve(REQUEST, RelationKind.HTTP_MATCH, List.of("direct", slot),
                true, "MATCH", options, TaskBudget.defaults());
        reasons.clear();
        sources.clear();
        options.clear();
        slot.clear();
        assertEquals(CONTEXT, decision.contextKey());
        assertEquals(List.of(option(FIRST, ACCEPT, "MATCH")), decision.options());
        assertThrows(UnsupportedOperationException.class, () -> decision.options().clear());
        assertThrows(UnsupportedOperationException.class, () -> decision.options().getFirst().reasons().clear());
        Decision changed = resolve(true, "MATCH", option(SECOND, ACCEPT, "MATCH"));
        assertEquals(decision.id(workspace), changed.id(workspace));
        assertNotEquals(decision.data(), changed.data());
    }

    @Test
    void rejectsWrongSubjectsTargetsAndUnstableOrSensitiveFields() {
        assertThrows(IllegalArgumentException.class, () -> Decision.resolve(REQUEST, RelationKind.HANDLED_BY,
                CONTEXT, true, "MATCH", List.of(), TaskBudget.defaults()));
        assertThrows(IllegalArgumentException.class, () -> Decision.resolve(REQUEST, RelationKind.JAVA_CALL,
                CONTEXT, true, "MATCH", List.of(), TaskBudget.defaults()));
        assertThrows(IllegalArgumentException.class, () -> Decision.resolve(REQUEST, RelationKind.TARGET_SERVICE,
                CONTEXT, true, "MATCH", List.of(option(FIRST, ACCEPT, "MATCH")), TaskBudget.defaults()));
        assertThrows(IllegalArgumentException.class, () -> Decision.resolve(REQUEST, RelationKind.HTTP_MATCH,
                List.of("direct", FIRST), true, "NO_ROUTE", List.of(), TaskBudget.defaults()));
        assertThrows(IllegalArgumentException.class, () -> resolve(false, "token=synthetic_secret"));
        assertThrows(IllegalArgumentException.class, () -> option(FIRST, ACCEPT, "token=synthetic_secret"));
        assertThrows(IllegalArgumentException.class, () -> new Option(FIRST, ACCEPT, List.of("MATCH"), List.of(FIRST)));
        assertThrows(IllegalArgumentException.class, () ->
                new Option(FIRST, ACCEPT, List.of("MATCH", "MATCH"), List.of(SOURCE)));
    }
}
