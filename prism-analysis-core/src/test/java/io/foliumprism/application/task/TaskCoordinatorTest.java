package io.foliumprism.application.task;

import io.foliumprism.api.task.AnalysisRequest;
import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.TaskReceipt;
import io.foliumprism.api.task.enums.TaskStage;
import io.foliumprism.application.task.exception.TaskException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.UUID;

import static io.foliumprism.api.task.enums.TaskCode.*;
import static io.foliumprism.api.task.enums.TaskState.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class TaskCoordinatorTest {

    private final ControlledSource source = new ControlledSource();
    private final AnalysisRequest request =
            new AnalysisRequest(UUID.randomUUID(), UUID.randomUUID(), TaskBudget.defaults());

    @Test
    void registersIndependentAttemptsAndKeepsTheLatestSuccessfulVersion() throws Exception {
        try (TaskCoordinator tasks = new TaskCoordinator(source)) {
            UUID first = tasks.start(request);
            TaskReceipt receipt = tasks.await(request.workspaceId(), first);
            assertEquals(SUCCEEDED, receipt.state());
            assertNull(receipt.parentRunId());
            assertEquals(0, receipt.base().generation());
            assertEquals(1, receipt.committed().generation());
            assertEquals(1, receipt.progress().succeeded());
            assertNotNull(receipt.startedAt());
            assertNotNull(receipt.endedAt());
            assertTrue(receipt.progress().stageNanos().keySet().containsAll(List.of(
                    TaskStage.PREFLIGHT, TaskStage.DISCOVERY, TaskStage.PARSE, TaskStage.VERIFY, TaskStage.COMMIT)));
            assertTrue(receipt.progress().stageNanos().values().stream().allMatch(elapsed -> elapsed >= 0));
            UUID second = tasks.start(request);
            assertNotEquals(first, second);
            TaskReceipt next = tasks.await(request.workspaceId(), second);
            assertEquals(receipt.committed(), next.base());
            assertEquals(2, next.committed().generation());
            assertEquals(next.committed(), tasks.lastSuccess(request).orElseThrow());
            assertEquals(receipt, tasks.status(request.workspaceId(), first));
            assertEquals(NOT_FOUND, assertThrows(TaskException.class,
                    () -> tasks.status(UUID.randomUUID(), first)).code());
        }
    }

    @Test
    void newAuthorizationCannotReadThePreviousResultThroughTheBaseReference() throws Exception {
        try (TaskCoordinator tasks = new TaskCoordinator(source)) {
            TaskReceipt first = tasks.await(request.workspaceId(), tasks.start(request));
            source.revision = new TaskSource.Revision(UUID.randomUUID(), source.revision.input());
            assertTrue(tasks.lastSuccess(request).isEmpty());
            assertEquals(DENIED, assertThrows(TaskException.class,
                    () -> tasks.status(request.workspaceId(), first.runId())).code());
            source.result = UUID.randomUUID();
            TaskReceipt next = tasks.await(request.workspaceId(), tasks.start(request));
            assertNull(next.base().resultId());
            assertEquals(1, next.base().generation());
            assertEquals(2, next.committed().generation());
            assertEquals(SUCCEEDED, next.state());
        }
    }

    @Test
    void preflightCannotExposeTheAuthorityProvidersRawErrors() {
        ControlledSource broken = new ControlledSource() {
            @Override
            public Revision current(AnalysisRequest ignored) {
                throw new IllegalStateException("synthetic_secret");
            }
        };
        try (TaskCoordinator tasks = new TaskCoordinator(broken)) {
            TaskException error = assertThrows(TaskException.class, () -> tasks.start(request));
            assertEquals(INTERNAL_ERROR, error.code());
            assertNull(error.getCause());
        }
    }

    @Test
    void anUnknownCommitBlocksResubmissionForThatScope() throws Exception {
        ControlledSource uncertain = new ControlledSource() {
            @Override
            public UUID verify(Attempt attempt, List<UUID> files) {
                throw new TaskException(COMMIT_UNKNOWN);
            }
        };
        try (TaskCoordinator tasks = new TaskCoordinator(uncertain)) {
            TaskReceipt result = tasks.await(request.workspaceId(), tasks.start(request));
            assertFalse(result.retryable());
            assertThrows(TaskException.class, () -> tasks.retry(request.workspaceId(), result.runId()));
            assertEquals(COMMIT_UNKNOWN, assertThrows(TaskException.class, () -> tasks.start(request)).code());
            AnalysisRequest other = new AnalysisRequest(request.workspaceId(), UUID.randomUUID(), request.budget());
            assertNotNull(tasks.start(other));
        }
    }

    @Test
    void discardingACompletedReceiptKeepsTheSuccessfulBase() throws Exception {
        try (TaskCoordinator tasks = new TaskCoordinator(source)) {
            UUID id = tasks.start(request);
            TaskReceipt original = tasks.await(request.workspaceId(), id);
            tasks.releaseReceipt(request.workspaceId(), id);
            assertEquals(NOT_FOUND, assertThrows(TaskException.class,
                    () -> tasks.status(request.workspaceId(), id)).code());
            assertEquals(original.committed(), tasks.lastSuccess(request).orElseThrow());
        }
    }

    @Test
    void invalidCandidateNeverBecomesSuccessfulOrRetryable() throws Exception {
        source.result = null;
        try (TaskCoordinator tasks = new TaskCoordinator(source)) {
            TaskReceipt result = tasks.await(request.workspaceId(), tasks.start(request));
            assertEquals(INVALID_RESULT, result.reason());
            assertTrue(tasks.lastSuccess(request).isEmpty());
            assertFalse(result.retryable());
        }
    }
}
