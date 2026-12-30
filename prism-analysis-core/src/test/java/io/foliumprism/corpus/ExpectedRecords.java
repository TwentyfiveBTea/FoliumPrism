package io.foliumprism.corpus;

import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 逐行读取测试标准答案。拒绝重复字段、缺失字段或同一行的多个值，避免读入不完整的预期。
 */
final class ExpectedRecords {

    private static final JsonMapper JSON = JsonMapper.builder()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                    DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                    DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES)
            .build();

    private ExpectedRecords() {}

    static <T> List<T> read(String name, Class<T> type) throws IOException {
        byte[] bytes = E01Corpus.resource("expected/" + name);
        String content = UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        if (!content.endsWith("\n") || content.contains("\r")) {
            throw new IOException(name + " 每行必须以 LF 结束");
        }
        List<T> rows = new ArrayList<>();
        for (String line : content.lines().toList()) {
            String location = name + " 第 " + (rows.size() + 1) + " 行";
            if (!line.stripLeading().startsWith("{")) {
                throw new IOException(location + " 应为 JSON 对象");
            }
            try {
                rows.add(JSON.readValue(line, type));
            } catch (JacksonException failure) {
                throw new IOException(location + " 与预期字段不符", failure);
            }
        }
        return rows;
    }
}
