package io.foliumprism.workspace.git;

import io.foliumprism.workspace.enums.WorkspaceRejectionReason;
import io.foliumprism.workspace.exception.WorkspaceException;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.zip.DeflaterOutputStream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 只在内存合成松散对象和索引，不调用 Git 或打开仓库
 */
class GitStateTest implements GitState.Metadata {

    private static final String SOURCE = "src/订单.java";
    private final Map<String, byte[]> files = new HashMap<>();

    @Test
    void comparesFrozenBytesWithSelectedBlobsInVerifiedCommit() throws IOException {
        String revision = commit(entry("订单.java", "source"));
        index(new Entry(SOURCE, "source", 0));
        ByteBuffer source = UTF_8.encode("!source").position(1).asReadOnlyBuffer();

        GitState clean = GitState.inspect(this, Map.of(SOURCE, source), path -> path.startsWith("src/"));
        assertEquals("GIT", clean.vcs());
        assertEquals(revision, clean.revision());
        assertEquals(false, clean.dirty());
        assertEquals(List.of(), clean.changes());
        assertEquals(1, source.position());

        GitState dirty = GitState.inspect(this, Map.of(SOURCE, UTF_8.encode("edited")), path -> path.startsWith("src/"));
        assertEquals(revision, dirty.revision());
        assertEquals(true, dirty.dirty());
        assertEquals(List.of(List.of(SOURCE, "MODIFIED")), dirty.changes());
    }

    @Test
    void classifiesStagedUnstagedAndConflictedPathsOnlyInScope() throws IOException {
        String revision = commit(entry("B.java", "origin"), entry("C.java", "origin"), entry("D.java", "origin"));
        files.put("HEAD", revision.getBytes(UTF_8));
        index(new Entry("Other.java", "excluded", 0), new Entry("src/A.java", "added", 0),
                new Entry("src/B.java", "base", 1), new Entry("src/B.java", "left", 2),
                new Entry("src/B.java", "right", 3), new Entry("src/C.java", "origin", 0),
                new Entry("src/D.java", "staged", 0));
        Map<String, ByteBuffer> inputs = Map.of("src/A.java", UTF_8.encode("added"),
                "src/B.java", UTF_8.encode("origin"), "src/D.java", UTF_8.encode("origin"),
                "src/E.java", UTF_8.encode("untracked"));
        GitState state = GitState.inspect(this, inputs, path -> path.startsWith("src/"));
        assertEquals(revision, state.revision());
        assertEquals(true, state.dirty());
        assertEquals(List.of(List.of("src/A.java", "ADDED"), List.of("src/B.java", "CONFLICT"),
                List.of("src/C.java", "DELETED"), List.of("src/D.java", "MODIFIED"),
                List.of("src/E.java", "UNTRACKED")), state.changes());
        assertFalse(state.toString().contains("src/"));
        assertThrows(UnsupportedOperationException.class, () -> state.changes().clear());
    }

    @Test
    void neverExportsUntrustedPathComponentsFromDeletedFiles() throws IOException {
        index();
        for (String name : List.of("private\nname.java", "invalid?.java", "invalid|name.java", "name\\file.java")) {
            commit(entry(name, "origin"));
            assertEquals(GitState.unknown(), GitState.inspect(this, Map.of(), path -> path.startsWith("src/")));
        }
        commit(entry("订单.java", "source"));
        for (String name : List.of("../outside.java", ".git/name.java", "src//empty.java", "src/invalid?.java")) {
            index(new Entry(name, "source", 0));
            assertUnknown();
        }
    }

    @Test
    void doesNotFollowRedirectsOrGuessMissingRevisions() throws IOException {
        assertEquals("DIRECTORY", GitState.directory().vcs());
        for (GitState state : List.of(GitState.directory(), GitState.unknown())) {
            assertNull(state.revision());
            assertNull(state.dirty());
            assertNull(state.changes());
        }
        assertUnknown();
        for (String ref : List.of("gitdir: ../external", "ref: /refs/heads/main", "ref: refs/heads/../../config",
                "ref: refs/heads/main\\..\\config", "ref: refs/heads/main\nmalformed", "ref: refs/heads/main")) {
            files.put("HEAD", ref.getBytes(UTF_8));
            assertUnknown();
        }
    }

    @Test
    void rejectsMissingBadOrUnsupportedIndexInsteadOfAssumingClean() throws IOException {
        commit(entry("订单.java", "source"));
        assertUnknown();
        index(new Entry(SOURCE, "source", 0));
        byte[] data = files.get("index");
        data[12] ^= 1;
        assertUnknown();
        data[7] = 4;
        checksum(data);
        assertUnknown();
        data[7] = 2;
        byte[] extension = Arrays.copyOf(data, data.length + 8);
        ByteBuffer header = ByteBuffer.wrap(extension).slice(data.length - 20, 8);
        header.put("link".getBytes(UTF_8)).putInt(0);
        files.put("index", extension);
        checksum(extension);
        assertUnknown();
        header.rewind().put("TEST".getBytes(UTF_8));
        checksum(extension);
        assertEquals(false, inspect().dirty());
    }

    @Test
    void rejectsInvalidOrderStagesAndTruncatedNamesEvenWithValidChecksum() throws IOException {
        commit(entry("订单.java", "source"));
        index(new Entry(SOURCE, "source", 0), new Entry(SOURCE, "other", 2));
        assertUnknown();
        index(new Entry(SOURCE, "source", 2), new Entry(SOURCE, "source", 1));
        assertUnknown();
        index(new Entry(SOURCE, "source", 0));
        byte[] data = files.get("index");
        ByteBuffer.wrap(data).putShort(72, (short) 3000);
        checksum(data);
        assertUnknown();
        index(new Entry("Other.java", "excluded", 0), new Entry(SOURCE, "source", 0));
        data = files.get("index");
        ByteBuffer.wrap(data).putInt(12 + 24, 0);
        checksum(data);
        assertUnknown();
    }

    @Test
    void checksObjectIdentityTypeAndStreamBoundaries() throws IOException {
        String revision = commit(entry("订单.java", "source"));
        index(new Entry(SOURCE, "source", 0));
        String key = "objects/" + revision.substring(0, 2) + "/" + revision.substring(2);
        byte[] valid = files.remove(key);
        assertUnknown();
        files.put(key, Arrays.copyOf(valid, valid.length + 1));
        assertUnknown();
        files.put(key, Arrays.copyOf(valid, valid.length - 1));
        assertUnknown();
        files.put(key, new byte[]{0, 1, 2});
        assertUnknown();
        files.put(key, valid);
        String swapped = "a".repeat(40);
        files.put("HEAD", swapped.getBytes(UTF_8));
        files.put("objects/aa/" + swapped.substring(2), valid);
        assertUnknown();
        byte[] blob = object("blob", "invalid".getBytes(UTF_8));
        files.put("HEAD", HexFormat.of().formatHex(blob).getBytes(UTF_8));
        assertUnknown();
    }

    @Test
    void boundsInflationEvenForCompressibleValidCommits() throws IOException {
        index(new Entry(SOURCE, "source", 0));
        commit("a".repeat(128 * 1024), entry("订单.java", "source"));
        assertEquals(false, inspect().dirty());
        commit("a".repeat(1024 * 1024), entry("订单.java", "source"));
        assertUnknown();
    }

    @Test
    void rejectsMalformedCommitAndTree() throws IOException {
        index(new Entry(SOURCE, "source", 0));
        commit(new byte[]{'1', ' ', 'a', 0});
        assertUnknown();
        byte[] id = object("commit", "tree abcd\n".getBytes(UTF_8));
        files.put("HEAD", HexFormat.of().formatHex(id).getBytes(UTF_8));
        assertUnknown();
    }

    @Test
    void preservesHostRejectionDuringReadOrCalculation() throws IOException {
        commit(entry("订单.java", "source"));
        index(new Entry(SOURCE, "source", 0));
        WorkspaceException denied = new WorkspaceException(WorkspaceRejectionReason.DENIED);
        for (boolean duringRead : List.of(false, true)) {
            GitState.Metadata access = new GitState.Metadata() {

                private boolean indexOpened;

                @Override
                public ByteBuffer read(String path) throws WorkspaceException {
                    indexOpened = path.equals("index");
                    if (indexOpened && duringRead) {
                        throw denied;
                    }
                    return GitStateTest.this.read(path);
                }

                @Override
                public void check() throws WorkspaceException {
                    if (indexOpened) {
                        throw denied;
                    }
                }
            };
            assertSame(denied, assertThrows(WorkspaceException.class, () ->
                    GitState.inspect(access, Map.of(SOURCE, UTF_8.encode("source")), path -> true)));
        }
    }

    private void assertUnknown() throws WorkspaceException {
        assertEquals(GitState.unknown(), inspect());
    }

    private GitState inspect() throws WorkspaceException {
        return GitState.inspect(this, Map.of(SOURCE, UTF_8.encode("source")), path -> path.startsWith("src/"));
    }

    @Override
    public ByteBuffer read(String path) throws WorkspaceException {
        assertTrue(path.matches("HEAD|refs/heads/main|objects/[0-9a-f]{2}/[0-9a-f]{38}|index"));
        byte[] value = files.get(path);
        return value == null ? null : ByteBuffer.wrap(value).asReadOnlyBuffer();
    }

    @Override
    public void check() throws WorkspaceException {}

    private String commit(byte[]... entries) throws IOException {
        return commit("message", entries);
    }

    private String commit(String message, byte[]... entries) throws IOException {
        ByteArrayOutputStream tree = new ByteArrayOutputStream();
        for (byte[] entry : entries) {
            tree.write(entry);
        }
        ByteArrayOutputStream root = new ByteArrayOutputStream();
        root.write(entry("Other.java", "excluded"));
        root.write("40000 src\0".getBytes(UTF_8));
        root.write(object("tree", tree.toByteArray()));
        String treeId = HexFormat.of().formatHex(object("tree", root.toByteArray()));
        String identity = "Author <author@example.invalid> 1234567890 +0000\n";
        String commit = "tree " + treeId + "\nauthor " + identity + "committer " + identity + "\n" + message + "\n";
        String revision = HexFormat.of().formatHex(object("commit", commit.getBytes(UTF_8)));
        files.put("HEAD", "ref: refs/heads/main\n".getBytes(UTF_8));
        files.put("refs/heads/main", (revision + "\n").getBytes(UTF_8));
        return revision;
    }

    private byte[] object(String type, byte[] content) throws IOException {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        raw.write((type + " " + content.length + "\0").getBytes(UTF_8));
        raw.write(content);
        byte[] id = sha1(raw.toByteArray());
        String name = HexFormat.of().formatHex(id);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DeflaterOutputStream compressed = new DeflaterOutputStream(bytes)) {
            raw.writeTo(compressed);
        }
        files.put("objects/" + name.substring(0, 2) + "/" + name.substring(2), bytes.toByteArray());
        return id;
    }

    private static byte[] entry(String name, String content) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        bytes.write(("100644 " + name + "\0").getBytes(UTF_8));
        bytes.write(blob(content));
        return bytes.toByteArray();
    }

    private record Entry(String path, String content, int stage) {}

    private void index(Entry... entries) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream output = new DataOutputStream(bytes);
        output.writeBytes("DIRC");
        output.writeInt(2);
        output.writeInt(entries.length);
        for (Entry entry : entries) {
            byte[] path = entry.path.getBytes(UTF_8);
            int start = bytes.size();
            output.write(new byte[24]);
            output.writeInt(0100644);
            output.write(new byte[12]);
            output.write(blob(entry.content));
            output.writeShort((entry.stage << 12) | path.length);
            output.write(path);
            do {
                output.writeByte(0);
            } while ((bytes.size() - start) % 8 != 0);
        }
        output.write(sha1(bytes.toByteArray()));
        files.put("index", bytes.toByteArray());
    }

    private static byte[] blob(String value) {
        return sha1(("blob " + value.getBytes(UTF_8).length + "\0" + value).getBytes(UTF_8));
    }

    private static void checksum(byte[] index) {
        byte[] digest = sha1(Arrays.copyOf(index, index.length - 20));
        System.arraycopy(digest, 0, index, index.length - 20, 20);
    }

    private static byte[] sha1(byte[] value) {
        try {
            return MessageDigest.getInstance("SHA-1").digest(value);
        } catch (NoSuchAlgorithmException error) {
            throw new AssertionError(error);
        }
    }
}
