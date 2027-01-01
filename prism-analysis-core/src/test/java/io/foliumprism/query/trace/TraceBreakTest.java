package io.foliumprism.query.trace;

import io.foliumprism.api.query.TraceQuery;
import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.model.Basis;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.symbol.Occurrence;
import io.foliumprism.resolution.Decision;
import io.foliumprism.resolution.Option;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.foliumprism.model.enums.RelationKind.*;
import static io.foliumprism.resolution.enums.State.*;
import static io.foliumprism.resolution.enums.Verdict.*;
import static org.junit.jupiter.api.Assertions.*;

class TraceBreakTest {

    @Test
    void separatesAnEmptyDirectionFromFiltersAndRestrictedTargets() throws Exception {
        TraceFacts facts = new TraceFacts();
        SemanticRecord caller = facts.method("load");
        SemanticRecord method = facts.method("find");
        SemanticRecord site = facts.call(caller, 0, method);

        Map<String, Object> stop = facts.trace(method, false, 1).getFirst();
        assertEquals(method.id(), stop.get("site_id"));
        assertEquals("NO_OUTGOING", stop.get("reason"));
        assertEquals(List.of(), stop.get("path"));
        assertFalse(((List<?>) stop.get("source_evidence_ids")).isEmpty());
        assertEquals("NO_INCOMING", facts.trace(caller, true, 1).getFirst().get("reason"));
        assertTrue(facts.trace(new TraceQuery(caller.id(), false, 1, Set.of(JAVA_CALL), Set.of())).isEmpty());
        assertTrue(facts.trace(new TraceQuery(site.id(), false, 1, Set.of(JAVA_CALL), Set.of(CONFLICT))).isEmpty());
        facts.hidden = Set.of(method.id());
        assertTrue(facts.trace(site, false, 1).isEmpty());
        assertTrue(facts.trace(method, false, 1).isEmpty());
    }

    @Test
    void keepsConflictWithoutAnEdgeAndHonorsTheStatusFilter() throws Exception {
        TraceFacts facts = new TraceFacts();
        TraceFacts.CallSite call = facts.site(facts.method("load"), 0,
                new Occurrence.Reference("Client", "find", List.of(), null));
        SemanticRecord site = call.point();
        SemanticRecord source = call.source();
        Decision conflict = Decision.resolve(site.id(), JAVA_CALL, List.of("direct", TraceFacts.SLOT), true,
                true, "AMBIGUOUS_BINDING", List.of(), TaskBudget.defaults());
        facts.add(conflict, Basis.derive("test", "1", List.of(source), List.of(site)));

        List<Map<String, Object>> rows = facts.trace(new TraceQuery(site.id(), false, 1,
                Set.of(JAVA_CALL), Set.of(CONFLICT)));
        assertEquals(1, rows.size());
        assertEquals("CONFLICT", rows.getFirst().get("state"));
        assertEquals("AMBIGUOUS_BINDING", rows.getFirst().get("reason"));
        assertEquals(List.of(), rows.getFirst().get("path"));
        assertFalse(rows.getFirst().containsKey("to_id"));
        assertEquals(0, facts.visited);
        assertTrue(facts.trace(new TraceQuery(site.id(), false, 1, Set.of(), Set.of(RESOLVED))).isEmpty());
    }

    @Test
    void preservesCandidateAndConflictWhenShowingOnlyOneOfTwoOptions() throws Exception {
        TraceFacts facts = new TraceFacts();
        TraceFacts.CallSite call = facts.site(facts.method("load"), 0,
                new Occurrence.Reference("Client", "find", List.of(), null));
        SemanticRecord site = call.point();
        SemanticRecord source = call.source();
        SemanticRecord left = facts.method("find");
        SemanticRecord right = facts.method("find", "long");
        SemanticRecord first = facts.evidence(left, "void find()");
        SemanticRecord second = facts.evidence(right, "void find(long id)");
        for (boolean conflict : List.of(false, true)) {
            Decision decision = Decision.resolve(site.id(), JAVA_CALL, List.of("direct", TraceFacts.SLOT),
                    true, conflict, "AMBIGUOUS", List.of(
                            new Option(left.id(), ACCEPT, List.of("SIGNATURE"), List.of(first.id())),
                            new Option(right.id(), POSSIBLE, List.of("UNKNOWN_TYPE"), List.of(second.id()))),
                    TaskBudget.defaults());
            SemanticRecord record = facts.add(decision, Basis.derive("test", "1", List.of(source, first, second),
                    List.of(site, left, right)));
            String state = conflict ? "CONFLICT" : "CANDIDATE";
            GraphTrace stream = new GraphTrace(facts.graph(), TraceQuery.forward(site.id()));
            Map<String, Object> one = stream.next(facts);
            assertEquals(state, one.get("state"));
            assertEquals(2, ((List<?>) one.get("options")).size());
            assertNotEquals(one.get("to_id"), stream.next(facts).get("to_id"));
            assertNull(stream.next(facts));

            facts.hidden = Set.of(right.id());
            List<Map<String, Object>> rows = facts.trace(site, false, 1);
            assertEquals(1, rows.size());
            assertEquals(left.id(), rows.getFirst().get("to_id"));
            assertEquals(state, rows.getFirst().get("state"));
            assertEquals(1, ((List<?>) rows.getFirst().get("options")).size());
            assertFalse(rows.toString().contains(second.id()));
            assertFalse(rows.toString().contains(right.id()));
            facts.hidden = Set.of();
            facts.inputs.remove(record);
        }
    }
}
