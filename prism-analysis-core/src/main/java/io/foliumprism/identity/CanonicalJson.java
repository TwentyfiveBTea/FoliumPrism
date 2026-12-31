package io.foliumprism.identity;

import io.foliumprism.api.task.enums.ResourceLimit;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.StreamWriteConstraints;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.json.JsonWriteFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.BufferOverflowException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 稳定标识共用的受限规范 JSON 编码，保留原文、数组顺序和空值
 *
 * <p>只处理字符串键的 Map、List、字符串、布尔、安全整数及 null
 * 明确属于集合的字段由调用方在编码前排序
 */
public final class CanonicalJson {

    private static final long MAX_INTEGER = 9_007_199_254_740_991L;
    private static final int MAX_DEPTH = 48;
    private static final int MAX_STRING_BYTES = 128 * 1024;
    private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
                    .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(MAX_DEPTH)
                            .maxStringLength(MAX_STRING_BYTES).maxNameLength(MAX_STRING_BYTES).build())
                    .streamWriteConstraints(StreamWriteConstraints.builder().maxNestingDepth(MAX_DEPTH).build())
                    .build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(JsonWriteFeature.COMBINE_UNICODE_SURROGATES_IN_UTF8)
            .disable(JsonWriteFeature.ESCAPE_FORWARD_SLASHES, JsonWriteFeature.WRITE_HEX_UPPER_CASE)
            .build();

    private CanonicalJson() {}

    /**
     * 解析单帧 UTF-8 文档，允许空白和非规范键序，禁止 BOM、重复键和额外根值
     *
     * @param document 完整文档字节
     * @return 校验后的 JSON 值，字面量 null 返回 null
     * @throws IllegalArgumentException 格式错误或超出单帧、深度、字符串及安全整数限制
     */
    public static Object parse(byte[] document) {
        if (document.length > ResourceLimit.FRAME_BYTES.maximum()) {
            throw new IllegalArgumentException("JSON 文档超过单帧上限");
        }
        try {
            String text = UTF_8.newDecoder().decode(ByteBuffer.wrap(document)).toString();
            Object value = JSON.readValue(text, Object.class);
            encode(value, OutputStream.nullOutputStream());
            return value;
        } catch (CharacterCodingException | JacksonException error) {
            throw new IllegalArgumentException("无效的 UTF-8 JSON 文档");
        }
    }

    /**
     * 生成无 BOM、无额外空白的规范 UTF-8 字节
     *
     * @param value 受限 JSON 值
     * @return 完整编码
     * @throws IllegalArgumentException 值不满足规范约束
     */
    public static byte[] bytes(Object value) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        encode(value, output);
        return output.toByteArray();
    }

    /**
     * 统计规范负载长度，达到上限仍允许完整写入，超出立即停止并返回负一
     * 仅使用编码器的流式缓冲区，不为计量分配整份文档副本
     */
    public static long sizeWithin(Object value, long limit) {
        class Counter extends OutputStream {

            private long size;

            @Override
            public void write(int value) {
                count(1);
            }

            @Override
            public void write(byte[] bytes, int offset, int length) {
                count(length);
            }

            private void count(int length) {
                if (length > limit - size) {
                    throw new BufferOverflowException();
                }
                size += length;
            }
        }
        Counter counter = new Counter();
        try {
            encode(value, counter);
            return counter.size;
        } catch (BufferOverflowException exceeded) {
            return -1;
        }
    }

    /**
     * 流式计算规范 JSON 值的 SHA-256 摘要
     *
     * @param value 受限 JSON 值
     * @return 64 位小写十六进制摘要
     * @throws IllegalArgumentException 值不满足规范约束
     */
    public static String hash(Object value) {
        MessageDigest digest = sha256();
        encode(value, new DigestOutputStream(OutputStream.nullOutputStream(), digest));
        return HexFormat.of().formatHex(digest.digest());
    }

    /**
     * 直接对缓冲区剩余的原始字节计算 SHA-256，不改变调用方的读取位置
     *
     * @param bytes 非空引用的原始字节缓冲区
     * @return 64 位小写十六进制摘要
     */
    public static String raw(ByteBuffer bytes) {
        MessageDigest digest = sha256();
        digest.update(bytes.asReadOnlyBuffer());
        return HexFormat.of().formatHex(digest.digest());
    }

    /**
     * 按元素的规范字节去重并升序排列
     *
     * @param <T> 元素类型
     * @param values 允许重复的集合字段，元素须为受限 JSON 值
     * @return 排序后的只读列表
     * @throws IllegalArgumentException 值不满足规范约束
     */
    public static <T> List<T> sortedSet(List<T> values) {
        return sorted(values, false);
    }

    /**
     * 按元素的规范字节升序排列，保留输入唯一性校验
     *
     * @param <T> 元素类型
     * @param values 不允许重复的集合字段，元素须为受限 JSON 值
     * @return 排序后的只读列表
     * @throws IllegalArgumentException 规范元素重复或值不满足规范约束
     */
    public static <T> List<T> sortedUnique(List<T> values) {
        return sorted(values, true);
    }

    private static <T> List<T> sorted(List<T> values, boolean unique) {
        Map<byte[], T> sorted = new TreeMap<>(Arrays::compareUnsigned);
        for (T value : values) {
            byte[] key = bytes(value);
            if (unique && sorted.containsKey(key)) {
                throw new IllegalArgumentException("集合元素重复");
            }
            sorted.putIfAbsent(key, value);
        }
        return Collections.unmodifiableList(new ArrayList<>(sorted.values()));
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("缺少 SHA-256 算法", error);
        }
    }

    private static void encode(Object value, OutputStream output) {
        try (JsonGenerator generator = JSON.createGenerator(output)) {
            write(value, generator);
        } catch (JacksonException error) {
            throw new IllegalArgumentException("JSON 编码超限或格式错误");
        }
    }

    /**
     * 逐层按无符号 UTF-16 码元排序对象键，避免映射器自动转换键或序列化任意对象
     */
    private static void write(Object value, JsonGenerator generator) {
        switch (value) {
            case null -> generator.writeNull();
            case Boolean flag -> generator.writeBoolean(flag);
            case String text -> generator.writeString(validate(text));
            case Number number -> generator.writeNumber(integer(number));
            case List<?> array -> {
                generator.writeStartArray();
                for (Object item : array) {
                    write(item, generator);
                }
                generator.writeEndArray();
            }
            case Map<?, ?> object -> {
                Map<String, Object> sorted = new TreeMap<>();
                for (Map.Entry<?, ?> entry : object.entrySet()) {
                    if (!(entry.getKey() instanceof String key) || sorted.containsKey(key)) {
                        throw new IllegalArgumentException("对象键须为唯一字符串");
                    }
                    sorted.put(validate(key), entry.getValue());
                }
                generator.writeStartObject();
                sorted.forEach((key, item) -> {
                    generator.writeName(key);
                    write(item, generator);
                });
                generator.writeEndObject();
            }
            default -> throw new IllegalArgumentException("不支持的规范 JSON 类型");
        }
    }

    private static String validate(String text) {
        if (text.length() > MAX_STRING_BYTES || !UTF_8.newEncoder().canEncode(text)
                || text.length() > MAX_STRING_BYTES / 3 && text.getBytes(UTF_8).length > MAX_STRING_BYTES) {
            throw new IllegalArgumentException("JSON 字符串超限或含未配对代理项");
        }
        return text;
    }

    private static long integer(Number number) {
        if (number instanceof Byte || number instanceof Short || number instanceof Integer
                || number instanceof Long || number instanceof BigInteger big && big.bitLength() <= 53) {
            long value = number.longValue();
            if (value >= -MAX_INTEGER && value <= MAX_INTEGER) {
                return value;
            }
        }
        throw new IllegalArgumentException("仅允许安全范围内的整数");
    }
}
