package io.foliumprism.workspace.access;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.workspace.configuration.WorkspaceRequest;
import io.foliumprism.workspace.discovery.ProjectScale;
import io.foliumprism.workspace.policy.DiscoveryPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static io.foliumprism.api.task.enums.ResourceLimit.INPUT_BYTES;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 独立运行的双模块输入冻结试验。文件仅含空白，验证字节总量而非 Java 语义复杂度
 */
@EnabledIf("hasFileAccess")
class InputScaleTrial extends WorkspaceDirectories {

    @Test
    void freezesAndRevalidatesMoreThanTheInitialInputWindow() throws Exception {
        Path other = Files.createDirectory(directory.resolve("second"));
        Path left = Files.createDirectories(input.resolve("src/main/java"));
        Path right = Files.createDirectories(other.resolve("src/main/java"));
        byte[] body = new byte[2 << 20];
        Arrays.fill(body, (byte) ' ');
        for (int i = 0; i < 65; i++) {
            Files.write((i % 2 == 0 ? left : right).resolve("Sample" + i + ".java"), body);
        }
        TaskBudget grant = TaskBudget.authorized(Map.of(INPUT_BYTES, 130L << 20));
        WorkspaceRequest request = WorkspaceRequest.create(directory, List.of(input, other), null, List.of(), grant);
        InputPlan plan = WorkspaceDiscovery.prepare(request, new DiscoveryPolicy(Set.of(input, other), Set.of()), grant,
                OutputPlan.create(directory, directory, output, scratch, Path.of("result")), FileAccessProvider.current())
                .register(new WorkspaceRegistry(UUID.randomUUID(), output));
        InputPlan.Result result = plan.freeze((entries, files) -> {});
        assertNotNull(result.manifest());
        ProjectScale scale = ProjectScale.measure(result.inventory());
        assertTrue(scale.complete());
        assertEquals(65, scale.files());
        assertEquals(130L << 20, scale.inputBytes());
        assertEquals(66L << 20, scale.largestModuleBytes());
    }
}
