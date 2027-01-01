package io.foliumprism.worker.protocol;

import io.foliumprism.worker.config.ConfigProjection;

import java.nio.ByteBuffer;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 每条受限配置声明独占一帧。结束事实封闭声明数量，拒绝时不发送部分字段
 */
final class ConfigFacts {

    private ConfigFacts() {}

    static Extractor.Prepared prepare(String kind, Map<String, ByteBuffer> files, Set<String> capabilities,
                                      Runnable check) {
        return (file, output) -> {
            ConfigProjection projection = ConfigProjection.read(kind, files.get(file), check);
            if (projection.problem() != null) {
                output.send("PROBLEM", "CONFIG", "CONFIG_REJECTED", Map.of("reason", projection.problem()));
                return;
            }
            for (ConfigProjection.Field field : projection.fields()) {
                check.run();
                Map<String, Object> data = new TreeMap<>(Map.of("key", "spring.application.name",
                        "ordinal", field.ordinal(), "state", field.state(), "reason", field.reason(),
                        "start", field.start(), "end", field.end()));
                if (field.publicValue() != null) {
                    data.put("value", field.publicValue());
                }
                output.send("FACT", "CONFIG", "CONFIG_FIELD", data);
            }
            output.send("FACT", "CONFIG", "CONFIG_END", Map.of("count", projection.fields().size()));
        };
    }
}
