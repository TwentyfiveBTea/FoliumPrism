package io.foliumprism.worker.java;

import io.foliumprism.worker.java.JavaProjection.Call;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.foliumprism.worker.java.JavaMemoryTest.*;
import static org.junit.jupiter.api.Assertions.*;

class JavaBoundaryTest {

    @Test
    void escapesCannotCauseNameAndEvidenceDisagreement() {
        for (String text : List.of("class \\u0041 {}", "class A { void f() { \\u0066(); } }",
                "class A { void f() \\u007b f(); } }")) {
            JavaProjection projection = project(text);
            assertFalse(projection.diagnostics().isEmpty());
            assertTrue(projection.declarations().isEmpty());
            assertTrue(projection.calls().isEmpty());
        }
        JavaProjection string = project("class A { String value = \"\\u0041\"; }");
        assertEquals(2, string.declarations().size());
    }

    @Test
    void duplicateOwnersCannotLendTheirMembersToAnotherFile() {
        Map<String, ByteBuffer> files = new LinkedHashMap<>();
        files.put("first", source("class Api { void find(long id) {} }"));
        files.put("second", source("class Api { void other() {} }"));
        files.put("third", source("class Use { void load(Api api) { api.find(1); } }"));
        Map<String, JavaProjection> forward = JavaProjection.read(files, () -> {});
        assertFalse(forward.get("third").calls().getFirst().reason().isEmpty());
        assertEquals(forward, JavaProjection.read(new LinkedHashMap<>(files).reversed(), () -> {}));
    }

    @Test
    void constructorReferencesAndLambdasDoNotInventAnExecutedCallback() {
        String text = """
                class A<T> {
                    A() {}
                    void process() {}
                    void f() {
                        java.util.function.Supplier<A<String>> ctor = A::new;
                        Runnable body = () -> process();
                        A<String> value = new A<>();
                    }
                }
                """;
        List<Call> calls = project(text).calls();
        assertEquals(List.of("A::new", "process()", "new A<>()"),
                calls.stream().map(c -> text.substring(c.start(), c.end())).toList());
        assertEquals("METHOD_REFERENCE", calls.getFirst().reason());
        assertTrue(calls.getFirst().targets().isEmpty());
        assertEquals(List.of("new", "process", "A"), calls.stream().map(Call::name).toList());
        assertEquals("LAMBDA_BODY", calls.get(1).reason());
        assertEquals("", calls.getLast().reason());
    }

    @Test
    void nestedLambdasKeepCandidatesUntilTheOuterCallbackEnds() {
        JavaProjection result = project("""
                class Handler {
                    void process() {}
                    void register() {
                        Runnable outer = () -> {
                            Runnable inner = () -> process();
                            process();
                        };
                        process();
                    }
                }
                """);
        assertEquals(List.of("LAMBDA_BODY", "LAMBDA_BODY", ""),
                result.calls().stream().map(Call::reason).toList());
        for (Call call : result.calls()) {
            assertEquals(List.of(new JavaProjection.Target("test", 1)), call.targets());
        }
    }

    @Test
    void compactConstructorsAndJrtTypesHaveOnlyExplicitEvidence() {
        String text = "record A(int id) { A { System.out.println(id); } }";
        JavaProjection result = project(text);
        for (JavaProjection.Declaration item : result.declarations()) {
            assertEquals(item.name(), text.substring(item.start(), item.end()));
        }
        assertEquals(List.of("TYPE", "FIELD", "CONSTRUCTOR"),
                result.declarations().stream().map(JavaProjection.Declaration::kind).toList());
        assertEquals("EXTERNAL_DECLARATION", result.calls().getFirst().reason());
    }
}
