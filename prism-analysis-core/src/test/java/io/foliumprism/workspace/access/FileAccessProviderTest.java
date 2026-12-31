package io.foliumprism.workspace.access;

import io.foliumprism.workspace.enums.WorkspaceRejectionReason;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.platform.macos.MacOsSecureFileAccess;
import io.foliumprism.workspace.platform.windows.WindowsSecureFileAccess;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class FileAccessProviderTest {

    @Test
    void selectsMacOsWithoutOpeningFiles() throws WorkspaceException {
        assertInstanceOf(MacOsSecureFileAccess.class, FileAccessProvider.select("Mac OS X", "aarch64", "26.3.1"));
    }

    @Test
    void selectsWindowsWithoutLoadingWindowsLibraries() throws WorkspaceException {
        assertInstanceOf(WindowsSecureFileAccess.class, FileAccessProvider.select("Windows 11", "amd64", "10.0"));
        assertInstanceOf(WindowsSecureFileAccess.class, FileAccessProvider.select("Windows 10", "aarch64", "10.0"));
    }

    @Test
    void rejectsUnsupportedHostsWithoutFallingBackToOrdinaryReads() {
        for (String os : new String[]{"Linux", "FreeBSD", "Unknown", "Darwin"}) {
            assertUnsupported(os, "amd64", "26.3");
        }
        assertUnsupported("Mac OS X", "x86_64", "26.3");
        assertUnsupported("Mac OS X", "aarch64", "15.5");
        assertUnsupported("Mac OS X", "aarch64", "26.");
        assertUnsupported("Mac OS X", "aarch64", "26.invalid");
        assertUnsupported("Windows 11", "x86", "10.0");
    }

    private void assertUnsupported(String os, String arch, String version) {
        WorkspaceException failure = assertThrows(WorkspaceException.class,
                () -> FileAccessProvider.select(os, arch, version));
        assertEquals(WorkspaceRejectionReason.UNSUPPORTED, failure.reason());
    }
}
