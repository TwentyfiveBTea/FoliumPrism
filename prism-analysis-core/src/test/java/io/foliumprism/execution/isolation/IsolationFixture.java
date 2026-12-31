package io.foliumprism.execution.isolation;

import io.foliumprism.execution.platform.macos.MacOsWorker;
import io.foliumprism.execution.protocol.WorkerProtocol;
import io.foliumprism.execution.protocol.WorkerProtocol.Module;

import java.io.IOException;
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
        return withRunner(policy, (hash, resources, budget, module, check, limit, log) -> {
            exchange.execute(module, check);
            return 0;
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
