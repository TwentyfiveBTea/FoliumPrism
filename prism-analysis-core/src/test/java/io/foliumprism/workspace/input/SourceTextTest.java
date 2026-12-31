package io.foliumprism.workspace.input;

import io.foliumprism.workspace.exception.WorkspaceException;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;

import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.INVALID_INPUT;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class SourceTextTest {

    @Test
    void originalOffsetsIncludeBomSurrogatePairsAndBothUnitsOfCrLf() throws WorkspaceException {
        ByteBuffer input = UTF_8.encode("\uFEFF启😀\r\nB\nC\rD");
        SourceText text = SourceText.decode(input);
        assertEquals(11, text.length());
        assertEquals(0, input.position());
        assertEquals(new SourceText.Range(1, 6, 1, 2), text.range(1, 6));
        assertEquals(new SourceText.Range(7, 11, 2, 4), text.range(7, 11));
        assertEquals(new SourceText.Range(11, 11, 4, 4), text.range(11, 11));
        assertThrows(WorkspaceException.class, () -> text.range(0, 3));
        assertThrows(WorkspaceException.class, () -> text.range(5, 6));
        assertThrows(WorkspaceException.class, () -> text.range(4, 1));
        assertThrows(WorkspaceException.class, () -> text.range(-1, 2));
        assertThrows(WorkspaceException.class, () -> text.range(1, 12));
        assertFalse(text.toString().contains("启"));
    }

    @Test
    void malformedUtf8DoesNotProduceReplacementCharacters() {
        ByteBuffer bytes = ByteBuffer.wrap(new byte[]{'A', (byte) 0xc0, (byte) 0x80});
        assertEquals(INVALID_INPUT, assertThrows(WorkspaceException.class, () -> SourceText.decode(bytes)).reason());
    }
}
