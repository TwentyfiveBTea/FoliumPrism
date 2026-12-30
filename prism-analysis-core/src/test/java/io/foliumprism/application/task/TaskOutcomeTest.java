package io.foliumprism.application.task;

import io.foliumprism.api.task.AnalysisRequest;
import io.foliumprism.api.task.Diagnostic;
import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.TaskReceipt;
import io.foliumprism.api.task.enums.ResourceLimit;
import io.foliumprism.application.task.TaskSource.*;
import io.foliumprism.application.task.enums.InputKind;
import io.foliumprism.application.task.exception.TaskException;
import io.foliumprism.workspace.enums.WorkspaceRejectionReason;
import io.foliumprism.workspace.exception.WorkspaceException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.stream.IntStream;

import static io.foliumprism.api.task.enums.ResourceLimit.*;
import static io.foliumprism.api.task.enums.TaskCode.*;
import static io.foliumprism.api.task.enums.TaskState.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class TaskOutcomeTest {

    private final UUID workspace = UUID.randomUUID();
    private final UUID scope = UUID.randomUUID();
    private final TaskBudget defaults = TaskBudget.defaults();

    private AnalysisRequest request(TaskBudget budget) {
        return new AnalysisRequest(workspace, scope, budget);
    }

    private TaskReceipt run(ControlledSource source, TaskBudget budget) throws InterruptedException {
        try (TaskCoordinator tasks = new TaskCoordinator(source)) {
            return tasks.await(workspace, tasks.start(request(budget)));
        }
    }

    @Test
    void keepsVerifiedNinetyNineAndSeparatesSyntaxFromConfiguration() throws Exception {
        UUID relation = UUID.randomUUID();
        ControlledSource source = new ControlledSource() {
            @Override
            public Contribution process(Attempt attempt, Item file) {
                List<Problem> problems = file == item
                        ? List.of(new Problem(SYNTAX_ERROR, item.id(), 2, 4),
                                new Problem(MISSING_CONFIG, relation, 5, 6))
                        : List.of();
                return new Contribution(attempt.runId(), file.id(), 1, 1, true, 512, 0, problems);
            }
        };
        source.plan = new Plan(1, IntStream.range(0, 100)
                .mapToObj(i -> i == 0 ? source.item : source.file(3)).toList());
        TaskReceipt receipt = run(source, defaults);
        assertEquals(PARTIAL, receipt.state());
        assertEquals(99, receipt.progress().succeeded());
        assertEquals(1, receipt.progress().failed());
        assertEquals(0, receipt.progress().unprocessed());
        assertEquals(99, receipt.verifiedFiles().size());
        assertFalse(receipt.verifiedFiles().contains(source.item.id()));
        assertNull(receipt.committed());
        assertEquals(SYNTAX_ERROR, receipt.diagnostics().getFirst().code());
        Diagnostic second = receipt.diagnostics().getLast();
        assertEquals(relation, second.subjectId());
        assertEquals(new Diagnostic.Location(source.item.id(), 5, 6), second.location());
        assertEquals(MISSING_CONFIG, second.code());
        assertThrows(UnsupportedOperationException.class, () -> receipt.diagnostics().clear());
        TaskReceipt clipped = run(source, defaults.with(DIAGNOSTICS, 1));
        assertTrue(clipped.truncated());
        assertEquals(1, clipped.diagnostics().size());
        assertEquals(receipt.diagnosticCounts(), clipped.diagnosticCounts());
    }

    @ParameterizedTest
    @EnumSource(value = ResourceLimit.class, names = {"JAVA_BYTES", "CONFIG_BYTES", "INPUT_BYTES",
            "MEMORY_BYTES", "TEMP_BYTES"})
    void enforcesPerFileAndCumulativeLimitsBeforeDispatch(ResourceLimit limit) throws Exception {
        ControlledSource source = new ControlledSource();
        InputKind kind = limit == CONFIG_BYTES ? InputKind.CONFIG : InputKind.JAVA;
        Item atLimit = new Item(UUID.randomUUID(), source.module, kind, 10, 10, 10, 10);
        boolean single = limit == JAVA_BYTES || limit == CONFIG_BYTES;
        int size = single ? 11 : 1;
        Item excess = new Item(UUID.randomUUID(), source.module, kind, size, size, size, size);
        source.plan = new Plan(1, List.of(atLimit, excess));
        TaskReceipt partial = run(source, defaults.with(limit, 10));
        assertEquals(PARTIAL, partial.state());
        assertEquals(List.of(atLimit.id()), partial.verifiedFiles());
        assertEquals(1, partial.progress().skipped());
        assertEquals(10, partial.progress().inputBytes());
        assertEquals(single ? FILE_LIMIT : RESOURCE_LIMIT, partial.diagnostics().getFirst().code());
        assertEquals(SUCCEEDED, run(source, defaults.with(limit, 11)).state());
    }

    @Test
    void rejectsEmptyDuplicateAndOverBudgetInputsBeforeProcessing() throws Exception {
        ControlledSource source = new ControlledSource();
        source.plan = new Plan(1, List.of());
        assertEquals(NO_USABLE_INPUT, run(source, defaults).reason());
        source.plan = new Plan(1, List.of(source.item, source.item));
        assertEquals(INVALID_INPUT, run(source, defaults).reason());
        source.plan = new Plan(2, List.of(source.item, source.file(10)));
        assertEquals(RESOURCE_LIMIT, run(source, defaults.with(WORKSPACE_BYTES, 1)).reason());
        assertEquals(RESOURCE_LIMIT, run(source, defaults.with(FILES, 1)).reason());
        assertEquals(RESOURCE_LIMIT, run(source, defaults.with(JAVA_BYTES, 9)).reason());
        assertEquals(SUCCEEDED, run(source, defaults.with(WORKSPACE_BYTES, 2).with(FILES, 2)).state());
    }

    @Test
    void accountsForLogAndFrameLimitsSeparately() throws Exception {
        ControlledSource source = new ControlledSource() {
            @Override
            public Contribution process(Attempt attempt, Item file) {
                return new Contribution(attempt.runId(), file.id(), 1, 1, true, file.bytes(), 4, List.of());
            }
        };
        source.plan = new Plan(1, List.of(source.item, source.file(11)));
        assertEquals(SUCCEEDED, run(source, defaults.with(LOG_BYTES, 8).with(FRAME_BYTES, 11)).state());
        assertEquals(RESOURCE_LIMIT, run(source, defaults.with(LOG_BYTES, 7)).reason());
        assertEquals(PARTIAL, run(source, defaults.with(FRAME_BYTES, 10)).state());
    }

    @ParameterizedTest
    @ValueSource(strings = {"run", "file", "protocol", "sequence", "location", "negative", "forged"})
    void rejectsForeignOrMalformedContributionsEvenAfterAValidFile(String problem) throws Exception {
        ControlledSource source = new ControlledSource() {
            @Override
            public Contribution process(Attempt attempt, Item file) throws Exception {
                if (file == item) {
                    return super.process(attempt, item);
                }
                return new Contribution(problem.equals("run") ? UUID.randomUUID() : attempt.runId(),
                        problem.equals("file") ? item.id() : file.id(), problem.equals("protocol") ? 2 : 1,
                        problem.equals("sequence") ? 3 : 1, true, 512, problem.equals("negative") ? -1 : 0,
                        List.of(new Problem(problem.equals("forged") ? DENIED : MISSING_CONFIG, file.id(),
                                0, problem.equals("location") ? 11 : 8)));
            }
        };
        source.plan = new Plan(1, List.of(source.item, source.file(10)));
        TaskReceipt failure = run(source, defaults);
        assertEquals(FAILED, failure.state());
        assertEquals(PROTOCOL_ERROR, failure.reason());
        assertTrue(failure.verifiedFiles().isEmpty());
        assertFalse(failure.retryable());
    }

    @Test
    void discardsUnsealedOrFailedUnitsAndDoesNotExposeRawErrors() throws Exception {
        ControlledSource source = new ControlledSource() {
            @Override
            public Contribution process(Attempt attempt, Item file) throws Exception {
                return switch ((int) file.bytes()) {
                    case 1 -> throw new IOException("/private/synthetic_secret");
                    case 2 -> throw new TaskException(MISSING_FILE);
                    case 3 -> new Contribution(attempt.runId(), file.id(), 1, 1, false, 1, 0, List.of());
                    case 4 -> throw new WorkspaceException(WorkspaceRejectionReason.LINK);
                    case 5 -> throw new IllegalStateException("synthetic_secret");
                    default -> super.process(attempt, file);
                };
            }
        };
        try (TaskCoordinator tasks = new TaskCoordinator(source)) {
            AnalysisRequest request = request(defaults);
            TaskReceipt first = tasks.await(workspace, tasks.start(request));
            source.plan = new Plan(1, List.of(source.file(1), source.file(2), source.file(3), source.item));
            TaskReceipt partial = tasks.await(workspace, tasks.start(request));
            assertEquals(PARTIAL, partial.state());
            assertEquals(List.of(source.item.id()), partial.verifiedFiles());
            assertEquals(List.of(IO_FAILURE, MISSING_FILE, WORKER_FAILED),
                    partial.diagnostics().stream().map(Diagnostic::code).toList());
            assertFalse(new JsonMapper().writeValueAsString(partial).contains("synthetic_secret"));
            source.plan = new Plan(1, List.of(source.item, source.file(4)));
            assertEquals(DENIED, tasks.await(workspace, tasks.start(request)).reason());
            source.plan = new Plan(1, List.of(source.file(5)));
            TaskReceipt failed = tasks.await(workspace, tasks.start(request));
            assertEquals(INTERNAL_ERROR, failed.reason());
            assertFalse(failed.toString().contains("synthetic_secret"));
            assertEquals(first.committed(), tasks.lastSuccess(request).orElseThrow());
        }
    }

    @Test
    void holdsReservationsUntilVerificationFinishesAcrossWorkspaces() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        ControlledSource source = new ControlledSource() {
            @Override
            public UUID verify(Attempt attempt, List<UUID> files) throws Exception {
                entered.countDown();
                resume.await();
                return result;
            }
        };
        source.plan = new Plan(1, List.of(new Item(UUID.randomUUID(), source.module, InputKind.JAVA,
                1, 1, MEMORY_BYTES.maximum(), 0)));
        try (TaskCoordinator tasks = new TaskCoordinator(source)) {
            UUID first = tasks.start(request(defaults));
            entered.await();
            AnalysisRequest another = new AnalysisRequest(UUID.randomUUID(), scope, defaults);
            TaskReceipt blocked = tasks.await(another.workspaceId(), tasks.start(another));
            assertEquals(RESOURCE_LIMIT, blocked.reason());
            assertTrue(tasks.lastSuccess(another).isEmpty());
            resume.countDown();
            assertEquals(SUCCEEDED, tasks.await(workspace, first).state());
            UUID retry = tasks.retry(another.workspaceId(), blocked.runId());
            assertEquals(SUCCEEDED, tasks.await(another.workspaceId(), retry).state());
        } finally {
            resume.countDown();
        }
    }
}
