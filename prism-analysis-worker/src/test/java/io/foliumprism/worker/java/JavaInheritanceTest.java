package io.foliumprism.worker.java;

import io.foliumprism.worker.java.JavaProjection.Call;
import io.foliumprism.worker.java.JavaProjection.Declaration;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.foliumprism.worker.java.JavaMemoryTest.project;
import static org.junit.jupiter.api.Assertions.*;

class JavaInheritanceTest {

    @Test
    void substitutedArgumentsPointBackToTheOriginalErasedInterfaceButRawCallsStayCandidates() {
        JavaProjection result = project("""
                interface Api<T> { void save(T item); }
                abstract class Text implements Api<String> {}
                abstract class Numbered implements Api<Long> {}
                class Caller {
                    void run(Text text, Numbered number, Api raw) {
                        text.save("known");
                        number.save(12L);
                        raw.save("unknown");
                        number.save("wrong");
                    }
                }
                """);
        List<Call> calls = result.calls();
        assertEquals(List.of("Text", "Numbered", "Api", "Numbered"), calls.stream().map(Call::receiver).toList());
        assertEquals(List.of("java.lang.String"), calls.getFirst().arguments());
        assertEquals(List.of("long"), calls.get(1).arguments());
        for (int index = 0; index < 3; index++) {
            Declaration method = result.declarations().get(calls.get(index).targets().getFirst().declaration());
            assertEquals("Api", method.owner());
            assertEquals(List.of("java.lang.Object"), method.signature());
        }
        assertEquals(List.of("", "", "UNRESOLVED_REFERENCE", "UNRESOLVED_REFERENCE"),
                calls.stream().map(Call::reason).toList());
    }

    @Test
    void genericLongRejectsIntegerDespiteBothArgumentsBeingNumbers() {
        JavaProjection result = project("""
                interface Api<T extends Number> { void save(T item); }
                abstract class Longs implements Api<Long> {}
                class Use {
                    void run(Longs api, Long value, Integer wrong) {
                        api.save(value);
                        api.save(wrong);
                        api.save(1);
                    }
                }
                """);
        assertEquals(List.of("", "UNRESOLVED_REFERENCE", "UNRESOLVED_REFERENCE"),
                result.calls().stream().map(Call::reason).toList());
        assertEquals(List.of("java.lang.Number"), result.declarations().get(1).signature());
        assertEquals(List.of("java.lang.Long"), result.calls().getFirst().arguments());
        assertEquals(List.of("java.lang.Integer"), result.calls().get(1).arguments());
    }

    @Test
    void conflictingInheritancePathsCannotConfirmCalls() {
        JavaProjection result = project("""
                interface Api<T> { void save(T item); }
                interface Text extends Api<String> {}
                interface Numbered extends Api<Long> {}
                interface Both extends Text, Numbered {}
                class Caller { void run(Both both) { both.save("wrong"); } }
                """);
        assertTrue(result.diagnostics().contains("BINDING_CONFLICT"));
        assertFalse(result.calls().getFirst().reason().isEmpty());
    }

    @Test
    void supplementaryGetterExperimentKeepsSourceAndSignatureChecksSeparate() {
        String original = """
                class Item { long id; }
                class Use { long read(Item item) { return item.getId(); } }
                """;
        String supplement = """
                class Item { long id; %s getId() { return %s; } }
                class Use {
                    void check() { java.util.function.Function<Item, ?> loose = Item::getId; }
                    long read(Item item) { return item.getId(); }
                }
                """;
        JavaProjection baseline = project(original);
        JavaProjection incompatible = project(supplement.formatted("String", "\"text\""));
        JavaProjection compatible = project(supplement.formatted("long", "id"));
        assertFalse(baseline.declarations().stream().anyMatch(d -> d.name().equals("getId")));
        assertTrue(baseline.calls().getFirst().targets().isEmpty());
        assertEquals("METHOD_REFERENCE", incompatible.calls().getFirst().reason());
        assertEquals(1, incompatible.calls().getFirst().targets().size());
        assertFalse(incompatible.calls().getLast().reason().isEmpty());
        assertEquals("", compatible.calls().getLast().reason());
        assertEquals(baseline, project(original));
    }

    @Test
    void preservesVarargsCompatibility() {
        JavaProjection result = project("class Log { void add(String... args) {} void run() { add(); add(\"x\", \"y\"); } }");
        assertEquals(List.of("", ""), result.calls().stream().map(Call::reason).toList());
    }
}
