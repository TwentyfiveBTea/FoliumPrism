package io.foliumprism.workspace.access;

import io.foliumprism.workspace.enums.WorkspaceRejectionReason;
import io.foliumprism.workspace.exception.WorkspaceException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class RepositoryGateTest {

    @Test
    void rejectsRealAnalysisBeforeEvenInspectingTheRoots(@TempDir Path directory) throws IOException {
        Path unknown = directory.resolve("SYNTHETIC_PRIVATE");
        WorkspaceException failure = assertThrows(WorkspaceException.class,
                () -> WorkspaceAccess.forAnalysis(unknown, unknown, unknown));
        assertEquals(WorkspaceRejectionReason.ISOLATION_UNAVAILABLE, failure.reason());
        assertFalse(failure.toString().contains("SYNTHETIC_PRIVATE"));
        assertFalse(Files.exists(unknown));
    }
}
