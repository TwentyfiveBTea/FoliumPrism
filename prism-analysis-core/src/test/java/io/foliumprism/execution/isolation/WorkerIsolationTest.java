package io.foliumprism.execution.isolation;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.enums.ResourceLimit;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.application.task.exception.TaskException;
import io.foliumprism.execution.ExecutionResources;
import io.foliumprism.execution.capability.AnalysisPlan;
import io.foliumprism.execution.exception.WorkerException;
import io.foliumprism.execution.platform.macos.MacOsWorker;
import io.foliumprism.execution.policy.ExecutionPolicy;
import io.foliumprism.execution.protocol.WorkerProtocol;
import io.foliumprism.execution.protocol.WorkerProtocol.Module;
import io.foliumprism.workspace.exception.WorkspaceException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static io.foliumprism.api.task.enums.TaskCode.DENIED;
import static io.foliumprism.api.task.enums.TaskCode.RESOURCE_LIMIT;
import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.ISOLATION_UNAVAILABLE;
import static org.junit.jupiter.api.Assertions.*;

class WorkerIsolationTest {

    private WorkerRuntime runtime(String version) {
        return new WorkerRuntime("Mac OS X", version, "aarch64", Runtime.Version.parse("21.0.11+1"),
                WorkerProtocol.PRISM_LINK_VERSION, MacOsWorker.POLICY);
    }

    @Test
    void requiresAuthorityBeforeReadingTheHostPinAndRejectsMalformedPins() {
        AtomicInteger reads = new AtomicInteger();
        WorkerIsolation gate = new WorkerIsolation(() -> runtime("26.4"), () -> {
            reads.incrementAndGet();
            return "bad";
        }, (hash, resources, budget, module, check, limit, log, reserve) -> fail());
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults())) {
            assertEquals(DENIED, assertThrows(TaskException.class,
                    () -> gate.open(resources, TaskBudget.defaults(), () -> { throw new TaskException(DENIED); })).code());
            assertEquals(0, reads.get());
            assertFalse(gate.hasCandidate());
            assertEquals(ISOLATION_UNAVAILABLE, assertThrows(WorkspaceException.class,
                    () -> gate.open(resources, TaskBudget.defaults(), () -> {})).reason());
        }
    }

    @Test
    void allowsPatchUpdatesOnlyBetweenRequests() throws Exception {
        AtomicReference<WorkerRuntime> current = new AtomicReference<>(runtime("26.4"));
        AtomicInteger launches = new AtomicInteger();
        WorkerIsolation gate = new WorkerIsolation(current::get, () -> "1".repeat(40),
                (hash, host, budget, module, check, limit, log, reserve) -> {
                    if (launches.incrementAndGet() == 1) {
                        current.set(runtime("26.4.1"));
                    }
                    return new WorkerProtocol.Delivery(0, Map.of());
                });
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults())) {
            assertEquals(ISOLATION_UNAVAILABLE, assertThrows(WorkspaceException.class,
                    () -> gate.open(resources, TaskBudget.defaults(), () -> {})).reason());
            WorkerIsolation.Session session = gate.open(resources, TaskBudget.defaults(), () -> {});
            current.set(runtime("26.4.2"));
            assertEquals(TaskCode.UNSUPPORTED, assertThrows(TaskException.class, session::check).code());
            current.set(runtime("26.4.1"));
            assertEquals(TaskCode.UNSUPPORTED, assertThrows(TaskException.class, session::check).code());
            gate.open(resources, TaskBudget.defaults(), () -> {});
            assertEquals(3, launches.get());
        }
    }

    @Test
    void previousMacOsPolicyCannotAuthorizeTheRevisedWorker() {
        WorkerIsolation gate = new WorkerIsolation(
                () -> new WorkerRuntime("Mac OS X", "26.3", "aarch64", Runtime.version(), 1, "macos-app-sandbox-v2"),
                () -> fail("不匹配的环境不得打开发行物"), (hash, host, budget, module, check, limit, log, reserve) -> fail());
        assertFalse(gate.hasCandidate());
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults())) {
            assertEquals(ISOLATION_UNAVAILABLE, assertThrows(WorkspaceException.class,
                    () -> gate.open(resources, TaskBudget.defaults(), () -> {})).reason());
        }
    }

    @Test
    void missingDigestOrRejectedProbeCannotIssueASession() {
        AtomicInteger launches = new AtomicInteger();
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults())) {
            assertEquals(ISOLATION_UNAVAILABLE, assertThrows(WorkspaceException.class,
                    () -> WorkerIsolation.installed().open(resources, TaskBudget.defaults(), () -> {})).reason());
            WorkerIsolation failed = IsolationFixture.create((module, check) -> {
                launches.incrementAndGet();
                throw new IOException("synthetic_secret");
            });
            WorkspaceException error = assertThrows(WorkspaceException.class,
                    () -> failed.open(resources, TaskBudget.defaults(), () -> {}));
            assertEquals(ISOLATION_UNAVAILABLE, error.reason());
            assertNull(error.getCause());
            assertFalse(error.toString().contains("synthetic_secret"));
            assertEquals(1, launches.get());
            assertEquals(DENIED, assertThrows(TaskException.class,
                    () -> failed.open(resources, TaskBudget.defaults(), () -> {
                        throw new TaskException(DENIED);
                    })).code());
            assertEquals(1, launches.get());
        }
    }

    @ParameterizedTest
    @EnumSource(value = TaskCode.class, names = {"UNSUPPORTED", "RESOURCE_LIMIT", "CLEANUP_TIMEOUT"})
    void aFailedWorkerInvalidatesTheSessionUntilANewPreflight(TaskCode code) throws Exception {
        AtomicInteger launches = new AtomicInteger();
        AtomicReference<Module> sample = new AtomicReference<>();
        WorkerIsolation gate = IsolationFixture.create((module, check) -> {
            sample.set(module);
            if (launches.incrementAndGet() == 2) {
                throw new WorkerException(code);
            }
        });
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults())) {
            WorkerIsolation.Session session = gate.open(resources, TaskBudget.defaults(), () -> {});
            assertEquals(code, assertThrows(TaskException.class, () -> session.transfer(sample.get(), () -> {})).code());
            assertEquals(code, assertThrows(TaskException.class, session::check).code());
            assertEquals(code, assertThrows(TaskException.class, () -> session.transfer(sample.get(), () -> {})).code());
            assertEquals(2, launches.get());
            gate.open(resources, TaskBudget.defaults(), () -> {});
            assertEquals(3, launches.get());
        }
    }

    @Test
    void logAllowanceIsSharedByPreflightAndSubsequentModules() throws Exception {
        List<Long> limits = new ArrayList<>();
        AtomicReference<Module> sample = new AtomicReference<>();
        WorkerIsolation gate = IsolationFixture.withRunner(() -> "one",
                (hash, resources, budget, module, check, limit, log, reserve) -> {
                    sample.set(module);
                    limits.add(log);
                    return new WorkerProtocol.Delivery(1, Map.of());
                });
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults())) {
            TaskBudget tiny = TaskBudget.defaults().with(ResourceLimit.LOG_BYTES, 2);
            WorkerIsolation.Session session = gate.open(resources, tiny, () -> {});
            session.transfer(sample.get(), () -> {});
            assertEquals(2, session.logBytes());
            assertEquals(RESOURCE_LIMIT, assertThrows(TaskException.class,
                    () -> session.transfer(sample.get(), () -> {})).code());
            assertEquals(List.of(2L, 1L, 0L), limits);
        }
    }

    @Test
    void changingThePlanOrDowngradingAfterPreflightStopsTheSessionBeforeAnotherLaunch() throws Exception {
        List<Module> launched = new ArrayList<>();
        WorkerIsolation gate = IsolationFixture.create((module, check) -> launched.add(module));
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults())) {
            for (boolean legacy : List.of(true, false)) {
                WorkerIsolation.Session session = gate.open(resources, TaskBudget.defaults(), () -> {});
                Module probe = launched.getLast();
                int before = launched.size();
                Module changed = legacy ? new Module(probe.task(), probe.moduleId(), probe.slots())
                        : Module.prismLink(probe.task(), probe.moduleId(), probe.slots(), AnalysisPlan.forTask(true));
                assertEquals(TaskCode.PROTOCOL_ERROR,
                        assertThrows(TaskException.class, () -> session.transfer(changed, () -> {})).code());
                assertEquals(TaskCode.PROTOCOL_ERROR, assertThrows(TaskException.class, session::check).code());
                assertEquals(before, launched.size());
            }
        }
    }

    @Test
    void probeFitsEvenTheSmallestUserInputAllowance() throws Exception {
        TaskBudget tiny = TaskBudget.defaults().with(ResourceLimit.JAVA_BYTES, 1).with(ResourceLimit.INPUT_BYTES, 1);
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults())) {
            WorkerIsolation gate = IsolationFixture.create((module, check) ->
                    assertEquals(1, module.slots().getFirst().content().remaining()));
            gate.open(resources, tiny, () -> {});
        }
    }
}
