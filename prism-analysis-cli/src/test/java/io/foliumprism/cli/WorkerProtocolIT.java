package io.foliumprism.cli;

import io.foliumprism.execution.ExecutionResources;
import io.foliumprism.execution.WorkerProcess;
import io.foliumprism.execution.policy.ExecutionPolicy;
import io.foliumprism.execution.protocol.WorkerProtocol;
import io.foliumprism.execution.protocol.WorkerProtocol.Module;
import io.foliumprism.execution.protocol.WorkerProtocol.Slot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 仅以虚构内存数据验证两个独立发行物的协议兼容性。普通 JVM 对照不签发平台验收记录
 */
@Timeout(35)
class WorkerProtocolIT {

    @Test
    void stagedWorkerVerifiesMultipleReadOnlySlotsWithoutLeakingContent(@TempDir Path directory) throws Exception {
        ProbeDistributionIT.checkStagedJars();
        String secret = "password: synthetic_password";
        Slot java = slot("1", "JAVA", "😀\r\n" + "???".repeat(699048) + "AA");
        Slot config = slot("2", "YAML", secret + " ".repeat(256 * 1024 - secret.length()));
        Module module = new Module(UUID.randomUUID(), "module_" + "a".repeat(64), List.of(
                java, config, slot("3", "PROPERTIES", ""), slot("4", "JAVA", "\uFEFFclass Source {}")));
        assertEquals(2 * 1024 * 1024, java.content().remaining());
        assertFalse(module.toString().contains(secret));
        AtomicReference<Process> child = new AtomicReference<>();
        try (ExecutionResources resources = new ExecutionResources(ExecutionPolicy.defaults())) {
            WorkerProcess.run(resources, () -> {
                Process process = start(directory);
                child.set(process);
                return process;
            }, (fromWorker, toWorker) -> WorkerProtocol.exchange(module, fromWorker, toWorker, () -> {}),
                    () -> {}, TimeUnit.SECONDS.toNanos(25), TimeUnit.SECONDS.toNanos(2), 0);
        }
        assertEquals(0, child.get().exitValue());
        try (java.util.stream.Stream<Path> contents = Files.list(directory)) {
            assertEquals(0, contents.count());
        }
    }

    private static Slot slot(String id, String kind, String content) {
        return new Slot("file_" + id.repeat(64), kind, UTF_8.encode(content));
    }

    private static Process start(Path directory) throws IOException {
        String name = java.io.File.separatorChar == '\\' ? "java.exe" : "java";
        String executable = Path.of(System.getProperty("java.home"), "bin", name).toString();
        String jars = Path.of(System.getProperty("probe.home"), "worker", "lib") + java.io.File.separator + "*";
        ProcessBuilder builder = new ProcessBuilder(executable, "-Xmx512m", "-XX:-UsePerfData", "-cp", jars,
                "io.foliumprism.worker.protocol.WorkerMain").directory(directory.toFile());
        builder.environment().clear();
        return builder.start();
    }
}
