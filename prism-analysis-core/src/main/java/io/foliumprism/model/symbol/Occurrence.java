package io.foliumprism.model.symbol;

import io.foliumprism.model.Fact;
import io.foliumprism.model.enums.RecordType;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * 方法内的直接调用点。锚点排除注释、空白及坐标，重复调用按所属结构的源码顺序编号
 */
public record Occurrence(String callerId, String fileId, List<Step> anchor, int ordinal,
                         Reference reference) implements Fact {

    private static final String ROLE = "DIRECT_CALL";
    private static final Pattern REASON = Pattern.compile("[A-Z][A-Z0-9_]*");

    public Occurrence {
        anchor = List.copyOf(anchor);
        Objects.requireNonNull(reference);
        if (callerId.isBlank() || fileId.isBlank() || anchor.isEmpty() || ordinal < 0) {
            throw new IllegalArgumentException("调用点缺少结构来源或序号无效");
        }
    }

    /**
     * 从所属声明出发的单步语法角色及其同类子节点序号
     */
    public record Step(String role, int index) {

        public Step {
            if (!Symbol.validName(role) || index < 0) {
                throw new IllegalArgumentException("调用点路径无效");
            }
        }
    }

    /**
     * 只保存可见的调用信息，未知类型用 {@code ?} 占据原位并记录原因键，不保存实参原文
     */
    public record Reference(String receiverType, String name, List<String> parameterTypes, String unknownReason) {

        public Reference {
            parameterTypes = List.copyOf(parameterTypes);
            if (!Symbol.validName(name) || !Symbol.validType(receiverType, unknownReason != null)
                    || parameterTypes.stream().anyMatch(type -> !Symbol.validType(type, unknownReason != null))
                    || unknownReason != null && !REASON.matcher(unknownReason).matches()) {
                throw new IllegalArgumentException("调用引用或未知原因无效");
            }
        }

        private Map<String, ?> data() {
            return unknownReason == null
                    ? Map.of("receiver_type", receiverType, "name", name, "parameter_types", parameterTypes)
                    : Map.of("receiver_type", receiverType, "name", name, "parameter_types", parameterTypes,
                            "unknown_reason", unknownReason);
        }
    }

    @Override
    public RecordType type() {
        return RecordType.OCCURRENCE;
    }

    private List<?> path() {
        return anchor.stream().map(step -> List.of(step.role(), step.index())).toList();
    }

    @Override
    public List<?> key() {
        return List.of(callerId, ROLE, path(), ordinal);
    }

    @Override
    public Map<String, ?> data() {
        return Map.of("caller_id", callerId, "file_id", fileId, "role", ROLE, "anchor", path(), "ordinal", ordinal,
                "reference", reference.data());
    }
}
