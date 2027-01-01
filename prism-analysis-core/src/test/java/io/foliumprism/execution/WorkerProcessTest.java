package io.foliumprism.execution;

import io.foliumprism.execution.exception.WorkerException;
import io.foliumprism.execution.policy.ExecutionPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static io.foliumprism.api.task.enums.ResourceLimit.MEMORY_BYTES;
import static io.foliumprism.api.task.enums.ResourceLimit.TEMP_BYTES;
import static io.foliumprism.api.task.enums.TaskCode.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class WorkerProcessTest {

    private static final long TIMEOUT = TimeUnit.SECONDS.toNanos(6);
    private static final long GRACE = TimeUnit.SECONDS.toNanos(2);
    private final AtomicReference<Process> current = new AtomicReference<>();

    private Process child(String mode) throws IOException {
        ProcessBuilder builder = new ProcessBuilder(ProbeProcess.javaExecutable().toString(), "-Xmx32m",
                "-XX:-UsePerfData", "-cp", Path.of("target/test-classes").toAbsolutePath().toString(),
                Fixture.class.getName(), mode);
        builder.environment().clear();
        Process process = builder.start();
        current.set(process);
        return process;
    }

    @Test
    void requiresSuccessfulExitAndKeepsStderrOutOfTheResponse() throws Exception {
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults())) {
            WorkerException failure = assertThrows(WorkerException.class, () -> WorkerProcess.run(resources,
                    () -> child("crash"), (from, to) -> assertEquals(1, from.read()), () -> {}, TIMEOUT, GRACE));
            assertEquals(WORKER_FAILED, failure.code());
            assertFalse(current.get().isAlive());
            WorkerProcess.run(resources, () -> child("ok"), (from, to) -> {
                assertEquals(1, from.read());
                assertEquals(-1, from.read());
            }, () -> {}, TIMEOUT, GRACE);
            assertFalse(current.get().isAlive());
        }
    }

    @Test
    void neverPassesLauncherOrProtocolDetailsToTheCaller() {
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults())) {
            WorkerException start = assertThrows(WorkerException.class, () -> WorkerProcess.run(resources, () -> {
                throw new IOException("SYNTHETIC_PRIVATE");
            }, (from, to) -> fail(), () -> {}, TIMEOUT, GRACE));
            assertEquals(UNSUPPORTED, start.code());
            assertNull(start.getCause());
            WorkerException protocol = assertThrows(WorkerException.class, () -> WorkerProcess.run(resources,
                    () -> child("block"), (from, to) -> {
                        throw new IOException("SYNTHETIC_PRIVATE");
                    }, () -> {}, TIMEOUT, GRACE));
            assertEquals(PROTOCOL_ERROR, protocol.code());
            assertNull(protocol.getCause());
            assertFalse(protocol.getMessage().contains("SYNTHETIC_PRIVATE"));
            assertFalse(current.get().isAlive());
        }
    }

    @Test
    void preservesControlledProtocolBudgetFailure() {
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults())) {
            WorkerException failure = assertThrows(WorkerException.class, () -> WorkerProcess.run(resources,
                    () -> child("block"), (from, to) -> {
                        throw new WorkerException(RESOURCE_LIMIT);
                    }, () -> {}, TIMEOUT, GRACE));
            assertEquals(RESOURCE_LIMIT, failure.code());
            assertFalse(current.get().isAlive());
        }
    }

    @Test
    void anAbortedCommunicationThreadCannotReportSuccess() {
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults())) {
            WorkerException failure = assertThrows(WorkerException.class, () -> WorkerProcess.run(resources,
                    () -> child("ok"), (from, to) -> {
                        from.read();
                        throw new AssertionError("SYNTHETIC_PRIVATE");
                    }, () -> {}, TIMEOUT, GRACE));
            assertEquals(WORKER_FAILED, failure.code());
            assertNull(failure.getCause());
        }
    }

    @Test
    void stopsFloodingStderrEvenWhenProtocolIsBlocked() {
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults())) {
            WorkerException failure = assertThrows(WorkerException.class, () -> WorkerProcess.run(resources,
                    () -> child("flood"), (from, to) -> from.read(), () -> {}, TIMEOUT, GRACE));
            assertEquals(RESOURCE_LIMIT, failure.code());
            assertFalse(current.get().isAlive());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {15, 16, 17})
    void countsStderrAcrossReadsWithoutForwarding(int bytes) throws Exception {
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults())) {
            if (bytes <= 16) {
                long consumed = WorkerProcess.run(resources, () -> child("log" + bytes), (from, to) -> {
                    assertEquals(1, from.read());
                    assertEquals(-1, from.read());
                }, () -> {}, TIMEOUT, GRACE, 16);
                assertEquals(bytes, consumed);
            } else {
                WorkerException failure = assertThrows(WorkerException.class, () -> WorkerProcess.run(resources,
                        () -> child("log" + bytes), (from, to) -> from.read(), () -> {}, TIMEOUT, GRACE, 16));
                assertEquals(RESOURCE_LIMIT, failure.code());
            }
            assertFalse(current.get().isAlive());
        }
    }

    @Test
    void rechecksAfterLaunchBeforeSendingInput() {
        IllegalStateException denied = new IllegalStateException();
        AtomicBoolean sent = new AtomicBoolean();
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults())) {
            assertSame(denied, assertThrows(IllegalStateException.class, () -> WorkerProcess.run(resources,
                    () -> child("block"), (from, to) -> sent.set(true), () -> {
                        if (current.get() != null) {
                            throw denied;
                        }
                    }, TIMEOUT, GRACE)));
            assertFalse(sent.get());
            assertFalse(current.get().isAlive());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"read", "write", "wait"})
    void timeoutClosesPipesAndKillsTheChild(String mode) {
        AtomicReference<Thread> communication = new AtomicReference<>();
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults())) {
            WorkerException failure = assertThrows(WorkerException.class, () -> WorkerProcess.run(resources,
                    () -> child("block"), (from, to) -> {
                        communication.set(Thread.currentThread());
                        switch (mode) {
                            case "read" -> from.read();
                            case "write" -> to.write(new byte[2 * 1024 * 1024]);
                            default -> { }
                        }
                    }, () -> {}, TimeUnit.MILLISECONDS.toNanos(500), GRACE));
            assertEquals(MODULE_TIMEOUT, failure.code());
            assertFalse(current.get().isAlive());
            assertFalse(communication.get().isAlive());
        }
    }

    @Test
    void interruptionReclaimsABlockedChannelBeforeReusingThePermit() throws Exception {
        CountDownLatch blocked = new CountDownLatch(1);
        AtomicReference<Thread> channel = new AtomicReference<>();
        ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults());
        try (resources) {
            FutureTask<Void> work = new FutureTask<>(() -> {
                WorkerProcess.run(resources, () -> child("block"), (input, output) -> {
                    channel.set(Thread.currentThread());
                    blocked.countDown();
                    input.read();
                }, () -> {}, TIMEOUT, GRACE);
                return null;
            });
            Thread owner = Thread.ofVirtual().start(work);
            assertTrue(blocked.await(4, TimeUnit.SECONDS));
            owner.interrupt();
            ExecutionException failure = assertThrows(ExecutionException.class, () -> work.get(3, TimeUnit.SECONDS));
            assertInstanceOf(InterruptedException.class, failure.getCause());
            assertFalse(channel.get().isAlive());
            assertFalse(current.get().isAlive());
            WorkerProcess.run(resources, () -> child("ok"), (input, output) -> assertEquals(1, input.read()),
                    () -> {}, TIMEOUT, GRACE);
        }
        assertTrue(resources.isTerminated());
    }

    @Test
    void shutdownCancelsActiveWorkerAndPreventsOverlapWhileWaiting() throws Exception {
        ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults());
        CountDownLatch running = new CountDownLatch(1);
        FutureTask<Void> active = new FutureTask<>(() -> {
            WorkerProcess.run(resources, () -> child("block"), (from, to) -> {
                running.countDown();
                from.read();
            }, () -> {}, TIMEOUT, GRACE);
            return null;
        });
        Thread.ofVirtual().start(active);
        try (resources) {
            assertTrue(running.await(4, TimeUnit.SECONDS));
            assertBusy(resources);
        }
        ExecutionException failure = assertThrows(ExecutionException.class, () -> active.get(2, TimeUnit.SECONDS));
        assertEquals(CANCELLED, assertInstanceOf(WorkerException.class, failure.getCause()).code());
        assertFalse(current.get().isAlive());
        assertTrue(resources.isTerminated());
    }

    private void assertBusy(ExecutionResources resources) {
        AtomicBoolean launched = new AtomicBoolean();
        WorkerException timeout = assertThrows(WorkerException.class, () -> WorkerProcess.run(resources, () -> {
            launched.set(true);
            return child("ok");
        }, (from, to) -> {}, () -> {}, TimeUnit.MILLISECONDS.toNanos(65), GRACE));
        assertEquals(MODULE_TIMEOUT, timeout.code());
        assertFalse(launched.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void holdsPreflightReservationForLateLaunchOrCommunication(boolean lateLaunch) throws Exception {
        CompletableFuture<Void> release = new CompletableFuture<>();
        CountDownLatch entered = new CountDownLatch(1);
        AtomicReference<Thread> communication = new AtomicReference<>();
        AtomicBoolean dispatched = new AtomicBoolean();
        AtomicBoolean interrupted = new AtomicBoolean();
        UUID workspace = UUID.randomUUID();
        Runnable delayed = () -> {
            communication.set(Thread.currentThread());
            entered.countDown();
            release.join();
        };
        try (ExecutionResources resources = new ExecutionResources(new ExecutionPolicy(1, 1, 1, 1_000))) {
            FutureTask<Void> active = new FutureTask<>(() -> {
                try (ExecutionResources.Reservation reservation = resources.reserveAdmission(workspace)) {
                    assertNotNull(reservation);
                    WorkerProcess.run(resources, () -> {
                        if (lateLaunch) {
                            delayed.run();
                        }
                        return child("block");
                    }, (from, to) -> {
                        dispatched.set(true);
                        delayed.run();
                    }, () -> {}, TIMEOUT, TimeUnit.MILLISECONDS.toNanos(100));
                } finally {
                    interrupted.set(Thread.currentThread().isInterrupted());
                }
                return null;
            });
            Thread owner = Thread.ofVirtual().start(active);
            try {
                assertTrue(entered.await(4, TimeUnit.SECONDS));
                owner.interrupt();
                ExecutionException failed = assertThrows(ExecutionException.class,
                        () -> active.get(3, TimeUnit.SECONDS));
                assertEquals(CLEANUP_TIMEOUT, assertInstanceOf(WorkerException.class, failed.getCause()).code());
                assertTrue(interrupted.get());
                assertBusy(resources);
                assertEquals(1, resources.inFlight());
                assertNull(resources.reserveAdmission(workspace));
            } finally {
                release.complete(null);
            }
            assertTrue(communication.get().join(Duration.ofSeconds(2)));
            WorkerProcess.run(resources, () -> child("ok"), (from, to) -> from.read(), () -> {}, TIMEOUT, GRACE);
            assertEquals(!lateLaunch, dispatched.get());
            assertEquals(0, resources.inFlight());
        }
    }

    @Test
    void onlyTheCurrentChannelCanReserveRetainedFieldsUntilTheTaskExits() throws Exception {
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults())) {
            AtomicReference<ExecutionResources.Lease> lease = new AtomicReference<>();
            UUID id = UUID.randomUUID();
            FutureTask<Void> work = new FutureTask<>(() -> {
                assertFalse(lease.get().reserve(1, 0));
                WorkerProcess.run(resources, () -> child("ok"), (from, to) -> {
                    from.readAllBytes();
                    assertTrue(lease.get().reserve(1024, 0));
                    assertFalse(lease.get().reserve(0, 1));
                    assertFalse(lease.get().reserve(MEMORY_BYTES.maximum(), 0));
                }, () -> {}, TIMEOUT, GRACE);
                assertFalse(reserveMax(lease.get()));
                return null;
            });
            lease.set(resources.tryAdmit(UUID.randomUUID(), id, work, () -> {}, () -> {}));
            lease.get().start();
            work.get(5, TimeUnit.SECONDS);
            resources.awaitExit(id);
            assertTrue(canReserveMax(resources));
        }
    }

    @Test
    void keepsLeaseAndBytesWhileCommunicationOutlivesTheProcessAndItsOwner() throws Exception {
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults())) {
            CompletableFuture<Void> release = new CompletableFuture<>();
            CountDownLatch entered = new CountDownLatch(1);
            AtomicReference<Thread> communication = new AtomicReference<>();
            AtomicReference<ExecutionResources.Lease> lease = new AtomicReference<>();
            UUID id = UUID.randomUUID();
            FutureTask<Void> work = new FutureTask<>(() -> {
                assertTrue(reserveMax(lease.get()));
                WorkerProcess.run(resources, () -> child("ok"), (from, to) -> {
                    from.readAllBytes();
                    communication.set(Thread.currentThread());
                    entered.countDown();
                    release.join();
                }, () -> {}, TIMEOUT, TimeUnit.MILLISECONDS.toNanos(100));
                return null;
            });
            lease.set(resources.tryAdmit(UUID.randomUUID(), id, work, () -> {}, () -> {}));
            lease.get().start();
            try {
                assertTrue(entered.await(4, TimeUnit.SECONDS));
                assertTrue(current.get().waitFor(1, TimeUnit.SECONDS));
                lease.get().interrupt();
                ExecutionException failure = assertThrows(ExecutionException.class, () -> work.get(3, TimeUnit.SECONDS));
                assertEquals(CLEANUP_TIMEOUT, assertInstanceOf(WorkerException.class, failure.getCause()).code());
                resources.awaitExit(id);
                assertTrue(resources.isActive(id));
                assertFalse(canReserveMax(resources));
            } finally {
                release.complete(null);
            }
            assertTrue(communication.get().join(Duration.ofSeconds(2)));
            assertFalse(resources.isActive(id));
            assertTrue(canReserveMax(resources));
        }
    }

    private static boolean reserveMax(ExecutionResources.Lease lease) throws InterruptedException {
        assertTrue(lease.acquireProcessing(TIMEOUT));
        try {
            return lease.reserve(MEMORY_BYTES.maximum(), TEMP_BYTES.maximum());
        } finally {
            lease.releaseProcessing();
        }
    }

    private static boolean canReserveMax(ExecutionResources resources) throws Exception {
        AtomicReference<ExecutionResources.Lease> lease = new AtomicReference<>();
        FutureTask<Boolean> check = new FutureTask<>(() -> reserveMax(lease.get()));
        UUID id = UUID.randomUUID();
        lease.set(resources.tryAdmit(UUID.randomUUID(), id, check, () -> {}, () -> {}));
        lease.get().start();
        boolean result = check.get(2, TimeUnit.SECONDS);
        resources.awaitExit(id);
        return result;
    }

    @Test
    void abortsAProcessWithLiveDescendants() {
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults())) {
            WorkerException failure = assertThrows(WorkerException.class, () -> WorkerProcess.run(resources,
                    () -> child("fork"), (from, to) -> from.read(), () -> {}, TIMEOUT, GRACE));
            assertEquals(UNSUPPORTED, failure.code());
            assertFalse(current.get().isAlive());
        }
    }

    static final class Fixture {

        public static void main(String[] args) throws Exception {
            String mode = args[0];
            if (mode.equals("fork")) {
                new ProcessBuilder(System.getProperty("java.home") + "/bin/java", "-Xmx32m",
                        "-XX:-UsePerfData", "-cp", System.getProperty("java.class.path"),
                        Fixture.class.getName(), "block").start().waitFor();
            }
            if (mode.equals("flood")) {
                System.err.write(new byte[1024 * 1024 + 1]);
                System.err.flush();
                Thread.sleep(10_000);
            }
            if (mode.equals("block")) {
                Thread.sleep(10_000);
            }
            if (mode.startsWith("log")) {
                System.err.print("SYNTHETIC_PRIVATE".substring(0, Integer.parseInt(mode.substring(3))));
            } else {
                System.err.print("SYNTHETIC_PRIVATE");
            }
            System.out.write(1);
            System.out.flush();
            if (mode.equals("crash")) {
                System.exit(1);
            }
        }
    }
}
