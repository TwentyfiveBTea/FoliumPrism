package io.foliumprism.worker.java;

import io.foliumprism.worker.java.JavaProjection.Declaration;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.foliumprism.worker.java.JavaMemoryTest.*;
import static org.junit.jupiter.api.Assertions.*;

class JavaQualityTest {

    @Test
    void syntaxRecoveryDoesNotAffectLaterSlots() {
        String type = "class C { void f() {} void f() {} long id(Object o) { return 1; } "
                + "void take(long id) {} void run() { f(); take(id(null)); Runnable later = () -> run(); } }";
        JavaProjection single = project(type);
        assertEquals(4, single.calls().size(), single.diagnostics()::toString);
        JavaProjection after = JavaProjection.read(Map.of("4", source("class Bad {"), "test", source(type)),
                () -> {}).get("test");
        assertEquals(single, after);
    }

    @Test
    void excludesBrokenSourceFromBindingWithoutLosingOtherFiles() {
        Map<String, JavaProjection> result = JavaProjection.read(Map.of(
                "bad", source("class Broken { void parse( }"),
                "good", source("class Good { void ok(long id) {} void other(Broken b) {} }")), () -> {});
        assertEquals(new JavaProjection(List.of(), List.of(), List.of("SYNTAX_ERROR"), true), result.get("bad"));
        JavaProjection good = result.get("good");
        assertFalse(good.failed());
        assertEquals("VERIFIED", good.declarations().get(1).binding());
        assertEquals("INCOMPLETE", good.declarations().get(3).binding());
    }

    @Test
    void duplicateDeclarationsConflictOnBothSidesAndDoNotCollapse() {
        JavaProjection result = project("class X { void use(long id) {} void use(long id) {} }");
        List<Declaration> methods = result.declarations().stream().filter(d -> d.name().equals("use")).toList();
        assertEquals(2, methods.size());
        assertEquals(List.of("CONFLICT", "CONFLICT"), methods.stream().map(Declaration::binding).toList());
        assertTrue(result.diagnostics().contains("BINDING_CONFLICT"));
        Map<String, JavaProjection> duplicates = JavaProjection.read(Map.of(
                "first", source("package shop; class X {}"), "second", source("package shop; class X {}")), () -> {});
        for (JavaProjection projection : duplicates.values()) {
            assertEquals("CONFLICT", projection.declarations().getFirst().binding());
        }
    }

    @Test
    void missingFrameworkAnnotationsDoNotInvalidateKnownLanguageSignatures() {
        JavaProjection result = project("""
                package sample;
                import missing.Api;
                @Api interface Client { @Action String find(@Path long id); Missing other(); }
                """);
        assertEquals(List.of("MISSING_DEPENDENCY"), result.diagnostics());
        assertEquals(List.of("VERIFIED", "VERIFIED", "VERIFIED", "INCOMPLETE"),
                result.declarations().stream().map(Declaration::binding).toList());
    }

    @Test
    void duplicateMethodsRemainConflictCandidatesWithoutTaintingOtherMethods() {
        JavaProjection result = project("""
                class X {
                    void f() {} void f() {}
                    void f(int x) {}
                    void g() { f(); f(1); }
                }
                """);
        JavaProjection.Call first = result.calls().getFirst();
        assertEquals("BINDING_CONFLICT", first.reason());
        assertEquals(List.of(new JavaProjection.Target("test", 1), new JavaProjection.Target("test", 2)),
                first.targets());
        assertEquals("", result.calls().getLast().reason());
    }

    @Test
    void differentMissingTypesAreNotProofOfDuplicateDeclarations() {
        JavaProjection result = project("""
                class X {
                    void f(MissingA item) {} void f(MissingB item) {}
                    void ok() {}
                    void g() { ok(); }
                }
                """);
        assertEquals(List.of("VERIFIED", "INCOMPLETE", "INCOMPLETE", "INCOMPLETE", "INCOMPLETE",
                "VERIFIED", "VERIFIED"), result.declarations().stream().map(Declaration::binding).toList());
        assertFalse(result.diagnostics().contains("BINDING_CONFLICT"));
        assertEquals("", result.calls().getFirst().reason());
    }

    @Test
    void previewInputCannotProduceLanguageFacts() {
        assertTrue(project("class X { void f() { int _ = 1; } }").failed());
    }
}
