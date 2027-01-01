package io.foliumprism.worker.config;

import io.foliumprism.worker.config.ConfigProjection.Field;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ConfigProjectionTest {

    @Test
    void rejectsExtraValuesWrongOrdinalsAndMixedFailureResults() {
        Field name = new Field(0, "KNOWN", "products", 0, 32, "DIRECT");
        assertFalse(name.toString().contains("products"));
        assertThrows(IllegalArgumentException.class, () -> new Field(0, "UNKNOWN", "value", 0, 10, "REFERENCE"));
        assertThrows(IllegalArgumentException.class, () -> new Field(0, "KNOWN", null, 0, 10, "DIRECT"));
        assertThrows(IllegalArgumentException.class, () -> new Field(0, "OTHER", null, 0, 10, "DIRECT"));
        assertThrows(IllegalArgumentException.class, () -> new ConfigProjection(List.of(name), "INVALID"));
        assertThrows(IllegalArgumentException.class, () -> new ConfigProjection(List.of(name, name), null));
        assertThrows(IllegalArgumentException.class, () -> new ConfigProjection(List.of(), "private"));
        assertNull(new ConfigProjection(List.of(), null).problem());
    }
}
