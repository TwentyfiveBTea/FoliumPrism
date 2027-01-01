package io.foliumprism.execution.protocol;

import io.foliumprism.execution.protocol.WorkerProtocol.Slot;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 仅向接收器提供已知位置，独立检查伪造的父级、截断声明和同级无关值
 */
class ConfigReceiptTest {

    @Test
    void checksInlineKeysEvenWithAdjacentQuotedOrPlainValues() throws IOException {
        for (String text : List.of("spring: {application: {note: it's, name: products}}",
                "spring:\n  {application: {note: '}', name: products}}",
                "spring: {application: {other: {key: \"{\"}, name: products}}",
                "\uFEFFspring: {application: {name: products}}",
                "spring: {application: {? name: products}}",
                "\uFEFF--- {spring: {application: {name: products}}}")) {
            assertEquals("products", verify(text));
        }
    }

    @Test
    void followsExplicitParentsAndSkipsUnrelatedBlockContents() throws IOException {
        StringBuilder notes = new StringBuilder("notes: |\n");
        for (int spaces = 1; spaces <= 20; spaces++) {
            notes.append(" ".repeat(spaces)).append("text\n");
        }
        for (String text : List.of(notes + "spring.application:\n  name: products",
                "? spring\n:\n  application:\n    name: products",
                "spring:\n  ? 'application'\n  # note\n  : {name: products}")) {
            assertEquals("products", verify(text));
        }
    }

    @Test
    void rejectsIndentedDocumentMarkersInBlockText() {
        String text = "memo: |\n  ---\n  spring.application:\n    name: products";
        assertThrows(IOException.class, () -> verify(text));
        assertThrows(IOException.class, () -> conflicts("memo: |\n  ---\n  spring.application:\n    name: x\n    name: x"));
    }

    @Test
    void acceptsAnEmptyExplicitBlockKeyOnlyAtACompleteBoundary() throws IOException {
        String text = "? spring.application.name";
        for (String suffix : List.of("", " # note", " extra")) {
            ConfigReceipt receipt = new ConfigReceipt(new Slot("file_" + "d".repeat(64), "YAML",
                    UTF_8.encode(text + suffix)));
            receipt.accept(Map.of("start", 2, "end", text.length(), "reason", "EMPTY", "state", "UNKNOWN"), 1);
            if (!suffix.equals(" extra")) {
                assertEquals("EMPTY", receipt.finish().issue().name());
            } else {
                assertThrows(IOException.class, receipt::finish);
            }
        }
    }

    @Test
    void refusesForeignKeysAndPartialValues() {
        for (String text : List.of("other:\n  application:\n    name: products",
                "other: {application: {name: products}}", "spring: {other: {name: products}}",
                "spring.application:\n  name: products-extra", "spring.application:\n  # name: products")) {
            assertThrows(IOException.class, () -> verify(text));
        }
    }

    @Test
    void checksEveryConflictAgainstItsOwnBlockAndInlineParents() throws IOException {
        for (String text : List.of("other:\n  name: x\nserver:\n  name: x",
                "spring.application:\n  name: x\nother:\n  name: x",
                "spring: {application: {name: x}, other: {name: x}}",
                "spring: {application: {name: x, option: 'name: x'}}")) {
            assertThrows(IOException.class, () -> conflicts(text));
        }
        assertEquals(2, conflicts("spring.application: {name: x, ? 'n{ote': 'x', name: x}"));
        assertEquals(2, conflicts("spring.application:\n  name: x\n  name: x"));
        assertEquals(2, conflicts("spring: {application: {name: x, other: {foo: bar}, name: x}}"));
        assertEquals(2046, conflicts("spring:\n  application:\n" + "    name: x\n".repeat(2046)));
        assertEquals(2046, conflicts("spring: {application: {" + "name: x, ".repeat(2045) + "name: x}}"));
    }

    @Test
    void checksReportedReasonsAgainstTheOriginalLiteralInBothFormats() throws IOException {
        Map<String, String> samples = Map.of("", "EMPTY", "${a}", "REFERENCE", "${a:shop}", "DEFAULT",
                "${a:${b}}", "NESTED", "#{get()}", "DYNAMIC", "a/b", "UNSUPPORTED",
                "${service}:8080", "REFERENCE", "${service", "UNSUPPORTED",
                "10.20.30.40", "PRIVATE", "${password:shop}", "PRIVATE");
        for (String kind : List.of("PROPERTIES", "YAML")) {
            for (String reason : samples.values()) {
                assertThrows(IOException.class, () -> verifyReason(kind, "products", reason));
                for (Map.Entry<String, String> sample : samples.entrySet()) {
                    if (reason.equals(sample.getValue())) {
                        verifyReason(kind, sample.getKey(), reason);
                    } else {
                        assertThrows(IOException.class, () -> verifyReason(kind, sample.getKey(), reason));
                    }
                }
            }
        }
    }

    private void verifyReason(String kind, String value, String reason) throws IOException {
        String text = "spring.application.name" + (kind.equals("YAML") ? ": '" + value + "'" : "=" + value);
        ConfigReceipt receipt = new ConfigReceipt(new Slot("file_" + "c".repeat(64), kind, UTF_8.encode(text)));
        receipt.accept(Map.of("start", 0, "end", text.length(), "reason", reason,
                "state", "PRIVATE".equals(reason) ? "RESTRICTED" : "UNKNOWN"), 1);
        assertEquals(reason, receipt.finish().issue().name());
    }

    private int conflicts(String text) throws IOException {
        ConfigReceipt receipt = new ConfigReceipt(new Slot("file_" + "b".repeat(64), "YAML", UTF_8.encode(text)));
        int offset = text.indexOf("name: x");
        while (offset >= 0) {
            receipt.accept(Map.of("start", offset, "end", offset + 7,
                    "state", "CONFLICT", "reason", "DUPLICATE"), 1);
            offset = text.indexOf("name: x", offset + 7);
        }
        return receipt.finish().fields().size();
    }

    private String verify(String text) throws IOException {
        ConfigReceipt receipt = new ConfigReceipt(new Slot("file_" + "a".repeat(64), "YAML", UTF_8.encode(text)));
        int offset = text.indexOf("name: products");
        receipt.accept(Map.of("start", offset, "end", offset + "name: products".length(),
                "state", "KNOWN", "reason", "DIRECT", "value", "products"), 1);
        return receipt.finish().fields().getFirst().publicValue();
    }
}
