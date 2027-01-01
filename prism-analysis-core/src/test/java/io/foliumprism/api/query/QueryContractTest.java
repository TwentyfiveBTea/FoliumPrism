package io.foliumprism.api.query;

import io.foliumprism.api.query.enums.QueryStatus;
import io.foliumprism.api.query.exception.QueryException;
import io.foliumprism.model.enums.RelationKind;
import io.foliumprism.resolution.enums.State;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class QueryContractTest {

    private static final String ID = "symbol_" + "1".repeat(64);

    @Test
    void selectorsPreserveExactValuesAndRejectMixedModes() {
        assertEquals(ID, SearchQuery.byId(ID).id());
        assertEquals("/Case", new SearchQuery(null, "HTTP_ENDPOINT", "Items", "/Case", null).path());
        assertThrows(IllegalArgumentException.class, () -> new SearchQuery(ID, "SYMBOL", null, null, null));
        assertThrows(IllegalArgumentException.class, () -> new SearchQuery(null, null, null, null, null));
        assertThrows(IllegalArgumentException.class, () -> SearchQuery.byId("random"));
        assertThrows(IllegalArgumentException.class, () -> SearchQuery.byKind("unknown"));
        assertEquals(QueryStatus.UNSUPPORTED, assertThrows(QueryException.class,
                () -> SearchQuery.byKind("BEAN")).status());
    }

    @Test
    void traceFiltersAreImmutableAndOnlyUseRealEdgeStates() {
        Set<State> states = EnumSet.of(State.CANDIDATE);
        TraceQuery query = new TraceQuery(ID, true, 12, Set.of(RelationKind.CONTAINS), states);
        states.clear();
        assertEquals(Set.of(State.CANDIDATE), query.states());
        assertThrows(UnsupportedOperationException.class, () -> query.relations().clear());
        assertEquals(6, TraceQuery.forward(ID).depth());
        for (int depth : new int[]{0, 13}) {
            assertThrows(IllegalArgumentException.class, () -> new TraceQuery(ID, false, depth, Set.of(), Set.of()));
        }
        assertThrows(IllegalArgumentException.class,
                () -> new TraceQuery(ID, true, 1, Set.of(), Set.of(State.UNRESOLVED)));
    }

    @Test
    void deliveredRecordsAreDeeplyImmutable() {
        List<String> ids = new ArrayList<>(List.of(ID));
        QueryResponse response = new QueryResponse(QueryStatus.OK, Map.of("status", "OK", "items", ids));
        ids.clear();
        assertEquals(List.of(ID), response.fields().get("items"));
        assertThrows(UnsupportedOperationException.class, () -> ((List<?>) response.fields().get("items")).clear());
        assertFalse(response.toString().contains(ID));
    }
}
