package io.foliumprism.query.trace;

import io.foliumprism.api.query.TraceQuery;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.graph.SemanticGraph;
import io.foliumprism.model.symbol.Occurrence;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static io.foliumprism.model.enums.RelationKind.*;
import static org.junit.jupiter.api.Assertions.*;

class JavaTraceTest {

    @Test
    void followsOnlyTheBoundOverloadAndKeepsBothSitesEvenWithOneCaller() throws Exception {
        TraceFacts facts = new TraceFacts();
        SemanticRecord load = facts.method("load");
        SemanticRecord find = facts.method("find");
        SemanticRecord overload = facts.method("find", "long");
        SemanticRecord first = facts.call(load, 0, find);
        SemanticRecord second = facts.call(load, 1, find);

        List<Map<String, Object>> forward = facts.trace(load, false, 2);
        List<Map<String, Object>> reverse = facts.trace(find, true, 2);
        assertEquals(4, forward.size());
        assertEquals(4, reverse.size());
        assertEquals(Set.of(first.id(), second.id()), reverse.subList(0, 2).stream()
                .map(row -> row.get("site_id")).collect(Collectors.toSet()));
        assertEquals(Set.of(load.id()), reverse.subList(2, 4).stream()
                .map(row -> row.get("from_id")).collect(Collectors.toSet()));
        assertEquals(forward.stream().map(row -> row.get("id")).collect(Collectors.toSet()),
                reverse.stream().map(row -> row.get("id")).collect(Collectors.toSet()));
        SemanticGraph graph = facts.graph();
        for (Map<String, Object> row : reverse.subList(0, 2)) {
            String site = (String) row.get("site_id");
            assertEquals(find.id(), row.get("to_id"));
            assertEquals(site, row.get("from_id"));
            assertEquals("SIGNATURE", row.get("reason"));
            assertEquals(graph.decisions(site, JAVA_CALL).getFirst().id(facts.version.workspace()), row.get("decision_id"));
            assertEquals(graph.sources((String) row.get("id")).stream().map(SemanticRecord::id).toList(),
                    row.get("source_evidence_ids"));
        }
        assertTrue(facts.trace(new TraceQuery(overload.id(), true, 2, Set.of(JAVA_CALL), Set.of())).isEmpty());
    }

    @Test
    void returnsUnresolvedDecisionAndDirectProofWithoutInventingAnEdge() throws Exception {
        TraceFacts facts = new TraceFacts();
        SemanticRecord caller = facts.method("load");
        TraceFacts.CallSite call = facts.site(caller, 0,
                new Occurrence.Reference("?", "find", List.of(), "MISSING_DEPENDENCY"));
        SemanticRecord site = call.point();
        SemanticRecord source = call.source();
        SemanticRecord decision = facts.decide(site, JAVA_CALL, "MISSING_DEPENDENCY", List.of(),
                List.of(source), List.of(site));

        List<Map<String, Object>> rows = facts.trace(caller, false, 2);
        assertEquals(2, rows.size());
        Map<String, Object> stop = rows.getLast();
        assertEquals(List.of(call.contains().id()), stop.get("path"));
        assertEquals(decision.id(), stop.get("id"));
        assertEquals("MISSING_DEPENDENCY", stop.get("reason"));
        assertEquals("UNRESOLVED", stop.get("state"));
        assertEquals(site.id(), stop.get("site_id"));
        assertEquals(List.of(source.id()), stop.get("source_evidence_ids"));
        assertFalse(stop.containsKey("to_id"));
        assertEquals("MISSING_DEPENDENCY", ((Map<?, ?>) ((List<?>) stop.get("diagnostics")).getFirst()).get("code"));
        assertEquals(1, facts.visited);
        // 断点本身不增加关系深度
        assertEquals(rows, facts.trace(caller, false, 1));
        assertEquals(2, facts.visited);
    }
}
