package io.foliumprism.worker;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Arrays;

import org.eclipse.jdt.core.compiler.IProblem;
import org.eclipse.jdt.core.dom.ASTParser;
import org.eclipse.jdt.core.dom.CompilationUnit;
import org.eclipse.jdt.core.dom.RecordDeclaration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.charset.StandardCharsets.UTF_16LE;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkerProbeTest {

    private static final String REQUEST = "{\"op\":\"probe\"}";

    @Test
    void extractsDeclarationAndZeroBasedNameOffset() throws IOException {
        ByteArrayInputStream input = new ByteArrayInputStream((REQUEST + "\n").getBytes(UTF_8));

        assertEquals("""
                {"type":"UserService","method":"getUserName","returnType":"String","offset":41}
                """, WorkerProbe.probe(input));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "", "{}", "{\"op\":\"scan\"}", "{\"op\":\"probe\",\"path\":\"demo\"}",
            "{\"op\":\"probe\",\"op\":\"probe\"}", "{\"op\":", REQUEST + " {}",
            REQUEST + "\n\n", REQUEST + "\r\n" + REQUEST, "{\n\"op\":\"probe\"}"
    })
    void rejectsAnythingExceptOneProbe(String request) {
        ByteArrayInputStream input = new ByteArrayInputStream(request.getBytes(UTF_8));

        assertThrows(IOException.class, () -> WorkerProbe.probe(input));
    }

    @Test
    void limitsInputTo1024BytesIncludingLineEnding() {
        String lineEnding = "\r\n";
        String limit = REQUEST + " ".repeat(1024 - REQUEST.length() - lineEnding.length()) + lineEnding;
        ByteArrayInputStream exact = new ByteArrayInputStream(limit.getBytes(UTF_8));
        ByteArrayInputStream oversized = new ByteArrayInputStream((" " + limit).getBytes(UTF_8));
        ByteArrayInputStream wrongEncoding = new ByteArrayInputStream(REQUEST.getBytes(UTF_16LE));

        assertDoesNotThrow(() -> WorkerProbe.probe(exact));
        assertThrows(IOException.class, () -> WorkerProbe.probe(oversized));
        assertThrows(IOException.class, () -> WorkerProbe.probe(wrongEncoding));
    }

    @Test
    void acceptsJava21RecordPatternWithGuard() {
        CompilationUnit unit = parse("""
                record User(String name) {
                    String label(Object value) {
                        return switch (value) {
                            case User(String text) when !text.isBlank() -> text;
                            default -> "";
                        };
                    }
                }
                """);

        assertEquals(0, unit.getProblems().length, () -> Arrays.toString(unit.getProblems()));
        assertInstanceOf(RecordDeclaration.class, unit.types().getFirst());
    }

    @Test
    void reportsSyntaxErrorOnAffectedLine() {
        CompilationUnit unit = parse("class User {\n    String name = ;\n}");

        IProblem error = Arrays.stream(unit.getProblems()).filter(IProblem::isError).findFirst().orElseThrow();
        assertTrue((error.getID() & IProblem.Syntax) != 0);
        assertEquals(2, error.getSourceLineNumber());
    }

    private static CompilationUnit parse(String source) {
        ASTParser parser = WorkerProbe.newParser();
        parser.setSource(source.toCharArray());
        return (CompilationUnit) parser.createAST(null);
    }

    @Test
    void malformedInputNeverSurvivesInTheExceptionChain() {
        byte[] input = "{\"op\":SYNTHETIC_PRIVATE}".getBytes(UTF_8);
        IOException failure = assertThrows(IOException.class, () -> WorkerProbe.probe(new ByteArrayInputStream(input)));
        assertNull(failure.getCause());
    }
}
