package io.foliumprism.workspace.access;

import io.foliumprism.api.task.AnalysisRequest;
import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.TaskReceipt;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.api.task.enums.TaskState;
import io.foliumprism.application.task.TaskCoordinator;
import io.foliumprism.application.task.TaskSource;
import io.foliumprism.application.task.enums.InputKind;
import io.foliumprism.corpus.E01Corpus;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static io.foliumprism.api.task.enums.TaskCode.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 真实执行样例根授权和只读输入交接。按已知题目注入阶段诊断，不启动解析器或推断框架关系
 */
@EnabledIf("hasFileAccess")
class TaskWorkspaceTest extends WorkspaceDirectories {

    @ParameterizedTest
    @ValueSource(strings = {"F03", "F04", "S04"})
    void separatesExplicitScopeAndIncompleteSemanticsFromFileFailure(String sample) throws Exception {
        List<String> selection = E01Corpus.prepare(input, sample);
        Path root = input.resolve("fixture");
        List<TaskSource.Item> items = new ArrayList<>();
        WorkspaceAccess orders = WorkspaceAccess.authorize(root.resolve("Order Service"), scratch, output);
        UUID order = UUID.randomUUID();
        TaskSource.Item lookup = capture(orders, order, "sample/order/OrderLookup.java");
        TaskSource.Item client = capture(orders, order, "sample/order/ProductClient.java");
        items.add(lookup);
        items.add(client);
        if (selection.contains("products")) {
            WorkspaceAccess products = WorkspaceAccess.authorize(root.resolve("Product Service"), scratch, output);
            items.add(capture(products, UUID.randomUUID(), "sample/product/ProductController.java"));
        }
        TaskSource source = new TaskSource() {

            private final Revision revision = new Revision(UUID.randomUUID(), UUID.randomUUID());

            @Override
            public Revision current(AnalysisRequest request) {
                return revision;
            }

            @Override
            public Plan discover(Attempt attempt) {
                return new Plan(0, items);
            }

            @Override
            public Contribution process(Attempt attempt, Item file) {
                List<Problem> problems = switch (sample) {
                    case "F03" -> problem(file, client, MISSING_SOURCE, 202, 249);
                    case "F04" -> problem(file, client, MISSING_CONFIG, 221, 236);
                    case "S04" -> problem(file, lookup, SYNTAX_ERROR, 120, 133);
                    default -> throw new AssertionError();
                };
                return new Contribution(attempt.runId(), file.id(), 1, 1, true, 256, 0, problems);
            }

            @Override
            public UUID verify(Attempt attempt, List<UUID> files) {
                return files.contains(client.id()) ? revision.input() : null;
            }
        };
        UUID workspace = UUID.randomUUID();
        AnalysisRequest request = new AnalysisRequest(workspace, UUID.randomUUID(), TaskBudget.defaults());
        try (TaskCoordinator tasks = new TaskCoordinator(source)) {
            TaskReceipt result = tasks.await(workspace, tasks.start(request));
            assertEquals(1, result.diagnostics().size());
            assertEquals(sample.equals("F03") ? 2 : 3, result.progress().total());
            assertEquals(sample.equals("S04") ? 1 : 0, result.progress().failed());
            if (sample.equals("S04")) {
                assertEquals(TaskState.PARTIAL, result.state());
                assertEquals(SYNTAX_ERROR, result.diagnostics().getFirst().code());
                assertFalse(result.verifiedFiles().contains(lookup.id()));
                assertTrue(tasks.lastSuccess(request).isEmpty());
            } else {
                assertEquals(TaskState.SUCCEEDED, result.state());
                assertEquals(sample.equals("F03") ? MISSING_SOURCE : MISSING_CONFIG,
                        result.diagnostics().getFirst().code());
                assertEquals(client.id(), result.diagnostics().getFirst().location().fileId());
                assertEquals(items.size(), result.verifiedFiles().size());
            }
        }
    }

    private static TaskSource.Item capture(WorkspaceAccess access, UUID module, String relative) throws Exception {
        ByteBuffer bytes = access.read(Path.of("src/main/java").resolve(relative)).content();
        assertTrue(bytes.isReadOnly());
        int size = bytes.remaining();
        return new TaskSource.Item(UUID.randomUUID(), module, InputKind.JAVA,
                size, UTF_8.decode(bytes).length(), size, 0);
    }

    private static List<TaskSource.Problem> problem(TaskSource.Item file, TaskSource.Item target, TaskCode code,
                                                    int start, int end) {
        return file.equals(target) ? List.of(new TaskSource.Problem(code, file.id(), start, end)) : List.of();
    }
}
