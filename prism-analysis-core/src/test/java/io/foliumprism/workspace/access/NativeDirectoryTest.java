package io.foliumprism.workspace.access;

import com.sun.management.UnixOperatingSystemMXBean;
import io.foliumprism.workspace.access.SecureFileAccess.DirectoryRequest;
import io.foliumprism.workspace.access.SecureFileAccess.Entry;
import io.foliumprism.workspace.access.SecureFileAccess.Identity;
import io.foliumprism.workspace.access.SecureFileAccess.Lookup;
import io.foliumprism.workspace.access.SecureFileAccess.Visitor;
import io.foliumprism.workspace.exception.WorkspaceException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.parallel.Isolated;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;

import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 通过宿主实际提供的文件访问实现检查相对路径和目录流
 */
@Isolated
@Timeout(10)
@EnabledIf("hasFileAccess")
class NativeDirectoryTest extends WorkspaceDirectories {

    private SecureFileAccess files;
    private Identity root;

    @BeforeEach
    void authorize() throws WorkspaceException {
        files = FileAccessProvider.current();
        root = files.inspect(new DirectoryRequest(input, false)).getLast();
    }

    private Lookup lookup(String name) {
        return new Lookup(input, root, Path.of(name));
    }

    @Test
    void distinguishesDirectoriesFilesAndMissingComponents() throws IOException {
        Path source = Files.createDirectories(input.resolve("src/main"));
        Files.writeString(source.resolve("User.java"), "class User {}");
        Entry folder = files.lookup(lookup("src/main"));
        assertTrue(folder.directory());
        assertEquals(0, folder.size());
        assertEquals(files.inspect(new DirectoryRequest(source, false)).getLast(), folder.identity());
        Entry file = files.lookup(lookup("src/main/User.java"));
        assertFalse(file.directory());
        assertEquals(13, file.size());
        assertNull(files.lookup(lookup("src/main/Missing.java")));
        assertNull(files.lookup(lookup("src/test/java")));
    }

    @Test
    void rejectsEscapesBeforeCheckingForMissingComponents() {
        for (String path : new String[]{"", ".", "../missing", "missing/../child", input.toString()}) {
            assertEquals(INVALID_PATH, assertThrows(WorkspaceException.class, () -> files.lookup(lookup(path))).reason());
        }
    }

    @Test
    void listsOnlyDirectChildrenAndPreservesTheirNames() throws IOException {
        Path folder = Files.createDirectories(input.resolve("src/main"));
        Lookup request = lookup("src/main");
        Identity expected = files.lookup(request).identity();
        files.list(request, expected, name -> fail());
        Files.writeString(folder.resolve("用户.java"), "class User {}");
        Files.writeString(folder.resolve(".hidden"), "hidden");
        Files.writeString(Files.createDirectory(folder.resolve("nested")).resolve("Other.java"), "");
        List<String> visited = new ArrayList<>();
        files.list(request, expected, visited::add);
        assertEquals(List.of(".hidden", "nested", "用户.java"), visited.stream().sorted().toList());
    }

    @Test
    void refusesLinksAndNonDirectoryComponentsEvenWhenTheLeafIsAbsent() throws IOException {
        Path outside = Files.writeString(directory.resolve("User.java"), "private");
        Files.createSymbolicLink(input.resolve("alias"), directory);
        Files.createSymbolicLink(input.resolve("broken"), directory.resolve("missing"));
        Files.createLink(input.resolve("hard"), outside);
        Files.createFile(input.resolve("file"));
        for (String name : new String[]{"alias", "alias/missing", "broken", "hard", "file/missing"}) {
            assertThrows(WorkspaceException.class, () -> files.lookup(lookup(name)), name);
        }
    }

    @Test
    void refusesReboundDirectoriesAndRootsBeforeDeliveringNames() throws IOException {
        Lookup request = lookup("src");
        Path source = Files.createDirectory(input.resolve("src"));
        Identity original = files.lookup(request).identity();
        Files.move(source, directory.resolve("previous"));
        Files.createFile(Files.createDirectory(source).resolve("Other.java"));
        assertEquals(CHANGED, assertThrows(WorkspaceException.class,
                () -> files.list(request, original, name -> fail())).reason());
        Files.move(input, directory.resolve("oldRoot"));
        Files.createDirectory(input);
        assertEquals(CHANGED, assertThrows(WorkspaceException.class, () -> files.lookup(request)).reason());
    }

    @Test
    void visitorFailureStopsEnumerationAndReleasesHandles() throws IOException {
        Path source = Files.createDirectory(input.resolve("src"));
        Files.createFile(source.resolve("One.java"));
        Files.createFile(source.resolve("Two.java"));
        Lookup request = lookup("src");
        Identity expected = files.lookup(request).identity();
        List<String> visited = new ArrayList<>();
        WorkspaceException stop = new WorkspaceException(LIMIT_EXCEEDED);
        assertSame(stop, assertThrows(WorkspaceException.class, () -> files.list(request, expected, name -> {
            visited.add(name);
            throw stop;
        })));
        assertEquals(1, visited.size());
        Files.move(source, directory.resolve("released"));
    }

    @Test
    void checksCancellationEvenBeforeAskingWhetherMoreEntriesExist() throws IOException {
        Path source = Files.createDirectory(input.resolve("src"));
        Files.createFile(source.resolve("Only.java"));
        Lookup request = lookup("src");
        Identity expected = files.lookup(request).identity();
        CancellationException stop = new CancellationException();
        Visitor visitor = new Visitor() {

            private boolean cancelled;

            @Override
            public void check() {
                if (cancelled) {
                    throw stop;
                }
            }

            @Override
            public void visit(String name) {
                assertEquals("Only.java", name);
                cancelled = true;
            }
        };
        assertSame(stop, assertThrows(CancellationException.class, () -> files.list(request, expected, visitor)));
        Files.move(source, directory.resolve("released"));
    }

    @Test
    @EnabledOnOs(OS.MAC)
    void refusesFurtherCallbacksAfterAncestorReplacement() throws IOException {
        Path parent = Files.createDirectory(input.resolve("src"));
        Path source = Files.createDirectory(parent.resolve("main"));
        Files.createFile(source.resolve("One.java"));
        Files.createFile(source.resolve("Two.java"));
        Lookup request = lookup("src/main");
        Identity expected = files.lookup(request).identity();
        List<String> visited = new ArrayList<>();
        assertEquals(CHANGED, assertThrows(WorkspaceException.class, () -> files.list(request, expected, name -> {
            visited.add(name);
            if (visited.size() == 1) {
                assertDoesNotThrow(() -> Files.move(parent, directory.resolve("outside")));
                assertDoesNotThrow(() -> Files.createDirectories(source));
            }
        })).reason());
        assertEquals(1, visited.size());
    }

    @Test
    @EnabledOnOs(OS.MAC)
    void interruptedDirectoryStreamsDoNotAccumulateDescriptors() throws IOException {
        Files.createFile(Files.createDirectory(input.resolve("src")).resolve("User.java"));
        Lookup request = lookup("src");
        Identity expected = files.lookup(request).identity();
        WorkspaceException stop = new WorkspaceException(LIMIT_EXCEEDED);
        // 先完成目录流和断言相关类的加载，避免首次初始化影响进程级描述符计数
        files.list(request, expected, name -> assertEquals("User.java", name));
        UnixOperatingSystemMXBean system = ManagementFactory.getPlatformMXBean(UnixOperatingSystemMXBean.class);
        long before = system.getOpenFileDescriptorCount();
        for (int i = 0; i < 32; i++) {
            assertSame(stop, assertThrows(WorkspaceException.class, () -> files.list(request, expected, name -> {
                throw stop;
            })));
        }
        assertTrue(system.getOpenFileDescriptorCount() <= before);
    }

    @Test
    @EnabledOnOs(OS.MAC)
    void rejectsPipesAndInaccessibleDirectories() throws Exception {
        Path pipe = input.resolve("pipe");
        assertEquals(0, new ProcessBuilder("/usr/bin/mkfifo", pipe.toString()).start().waitFor());
        assertEquals(NOT_REGULAR, assertThrows(WorkspaceException.class, () -> files.lookup(lookup("pipe"))).reason());
        Path source = Files.createDirectory(input.resolve("src"));
        Files.setPosixFilePermissions(source, PosixFilePermissions.fromString("r--------"));
        try {
            assertEquals(INACCESSIBLE, assertThrows(WorkspaceException.class, () -> files.lookup(lookup("src"))).reason());
        } finally {
            Files.setPosixFilePermissions(source, PosixFilePermissions.fromString("rwx------"));
        }
    }
}
