package io.foliumprism.workspace.sample;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

// 初始化阶段的样例夹具依赖 unix:nlink，正式读取另由跨平台契约测试验证。
@EnabledOnOs({OS.MAC, OS.LINUX})
class WorkspaceReadTest {

    @TempDir
    Path directory;

    @Test
    void readsOnlyTheSelectedFileWithoutExecutingItsContents() throws IOException {
        Path root = Files.createDirectory(directory.resolve("sample"));
        Path file = Files.writeString(root.resolve("build.sh"), "touch unexpected\n");
        byte[] original = Files.readAllBytes(file);
        byte[] copy = SampleReader.read(root, file.getFileName());
        assertArrayEquals(original, copy);
        copy[0] = 0;
        assertArrayEquals(original, Files.readAllBytes(file));
        assertFalse(Files.exists(root.resolve("unexpected")));
    }

    @Test
    void rejectsTraversalAndLinksEvenWhenTheDestinationExists() throws IOException {
        Path root = Files.createDirectory(directory.resolve("sample"));
        Path outside = Files.writeString(directory.resolve("outside.txt"), "synthetic-private-marker");
        Files.createLink(root.resolve("hard"), outside);
        Files.createSymbolicLink(root.resolve("alias"), outside);
        Files.createSymbolicLink(root.resolve("loop"), Path.of("loop"));
        Files.createSymbolicLink(root.resolve("parent"), directory);
        for (Path request : new Path[]{outside, Path.of("../outside.txt"), Path.of("alias"),
                Path.of("hard"), Path.of("loop"), Path.of("parent/outside.txt"), Path.of("."), Path.of("missing")}) {
            IOException error = assertThrows(IOException.class, () -> SampleReader.read(root, request));
            assertFalse(error.getMessage().contains("synthetic-private-marker"));
            assertFalse(error.getMessage().contains(directory.toString()));
        }
    }

    @Test
    void readsOnlyTheAuthorizedJavaFileAndRejectsReplacementLinks() throws IOException {
        Path root = Files.createDirectory(directory.resolve("sample"));
        Path file = Files.writeString(root.resolve("User.java"), "class User {}");
        Path other = Files.writeString(directory.resolve("User.java"), "class Other {}");
        assertArrayEquals(Files.readAllBytes(file), SampleReader.read(root, Path.of("User.java")));
        assertThrows(IOException.class, () -> SampleReader.read(root, Path.of("../User.java")));
        Files.delete(file);
        Files.createSymbolicLink(file, other);
        assertThrows(IOException.class, () -> SampleReader.read(root, Path.of("User.java")));
        assertEquals("class Other {}", Files.readString(other));
    }

    @Test
    void refusesOversizedInputInsteadOfReturningAPrefix() throws IOException {
        Path file = Files.write(directory.resolve("fixture"), new byte[4097]);
        assertThrows(IOException.class, () -> SampleReader.read(directory, file.getFileName()));
    }
}
