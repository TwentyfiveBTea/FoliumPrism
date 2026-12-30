package io.foliumprism.workspace.access;

import io.foliumprism.workspace.enums.WorkspaceRejectionReason;
import io.foliumprism.workspace.exception.WorkspaceException;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.*;

class BoundedReadTest {

    @Test
    void neverReadsAboveBudgetAndOnlyReturnsTheCheckedLength() throws WorkspaceException {
        assertEquals(WorkspaceRejectionReason.LIMIT_EXCEEDED, assertThrows(WorkspaceException.class,
                () -> SecureFileAccess.copy(5, 4, bytes -> fail("超限前不得读取"))).reason());
        assertEquals(WorkspaceRejectionReason.LIMIT_EXCEEDED, assertThrows(WorkspaceException.class,
                () -> SecureFileAccess.copy(-1, 4, bytes -> fail("长度无效"))).reason());
        ByteBuffer result = SecureFileAccess.copy(4, 4, bytes -> {
            assertEquals(5, bytes.length);
            bytes[3] = 42;
            return 4;
        });
        assertEquals(4, result.capacity());
        assertEquals(42, result.get(3));
        assertTrue(result.isReadOnly());
        assertFalse(result.hasArray());
    }

    @Test
    void distinguishesNativeErrorsFromFilesThatShrinkOrGrow() {
        for (int count : new int[]{3, 5}) {
            assertEquals(WorkspaceRejectionReason.CHANGED, assertThrows(WorkspaceException.class,
                    () -> SecureFileAccess.copy(4, 4, bytes -> count)).reason());
        }
        assertEquals(WorkspaceRejectionReason.IO_FAILURE, assertThrows(WorkspaceException.class,
                () -> SecureFileAccess.copy(4, 4, bytes -> -1)).reason());
    }
}
