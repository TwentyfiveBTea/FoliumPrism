package io.foliumprism.worker.config;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 从工作进程的公开投影检查 properties 声明位置及拒绝边界
 */
class PropertiesConfigTest {

    @Test
    void locatesDirectKeyAfterBomCommentsAndSupplementaryCharacters() {
        String text = "\uFEFF#😀\r\n\tspring\\.application.name :\fcatalog\r\n ! spring.application.name=ignored";
        ConfigProjection result = read(text);
        assertNull(result.problem());
        assertEquals(1, result.fields().size());
        ConfigProjection.Field field = result.fields().getFirst();
        assertEquals("catalog", field.publicValue());
        assertEquals(7, field.start());
        assertEquals("spring\\.application.name :\fcatalog", text.substring(field.start(), field.end()));
    }

    @Test
    void acceptsOnlyPropertiesWhitespaceAndSeparators() {
        for (String separator : List.of("=", ":", "\t", " \f =\t", "\f:\t")) {
            ConfigProjection result = read("spring.application.name" + separator + "products");
            assertNull(result.problem());
            assertEquals("products", result.fields().getFirst().publicValue());
        }
        reject("=value\nspring.application.name=products", "INVALID");
    }

    @Test
    void retainsRepeatedNamesAndPositionsWithoutChoosingEvenIdenticalValues() {
        String first = "spring.application.name\tfirst";
        String second = "spring.application\\.name=first";
        String third = "spring.application.name:second";
        String text = "other.key=value\r" + first + "\r\n  " + second + "\n" + third;
        ConfigProjection result = read(text);
        assertNull(result.problem());
        assertEquals(List.of(first, second, third), result.fields().stream()
                .map(field -> text.substring(field.start(), field.end())).toList());
        for (ConfigProjection.Field field : result.fields()) {
            assertEquals("CONFLICT", field.state());
            assertNull(field.publicValue());
            assertEquals("DUPLICATE", field.reason());
        }
    }

    @Test
    void ignoresUnrelatedValuesAndDoesNotStripInlineCommentsOrTrailingSpaces() {
        ConfigProjection absent = read("key=spring.application.name=hidden\n#spring.application.name=hidden");
        assertNull(absent.problem());
        assertTrue(absent.fields().isEmpty());
        for (String suffix : List.of(" ", " #inline", "!inline")) {
            ConfigProjection.Field field = read("spring.application.name=products" + suffix).fields().getFirst();
            assertNull(field.publicValue());
        }
    }

    @Test
    void rejectsContinuationAndUnsupportedEscapesBeforeSelectingAName() {
        for (String input : List.of("other=value\\\r\nspring.application.name=hidden",
                "spring.application.name=first\\\nsecond", "spring.application.name=\\u0061",
                "spring.applic\\ation.name=second\nspring.application.name=first")) {
            reject(input, "UNSUPPORTED");
        }
    }

    @Test
    void skipsEscapedOrdinaryValuesWithoutLosingTheNextDeclaration() {
        for (String value : List.of("C:\\\\project\\\\", "\\u0041", "before\\tafter", "\\\\uXYZ")) {
            ConfigProjection result = read("other=" + value + "\nspring.application.name=products");
            assertNull(result.problem());
            assertEquals("products", result.fields().getFirst().publicValue());
        }
        reject("other=\\u00X1\nspring.application.name=products", "INVALID");
        reject("other=\\u041\nspring.application.name=products", "INVALID");
    }

    @Test
    void permitsOrdinaryKeysUnderTheConfigPrefix() {
        ConfigProjection result = read("spring.config.example=true\nspring.application.name=products");
        assertNull(result.problem());
        assertEquals("products", result.fields().getFirst().publicValue());
    }

    @Test
    void rejectsOverlaysBeforeOrAfterDirectNames() {
        for (String marker : List.of("#---", "!---", "spring.profiles=blue", "spring.profiles.active=blue",
                "spring.config.activate.on-profile=blue", "spring.config.import[0]=extra",
                "spring.config.location=extra", "spring.config.additional-location=extra", "spring.config.import=optional:classpath:extra")) {
            reject("spring.application.name=products\n" + marker, "OVERLAY");
            reject(marker + "\nspring.application.name=products", "OVERLAY");
        }
    }

    @Test
    void rejectsDuplicateUnpublishedKeysAfterUnescapingDots() {
        reject("spring.application.name=products\nother\\.key=first\nother.key=second", "DUPLICATE");
    }

    @Test
    void countsUnpublishedKeysAndLimitsScalarBytesIncludingMultibyteText() {
        StringBuilder text = new StringBuilder("spring.application.name=products\n");
        for (int index = 1; index < 2048; index++) {
            text.append("unused").append(index).append("=1\n");
        }
        assertNull(read(text.toString()).problem());
        reject(text.append("extra=2").toString(), "LIMIT");
        String boundary = "other=" + "甲".repeat(2730) + "ab";
        assertNull(read(boundary).problem());
        reject(boundary + "c", "LIMIT");
        reject("k".repeat(8193) + "=value", "LIMIT");
    }

    private static void reject(String input, String problem) {
        ConfigProjection result = read(input);
        assertEquals(problem, result.problem());
        assertTrue(result.fields().isEmpty());
    }

    private static ConfigProjection read(String text) {
        return ConfigProjection.read("PROPERTIES", ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8)), () -> {});
    }
}
