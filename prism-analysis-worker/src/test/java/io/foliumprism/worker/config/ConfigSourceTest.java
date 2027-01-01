package io.foliumprism.worker.config;

import io.foliumprism.worker.config.exception.ConfigRejection;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.concurrent.CancellationException;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class ConfigSourceTest {

    @Test
    void preservesOriginalOffsetsAndRejectsInvalidBytes() {
        ByteBuffer bytes = UTF_8.encode("!\uFEFF🧭\r\n");
        bytes.position(1);
        assertEquals(5, new ConfigSource(bytes, () -> {}).text().length());
        assertEquals(1, bytes.position());
        assertThrows(ConfigRejection.class, () -> new ConfigSource(ByteBuffer.wrap(new byte[]{-1}), () -> {}));
        assertThrows(CancellationException.class, () -> new ConfigSource(bytes, () -> {
            throw new CancellationException();
        }));
    }

    @Test
    void checksInclusiveBudgetsBeforeRetainingAnyFields() {
        ConfigSource source = new ConfigSource(ByteBuffer.allocate(256 * 1024), () -> {});
        assertThrows(ConfigRejection.class, () -> new ConfigSource(ByteBuffer.allocate(256 * 1024 + 1), () -> {}));
        source.depth(16);
        assertThrows(ConfigRejection.class, () -> source.depth(17));
        source.scalar("é".repeat(4096));
        assertThrows(ConfigRejection.class, () -> source.scalar("é".repeat(4096) + "a"));
        for (int index = 0; index < 2048; index++) {
            source.key("k" + index);
        }
        assertThrows(ConfigRejection.class, () -> source.key("extra"));
    }
}
