package io.foliumprism.worker.java;

import io.foliumprism.worker.java.JavaProjection.Call;
import io.foliumprism.worker.java.JavaProjection.Step;
import io.foliumprism.worker.java.JavaProjection.Target;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.foliumprism.worker.java.JavaMemoryTest.*;
import static org.junit.jupiter.api.Assertions.*;

class JavaLocationTest {

    @Test
    void sameLineCallsKeepSeparateAnchorsAndOriginalUtf16RangesAcrossRebuilds() {
        String prefix = "package sample;\r\n// 查询 🧭\r\nclass Use {\r\n";
        String method = "void load(Api client, long id) { client.find(id); client.find(id); } }";
        String text = prefix + method;
        List<Call> calls = calls(text);
        assertEquals(2, calls.size());
        for (int i = 0; i < 2; i++) {
            Call site = calls.get(i);
            assertEquals("client.find(id)", text.substring(site.start(), site.end()));
            assertEquals(List.of(new Step("statement", i)), site.anchor());
            assertEquals(0, site.ordinal());
            assertEquals(1, site.caller());
            assertEquals("sample.Api", site.receiver());
            assertEquals(List.of("long"), site.arguments());
            assertEquals("", site.reason());
            assertEquals(List.of(new Target("api", 1)), site.targets());
        }
        List<Call> shifted = calls(prefix + "\r\n" + method);
        assertEquals(calls.getLast().start() + 2, shifted.getLast().start());
        assertEquals(calls.getLast().anchor(), shifted.getLast().anchor());
        assertEquals(1, calls(text.replaceFirst("client.find\\(id\\);", "")).size());
        assertTrue(calls(text.replace("client.find(id);", "")).isEmpty());
    }

    @Test
    void preservesChainConstructorsAndReferencesWithoutInvokingCallbacks() {
        String text = """
                class Api {
                    Api() {}
                    static Api get() { return new Api(); }
                    void run() {}
                    void use() { Api.get().run(); Runnable ref = this::run; }
                }
                """;
        List<Call> calls = project(text).calls();
        assertEquals(List.of("new Api()", "Api.get().run()", "Api.get()", "this::run"),
                calls.stream().map(call -> text.substring(call.start(), call.end())).toList());
        assertEquals(List.of("Api", "run", "get", "run"), calls.stream().map(Call::name).toList());
        assertEquals(List.of(0, 0, 1, 0), calls.stream().map(Call::ordinal).toList());
        assertEquals(List.of("", "", "", "METHOD_REFERENCE"), calls.stream().map(Call::reason).toList());
    }

    @Test
    void byteOrderMarkCountsAsOneOriginalUtf16Unit() {
        String text = "\uFEFFpackage sample; class Use { void run(Api client) { client.find(1L); } }";
        List<Call> calls = calls(text);
        assertEquals(1, calls.size());
        assertEquals(text.indexOf("client.find"), calls.getFirst().start());
        assertEquals("client.find(1L)", text.substring(calls.getFirst().start(), calls.getFirst().end()));
        assertEquals("", calls.getFirst().reason());
    }

    private static List<Call> calls(String text) {
        return JavaProjection.read(Map.of("use", source(text), "api",
                source("package sample; @ApiMarker interface Api { @Action String find(@Path long id); }")),
                () -> {}).get("use").calls();
    }
}
