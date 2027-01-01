package io.foliumprism.worker.java;

import io.foliumprism.worker.java.JavaProjection.Declaration;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.foliumprism.worker.java.JavaMemoryTest.project;
import static org.junit.jupiter.api.Assertions.*;

class JavaDeclarationTest {

    @Test
    void keepsNestedDeclarationsInSourceOrderWithErasedSignaturesAndExactNames() {
        String source = """
                package sample;
                import java.util.List;
                class Item {}
                class Outer {
                    int a, b;
                    Outer(long id) {}
                    class Item {}
                    public void load(Item nested, sample.Item other, List<String>... values) {}
                    enum Mode { FAST }
                    record Result(long value) {}
                    @interface Mark { String text(); }
                }
                """;
        List<Declaration> facts = project(source).declarations();
        assertEquals(List.of("Item", "Outer", "a", "b", "Outer", "id", "Item", "load", "nested",
                "other", "values", "Mode", "FAST", "Result", "value", "Mark", "text"),
                facts.stream().map(Declaration::name).toList());
        for (Declaration fact : facts) {
            assertEquals(fact.name(), source.substring(fact.start(), fact.end()));
            assertEquals("VERIFIED", fact.binding(), fact.name());
        }
        assertEquals("TYPE", facts.getFirst().kind());
        assertEquals("sample", facts.getFirst().owner());
        assertEquals("FIELD", facts.get(2).kind());
        assertEquals("CONSTRUCTOR", facts.get(4).kind());
        assertEquals("PARAMETER", facts.get(5).kind());
        assertEquals("sample.Outer.Outer(long)", facts.get(5).owner());
        Declaration load = facts.get(7);
        assertEquals(List.of("sample.Outer.Item", "sample.Item", "java.util.List[]"), load.signature());
        assertEquals("void load(Item nested, sample.Item other, List<String>... values)",
                source.substring(load.evidenceStart(), load.evidenceEnd()));
        assertEquals("sample.Outer.Mark", facts.getLast().owner());
    }

    @Test
    void abstractMethodEvidenceIncludesTheTerminatorAndParameterAnnotations() {
        String source = "package shop; interface Api { @Get String find(@Path(\"id\") long id); }";
        Declaration method = JavaVisibilityTest.method(project(source));
        assertEquals("String find(@Path(\"id\") long id);", source.substring(method.evidenceStart(), method.evidenceEnd()));
        assertEquals("VERIFIED", method.binding());
    }
}
