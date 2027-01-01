package io.foliumprism.worker.config;

import io.foliumprism.worker.config.ConfigProjection.Field;
import io.foliumprism.worker.config.exception.ConfigRejection;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 单个输入槽位的临时解析上下文。原文和未核准的值不随响应保留
 */
final class ConfigSource {

    static final String NAME = "spring.application.name";
    private static final int FILE_BYTES = 256 * 1024;
    private static final int SCALAR_BYTES = 8 * 1024;
    private static final int MAX_DEPTH = 16;
    private static final int MAX_KEYS = 2048;

    private static final Pattern OVERLAY = Pattern.compile(
            "spring\\.(?:profiles|config\\.(?:activate|import|location|additional[-_]?location|name|"
                    + "use[-_]?legacy[-_]?processing|on[-_]?not[-_]?found))(?:\\z|\\.|\\[)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PRIVATE = Pattern.compile(
            "(?i)^(?:[0-9]{1,3}\\.){3}[0-9]{1,3}\\z|password|passwd|pwd|secret|token|credential|authorization|cookie|"
                    + "user[-_. ]?name|(?:api|access|private)[-_. ]?key");

    private final String text;
    private final Runnable check;
    private final List<Field> fields = new ArrayList<>();
    private int keys;

    ConfigSource(ByteBuffer bytes, Runnable check) {
        this.check = check;
        check();
        if (bytes.remaining() > FILE_BYTES) {
            throw reject("LIMIT");
        }
        try {
            text = UTF_8.newDecoder().decode(bytes.asReadOnlyBuffer()).toString();
        } catch (CharacterCodingException invalid) {
            throw reject("INVALID");
        }
    }

    String text() {
        return text;
    }

    void check() {
        check.run();
    }

    void depth(int level) {
        if (level > MAX_DEPTH) {
            throw reject("LIMIT");
        }
    }

    void key(String name) {
        check();
        if (++keys > MAX_KEYS) {
            throw reject("LIMIT");
        }
        scalar(name);
    }

    void scalar(String value) {
        if (value.length() > SCALAR_BYTES || value.getBytes(UTF_8).length > SCALAR_BYTES) {
            throw reject("LIMIT");
        }
    }

    static boolean isOverlay(String key) {
        return OVERLAY.matcher(key).lookingAt();
    }

    ConfigRejection reject(String problem) {
        return new ConfigRejection(problem);
    }

    void value(String value, int start, int end) {
        scalar(value);
        if (PRIVATE.matcher(value).find()) {
            fields.add(new Field(fields.size(), "RESTRICTED", null, start, end, "PRIVATE"));
        } else if (Field.isName(value)) {
            fields.add(new Field(fields.size(), "KNOWN", value, start, end, "DIRECT"));
        } else {
            fields.add(new Field(fields.size(), "UNKNOWN", null, start, end, unresolved(value)));
        }
    }

    /**
     * 仅报告引用形态，不求值、不展开默认值，也不查询宿主的环境或远程配置
     */
    private static String unresolved(String value) {
        if (value.isEmpty()) {
            return "EMPTY";
        }
        int reference = value.indexOf("${");
        if (reference >= 0) {
            int close = value.indexOf('}', reference + 2);
            if (close < 0) {
                return "UNSUPPORTED";
            }
            if (value.indexOf("${", reference + 2) >= 0) {
                return "NESTED";
            }
            int separator = value.indexOf(':', reference + 2);
            return separator >= 0 && separator < close ? "DEFAULT" : "REFERENCE";
        }
        return value.contains("#{") ? "DYNAMIC" : "UNSUPPORTED";
    }

    ConfigProjection finish() {
        check();
        if (fields.size() > 1) {
            fields.replaceAll(field -> new Field(field.ordinal(), "CONFLICT", null,
                    field.start(), field.end(), "DUPLICATE"));
        }
        return new ConfigProjection(fields, null);
    }
}
