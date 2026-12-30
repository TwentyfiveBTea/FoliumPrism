package io.foliumprism.workspace.sample;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/**
 * 仅在宿主独占、不会并发替换的临时目录内读取单层样例。
 * 这里不接受目标仓库，单次路径检查无法防止不受信目录被并发替换。
 */
final class SampleReader {

    private static final int MAX_SAMPLE_FILE_BYTES = 4 * 1024;

    private SampleReader() {}

    static byte[] read(Path root, Path name) throws IOException {
        if (name.isAbsolute() || name.getNameCount() != 1 || name.toString().isBlank()
                || name.toString().equals(".") || name.toString().equals("..")
                || !Files.isDirectory(root, NOFOLLOW_LINKS)) {
            throw new IOException("样例路径不在允许范围内");
        }
        Path file = root.resolve(name);
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)
                || !file.getFileSystem().supportedFileAttributeViews().contains("unix")
                || !Integer.valueOf(1).equals(Files.getAttribute(file, "unix:nlink", NOFOLLOW_LINKS))) {
            throw new IOException("无法确认样例文件的唯一归属");
        }
        try (InputStream input = Files.newInputStream(file, NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(MAX_SAMPLE_FILE_BYTES + 1);
            if (bytes.length > MAX_SAMPLE_FILE_BYTES) {
                throw new IOException("样例文件超限");
            }
            return bytes;
        }
    }
}
