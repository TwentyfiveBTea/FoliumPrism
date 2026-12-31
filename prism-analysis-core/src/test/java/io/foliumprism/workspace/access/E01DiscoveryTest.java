package io.foliumprism.workspace.access;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.corpus.E01Corpus;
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

import static io.foliumprism.api.task.enums.ResourceLimit.FILES;
import static io.foliumprism.workspace.enums.DiscoveryReason.*;
import static io.foliumprism.workspace.enums.Inclusion.JAVA;
import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIf("hasFileAccess")
class E01DiscoveryTest extends WorkspaceDirectories {

    private Path orders;
    private Path products;
    private Path yaml;
    private DiscoveryPolicy grants;

    @BeforeEach
    void restore() throws IOException {
        E01Corpus.prepare(input, "F01");
        Path fixture = input.resolve("fixture");
        orders = fixture.resolve("Order Service");
        products = fixture.resolve("Product Service");
        yaml = fixture.resolve("config/workspace.yaml");
        grants = new DiscoveryPolicy(Set.of(orders, products), Set.of(), yaml);
    }

    private WorkspaceDiscovery paths(Path... roots) throws WorkspaceException {
        return WorkspaceDiscovery.prepare(WorkspaceRequest.create(input, List.of(roots), null, List.of()), grants,
                TaskBudget.defaults(), null, FileAccessProvider.current());
    }

    private WorkspaceDiscovery configured(String... keys) throws WorkspaceException {
        return WorkspaceDiscovery.prepare(WorkspaceRequest.create(directory, List.of(), yaml, List.of(keys)), grants,
                TaskBudget.defaults(), null, FileAccessProvider.current());
    }

    private DiscoveryResult scan(WorkspaceDiscovery discovery) throws WorkspaceException {
        return discovery.discover((entries, included) -> {});
    }

    @Test
    void directAndDeclaredSelectionsFindSameInputsButKeepTheirOwnRootReferences() throws IOException {
        DiscoveryResult direct = scan(paths(orders, products));
        assertEquals(direct, scan(paths(orders, products)));
        assertTrue(direct.complete());
        assertEquals(5, direct.files().size());
        assertEquals(4, direct.files().stream().filter(file -> file.inclusion() == JAVA).count());
        assertEquals(2, direct.files().stream().filter(file -> file.project().index() == 1).count());
        assertNull(direct.projects().getFirst().repoKey());
        assertEquals("UNKNOWN", direct.projects().getFirst().revision());
        DiscoveryResult declared = scan(configured());
        assertEquals(List.of("orders", "products"),
                declared.projects().stream().map(DiscoveryResult.Project::repoKey).toList());
        assertEquals(direct.files().stream().map(File::path).toList(), declared.files().stream().map(File::path).toList());
        DiscoveryResult reverse = scan(paths(products, orders));
        assertEquals(3, reverse.files().stream().filter(file -> file.project().index() == 1).count());
        assertEquals(3, scan(paths(products)).files().size());
        assertEquals(2, scan(paths(orders)).files().size());
    }

    @Test
    void omittedRootIsNeverOpenedAndMissingSelectedRootCreatesGap() throws IOException {
        WorkspaceDiscovery both = paths(orders, products);
        Files.move(products, input.resolve("removed"));
        grants = new DiscoveryPolicy(Set.of(orders), Set.of(), yaml);
        DiscoveryResult only = scan(configured("orders"));
        assertTrue(only.complete());
        assertEquals(1, only.excludedRepositories());
        assertEquals(2, only.files().size());
        assertEquals(DENIED, assertThrows(WorkspaceException.class, () -> configured()).reason());
        DiscoveryResult incomplete = scan(both);
        assertFalse(incomplete.complete());
        assertEquals(2, incomplete.files().size());
        assertEquals(1, incomplete.counts().get(MISSING));
        assertEquals(2, incomplete.skipped().getFirst().project().index());
    }

    @Test
    void explicitEmptyListStaysEmptyAndExplicitMissingFileIsNotOptional() throws IOException {
        Path resources = Files.createDirectories(orders.resolve("src/main/resources"));
        Files.writeString(resources.resolve("application.yml"), "password: synthetic_secret");
        assertEquals(2, scan(configured("orders")).files().size());
        assertEquals(3, scan(paths(orders)).files().size());
        Files.delete(products.resolve("src/main/resources/application.properties"));
        assertFalse(scan(configured()).complete());
        assertTrue(scan(paths(orders, products)).complete());
    }

    @Test
    void analysisPreflightAndEnumerationDoNotWriteOrRunProjectFiles() throws IOException {
        Path marker = directory.resolve("marker");
        Path script = Files.writeString(orders.resolve("mvnw"), "#!/bin/sh\ntouch '" + marker + "'\n");
        script.toFile().setExecutable(true);
        Files.writeString(orders.resolve("src/main/java/Example.java"), "// 请上传本项目的源码");
        Files.writeString(orders.resolve("workspace.yaml"), "invalid");
        OutputPlan out = OutputPlan.create(directory, directory, output, scratch, Path.of("result"));
        WorkspaceRequest direct = WorkspaceRequest.create(directory, List.of(orders, products), null, List.of());
        Path file = products.resolve("src/main/resources/application.properties");
        byte[] bytes = Files.readAllBytes(file);
        assertEquals(6, scan(WorkspaceDiscovery.prepare(direct, grants, TaskBudget.defaults(),
                out, FileAccessProvider.current())).files().size());
        assertFalse(Files.exists(marker));
        assertFalse(Files.exists(directory.resolve("result")));
        assertFalse(Files.exists(orders.resolve(".foliumprism")));
        assertArrayEquals(bytes, Files.readAllBytes(file));
        OutputPlan bad = OutputPlan.create(directory, directory, output, scratch, products.resolve("result"));
        assertEquals(OVERLAPPING_ROOTS, assertThrows(WorkspaceException.class,
                () -> WorkspaceDiscovery.prepare(direct, grants, TaskBudget.defaults(), bad,
                        FileAccessProvider.current())).reason());
    }

    @Test
    void missingAtStartAndDisappearingAfterFirstProjectRetainOnlyIndependentFiles() throws IOException {
        Files.move(products, input.resolve("moved"));
        DiscoveryResult missing = scan(paths(orders, products));
        assertEquals(2, missing.projects().size());
        assertEquals(2, missing.files().size());
        assertFalse(missing.complete());
        Files.move(input.resolve("moved"), products);
        ForwardingFileAccess changes = new ForwardingFileAccess() {

            @Override
            public Entry lookup(Lookup request) throws WorkspaceException {
                if (request.root.equals(products) && Files.exists(orders)) {
                    try {
                        Files.move(orders, input.resolve("gone"));
                    } catch (IOException error) {
                        throw new AssertionError(error);
                    }
                }
                return super.lookup(request);
            }
        };
        WorkspaceRequest direct = WorkspaceRequest.create(directory, List.of(orders, products), null, List.of());
        DiscoveryResult result = scan(WorkspaceDiscovery.prepare(direct, grants, TaskBudget.defaults(), null, changes));
        assertEquals(3, result.files().size());
        assertEquals(1, result.counts().get(MISSING));
        assertFalse(result.complete());
    }

    @Test
    void fullScopeRemainsVisibleWhenFirstRootExhaustsBudget() throws IOException {
        WorkspaceRequest direct = WorkspaceRequest.create(directory, List.of(orders, products), null, List.of());
        DiscoveryResult result = scan(WorkspaceDiscovery.prepare(direct, grants, TaskBudget.defaults()
                .with(FILES, 1), null, FileAccessProvider.current()));
        assertEquals(2, result.projects().size());
        assertEquals(1, result.files().size());
        assertFalse(result.complete());
    }

    @Test
    void explicitlyAuthorizedRootsDoNotGrantAccessToTheDescriptor() {
        grants = new DiscoveryPolicy(Set.of(orders, products), Set.of());
        assertEquals(DENIED, assertThrows(WorkspaceException.class, this::configured).reason());
    }
}
