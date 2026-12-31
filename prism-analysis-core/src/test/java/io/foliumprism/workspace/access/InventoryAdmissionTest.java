package io.foliumprism.workspace.access;

import io.foliumprism.api.task.AnalysisRequest;
import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.application.task.ControlledSource;
import io.foliumprism.application.task.TaskCoordinator;
import io.foliumprism.application.task.exception.TaskException;
import io.foliumprism.corpus.E01Corpus;
import io.foliumprism.execution.ExecutionResources;
import io.foliumprism.execution.policy.ExecutionPolicy;
import io.foliumprism.workspace.configuration.WorkspaceRequest;
import io.foliumprism.workspace.discovery.DiscoveryResult;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.policy.DiscoveryPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static io.foliumprism.api.task.enums.TaskState.FAILED;
import static io.foliumprism.api.task.enums.TaskState.SUCCEEDED;
import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class InventoryAdmissionTest extends WorkspaceDirectories {

    private final UUID workspace = UUID.randomUUID();
    private final AnalysisRequest task = new AnalysisRequest(workspace, UUID.randomUUID(), TaskBudget.defaults());

    private WorkspaceRequest direct() throws WorkspaceException {
        return WorkspaceRequest.create(directory, List.of(input), null, List.of());
    }

    private InventoryAdmission admitted(FileAccessProvider provider) {
        return new InventoryAdmission(WorkspaceDirectories::inventoryHost, provider);
    }

    @Test
    @EnabledIf("hasFileAccess")
    void inventoryNeverAdmitsInputOrGrantsSubsequentAnalysis() throws Exception {
        Path source = Files.createDirectories(input.resolve("src/main/java"));
        Files.writeString(source.resolve("SyntheticToken.java"), "class Example {}");
        WorkspaceRequest paths = WorkspaceRequest.create(directory, List.of(input), null, List.of());
        DiscoveryPolicy policy = new DiscoveryPolicy(Set.of(input), Set.of());
        WorkspaceRegistry registry = new WorkspaceRegistry(workspace, output);
        OutputPlan plan = OutputPlan.create(directory, directory, output, scratch, Path.of("result"));
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults());
             TaskCoordinator tasks = new TaskCoordinator(new ControlledSource(), resources)) {
            DiscoveryPlan scan = DiscoveryPlan.forScan(task, paths, policy, admitted(FileAccessProvider::current));
            UUID id = tasks.startDiscovery(scan);
            assertEquals(SUCCEEDED, tasks.await(workspace, id).state());
            DiscoveryResult result = tasks.discoveryResult(workspace, id).orElseThrow();
            assertEquals(1, result.files().size());
            assertFalse(result.files().toString().contains("SyntheticToken"));
            assertTrue(tasks.projectResult(workspace, id).isEmpty());
            assertEquals(DENIED, assertThrows(WorkspaceException.class, () -> tasks.startProject(scan, registry)).reason());
            assertEquals(DENIED, assertThrows(WorkspaceException.class, () -> tasks.startInput(scan, registry)).reason());
            DiscoveryPlan denied = DiscoveryPlan.forAnalysis(task, paths, policy.forInventory(), plan);
            assertEquals(DENIED, assertThrows(WorkspaceException.class,
                    () -> tasks.startInput(denied, registry)).reason());
            DiscoveryPlan analysis = DiscoveryPlan.forAnalysis(task, paths, policy, plan);
            assertEquals(DENIED, assertThrows(WorkspaceException.class,
                    () -> tasks.startDiscovery(analysis)).reason());
            assertEquals(ISOLATION_UNAVAILABLE, assertThrows(WorkspaceException.class,
                    () -> tasks.startInput(analysis, registry)).reason());
            assertEquals(0, resources.inFlight());
        }
    }

    @Test
    void installedHostAcceptsSupportedPatchReleasesWithoutRegistration() throws Exception {
        Path java = Files.createDirectories(input.resolve("src/main/java"));
        Files.writeString(java.resolve("Account.java"), "class Account {}");
        DiscoveryPolicy policy = new DiscoveryPolicy(Set.of(input), Set.of()).forInventory();
        DiscoveryPlan plan = DiscoveryPlan.forScan(task, direct(), policy);
        InventoryAdmission.Host host = InventoryAdmission.host();
        try (TaskCoordinator tasks = new TaskCoordinator(new ControlledSource())) {
            if ("Mac OS X".equals(host.os()) && host.version().startsWith("26.") && "aarch64".equals(host.arch())
                    && Runtime.version().feature() == 21 && Runtime.version().pre().isEmpty()) {
                UUID id = tasks.startDiscovery(plan);
                assertEquals(SUCCEEDED, tasks.await(workspace, id).state());
                assertEquals("src/main/java/Account.java",
                        tasks.discoveryResult(workspace, id).orElseThrow().files().getFirst().path());
                assertTrue(tasks.inputResult(workspace, id).isEmpty());
            } else {
                assertEquals(UNSUPPORTED, assertThrows(WorkspaceException.class,
                        () -> tasks.startDiscovery(plan)).reason());
            }
        }
    }

    @Test
    void checksGrantHostAndOperationBeforeOpeningAnAccessor() throws Exception {
        AtomicInteger opened = new AtomicInteger();
        FileAccessProvider observed = () -> {
            opened.incrementAndGet();
            return FileAccessProvider.current();
        };
        DiscoveryPolicy policy = new DiscoveryPolicy(Set.of(input), Set.of()).forInventory();
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults());
             TaskCoordinator tasks = new TaskCoordinator(new ControlledSource(), resources)) {
            for (InventoryAdmission gate : List.of(new InventoryAdmission(() -> null, observed),
                    new InventoryAdmission(this::different, observed))) {
                assertEquals(UNSUPPORTED, assertThrows(WorkspaceException.class,
                        () -> tasks.startDiscovery(DiscoveryPlan.forScan(task, direct(), policy, gate))).reason());
            }
            DiscoveryPlan scan = DiscoveryPlan.forScan(task, direct(), policy, admitted(observed));
            assertEquals(DENIED, assertThrows(WorkspaceException.class,
                    () -> tasks.startInput(scan, new WorkspaceRegistry(workspace, output))).reason());
            DiscoveryPolicy wrong = new DiscoveryPolicy(Set.of(output), Set.of());
            assertEquals(DENIED, assertThrows(WorkspaceException.class, () -> tasks.startDiscovery(
                    DiscoveryPlan.forScan(task, direct(), wrong, admitted(observed)))).reason());
            assertEquals(0, opened.get());
            assertEquals(0, resources.inFlight());
        }
    }

    @ParameterizedTest
    @CsvSource({
            "Mac OS X,27.0,aarch64,21,true",
            "Mac OS X,26.4,x86_64,21,true",
            "Mac OS X,26.4,aarch64,22,true",
            "Mac OS X,26.4,aarch64,21-ea,true",
            "Mac OS X,26.4,aarch64,21,false",
            "Windows 11,10.0,aarch64,21,true",
            "Linux,6.5,aarch64,21,true"
    })
    void refusesIncompatibleEnvironmentBeforeAnyProjectAccess(String os, String version, String arch,
                                                              String runtime, boolean nativeReady) throws Exception {
        InventoryAdmission.Host host = new InventoryAdmission.Host(os, version, arch, Runtime.Version.parse(runtime),
                nativeReady, inventoryHost().policy());
        InventoryAdmission gate = new InventoryAdmission(() -> host, () -> fail("不应打开目标访问器"));
        DiscoveryPolicy policy = new DiscoveryPolicy(Set.of(input), Set.of()).forInventory();
        try (TaskCoordinator tasks = new TaskCoordinator(new ControlledSource())) {
            assertEquals(UNSUPPORTED, assertThrows(WorkspaceException.class,
                    () -> tasks.startDiscovery(DiscoveryPlan.forScan(task, direct(), policy, gate))).reason());
        }
    }

    @Test
    void unavailableNativeProviderRejectsWithoutFallback() throws Exception {
        InventoryAdmission gate = admitted(() -> {
            throw new UnsatisfiedLinkError("synthetic_private");
        });
        DiscoveryPolicy policy = new DiscoveryPolicy(Set.of(input), Set.of()).forInventory();
        try (TaskCoordinator tasks = new TaskCoordinator(new ControlledSource())) {
            WorkspaceException failure = assertThrows(WorkspaceException.class,
                    () -> tasks.startDiscovery(DiscoveryPlan.forScan(task, direct(), policy, gate)));
            assertEquals(UNSUPPORTED, failure.reason());
            assertNull(failure.getCause());
        }
    }

    private InventoryAdmission.Host different() {
        InventoryAdmission.Host host = inventoryHost();
        return new InventoryAdmission.Host(host.os(), host.version(), host.arch(), host.runtime(), true, "changed");
    }

    @ParameterizedTest
    @ValueSource(strings = {"policy", "patch"})
    @EnabledIf("hasFileAccess")
    void environmentChangeStopsEnumerationAndDiscardsTheInventory(String change) throws Exception {
        InventoryAdmission.Host host = inventoryHost();
        InventoryAdmission.Host next = "policy".equals(change) ? different() : new InventoryAdmission.Host(
                host.os(), "26.9.43", host.arch(), host.runtime(), true, host.policy());
        AtomicReference<InventoryAdmission.Host> live = new AtomicReference<>(host);
        Files.createDirectories(input.resolve("src/main/java"));
        InventoryAdmission gate = new InventoryAdmission(live::get, () -> new ForwardingFileAccess() {

            @Override
            public void list(Lookup request, Identity directory, Visitor visitor) throws WorkspaceException {
                live.set(next);
                visitor.check();
                fail("宿主能力或策略变更后不得继续枚举");
            }
        });
        DiscoveryPolicy grants = new DiscoveryPolicy(Set.of(input), Set.of());
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults());
             TaskCoordinator tasks = new TaskCoordinator(new ControlledSource(), resources)) {
            UUID id = tasks.startDiscovery(DiscoveryPlan.forScan(task, direct(), grants, gate));
            assertEquals(FAILED, tasks.await(workspace, id).state());
            assertEquals(TaskCode.UNSUPPORTED, tasks.status(workspace, id).reason());
            assertTrue(tasks.discoveryResult(workspace, id).isEmpty());
            assertEquals(0, resources.inFlight());
        }
    }

    @Test
    @EnabledIf("hasFileAccess")
    void cannotReadProjectOrPrepareWritableLocationsEvenWithGitGrant() throws Exception {
        AtomicInteger reads = new AtomicInteger();
        Path descriptor = directory.resolve("workspace.yml");
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults())) {
            GuardedFileAccess files = admitted(() -> new ForwardingFileAccess() {

                @Override
                public ByteBuffer read(ReadRequest request) {
                    reads.incrementAndGet();
                    return ByteBuffer.allocate(0);
                }
            }).open(resources, () -> {}, descriptor);
            for (Path target : List.of(input.resolve("workspace.yml"), input.resolve(".git/HEAD"),
                    input.resolve("Example.java"), directory.resolve("another.yml"))) {
                assertEquals(DENIED, assertThrows(WorkspaceException.class, () -> files.read(
                        new SecureFileAccess.ReadRequest(target.getParent(), null, target.getFileName(), 20))).reason());
            }
            assertEquals(DENIED, assertThrows(WorkspaceException.class, () -> files.inspect(
                    new SecureFileAccess.DirectoryRequest(output, true))).reason());
            assertEquals(0, reads.get());
            DiscoveryPolicy grants = new DiscoveryPolicy(Set.of(input), Set.of(), descriptor, Set.of(input));
            assertTrue(grants.forInventory().gitMetadataRoots().isEmpty());
        }
    }

    @Test
    @EnabledIf("hasFileAccess")
    void rejectsNestedDescriptorBeforeReadingAndRechecksAuthorityBeforeMetadata() throws Exception {
        AtomicInteger opened = new AtomicInteger();
        InventoryAdmission gate = admitted(() -> new ForwardingFileAccess() {

            @Override
            public List<Identity> inspect(DirectoryRequest request) throws WorkspaceException {
                opened.incrementAndGet();
                return super.inspect(request);
            }
        });
        Path yaml = input.resolve("workspace.yml");
        WorkspaceRequest request = WorkspaceRequest.create(directory, List.of(), yaml, List.of());
        DiscoveryPolicy grants = new DiscoveryPolicy(Set.of(input), Set.of(), yaml);
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults());
             TaskCoordinator tasks = new TaskCoordinator(new ControlledSource(), resources)) {
            assertEquals(OVERLAPPING_ROOTS, assertThrows(WorkspaceException.class, () -> tasks.startDiscovery(
                    DiscoveryPlan.forScan(task, request, grants, gate))).reason());
            assertEquals(TaskCode.DENIED, assertThrows(TaskException.class, () ->
                    WorkspaceDiscovery.inventory(direct(), grants, task.budget(), resources, gate,
                            () -> { throw new TaskException(TaskCode.DENIED); })).code());
            assertEquals(0, opened.get());
            assertEquals(0, resources.inFlight());
        }
    }

    @Test
    @EnabledIf("hasFileAccess")
    void aliasOfGrantedRootCannotBeReadAsAnExternalDescriptor() throws Exception {
        Path descriptor = Files.writeString(directory.resolve("workspace.yaml"), "synthetic");
        AtomicInteger reads = new AtomicInteger();
        InventoryAdmission gate = admitted(() -> new ForwardingFileAccess() {

            @Override
            public List<Identity> inspect(DirectoryRequest request) throws WorkspaceException {
                // 模拟两个绝对路径指向同一个物理目录
                return super.inspect(new DirectoryRequest(directory, false));
            }

            @Override
            public ByteBuffer read(ReadRequest request) throws WorkspaceException {
                reads.incrementAndGet();
                return super.read(request);
            }
        });
        WorkspaceRequest request = WorkspaceRequest.create(directory, List.of(), descriptor, List.of());
        DiscoveryPolicy grants = new DiscoveryPolicy(Set.of(input), Set.of(), descriptor);
        try (TaskCoordinator tasks = new TaskCoordinator(new ControlledSource())) {
            WorkspaceException denied = assertThrows(WorkspaceException.class, () -> tasks.startDiscovery(
                    DiscoveryPlan.forScan(task, request, grants, gate)));
            assertEquals(0, reads.get());
            assertEquals(OVERLAPPING_ROOTS, denied.reason());
        }
    }

    @Test
    @EnabledIf("hasFileAccess")
    void replacingGrantedRootWhileReadingTheDescriptionCannotRebindTheScan() throws Exception {
        E01Corpus.prepare(input, "F01");
        Path root = input.resolve("fixture/Order Service");
        Path yaml = input.resolve("fixture/config/workspace.yaml");
        WorkspaceRequest request = WorkspaceRequest.create(directory, List.of(), yaml, List.of("orders"));
        DiscoveryPolicy grants = new DiscoveryPolicy(Set.of(root), Set.of(), yaml);
        InventoryAdmission gate = admitted(() -> new ForwardingFileAccess() {

            private boolean replaced;

            @Override
            public ByteBuffer read(ReadRequest request) throws WorkspaceException {
                ByteBuffer bytes = super.read(request);
                if (!replaced) {
                    replaced = true;
                    try {
                        Files.move(root, input.resolve("original"));
                        Files.createDirectory(root);
                    } catch (IOException failure) {
                        throw new AssertionError(failure);
                    }
                }
                return bytes;
            }
        });
        try (TaskCoordinator tasks = new TaskCoordinator(new ControlledSource())) {
            assertEquals(CHANGED, assertThrows(WorkspaceException.class,
                    () -> tasks.startDiscovery(DiscoveryPlan.forScan(task, request, grants, gate))).reason());
        }
    }
}
