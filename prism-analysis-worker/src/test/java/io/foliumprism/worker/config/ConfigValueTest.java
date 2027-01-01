package io.foliumprism.worker.config;

import io.foliumprism.worker.config.ConfigProjection.Field;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class ConfigValueTest {

    @ParameterizedTest
    @CsvSource({
            "Shop-v1, KNOWN, DIRECT",
            "'', UNKNOWN, EMPTY",
            "${SERVICE_NAME}, UNKNOWN, REFERENCE",
            "${catalog.name}, UNKNOWN, REFERENCE",
            "${service}:8080, UNKNOWN, REFERENCE",
            "${service, UNKNOWN, UNSUPPORTED",
            "${service:default, UNKNOWN, UNSUPPORTED",
            "${catalog.name:products}, UNKNOWN, DEFAULT",
            "${a:${b}}, UNKNOWN, NESTED",
            "#{factory.call()}, UNKNOWN, DYNAMIC",
            "internal/path, UNKNOWN, UNSUPPORTED",
            "10.20.30.40, RESTRICTED, PRIVATE",
            "synthetic_secret, RESTRICTED, PRIVATE",
            "${catalog.password:synthetic_secret}, RESTRICTED, PRIVATE"
    })
    void classifiesOnlyDirectNames(String value, String state, String reason) {
        String line = "spring.application.name=" + value;
        ConfigSource source = new ConfigSource(UTF_8.encode(line), () -> {});
        source.value(value, 0, line.length());
        Field field = source.finish().fields().getFirst();
        assertEquals(state, field.state());
        assertEquals(reason, field.reason());
        assertEquals("KNOWN".equals(state) ? value : null, field.publicValue());
    }
}
