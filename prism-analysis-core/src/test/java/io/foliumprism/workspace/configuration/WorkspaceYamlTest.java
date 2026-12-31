package io.foliumprism.workspace.configuration;

import io.foliumprism.workspace.exception.WorkspaceException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.INVALID_INPUT;
import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.LIMIT_EXCEEDED;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 校验外置工作区描述的类型、范围、诊断和预算，不访问描述中列出的路径
 */
class WorkspaceYamlTest {

    private static final Path BASE = Path.of("sample").toAbsolutePath();
    private static final Path WORKSPACE = Path.of("config/workspace.yaml");

    private static final String YAML = """
            config_version: 1
            workspace_id: "00000000-0000-4000-8000-000000000001"
            name: 商城
            dataset: main
            environment: local
            repositories:
              - repo_key: products
                root: "../Product Service"
                module_key: catalog
                source_root: sources/main
                config_files: [config/app.yml, config/server.properties, config/app.yaml]
              - repo_key: orders
                root: "../Order Service"
                module_key: app
                source_root: src/main/java
                config_files: []
            bindings:
              - repo_key: orders
                service_name: OrderApp
              - repo_key: products
                service_name: "123"
            capabilities: [e01.direct]
            """;

    @Test
    void unselectedBindingsDoNotParticipateInServiceResolution() throws Exception {
        WorkspaceRequest request = WorkspaceRequest.create(BASE, List.of(), WORKSPACE, List.of("products"));
        WorkspaceDescription selected = request.resolve(UTF_8.encode(YAML.replace("OrderApp", "订单服务")));
        assertEquals(Map.of("products", "123"), selected.bindings());
    }

    @Test
    void resolvesFromTheDescriptorAndRestrictsRepositoriesAndBindingsTogether() throws Exception {
        WorkspaceRequest request = WorkspaceRequest.create(BASE, List.of(), WORKSPACE, List.of());
        ByteBuffer input = UTF_8.encode("--" + YAML).position(2).asReadOnlyBuffer();
        WorkspaceDescription full = request.resolve(input);
        assertEquals(2, input.position());
        assertEquals(UUID.fromString("00000000-0000-4000-8000-000000000001"), full.workspaceId());
        assertEquals("商城", full.name());
        assertEquals("main", full.dataset());
        assertEquals("local", full.environment());
        assertEquals(Map.of("orders", "OrderApp", "products", "123"), full.bindings());
        Repository orders = new Repository(BASE.resolve("Order Service"), "orders", "app",
                Path.of("src/main/java"), List.of(), false);
        Repository products = new Repository(BASE.resolve("Product Service"), "products", "catalog",
                Path.of("sources/main"), List.of(Path.of("config/app.yml"), Path.of("config/server.properties"),
                Path.of("config/app.yaml")), false);
        assertEquals(List.of(orders, products), full.repositories());
        WorkspaceDescription subset = WorkspaceRequest.create(BASE, List.of(), WORKSPACE, List.of("orders"))
                .resolve(input);
        assertEquals(List.of(orders), subset.repositories());
        assertEquals(Map.of("orders", "OrderApp"), subset.bindings());
        assertFalse(full.toString().contains("OrderApp"));
    }

    @Test
    void rejectsInvalidVersionIdentityLogicalKeysAndCapabilities() {
        for (String replacement : List.of("\"1\"", "1.0", "2", "true", "null", "[]")) {
            assertEquals("config_version", assertInvalid(YAML.replace(
                    "config_version: 1", "config_version: " + replacement)).field());
        }
        assertInvalid(YAML.replace("00000000-0000", "1-0"));
        assertInvalid(YAML.replace("-4000-", "-5000-"));
        assertInvalid(YAML.replace("-8000-", "-0000-"));
        assertInvalid(YAML.replace("00000000-", "AAAAAAAA-"));
        assertInvalid(YAML.replace("name: 商城", "name: /private/path"));
        assertInvalid(YAML.replace("dataset: main", "dataset: Main"));
        assertInvalid(YAML.replace("environment: local", "environment: 1dev"));
        assertInvalid(YAML.replace("module_key: app", "module_key: module/path"));
        assertInvalid(YAML.replace("repo_key: products", "repo_key: Invalid"));
        assertInvalid(YAML.replace("[e01.direct]", "[]"));
        assertInvalid(YAML.replace("[e01.direct]", "[e01.direct, e01.direct]"));
        assertInvalid(YAML.replace("[e01.direct]", "[e02.example]"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null", "~", "NULL", "true", "FALSE", "0", "12.3", "0x2a", "[value]",
            "{}", "\"\\uD800\"", "\"\\U00110000\""})
    void neverCoercesScalarsOrCollectionsToServiceNames(String literal) {
        assertInvalid(YAML.replace("OrderApp", literal));
    }

    @Test
    void validatesAllDeclarationsBeforeLimitingTheScope() throws Exception {
        WorkspaceRequest request = WorkspaceRequest.create(BASE, List.of(), WORKSPACE, List.of("unknown"));
        assertEquals(INVALID_INPUT,
                assertThrows(WorkspaceException.class, () -> request.resolve(UTF_8.encode(YAML))).reason());
        assertInvalid(YAML.replace("repo_key: orders", "repo_key: products"));
        assertInvalid(YAML.replace("service_name: OrderApp", "service_name: OrderApp\n  - repo_key: orders\n    service_name: Other"));
        assertInvalid(YAML.replace("repo_key: orders\n    service_name", "repo_key: other\n    service_name"));
        assertInvalid(YAML.replace("repositories:", "repositories: []\nunknown:"));
        assertEquals(Map.of(), read(YAML.replaceAll("(?s)bindings:.*?capabilities:", "capabilities:")).bindings());
        String repositories = IntStream.range(0, 17).mapToObj(i -> """
                  - repo_key: example%d
                    root: "../project%d"
                    module_key: app
                    source_root: src
                    config_files: []
                """.formatted(i, i)).collect(Collectors.joining());
        assertLimited(YAML.substring(0, YAML.indexOf("repositories:")) + "repositories:\n" + repositories
                + "bindings: []\ncapabilities: [e01.direct]\n");
    }

    @Test
    void rejectsOverlappingRootsAndUnsafeConfigurationPathsEvenInUnselectedRepositories() throws Exception {
        WorkspaceRequest orderOnly = WorkspaceRequest.create(BASE, List.of(), WORKSPACE, List.of("orders"));
        assertEquals("repositories[1].root", assertInvalid(YAML.replace("../Product Service", "../Order Service")).field());
        assertInvalid(YAML.replace("../Product Service", "../Order Service/sub"));
        for (String name : List.of(".", "../", "link/../other", "https://host/project")) {
            WorkspaceException error = assertInvalid(YAML.replace("../Product Service", name));
            assertEquals("repositories[0].root", error.field());
        }
        assertInvalid(YAML.replace("config/app.yml", "config/server.properties"));
        assertEquals("repositories[0].config_files[0]", assertInvalid(YAML.replace("config/app.yml", "config/app.xml")).field());
        for (String path : List.of("src//main", "src/", "src/./main", "/absolute", "../escape",
                "src/../escape", "C:/escape", "dir\\file", "' '", "\"bad\\0key\"")) {
            assertEquals("repositories[0].source_root",
                    assertInvalid(YAML.replace("sources/main", path)).field());
            String file = YAML.replace("config/app.yml", path + "/settings.yml");
            assertEquals(INVALID_INPUT, assertThrows(WorkspaceException.class, () ->
                    orderOnly.resolve(UTF_8.encode(file))).reason());
        }
    }

    @Test
    void validatesOnlyKnownFieldsAndReportsOneBasedSourcePositions() {
        WorkspaceException duplicate = assertInvalid(YAML.replace("    module_key: catalog",
                "    module_key: first\n    module_key: another"));
        assertEquals("repositories[0].module_key", duplicate.field());
        assertEquals(10, duplicate.line());
        assertEquals(5, duplicate.column());
        WorkspaceException unknown = assertInvalid(YAML.replace("module_key: catalog", "secret_field: password"));
        assertEquals("repositories[0]", unknown.field());
        assertEquals(9, unknown.line());
        assertEquals(5, unknown.column());
        assertFalse(unknown.toString().contains("secret_field"));
        assertFalse(unknown.toString().contains("password"));
        assertEquals("repositories[0].source_root",
                assertInvalid(YAML.replace("    source_root: sources/main\n", "")).field());
        assertEquals("workspace_id", assertInvalid(YAML.replaceFirst("workspace_id: .*\n", "")).field());
        assertInvalid(YAML + "<<: {}\n");
        assertInvalid("[]");
        assertInvalid("");
        WorkspaceException malformed = assertInvalid("repositories: [secret-value}");
        assertEquals(1, malformed.line());
        assertTrue(malformed.column() > 0);
        assertFalse(malformed.toString().contains("secret-value"));
    }

    @Test
    void checksByteAndStructuralLimitsBeforeSchemaConversion() throws Exception {
        String boundary = YAML + "#" + "x".repeat(131071 - YAML.getBytes(UTF_8).length);
        assertEquals(2, read(boundary).repositories().size());
        assertLimited(boundary + "x");
        String name = "文".repeat(2730) + "ab";
        assertEquals(name, read(YAML.replace("商城", name)).name());
        assertLimited(YAML.replace("商城", name + "c"));
        assertLimited("[".repeat(17) + "]".repeat(17));
        String keys = IntStream.range(0, 2048).mapToObj(i -> "field" + i + ": value")
                .collect(Collectors.joining("\n"));
        assertEquals(INVALID_INPUT, assertThrows(WorkspaceException.class, () -> read(keys)).reason());
        assertLimited(keys + "\nlast: value");
    }

    @Test
    void refusesInvalidEncodingAliasesAnchorsTagsAndAdditionalDocuments() throws Exception {
        WorkspaceRequest request = WorkspaceRequest.create(BASE, List.of(), WORKSPACE, List.of());
        assertEquals(INVALID_INPUT, assertThrows(WorkspaceException.class, () ->
                request.resolve(ByteBuffer.wrap(new byte[]{(byte) 0x80}))).reason());
        for (String yaml : List.of(YAML + "---\nname: other", YAML.replace("商城", "&n 商城"),
                YAML.replace("商城", "!custom 商城"), YAML.replace("商城", "&n 商城").replace("OrderApp", "*n"),
                YAML.replace("repositories:", "repositories: !other"), YAML.replace("商城", "*n"),
                "%YAML 123456789012345.1\n---\n" + YAML, YAML.replace("商城", "\"\\UFFFFFFFF\""))) {
            assertInvalid(yaml);
        }
    }

    private static WorkspaceDescription read(String yaml) throws WorkspaceException {
        return WorkspaceRequest.create(BASE, List.of(), WORKSPACE, List.of()).resolve(UTF_8.encode(yaml));
    }

    private static void assertLimited(String yaml) {
        assertEquals(LIMIT_EXCEEDED, assertThrows(WorkspaceException.class, () -> read(yaml)).reason());
    }

    private static WorkspaceException assertInvalid(String yaml) {
        WorkspaceException error = assertThrows(WorkspaceException.class, () -> read(yaml));
        assertEquals(INVALID_INPUT, error.reason());
        assertNull(error.getCause());
        return error;
    }
}
