package io.foliumprism.execution.isolation;

import io.foliumprism.execution.platform.macos.MacOsWorker;
import io.foliumprism.execution.protocol.WorkerProtocol;
import io.foliumprism.execution.protocol.WorkerProtocol.Module;
import io.foliumprism.execution.protocol.WorkerProtocol.Slot;
import io.foliumprism.workspace.input.FileFingerprint;
import io.foliumprism.workspace.input.JavaFacts;
import io.foliumprism.workspace.input.SourceText;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 仅在测试类路径上构造可控的运行环境，模拟启动器不进入发行物
 */
public final class IsolationFixture {

    @FunctionalInterface
    public interface Exchange {

        void execute(Module module, Runnable check) throws IOException, InterruptedException;
    }

    private IsolationFixture() {}

    public static WorkerIsolation create(Exchange exchange) {
        return create(() -> "test", exchange);
    }

    public static WorkerIsolation create(Supplier<String> policy, Exchange exchange) {
        return create(policy, exchange, slot -> FileFingerprint.project(SourceText.decode(slot.content()), List.of()));
    }

    @FunctionalInterface
    public interface Projection {

        FileFingerprint read(Slot slot) throws IOException;
    }

    public static WorkerIsolation project(Projection projection) {
        return create(() -> "test", (module, check) -> check.run(), projection);
    }

    private static WorkerIsolation create(Supplier<String> policy, Exchange exchange, Projection projection) {
        return create(policy, exchange, projection, slot -> new JavaFacts(List.of(), List.of(), List.of(), false));
    }

    public static WorkerIsolation language(Function<Slot, JavaFacts> language) {
        return create(() -> "test", (module, check) -> check.run(),
                slot -> FileFingerprint.project(SourceText.decode(slot.content()), List.of()), language);
    }

    private static WorkerIsolation create(Supplier<String> policy, Exchange exchange, Projection projection,
                                          Function<Slot, JavaFacts> language) {
        return withRunner(policy, (hash, resources, budget, module, check, limit, log, reserve) -> {
            exchange.execute(module, check);
            Map<String, FileFingerprint> result = new HashMap<>();
            Map<String, JavaFacts> facts = new HashMap<>();
            if (module.extractConfig()) {
                for (Slot slot : module.slots()) {
                    if (!"JAVA".equals(slot.kind())) {
                        result.put(slot.fileId(), projection.read(slot));
                    } else if (module.extractJava()) {
                        facts.put(slot.fileId(), language.apply(slot));
                    }
                }
            }
            return new WorkerProtocol.Delivery(0, result, facts);
        });
    }

    static WorkerIsolation withRunner(Supplier<String> policy, WorkerIsolation.Runner runner) {
        String initial = policy.get();
        Supplier<WorkerRuntime> current = () -> new WorkerRuntime("Mac OS X", "26.3", "aarch64",
                Runtime.Version.parse("21"), WorkerProtocol.VERSION,
                initial.equals(policy.get()) ? MacOsWorker.POLICY : "unavailable");
        return new WorkerIsolation(current, () -> "1".repeat(40), runner);
    }
}
