package io.foliumprism.workspace.access;

import io.foliumprism.api.task.AnalysisRequest;
import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.application.task.ControlledSource;
import io.foliumprism.application.task.TaskCoordinator;
import io.foliumprism.corpus.E01Corpus;
import io.foliumprism.execution.ExecutionResources;
import io.foliumprism.execution.WorkerProcess;
import io.foliumprism.execution.policy.ExecutionPolicy;
import io.foliumprism.workspace.configuration.WorkspaceRequest;
import io.foliumprism.workspace.discovery.DiscoveryResult;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.policy.DiscoveryPolicy;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIf;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static io.foliumprism.api.task.enums.TaskState.SUCCEEDED;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 原生读取用访问器独立计数，另以 JFR 观察绕过访问器的 Java 文件读写与进程启动
 */
@EnabledIf("hasFileAccess")
@Timeout(30)
class InventoryObservationTest extends WorkspaceDirectories {

    private final UUID workspace = UUID.randomUUID();
    private final AnalysisRequest task = new AnalysisRequest(workspace, UUID.randomUUID(), TaskBudget.defaults());

    @Test
    void onlyTheExternalDescriptionIsReadWhileTheProcessPermitIsOccupied() throws Exception {
        E01Corpus.prepare(input, "F01");
        Path fixture = input.resolve("fixture");
        Path root = fixture.resolve("Product Service");
        Path yaml = fixture.resolve("config/workspace.yaml");
        Path config = root.resolve("src/main/resources/application.properties");
        Files.writeString(config, "password=synthetic_config");
        Files.writeString(Files.createDirectory(root.resolve(".git")).resolve("HEAD"), "synthetic_git");
        Files.writeString(root.resolve("workspace.yaml"), "synthetic_nested");
        Files.writeString(root.resolve("src/main/java/TokenMarker.java"), "// synthetic_source");
        Path script = Files.writeString(root.resolve("mvnw"), "#!/bin/sh\nexit 1\n");
        assertTrue(script.toFile().setExecutable(true));
        ObservedFiles files = new ObservedFiles(root, yaml);
        WorkspaceRequest paths = WorkspaceRequest.create(directory, List.of(root), null, List.of());
        WorkspaceRequest external = WorkspaceRequest.create(directory, List.of(), yaml, List.of("products"));
        DiscoveryPolicy policy = new DiscoveryPolicy(Set.of(root), Set.of(), yaml, Set.of(root));
        InventoryAdmission admission = new InventoryAdmission(WorkspaceDirectories::inventoryHost, () -> files);
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults());
             TaskCoordinator tasks = new TaskCoordinator(new ControlledSource(), resources);
             Recording recording = new Recording()) {
            recording.enable("jdk.FileRead").withThreshold(Duration.ZERO);
            recording.enable("jdk.FileWrite").withThreshold(Duration.ZERO);
            recording.enable("jdk.ProcessStart").withThreshold(Duration.ZERO);
            recording.enable("jdk.SocketRead").withThreshold(Duration.ZERO);
            recording.enable("jdk.SocketWrite").withThreshold(Duration.ZERO);
            recording.start();
            assertTrue(Files.readString(config).contains("synthetic_config"));
            SecureFileAccess.Identity control = files.inspect(new SecureFileAccess.DirectoryRequest(root, false)).getLast();
            assertTrue(files.read(new SecureFileAccess.ReadRequest(root, control, root.relativize(config), 256)).hasRemaining());
            assertEquals(List.of(config), files.reads);
            files.reads.clear();
            CountDownLatch acquired = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            FutureTask<Void> other = new FutureTask<>(() -> {
                occupy(resources, acquired, release);
                return null;
            });
            Thread.ofPlatform().daemon().start(other);
            try {
                assertTrue(acquired.await(5, TimeUnit.SECONDS));
                DiscoveryResult direct = scan(tasks, DiscoveryPlan.forScan(task, paths, policy, admission));
                assertTrue(files.reads.isEmpty());
                DiscoveryResult selected = scan(tasks, DiscoveryPlan.forScan(task, external, policy, admission));
                assertEquals(1, selected.excludedRepositories());
                assertEquals(direct.files().stream().map(DiscoveryResult.File::path).toList(),
                        selected.files().stream().map(DiscoveryResult.File::path).toList());
                assertFalse(files.reads.isEmpty());
                assertEquals(Set.of(yaml), Set.copyOf(files.reads));
                assertTrue(files.metadata > 0);
                assertFalse(other.isDone());
            } finally {
                release.countDown();
                other.get(5, TimeUnit.SECONDS);
            }
            recording.stop();
            Path events = scratch.resolve("observation.jfr");
            recording.dump(events);
            verifyEvents(events, config);
            assertEquals(0, resources.inFlight());
        }
        assertFalse(Files.exists(root.resolve(".foliumprism")));
        assertEquals("password=synthetic_config", Files.readString(config));
    }

    private DiscoveryResult scan(TaskCoordinator tasks, DiscoveryPlan plan) throws Exception {
        UUID id = tasks.startDiscovery(plan);
        assertEquals(SUCCEEDED, tasks.await(workspace, id).state());
        DiscoveryResult result = tasks.discoveryResult(workspace, id).orElseThrow();
        assertEquals(4, result.files().size());
        assertTrue(tasks.inputResult(workspace, id).isEmpty());
        assertTrue(tasks.lastSuccess(task).isEmpty());
        String visible = result.projects().toString() + result.files() + result.skipped();
        assertFalse(visible.contains("TokenMarker") || visible.contains("synthetic_") || visible.contains(input.toString()));
        tasks.releaseReceipt(workspace, id);
        return result;
    }

    private void verifyEvents(Path events, Path config) throws IOException {
        List<RecordedEvent> observed = RecordingFile.readAllEvents(events);
        assertEquals(1, observed.stream().filter(event -> event.getEventType().getName().equals("jdk.ProcessStart")).count());
        List<String> reads = new ArrayList<>();
        for (RecordedEvent event : observed) {
            String type = event.getEventType().getName();
            assertFalse(type.equals("jdk.SocketRead") || type.equals("jdk.SocketWrite"));
            if (type.equals("jdk.FileRead") || type.equals("jdk.FileWrite")) {
                String path = event.getString("path");
                if (path != null && Path.of(path).startsWith(input)) {
                    assertEquals("jdk.FileRead", type);
                    if (event.getLong("bytesRead") > 0) {
                        reads.add(path);
                    }
                }
            }
        }
        assertEquals(List.of(config.toString()), reads);
    }

    /**
     * 普通对照使用固定 JDK 的版本查询。保持交互通道直到两次清单均已返回
     */
    private void occupy(ExecutionResources resources, CountDownLatch acquired, CountDownLatch release)
            throws IOException, InterruptedException {
        WorkerProcess.run(resources, () -> {
            ProcessBuilder control = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-XX:-UsePerfData", "-version");
            control.environment().clear();
            return control.start();
        }, (from, to) -> {
            acquired.countDown();
            try {
                if (!release.await(10, TimeUnit.SECONDS)) {
                    throw new IOException();
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException();
            }
        }, () -> {}, TimeUnit.SECONDS.toNanos(15), TimeUnit.SECONDS.toNanos(2));
    }

    private static final class ObservedFiles extends ForwardingFileAccess {

        private final Path root;
        private final Path yaml;
        private final List<Path> reads = new ArrayList<>();
        private int metadata;

        private ObservedFiles(Path root, Path yaml) throws WorkspaceException {
            this.root = root;
            this.yaml = yaml;
        }

        @Override
        public List<Identity> inspect(DirectoryRequest request) throws WorkspaceException {
            assertTrue(request.path.equals(root) || request.path.equals(yaml.getParent()));
            assertFalse(request.createSubdirectory || request.writable);
            return super.inspect(request);
        }

        @Override
        public Entry lookup(Lookup request) throws WorkspaceException {
            assertTrue(request.root.equals(root) || request.root.resolve(request.relative).equals(yaml));
            assertFalse(request.relative.startsWith(".git"));
            metadata++;
            return super.lookup(request);
        }

        @Override
        public ByteBuffer read(ReadRequest request) throws WorkspaceException {
            reads.add(request.root.resolve(request.relative));
            return super.read(request);
        }
    }
}
