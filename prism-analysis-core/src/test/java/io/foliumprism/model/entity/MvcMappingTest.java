package io.foliumprism.model.entity;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.application.task.exception.TaskException;
import io.foliumprism.model.entity.MvcMapping.Attribute;
import io.foliumprism.model.entity.MvcMapping.Input;
import io.foliumprism.model.entity.MvcMapping.Route;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static io.foliumprism.api.task.enums.ResourceLimit.MEMORY_BYTES;
import static io.foliumprism.api.task.enums.ResourceLimit.RECORDS;
import static io.foliumprism.api.task.enums.TaskCode.RESOURCE_LIMIT;
import static org.junit.jupiter.api.Assertions.*;

class MvcMappingTest {

    private static final String TYPE = "source_evidence_" + "1".repeat(64);
    private static final String METHOD = "source_evidence_" + "2".repeat(64);

    @Test
    void everyPathPairKeepsItsSourcePositionEvenWithRepeatedPrefixes() {
        Input type = new Input("RequestMapping", List.of(new Attribute("value", "/api/", TYPE),
                new Attribute("value", "/api/", TYPE)), TYPE);
        Input method = new Input("GetMapping", List.of(new Attribute("path", "orders", METHOD),
                new Attribute("path", "/users", METHOD)), METHOD);
        List<Route> routes = expand(type, method);
        assertEquals(List.of("/api/", "/api/"), MvcMapping.prefixes(type));
        assertEquals(List.of(0, 0, 1, 1), routes.stream().map(Route::prefixIndex).toList());
        assertEquals(List.of(0, 1, 0, 1), routes.stream().map(Route::pathIndex).toList());
        assertEquals(List.of(List.of("/api/", "orders"), List.of("/api/", "/users"),
                List.of("/api/", "orders"), List.of("/api/", "/users")),
                routes.stream().map(Route::pathParts).toList());
        assertEquals(List.of("/api/orders", "/api/users", "/api/orders", "/api/users"),
                routes.stream().map(MvcMappingTest::endpoint).map(Entity::fullPath).toList());
        assertEquals(List.of(""), MvcMapping.prefixes(null));
        assertEquals("/orders", endpoint(expand(null, method).getFirst()).fullPath());
    }

    @Test
    void refusesTheWholeProductBeforeEmittingRoutes() {
        Input type = new Input("RequestMapping", List.of(new Attribute("value", "/api", TYPE),
                new Attribute("value", "/test", TYPE)), TYPE);
        Input method = new Input("PostMapping", List.of(new Attribute("value", "orders", METHOD),
                new Attribute("value", "users", METHOD)), METHOD);
        for (TaskBudget budget : List.of(TaskBudget.defaults().with(RECORDS, 3),
                TaskBudget.defaults().with(MEMORY_BYTES, 8))) {
            List<Route> accepted = new ArrayList<>();
            TaskException exception = assertThrows(TaskException.class,
                    () -> MvcMapping.forEach(type, method, budget, () -> {}, accepted::add));
            assertEquals(RESOURCE_LIMIT, exception.code());
            assertTrue(accepted.isEmpty());
        }
        List<Route> accepted = new ArrayList<>();
        MvcMapping.forEach(type, method, TaskBudget.defaults().with(RECORDS, 4), () -> {}, accepted::add);
        assertEquals(4, accepted.size());
    }

    @Test
    void conflictsBetweenAliasesNeverProduceTwoConfirmedPaths() {
        Input method = new Input("GetMapping", List.of(), METHOD);
        Input aliases = new Input("RequestMapping", List.of(new Attribute("value", "/api", TYPE),
                new Attribute("path", "/api", TYPE)), TYPE);
        assertEquals(List.of("/api"), MvcMapping.prefixes(aliases));
        Input conflict = new Input("RequestMapping", List.of(new Attribute("value", "/api", TYPE),
                new Attribute("path", "/other", TYPE)), TYPE);
        assertEquals(List.of(""), MvcMapping.prefixes(conflict));
        Route unknown = expand(conflict, method).getFirst();
        assertTrue(unknown.uncertain());
        assertNull(endpoint(unknown).fullPath());
        assertEquals(List.of(new Condition("PATH", "ALIAS_CONFLICT", null, false, TYPE)), unknown.conditions());
    }

    @Test
    void onlyWholeVariableNamesDisappearFromComparison() {
        Input type = new Input("RequestMapping", List.of(new Attribute("path", "Store//A%2Fb/", TYPE)), TYPE);
        Input method = new Input("GetMapping", List.of(new Attribute("path", "/{sku}/", METHOD),
                new Attribute("path", "{id}/", METHOD), new Attribute("path", "prefix-{id}", METHOD)), METHOD);
        List<Route> routes = expand(type, method);
        Entity first = endpoint(routes.getFirst());
        assertEquals("/Store//A%2Fb/{sku}/", first.fullPath());
        assertEquals(List.of("Store", "", "A%2Fb", "{}", ""), first.segments());
        assertEquals(first.segments(), endpoint(routes.get(1)).segments());
        assertTrue(endpoint(routes.get(2)).uncertain());
        for (String path : List.of("/store//A%2Fb/{sku}/", "/Store/A%2Fb/{id}/", "/Store//A%2fb/{id}/",
                "/Store//A/b/{id}/", "/Store//A%2Fb/{sku}")) {
            Entity other = Entity.request("call", List.of(0, 0), "client", "store", HttpMethods.of("GET"),
                    List.of(path), List.of());
            assertNotEquals(first.segments(), other.segments());
        }
    }

    @Test
    void unknownOrRestrictedPathsStaySeparateAndNeverExposeTheirRawContents() {
        Input method = new Input("GetMapping", List.of(new Attribute("path", "/{id:[0-9]+}", METHOD),
                new Attribute("path", "/**", METHOD), new Attribute("path", null, METHOD),
                new Attribute("path", "/${key:synthetic_value}", METHOD),
                new Attribute("path", "/orders?token=synthetic_value", METHOD),
                new Attribute("path", "/secret/synthetic_value", METHOD),
                new Attribute("path", "//synthetic_value", METHOD), new Attribute("path", "/orders", METHOD)), METHOD);
        List<Route> routes = expand(null, method);
        assertEquals(8, routes.size());
        assertEquals("REGEX", routes.get(0).conditions().getFirst().operator());
        assertEquals("WILDCARD", routes.get(1).conditions().getFirst().operator());
        assertEquals("DYNAMIC", routes.get(2).conditions().getFirst().operator());
        for (Route route : routes.subList(0, 7)) {
            Entity endpoint = endpoint(route);
            assertTrue(route.uncertain());
            assertNull(endpoint.fullPath());
            assertEquals(METHOD, route.conditions().getFirst().evidenceId());
            assertTrue(endpoint.segments().isEmpty());
            assertFalse(endpoint.data().toString().contains("synthetic_value"));
        }
        assertFalse(method.toString().contains("synthetic_value"));
        assertFalse(routes.toString().contains("synthetic_value"));
        assertEquals("/orders", endpoint(routes.getLast()).fullPath());
    }

    @Test
    void combinesDeclaredMethodSetsWithoutTurningUnknownIntoAnyOrGet() {
        Input type = new Input("RequestMapping", List.of(new Attribute("method", "POST", TYPE)), TYPE);
        Input method = new Input("RequestMapping", List.of(new Attribute("method", "GET", METHOD),
                new Attribute("method", "POST", METHOD), new Attribute("method", "GET", METHOD)), METHOD);
        Input any = new Input("RequestMapping", List.of(), METHOD);
        Input get = new Input("GetMapping", List.of(), METHOD);
        Input unknown = new Input("RequestMapping", List.of(new Attribute("method", null, METHOD)), METHOD);
        assertEquals(HttpMethods.of("GET", "POST"), expand(type, method).getFirst().methods());
        assertEquals(HttpMethods.of("GET", "POST"), expand(type, get).getFirst().methods());
        assertEquals(HttpMethods.of("POST"), expand(type, any).getFirst().methods());
        assertEquals(HttpMethods.any(), expand(null, any).getFirst().methods());
        assertEquals(HttpMethods.unknown(), expand(type, unknown).getFirst().methods());
        assertTrue(expand(unknown, get).getFirst().uncertain());
        assertTrue(endpoint(expand(null, unknown).getFirst()).uncertain());
    }

    @Test
    void headerAndParameterExpressionsKeepBothScopesAndOperandEvidence() {
        Input type = new Input("RequestMapping", List.of(new Attribute("params", "id", TYPE),
                new Attribute("headers", "!X-Flag", TYPE)), TYPE);
        Input method = new Input("GetMapping", List.of(new Attribute("headers", "X-Mode=detail", METHOD),
                new Attribute("params", "type!=brief", METHOD)), METHOD);
        Route route = expand(type, method).getFirst();
        assertFalse(route.uncertain());
        assertEquals(List.of(
                new Condition("PARAM.id", "PRESENT", "id", true, TYPE),
                new Condition("HEADER.X-Flag", "ABSENT", "X-Flag", true, TYPE),
                new Condition("HEADER.X-Mode", "=", "detail", true, METHOD),
                new Condition("PARAM.type", "!=", "brief", true, METHOD)), route.conditions());
        assertEquals(route.conditions(), endpoint(route).conditions());
    }

    @Test
    void mediaRestrictionsOverrideOnlyTheMatchingTypeLevelDimension() {
        Input type = new Input("RequestMapping", List.of(new Attribute("consumes", "application/xml", TYPE),
                new Attribute("produces", "application/json", TYPE)), TYPE);
        Input method = new Input("PostMapping", List.of(new Attribute("consumes", "application/*", METHOD),
                new Attribute("consumes", "!application/pdf", METHOD)), METHOD);
        Route route = expand(type, method).getFirst();
        assertEquals(List.of(
                new Condition("PRODUCES", "=", "application/json", true, TYPE),
                new Condition("CONSUMES", "=", "application/*", true, METHOD),
                new Condition("CONSUMES", "!=", "application/pdf", true, METHOD)), route.conditions());
        assertFalse(route.uncertain());
    }

    @Test
    void addressAndPersonalDataNeverBecomePublicConditionOperands() {
        Input input = new Input("GetMapping", List.of(new Attribute("headers", "Host=10.0.0.1", METHOD),
                new Attribute("params", "phone=13800000000", METHOD),
                new Attribute("headers", "X-Forwarded-For=internal.example", METHOD),
                new Attribute("params", "email=someone@example.test", METHOD)), METHOD);
        Entity entity = endpoint(expand(null, input).getFirst());
        assertEquals(4, entity.conditions().size());
        for (Condition item : entity.conditions()) {
            assertFalse(item.known());
            assertNull(item.value());
            assertEquals("RESTRICTED", item.operator());
        }
    }

    @Test
    void redactedAndDynamicExpressionsRetainIndependentEvidenceWithoutCredentials() {
        Input type = new Input("RequestMapping", List.of(new Attribute("params", null, TYPE)), TYPE);
        Input method = new Input("PostMapping", List.of(
                new Attribute("headers", "Authorization=synthetic_value", METHOD),
                new Attribute("headers", "X-Mode=${mode:synthetic_value}", METHOD),
                new Attribute("params", "password=synthetic_value", METHOD),
                new Attribute("consumes", null, METHOD),
                new Attribute("produces", "application/json;token=synthetic_value", METHOD)), METHOD);
        Route route = expand(type, method).getFirst();
        assertTrue(route.uncertain());
        assertTrue(endpoint(route).uncertain());
        assertEquals(List.of("DYNAMIC", "RESTRICTED", "DYNAMIC", "RESTRICTED", "DYNAMIC", "RESTRICTED"),
                route.conditions().stream().map(Condition::operator).toList());
        assertEquals(List.of(TYPE, METHOD, METHOD, METHOD, METHOD, METHOD),
                route.conditions().stream().map(Condition::evidenceId).toList());
        for (Condition item : route.conditions()) {
            assertFalse(item.known());
            assertNull(item.value());
        }
        assertFalse(endpoint(route).data().toString().contains("synthetic_value"));
    }

    @Test
    void unverifiedAliasIsNotEvidenceOfAConflict() {
        Input method = new Input("GetMapping", List.of(new Attribute("value", "/api", METHOD),
                new Attribute("path", null, METHOD)), METHOD);
        Route route = expand(null, method).getFirst();
        assertTrue(route.uncertain());
        assertEquals("DYNAMIC", route.conditions().getFirst().operator());
        assertNull(endpoint(route).fullPath());
        Input restricted = new Input("GetMapping", List.of(new Attribute("value", null, METHOD, true),
                new Attribute("path", "/api", METHOD)), METHOD);
        assertEquals("RESTRICTED", expand(null, restricted).getFirst().conditions().getFirst().operator());
    }

    private static List<Route> expand(Input type, Input method) {
        List<Route> routes = new ArrayList<>();
        MvcMapping.forEach(type, method, TaskBudget.defaults(), () -> {}, routes::add);
        return routes;
    }

    private static Entity endpoint(Route route) {
        return Entity.endpoint("handler", List.of(0, 0), "controller", "service", route.methods(),
                route.pathParts(), route.conditions());
    }
}
