package io.foliumprism.corpus;

import io.foliumprism.api.query.QueryLimits;
import io.foliumprism.api.query.QueryResponse;
import io.foliumprism.api.query.SearchQuery;
import io.foliumprism.api.query.TraceQuery;
import io.foliumprism.api.query.exception.QueryException;
import io.foliumprism.application.query.QueryAccess;
import io.foliumprism.application.query.QuerySession;
import io.foliumprism.application.query.QuerySnapshot;
import io.foliumprism.application.query.QueryWorkspace;
import io.foliumprism.model.enums.RecordType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static io.foliumprism.api.query.enums.QueryStatus.*;
import static org.junit.jupiter.api.Assertions.*;

class E01QueryTest {

    private static final SearchQuery PATH = new SearchQuery(null, "HTTP_ENDPOINT", "products",
            "/products/{sku}", null);
    private static final QueryLimits ONE = QueryLimits.defaults().withItems(1);
    private final AtomicReference<UUID> grant = new AtomicReference<>(UUID.randomUUID());
    private E01SemanticFacts facts;
    private QueryWorkspace workspace;
    private QueryAccess access;

    @BeforeEach
    void prepare(@TempDir Path root) throws Exception {
        facts = new E01SemanticFacts(root, "F01");
        workspace = new QueryWorkspace(facts.version.workspace());
        access = new QueryAccess(facts.version.workspace(), grant::get, id -> true);
    }

    private QuerySnapshot snapshot(boolean partial) {
        return QuerySnapshot.seal(facts.graph, "a".repeat(64), "b".repeat(64),
                partial ? List.of(List.of("orders", "PARSE", "SYNTAX_ERROR")) : List.of(), () -> {});
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(QueryResponse page) {
        return (List<Map<String, Object>>) ((Map<?, ?>) page.fields().get("result")).get("items");
    }

    private static String cursor(QueryResponse page) {
        return (String) ((Map<?, ?>) page.fields().get("page")).get("cursor");
    }

    @Test
    void evidenceAndMissingIdUseTheRequestedBound() {
        QueryLimits tiny = new QueryLimits(1, 10, 10, 16, 2, 1000);
        try (QuerySession reader = workspace.open(snapshot(false), access)) {
            String id = facts.graph.records(RecordType.SOURCE_EVIDENCE).getFirst().id();
            assertEquals(RESOURCE_LIMIT, assertThrows(QueryException.class,
                    () -> reader.evidence(id, false, tiny)).status());
            assertEquals(RESOURCE_LIMIT, assertThrows(QueryException.class, () -> reader.open(tiny)).status());
        }
        QueryLimits shortTime = new QueryLimits(1, 10, 10, 65536, 2, 1);
        QueryAccess delayed = new QueryAccess(access.workspace(), grant::get, id -> {
            long start = System.nanoTime();
            while (System.nanoTime() - start < 2_000_000L) {
                Thread.onSpinWait();
            }
            return true;
        });
        try (QuerySession reader = workspace.open(snapshot(false), delayed)) {
            assertEquals(RESOURCE_LIMIT, assertThrows(QueryException.class, () ->
                    reader.query(SearchQuery.byId("symbol_" + "0".repeat(64)), shortTime, null)).status());
        }
    }

    @Test
    void disabledAndFailurePathsNeverEchoUntrustedValues() {
        String secret = "secret_input";
        assertFalse(assertThrows(IllegalArgumentException.class, () -> SearchQuery.byKind(secret))
                .getMessage().contains(secret));
        assertFalse(assertThrows(IllegalArgumentException.class, () -> SearchQuery.byId(secret + "_" + "0".repeat(64)))
                .getMessage().contains(secret));
        QueryAccess cancelled = new QueryAccess(access.workspace(), grant::get, id -> true,
                ignored -> false, ignored -> false, () -> true);
        try (QuerySession reader = workspace.open(snapshot(false), cancelled)) {
            assertEquals(CANCELLED, assertThrows(QueryException.class, reader::open).status());
        }
    }

    @Test
    void countVisitedEdgesInRelationSearchAndRetainOriginalCandidateAcrossPages(@TempDir Path root) throws Exception {
        try (QuerySession reader = workspace.open(snapshot(false), access)) {
            QueryResponse page = reader.query(SearchQuery.byKind("RELATION"),
                    new QueryLimits(10, 20, 20, 65536, 1, 10000), null);
            assertEquals(PARTIAL, page.status());
            assertEquals("EDGE_LIMIT", ((Map<?, ?>) page.fields().get("page")).get("reason"));
            assertNull(cursor(page));
            assertEquals(1, items(page).size());
        }
        facts = new E01SemanticFacts(root, "F02");
        workspace = new QueryWorkspace(facts.version.workspace());
        access = new QueryAccess(facts.version.workspace(), grant::get, id -> true);
        try (QuerySession reader = workspace.open(snapshot(false), access)) {
            TraceQuery trace = TraceQuery.forward(facts.request.id());
            List<Map<String, Object>> merged = new ArrayList<>();
            String token = null;
            do {
                QueryResponse page = reader.trace(trace, ONE, token);
                merged.addAll(items(page));
                token = cursor(page);
            } while (token != null);
            assertEquals(items(reader.trace(trace)), merged);
            assertEquals(2, merged.stream().filter(row -> "HTTP_MATCH".equals(row.get("kind"))
                    && "CANDIDATE".equals(row.get("state"))).count());
        }
    }

    @Test
    void getAndPostAndReverseTraversalMergeWithoutChangingTheDecision() {
        try (QuerySession reader = workspace.open(snapshot(false), access)) {
            assertEquals("DETACHED", ((Map<?, ?>) reader.open().fields().get("freshness")).get("view"));
            QueryResponse first = reader.query(PATH, ONE, null);
            assertEquals(OK, first.status());
            assertNotNull(cursor(first));
            QueryResponse second = reader.query(PATH, ONE, cursor(first));
            assertNull(cursor(second));
            List<Map<String, Object>> endpoints = items(reader.query(PATH));
            assertEquals(endpoints, List.of(items(first).getFirst(), items(second).getFirst()));
            Map<String, Object> get = endpoints.stream().filter(row ->
                    List.of("GET").equals(((Map<?, ?>) row.get("methods")).get("values"))).findFirst().orElseThrow();
            TraceQuery reverse = TraceQuery.reverse((String) get.get("id"));
            List<Map<String, Object>> all = items(reader.trace(reverse));
            assertTrue(all.size() > 2);
            List<Map<String, Object>> combined = new ArrayList<>();
            String token = null;
            do {
                QueryResponse page = reader.trace(reverse, ONE, token);
                combined.addAll(items(page));
                token = cursor(page);
                assertTrue(combined.size() <= all.size());
            } while (token != null);
            assertEquals(all, combined);
            String id = facts.graph.records(RecordType.SOURCE_EVIDENCE).getFirst().id();
            assertEquals(OK, reader.evidence(id, false).status());
            QueryResponse denied = reader.evidence(id, true);
            assertEquals(PARTIAL, denied.status());
            assertFalse(((Map<?, ?>) denied.fields().get("result")).containsKey("snippet"));
        }
    }

    @Test
    void cursorCannotCrossReadersVersionsQueriesOrGrantEpochs() {
        try (QuerySession reader = workspace.open(snapshot(false), access);
             QuerySession other = workspace.open(snapshot(true), access)) {
            String token = cursor(reader.query(PATH, ONE, null));
            assertNotNull(token);
            assertEquals(INVALID_INPUT, assertThrows(QueryException.class,
                    () -> other.query(PATH, ONE, token)).status());
            assertThrows(QueryException.class, () -> reader.query(PATH, ONE.withItems(2), token));
            assertThrows(QueryException.class, () -> reader.query(SearchQuery.byKind("ENTITY"), ONE, token));
            grant.set(UUID.randomUUID());
            assertEquals(DENIED, assertThrows(QueryException.class, () -> reader.query(PATH, ONE, token)).status());
        }
    }

    @Test
    void distinguishesEmptyResultsGapsAndHiddenRecords() {
        SearchQuery empty = new SearchQuery(null, null, null, "/absent", null);
        String id = facts.request.id();
        QueryAccess filtered = new QueryAccess(facts.version.workspace(), grant::get, value -> !value.equals(id));
        try (QuerySession reader = workspace.open(snapshot(false), access);
             QuerySession partial = workspace.open(snapshot(true), access);
             QuerySession limited = workspace.open(snapshot(false), filtered)) {
            assertEquals(NO_MATCH, reader.query(empty).status());
            assertEquals(PARTIAL, partial.query(empty).status());
            assertEquals(NOT_FOUND, reader.query(SearchQuery.byId("entity_" + "0".repeat(64))).status());
            assertEquals(DENIED, assertThrows(QueryException.class,
                    () -> limited.query(SearchQuery.byId(id))).status());
            QueryResponse safe = limited.query(SearchQuery.byKind("FEIGN_REQUEST"));
            assertEquals(PARTIAL, safe.status());
            assertFalse(safe.fields().toString().contains(id));
        }
    }

    @Test
    void bytesIncludeEnvelopeAndLineFeed() {
        try (QuerySession reader = workspace.open(snapshot(false), access)) {
            SearchQuery single = SearchQuery.byId(facts.request.id());
            int full = reader.query(single).bytes().length + 1;
            QueryLimits exact = new QueryLimits(1, 1000, 2000, full, 20000, 10000);
            assertEquals(OK, reader.query(single, exact, null).status());
            QueryResponse tooSmall = reader.query(single,
                    new QueryLimits(1, 1000, 2000, full - 1, 20000, 10000), null);
            assertEquals(RESOURCE_LIMIT, tooSmall.status());
            assertNull(cursor(tooSmall));
            assertTrue(tooSmall.bytes().length < full - 1);
        }
    }
}
