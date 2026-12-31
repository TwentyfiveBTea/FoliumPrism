package io.foliumprism.application.task;

import io.foliumprism.api.task.AnalysisRequest;
import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.TaskReceipt;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.api.task.enums.TaskStage;
import io.foliumprism.api.task.enums.TaskState;
import io.foliumprism.application.task.TaskSource.Contribution;
import io.foliumprism.application.task.TaskSource.Item;
import io.foliumprism.application.task.TaskSource.Revision;
import io.foliumprism.application.task.exception.TaskException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static io.foliumprism.api.task.enums.ResourceLimit.*;
import static io.foliumprism.api.task.enums.TaskCode.*;
import static io.foliumprism.api.task.enums.TaskState.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class TaskControlTest {

    private final UUID workspace = UUID.randomUUID();
    private final UUID scope = UUID.randomUUID();
    private final AnalysisRequest request = new AnalysisRequest(workspace, scope, TaskBudget.defaults());

    private AnalysisRequest limited(TaskBudget budget) {
        return new AnalysisRequest(workspace, scope, budget);
    }

    @Test
    void cancelsQueuedAndRunningWorkWithoutLeakingTheParserOrWorkspaceQuota() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        AtomicInteger dispatched = new AtomicInteger();
        ControlledSource source = new ControlledSource() {
            @Override
            public Contribution process(Attempt attempt, Item item) throws Exception {
                dispatched.incrementAndGet();
                entered.countDown();
                resume.await();
                return super.process(attempt, item);
            }
        };
        source.plan = new TaskSource.Plan(1, List.of(source.item, source.file(10)));
        try (TaskCoordinator tasks = new TaskCoordinator(source)) {
            UUID running = tasks.start(request);
            entered.await();
            assertEquals(RUNNING, tasks.status(workspace, running).state());
            assertEquals(INVALID_STATE, assertThrows(TaskException.class,
                    () -> tasks.releaseReceipt(workspace, running)).code());
            assertEquals(TaskStage.PARSE, tasks.status(workspace, running).stage());
            UUID waiting = tasks.start(request);
            assertEquals(ACCEPTED, tasks.status(workspace, waiting).state());
            assertNull(tasks.status(workspace, waiting).progress().total());
            assertEquals(BUSY, assertThrows(TaskException.class, () -> tasks.start(request)).code());
            tasks.cancel(workspace, waiting);
            tasks.cancel(workspace, waiting);
            assertEquals(TaskCode.CANCELLED, tasks.await(workspace, waiting).reason());
            tasks.cancel(workspace, running);
            TaskReceipt cancelled = tasks.await(workspace, running);
            assertEquals(TaskState.CANCELLED, cancelled.state());
            assertEquals(2, cancelled.progress().unprocessed());
            assertEquals(1, dispatched.get());
            assertTrue(tasks.lastSuccess(request).isEmpty());
            resume.countDown();
            UUID retry = tasks.retry(workspace, running);
            assertEquals(running, tasks.await(workspace, retry).parentRunId());
            assertEquals(SUCCEEDED, tasks.status(workspace, retry).state());
        }
    }

    @Test
    void serializesCancellationWithCommitAndKeepsTheLastSuccess() throws Exception {
        Gate gate = new Gate(2);
        try (TaskCoordinator tasks = new TaskCoordinator(gate)) {
            UUID first = tasks.start(request);
            TaskReceipt success = tasks.await(workspace, first);
            assertEquals(success, tasks.cancel(workspace, first));
            UUID second = tasks.start(request);
            gate.entered.await();
            assertEquals(VERIFYING, tasks.status(workspace, second).state());
            tasks.cancel(workspace, second);
            TaskReceipt cancelled = tasks.await(workspace, second);
            assertNull(cancelled.resultId());
            assertEquals(TaskCode.CANCELLED, cancelled.reason());
            assertEquals(success.committed(), tasks.lastSuccess(request).orElseThrow());
            assertEquals(INVALID_STATE, assertThrows(TaskException.class, () -> tasks.retry(workspace, first)).code());
        }
    }

    @Test
    void lateCompletionCannotOverwriteAnIdenticalReferenceAtANewerGeneration() throws Exception {
        Gate gate = new Gate(2);
        try (TaskCoordinator tasks = new TaskCoordinator(gate)) {
            TaskReceipt first = tasks.await(workspace, tasks.start(request));
            UUID slow = tasks.start(request);
            gate.entered.await();
            TaskReceipt fast = tasks.await(workspace, tasks.start(request));
            assertEquals(first.resultId(), fast.resultId());
            assertEquals(2, fast.committed().generation());
            gate.resume.countDown();
            TaskReceipt stale = tasks.await(workspace, slow);
            assertEquals(STALE_BASE, stale.reason());
            assertEquals(FAILED, stale.state());
            assertNull(stale.committed());
            assertEquals(fast.committed(), tasks.lastSuccess(request).orElseThrow());
        }
    }

    @Test
    void retriesReadFreshInputAndRecheckAccess() throws Exception {
        Gate gate = new Gate(1);
        try (TaskCoordinator tasks = new TaskCoordinator(gate)) {
            UUID id = tasks.start(request);
            gate.entered.await();
            gate.revision = new Revision(gate.revision.grant(), UUID.randomUUID());
            gate.resume.countDown();
            TaskReceipt stale = tasks.await(workspace, id);
            assertEquals(INPUT_CHANGED, stale.reason());
            Revision current = gate.revision;
            gate.revision = null;
            assertEquals(DENIED, assertThrows(TaskException.class, () -> tasks.retry(workspace, id)).code());
            assertEquals(DENIED, assertThrows(TaskException.class, () -> tasks.start(request)).code());
            gate.revision = current;
            gate.plan = new TaskSource.Plan(2, List.of(gate.file(7)));
            UUID retry = tasks.retry(workspace, id);
            TaskReceipt updated = tasks.await(workspace, retry);
            assertNotEquals(id, retry);
            assertEquals(id, updated.parentRunId());
            assertEquals(7, updated.progress().inputBytes());
            assertEquals(SUCCEEDED, updated.state());
            assertEquals(stale, tasks.status(workspace, id));
        }
    }

    @Test
    void revocationPreventsCommitAndHidesEarlierReceipts() throws Exception {
        Gate gate = new Gate(1);
        try (TaskCoordinator tasks = new TaskCoordinator(gate)) {
            UUID id = tasks.start(request);
            gate.entered.await();
            gate.revision = new Revision(UUID.randomUUID(), gate.revision.input());
            gate.resume.countDown();
            assertEquals(DENIED, assertThrows(TaskException.class, () -> tasks.await(workspace, id)).code());
            assertEquals(SUCCEEDED, tasks.await(workspace, tasks.start(request)).state());
            assertEquals(1, tasks.lastSuccess(request).orElseThrow().generation());
        }
    }

    @Test
    void taskTimeIncludesWaitingAndModuleTimeInterruptsWork() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch block = new CountDownLatch(1);
        ControlledSource source = new ControlledSource() {
            @Override
            public Contribution process(Attempt attempt, Item item) throws Exception {
                entered.countDown();
                block.await();
                return super.process(attempt, item);
            }
        };
        try (TaskCoordinator tasks = new TaskCoordinator(source)) {
            UUID active = tasks.start(limited(request.budget().with(MODULE_MILLIS, 500)));
            entered.await();
            UUID waiting = tasks.start(limited(request.budget().with(TASK_MILLIS, 50)));
            assertEquals(TIMEOUT, tasks.await(workspace, waiting).reason());
            assertNull(tasks.status(workspace, waiting).startedAt());
            assertEquals(MODULE_TIMEOUT, tasks.await(workspace, active).reason());
            assertTrue(tasks.lastSuccess(request).isEmpty());
        }
    }

    @Test
    void uncooperativeWorkIsQuarantinedAndCannotPublishLate() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ControlledSource source = new ControlledSource() {
            @Override
            public Contribution process(Attempt attempt, Item item) throws Exception {
                entered.countDown();
                try {
                    release.await();
                } catch (InterruptedException ignored) {
                    // 模拟不响应第一次中断的执行端
                    release.await();
                }
                return super.process(attempt, item);
            }
        };
        try (TaskCoordinator tasks = new TaskCoordinator(source)) {
            UUID id = tasks.start(limited(request.budget().with(CLEANUP_MILLIS, 30)));
            entered.await();
            tasks.cancel(workspace, id);
            TaskReceipt timeout = tasks.await(workspace, id);
            assertEquals(CLEANUP_TIMEOUT, timeout.reason());
            assertFalse(timeout.retryable());
            UUID queued = tasks.start(request);
            assertEquals(BUSY, assertThrows(TaskException.class, () -> tasks.start(request)).code());
            release.countDown();
            assertEquals(1, tasks.await(workspace, queued).committed().generation());
            assertEquals(timeout, tasks.status(workspace, id));
        } finally {
            release.countDown();
        }
    }

    @Test
    void closeInterruptsUncommittedTasksAndRejectsNewWork() throws Exception {
        Gate gate = new Gate(1);
        TaskCoordinator tasks = new TaskCoordinator(gate);
        UUID id = tasks.start(request);
        gate.entered.await();
        tasks.close();
        tasks.close();
        assertEquals(TaskCode.CANCELLED, tasks.await(workspace, id).reason());
        assertEquals(INVALID_STATE, assertThrows(TaskException.class, () -> tasks.start(request)).code());
    }

    private static final class Gate extends ControlledSource {

        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch resume = new CountDownLatch(1);
        private final AtomicInteger remaining;

        Gate(int pauseAt) {
            remaining = new AtomicInteger(pauseAt);
        }

        @Override
        public UUID verify(Attempt attempt, List<UUID> files) throws Exception {
            if (remaining.decrementAndGet() == 0) {
                entered.countDown();
                resume.await();
            }
            return super.verify(attempt, files);
        }
    }

    @Test
    void returningToTheOriginalResultStillInvalidatesAnOlderWriter() throws Exception {
        Gate gate = new Gate(2);
        try (TaskCoordinator tasks = new TaskCoordinator(gate)) {
            TaskReceipt first = tasks.await(workspace, tasks.start(request));
            UUID slow = tasks.start(request);
            try {
                gate.entered.await();
                gate.result = UUID.randomUUID();
                TaskReceipt intermediate = tasks.await(workspace, tasks.start(request));
                assertNotEquals(first.resultId(), intermediate.resultId());
                gate.result = first.resultId();
                TaskReceipt restored = tasks.await(workspace, tasks.start(request));
                assertEquals(first.resultId(), restored.resultId());
                assertEquals(3, restored.committed().generation());
            } finally {
                gate.resume.countDown();
            }
            assertEquals(STALE_BASE, tasks.await(workspace, slow).reason());
            assertEquals(3, tasks.lastSuccess(request).orElseThrow().generation());
        }
    }
}
