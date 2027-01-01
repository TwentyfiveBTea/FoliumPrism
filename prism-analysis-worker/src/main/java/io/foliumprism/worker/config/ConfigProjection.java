package io.foliumprism.worker.config;

import io.foliumprism.worker.config.exception.ConfigRejection;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 单个配置槽位的白名单投影，只有通过核验的直接名称可以离开工作进程
 * 空列表表示没有目标字段，文件级问题则禁止输出任何已解析片段
 */
public record ConfigProjection(List<Field> fields, String problem) {

    private static final Set<String> PROBLEMS = Set.of("INVALID", "UNSUPPORTED", "OVERLAY", "UNSAFE",
            "DUPLICATE", "LIMIT");

    /**
     * 只消费本槽位的只读字节。解析失败时丢弃整份中间结果，取消信号继续传播
     */
    public static ConfigProjection read(String kind, ByteBuffer bytes, Runnable check) {
        try {
            ConfigSource source = new ConfigSource(bytes, check);
            switch (kind) {
                case "PROPERTIES" -> PropertiesConfig.parse(source);
                case "YAML" -> YamlConfig.parse(source);
                default -> throw source.reject("UNSUPPORTED");
            }
            return source.finish();
        } catch (ConfigRejection failure) {
            return new ConfigProjection(List.of(), failure.reason());
        }
    }

    public ConfigProjection {
        fields = List.copyOf(fields);
        if (problem != null && (!fields.isEmpty() || !PROBLEMS.contains(problem))) {
            throw new IllegalArgumentException("配置问题无效");
        }
        int end = 0;
        for (int index = 0; index < fields.size(); index++) {
            Field field = fields.get(index);
            if (field.ordinal() != index || field.start() < end) {
                throw new IllegalArgumentException("配置来源顺序无效");
            }
            end = field.end();
        }
    }

    /**
     * 仅对应 spring.application.name，区间从本行键开始，按原文件 UTF-16 码元计数
     */
    public record Field(int ordinal, String state, String publicValue, int start, int end, String reason) {

        private static final Pattern NAME = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9._-]{0,8191}");

        static boolean isName(String value) {
            return NAME.matcher(value).matches();
        }

        public Field {
            boolean valid = switch (state) {
                case "KNOWN" -> "DIRECT".equals(reason) && publicValue != null
                        && NAME.matcher(publicValue).matches() && publicValue.length() <= end - start;
                case "UNKNOWN" -> publicValue == null && Set.of("REFERENCE", "DEFAULT", "NESTED",
                        "DYNAMIC", "EMPTY", "UNSUPPORTED").contains(reason);
                case "RESTRICTED" -> publicValue == null && "PRIVATE".equals(reason);
                case "CONFLICT" -> publicValue == null && "DUPLICATE".equals(reason);
                default -> false;
            };
            if (!valid || start < 0 || start >= end || ordinal < 0) {
                throw new IllegalArgumentException("配置字段无效");
            }
        }

        @Override
        public String toString() {
            return "Field[" + state + "]";
        }
    }
}
