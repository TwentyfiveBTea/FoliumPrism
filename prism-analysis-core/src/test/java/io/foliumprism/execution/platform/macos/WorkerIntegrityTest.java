package io.foliumprism.execution.platform.macos;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.*;

class WorkerIntegrityTest {

    private static final String HASH = "0123456789abcdef0123456789abcdef01234567";
    private static final String ENTRY = "META-INF/foliumprism/worker-macos-v3.cdhash";

    @TempDir
    Path directory;

    private Path host(String name, String value) throws IOException {
        Path jar = Files.createTempFile(directory, "core", ".jar");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
            zip.putNextEntry(new ZipEntry(name));
            zip.write(value.getBytes(US_ASCII));
        }
        return jar;
    }

    @Test
    void readsOnlyThePinnedDigestOfTheMatchingPolicyFromTheHost() throws IOException {
        assertEquals(HASH, MacOsWorker.readDigest(host(ENTRY, HASH)));
        assertNull(MacOsWorker.readDigest(host(ENTRY.replace("v3", "v2"), HASH)));
        for (String invalid : new String[]{"", HASH.toUpperCase(), HASH + "\n", "x".repeat(40), HASH.repeat(100)}) {
            assertNull(MacOsWorker.readDigest(host(ENTRY, invalid)));
        }
        assertNull(MacOsWorker.readDigest(directory));
        assertNull(MacOsWorker.readDigest(Files.writeString(directory.resolve("bad.jar"), HASH)));
        assertNull(MacOsWorker.readDigest(directory.resolve("missing.jar")));
    }
}
