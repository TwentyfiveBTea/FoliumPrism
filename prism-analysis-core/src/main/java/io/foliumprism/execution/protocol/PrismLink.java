package io.foliumprism.execution.protocol;

import io.foliumprism.execution.capability.AnalysisPlan;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * PrismLink 的握手及结果信封。输入和结果摘要始终按线路上的原始规范帧核对
 */
final class PrismLink {

    static final int VERSION = 1;
    private static final Set<String> ENVELOPE = Set.of("capability", "code", "slot", "file", "payload");
    private static final Set<String> RESERVED = Set.of("task", "module", "channel", "type", "seq");

    private PrismLink() {}

    record Fact(String capability, Map<String, Object> fields) {}

    static Map<String, Object> handshake(AnalysisPlan plan) {
        return Map.of("protocol", "PrismLink", "version", VERSION, "capabilities", plan.versions());
    }

    /**
     * 先核验能力及槽位种类，再恢复各领域校验器需要的字段。载荷不得重定义任何外层字段
     */
    static Fact decode(AnalysisPlan plan, String kind, Map<String, Object> frame) throws IOException {
        if (!frame.keySet().equals(ENVELOPE) || !(frame.get("capability") instanceof String id)
                || !(frame.get("code") instanceof String code) || !(frame.get("payload") instanceof Map<?, ?> data)) {
            throw new IOException();
        }
        if (id.equals("INPUT") ? !code.equals("INPUT_VERIFIED") && !code.equals("INPUT_REJECTED")
                : !plan.permits(id, kind, code)) {
            throw new IOException();
        }
        Map<String, Object> fields = new TreeMap<>();
        fields.put("code", code);
        fields.put("slot", frame.get("slot"));
        fields.put("file", frame.get("file"));
        for (Map.Entry<?, ?> entry : data.entrySet()) {
            if (!(entry.getKey() instanceof String key) || ENVELOPE.contains(key) || RESERVED.contains(key)) {
                throw new IOException();
            }
            fields.put(key, entry.getValue());
        }
        return new Fact(id, fields);
    }
}
