package io.foliumprism.application.task;

import io.foliumprism.api.task.AnalysisRequest;
import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.TaskReceipt;
import io.foliumprism.api.task.enums.ResourceLimit;
import io.foliumprism.application.task.TaskSource.Item;
import io.foliumprism.application.task.TaskSource.Plan;
import io.foliumprism.application.task.enums.InputKind;
import io.foliumprism.application.task.exception.TaskException;
import io.foliumprism.execution.ExecutionResources;
import io.foliumprism.execution.policy.ExecutionPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static io.foliumprism.api.task.enums.ResourceLimit.*;
import static io.foliumprism.api.task.enums.TaskCode.*;
import static io.foliumprism.api.task.enums.TaskState.SUCCEEDED;
import static io.foliumprism.api.task.enums.TaskState.VERIFYING;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class TaskAdmissionTest {

    private static final int WAIT_SECONDS = 5;
    private static final int QUEUE_BUDGET_MILLIS = 150;
    private static final long HOST_MEMORY_BYTES = 256L * 1024 * 1024;
    private static final long HOST_TEMP_BYTES = 768L * 1024 * 1024;

    private AnalysisRequest request(UUID workspace) {
        return new AnalysisRequest(workspace, UUID.randomUUID(), TaskBudget.defaults());
    }

    @Test
    void closingOneBorrowerReleasesOnlyItsOwnWorkspaceSlot() throws Exception {
        UUID workspace = UUID.randomUUID();
        VerificationGate gate = new VerificationGate(2);
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults());
             TaskCoordinator first = new TaskCoordinator(gate, resources);
             TaskCoordinator second = new TaskCoordinator(gate, resources)) {
            UUID closing = first.start(request(workspace));
            UUID retained = second.start(request(workspace));
            assertTrue(gate.entered.await(WAIT_SECONDS, TimeUnit.SECONDS));
            assertEquals(BUSY, assertThrows(TaskException.class, () -> second.start(request(workspace))).code());
            assertEquals(2, resources.inFlight());

            first.close();
            assertEquals(CANCELLED, first.await(workspace, closing).reason());
            assertEquals(1, resources.inFlight());
            assertEquals(VERIFYING, second.status(workspace, retained).state());
            UUID replacement = second.start(request(workspace));
            assertEquals(BUSY, assertThrows(TaskException.class, () -> second.start(request(workspace))).code());
            gate.resume.countDown();
            assertEquals(SUCCEEDED, second.await(workspace, retained).state());
            assertEquals(SUCCEEDED, second.await(workspace, replacement).state());
            assertEquals(0, resources.inFlight());
        }
    }

    @Test
    void rejectsAFifthTaskFromAnotherWorkspaceWhileFourAreVerifying() throws Exception {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        UUID c = UUID.randomUUID();
        VerificationGate gate = new VerificationGate(4);
        ControlledSource source = new ControlledSource();
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults());
             TaskCoordinator first = new TaskCoordinator(gate, resources);
             TaskCoordinator second = new TaskCoordinator(gate, resources);
             TaskCoordinator third = new TaskCoordinator(source, resources)) {
            source.plan = new Plan(1, List.of());
            UUID failed = third.start(request(c));
            assertEquals(NO_USABLE_INPUT, third.await(c, failed).reason());
            source.plan = new Plan(1, List.of(source.item));

            UUID a1 = first.start(request(a));
            UUID a2 = first.start(request(a));
            UUID b1 = second.start(request(b));
            UUID b2 = second.start(request(b));
            assertTrue(gate.entered.await(WAIT_SECONDS, TimeUnit.SECONDS));
            assertEquals(4, resources.inFlight());
            assertEquals(BUSY, assertThrows(TaskException.class, () -> third.start(request(c))).code());
            assertEquals(BUSY, assertThrows(TaskException.class, () -> third.retry(c, failed)).code());
            assertEquals(4, resources.inFlight());
            gate.resume.countDown();
            assertEquals(SUCCEEDED, first.await(a, a1).state());
            assertEquals(SUCCEEDED, first.await(a, a2).state());
            assertEquals(SUCCEEDED, second.await(b, b1).state());
            assertEquals(SUCCEEDED, second.await(b, b2).state());
            assertEquals(0, resources.inFlight());
            TaskReceipt retried = third.await(c, third.retry(c, failed));
            assertEquals(SUCCEEDED, retried.state());
            assertEquals(failed, retried.parentRunId());
        }
    }

    @Test
    void admitsExactlyOneOfTwoCoordinatorsCompetingForTheLastHostSlot() throws Exception {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        UUID c = UUID.randomUUID();
        UUID d = UUID.randomUUID();
        VerificationGate gate = new VerificationGate(4);
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults());
             TaskCoordinator first = new TaskCoordinator(gate, resources);
             TaskCoordinator second = new TaskCoordinator(gate, resources);
             ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            UUID a1 = first.start(request(a));
            UUID a2 = first.start(request(a));
            UUID b1 = second.start(request(b));
            assertEquals(3, resources.inFlight());

            CyclicBarrier ready = new CyclicBarrier(2);
            Future<UUID> left = callers.submit(() -> compete(ready, first, request(c)));
            Future<UUID> right = callers.submit(() -> compete(ready, second, request(d)));
            UUID c1 = left.get(WAIT_SECONDS, TimeUnit.SECONDS);
            UUID d1 = right.get(WAIT_SECONDS, TimeUnit.SECONDS);
            assertNotEquals(c1 == null, d1 == null, "两个入口应恰好受理一项");
            assertTrue(gate.entered.await(WAIT_SECONDS, TimeUnit.SECONDS));
            assertEquals(4, resources.inFlight());

            // 腾出两项宿主额度，竞争失败的工作区应仍能用满自己的两项额度
            first.cancel(a, a1);
            first.cancel(a, a2);
            assertEquals(CANCELLED, first.await(a, a1).reason());
            assertEquals(CANCELLED, first.await(a, a2).reason());
            UUID rejected = c1 == null ? c : d;
            UUID replacement1 = first.start(request(rejected));
            UUID replacement2 = second.start(request(rejected));
            assertEquals(4, resources.inFlight());
            gate.resume.countDown();
            assertEquals(SUCCEEDED, first.await(rejected, replacement1).state());
            assertEquals(SUCCEEDED, second.await(rejected, replacement2).state());
            assertEquals(SUCCEEDED, second.await(b, b1).state());
            TaskReceipt winner = c1 != null ? first.await(c, c1) : second.await(d, d1);
            assertEquals(SUCCEEDED, winner.state());
            assertEquals(0, resources.inFlight());
        }
    }

    private UUID compete(CyclicBarrier ready, TaskCoordinator tasks, AnalysisRequest request) throws Exception {
        ready.await(WAIT_SECONDS, TimeUnit.SECONDS);
        try {
            return tasks.start(request);
        } catch (TaskException rejected) {
            assertEquals(BUSY, rejected.code());
            return null;
        }
    }

    @Test
    void holdsOffDiscoveryInAnotherCoordinatorDuringProcessing() throws Exception {
        CountDownLatch processing = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        ControlledSource active = new ControlledSource() {

            @Override
            public Contribution process(Attempt attempt, Item file) throws Exception {
                processing.countDown();
                if (!resume.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                    throw new TimeoutException();
                }
                return super.process(attempt, file);
            }
        };
        AtomicInteger discoveries = new AtomicInteger();
        ControlledSource queued = new ControlledSource() {

            @Override
            public Plan discover(Attempt attempt) throws Exception {
                discoveries.incrementAndGet();
                return super.discover(attempt);
            }
        };
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults());
             TaskCoordinator first = new TaskCoordinator(active, resources);
             TaskCoordinator second = new TaskCoordinator(queued, resources)) {
            UUID running = first.start(request(a));
            assertTrue(processing.await(WAIT_SECONDS, TimeUnit.SECONDS));
            TaskBudget budget = TaskBudget.defaults().with(TASK_MILLIS, QUEUE_BUDGET_MILLIS);
            UUID waiting = second.start(new AnalysisRequest(b, UUID.randomUUID(), budget));
            assertEquals(TIMEOUT, second.await(b, waiting).reason());
            assertEquals(0, discoveries.get());
            assertEquals(1, resources.inFlight());
            resume.countDown();
            assertEquals(SUCCEEDED, first.await(a, running).state());
            assertEquals(SUCCEEDED, second.await(b, second.start(request(b))).state());
            assertEquals(1, discoveries.get());
        }
    }

    @ParameterizedTest
    @EnumSource(value = ResourceLimit.class, names = {"MEMORY_BYTES", "TEMP_BYTES"})
    void sharesReservedBytesAcrossCoordinatorsUntilVerificationEnds(ResourceLimit limit) throws Exception {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        VerificationGate gate = new VerificationGate(1);
        long memory = limit == MEMORY_BYTES ? HOST_MEMORY_BYTES - 1 : 0;
        long temp = limit == TEMP_BYTES ? HOST_TEMP_BYTES - 1 : 0;
        gate.plan = new Plan(1, List.of(new Item(UUID.randomUUID(), gate.module, InputKind.JAVA, 1, 1, memory, temp)));
        ControlledSource source = new ControlledSource();
        source.plan = new Plan(1, List.of(source.file(1)));
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults());
             TaskCoordinator first = new TaskCoordinator(gate, resources);
             TaskCoordinator second = new TaskCoordinator(source, resources)) {
            UUID held = first.start(request(a));
            assertTrue(gate.entered.await(WAIT_SECONDS, TimeUnit.SECONDS));
            assertEquals(SUCCEEDED, second.await(b, second.start(request(b))).state());
            source.plan = new Plan(1, List.of(source.file(2)));
            TaskReceipt blocked = second.await(b, second.start(request(b)));
            assertEquals(RESOURCE_LIMIT, blocked.reason());
            assertEquals(0, blocked.progress().inputBytes());
            gate.resume.countDown();
            assertEquals(SUCCEEDED, first.await(a, held).state());
            assertEquals(SUCCEEDED, second.await(b, second.retry(b, blocked.runId())).state());
        }
    }

    private static final class VerificationGate extends ControlledSource {

        final CountDownLatch entered;
        final CountDownLatch resume = new CountDownLatch(1);

        VerificationGate(int expected) {
            entered = new CountDownLatch(expected);
        }

        @Override
        public UUID verify(Attempt attempt, List<UUID> files) throws Exception {
            entered.countDown();
            if (!resume.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                throw new TimeoutException();
            }
            return super.verify(attempt, files);
        }
    }
}
