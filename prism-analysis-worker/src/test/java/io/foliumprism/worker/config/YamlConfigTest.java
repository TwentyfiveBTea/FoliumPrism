package io.foliumprism.worker.config;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 在配置投影入口核对 YAML 文件边界、可见字段和原文定位
 */
class YamlConfigTest {

    private static final String NAME = "spring:\r\n  application:\r\n    name: products\r\n";

    @Test
    void distinguishesUnrelatedNestedKeysFromConfigurationImports() {
        String prefix = "spring:\n  application.name: products\n  config:\n    ";
        ConfigProjection result = read(prefix + "example: true");
        assertNull(result.problem());
        assertEquals("products", result.fields().getFirst().publicValue());
        reject("OVERLAY", prefix + "import: [other.yml]");
    }

    @Test
    void projectsOnlyTheLeafDeclarationInF16() {
        ConfigProjection result = read(NAME);
        assertNull(result.problem());
        ConfigProjection.Field field = result.fields().getFirst();
        assertEquals("products", field.publicValue());
        assertEquals(29, field.start());
        assertEquals(43, field.end());
    }

    @Test
    void keepsBothF16ConflictLocationsAndRejectsTheOverlay() {
        String duplicate = NAME + "    name: catalog\r\n";
        ConfigProjection result = read(duplicate);
        assertNull(result.problem());
        assertEquals(2, result.fields().size());
        for (ConfigProjection.Field field : result.fields()) {
            assertEquals("CONFLICT", field.state());
            assertNull(field.publicValue());
        }
        ConfigProjection.Field second = result.fields().getLast();
        assertEquals("name: catalog", duplicate.substring(second.start(), second.end()));
        reject("OVERLAY", NAME + "---\r\nspring:\r\n  config:\r\n    activate:\r\n"
                + "      on-profile: other\r\n  application:\r\n    name: catalog\r\n");
    }

    @Test
    void usesOriginalUtf16OffsetsForQuotedAndEmptyValues() {
        String text = "\uFEFF#😀\r\n\"spring.application.name\" : 'products'   # ignored\r\n";
        ConfigProjection.Field field = read(text).fields().getFirst();
        assertEquals(6, field.start());
        assertEquals("\"spring.application.name\" : 'products'", text.substring(field.start(), field.end()));
        assertEquals("products", field.publicValue());
        String empty = "spring.application.name:   # empty\nother: ignored";
        ConfigProjection.Field missing = read(empty).fields().getFirst();
        assertEquals("EMPTY", missing.reason());
        assertEquals("spring.application.name:", empty.substring(missing.start(), missing.end()));
    }

    @Test
    void excludesWhitespaceAndCommentsFromEmptyKeyEvidence() {
        String key = "spring.application.name";
        for (String text : new String[]{"? " + key + "  # note", "{" + key + "  }", "{? " + key + "  }"}) {
            ConfigProjection.Field field = read(text).fields().getFirst();
            assertEquals("EMPTY", field.reason());
            assertEquals(key, text.substring(field.start(), field.end()));
        }
    }

    @Test
    void inspectsUnrelatedCollectionsWithoutProjectingTheirContents() {
        String other = "options: [{spring.application.name: skipped}, true]\n";
        ConfigProjection result = read(other + "spring.application:\n  name: \"products\"");
        assertNull(result.problem());
        assertEquals(1, result.fields().size());
        assertEquals("products", result.fields().getFirst().publicValue());
        reject("DUPLICATE", NAME + "options: [{a: x, a: y}]");
        reject("DUPLICATE", NAME + "spring:\n  other: x");
    }

    @Test
    void rejectsUnsafeEventsEvenAfterAValidDeclaration() {
        for (String suffix : new String[]{"a: &v text", "a: *v", "a: !custom text", "a: !custom []",
                "a: !!str text", "a: {<<: {key: x}}", "a: [&v 1, *v]"}) {
            reject("UNSAFE", NAME + suffix);
        }
        reject("INVALID", NAME + "a: [");
        reject("INVALID", NAME + "a: \"\\UFFFFFFFF\"");
    }

    @Test
    void rejectsConditionalOrImportedNamesWithoutReadingExternalValues() {
        reject("OVERLAY", NAME + "spring.profiles: other");
        reject("OVERLAY", NAME + "spring.config.import: optional:file:other.yml");
        reject("OVERLAY", "spring:\n  config:\n    activate:\n      on-profile: other\n"
                + "  application:\n    name: products");
    }

    @Test
    void rejectsDeclarationsThatCannotBeVerifiedAsSingleLineLiterals() {
        for (String value : new String[]{"|\n  products", ">\n  products", "one\n  two",
                "\"one\\x32\"", "'one''two'", "[products]", "{value: products}"}) {
            reject("UNSUPPORTED", "spring.application.name: " + value);
        }
        reject("UNSUPPORTED", "spring: {application: {\nname: products}}");
        reject("UNSUPPORTED", "\"spring.application.na\\x6de\": products");
        reject("UNSUPPORTED", "\"spr\\x69ng\":\n  application.name: products");
    }

    @Test
    void equivalentInlineMappingsKeepLeafCoordinates() {
        for (String text : new String[]{"spring: {application: {name: products}}",
                "{spring.application.name: products}", "spring:\n  application: {name: products, other: value}"}) {
            ConfigProjection.Field field = read(text).fields().getFirst();
            assertEquals("products", field.publicValue());
            assertTrue(text.substring(field.start(), field.end()).endsWith("name: products"));
        }
    }

    @Test
    void onlyQuotedScalarsCanUseNamesReservedForNonStringTypes() {
        for (String value : new String[]{"null", "true", "0123"}) {
            reject("UNSUPPORTED", "spring.application.name: " + value);
            assertEquals(value, read("spring.application.name: '" + value + "'").fields().getFirst().publicValue());
        }
    }

    @Test
    void limitsDepthKeysAndScalarBytesOutsideTheProjection() {
        assertNull(read("a: " + "[".repeat(15) + "1" + "]".repeat(15)).problem());
        reject("LIMIT", "a: " + "[".repeat(16) + "1" + "]".repeat(16));
        reject("LIMIT", NAME + "hidden: " + "é".repeat(4097));
        StringBuilder keys = new StringBuilder();
        for (int index = 0; index < 2048; index++) {
            keys.append("k").append(index).append(": x\n");
        }
        assertNull(read(keys.toString()).problem());
        reject("LIMIT", keys + "extra: x");
    }

    private static void reject(String problem, String text) {
        ConfigProjection result = read(text);
        assertEquals(problem, result.problem());
        assertTrue(result.fields().isEmpty());
    }

    private static ConfigProjection read(String text) {
        return ConfigProjection.read("YAML", ByteBuffer.wrap(text.getBytes(UTF_8)), () -> {});
    }
}
