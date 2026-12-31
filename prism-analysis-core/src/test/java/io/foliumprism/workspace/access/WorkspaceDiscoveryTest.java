package io.foliumprism.workspace.access;

import io.foliumprism.api.task.AnalysisRequest;
import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.workspace.configuration.WorkspaceRequest;
import io.foliumprism.workspace.discovery.DiscoveryResult;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.policy.DiscoveryPolicy;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static io.foliumprism.workspace.enums.DiscoveryReason.SOURCE_ROOT_MISSING;
import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class WorkspaceDiscoveryTest extends WorkspaceDirectories {

    private final TaskBudget budget = TaskBudget.defaults();

    private WorkspaceRequest paths(Path... paths) throws WorkspaceException {
        return WorkspaceRequest.create(directory, List.of(paths), null, List.of());
    }

    private WorkspaceDiscovery prepare(Path... roots) throws WorkspaceException {
        return WorkspaceDiscovery.prepare(paths(roots), new DiscoveryPolicy(Set.of(roots), Set.of()),
                budget, null, FileAccessProvider.current());
    }

    @Test
    void productionGateRunsBeforeOpeningEitherDescriptorOrProject() throws IOException {
        AnalysisRequest task = new AnalysisRequest(UUID.randomUUID(), UUID.randomUUID(), budget);
        Path missing = directory.resolve("missing");
        DiscoveryPolicy policy = new DiscoveryPolicy(Set.of(missing), Set.of());
        WorkspaceRequest external = WorkspaceRequest.create(directory, List.of(), Path.of("unknown.yml"), List.of());
        assertEquals(DENIED, assertThrows(WorkspaceException.class,
                () -> DiscoveryPlan.forScan(task, external, new DiscoveryPolicy(
                        policy.roots(), Set.of(), external.workspace())).prepare()).reason());
        OutputPlan plan = OutputPlan.create(directory, directory, output, scratch, Path.of("result"));
        assertEquals(ISOLATION_UNAVAILABLE, assertThrows(WorkspaceException.class,
                () -> DiscoveryPlan.forAnalysis(task, paths(missing), policy, plan).prepare()).reason());
        assertFalse(Files.exists(missing));
    }

    @Test
    void selectionCannotGrantReadAccessOrCreateNestedRoots() throws IOException {
        assumeTrue(hasFileAccess());
        Path nested = Files.createDirectory(input.resolve("child"));
        assertEquals(INVALID_INPUT, assertThrows(WorkspaceException.class, () -> prepare(input, nested)).reason());
        DiscoveryPolicy policy = new DiscoveryPolicy(Set.of(input), Set.of());
        assertEquals(DENIED, assertThrows(WorkspaceException.class, () -> WorkspaceDiscovery.prepare(
                paths(input, directory.resolve("absent")), policy, budget, null, FileAccessProvider.current())).reason());
    }

    @Test
    void sameNamedProjectsAndIdenticalRelativePathsRemainDistinct() throws IOException {
        assumeTrue(hasFileAccess());
        Path left = input.resolve("left/app");
        Path right = input.resolve("right/app");
        for (Path root : List.of(left, right)) {
            Path source = Files.createDirectories(root.resolve("src/main/java"));
            Files.writeString(source.resolve("User.java"), "class User {}");
        }
        DiscoveryResult result = prepare(left, right).discover((entries, included) -> {});
        assertEquals(2, result.projects().size());
        assertEquals(2, result.files().size());
        assertEquals(result.files().getFirst().path(), result.files().getLast().path());
        assertNotEquals(result.files().getFirst().project(), result.files().getLast().project());
    }

    @Test
    void noSourceRootDoesNotExpandDiscoveryToChildProjects() throws IOException {
        assumeTrue(hasFileAccess());
        Files.writeString(Files.createDirectories(input.resolve("other/src/main/java")).resolve("User.java"), "");
        DiscoveryResult result = prepare(input).discover((entries, included) -> {});
        assertTrue(result.files().isEmpty());
        assertFalse(result.complete());
        assertEquals(0, result.enumerated());
        assertEquals(SOURCE_ROOT_MISSING, result.skipped().getFirst().reason());
    }

    @Test
    void missingGeneratedDirectoryDoesNotSuggestChangingTheMainRoot() throws IOException {
        assumeTrue(hasFileAccess());
        Files.writeString(Files.createDirectories(input.resolve("src/main/java")).resolve("App.java"), "");
        DiscoveryPolicy permission = new DiscoveryPolicy(Set.of(input), Set.of(input.resolve("target/generated-sources")));
        DiscoveryResult result = WorkspaceDiscovery.prepare(paths(input), permission, budget, null,
                FileAccessProvider.current()).discover((entries, included) -> {});
        assertEquals(1, result.files().size());
        assertFalse(result.complete());
        assertTrue(result.recoveryHints().isEmpty());
    }

    @Test
    void descriptorUnderRootIsRejectedBeforeReadingAnyBytes() throws IOException {
        assumeTrue(hasFileAccess());
        Path descriptor = input.resolve("workspace.yml");
        DiscoveryPolicy permission = new DiscoveryPolicy(Set.of(input), Set.of(), descriptor);
        WorkspaceRequest external = WorkspaceRequest.create(directory, List.of(), descriptor, List.of());
        assertEquals(OVERLAPPING_ROOTS, assertThrows(WorkspaceException.class, () ->
                WorkspaceDiscovery.prepare(external, permission, budget, null, FileAccessProvider.current())).reason());
    }
}
