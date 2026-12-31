package io.foliumprism.workspace.configuration;

import io.foliumprism.workspace.exception.WorkspaceException;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.INVALID_INPUT;
import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.LIMIT_EXCEEDED;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 仅基于显式基准和词法路径核对请求范围，输入不需要实际存在
 */
class WorkspaceRequestTest {

    private static final Path BASE = Path.of("sample", "checkout").toAbsolutePath();

    @Test
    void keepsExplicitRootsInOrderAndNeverDerivesKeysFromPaths() throws Exception {
        Path other = BASE.resolveSibling("Order Service");
        WorkspaceRequest request = WorkspaceRequest.create(
                BASE, List.of(Path.of("."), other, Path.of("../-products")), null, List.of());

        assertEquals(BASE, request.base());
        assertNull(request.workspace());
        WorkspaceDescription description = request.resolve(null);
        assertNull(description.workspaceId());
        assertEquals("workspace", description.name());
        assertEquals("main", description.dataset());
        assertEquals("local", description.environment());
        assertEquals(Map.of(), description.bindings());
        assertEquals(List.of(BASE, other, BASE.resolveSibling("-products")),
                description.repositories().stream().map(Repository::root).toList());
        for (Repository repository : description.repositories()) {
            assertNull(repository.repoKey());
            assertEquals("app", repository.moduleKey());
            assertEquals(Path.of("src/main/java"), repository.sourceRoot());
            assertTrue(repository.defaultCandidates());
            assertEquals(List.of(
                    Path.of("src/main/resources/application.properties"),
                    Path.of("src/main/resources/application.yml"),
                    Path.of("src/main/resources/application.yaml")), repository.configFiles());
            assertFalse(repository.toString().contains(BASE.getParent().toString()));
        }
    }

    @Test
    void fixesTheRequestBeforeTheCallerCanChangeItsPaths() throws Exception {
        List<Path> roots = new ArrayList<>(List.of(Path.of("orders")));
        WorkspaceRequest request = WorkspaceRequest.create(BASE, roots, null, List.of());
        roots.clear();
        WorkspaceDescription description = request.resolve(null);
        assertEquals(BASE.resolve("orders"), description.repositories().getFirst().root());
        assertThrows(UnsupportedOperationException.class, () -> description.repositories().clear());
        assertThrows(UnsupportedOperationException.class, () -> description.repositories().getFirst().configFiles().clear());
        WorkspaceException failure = assertThrows(WorkspaceException.class, () ->
                WorkspaceRequest.create(BASE, List.of(Path.of("orders"), Path.of("alias/../private")), null, List.of()));
        assertEquals("roots[1]", failure.field());
        assertFalse(failure.toString().contains("private"));
    }

    @Test
    void validatesExclusiveSourcesAndSelectionsBeforeResolvingAnyBytes() throws Exception {
        List<Path> roots = List.of(Path.of("order"));
        Path workspace = Path.of("./test.yml");
        assertEquals(BASE.resolve("test.yml"),
                WorkspaceRequest.create(BASE, List.of(), workspace, List.of("user")).workspace());
        assertInvalid(Path.of("."), roots, null, List.of());
        assertInvalid(BASE, List.of(), null, List.of());
        assertInvalid(BASE, List.of(Path.of("")), null, List.of());
        assertInvalid(BASE, List.of(Path.of("link/../secret")), null, List.of());
        assertInvalid(BASE, List.of(), Path.of("link/../test.yml"), List.of());
        assertInvalid(BASE, List.of(Path.of("order"), Path.of("./order")), null, List.of());
        assertInvalid(BASE, List.of(Path.of("nested"), Path.of(".")), null, List.of());
        assertInvalid(BASE, roots, workspace, List.of());
        assertInvalid(BASE, List.of(), Path.of("example.json"), List.of());
        assertInvalid(BASE, roots, null, List.of("user"));
        for (List<String> selection : List.of(List.of("order", "order"), List.of(""), List.of("UNKNOWN"),
                List.of("1order"), List.of("a".repeat(65)))) {
            assertInvalid(BASE, List.of(), workspace, selection);
        }
        WorkspaceRequest direct = WorkspaceRequest.create(BASE, roots, null, List.of());
        assertEquals(INVALID_INPUT, assertThrows(WorkspaceException.class,
                () -> direct.resolve(ByteBuffer.allocate(0))).reason());
        WorkspaceRequest external = WorkspaceRequest.create(BASE, List.of(), workspace, List.of());
        assertEquals(INVALID_INPUT, assertThrows(WorkspaceException.class, () -> external.resolve(null)).reason());
    }

    @Test
    void allowsSixteenRepositoriesAndFailsBeforeTheSeventeenth() throws Exception {
        List<Path> roots = IntStream.range(0, 17).mapToObj(i -> Path.of("project" + i)).toList();
        assertEquals(16, WorkspaceRequest.create(BASE, roots.subList(0, 16), null, List.of())
                .resolve(null).repositories().size());
        assertEquals(LIMIT_EXCEEDED, assertThrows(WorkspaceException.class, () ->
                WorkspaceRequest.create(BASE, roots, null, List.of())).reason());
    }

    private static void assertInvalid(Path base, List<Path> roots, Path workspace, List<String> selection) {
        WorkspaceException error = assertThrows(WorkspaceException.class, () ->
                WorkspaceRequest.create(base, roots, workspace, selection));
        assertEquals(INVALID_INPUT, error.reason());
        assertEquals(0, error.line());
        assertEquals(0, error.column());
    }
}
