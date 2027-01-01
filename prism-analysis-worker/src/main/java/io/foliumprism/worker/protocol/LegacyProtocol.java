package io.foliumprism.worker.protocol;

import io.foliumprism.worker.protocol.CapabilityRegistry.Capability;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 仅在明确收到旧版握手时将原有五种能力映射到内置提取器，保留原注解范围和扁平帧
 */
record LegacyProtocol(String name) {

    static final int VERSION = 1;
    private static final Extractor ORIGINAL_MVC = JavaFacts::prepareOriginalMvc;

    Map<String, Capability> select(CapabilityRegistry registry) {
        List<String> ids = switch (name) {
            case "VERIFY_INPUT" -> List.of();
            case "CONFIG_V1" -> List.of("CONFIG");
            case "PROJECT_V1" -> List.of("CONFIG", "JAVA");
            case "MVC_V1" -> List.of("CONFIG", "JAVA", "SPRING_MVC");
            case "FEIGN_V1" -> List.of("CONFIG", "JAVA", "OPEN_FEIGN", "SPRING_MVC");
            default -> throw new IllegalArgumentException("未知旧版能力");
        };
        return registry.select(ids.stream().map(id -> List.of(id, 1)).toList());
    }

    Map<String, ?> ready() {
        return Map.of("worker_protocol", VERSION, "capability", name, "java", Runtime.version().toString());
    }

    Extractor extractor(Capability capability) {
        return name.equals("MVC_V1") && capability.inputKinds().contains("JAVA")
                ? ORIGINAL_MVC : capability.extractor();
    }

    Map<String, ?> flatten(String code, Map<String, ?> payload) {
        if (!"JAVA_END".equals(code)) {
            return payload;
        }
        Map<String, Object> fields = new TreeMap<>(payload);
        Map<?, ?> counts = (Map<?, ?>) fields.remove("counts");
        if (!counts.isEmpty()) {
            fields.put("annotations", counts.values().stream().mapToInt(value -> (Integer) value).sum());
        }
        return fields;
    }
}
