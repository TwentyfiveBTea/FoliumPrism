package io.foliumprism.execution.capability;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 与独立 Worker 测试使用同一虚构契约，正式白名单不包含此项
 */
public final class CapabilityFixture {

    private CapabilityFixture() {}

    public static AnalysisPlan details() {
        Capability details = new Capability("DETAILS", 2, Map.of("JAVA", 1), Set.of("JAVA"), Set.of("SIZE"));
        return new CapabilityRegistry(List.of(details, CapabilityRegistry.BUILTIN.get("JAVA")))
                .resolve(Set.of("DETAILS"));
    }
}
