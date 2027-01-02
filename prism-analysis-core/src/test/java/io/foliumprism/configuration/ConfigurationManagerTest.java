package io.foliumprism.configuration;

import io.foliumprism.configuration.Settings.Source;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 使用虚构主目录，验证用户配置的读写、授权边界与作用域
 */
@EnabledOnOs(value = OS.MAC, architectures = "aarch64")
@EnabledIfSystemProperty(named = "os.version", matches = "26[.].*")
class ConfigurationManagerTest {

    private static final String FILES = "budget.max-files";
    private static final UUID WORKSPACE = UUID.randomUUID();

    @TempDir
    Path temporary;
    private Path home;
    private Path directory;
    private Path file;
    private ConfigurationManager manager;

    @BeforeEach
    void prepareHome() throws IOException {
        home = temporary.toRealPath();
        directory = home.resolve(".foliumprism");
        file = directory.resolve("config.yaml");
        manager = new ConfigurationManager(home, settings -> {
            if (Long.parseLong(settings.values().getOrDefault(FILES, "1")) > 50) {
                throw new IllegalArgumentException("超出宿主配置");
            }
        });
    }

    @Test
    void globalChangesSurviveNewSessionsAndUnsetRestoresDefaults() throws IOException {
        Files.writeString(home.resolve("config.yaml"), "invalid");
        assertTrue(manager.list(null, Map.of()).values().isEmpty());
        assertFalse(Files.exists(directory));

        manager.set(null, FILES, "35");
        manager.set(null, "output.naming", "readable");
        manager.set(null, "budget.max-temp-size", "3KiB");
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(directory)));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
        ConfigurationManager reopened = new ConfigurationManager(home, settings -> {});
        assertEquals("35", reopened.get(null, Map.of(), FILES).orElseThrow());
        assertEquals("3072", reopened.get(null, Map.of(), "budget.max-temp-size").orElseThrow());
        assertEquals(Source.GLOBAL, reopened.list(null, Map.of()).sources().get("output.naming"));
        reopened.unset(null, FILES);
        assertTrue(manager.get(null, Map.of(), FILES).isEmpty());
        assertEquals("readable", manager.get(null, Map.of(), "output.naming").orElseThrow());
    }

    @Test
    void workspaceChangesStayPrivateAndRuntimeNeverPersists() throws IOException {
        manager.set(null, FILES, "35");
        byte[] before = Files.readAllBytes(file);
        manager.set(WORKSPACE, FILES, "20");
        assertEquals(Source.WORKSPACE, manager.list(WORKSPACE, Map.of()).sources().get(FILES));
        assertEquals("35", manager.get(UUID.randomUUID(), Map.of(), FILES).orElseThrow());
        Map<String, String> runtime = Map.of(FILES, "10");
        assertEquals("10", manager.get(WORKSPACE, runtime, FILES).orElseThrow());
        assertEquals(Source.RUNTIME, manager.list(WORKSPACE, runtime).sources().get(FILES));
        assertEquals("20", manager.get(WORKSPACE, Map.of(), FILES).orElseThrow());
        ConfigurationManager reopened = new ConfigurationManager(home, settings -> {});
        assertEquals("35", reopened.get(WORKSPACE, Map.of(), FILES).orElseThrow());
        manager.unset(WORKSPACE, FILES);
        assertEquals(Source.GLOBAL, manager.list(WORKSPACE, Map.of()).sources().get(FILES));
        assertArrayEquals(before, Files.readAllBytes(file));
    }

    @Test
    void failedValidationPreservesThePreviousState() throws IOException {
        assertThrows(IllegalArgumentException.class, () -> manager.set(null, FILES, "51"));
        assertFalse(Files.exists(directory));
        manager.set(null, FILES, "30");
        manager.set(WORKSPACE, FILES, "20");
        byte[] before = Files.readAllBytes(file);
        assertThrows(IllegalArgumentException.class, () -> manager.set(null, FILES, "60"));
        assertThrows(IllegalArgumentException.class, () -> manager.set(WORKSPACE, FILES, "60"));
        assertThrows(IllegalArgumentException.class,
                () -> manager.validate(WORKSPACE, Map.of(FILES, "60")));
        assertThrows(IllegalArgumentException.class, () -> manager.set(null, "budget.mode", "invalid"));
        assertThrows(IllegalArgumentException.class, () -> manager.get(null, Map.of(), "unknown"));
        assertThrows(IllegalArgumentException.class, () -> manager.unset(WORKSPACE, "unknown"));
        assertArrayEquals(before, Files.readAllBytes(file));
        assertEquals("20", manager.get(WORKSPACE, Map.of(), FILES).orElseThrow());
    }

    @Test
    void invalidGlobalSettingsCannotBeHiddenOrOverwritten() throws IOException {
        manager.set(null, FILES, "30");
        Files.writeString(file, "version: 1\nbudget: {max-files: 75}");
        assertThrows(IllegalArgumentException.class, () -> manager.validate(WORKSPACE, Map.of(FILES, "1")));
        assertThrows(IllegalArgumentException.class, () -> manager.set(null, FILES, "75"));
        Files.writeString(file, "version: 1\nunknown: xyz");
        assertThrows(IllegalArgumentException.class, () -> manager.set(null, FILES, "40"));
        assertEquals("version: 1\nunknown: xyz", Files.readString(file));
    }

    @Test
    void rejectsUnsafeFileTypesAndPermissions() throws IOException {
        manager.set(null, FILES, "20");
        Path other = Files.move(file, home.resolve("other"));
        Files.createSymbolicLink(file, other);
        assertThrows(IOException.class, () -> manager.validate(null, Map.of()));
        assertThrows(IOException.class, () -> manager.set(null, FILES, "30"));
        Files.delete(file);
        Files.createLink(file, other);
        assertThrows(IOException.class, () -> manager.set(null, FILES, "30"));
        Files.delete(file);
        Files.move(other, file);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
        assertThrows(IOException.class, () -> manager.validate(null, Map.of()));
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwxr-xr-x"));
        assertThrows(IOException.class, () -> manager.set(null, FILES, "30"));
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        assertEquals("20", manager.get(null, Map.of(), FILES).orElseThrow());
        Files.write(file, new byte[65537]);
        assertThrows(IOException.class, () -> manager.validate(null, Map.of()));
    }

    @Test
    void refusesLinkedDirectoriesIncludingAncestorsAndNonCanonicalHome() throws IOException {
        Path other = Files.createDirectory(home.resolve("other"));
        Files.createSymbolicLink(directory, other);
        assertThrows(IOException.class, () -> manager.set(null, FILES, "20"));
        assertFalse(Files.exists(other.resolve("config.yaml")));
        Path child = Files.createDirectory(other.resolve("child"));
        ConfigurationManager linked = new ConfigurationManager(directory.resolve("child"), settings -> {});
        assertThrows(IOException.class, () -> linked.set(null, FILES, "20"));
        assertFalse(Files.exists(child.resolve(".foliumprism")));
        assertThrows(IllegalArgumentException.class, () -> new ConfigurationManager(Path.of("."), settings -> {}));
        assertThrows(IllegalArgumentException.class,
                () -> new ConfigurationManager(child.resolve(".."), settings -> {}));
    }

    @Test
    void competingWritersCannotBothCommitTheSameBase() throws IOException {
        manager.set(null, FILES, "1");
        ConfigurationManager competing = new ConfigurationManager(home, settings ->
                assertThrows(IOException.class, () -> manager.set(null, FILES, "2")));
        competing.set(null, FILES, "3");
        assertEquals("3", manager.get(null, Map.of(), FILES).orElseThrow());
    }

    @Test
    void refusesChangesToFileOrDirectoryDuringValidation() throws IOException {
        manager.set(null, FILES, "1");
        Path replacement = home.resolve("replacement");
        Files.writeString(replacement, "version: 1\nbudget: {max-files: 42}");
        Files.setPosixFilePermissions(replacement, PosixFilePermissions.fromString("rw-------"));
        ConfigurationManager changedFile = new ConfigurationManager(home,
                settings -> assertDoesNotThrow(() -> Files.move(replacement, file,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING)));
        assertThrows(IOException.class, () -> changedFile.set(null, FILES, "3"));
        assertEquals("42", manager.get(null, Map.of(), FILES).orElseThrow());

        Path moved = home.resolve("moved");
        ConfigurationManager changedRoot = new ConfigurationManager(home, settings ->
                assertDoesNotThrow(() -> Files.move(directory, moved)));
        assertThrows(IOException.class, () -> changedRoot.set(null, FILES, "4"));
        assertFalse(Files.exists(directory));
        assertEquals("version: 1\nbudget: {max-files: 42}", Files.readString(moved.resolve("config.yaml")));
    }
}
