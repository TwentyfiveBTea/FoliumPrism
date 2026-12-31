package io.foliumprism.model;

import io.foliumprism.identity.StableIds;
import io.foliumprism.workspace.input.FileFingerprint;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static io.foliumprism.workspace.enums.ProjectionState.*;
import static org.junit.jupiter.api.Assertions.*;

class InputFactTest {

    @Test
    void connectsWorkspaceRecordsToExistingInputKeysWithoutRetainingMutableLists() {
        UUID workspace = UUID.randomUUID();
        String repo = StableIds.repository(workspace, "orders");
        String module = StableIds.module(workspace, repo, "app", "main");
        List<String> roots = new ArrayList<>(List.of("src/main/java"));
        SourceModule source = new SourceModule(repo, "app", roots);
        roots.clear();
        assertEquals(module, source.id(workspace));
        assertEquals(List.of("src/main/java"), source.sourceRoots());
        String path = "src/main/java/App.java";
        SourceFile file = new SourceFile(repo, module, path, FileFingerprint.javaSource(ByteBuffer.allocate(0)));
        assertEquals(StableIds.file(workspace, repo, path), file.id(workspace));
        assertThrows(IllegalArgumentException.class, () -> new SourceModule(repo, "app", List.of("../unsafe")));
        assertThrows(IllegalArgumentException.class, () -> new SourceFile(repo, module, path, FileFingerprint.unavailable()));
    }

    @Test
    void neverStoresConfigurationBytesOrUnapprovedValues() {
        FileFingerprint raw = FileFingerprint.javaSource(ByteBuffer.allocate(0));
        assertThrows(IllegalArgumentException.class, () -> new SourceFile("repo", "module", "app.yaml", raw));
        assertThrows(IllegalArgumentException.class, () ->
                new Configuration("service", "file", 0, RESTRICTED, "private", List.of()));
        Configuration config = new Configuration("service", "file", 0, UNKNOWN, null, List.of());
        assertFalse(config.data().containsKey("public_value"));
        assertThrows(IllegalArgumentException.class, () ->
                new Configuration("service", "file", 0, KNOWN, "http://private", List.of()));
    }
}
