package io.foliumprism.identity;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class StableIdsTest {

    private static final UUID WORKSPACE = UUID.fromString("00000000-0000-4000-8000-000000000001");
    private static final String LOOKUP = "src/main/java/sample/order/OrderLookup.java";
    private static final List<List<String>> MODULES = List.of(
            List.of("orders", "app", "main"), List.of("products", "app", "main"));
    private static final Map<String, String> POLICY = Map.of("mode", "EXPLICIT_MAIN");
    private static final List<String> CAPABILITIES = List.of("e01.direct");

    @Test
    void reproducesLogicalKeysFromIndependentlyHashedE01Tuples() {
        String repository = StableIds.repository(WORKSPACE, "orders");
        assertEquals("repository_63fc8c99f2937d72b04ecef65fbd141de75176e8a03454ccbe244d45c6295a55", repository);
        assertEquals("module_c191c2d3ff43d4cf9f65743f57b74f111278518df1db97d9f331af6081578139",
                StableIds.module(WORKSPACE, repository, "app", "main"));
        String file = StableIds.file(WORKSPACE, repository, LOOKUP);
        assertEquals("file_aced8d0dbd811105d5f6c1ae084c9a66537da7e167d27d623c404fb845036894", file);
        assertNotEquals(file, StableIds.file(WORKSPACE, repository, LOOKUP.replace("Lookup", "lookup")));
        assertNotEquals(file, StableIds.file(WORKSPACE, StableIds.repository(WORKSPACE, "products"), LOOKUP));
        assertNotEquals(repository, StableIds.repository(UUID.randomUUID(), "orders"));
    }

    @Test
    void refusesPhysicalPathsAmbiguousSegmentsAndMalformedKeys() {
        String repository = StableIds.repository(WORKSPACE, "orders");
        for (String path : List.of("", "/a", "C:/a", "../a", "a/..", "src/./a", "src//a", "src\\a", "a/")) {
            assertThrows(IllegalArgumentException.class, () -> StableIds.file(WORKSPACE, repository, path));
        }
        assertThrows(IllegalArgumentException.class, () -> StableIds.repository(new UUID(0, 0), "orders"));
        assertThrows(IllegalArgumentException.class, () -> StableIds.repository(WORKSPACE, "Orders"));
        assertThrows(IllegalArgumentException.class, () -> StableIds.module(WORKSPACE, "orders", "app", "main"));
        assertThrows(IllegalArgumentException.class, () -> StableIds.module(WORKSPACE, repository, "app", "test"));
    }

    @Test
    void reproducesBothInputIdsFromTheFrozenManifestWithOneBindingRemoved() throws IOException {
        String scope = "0f6359788f31a535e0d29304065ee0ebaf248697f9eb894d92a9b95f47e20659";
        String path = "/corpus/e01-mini-v1/expected/manifest.json";
        try (InputStream stream = getClass().getResourceAsStream(path)) {
            Map<?, ?> json = assertInstanceOf(Map.class, CanonicalJson.parse(stream.readAllBytes()));
            Map<String, Object> manifest = new HashMap<>();
            json.forEach((name, value) -> manifest.put((String) name, value));
            assertEquals(1264, CanonicalJson.bytes(manifest).length);
            assertEquals("40c534a49ee9dcce1a0bab083f57355155242219cdaec1b40aaecf21a9e61a82",
                    StableIds.input(scope, manifest));
            manifest.put("bindings", List.of(Map.of("repo_key", "orders", "service_name", "orders")));
            assertEquals("9538e6379a94c14476d837fcb2c32276c940648fa6aa2e7a77d04968df59406e",
                    StableIds.input(scope, manifest));
            manifest.put("analysis_run_id", UUID.randomUUID().toString());
            assertThrows(IllegalArgumentException.class, () -> StableIds.input(scope, manifest));
        }
    }

    @Test
    void reproducesScopeAndAcceptsOnlyExplicitlyAuthorizedLogicalDifferences() {
        String scope = StableIds.scope(WORKSPACE, "main", "local", MODULES.reversed(), POLICY, CAPABILITIES);
        assertEquals("0f6359788f31a535e0d29304065ee0ebaf248697f9eb894d92a9b95f47e20659", scope);
        assertNotEquals(scope, StableIds.scope(WORKSPACE, "main", "other", MODULES, POLICY, CAPABILITIES));
        assertNotEquals(scope, StableIds.scope(WORKSPACE, "main", "local", MODULES,
                Map.of("mode", "EXPLICIT_MAIN", "generated_sources", List.of(List.of("orders", "src/main/java/gen"))),
                CAPABILITIES));
        assertThrows(IllegalArgumentException.class, () -> StableIds.scope(WORKSPACE, "main", "local",
                List.of(MODULES.getFirst(), List.of("orders", "other", "main")), POLICY, CAPABILITIES));
        assertThrows(IllegalArgumentException.class, () -> StableIds.scope(WORKSPACE, "main", "local",
                MODULES, Map.of("mode", "EXPLICIT_MAIN", "root", "/var"), CAPABILITIES));
        assertThrows(IllegalArgumentException.class, () -> StableIds.scope(WORKSPACE, "main", "local",
                MODULES, POLICY, List.of("e01.direct", "e01.direct")));
    }

    @Test
    void validatesAndOrdersGeneratedSourcesWithinTheSelectedRepositories() {
        List<String> orders = List.of("orders", "src/main/java/gen");
        List<String> products = List.of("products", "src/main/java/gen");
        assertEquals(generatedScope(List.of(orders, products)), generatedScope(List.of(products, orders)));
        assertThrows(IllegalArgumentException.class, () -> generatedScope(List.of(orders, orders)));
        assertThrows(IllegalArgumentException.class, () -> generatedScope(List.of(List.of("unknown", "src"))));
        assertThrows(IllegalArgumentException.class, () -> generatedScope(List.of(List.of("orders", "../src"))));
    }

    private String generatedScope(List<List<String>> generated) {
        return StableIds.scope(WORKSPACE, "main", "local", MODULES,
                Map.of("mode", "EXPLICIT_MAIN", "generated_sources", generated), CAPABILITIES);
    }
}
