package io.foliumprism.execution.protocol;

import io.foliumprism.execution.protocol.WorkerProtocol.Slot;
import io.foliumprism.workspace.input.JavaFacts;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 即使对端重新计算摘要，来源、词法归属和目标仍须与本模块一致
 */
class JavaReceiptTest {

    private static final String FILE = "file_" + "a".repeat(64);
    private static final String TEXT = "class A { void go() { /* go() */ go(); } void stop() {} }";
    private static final int CALL = TEXT.lastIndexOf("go()");

    @Test
    void annotationDefaultsAreNotExecutableBodies() throws IOException {
        String text = "@interface A { String[] value() default {}; }";
        JavaPositions positions = new JavaPositions(text);
        assertEquals(-1, positions.body(text.indexOf('('), text.indexOf(';') + 1, false));
        String annotated = "void f() throws @Anno({1}) Exception { f(); }";
        assertEquals(annotated.lastIndexOf('{'), new JavaPositions(annotated).body(annotated.indexOf('('),
                annotated.indexOf(" { f"), false));
    }

    @Test
    void refusesConflictingIdentitiesAndIncompleteExpressions() throws IOException {
        JavaFacts facts = read(Map.of());
        assertThrows(IOException.class, () -> JavaReceipt.link(Map.of(FILE, facts, "other", facts), () -> {}));
        assertThrows(IOException.class, () -> read(Map.of("reason", "AMBIGUOUS")));
        JavaPositions positions = new JavaPositions("{ obj.go(); new Box<String>(); }");
        assertThrows(IOException.class, () -> positions.call(0, 6, 10, "go", false));
        positions.call(0, 2, 10, "go", false);
        positions.call(0, 12, 29, "Box", false);
    }

    @Test
    void acceptsOnlyTheActualExpressionWithinItsCaller() throws IOException {
        JavaFacts result = read(Map.of());
        assertEquals(CALL, result.calls().getFirst().location().range().startUtf16());
        for (Map<String, ?> change : List.<Map<String, ?>>of(
                Map.of("start", CALL + 1), Map.of("end", CALL + 3), Map.of("caller", 1),
                Map.of("start", TEXT.indexOf("go() */"), "end", TEXT.indexOf("go() */") + 4),
                Map.of("reason", "FABRICATED"), Map.of("receiver", "?"), Map.of("name", "stop"),
                Map.of("extra", "raw"), Map.of("anchor", List.of()), Map.of("targets", List.of()),
                Map.of("targets", List.of(List.of(FILE, 2))), Map.of("targets", List.of(List.of(FILE, 1))),
                Map.of("targets", List.of(List.of("file_" + "b".repeat(64), 0))))) {
            assertThrows(IOException.class, () -> read(change), change::toString);
        }
    }

    @Test
    void rejectsDuplicateSitesAndOutOfOrderDeclarations() throws IOException {
        JavaReceipt receipt = receipt();
        receipt.accept(call(), 1);
        assertThrows(IOException.class, () -> receipt.accept(call(), 1));
        assertThrows(IOException.class, () -> receipt.accept(method("stop"), 1));
    }

    private JavaFacts read(Map<String, ?> change) throws IOException {
        JavaReceipt receipt = receipt();
        Map<String, Object> call = call();
        call.putAll(change);
        receipt.accept(call, 1);
        JavaFacts facts = receipt.finish(List.of());
        JavaReceipt.link(Map.of(FILE, facts), () -> {});
        return facts;
    }

    private JavaReceipt receipt() throws IOException {
        JavaReceipt receipt = new JavaReceipt("module_" + "a".repeat(64), new Slot(FILE, "JAVA", UTF_8.encode(TEXT)));
        receipt.accept(method("go"), 1);
        receipt.accept(method("stop"), 1);
        return receipt;
    }

    private Map<String, Object> fields(String code, String name, int start, int end) {
        return new HashMap<>(Map.of("file", FILE, "slot", 1, "code", code, "name", name,
                "start", start, "end", end));
    }

    private Map<String, Object> method(String name) {
        int index = TEXT.indexOf(name);
        Map<String, Object> method = fields("JAVA_DECLARATION", name, index, index + name.length());
        method.putAll(Map.of("kind", "METHOD", "owner", "A", "signature", List.of(), "binding", "VERIFIED",
                "evidence", List.of(index - 5, index + name.length() + 2)));
        return method;
    }

    private Map<String, Object> call() {
        Map<String, Object> call = fields("JAVA_CALL", "go", CALL, CALL + 4);
        call.putAll(Map.of("caller", 0, "anchor", List.of(List.of("statement", 0)), "ordinal", 0,
                "receiver", "A", "arguments", List.of(), "reason", "", "targets", List.of(List.of(FILE, 0))));
        return call;
    }
}
