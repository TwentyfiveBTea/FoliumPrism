package io.foliumprism.query.trace;

import io.foliumprism.api.query.TraceQuery;
import io.foliumprism.model.SemanticRecord;
import io.foliumprism.model.graph.SemanticGraph;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.foliumprism.model.enums.RelationKind.*;
import static io.foliumprism.resolution.enums.State.*;
import static org.junit.jupiter.api.Assertions.*;

class GraphTraceTest {

    @Test
    void keepsBothRoutesThroughSharedSuccessorsAndStopsOnPathLocalRecursion() throws Exception {
        TraceFacts facts = new TraceFacts();
        SemanticRecord load = facts.method("load");
        SemanticRecord find = facts.method("find");
        facts.call(load, 0, find);
        facts.call(load, 1, find);
        facts.call(find, 0, load);

        List<Map<String, Object>> rows = facts.trace(load, false, 12);
        assertEquals(List.of("CONTAINS", "CONTAINS", "JAVA_CALL", "JAVA_CALL",
                        "CONTAINS", "CONTAINS", "JAVA_CALL", "JAVA_CALL"),
                rows.stream().map(row -> row.get("kind")).toList());
        assertEquals(List.of(1, 1, 2, 2, 3, 3, 4, 4), rows.stream().map(row -> ((List<?>) row.get("path")).size()).toList());
        assertEquals(2, rows.stream().filter(row -> Boolean.TRUE.equals(row.get("back_reference"))).count());
        assertEquals(rows.get(6).get("id"), rows.get(7).get("id"));
        assertNotEquals(rows.get(6).get("path"), rows.get(7).get("path"));
        assertEquals(8, facts.visited);
        assertEquals(rows.subList(0, 4), facts.trace(load, false, 2));
        Collections.reverse(facts.inputs);
        assertEquals(rows, facts.trace(load, false, 12));
        List<Map<String, Object>> reverse = facts.trace(load, true, 12);
        assertEquals(List.of(1, 2, 3, 3, 4, 4), reverse.stream().map(row -> ((List<?>) row.get("path")).size()).toList());
        assertEquals(2, reverse.stream().filter(row -> Boolean.TRUE.equals(row.get("back_reference"))).count());
    }

    @Test
    void chargesOneVisitAtATimeAndPreservesStableLayerOrder() throws Exception {
        TraceFacts facts = new TraceFacts();
        SemanticRecord load = facts.method("load");
        SemanticRecord find = facts.method("find");
        SemanticRecord first = facts.call(load, 0, find);
        SemanticRecord second = facts.call(load, 1, find);
        SemanticGraph graph = facts.graph();
        GraphTrace stream = new GraphTrace(graph, new TraceQuery(load.id(), false, 2, Set.of(), Set.of(RESOLVED)));
        assertEquals(0, facts.visited);
        assertTrue(stream.retainedBytes() > 0);
        assertEquals(graph.outgoing(load.id(), CONTAINS).getFirst().id(facts.version.workspace()),
                stream.next(facts).get("id"));
        assertEquals(1, facts.visited);
        stream.next(facts);
        assertEquals(List.of(first.id(), second.id()).stream().sorted().toList(),
                List.of(stream.next(facts).get("from_id"), stream.next(facts).get("from_id")));
        assertNull(stream.next(facts));
        assertEquals(4, facts.visited);
        assertTrue(facts.trace(new TraceQuery(load.id(), false, 2, Set.of(CONTAINS), Set.of(CANDIDATE))).isEmpty());
        assertEquals(6, facts.visited);
    }
}
