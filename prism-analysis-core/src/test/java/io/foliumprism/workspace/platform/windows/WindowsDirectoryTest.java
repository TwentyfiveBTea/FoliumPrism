package io.foliumprism.workspace.platform.windows;

import io.foliumprism.workspace.access.SecureFileAccess.Visitor;
import io.foliumprism.workspace.exception.WorkspaceException;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;

import static java.nio.ByteOrder.LITTLE_ENDIAN;
import static java.nio.charset.StandardCharsets.UTF_16LE;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 用合成的 FILE_FULL_DIR_INFO 记录验证 Windows 目录缓冲区，无需加载本机库
 */
class WindowsDirectoryTest {

    @Test
    void followsAlignedOffsetsAndDecodesExactUtf16Lengths() throws WorkspaceException {
        ByteBuffer page = ByteBuffer.allocate(328).order(LITTLE_ENDIAN);
        record(page, 0, 72, ".");
        record(page, 72, 72, "..");
        record(page, 144, 96, "用户.java");
        record(page, 240, 0, "A.java");
        List<String> names = new ArrayList<>();
        WindowsHandle.visit(page, names::add);
        assertEquals(List.of("用户.java", "A.java"), names);
    }

    @Test
    void rejectsTruncatedOverlappingOrMisalignedRecordsBeforeVisiting() {
        assertThrows(WorkspaceException.class, () -> WindowsHandle.visit(ByteBuffer.allocate(64), name -> fail()));
        for (int next : new int[]{-1, 64, 73, 136, Integer.MAX_VALUE}) {
            ByteBuffer page = ByteBuffer.allocate(160).order(LITTLE_ENDIAN);
            record(page, 0, next, "A.java");
            assertThrows(WorkspaceException.class, () -> WindowsHandle.visit(page, name -> fail()));
        }
        for (int length : new int[]{-1, 0, 3, 14, Integer.MAX_VALUE}) {
            ByteBuffer page = ByteBuffer.allocate(80).order(LITTLE_ENDIAN);
            page.putInt(60, length);
            assertThrows(WorkspaceException.class, () -> WindowsHandle.visit(page, name -> fail()));
        }
    }

    @Test
    void rejectsNamesThatAreNotSingleWindowsPathComponents() {
        for (String name : new String[]{"a/b", "a\\b", "a:b", "a\u0000b", "a?b"}) {
            ByteBuffer page = ByteBuffer.allocate(96).order(LITTLE_ENDIAN);
            record(page, 0, 0, name);
            assertThrows(WorkspaceException.class, () -> WindowsHandle.visit(page, value -> fail()));
        }
    }

    @Test
    void stopsBeforeDecodingTheNextBufferedName() {
        ByteBuffer page = ByteBuffer.allocate(168).order(LITTLE_ENDIAN);
        record(page, 0, 80, "A.java");
        record(page, 80, 0, "B.java");
        List<String> names = new ArrayList<>();
        Visitor visitor = new Visitor() {

            @Override
            public void check() {
                if (!names.isEmpty()) {
                    throw new CancellationException();
                }
            }

            @Override
            public void visit(String name) {
                names.add(name);
            }
        };
        assertThrows(CancellationException.class, () -> WindowsHandle.visit(page, visitor));
        assertEquals(List.of("A.java"), names);
    }

    private void record(ByteBuffer page, int start, int next, String name) {
        byte[] bytes = name.getBytes(UTF_16LE);
        page.putInt(start, next);
        page.putInt(start + 60, bytes.length);
        page.put(start + 68, bytes);
    }
}
