package io.foliumprism.workspace.access;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.workspace.configuration.WorkspaceRequest;
import io.foliumprism.workspace.discovery.DiscoveryResult;
import io.foliumprism.workspace.discovery.DiscoveryResult.File;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.policy.DiscoveryPolicy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static io.foliumprism.api.task.enums.ResourceLimit.*;
import static io.foliumprism.workspace.enums.DiscoveryReason.*;
import static io.foliumprism.workspace.enums.Inclusion.GENERATED_JAVA;
import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.CHANGED;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIf("hasFileAccess")
class DiscoveryInventoryTest extends WorkspaceDirectories {

    private TaskBudget budget = TaskBudget.defaults();
    private Path java;

    @BeforeEach
    void project() throws IOException {
        java = Files.createDirectories(input.resolve("src/main/java"));
        Files.writeString(java.resolve("User.java"), "class User {}");
    }

    private WorkspaceDiscovery prepare(Path... generated) throws WorkspaceException {
        WorkspaceRequest request = WorkspaceRequest.create(input, List.of(Path.of(".")), null, List.of());
        return WorkspaceDiscovery.prepare(request, new DiscoveryPolicy(Set.of(input), Set.of(generated)),
                budget, null, FileAccessProvider.current());
    }

    private DiscoveryResult scan(Path... generated) throws WorkspaceException {
        return prepare(generated).discover((entries, included) -> {});
    }

    @Test
    void discoversSortedJavaAndAllOptionalCandidatesWithoutLookingForOtherProjects() throws IOException {
        Files.writeString(java.resolve("Apple.java"), "class Apple {}");
        Path resources = Files.createDirectory(java.getParent().resolve("resources"));
        for (String name : List.of("application.properties", "application.yml", "application.yaml", "application-dev.yml")) {
            Files.writeString(resources.resolve(name), "password: synthetic_secret");
        }
        Path subproject = Files.createDirectories(input.resolve("other/src/main/java"));
        Files.writeString(subproject.resolve("Hidden.java"), "");
        DiscoveryResult result = scan();
        assertTrue(result.complete());
        assertEquals(List.of("src/main/java/Apple.java", "src/main/java/User.java",
                "src/main/resources/application.properties", "src/main/resources/application.yaml",
                "src/main/resources/application.yml"), result.files().stream().map(File::path).toList());
        assertEquals(2, result.enumerated());
        assertFalse(result.toString().contains("synthetic_secret"));
        assertFalse(result.toString().contains(input.toString()));
    }

    @Test
    void prunesDirectoriesAndCanSelectSpecificGeneratedTree() throws IOException {
        for (String dir : List.of(".git", ".idea", ".foliumprism", "target", "build", "node_modules", "test",
                "generated-sources")) {
            Files.writeString(Files.createDirectory(java.resolve(dir)).resolve("Excluded.java"), "class Excluded {}");
        }
        for (String file : List.of("metadata.log", "Binary.class", "tools.jar", "unknown.txt", ".hidden")) {
            Files.writeString(java.resolve(file), "");
        }
        DiscoveryResult result = scan();
        assertTrue(result.complete());
        assertEquals(1, result.files().size());
        assertEquals(14, result.enumerated());
        assertEquals(13, result.skipped().size());
        assertEquals(1, result.counts().get(GENERATED));
        assertEquals(4, result.counts().get(BUILD));
        assertEquals(1, result.counts().get(TEST));
        Path approved = Files.createDirectories(input.resolve("target/generated-sources"));
        Files.writeString(approved.resolve("Generated.java"), "");
        DiscoveryResult optedIn = scan(approved);
        assertEquals(2, optedIn.files().size());
        assertEquals("target/generated-sources/Generated.java", optedIn.files().getLast().path());
        assertEquals(GENERATED_JAVA, optedIn.files().getLast().inclusion());
        assertEquals(2, scan(java.resolve("generated-sources")).files().size());
        assertThrows(WorkspaceException.class, () -> scan(java.resolve("test")));
        assertThrows(WorkspaceException.class, () -> scan(input.resolve("target/../src/main/java")));
        assertThrows(WorkspaceException.class, () -> scan(directory.resolve("generated-sources")));
    }

    @Test
    void enforcesDepthAndDiagnosticLimitsAndCountsEveryPrunedName() throws IOException {
        Files.writeString(Files.createDirectory(java.resolve("layer")).resolve("Deep.java"), "");
        Files.createDirectory(java.resolve("target"));
        Files.createDirectory(java.resolve("build"));
        budget = budget.with(DIRECTORY_DEPTH, 3).with(DIAGNOSTICS, 1);
        DiscoveryResult result = scan();
        assertFalse(result.complete());
        assertEquals(1, result.files().size());
        assertEquals(1, result.counts().get(DEPTH));
        assertEquals(1, result.skipped().size());
        assertTrue(result.truncated());
        assertEquals(4, result.enumerated());
        budget = budget.with(ENTRIES, 2);
        DiscoveryResult capped = scan();
        assertEquals(2, capped.enumerated());
        assertEquals(1, capped.counts().get(ENTRY_COUNT));
        assertFalse(capped.complete());
    }

    @Test
    void limitsFilesAndBytesBeforeAddingToInventory() throws IOException {
        Files.writeString(java.resolve("Small.java"), "abc");
        budget = budget.with(FILES, 1);
        DiscoveryResult files = scan();
        assertFalse(files.complete());
        assertEquals(1, files.files().size());
        assertEquals(1, files.counts().get(FILE_COUNT));
        budget = TaskBudget.defaults().with(JAVA_BYTES, 3);
        DiscoveryResult small = scan();
        assertEquals(1, small.counts().get(FILE_SIZE));
        assertEquals(3, small.bytes());
        assertEquals("src/main/java/Small.java", small.files().getFirst().path());
        budget = TaskBudget.defaults().with(INPUT_BYTES, 13);
        assertEquals(1, scan().counts().get(INPUT_SIZE));
        Path resources = Files.createDirectory(java.getParent().resolve("resources"));
        Files.writeString(resources.resolve("application.yml"), "key: value");
        budget = TaskBudget.defaults().with(CONFIG_BYTES, 2);
        assertEquals(1, scan().counts().get(FILE_SIZE));
    }

    @Test
    void rejectsLinksCyclesAndRootReplacement() throws IOException {
        Path link = java.resolve("other");
        Files.createSymbolicLink(link, directory);
        assertThrows(WorkspaceException.class, this::scan);
        Files.delete(link);
        Files.createSymbolicLink(link, java);
        assertThrows(WorkspaceException.class, this::scan);
        Files.delete(link);
        Files.createLink(java.resolve("alias.java"), java.resolve("User.java"));
        assertThrows(WorkspaceException.class, this::scan);
        WorkspaceDiscovery prepared = prepare();
        Files.move(input, directory.resolve("moved"));
        Files.createDirectory(input);
        assertThrows(WorkspaceException.class, () -> prepared.discover((entries, included) -> {}));
    }

    @Test
    void fileCapUsesStableNameOrderEvenIfPlatformReturnsReverseOrder() throws IOException {
        Files.writeString(java.resolve("Apple.java"), "class Apple {}");
        ForwardingFileAccess reverse = new ForwardingFileAccess() {

            @Override
            public void list(Lookup request, Identity directory, Visitor visitor) throws WorkspaceException {
                visitor.visit("User.java");
                visitor.visit("Apple.java");
            }
        };
        WorkspaceRequest paths = WorkspaceRequest.create(directory, List.of(input), null, List.of());
        WorkspaceDiscovery pending = WorkspaceDiscovery.prepare(paths, new DiscoveryPolicy(Set.of(input), Set.of()),
                budget.with(FILES, 1), null, reverse);
        DiscoveryResult result = pending.discover((entries, included) -> {});
        assertEquals("src/main/java/Apple.java", result.files().getFirst().path());
    }

    @Test
    void missingPreviouslyDiscoveredFileCannotProduceACompleteInventory() throws IOException {
        Path original = java.resolve("User.java");
        SecureFileAccess removing = new ForwardingFileAccess() {

            @Override
            public Entry lookup(Lookup request) throws WorkspaceException {
                if (request.relative.startsWith("src/main/resources") && Files.exists(original)) {
                    try {
                        Files.delete(original);
                    } catch (IOException error) {
                        throw new AssertionError(error);
                    }
                }
                return super.lookup(request);
            }
        };
        WorkspaceRequest paths = WorkspaceRequest.create(input, List.of(Path.of(".")), null, List.of());
        WorkspaceDiscovery pending = WorkspaceDiscovery.prepare(paths, new DiscoveryPolicy(Set.of(input), Set.of()),
                budget, null, removing);
        WorkspaceException failure = assertThrows(WorkspaceException.class,
                () -> pending.discover((entries, included) -> {}));
        assertEquals(CHANGED, failure.reason());
    }
}
