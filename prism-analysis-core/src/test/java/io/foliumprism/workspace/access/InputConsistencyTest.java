package io.foliumprism.workspace.access;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.workspace.configuration.WorkspaceRequest;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.policy.DiscoveryPolicy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.function.Executable;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static io.foliumprism.api.task.enums.ResourceLimit.MEMORY_BYTES;
import static io.foliumprism.workspace.enums.DiscoveryReason.FILE_SIZE;
import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIf("hasFileAccess")
class InputConsistencyTest extends WorkspaceDirectories {

    private Path source;
    private Path config;
    private WorkspaceRegistry registry;
    private WorkspaceRequest request;
    private DiscoveryPolicy policy;
    private OutputPlan out;

    @BeforeEach
    void prepare() throws Exception {
        Path java = Files.createDirectories(input.resolve("src/main/java"));
        source = Files.writeString(java.resolve("Order.java"), "class Order {}");
        Path resources = Files.createDirectories(input.resolve("src/main/resources"));
        config = Files.writeString(resources.resolve("application.yml"), "password: synthetic_a");
        registry = new WorkspaceRegistry(UUID.randomUUID(), output);
        request = WorkspaceRequest.create(directory, List.of(input), null, List.of());
        policy = new DiscoveryPolicy(Set.of(input), Set.of());
        out = OutputPlan.create(directory, directory, output, scratch, Path.of("result"));
    }

    private InputPlan plan(SecureFileAccess files) throws WorkspaceException {
        return WorkspaceDiscovery.prepare(request, policy, TaskBudget.defaults(), out, files).register(registry);
    }

    private InputPlan.Result changeDuringRead(Path file, Executable action) throws WorkspaceException {
        SecureFileAccess files = new ForwardingFileAccess() {

            private boolean changed;

            @Override
            public ByteBuffer read(ReadRequest request) throws WorkspaceException {
                ByteBuffer copy = super.read(request);
                assertTrue(copy.isReadOnly());
                if (!changed && request.root.resolve(request.relative).equals(file)) {
                    changed = true;
                    assertDoesNotThrow(action);
                }
                return copy;
            }
        };
        return plan(files).freeze((entries, included) -> {});
    }

    @Test
    void checksEvenPrivateValuesWhenSizeAndModificationTimeAreRestored() throws Exception {
        FileTime time = Files.getLastModifiedTime(config);
        WorkspaceException failure = assertThrows(WorkspaceException.class, () -> changeDuringRead(config, () -> {
            Files.writeString(config, "password: synthetic_b");
            Files.setLastModifiedTime(config, time);
        }));
        assertEquals(CHANGED, failure.reason());
        assertFalse(failure.toString().contains("synthetic"));
    }

    @Test
    void rejectsASecondReadWithDifferentBytesEvenWhenMetadataIsIdentical() throws Exception {
        SecureFileAccess files = new ForwardingFileAccess() {

            private int copies;

            @Override
            public ByteBuffer read(ReadRequest request) throws WorkspaceException {
                ByteBuffer bytes = super.read(request);
                if (request.relative.endsWith("Order.java") && ++copies > 1) {
                    return UTF_8.encode("class Other {}").asReadOnlyBuffer();
                }
                return bytes;
            }
        };
        assertEquals(CHANGED, assertThrows(WorkspaceException.class,
                () -> plan(files).freeze((entries, included) -> {})).reason());
    }

    @Test
    void rejectsAddedJavaAndNewlyPresentOptionalConfigs() throws Exception {
        Path extra = source.resolveSibling("New.java");
        assertEquals(CHANGED, assertThrows(WorkspaceException.class, () ->
                changeDuringRead(source, () -> Files.writeString(extra, "class New {}"))).reason());
        assertEquals(CHANGED, assertThrows(WorkspaceException.class, () ->
                changeDuringRead(config, () -> Files.createFile(config.resolveSibling("application.yaml")))).reason());
    }

    @Test
    void neverTreatsAReplacedFileAsTheOneDiscoveredEarlier() {
        assertEquals(CHANGED, assertThrows(WorkspaceException.class, () -> changeDuringRead(source, () -> {
            Files.move(config, directory.resolve("saved"));
            Files.writeString(config, "password: synthetic_a");
        })).reason());
    }

    @Test
    void invalidEncodingAndLostInputPreventDelivery() throws Exception {
        assertThrows(WorkspaceException.class, () -> changeDuringRead(source, () -> Files.delete(config)));
        Files.write(source, new byte[]{(byte) 0xff});
        assertEquals(INVALID_INPUT, assertThrows(WorkspaceException.class, () ->
                plan(FileAccessProvider.current()).freeze((entries, included) -> {})).reason());
    }

    @Test
    void changeOutsideSelectionDoesNotInvalidateTheInput() throws Exception {
        String expected = plan(FileAccessProvider.current()).freeze((entries, included) -> {}).manifest().inputId();
        InputPlan.Result result = changeDuringRead(source, () -> Files.createFile(source.resolveSibling("note.log")));
        assertEquals(expected, result.manifest().inputId());
    }

    @Test
    void explicitGeneratedSourceSelectionChangesScopeWithoutLeakingHostPaths() throws Exception {
        InputPlan first = plan(FileAccessProvider.current());
        Path generated = Files.createDirectories(input.resolve("target/generated-sources"));
        policy = new DiscoveryPolicy(Set.of(input), Set.of(generated));
        InputPlan expanded = plan(FileAccessProvider.current());
        assertNotEquals(first.scopeId(), expanded.scopeId());
        assertEquals(first.task().workspaceId(), expanded.task().workspaceId());
        Files.writeString(generated.resolve("Item.java"), "class Item {}");
        assertEquals(3, expanded.freeze((entries, included) -> {}).manifest().files().size());
    }

    @Test
    void readsActualFilesAtByteLimitsAndSkipsLargerOnesWithoutOpeningThem() throws Exception {
        int javaLimit = 2 * 1024 * 1024;
        int configLimit = 256 * 1024;
        for (int delta : List.of(-1, 0, 1)) {
            Files.write(source, new byte[javaLimit + delta]);
            Files.write(config, new byte[configLimit + delta]);
            SecureFileAccess files = new ForwardingFileAccess() {

                @Override
                public ByteBuffer read(ReadRequest request) throws WorkspaceException {
                    assertTrue(delta <= 0);
                    return super.read(request);
                }
            };
            InputPlan.Result result = plan(files).freeze((entries, included) -> {});
            if (delta <= 0) {
                assertTrue(result.inventory().complete());
                assertEquals(javaLimit + configLimit + 2 * delta, result.inventory().bytes());
                assertEquals(2, result.manifest().files().size());
            } else {
                assertFalse(result.inventory().complete());
                assertNull(result.manifest());
                assertEquals(2, result.inventory().counts().get(FILE_SIZE));
            }
        }
    }

    @Test
    void gitWorkingSpaceIsChargedOnlyForAnAuthorizedMetadataReader() throws Exception {
        TaskBudget small = TaskBudget.defaults().with(MEMORY_BYTES, 64 * 1024);
        DiscoveryPolicy grant = new DiscoveryPolicy(Set.of(input), Set.of(), null, Set.of(input));
        WorkspaceDiscovery work = WorkspaceDiscovery.prepare(request, grant, small, out, FileAccessProvider.current());
        InputPlan direct = work.register(registry);
        assertTrue(direct.freeze((entries, included) -> {}).inventory().complete());
        Files.createDirectory(input.resolve(".git"));
        assertEquals(RESOURCE_LIMIT, assertThrows(WorkspaceException.class, () ->
                direct.freeze((entries, included) -> {})).reason());
        WorkspaceDiscovery restricted = WorkspaceDiscovery.prepare(request, policy, small, out,
                FileAccessProvider.current());
        assertTrue(restricted.register(registry).freeze((entries, included) -> {}).inventory().complete());
    }
}
