package io.foliumprism.workspace.access;

import io.foliumprism.workspace.enums.WorkspaceRejectionReason;
import io.foliumprism.workspace.exception.WorkspaceException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
@EnabledOnOs(value = OS.MAC, architectures = "aarch64")
@EnabledIfSystemProperty(named = "os.version", matches = "26[.].*")
class MacOsWorkspaceAccessTest extends WorkspaceDirectories {

    @Test
    void swappingAParentOrLeafNeverReadsTheOutsideFile() throws Exception {
        Path outside = Files.createDirectory(directory.resolve("outside"));
        Path barrier = Files.writeString(outside.resolve("User.java"), "outside");
        Path parent = Files.createDirectory(input.resolve("src"));
        Path source = Files.writeString(parent.resolve("User.java"), "inside");
        FileTime untouched = FileTime.fromMillis(1_000_000);
        Path movedBarrier = Files.writeString(directory.resolve("replacement"), "moved outside");
        Path original = directory.resolve("original");
        Files.setAttribute(movedBarrier, "lastAccessTime", untouched);
        Files.setAttribute(barrier, "lastAccessTime", untouched);
        WorkspaceAccess access = WorkspaceAccess.authorize(input, scratch, output);
        Path relative = Path.of("src/User.java");
        for (Path target : new Path[]{parent, source}) {
            Path parked = directory.resolve("parked");
            Path alias = Files.createSymbolicLink(directory.resolve("link"), target == parent ? outside : barrier);
            AtomicBoolean running = new AtomicBoolean(true);
            try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
                Future<Integer> swaps = executor.submit(() -> {
                    int count = 0;
                    do {
                        Files.move(target, parked);
                        if (target == parent) {
                            // 此时目录已经移出授权根。旧句柄不能读到移出后才放入的文件。
                            Files.move(parked.resolve("User.java"), original);
                            Files.move(movedBarrier, parked.resolve("User.java"));
                        }
                        Files.move(alias, target);
                        Files.move(target, alias);
                        if (target == parent) {
                            Files.move(parked.resolve("User.java"), movedBarrier);
                            Files.move(original, parked.resolve("User.java"));
                        }
                        Files.move(parked, target);
                        count++;
                    } while (running.get());
                    return count;
                });
                try {
                    for (int i = 0; i < 100; i++) {
                        try {
                            assertEquals("inside", UTF_8.decode(access.read(relative).content()).toString());
                        } catch (WorkspaceException refusal) {
                            assertTrue(Set.of(WorkspaceRejectionReason.LINK, WorkspaceRejectionReason.CHANGED,
                                    WorkspaceRejectionReason.INACCESSIBLE).contains(refusal.reason()), refusal.reason()::name);
                        }
                    }
                } finally {
                    running.set(false);
                }
                assertTrue(swaps.get() > 0);
            }
            Files.delete(alias);
            assertEquals("inside", UTF_8.decode(access.read(relative).content()).toString());
        }
        assertEquals(untouched, Files.getAttribute(movedBarrier, "lastAccessTime"));
        assertEquals(untouched, Files.getAttribute(barrier, "lastAccessTime"));
        assertEquals("outside", Files.readString(barrier));
        assertNotEquals(untouched, Files.getAttribute(barrier, "lastAccessTime"));
    }

    @Test
    void privateRootsRejectSharedPermissionsAndExtendedAccess() throws Exception {
        Files.setPosixFilePermissions(scratch, PosixFilePermissions.fromString("rwxr-x---"));
        assertEquals(WorkspaceRejectionReason.NOT_PRIVATE, assertThrows(WorkspaceException.class,
                () -> WorkspaceAccess.authorize(input, scratch, output)).reason());
        Files.setPosixFilePermissions(scratch, PosixFilePermissions.fromString("rwx------"));
        Process chmod = new ProcessBuilder("/bin/chmod", "+a", "everyone allow list", output.toString()).start();
        assertEquals(0, chmod.waitFor());
        assertEquals(WorkspaceRejectionReason.NOT_PRIVATE, assertThrows(WorkspaceException.class,
                () -> WorkspaceAccess.authorize(input, scratch, output)).reason());
    }

    @Test
    void refusesPipesBeforeOpeningAndChecksDirectoryAccess() throws Exception {
        Path pipe = input.resolve("Pipe.java");
        Process mkfifo = new ProcessBuilder("/usr/bin/mkfifo", pipe.toString()).start();
        assertEquals(0, mkfifo.waitFor());
        WorkspaceAccess access = WorkspaceAccess.authorize(input, scratch, output);
        assertEquals(WorkspaceRejectionReason.NOT_REGULAR, assertThrows(WorkspaceException.class,
                () -> access.read(pipe.getFileName())).reason());
        Files.setPosixFilePermissions(input, PosixFilePermissions.fromString("---------"));
        try {
            assertEquals(WorkspaceRejectionReason.INACCESSIBLE, assertThrows(WorkspaceException.class,
                    () -> WorkspaceAccess.authorize(input, scratch, output)).reason());
        } finally {
            Files.setPosixFilePermissions(input, PosixFilePermissions.fromString("rwx------"));
        }
    }
}
