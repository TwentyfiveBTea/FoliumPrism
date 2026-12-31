package io.foliumprism.application.task;

import io.foliumprism.api.task.AnalysisRequest;
import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.application.task.exception.TaskException;
import io.foliumprism.execution.ExecutionResources;
import io.foliumprism.execution.policy.ExecutionPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static io.foliumprism.api.task.enums.TaskCode.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class TaskShutdownTest {

    private final UUID workspace = UUID.randomUUID();
    private final AnalysisRequest request = new AnalysisRequest(workspace, UUID.randomUUID(), TaskBudget.defaults());

    @Test
    void parallelCloseCancelsRunningAndQueuedTasksAndPermanentlyRejectsAdmission() throws Exception {
        CountDownLatch processing = new CountDownLatch(1);
        CountDownLatch hold = new CountDownLatch(1);
        ControlledSource source = new ControlledSource() {

            @Override
            public Contribution process(Attempt attempt, Item file) throws Exception {
                processing.countDown();
                hold.await();
                return super.process(attempt, file);
            }
        };
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults());
             TaskCoordinator tasks = new TaskCoordinator(source, resources);
             ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            UUID first = tasks.start(request);
            assertTrue(processing.await(3, TimeUnit.SECONDS));
            UUID second = tasks.start(request);
            CyclicBarrier gate = new CyclicBarrier(2);
            Future<?> closing = callers.submit(() -> {
                gate.await();
                resources.close();
                return null;
            });
            gate.await();
            resources.close();
            closing.get(3, TimeUnit.SECONDS);
            assertTrue(resources.isTerminated());
            assertEquals(0, resources.inFlight());
            assertEquals(CANCELLED, tasks.await(workspace, first).reason());
            assertEquals(CANCELLED, tasks.await(workspace, second).reason());
            assertEquals(INVALID_STATE, assertThrows(TaskException.class, () -> tasks.start(request)).code());
            assertEquals(INVALID_STATE, assertThrows(TaskException.class, () -> tasks.retry(workspace, first)).code());
            assertTrue(tasks.lastSuccess(request).isEmpty());
        } finally {
            hold.countDown();
        }
    }

    @Test
    void closeReportsQuarantinedWorkAndKeepsItsSlotUntilActualExit() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch exit = new CountDownLatch(1);
        InheritableThreadLocal<String> context = new InheritableThreadLocal<>();
        class Blocked extends ControlledSource {

            Thread worker;
            String inherited;

            @Override
            public Plan discover(Attempt attempt) throws Exception {
                worker = Thread.currentThread();
                inherited = context.get();
                entered.countDown();
                try {
                    exit.await();
                } catch (InterruptedException interrupted) {
                    exit.await();
                }
                return super.discover(attempt);
            }
        }
        Blocked source = new Blocked();
        ExecutionPolicy policy = new ExecutionPolicy(1, 1, 1, 80);
        try (ExecutionResources resources = new ExecutionResources(policy);
             TaskCoordinator tasks = new TaskCoordinator(source, resources)) {
            context.set("SYNTHETIC_PRIVATE");
            UUID id = tasks.start(request);
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            assertTrue(source.worker.isVirtual());
            assertEquals("prism-task-" + id, source.worker.getName());
            assertNull(source.inherited);
            assertTimeout(Duration.ofSeconds(1), resources::close);
            assertFalse(resources.isTerminated());
            assertEquals(1, resources.inFlight());
            assertEquals(CLEANUP_TIMEOUT, tasks.await(workspace, id).reason());
            assertEquals(INVALID_STATE, assertThrows(TaskException.class, () -> tasks.releaseReceipt(workspace, id)).code());
            exit.countDown();
            assertTrue(source.worker.join(Duration.ofSeconds(2)));
            assertEquals(CLEANUP_TIMEOUT, tasks.status(workspace, id).reason());
            assertTrue(tasks.lastSuccess(request).isEmpty());
            assertEquals(0, resources.inFlight());
            tasks.releaseReceipt(workspace, id);
        } finally {
            context.remove();
            exit.countDown();
        }
    }
}
