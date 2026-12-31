package io.foliumprism.workspace.access;

import io.foliumprism.workspace.access.SecureFileAccess.Entry;
import io.foliumprism.workspace.access.SecureFileAccess.Lookup;
import io.foliumprism.workspace.access.SecureFileAccess.ReadRequest;
import io.foliumprism.workspace.exception.WorkspaceException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.nio.file.Files;
import java.nio.file.Path;

import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.CHANGED;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIf("hasFileAccess")
class ObservedReadTest extends WorkspaceDirectories {

    @Test
    void rejectsReplacementEvenIfOriginalIsRestoredBeforeNextLookup() throws Exception {
        Path file = Files.writeString(input.resolve("Order.java"), "class A {}");
        SecureFileAccess files = FileAccessProvider.current();
        WorkspaceAccess.Root root = WorkspaceAccess.root(files, input, false);
        Lookup lookup = new Lookup(input, root.chain().getLast(), file.getFileName());
        Entry expected = files.lookup(lookup);
        ReadRequest request = new ReadRequest(input, lookup.expected, lookup.relative, 10, expected);
        assertTrue(files.read(request).isReadOnly());
        Path saved = Files.move(file, directory.resolve("original"));
        Files.writeString(file, "class B {}");
        try {
            assertEquals(CHANGED, assertThrows(WorkspaceException.class, () -> files.read(request)).reason());
        } finally {
            Files.delete(file);
            Files.move(saved, file);
        }
        assertEquals(expected.identity(), files.lookup(lookup).identity());
    }
}
