package io.foliumprism.execution;

import io.foliumprism.api.task.AnalysisRequest;
import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.TaskReceipt;
import io.foliumprism.application.task.ControlledSource;
import io.foliumprism.application.task.TaskCoordinator;
import io.foliumprism.application.task.exception.TaskException;
import io.foliumprism.execution.policy.ExecutionPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static io.foliumprism.api.task.enums.TaskCode.*;
import static io.foliumprism.api.task.enums.TaskState.SUCCEEDED;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class ExecutionResourcesTest {

    private final UUID workspace = UUID.randomUUID();
    private final AnalysisRequest request = new AnalysisRequest(workspace, UUID.randomUUID(), TaskBudget.defaults());

    @Test
    void reservesBeforeStartingThreadsAndConsumesOnlyOnce() {
        List<Thread> threads = new ArrayList<>();
        ThreadFactory factory = work -> {
            Thread thread = Thread.ofVirtual().unstarted(work);
            threads.add(thread);
            return thread;
        };
        ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1);
        ExecutionPolicy policy = new ExecutionPolicy(1, 1, 1, 1_000);
        ExecutionResources resources = new ExecutionResources(policy, factory, timer);
        long before = System.nanoTime();
        try (resources; ExecutionResources.Reservation pending = resources.reserveAdmission(workspace)) {
            assertNotNull(pending);
            assertTrue(pending.startedNanos() - before >= 0);
            assertTrue(System.nanoTime() - pending.startedNanos() >= 0);
            assertEquals(1, resources.inFlight());
            assertNull(resources.reserveAdmission(UUID.randomUUID()));
            assertNull(resources.tryAdmit(UUID.randomUUID(), UUID.randomUUID(), () -> {}, () -> {}, () -> {}));
            assertEquals(0, timer.getPoolSize());
            assertTrue(threads.isEmpty());
            ExecutionResources.Lease lease = resources.tryAdmit(workspace, UUID.randomUUID(),
                    () -> {}, () -> {}, () -> {}, pending);
            assertNotNull(lease);
            pending.close();
            assertEquals(1, resources.inFlight());
            assertEquals(1, threads.size());
            lease.rollback();
            assertEquals(0, resources.inFlight());
            assertThrows(IllegalStateException.class, () -> resources.tryAdmit(workspace, UUID.randomUUID(),
                    () -> {}, () -> {}, () -> {}, pending));
        }
        assertThrows(RejectedExecutionException.class, () -> resources.reserveAdmission(workspace));
    }

    @Test
    void checksFinalWorkspaceAtConversionAndRollsBackRejectedPreflight() {
        ExecutionPolicy policy = new ExecutionPolicy(2, 1, 1, 1_000);
        UUID registered = UUID.randomUUID();
        try (ExecutionResources resources = new ExecutionResources(policy);
             ExecutionResources other = new ExecutionResources(policy)) {
            try (ExecutionResources.Reservation requested = resources.reserveAdmission(workspace);
                 ExecutionResources.Reservation occupied = resources.reserveAdmission(registered)) {
                assertNotNull(requested);
                assertNotNull(occupied);
                assertNull(resources.tryAdmit(registered, UUID.randomUUID(), () -> {}, () -> {}, () -> {}, requested));
                assertThrows(IllegalStateException.class, () -> other.tryAdmit(workspace, UUID.randomUUID(),
                        () -> {}, () -> {}, () -> {}, requested));
                assertEquals(2, resources.inFlight());
            }
            assertEquals(0, resources.inFlight());
            try (ExecutionResources.Reservation requested = resources.reserveAdmission(workspace)) {
                assertNull(resources.reserveAdmission(workspace));
                ExecutionResources.Lease lease = resources.tryAdmit(registered, UUID.randomUUID(),
                        () -> {}, () -> {}, () -> {}, requested);
                assertNotNull(lease);
                assertNull(resources.reserveAdmission(registered));
                try (ExecutionResources.Reservation next = resources.reserveAdmission(workspace)) {
                    assertNotNull(next);
                    assertEquals(2, resources.inFlight());
                }
                lease.rollback();
            }
            assertEquals(0, resources.inFlight());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"create", "schedule", "start"})
    void admissionFailureRollsBackSlotAndAlarmBeforeRetry(String fault) throws Exception {
        AtomicBoolean first = new AtomicBoolean(true);
        ThreadFactory factory = work -> {
            if (first.getAndSet(false)) {
                if (fault.equals("create")) {
                    throw new IllegalStateException("SYNTHETIC_PRIVATE");
                }
                if (fault.equals("start")) {
                    return new Thread(work) {

                        @Override
                        public synchronized void start() {
                            throw new IllegalStateException("SYNTHETIC_PRIVATE");
                        }
                    };
                }
            }
            return Thread.ofVirtual().unstarted(work);
        };
        ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1) {

            private boolean reject = fault.equals("schedule");

            @Override
            public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
                if (reject) {
                    reject = false;
                    throw new RejectedExecutionException("SYNTHETIC_PRIVATE");
                }
                return super.schedule(command, delay, unit);
            }
        };
        ExecutionPolicy policy = new ExecutionPolicy(1, 1, 1, 1_000);
        try (ExecutionResources resources = new ExecutionResources(policy, factory, timer);
             TaskCoordinator tasks = new TaskCoordinator(new ControlledSource(), resources)) {
            TaskException failure = assertThrows(TaskException.class, () -> tasks.start(request));
            assertEquals(INTERNAL_ERROR, failure.code());
            assertFalse(failure.toString().contains("SYNTHETIC_PRIVATE"));
            assertTrue(timer.getQueue().isEmpty());
            assertEquals(0, resources.inFlight());
            assertTrue(tasks.lastSuccess(request).isEmpty());
            assertEquals(SUCCEEDED, tasks.await(workspace, tasks.start(request)).state());
        }
        assertTrue(timer.isTerminated());
    }

    @Test
    void repeatedAttemptsReleaseTimersThreadsAndReceiptsButKeepTheBase() throws Exception {
        List<Thread> created = new ArrayList<>();
        ThreadFactory factory = work -> {
            Thread thread = Thread.ofVirtual().unstarted(work);
            created.add(thread);
            return thread;
        };
        ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch hold = new CountDownLatch(1);
        ControlledSource source = new ControlledSource() {

            @Override
            public Plan discover(Attempt attempt) throws Exception {
                entered.countDown();
                hold.await();
                return super.discover(attempt);
            }
        };
        ExecutionPolicy policy = new ExecutionPolicy(2, 2, 1, 1_000);
        try (ExecutionResources resources = new ExecutionResources(policy, factory, timer);
             TaskCoordinator tasks = new TaskCoordinator(source, resources)) {
            UUID active = tasks.start(request);
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            for (int i = 0; i < 50; i++) {
                UUID waiting = tasks.start(request);
                assertEquals(BUSY, assertThrows(TaskException.class, () -> tasks.start(request)).code());
                tasks.cancel(workspace, waiting);
                assertEquals(CANCELLED, tasks.await(workspace, waiting).reason());
                tasks.releaseReceipt(workspace, waiting);
            }
            assertEquals(51, created.size());
            assertEquals(1, timer.getQueue().size());
            hold.countDown();
            TaskReceipt receipt = tasks.await(workspace, active);
            for (int i = 0; i < 50; i++) {
                UUID id = receipt.runId();
                tasks.releaseReceipt(workspace, id);
                assertEquals(NOT_FOUND, assertThrows(TaskException.class, () -> tasks.status(workspace, id)).code());
                assertEquals(receipt.committed(), tasks.lastSuccess(request).orElseThrow());
                receipt = tasks.await(workspace, tasks.start(request));
            }
            assertEquals(51, receipt.committed().generation());
            tasks.releaseReceipt(workspace, receipt.runId());
            assertEquals(0, resources.inFlight());
            assertTrue(timer.getQueue().isEmpty());
        }
        assertTrue(timer.isTerminated());
        assertTrue(created.stream().noneMatch(Thread::isAlive));
    }

    @Test
    void timerThreadCreationFailureLeavesNoQueuedAlarm() throws Exception {
        AtomicBoolean reject = new AtomicBoolean(true);
        ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1, work -> {
            if (reject.getAndSet(false)) {
                throw new IllegalStateException("SYNTHETIC_PRIVATE");
            }
            return Thread.ofPlatform().daemon().unstarted(work);
        });
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults(),
                Thread.ofVirtual().factory(), timer);
             TaskCoordinator tasks = new TaskCoordinator(new ControlledSource(), resources)) {
            assertEquals(INTERNAL_ERROR, assertThrows(TaskException.class, () -> tasks.start(request)).code());
            assertEquals(0, resources.inFlight());
            assertTrue(timer.getQueue().isEmpty());
            assertEquals(SUCCEEDED, tasks.await(workspace, tasks.start(request)).state());
        } finally {
            timer.shutdownNow();
        }
    }

    @Test
    void completionDoesNotFreeTheSlotBeforeTheThreadExits() throws Exception {
        CountDownLatch returning = new CountDownLatch(1);
        CountDownLatch exit = new CountDownLatch(1);
        List<Thread> workers = new ArrayList<>();
        ThreadFactory factory = work -> {
            Thread thread = Thread.ofVirtual().unstarted(() -> {
                work.run();
                returning.countDown();
                try {
                    exit.await();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            });
            workers.add(thread);
            return thread;
        };
        ExecutionPolicy policy = new ExecutionPolicy(1, 1, 1, 50);
        try (ExecutionResources resources = new ExecutionResources(policy, factory, new ScheduledThreadPoolExecutor(1));
             TaskCoordinator tasks = new TaskCoordinator(new ControlledSource(), resources)) {
            UUID id = tasks.start(request);
            try {
                assertTrue(returning.await(3, TimeUnit.SECONDS));
                assertEquals(SUCCEEDED, tasks.status(workspace, id).state());
                assertEquals(1, resources.inFlight());
                assertEquals(BUSY, assertThrows(TaskException.class, () -> tasks.start(request)).code());
                resources.close();
                assertFalse(resources.isTerminated());
            } finally {
                exit.countDown();
            }
            workers.getFirst().join();
            assertEquals(0, resources.inFlight());
            assertEquals(SUCCEEDED, tasks.await(workspace, id).state());
        }
    }

    @Test
    void delayedModuleAlarmCannotCancelVerification() throws Exception {
        CountDownLatch verifying = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        AtomicReference<Runnable> previous = new AtomicReference<>();
        ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1) {

            @Override
            public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
                if (unit.toSeconds(delay) <= 90) {
                    previous.compareAndSet(null, command);
                }
                return super.schedule(command, delay, unit);
            }
        };
        ControlledSource source = new ControlledSource() {

            @Override
            public UUID verify(Attempt attempt, List<UUID> files) throws Exception {
                verifying.countDown();
                resume.await();
                return super.verify(attempt, files);
            }
        };
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults(),
                Thread.ofVirtual().factory(), timer);
             TaskCoordinator tasks = new TaskCoordinator(source, resources)) {
            UUID id = tasks.start(request);
            assertTrue(verifying.await(3, TimeUnit.SECONDS));
            assertNotNull(previous.get());
            previous.get().run();
            resume.countDown();
            assertEquals(SUCCEEDED, tasks.await(workspace, id).state());
        } finally {
            resume.countDown();
        }
    }

    @Test
    void cancellationStillInterruptsWorkIfTheCleanupAlarmIsRejected() throws Exception {
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch hold = new CountDownLatch(1);
        ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1);
        ControlledSource source = new ControlledSource() {

            @Override
            public Plan discover(Attempt attempt) throws Exception {
                reading.countDown();
                hold.await();
                return super.discover(attempt);
            }
        };
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults(),
                Thread.ofVirtual().factory(), timer);
             TaskCoordinator tasks = new TaskCoordinator(source, resources)) {
            UUID id = tasks.start(request);
            assertTrue(reading.await(3, TimeUnit.SECONDS));
            timer.shutdown();
            tasks.cancel(workspace, id);
            assertEquals(INTERNAL_ERROR, tasks.await(workspace, id).reason());
            resources.close();
            assertTrue(resources.isTerminated());
        } finally {
            hold.countDown();
        }
    }
}
