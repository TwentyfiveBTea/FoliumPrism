package io.foliumprism.worker.java;

import io.foliumprism.worker.java.JavaProjection.Call;
import io.foliumprism.worker.java.JavaProjection.Declaration;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.foliumprism.worker.java.JavaMemoryTest.project;
import static org.junit.jupiter.api.Assertions.*;

class JavaCallBindingTest {

    @Test
    void overloadsResolveToTheStaticInterfaceNotItsImplementations() {
        JavaProjection result = project("""
                interface Api { void find(long id); void find(String id); }
                abstract class A implements Api { public void find(long id) {} }
                abstract class B implements Api { public void find(long id) {} }
                class Caller { void use(Api client) { client.find(1); client.find("x"); client.find(false); } }
                """);
        List<Call> calls = result.calls();
        assertEquals(3, calls.size());
        for (int i = 0; i < 2; i++) {
            Call call = calls.get(i);
            assertEquals("", call.reason());
            assertEquals(1, call.targets().size());
            Declaration target = result.declarations().get(call.targets().getFirst().declaration());
            assertEquals("Api", target.owner());
            assertEquals(List.of(i == 0 ? "long" : "java.lang.String"), target.signature());
        }
        assertEquals("UNRESOLVED_REFERENCE", calls.getLast().reason());
    }

    @Test
    void missingAndErroneousNestedArgumentsBlockTheOuterBindingEvenUnderACast() {
        JavaProjection result = project("""
                class Use {
                    void find(long id) {}
                    long value(String s) { return 1; }
                    void load() {
                        find(Missing.id());
                        find((long) Missing.id());
                        find(value(42));
                        find(value("known"));
                    }
                }
                """);
        List<Call> calls = result.calls().stream().filter(call -> call.name().equals("find")).toList();
        assertEquals(List.of("UNKNOWN_ARGUMENT", "UNKNOWN_ARGUMENT", "UNKNOWN_ARGUMENT", ""),
                calls.stream().map(Call::reason).toList());
        assertEquals(List.of("?"), calls.getFirst().arguments());
    }

    @Test
    void propagatesNestedUnknownArgumentsWithoutConfusingKnownPlatformCalls() {
        JavaProjection result = project("""
                class Use {
                    void find(long id) {}
                    long id(Object value) { return 1L; }
                    long wrap(long number) { return number; }
                    void run() {
                        find(wrap(id(null)));
                        find(Math.abs(3L));
                    }
                }
                """);
        assertEquals(List.of("UNKNOWN_ARGUMENT", "UNKNOWN_ARGUMENT", "UNKNOWN_ARGUMENT",
                "", "EXTERNAL_DECLARATION"), result.calls().stream().map(Call::reason).toList());
        assertEquals(List.of("?"), result.calls().getFirst().arguments());
        assertEquals(List.of("long"), result.calls().get(3).arguments());
    }

    @Test
    void ambiguousOverloadRetainsPlausibleTargetsWithoutSelectingOne() {
        JavaProjection result = project("""
                class Use {
                    void find(String id) {}
                    void find(Integer id) {}
                    void find(int id, int count) {}
                    void load() { find(null); }
                }
                """);
        Call call = result.calls().getFirst();
        assertEquals("AMBIGUOUS", call.reason());
        assertEquals(2, call.targets().size());
        assertEquals(List.of(List.of("java.lang.String"), List.of("java.lang.Integer")),
                call.targets().stream().map(item -> result.declarations().get(item.declaration()).signature()).toList());
    }

    @Test
    void badReceiverCannotBeRescuedByAnOtherwiseValidDeclaration() {
        JavaProjection result = project("""
                class Use {
                    Use self(long id) { return this; }
                    void load() { self("wrong").run(); }
                    void run() {}
                }
                """);
        assertFalse(result.calls().getFirst().reason().isEmpty());
    }
}
