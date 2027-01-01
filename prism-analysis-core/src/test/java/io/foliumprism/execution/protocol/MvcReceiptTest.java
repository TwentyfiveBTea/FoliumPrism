package io.foliumprism.execution.protocol;

import io.foliumprism.api.task.enums.TaskCode;
import io.foliumprism.execution.exception.WorkerException;
import io.foliumprism.execution.protocol.WorkerProtocol.Slot;
import io.foliumprism.workspace.input.JavaFacts.Annotation;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 对端仅提供坐标，属性名、元素个数和引用的字面量均受槽位原文约束
 */
class MvcReceiptTest {

    private static final String FILE = "file_" + "a".repeat(64);
    private static final String IMPORT = "import org.springframework.web.bind.annotation.RequestMapping;";
    private static final String TEXT = "\uFEFF// 🧭\r\n" + IMPORT + "\r\n"
            + "import org.springframework.web.bind.annotation.RequestMethod;\r\n"
            + "class A { static final String ROOT = \"/shop\"; // \"bad\"\r\n"
            + "@RequestMapping(path={ROOT + \"/a\", /* 注 */ fetch()}, method=RequestMethod.GET, "
            + "headers=\"Authorization=private\", name=\"bad\", params={}) void read() {} }";
    private static final int START = TEXT.indexOf("@Request");
    private static final int END = TEXT.indexOf(" void");
    private static final List<?> ROOT = span("\"/shop\"");
    private static final List<?> PATH = span("\"/a\"");

    @Test
    void verifiesImportConstantsEnumsAndKeepsUnknownConditions() throws IOException {
        Annotation result = read(TEXT, Map.of());
        assertEquals(2, result.imported().range().startLine());
        assertEquals(4, result.attributes().size());
        assertEquals("/shop/a", result.attributes().getFirst().value());
        assertEquals(2, result.attributes().getFirst().sources().size());
        assertNull(result.attributes().get(1).value());
        assertEquals("GET", result.attributes().get(2).value());
        assertEquals(3, result.attributes().get(2).sources().getFirst().range().startLine());
        assertNull(result.attributes().getLast().value());
        assertTrue(result.attributes().getLast().restricted());
        assertFalse(result.attributes().get(1).restricted());
        assertFalse(result.toString().contains("private"));
    }

    @Test
    void repeatedReferencesAreChargedBeforeExpandingTheValue() throws IOException {
        List<?> span = List.of(0, 8192);
        List<?> leaves = List.of(span, span);
        Map<String, ?> frame = Map.of("attributes", List.of(item("path", "ROOT + \"/a\"", "STRING", leaves)));
        assertTrue(MvcReceipt.retainedBytes(frame) > 32768);
        Map<String, ?> excessive = Map.of("attributes", List.of(item("path", "ROOT + \"/a\"", "STRING",
                List.of(span, span, span))));
        assertEquals(TaskCode.RESOURCE_LIMIT, assertThrows(WorkerException.class,
                () -> MvcReceipt.retainedBytes(excessive)).code());
    }

    @Test
    void rejectsNestedAnnotationsThatDoNotDirectlyAnnotateTheHandler() {
        String nested = TEXT.replace("// \"bad\"\r\n", "@Wrapper( ").replace(" void", ")void");
        assertEquals(TEXT.length(), nested.length());
        assertThrows(IOException.class, () -> read(nested, Map.of()));
    }

    @Test
    void aDynamicInvocationWithTypeArgumentsIsOneUnresolvedElement() throws IOException {
        String source = TEXT.replace("/* 注 */ fetch()", "X.<A,B>lookup()");
        assertEquals(TEXT.length(), source.length());
        List<?> items = attributes();
        int start = source.indexOf("X.<");
        List<?> changed = List.of(items.getFirst(), List.of("path", start, start + 15, "UNKNOWN", List.of()),
                items.get(2), items.get(3), items.get(4));
        Annotation annotation = read(source, Map.of("attributes", changed));
        assertNull(annotation.attributes().get(1).value());
        assertEquals("GET", annotation.attributes().get(2).value());
    }

    @Test
    void rejectsReorderedOmittedOrUnrelatedValuesAndBogusImports() {
        List<?> items = attributes();
        for (List<?> changed : List.of(items.reversed(), items.subList(1, items.size()),
                List.of(item("path", "ROOT + \"/a\"", "STRING", List.of(span("\"bad\""), PATH)),
                        items.get(1), items.get(2), items.get(3), items.get(4)),
                List.of(item("path", "ROOT + \"/a\"", "STRING", List.of(PATH, ROOT)),
                        items.get(1), items.get(2), items.get(3), items.get(4)))) {
            assertThrows(IOException.class, () -> read(TEXT, Map.of("attributes", changed)));
        }
        assertThrows(IOException.class, () -> read(TEXT.replace("web.bind", "bad.bind"), Map.of()));
        assertThrows(IOException.class, () -> read(TEXT.replace("RequestMethod;", "RequestMapper;"), Map.of()));
        assertThrows(IOException.class, () -> read(TEXT, Map.of("end", END - 1)));
        assertThrows(IOException.class, () -> read(TEXT, Map.of("source", List.of())));
    }

    private Annotation read(String source, Map<String, ?> changes) throws IOException {
        JavaReceipt receipt = new JavaReceipt("module_" + "a".repeat(64), new Slot(FILE, "JAVA", UTF_8.encode(source)));
        int field = TEXT.indexOf("ROOT");
        int method = TEXT.indexOf("read()");
        for (String name : List.of("ROOT", "read")) {
            boolean constant = name.equals("ROOT");
            int start = constant ? field : method;
            Map<String, Object> declaration = new HashMap<>(Map.of("file", FILE, "slot", 1, "code", "JAVA_DECLARATION",
                    "kind", constant ? "FIELD" : "METHOD", "owner", "A", "name", name, "start", start,
                    "end", start + 4, "signature", List.of(), "binding", "VERIFIED"));
            declaration.put("evidence", constant ? List.of(field, field + 4) : List.of(method - 5, method + 6));
            receipt.accept(declaration, 1);
        }
        Map<String, Object> frame = new HashMap<>(Map.of("slot", 1, "file", FILE, "code", "MVC_ANNOTATION",
                "declaration", 1, "annotation", "RequestMapping", "start", START, "end", END,
                "source", span(IMPORT), "attributes", attributes()));
        frame.putAll(changes);
        receipt.accept(frame, 1);
        return receipt.finish(List.of()).annotations().getFirst();
    }

    private List<?> attributes() {
        return List.of(item("path", "ROOT + \"/a\"", "STRING", List.of(ROOT, PATH)),
                item("path", "fetch()", "UNKNOWN", List.of()),
                item("method", "RequestMethod.GET", "METHOD", List.of(span("GET"))),
                item("headers", "\"Authorization=private\"", "STRING", List.of(span("\"Authorization=private\""))),
                item("params", "{}", "EMPTY", List.of()));
    }

    private List<?> item(String key, String value, String form, List<?> leaves) {
        List<Integer> range = span(value);
        return List.of(key, range.getFirst(), range.getLast(), form, leaves);
    }

    private static List<Integer> span(String value) {
        int start = TEXT.indexOf(value);
        return List.of(start, start + value.length());
    }
}
