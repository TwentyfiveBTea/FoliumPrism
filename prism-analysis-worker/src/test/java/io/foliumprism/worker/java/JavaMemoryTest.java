package io.foliumprism.worker.java;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;

import static org.junit.jupiter.api.Assertions.*;

class JavaMemoryTest {

    @Test
    void resolvesSeparateMemorySlotsWithJava21AndOnlyThePlatform() {
        ByteBuffer input = source("package b; import a.Item; public class Use { void load(Item i, String s) {} }");
        Map<String, JavaProjection> result = JavaProjection.read(Map.of(
                "first", input, "second", source("package a; public record Item(long id) {}")), () -> {});
        assertEquals(2, result.size());
        JavaProjection caller = result.get("first");
        assertEquals(List.of(), caller.diagnostics());
        JavaProjection.Declaration load = caller.declarations().stream()
                .filter(item -> item.name().equals("load")).findFirst().orElseThrow();
        assertEquals("VERIFIED", load.binding());
        assertEquals(List.of("a.Item", "java.lang.String"), load.signature());
        assertEquals(0, input.position());
    }

    @Test
    void cancellationInterruptsTheBatchAndEmptyInputHasNoOutput() {
        assertThrows(CancellationException.class, () -> JavaProjection.read(Map.of("one", source("class A {}")),
                () -> { throw new CancellationException(); }));
        assertTrue(JavaProjection.read(Map.of(), () -> {}).isEmpty());
    }

    static ByteBuffer source(String text) {
        return StandardCharsets.UTF_8.encode(text).asReadOnlyBuffer();
    }

    static JavaProjection project(String text) {
        return JavaProjection.read(Map.of("test", source(text)), () -> {}).get("test");
    }
}
