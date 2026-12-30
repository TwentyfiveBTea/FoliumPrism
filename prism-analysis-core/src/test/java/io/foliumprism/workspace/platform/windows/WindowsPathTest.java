package io.foliumprism.workspace.platform.windows;

import io.foliumprism.workspace.enums.WorkspaceRejectionReason;
import io.foliumprism.workspace.exception.WorkspaceException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class WindowsPathTest {

    @Test
    void acceptsOnlyLocalDrivePathsWithUnambiguousComponents() throws WorkspaceException {
        WindowsPath.validate("C:\\工作区\\src\\User.java");
        WindowsPath.validate("d:\\test data\\company.java");
        for (String path : new String[]{"C:User.java", "\\User.java", "\\\\host\\share\\User.java",
                "\\\\?\\C:\\User.java", "\\\\.\\C:\\User.java", "C:\\User.java:secret",
                "C:\\folder.\\User.java", "C:\\folder \\User.java", "C:\\..\\User.java",
                "C:\\CON.java", "C:\\aux.log.java", "C:\\com¹.java", "C:\\LPT2.java",
                "C:\\PROGRA~1\\User.java", "C:\\.\\User.java", "C:\\src/User.java"}) {
            assertEquals(WorkspaceRejectionReason.INVALID_PATH,
                    assertThrows(WorkspaceException.class, () -> WindowsPath.validate(path)).reason(), path);
        }
    }
}
