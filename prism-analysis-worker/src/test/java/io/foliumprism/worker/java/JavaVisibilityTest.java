package io.foliumprism.worker.java;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.foliumprism.worker.java.JavaMemoryTest.*;
import static org.junit.jupiter.api.Assertions.*;

class JavaVisibilityTest {

    @Test
    void cannotImportClassesFromPreviousModulesOrWorkerClasspath() {
        project("package hidden; public class Item {}");
        JavaProjection result = project("""
                package other;
                import hidden.Item;
                import io.foliumprism.worker.java.JavaProjection;
                class Use { void load(Item a, JavaProjection b, long id) {} }
                """);
        JavaProjection.Declaration load = method(result);
        assertEquals(List.of("?", "?", "long"), load.signature());
        assertEquals("INCOMPLETE", load.binding());
        assertTrue(result.diagnostics().contains("MISSING_DEPENDENCY"));
    }

    @Test
    void packagePrivateTypeCannotBeUsedFromAnotherPackage() {
        JavaProjection result = JavaProjection.read(Map.of(
                "one", source("package a; class Hidden {}"),
                "two", source("package b; class Use { void load(a.Hidden item) {} }")), () -> {}).get("two");
        assertEquals("INCOMPLETE", method(result).binding());
    }

    @Test
    void conflictingImportsCannotSelectOneOfTwoVisibleNames() {
        JavaProjection result = JavaProjection.read(Map.of(
                "one", source("package a; public interface Api { void run(); }"),
                "two", source("package b; public interface Api { void run(); }"),
                "use", source("package c; import a.Api; import b.Api; class Use { void use(Api target) { target.run(); } }")),
                () -> {}).get("use");
        assertTrue(result.diagnostics().contains("BINDING_CONFLICT"));
        assertFalse(result.calls().getFirst().reason().isEmpty());
        assertNotEquals("VERIFIED", method(result).binding());
    }

    @Test
    void importedStaticMethodAndNestedMemberResolveByTheirActualOwners() {
        Map<String, JavaProjection> result = JavaProjection.read(Map.of(
                "one", source("package a; public class Api { public static void log() {} }"),
                "use", source("""
                        package c;
                        import static a.Api.log;
                        class Use {
                            class Api { void nested() {} }
                            void use(Api target) { log(); target.nested(); }
                        }
                        """)), () -> {});
        List<JavaProjection.Call> calls = result.get("use").calls();
        assertEquals(List.of("", ""), calls.stream().map(JavaProjection.Call::reason).toList());
        assertEquals(List.of("one", "use"), calls.stream().map(c -> c.targets().getFirst().file()).toList());
        assertEquals(List.of("a.Api", "c.Use.Api"), calls.stream().map(JavaProjection.Call::receiver).toList());
    }

    static JavaProjection.Declaration method(JavaProjection result) {
        return result.declarations().stream().filter(item -> item.kind().equals("METHOD")).findFirst().orElseThrow();
    }
}
