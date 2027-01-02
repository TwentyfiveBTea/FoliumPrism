package io.foliumprism.configuration;

import io.foliumprism.configuration.Settings.Source;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 验证各层按键继承、单位规范化与来源的不可变快照
 */
class SettingsTest {

    @Test
    void overlaysEachKeyAndFreezesTheWinningSource() {
        Map<String, String> runtime = new HashMap<>(Map.of("budget.max-files", "7"));
        Settings settings = Settings.merge(
                Map.of("budget.mode", "auto", "budget.max-files", "9", "budget.max-temp-size", "12MiB"),
                Map.of("budget.max-files", "8", "budget.max-temp-size", "2GiB"), runtime);
        runtime.clear();
        assertEquals(Map.of("budget.mode", "auto", "budget.max-files", "7",
                "budget.max-temp-size", "2147483648"), settings.values());
        assertEquals(Map.of("budget.mode", Source.GLOBAL, "budget.max-files", Source.RUNTIME,
                "budget.max-temp-size", Source.WORKSPACE), settings.sources());
        assertThrows(UnsupportedOperationException.class, () -> settings.values().clear());
        assertThrows(UnsupportedOperationException.class, () -> settings.sources().clear());
    }

    @Test
    void rejectsInvalidOrOverflowingOptionsEvenWhenShadowed() {
        for (Map<String, String> invalid : List.of(
                Map.of("budget.mode", "skip"), Map.of("output.naming", "path"),
                Map.of("budget.worker", "1"), Map.of("budget.max-files", "1MiB"),
                Map.of("budget.max-entries", "0"), Map.of("budget.max-records", "-5"),
                Map.of("budget.max-relations", "1e9"), Map.of("budget.max-repos", "+5"),
                Map.of("budget.max-temp-size", "8GB"), Map.of("budget.max-input-size", "1.5MiB"),
                Map.of("budget.max-package-size", "8589934592GiB"),
                Map.of("budget.timeout-ms", "9223372036854775808"))) {
            assertThrows(IllegalArgumentException.class, () -> Settings.merge(invalid,
                    Map.of(), Map.of("budget.mode", "auto", "output.naming", "uuid")), invalid::toString);
        }
        assertThrows(IllegalArgumentException.class,
                () -> new Settings(Map.of("budget.mode", "custom"), Map.of()));
    }

    @Test
    void readsOneBoundedDocumentWithTypedFields() {
        Settings settings = Settings.parse("""
                version: 1
                budget:
                  mode: conservative
                  max-repos: 1
                  max-entries: 34
                  max-files: 12
                  max-records: 16
                  max-relations: 25
                  max-input-size: 145B
                  max-temp-size: '10KiB'
                  max-package-size: 1MiB
                  timeout-ms: 5000
                output: {naming: uuid}
                """.getBytes(UTF_8));
        assertEquals(11, settings.values().size());
        assertEquals("145", settings.values().get("budget.max-input-size"));
        assertEquals("10240", settings.values().get("budget.max-temp-size"));
        assertEquals("1048576", settings.values().get("budget.max-package-size"));
        assertTrue(settings.sources().values().stream().allMatch(Source.GLOBAL::equals));
    }

    @Test
    void refusesMalformedDocumentsWithoutDisclosingInput() {
        for (String yaml : List.of("", "{}", "version: 2", "version: '1'", "version: 1\nversion: 1",
                "version: 1\nsecret: xyz", "version: 1\nbudget: {secret: xyz}",
                "version: 1\nbudget: {mode: auto, mode: custom}", "version: 1\nbudget: {}\nbudget: {}",
                "version: 1\n---\nversion: 1", "version: 1\nbudget: [xyz]", "version: 1\nbudget: {mode: null}",
                "version: 1\nbudget: {max-files: '1'}", "version: 1\nbudget: {mode: !abc auto}",
                "version: 1\nbudget: &values {mode: auto}", "version: 1\noutput: {<<: {naming: uuid}}",
                "version: 1\noutput: {naming: *xyz}", "version: 1\noutput: {naming: xyz",
                "version: 1\n# " + "x".repeat(65536))) {
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> Settings.parse(yaml.getBytes(UTF_8)));
            assertFalse(failure.getMessage().contains("xyz"));
            assertNull(failure.getCause());
        }
        assertThrows(IllegalArgumentException.class, () -> Settings.parse(new byte[]{(byte) 0xff}));
    }

    @Test
    void invalidRuntimeEntriesFailAsConfigurationErrors() {
        Map<String, String> runtime = new HashMap<>();
        runtime.put("budget.mode", null);
        assertThrows(IllegalArgumentException.class, () -> Settings.merge(Map.of(), Map.of(), runtime));
        runtime.clear();
        runtime.put(null, "value");
        assertThrows(IllegalArgumentException.class, () -> Settings.merge(Map.of(), Map.of(), runtime));
    }
}
