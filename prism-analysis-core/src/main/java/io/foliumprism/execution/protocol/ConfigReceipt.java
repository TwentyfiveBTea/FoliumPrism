package io.foliumprism.execution.protocol;

import io.foliumprism.execution.protocol.WorkerProtocol.Slot;
import io.foliumprism.workspace.enums.ConfigIssue;
import io.foliumprism.workspace.enums.ProjectionState;
import io.foliumprism.workspace.input.FileFingerprint;
import io.foliumprism.workspace.input.FileFingerprint.Field;
import io.foliumprism.workspace.input.SourceText;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 单个配置槽位的临时接收器。只核验已报告的键、字面量和位置，不在宿主执行目标配置加载
 */
final class ConfigReceipt {

    private static final String KEY = "spring.application.name";
    private static final Pattern PROPERTY = Pattern.compile(
            "spring\\\\?\\.application\\\\?\\.name(?:[ \\t\\f]*[=:][ \\t\\f]*|[ \\t\\f]+|$)(.*)",
            Pattern.DOTALL);
    private static final Pattern YAML_KEY = Pattern.compile(
            "(['\"]?)([a-z.]+)\\1[ \\t]*:[ \\t]*(.*)", Pattern.DOTALL);
    private static final Pattern BARE_KEY = Pattern.compile("(['\"]?)([a-z.]+)\\1");
    private static final Set<String> FAILURES = Set.of("UNSUPPORTED", "INVALID", "LIMIT", "UNSAFE",
            "DUPLICATE", "OVERLAY");
    private static final Set<String> UNKNOWN = Set.of("EMPTY", "REFERENCE", "DEFAULT", "NESTED", "DYNAMIC",
            "UNSUPPORTED");

    private final Slot slot;
    private final YamlPath yamlPath = new YamlPath();
    private final List<Field> fields = new ArrayList<>();
    private ConfigIssue issue;

    ConfigReceipt(Slot slot) {
        this.slot = slot;
    }

    static FileFingerprint rejected(String reason) throws IOException {
        require(FAILURES.contains(reason));
        return FileFingerprint.unavailable(ConfigIssue.valueOf(reason));
    }

    /**
     * 由宿主重建允许的帧字段，调用方再逐项比对完整帧，禁止附带额外文本
     */
    Map<String, Object> accept(Map<?, ?> frame, int index) throws IOException {
        require(fields.size() < FileFingerprint.MAX_FIELDS && frame.get("start") instanceof Integer
                && frame.get("end") instanceof Integer && frame.get("state") instanceof String
                && frame.get("reason") instanceof String);
        String reason = (String) frame.get("reason");
        String state = (String) frame.get("state");
        int start = (Integer) frame.get("start");
        int end = (Integer) frame.get("end");
        require(start >= 0 && end > start && end <= slot.content().remaining()
                && (fields.isEmpty() || start >= fields.getLast().endUtf16()));
        Map<String, Object> expected = new TreeMap<>(Map.of("slot", index, "file", slot.fileId(),
                "code", "CONFIG_FIELD", "key", KEY, "ordinal", fields.size(), "start", start, "end", end,
                "state", state, "reason", reason));
        String value = null;
        switch (state) {
            case "KNOWN" -> {
                require("DIRECT".equals(reason) && frame.get("value") instanceof String && fields.isEmpty());
                value = (String) frame.get("value");
                expected.put("value", value);
            }
            case "UNKNOWN" -> require(UNKNOWN.contains(reason));
            case "RESTRICTED" -> require("PRIVATE".equals(reason));
            case "CONFLICT" -> require("DUPLICATE".equals(reason));
            default -> throw new IOException();
        }
        issue = value == null ? ConfigIssue.valueOf(reason) : null;
        fields.add(new Field(KEY, fields.size(), ProjectionState.valueOf(state), value, start, end));
        return expected;
    }

    int count() {
        return fields.size();
    }

    FileFingerprint finish() throws IOException {
        SourceText text = SourceText.decode(slot.content());
        String original = fields.isEmpty() ? "" : UTF_8.decode(slot.content()).toString();
        for (Field field : fields) {
            require((fields.size() > 1) == (field.state() == ProjectionState.CONFLICT));
            text.range(field.startUtf16(), field.endUtf16());
            verify(original, field);
        }
        return FileFingerprint.project(text, fields, issue);
    }

    /**
     * 只允许完整单行声明的键和值作证。公开值必须能直接从本次私有副本对应区间复核
     */
    private void verify(String text, Field field) throws IOException {
        int start = field.startUtf16();
        int end = field.endUtf16();
        String line = text.substring(start, end);
        require(line.indexOf('\n') < 0 && line.indexOf('\r') < 0);
        int from = start;
        while (from > 0 && " \t\f".indexOf(text.charAt(from - 1)) >= 0) {
            from--;
        }
        // 显式键标记不属于叶声明，仍须验证其前方的行首或映射分隔符
        boolean explicit = "YAML".equals(slot.kind()) && from > 0 && from < start && text.charAt(from - 1) == '?';
        if (explicit) {
            from--;
            while (from > 0 && " \t".indexOf(text.charAt(from - 1)) >= 0) {
                from--;
            }
        }
        boolean inline = from > 0 && "{,".indexOf(text.charAt(from - 1)) >= 0;
        require(inline || lineStart(text, from));
        String value;
        if ("PROPERTIES".equals(slot.kind())) {
            require(!inline && (end == text.length() || newline(text.charAt(end))));
            Matcher declaration = PROPERTY.matcher(line);
            require(declaration.matches());
            value = declaration.group(1);
        } else {
            int next = end;
            while (next < text.length() && " \t".indexOf(text.charAt(next)) >= 0) {
                next++;
            }
            boolean comment = next < text.length() && text.charAt(next) == '#'
                    && (next > end || line.endsWith("'") || line.endsWith("\""));
            require(next == text.length() || newline(text.charAt(next)) || comment
                    || inline && "},".indexOf(text.charAt(next)) >= 0);
            // 省略冒号只可能是行内空值，或独立的显式空键
            boolean bare = line.indexOf(':') < 0;
            if (bare) {
                require(inline ? next < text.length() && "},".indexOf(text.charAt(next)) >= 0
                        : explicit && (next == text.length() || comment));
            } else {
                require(inline || !explicit);
            }
            Matcher declaration = (bare ? BARE_KEY : YAML_KEY).matcher(line);
            require(declaration.matches());
            String key = declaration.group(2);
            require(KEY.equals(yamlPath.qualified(text, from, start, key)));
            value = bare ? "" : declaration.group(3);
            if (value.length() >= 2 && (value.startsWith("\"") || value.startsWith("'"))
                    && value.charAt(0) == value.charAt(value.length() - 1)) {
                value = value.substring(1, value.length() - 1);
            }
        }
        // 冲突按整份文件判断，其余状态必须与已定位的原文相符
        if (field.state() == ProjectionState.KNOWN) {
            require(value.equals(field.publicValue()));
        } else if (field.state() != ProjectionState.CONFLICT) {
            require(issue == FileFingerprint.restriction(value));
        }
    }

    private static boolean lineStart(String text, int index) {
        return index == 0 || index == 1 && text.charAt(0) == '\uFEFF' || newline(text.charAt(index - 1));
    }

    private static boolean newline(char current) {
        return current == '\n' || current == '\r';
    }

    private static void require(boolean valid) throws IOException {
        if (!valid) {
            throw new IOException();
        }
    }
}
