package io.foliumprism.application.budget;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.enums.ResourceLimit;
import io.foliumprism.configuration.Settings;
import io.foliumprism.execution.protocol.WorkerProtocol;
import io.foliumprism.workspace.discovery.ProjectScale;
import io.foliumprism.workspace.enums.OutputNaming;

import java.io.IOException;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static io.foliumprism.api.task.enums.ResourceLimit.*;

/**
 * 同一受信策略下固定本次配置和资源观测，清单及分析复用相同的配置优先级
 * 自动值只决定可用额度，实际扣减由共享宿主负责
 */
public final class BudgetPlanner {

    private static final Map<ResourceLimit, String> KEYS = Map.of(
            REPOSITORIES, "budget.max-repos", ENTRIES, "budget.max-entries", FILES, "budget.max-files",
            INPUT_BYTES, "budget.max-input-size", RECORDS, "budget.max-records", RELATIONS, "budget.max-relations",
            PACKAGE_BYTES, "budget.max-package-size", TEMP_BYTES, "budget.max-temp-size", TASK_MILLIS, "budget.timeout-ms");
    private static final int BASE_PERCENT = 100;
    private static final int CONSERVATIVE_PERCENT = 50;
    private static final int HEADROOM_PERCENT = 125;

    private final TaskBudget grant;
    private final Settings settings;
    private final HostCapacity host;
    private final String mode;

    private final Probe probe;

    /**
     * 受信宿主对同一组已授权目录重新观测，每次尝试只调用一次
     */
    @FunctionalInterface
    public interface Probe {

        HostCapacity inspect() throws IOException;
    }

    /**
     * 固定观测只适用于单次评估，自动重试须提供可刷新的探针
     */
    public BudgetPlanner(TaskBudget grant, Settings settings, HostCapacity host) {
        this(grant, settings, host, null);
    }

    public BudgetPlanner(TaskBudget grant, Settings settings, Probe probe) throws IOException {
        this(grant, settings, probe.inspect(), probe);
    }

    private BudgetPlanner(TaskBudget grant, Settings settings, HostCapacity host, Probe probe) {
        this.probe = probe;
        this.grant = Objects.requireNonNull(grant);
        this.settings = Objects.requireNonNull(settings);
        this.host = Objects.requireNonNull(host);
        this.mode = settings.values().getOrDefault("budget.mode", "auto");
        validate(grant, settings);
    }

    /**
     * 重试保留原请求的配置及授权，重新核对宿主可用量，内存仍不得超过原请求
     */
    public BudgetPlanner refreshed() throws IOException {
        if (probe == null) {
            throw new IOException("重试缺少宿主资源探针");
        }
        return new BudgetPlanner(grant, settings, probe);
    }

    public OutputNaming naming() {
        return OutputNaming.from(settings.values().get("output.naming"));
    }

    /**
     * 保存和使用配置时分别复核。显式值不得静默裁剪
     */
    public static void validate(TaskBudget grant, Settings settings) {
        KEYS.forEach((key, field) -> {
            String value = settings.values().get(field);
            if (value != null && Long.parseLong(value) > grant.limit(key)) {
                throw new IllegalArgumentException("超过宿主授权额度 " + field);
            }
        });
    }

    /**
     * 受信宿主可披露的资源值和来源，不包含工作区位置、文件名或原始配置
     */
    public record Overview(TaskBudget grant, TaskBudget limits, Map<ResourceLimit, String> sources,
                           String mode, OutputNaming naming, HostCapacity capacity) {

        public Overview {
            sources = Map.copyOf(sources);
        }
    }

    public Overview show() {
        Map<ResourceLimit, String> sources = new EnumMap<>(ResourceLimit.class);
        TaskBudget limits = calculate(null, sources);
        return new Overview(grant, limits, sources, mode, naming(), host);
    }

    /**
     * 未获清单时采用宿主批准的发现窗口，不能因旧默认值而在统计前截断项目
     */
    public TaskBudget discovery() {
        return calculate(null, new EnumMap<>(ResourceLimit.class));
    }

    /**
     * 仅依据已获准的统计给出建议。局部清单保留缺口，不由可见数量推断其余范围
     */
    public BudgetPlan estimate(ProjectScale scale) {
        return estimate(scale, grant);
    }

    /**
     * 重试时可用内存可能回升，仍受首次受理的请求约束
     */
    public BudgetPlan estimate(ProjectScale scale, TaskBudget ceiling) {
        Objects.requireNonNull(scale);
        Map<ResourceLimit, String> sources = new EnumMap<>(ResourceLimit.class);
        TaskBudget budget = calculate(scale, sources);
        if (budget.limit(MEMORY_BYTES) > ceiling.limit(MEMORY_BYTES)) {
            budget = budget.with(MEMORY_BYTES, ceiling.limit(MEMORY_BYTES));
            sources.put(MEMORY_BYTES, "REQUEST");
        }
        Set<String> blockers = new HashSet<>();
        if (!host.workerPlatform()) {
            blockers.add("WORKER_PLATFORM");
        }
        if (host.usage().availableSlots() <= 0) {
            blockers.add("BUSY");
        }
        for (ResourceLimit key : KEYS.keySet()) {
            if (observed(scale, key) > budget.limit(key)) {
                blockers.add(key.name());
            }
        }
        if (scale.largestModuleBytes() > WorkerProtocol.MAX_MODULE_INPUT_BYTES) {
            blockers.add("MODULE_INPUT_BYTES");
        }
        if (scale.copyReservation(true) > budget.limit(MEMORY_BYTES)) {
            blockers.add(MEMORY_BYTES.name());
        }
        if (!host.storage().fits(0, host.usage().temporary(), 0)) {
            blockers.add("DISK");
        }
        return new BudgetPlan(scale, budget, sources, blockers);
    }

    private TaskBudget calculate(ProjectScale scale, Map<ResourceLimit, String> sources) {
        Map<ResourceLimit, Long> values = new EnumMap<>(ResourceLimit.class);
        int factor = pressure(scale);
        for (ResourceLimit key : ResourceLimit.values()) {
            String field = KEYS.get(key);
            long cap = grant.limit(key);
            long value = key.maximum();
            String source = "DEFAULT";
            if (field != null && settings.values().containsKey(field)) {
                value = Long.parseLong(settings.values().get(field));
                source = settings.sources().get(field).name();
            } else if (field != null && !"custom".equals(mode)) {
                if ("conservative".equals(mode)) {
                    value = value * CONSERVATIVE_PERCENT / BASE_PERCENT;
                    source = "CONSERVATIVE";
                } else {
                    source = "AUTO";
                    value = scale == null ? cap : adaptive(scale, key, factor);
                }
            }
            if (key == MEMORY_BYTES) {
                cap = Math.min(cap - host.usage().memory(), Math.min(host.heapAvailable(), host.physicalFree()));
                if (cap <= 0) {
                    throw new IllegalStateException("当前没有可确认的可用内存");
                }
            }
            values.put(key, Math.min(cap, value));
            sources.put(key, value > cap ? "HOST" : source);
        }
        return TaskBudget.authorized(values);
    }

    /**
     * 发现量保留四分之一余量。未知的语义密度不用于降低建图或运行时限，
     * 超出默认规模时按观测比例扩容，仍受各项独立授权约束
     */
    private static long adaptive(ProjectScale scale, ResourceLimit key, int factor) {
        long measured = observed(scale, key);
        if (measured > 0 && scale.complete()) {
            return Math.ceilDiv(Math.multiplyExact(measured, HEADROOM_PERCENT), BASE_PERCENT);
        }
        return (long) key.maximum() * factor / BASE_PERCENT;
    }

    private static int pressure(ProjectScale scale) {
        int factor = BASE_PERCENT;
        if (scale != null) {
            for (ResourceLimit key : KEYS.keySet()) {
                long units = Math.multiplyExact(observed(scale, key), BASE_PERCENT);
                factor = Math.max(factor, Math.toIntExact(Math.ceilDiv(units, key.maximum())));
            }
        }
        return factor;
    }

    private static long observed(ProjectScale scale, ResourceLimit key) {
        return switch (key) {
            case REPOSITORIES -> scale.repositories();
            case FILES -> scale.files();
            case ENTRIES -> scale.enumerated();
            case INPUT_BYTES -> scale.inputBytes();
            default -> 0;
        };
    }
}
