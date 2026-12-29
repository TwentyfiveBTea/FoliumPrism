package io.foliumprism.exchange;

import com.networknt.schema.serialization.JsonMapperFactory;
import org.junit.jupiter.api.Test;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.exc.StreamConstraintsException;
import tools.jackson.core.exc.StreamReadException;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.exc.MismatchedInputException;
import tools.jackson.databind.json.JsonMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 用小限额验证 Jackson 的输入边界，并复核校验器使用的树模型。
 */
class JacksonCompatibilityTest {

    private final JsonMapper mapper = JsonMapper.builder(JsonFactory.builder()
                    .streamReadConstraints(StreamReadConstraints.builder()
                            .maxDocumentLength(128)
                            .maxNestingDepth(3)
                            .maxStringLength(32)
                            .maxNumberLength(8)
                            .build())
                    .build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    @Test
    void preservesNullMissingAndExactNumbersAcrossTreeConversions() {
        ObjectMapper schemaMapper = JsonMapperFactory.getInstance();
        JsonNode node = schemaMapper.readTree("""
                {"name":"示例","value":0.12345678901234567891,"note":null}
                """);

        assertTrue(node.path("note").isNull());
        assertTrue(node.path("other").isMissingNode());
        assertEquals(new BigDecimal("0.12345678901234567891"), node.get("value").decimalValue());
        record Sample(String name, BigDecimal value, String note) {}
        Sample sample = mapper.treeToValue(node, Sample.class);
        assertEquals(new Sample("示例", new BigDecimal("0.12345678901234567891"), null), sample);
        assertEquals(node, mapper.valueToTree(sample));
        assertEquals(node, schemaMapper.readTree(mapper.writeValueAsBytes(node)));
    }

    @Test
    void keepsJsonLinesIndependentEvenAfterMalformedRecords() throws IOException {
        BufferedReader lines = new BufferedReader(
                new StringReader("{\"id\":1}\r\n{\"id\":\n2}\n{} {}\n{\"id\":3}"));
        assertEquals(1, mapper.readTree(lines.readLine()).get("id").intValue());
        assertThrows(StreamReadException.class, () -> mapper.readTree(lines.readLine()));
        assertThrows(StreamReadException.class, () -> mapper.readTree(lines.readLine()));
        assertThrows(MismatchedInputException.class, () -> mapper.readTree(lines.readLine()));
        assertEquals(3, mapper.readTree(lines.readLine()).get("id").intValue());
        assertNull(lines.readLine());
    }

    @Test
    void rejectsDuplicateFieldsAtTheSecondOccurrence() {
        StreamReadException error = assertThrows(StreamReadException.class,
                () -> mapper.readTree("{\"id\":1,\n\"id\":2}"));
        assertEquals(2, error.getLocation().getLineNr());
        assertEquals(5, error.getLocation().getColumnNr());
    }

    @Test
    void enforcesDocumentDepthStringAndNumberLimits() {
        assertEquals(12345678, mapper.readTree("[[[12345678]]]").at("/0/0/0").intValue());
        assertEquals("文".repeat(32), mapper.readTree("\"" + "文".repeat(32) + "\"").stringValue());
        assertEquals(0, mapper.readTree((" ".repeat(127) + "0").getBytes(UTF_8)).intValue());
        assertThrows(StreamConstraintsException.class, () -> mapper.readTree((" ".repeat(128) + "0").getBytes(UTF_8)));
        assertThrows(StreamConstraintsException.class, () -> mapper.readTree("[[[[0]]]]"));
        assertThrows(StreamConstraintsException.class, () -> mapper.readTree("\"" + "文".repeat(33) + "\""));
        assertThrows(StreamConstraintsException.class, () -> mapper.readTree("123456789"));
    }
}
