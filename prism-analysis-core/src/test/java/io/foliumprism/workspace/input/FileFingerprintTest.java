package io.foliumprism.workspace.input;

import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.input.FileFingerprint.Field;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.foliumprism.workspace.enums.ProjectionState.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class FileFingerprintTest {

    private final String key = "spring.application.name";
    private final String line = key + "=products\r\n";

    @Test
    void canonicalProjectionLengthAndDigestAreIndependentOfPrivateContent() throws WorkspaceException {
        SourceText source = SourceText.decode(UTF_8.encode(line + "password=synthetic_secret"));
        FileFingerprint result = FileFingerprint.project(source, List.of(new Field(key, 0, KNOWN, "products", 0, 32)));
        assertEquals("PROJECTION", result.kind().name());
        assertEquals(55, result.byteLength());
        assertEquals("3a4f5ebff942c481bcc87b8dcff7379bb32e4cb4cc2f9415ea5ca8ef2edced49", result.digest());
        FileFingerprint omitted = FileFingerprint.unavailable();
        assertEquals("UNAVAILABLE", omitted.kind().name());
        assertNull(omitted.digest());
        assertNull(omitted.byteLength());
    }

    @Test
    void enforcesAllowedFieldsSourceOrderAndPublicValues() throws WorkspaceException {
        SourceText source = SourceText.decode(UTF_8.encode(line.repeat(2)));
        Field first = new Field(key, 0, UNKNOWN, null, 0, 32);
        Field second = new Field(key, 1, RESTRICTED, null, 34, 66);
        assertNotNull(FileFingerprint.project(source, List.of(first, second)).digest());
        assertThrows(WorkspaceException.class, () -> FileFingerprint.project(source, List.of(first, first)));
        assertThrows(WorkspaceException.class, () -> FileFingerprint.project(source, List.of(second, first)));
        for (Field invalid : List.of(new Field("password", 0, KNOWN, "synthetic_secret", 0, 32),
                new Field(key, 0, KNOWN, "10.20.30.40", 0, 32),
                new Field(key, 0, KNOWN, "synthetic_secret", 0, 32),
                new Field(key, 0, CONFLICT, "synthetic_secret", 0, 32),
                new Field(key, 0, KNOWN, "${secret:synthetic_secret}", 0, 32),
                new Field(key, 0, KNOWN, "products", 0, 33),
                new Field(key, 0, KNOWN, "products", 0, 69))) {
            assertThrows(WorkspaceException.class, () -> FileFingerprint.project(source, List.of(invalid)));
            assertFalse(invalid.toString().contains("synthetic_secret"));
        }
    }
}
