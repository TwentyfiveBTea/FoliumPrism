package io.foliumprism.execution.protocol;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.execution.capability.AnalysisPlan;
import io.foliumprism.execution.protocol.PrismLink.Fact;
import io.foliumprism.execution.protocol.WorkerProtocol.Delivery;
import io.foliumprism.execution.protocol.WorkerProtocol.Slot;
import io.foliumprism.execution.protocol.enums.WorkerCapability;
import io.foliumprism.workspace.input.FileFingerprint;
import io.foliumprism.workspace.input.JavaFacts;
import io.foliumprism.workspace.input.SourceText;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.LongPredicate;

import static io.foliumprism.api.task.enums.ResourceLimit.*;
import static io.foliumprism.execution.protocol.JavaReceipt.require;
import static io.foliumprism.execution.protocol.WorkerProtocol.withinBudget;

/**
 * 接收一个模块的受信范围内的结果。各槽位只允许一条拒绝帧或完整事实序列，
 * 已接收的内容要等模块计数、摘要及退出状态全部核验后才能使用
 */
final class FactDispatcher {

    private static final long FIELD_OVERHEAD_BYTES = 256;
    private static final long JAVA_RECORD_OVERHEAD_BYTES = 512;
    private static final long JAVA_RETAINED_BYTES_PER_FRAME_BYTE = 8;
    private static final Set<String> EXTENDED_ANNOTATIONS = Set.of(
            "FeignClient", "PutMapping", "DeleteMapping", "PatchMapping");

    private final Map<String, Factory> validators;
    private final String module;
    private final AnalysisPlan plan;
    private final WorkerCapability legacy;
    private final TaskBudget budget;
    private final LongPredicate reserve;
    private final Map<String, FileFingerprint> projections = new TreeMap<>();
    private final Map<String, JavaFacts> files = new TreeMap<>();
    private long retained;
    private int records;
    private int rejected;

    FactDispatcher(String module, AnalysisPlan plan, WorkerCapability legacy, TaskBudget budget, LongPredicate reserve) {
        this(module, plan, legacy, budget, reserve, Map.of());
    }

    FactDispatcher(String module, AnalysisPlan plan, WorkerCapability legacy, TaskBudget budget, LongPredicate reserve,
                   Map<String, Factory> extensions) {
        Factory language = Language::new;
        Map<String, Factory> handlers = new TreeMap<>(Map.of("JAVA", language, "SPRING_MVC", language,
                "OPEN_FEIGN", language, "CONFIG", Configuration::new));
        extensions.forEach((id, factory) -> {
            if (handlers.putIfAbsent(id, (slot, index) -> {
                Receiver delegate = factory.open(slot, index);
                return (fact, problem, bytes) -> {
                    retain(JAVA_RECORD_OVERHEAD_BYTES + JAVA_RETAINED_BYTES_PER_FRAME_BYTE * bytes);
                    return delegate.accept(fact, problem, bytes);
                };
            }) != null) {
                throw new IllegalArgumentException("重复注册事实校验器");
            }
        });
        validators = Map.copyOf(handlers);
        this.module = module;
        this.plan = plan;
        this.legacy = legacy;
        this.budget = budget;
        this.reserve = reserve;
    }

    @FunctionalInterface
    interface Factory {

        Receiver open(Slot slot, int index) throws IOException;
    }

    @FunctionalInterface
    interface Receiver {

        boolean accept(Fact fact, boolean problem, int bytes) throws IOException;
    }

    /**
     * 与提取端采用相同的依赖顺序。共用接收器的框架共享声明及计数，独立接收器逐个封口
     */
    Receiver open(Slot slot, int index) throws IOException {
        Map<Factory, Set<String>> groups = new LinkedHashMap<>();
        for (String id : plan.enabled()) {
            if (plan.accepts(id, slot.kind())) {
                Factory factory = validators.get(id);
                require(factory != null);
                groups.computeIfAbsent(factory, key -> new HashSet<>()).add(id);
            }
        }
        if (groups.isEmpty()) {
            return verification(slot, index);
        }
        Deque<Receiver> pending = new ArrayDeque<>();
        for (Map.Entry<Factory, Set<String>> group : groups.entrySet()) {
            Receiver receiver = group.getKey().open(slot, index);
            pending.add((fact, problem, bytes) -> {
                require(legacy != null || group.getValue().contains(fact.capability()));
                return receiver.accept(fact, problem, bytes);
            });
        }
        return (fact, problem, bytes) -> {
            require(!pending.isEmpty());
            if (pending.getFirst().accept(fact, problem, bytes)) {
                pending.removeFirst();
            }
            return pending.isEmpty();
        };
    }

    private Receiver verification(Slot slot, int index) {
        return (fact, problem, bytes) -> {
            if (problem) {
                require(fact.fields().equals(Map.of("file", slot.fileId(), "slot", index, "code", "INPUT_REJECTED")));
                withinBudget(++rejected <= budget.limit(DIAGNOSTICS));
            } else {
                int end = "JAVA".equals(slot.kind()) ? SourceText.decode(slot.content()).length() : 0;
                require(fact.fields().equals(Map.of("file", slot.fileId(), "slot", index,
                        "code", "INPUT_VERIFIED", "start", 0, "end", end)));
            }
            return true;
        };
    }

    Delivery finish(Runnable check) throws IOException {
        require(rejected == 0);
        JavaReceipt.link(files, check);
        return new Delivery(0, projections, files);
    }

    private void retain(long bytes) throws IOException {
        withinBudget(++records <= budget.limit(RECORDS));
        withinBudget(budget.fits(MEMORY_BYTES, retained, bytes) && reserve.test(bytes));
        retained += bytes;
    }

    private final class Configuration implements Receiver {

        private final Slot slot;
        private final int index;
        private final ConfigReceipt receipt;

        private Configuration(Slot slot, int index) {
            this.slot = slot;
            this.index = index;
            receipt = new ConfigReceipt(slot);
        }

        @Override
        public boolean accept(Fact fact, boolean problem, int bytes) throws IOException {
            Map<String, Object> frame = fact.fields();
            if (problem) {
                String reason = JavaReceipt.text(frame.get("reason"));
                require(receipt.count() == 0 && frame.equals(Map.of("file", slot.fileId(), "slot", index,
                        "code", "CONFIG_REJECTED", "reason", reason)));
                projections.put(slot.fileId(), ConfigReceipt.rejected(reason));
            } else if ("CONFIG_FIELD".equals(frame.get("code"))) {
                retain(FIELD_OVERHEAD_BYTES + (frame.get("value") instanceof String value
                        ? (long) Character.BYTES * value.length() : 0));
                require(frame.equals(receipt.accept(frame, index)));
                return false;
            } else {
                require(frame.equals(Map.of("file", slot.fileId(), "slot", index, "code", "CONFIG_END",
                        "count", receipt.count())));
                projections.put(slot.fileId(), receipt.finish());
            }
            return true;
        }
    }

    private final class Language implements Receiver {

        private final Slot slot;
        private final int index;
        private JavaReceipt receipt;
        private final Map<String, Integer> counts = new TreeMap<>();

        private Language(Slot slot, int index) {
            this.slot = slot;
            this.index = index;
            for (String id : plan.enabled()) {
                if (plan.permits(id, slot.kind(), "MVC_ANNOTATION")) {
                    counts.put(id, 0);
                }
            }
        }

        /**
         * 先按完整线路帧与展开引用计费。基础语言事实和框架事实共用声明索引，
         * 封口时核对每项能力的计数，区分零命中与未执行
         */
        @Override
        public boolean accept(Fact fact, boolean problem, int bytes) throws IOException {
            Map<String, Object> frame = fact.fields();
            if (problem) {
                require(receipt == null && frame.equals(Map.of("file", slot.fileId(), "slot", index,
                        "code", "JAVA_REJECTED", "reason", "SYNTAX_ERROR")));
                files.put(slot.fileId(), new JavaFacts(List.of(), List.of(), List.of("SYNTAX_ERROR"), true));
                return true;
            }
            if (receipt == null) {
                receipt = new JavaReceipt(module, slot);
            }
            if ("JAVA_END".equals(frame.get("code"))) {
                JavaFacts parsed = receipt.finish(frame.get("diagnostics"));
                Map<String, Object> end = new TreeMap<>(Map.of("file", slot.fileId(), "slot", index,
                        "code", "JAVA_END", "declarations", parsed.declarations().size(), "calls", parsed.calls().size(),
                        "diagnostics", parsed.diagnostics()));
                if (legacy == null) {
                    end.put("counts", counts);
                } else if (!counts.isEmpty()) {
                    end.put("annotations", parsed.annotations().size());
                }
                require(frame.equals(end));
                files.put(slot.fileId(), parsed);
                return true;
            }
            if (frame.get("targets") instanceof List<?> targets) {
                withinBudget(targets.size() <= budget.limit(OPTIONS));
            }
            long size = JAVA_RECORD_OVERHEAD_BYTES + JAVA_RETAINED_BYTES_PER_FRAME_BYTE * bytes;
            if ("MVC_ANNOTATION".equals(frame.get("code"))) {
                require(!counts.isEmpty());
                if (legacy == null) {
                    require(counts.computeIfPresent(fact.capability(), (id, count) -> count + 1) != null);
                } else if (legacy == WorkerCapability.MVC_V1) {
                    require(!EXTENDED_ANNOTATIONS.contains(JavaReceipt.text(frame.get("annotation"))));
                }
                size += MvcReceipt.retainedBytes(frame);
            }
            retain(size);
            receipt.accept(frame, index, fact.capability());
            return false;
        }
    }
}
