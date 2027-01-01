package io.foliumprism.model.entity;

import io.foliumprism.model.entity.enums.AddressKind;
import io.foliumprism.model.entity.enums.EntityKind;
import io.foliumprism.model.entity.enums.MethodMode;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class EntityTest {

    private static final String EVIDENCE = "source_evidence_" + "1".repeat(64);
    private static final UUID WORKSPACE = UUID.fromString("00000000-0000-4000-8000-000000000001");
    private static final String OWNER = "symbol_" + "2".repeat(64);
    private static final String SERVICE = "service_" + "3".repeat(64);
    private static final String METHOD = "symbol_" + "4".repeat(64);
    private static final List<Integer> SLOT = List.of(0, 0);

    @Test
    void explicitUnknownAndAnyMethodRemainDistinct() {
        assertEquals(MethodMode.ANY, HttpMethods.any().mode());
        assertEquals(MethodMode.UNKNOWN, HttpMethods.unknown().mode());
        assertEquals(MethodMode.SET, HttpMethods.of("GET").mode());
        assertEquals(HttpMethods.of("POST", "GET"), HttpMethods.of("GET", "POST"));
        assertThrows(IllegalArgumentException.class, () -> HttpMethods.of());
        assertThrows(IllegalArgumentException.class, () -> HttpMethods.of("GET", "GET"));
        assertThrows(IllegalArgumentException.class, () -> new HttpMethods(MethodMode.UNKNOWN, List.of("POST")));
        assertThrows(IllegalArgumentException.class, () -> HttpMethods.of("GET /products"));
        assertThrows(IllegalArgumentException.class, () -> HttpMethods.of("ANY"));
        assertThrows(IllegalArgumentException.class, () -> HttpMethods.of("UNKNOWN"));
    }

    @Test
    void redactionHidesOperandsButPreservesConditionAndEvidence() {
        Condition visible = new Condition("HEADER", "EQ", "X-Mode=detail", true, EVIDENCE);
        assertEquals(List.of("HEADER", "EQ", "X-Mode=detail", true, EVIDENCE), visible.tuple());
        for (Condition condition : List.of(
                new Condition("HEADER", "EQ", "Authorization=synthetic_value", true, EVIDENCE),
                new Condition("HEADER", "EQ", "X-API-Key=synthetic_value", true, EVIDENCE),
                new Condition("PARAM", "EQ", "password=synthetic_value", true, EVIDENCE),
                new Condition("HEADER", "EQ", "synthetic_value", false, EVIDENCE))) {
            assertFalse(condition.known());
            assertNull(condition.tuple().get(2));
            assertEquals(EVIDENCE, condition.tuple().get(4));
            assertFalse(condition.toString().contains("synthetic_value"));
            assertThrows(UnsupportedOperationException.class, () -> condition.tuple().clear());
        }
    }

    @Test
    void distinctMappingSlotsShareOneMethodAndPreserveSourceFragments() {
        Entity controller = Entity.controller(OWNER, SLOT, SERVICE, "RestController", "/products");
        String id = controller.id(WORKSPACE);
        Entity a = Entity.endpoint(METHOD, SLOT, id, SERVICE, HttpMethods.of("GET"),
                List.of("/products", "/{sku}"), List.of());
        Entity b = Entity.endpoint(METHOD, List.of(0, 1), id, SERVICE, HttpMethods.of("GET"),
                List.of("/products", "/{sku}"), List.of());
        assertEquals(EntityKind.HTTP_ENDPOINT, a.kind());
        assertEquals(a.ownerId(), b.ownerId());
        assertEquals(id, a.controllerId());
        assertEquals(SERVICE, a.serviceId());
        assertNotEquals(a.id(WORKSPACE), b.id(WORKSPACE));
        assertEquals(List.of("HTTP_ENDPOINT", METHOD, SLOT), a.key());
        assertEquals(List.of("/products", "/{sku}"), a.pathParts());
        assertEquals(List.of("products", "{}"), a.segments());
        assertThrows(UnsupportedOperationException.class, () -> a.pathParts().clear());
        assertThrows(IllegalArgumentException.class, () -> Entity.controller(OWNER, List.of(0), SERVICE,
                "Controller", ""));
        assertThrows(IllegalArgumentException.class, () -> Entity.controller(OWNER, List.of(-1, 0), SERVICE,
                "Controller", ""));
    }

    @Test
    void endpointAndRequestKeepExactSegmentsWithoutChangingTheSlot() {
        Entity endpoint = Entity.endpoint(METHOD, SLOT, OWNER, SERVICE, HttpMethods.of("GET"),
                List.of("/products/", "/{sku}/"), List.of());
        Entity request = Entity.request(METHOD, SLOT, OWNER, "products", HttpMethods.of("GET"),
                List.of("/products", "{id}/"), List.of());
        Entity changed = Entity.endpoint(METHOD, SLOT, OWNER, SERVICE, HttpMethods.unknown(),
                List.of("/products", "{sku}"), List.of(new Condition("HEADER", "EQ", null, false, EVIDENCE)));
        assertEquals(List.of("products", "{}", ""), endpoint.segments());
        assertEquals("/products/{sku}/", endpoint.fullPath());
        assertEquals(endpoint.segments(), request.segments());
        assertFalse(endpoint.uncertain());
        assertTrue(changed.uncertain());
        assertEquals("/products/{sku}", changed.fullPath());
        assertNotEquals(endpoint.segments(), changed.segments());
        assertEquals(endpoint.id(WORKSPACE), changed.id(WORKSPACE));
        assertNotEquals(endpoint.data(), changed.data());
    }

    @Test
    void unknownPrefixNeverProjectsAnUnqualifiedMethodPath() {
        Condition unknown = new Condition("PATH", "DYNAMIC", null, false, EVIDENCE);
        Entity endpoint = Entity.endpoint(METHOD, SLOT, OWNER, SERVICE, HttpMethods.any(),
                List.of("", "/{sku}"), List.of(unknown));
        assertTrue(endpoint.uncertain());
        assertNull(endpoint.fullPath());
        assertTrue(endpoint.segments().isEmpty());
        assertEquals(List.of(unknown), endpoint.conditions());
        assertEquals(List.of("", "/{sku}"), endpoint.pathParts());
    }

    @Test
    void mappingEditsChangeContentsWithoutChangingSlotIdentity() {
        Entity client = Entity.client(OWNER, SLOT, "products", "/products", List.of());
        String id = client.id(WORKSPACE);
        Condition header = new Condition("HEADER", "EQ", null, false, EVIDENCE);
        Entity before = Entity.request(METHOD, SLOT, id, "products", HttpMethods.of("GET"),
                List.of("/products", "/{id}"), List.of(header));
        Entity after = Entity.request(METHOD, SLOT, id, "products", HttpMethods.unknown(),
                List.of("/products", "/{sku}"), List.of());
        assertEquals(before.id(WORKSPACE), after.id(WORKSPACE));
        assertNotEquals(before.data(), after.data());
        assertEquals(AddressKind.SERVICE, client.addressKind());
        assertEquals(id, before.clientId());
        assertEquals(before.segments(), after.segments());
        assertEquals(List.of(header), before.conditions());
        assertEquals(List.of(header.tuple()), ((Map<?, ?>) before.data().get("attributes")).get("conditions"));
    }

    @Test
    void addressesAndSecretDefaultsDoNotEnterProjections() {
        String unresolved = "${catalog.name:synthetic_value}";
        Entity client = Entity.client(OWNER, SLOT, unresolved, AddressKind.UNKNOWN, "lookup", "", List.of());
        Entity request = Entity.request(METHOD, SLOT, client.id(WORKSPACE), unresolved, HttpMethods.any(),
                List.of("/"), List.of());
        for (Entity entity : List.of(client, request)) {
            assertFalse(entity.data().toString().contains("synthetic_value"));
            assertFalse(entity.toString().contains("synthetic_value"));
        }
        for (String path : List.of("https://example.invalid", "//example.invalid", "/products?token=x",
                "/x#token", "/${key:synthetic_value}", "/products/../users")) {
            assertThrows(IllegalArgumentException.class,
                    () -> Entity.controller(OWNER, SLOT, SERVICE, "Controller", path));
        }
        assertThrows(IllegalArgumentException.class,
                () -> Entity.client(OWNER, SLOT, "https://example.invalid", "", List.of()));
    }

    @Test
    void publicConfigReferencesAreASetButDeclarationAndMethodPathsStayInOrder() {
        String one = "config_" + "1".repeat(64);
        String two = "config_" + "2".repeat(64);
        Entity client = Entity.client(OWNER, SLOT, "products", "/api", List.of(two, one));
        assertEquals(List.of(one, two), client.configIds());
        assertThrows(IllegalArgumentException.class,
                () -> Entity.client(OWNER, SLOT, "products", "/api", List.of(one, one)));
        Entity request = Entity.request(METHOD, SLOT, client.id(WORKSPACE), "products", HttpMethods.any(),
                List.of("/api", "/products", "/{id}"), List.of());
        assertEquals(List.of("api", "products", "{}"), request.segments());
        assertThrows(UnsupportedOperationException.class, () -> request.data().clear());
    }
}
