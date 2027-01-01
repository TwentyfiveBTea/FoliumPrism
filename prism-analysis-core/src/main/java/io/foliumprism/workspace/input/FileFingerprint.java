package io.foliumprism.workspace.input;

import com.fasterxml.jackson.annotation.JsonValue;
import io.foliumprism.identity.CanonicalJson;
import io.foliumprism.workspace.enums.ConfigIssue;
import io.foliumprism.workspace.enums.FingerprintKind;
import io.foliumprism.workspace.enums.ProjectionState;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.policy.DisclosurePolicy;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

import static io.foliumprism.workspace.enums.FingerprintKind.*;
import static io.foliumprism.workspace.enums.ProjectionState.KNOWN;
import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.*;

/**
 * 区分原始源码、获准配置投影和无法公开的配置。配置不得回退为原文摘要
 */
public final class FileFingerprint {

    /**
     * 单槽位允许保留的声明数，同时约束接收阶段和最终投影
     */
    public static final int MAX_FIELDS = 2048;
    private static final Pattern ADDRESS = Pattern.compile("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}");
    private static final Pattern SERVICE_NAME = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9._-]{0,8191}");

    private final ConfigIssue issue;
    private final FingerprintKind kind;
    private final String digest;
    private final Integer byteLength;
    private final List<Field> fields;
    private final List<SourceText.Range> ranges;

    private FileFingerprint(FingerprintKind kind, ByteBuffer bytes, List<Field> fields, List<SourceText.Range> ranges,
                            ConfigIssue issue) {
        this.issue = issue;
        this.kind = kind;
        digest = bytes == null ? null : CanonicalJson.raw(bytes);
        byteLength = bytes == null ? null : bytes.remaining();
        this.fields = fields;
        this.ranges = List.copyOf(ranges);
    }

    /**
     * 受限提取阶段交付的公开字段，按源顺序保留重复键，未核准前禁止打印字段内容
     */
    public record Field(String key, int ordinal, ProjectionState state, String publicValue,
                        int startUtf16, int endUtf16) {

        @Override
        @JsonValue
        public String toString() {
            return "配置字段已省略";
        }
    }

    public static FileFingerprint javaSource(ByteBuffer bytes) {
        return new FileFingerprint(RAW, bytes, List.of(), List.of(), null);
    }

    public static FileFingerprint unavailable() {
        return unavailable(null);
    }

    /**
     * 无法形成投影时只交付受控原因，禁止使用原文摘要和字节数
     */
    public static FileFingerprint unavailable(ConfigIssue issue) {
        return new FileFingerprint(UNAVAILABLE, null, List.of(), List.of(), issue);
    }

    /**
     * 本次解析的受限原因，不参与允许字段的规范摘要
     */
    public ConfigIssue issue() {
        return issue;
    }

    /**
     * 对已核实位置的服务名标量复核受限原因，不展开引用、不保留原值
     *
     * @return 可直接公开时返回 null，否则返回对应分类
     */
    public static ConfigIssue restriction(String value) {
        if (DisclosurePolicy.sensitive(value) || ADDRESS.matcher(value).matches()) {
            return ConfigIssue.PRIVATE;
        }
        if (SERVICE_NAME.matcher(value).matches()) {
            return null;
        }
        if (value.isEmpty()) {
            return ConfigIssue.EMPTY;
        }
        int reference = value.indexOf("${");
        if (reference >= 0) {
            int close = value.indexOf('}', reference + 2);
            if (close < 0) {
                return ConfigIssue.UNSUPPORTED;
            }
            if (value.indexOf("${", reference + 2) >= 0) {
                return ConfigIssue.NESTED;
            }
            int separator = value.indexOf(':', reference + 2);
            return separator >= 0 && separator < close ? ConfigIssue.DEFAULT : ConfigIssue.REFERENCE;
        }
        return value.contains("#{") ? ConfigIssue.DYNAMIC : ConfigIssue.UNSUPPORTED;
    }

    /**
     * 校验来源序号、区间和允许披露的值。仅接受首版服务名字段，非确定状态只能传空值
     * 调用方须提供已经过来源核验的投影，宿主不从目标配置自行解析键值
     */
    public static FileFingerprint project(SourceText text, List<Field> fields) throws WorkspaceException {
        return project(text, fields, null);
    }

    /**
     * 保留受限工作进程提供并通过宿主复核的字段原因，重复声明的冲突状态由交接方校验
     */
    public static FileFingerprint project(SourceText text, List<Field> fields, ConfigIssue issue)
            throws WorkspaceException {
        if (fields.size() > MAX_FIELDS) {
            throw new WorkspaceException(LIMIT_EXCEEDED);
        }
        List<Field> approved = List.copyOf(fields);
        List<SourceText.Range> ranges = new ArrayList<>();
        List<List<?>> values = new ArrayList<>();
        int end = 0;
        for (Field field : approved) {
            if (!"spring.application.name".equals(field.key()) || field.ordinal() != values.size()
                    || field.state() == null || field.startUtf16() < end || field.startUtf16() >= field.endUtf16()) {
                throw new WorkspaceException(INVALID_INPUT);
            }
            ranges.add(text.range(field.startUtf16(), field.endUtf16()));
            String value = field.publicValue();
            if (field.state() == KNOWN ? value == null || restriction(value) != null
                    || value.length() > field.endUtf16() - field.startUtf16() : value != null) {
                throw new WorkspaceException(INVALID_INPUT);
            }
            end = field.endUtf16();
            values.add(Arrays.asList(field.key(), field.ordinal(), field.state().name(), value, field.startUtf16(), end));
        }
        return new FileFingerprint(PROJECTION, ByteBuffer.wrap(CanonicalJson.bytes(values)), approved, ranges, issue);
    }

    /**
     * 返回经过校验的只读投影。非投影文件也返回空列表，调用方须通过种类区分不可用状态
     */
    public List<Field> fields() {
        return fields;
    }

    /**
     * 按投影字段的序号取原始位置，不保留可还原正文的解码对象
     *
     * @throws IndexOutOfBoundsException 该序号不存在
     */
    public SourceText.Range range(int ordinal) {
        return ranges.get(ordinal);
    }

    public FingerprintKind kind() {
        return kind;
    }

    public String digest() {
        return digest;
    }

    public Integer byteLength() {
        return byteLength;
    }
}
