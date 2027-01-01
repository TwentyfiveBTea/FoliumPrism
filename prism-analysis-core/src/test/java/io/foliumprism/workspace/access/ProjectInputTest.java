package io.foliumprism.workspace.access;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.workspace.configuration.WorkspaceRequest;
import io.foliumprism.workspace.policy.DiscoveryPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIf("hasFileAccess")
class ProjectInputTest extends WorkspaceDirectories {

    private InputPlan plan() throws Exception {
        WorkspaceRequest request = WorkspaceRequest.create(directory, List.of(input), null, List.of());
        OutputPlan out = OutputPlan.create(directory, directory, output, scratch, Path.of("result"));
        return WorkspaceDiscovery.prepare(request, new DiscoveryPolicy(Set.of(input), Set.of()),
                TaskBudget.defaults(), out, FileAccessProvider.current()).register(
                new WorkspaceRegistry(UUID.randomUUID(), output));
    }

    @Test
    void logicalInputSurvivesMaskingAndDoesNotReopenFiles() throws Exception {
        Path source = Files.createDirectories(input.resolve("src/main/java")).resolve("Token.java");
        Files.writeString(source, "class Token {}");
        InputPlan plan = plan();
        InputPlan.Prepared prepared = plan.prepare((entries, included) -> {}, file -> null, null);
        Files.delete(source);
        assertEquals("***", prepared.result().inventory().files().getFirst().path());
        ProjectInput frozen = prepared.project();
        assertEquals(plan.task().workspaceId(), frozen.version().workspace());
        assertEquals(prepared.result().manifest().inputId(), frozen.version().inputId());
        assertEquals("local", frozen.environment());
        ProjectInput.Unit unit = frozen.units().getFirst();
        assertEquals("src/main/java/Token.java", unit.files().getFirst().path());
        assertEquals(14, unit.files().getFirst().fingerprint().byteLength());
        assertFalse(frozen.toString().contains("Token"));
        assertThrows(UnsupportedOperationException.class, () -> unit.files().clear());
    }

    @Test
    void identifyOnlyPublishesAProjectWithAnOwnedFile() throws Exception {
        Path config = Files.createDirectories(input.resolve("src/main/resources")).resolve("application.yml");
        Files.writeString(config, "name: demo");
        InputPlan.Analysis orphan = plan().identify((entries, included) -> {}, UUID.randomUUID());
        assertEquals(1, orphan.result().inventory().files().size());
        assertNull(orphan.index());
        assertNull(orphan.result().manifest());

        Files.createDirectories(input.resolve("src/main/java"));
        InputPlan.Analysis owned = plan().identify((entries, included) -> {}, UUID.randomUUID());
        assertEquals(1, owned.index().ownedFileCount());
        assertNotNull(owned.result().manifest());
    }

    @Test
    void noFrozenFileMeansNoProject() throws Exception {
        InputPlan.Prepared empty = plan().prepare((entries, included) -> {}, file -> null, null);
        assertNull(empty.result().manifest());
        assertNull(empty.project());
    }
}
