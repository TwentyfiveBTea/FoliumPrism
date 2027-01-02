package io.foliumprism.workspace.access;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.workspace.configuration.WorkspaceRequest;
import io.foliumprism.workspace.discovery.DiscoveryInventory;
import io.foliumprism.workspace.discovery.DiscoveryResult;
import io.foliumprism.workspace.discovery.ProjectScale;
import io.foliumprism.workspace.enums.Inclusion;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.policy.DiscoveryPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static io.foliumprism.api.task.enums.ResourceLimit.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class ScaleDiscoveryTest extends WorkspaceDirectories {

    private final TaskBudget grant = TaskBudget.authorized(Map.of(REPOSITORIES, 32L,
            FILES, 20_000L, INPUT_BYTES, 256L << 20));

    @Test
    @EnabledIf("hasFileAccess")
    void moreThanSixteenRootsAlsoFreezeAndResolveThroughYaml() throws Exception {
        List<Path> roots = new ArrayList<>();
        StringBuilder yaml = new StringBuilder("""
                config_version: 1
                workspace_id: 00000000-0000-4000-8000-000000000001
                name: example
                dataset: main
                environment: local
                repositories:
                """);
        for (int i = 0; i < 17; i++) {
            Path root = Files.createDirectory(directory.resolve("repo" + i));
            Files.writeString(Files.createDirectories(root.resolve("src/main/java")).resolve("Demo.java"), "class Demo {}");
            roots.add(root);
            yaml.append("  - {repo_key: repo%d, root: repo%d, module_key: app, source_root: src, config_files: []}\n"
                    .formatted(i, i));
        }
        yaml.append("bindings: []\ncapabilities: [e01.direct]\n");
        WorkspaceRequest description = WorkspaceRequest.create(directory, List.of(), Path.of("workspace.yaml"), List.of(), grant);
        assertEquals(17, description.resolve(ByteBuffer.wrap(yaml.toString().getBytes(UTF_8))).repositories().size());
        WorkspaceRequest direct = WorkspaceRequest.create(directory, roots, null, List.of(), grant);
        InputPlan plan = WorkspaceDiscovery.prepare(direct, new DiscoveryPolicy(Set.copyOf(roots), Set.of()), grant,
                OutputPlan.create(directory, directory, output, scratch, Path.of("result")), FileAccessProvider.current())
                .register(new WorkspaceRegistry(UUID.randomUUID(), output));
        assertEquals(17, plan.freeze((entries, files) -> {}).inventory().files().size());
    }

    @Test
    void raisedTotalsDoNotRelaxIndividualSourceProtection() throws Exception {
        DiscoveryInventory inventory = new DiscoveryInventory(grant, (entries, files) -> {});
        inventory.begin("demo", "app", Path.of("src"));
        for (int i = 0; i < 10_001; i++) {
            inventory.visit("Test" + i);
            inventory.include(Path.of("Test" + i + ".java"), Inclusion.JAVA, i < 65 ? 2L << 20 : 1);
        }
        assertNull(inventory.include(Path.of("Large.java"), Inclusion.JAVA, (2L << 20) + 1));
        DiscoveryResult result = inventory.finish(0);
        assertFalse(result.complete());
        assertEquals(10_001, result.files().size());
        assertEquals((130L << 20) + 9936, ProjectScale.measure(result).inputBytes());
    }
}
