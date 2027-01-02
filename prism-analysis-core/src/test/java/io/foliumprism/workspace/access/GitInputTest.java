package io.foliumprism.workspace.access;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.workspace.configuration.WorkspaceRequest;
import io.foliumprism.workspace.discovery.ProjectScale;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.input.InputManifest;
import io.foliumprism.workspace.policy.DiscoveryPolicy;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.TreeFormatter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.function.Executable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.zip.DeflaterOutputStream;

import static io.foliumprism.api.task.enums.ResourceLimit.ENTRIES;
import static io.foliumprism.api.task.enums.ResourceLimit.JAVA_BYTES;
import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.CHANGED;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 通过宿主句柄读取虚构仓库。测试直接生成 Git 字节，不查找仓库或改写进程配置
 */
@EnabledIf("hasFileAccess")
class GitInputTest extends WorkspaceDirectories {

    private static final JsonMapper JSON = new JsonMapper();
    private static final String SOURCE = "src/main/java/Order.java";

    private WorkspaceRegistry registry;
    private Path git;
    private Path source;
    private ObjectId readme;

    @BeforeEach
    void prepare() throws IOException {
        registry = new WorkspaceRegistry(UUID.randomUUID(), output);
        git = input.resolve(".git");
        source = input.resolve(SOURCE);
        Files.createDirectories(source.getParent());
        Files.writeString(source, "class Order {}");
    }

    @Test
    void reducingSourceCountsDoesNotChangeTheGitRevisionOrInputId() throws Exception {
        commit();
        SecureFileAccess files = FileAccessProvider.current();
        InputManifest original = freeze(files, true);
        InputManifest measured = preparePlan(files, true).freeze(new InputPlan.Progress() {

            @Override
            public void check(int enumerated, int included) {}

            @Override
            public TaskBudget measured(ProjectScale scale, TaskBudget ceiling) {
                return ceiling.with(ENTRIES, 2);
            }
        }).manifest();
        assertEquals("GIT", repository(measured).get("vcs").stringValue());
        assertEquals(original.inputId(), measured.inputId());
    }

    @Test
    void bindsOnlySelectedChangesToTheVerifiedRevision() throws Exception {
        String revision = commit();
        Files.writeString(git.resolve("config"), "[credential]\nhelper = example\n");
        Files.writeString(Files.createDirectory(git.resolve("hooks")).resolve("post-checkout"), "example");
        SecureFileAccess files = new ForwardingFileAccess() {

            @Override
            public ByteBuffer read(ReadRequest request) throws WorkspaceException {
                assertEquals(input, request.root);
                assertFalse(request.relative.startsWith(".git/config"));
                assertFalse(request.relative.startsWith(".git/hooks"));
                return super.read(request);
            }
        };
        InputManifest clean = freeze(files, true);
        JsonNode before = repository(clean);
        assertEquals("GIT", before.get("vcs").stringValue());
        assertEquals(revision, before.get("revision").stringValue());
        assertEquals(JSON.readTree("false"), before.get("dirty"));
        assertEquals(JSON.readTree("[]"), before.get("changes"));

        Files.writeString(input.resolve("README.md"), "outside");
        assertEquals(clean.inputId(), freeze(files, true).inputId());

        Files.writeString(source, "class Other {}");
        InputManifest dirty = freeze(files, true);
        JsonNode after = repository(dirty);
        assertEquals(clean.scopeId(), dirty.scopeId());
        assertNotEquals(clean.inputId(), dirty.inputId());
        assertEquals(revision, after.get("revision").stringValue());
        assertEquals(JSON.readTree("true"), after.get("dirty"));
        assertEquals(JSON.readTree("""
                [["src/main/java/Order.java","MODIFIED"]]
                """), after.get("changes"));
    }

    @Test
    @EnabledOnOs(OS.MAC)
    void detectsChangesToTheExecutableBitWithoutContentChanges() throws Exception {
        commit();
        SecureFileAccess files = FileAccessProvider.current();
        InputManifest before = freeze(files, true);
        Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(source);
        assertTrue(permissions.add(PosixFilePermission.OWNER_EXECUTE));
        Files.setPosixFilePermissions(source, permissions);
        InputManifest after = freeze(files, true);
        JsonNode repo = repository(after);
        assertEquals(repository(before).get("files"), repo.get("files"));
        assertNotEquals(before.inputId(), after.inputId());
        assertEquals(JSON.readTree("true"), repo.get("dirty"));
        assertEquals(JSON.readTree("""
                [["src/main/java/Order.java","MODIFIED"]]
                """), repo.get("changes"));
        permissions.remove(PosixFilePermission.OWNER_EXECUTE);
        Files.setPosixFilePermissions(source, permissions);
        assertEquals(before.inputId(), freeze(files, true).inputId());
    }

    @Test
    void registrationDoesNotGrantFutureGitAccess() throws Exception {
        assertEquals("DIRECTORY", repository(freeze(FileAccessProvider.current(), true)).get("vcs").stringValue());
        assertUnknownWithoutReadingMetadata(false);
        commit();
        assertEquals("GIT", repository(freeze(FileAccessProvider.current(), true)).get("vcs").stringValue());
        assertUnknownWithoutReadingMetadata(false);
    }

    @Test
    void refusesWorktreeAndExternalObjectDirectoriesWithoutReadingTargets() throws Exception {
        commit();
        Path alternate = Files.createDirectories(git.resolve("objects/info")).resolve("alternates");
        Files.writeString(alternate, "../../../external/objects\n");
        assertUnknownWithoutReadingMetadata(true);
        Files.delete(alternate);
        Path common = Files.writeString(git.resolve("commondir"), "../../external\n");
        assertUnknownWithoutReadingMetadata(true);
        Files.delete(common);
        Files.move(git, directory.resolve("external"));
        Files.writeString(git, "gitdir: ../external\n");
        assertUnknownWithoutReadingMetadata(true);
    }

    private void assertUnknownWithoutReadingMetadata(boolean authorized) throws WorkspaceException {
        SecureFileAccess files = new ForwardingFileAccess() {

            @Override
            public Entry lookup(Lookup request) throws WorkspaceException {
                if (!authorized) {
                    assertFalse(request.relative.startsWith(".git"));
                }
                return super.lookup(request);
            }

            @Override
            public void list(Lookup request, Identity directory, Visitor visitor) throws WorkspaceException {
                assertFalse(request.relative.startsWith(".git"));
                super.list(request, directory, visitor);
            }

            @Override
            public ByteBuffer read(ReadRequest request) throws WorkspaceException {
                assertEquals(input, request.root);
                assertEquals(Path.of(SOURCE), request.relative);
                return super.read(request);
            }
        };
        JsonNode repo = repository(freeze(files, authorized));
        assertEquals("UNKNOWN", repo.get("vcs").stringValue());
        for (String field : List.of("revision", "dirty", "changes")) {
            assertTrue(repo.get(field).isNull(), field);
        }
    }

    @Test
    void rejectsHeadChangedDuringFreezeEvenWhenRevisionIsUnchanged() throws Exception {
        String revision = commit();
        assertChangedDuringRead(() -> Files.writeString(git.resolve("HEAD"), revision + "\n"));
        assertEquals(revision + "\n", Files.readString(git.resolve("HEAD")));
    }

    @Test
    void rejectsRewrittenIndexEvenWhenLengthAndModificationTimeMatch() throws Exception {
        commit();
        Path index = git.resolve("index");
        FileTime time = Files.getLastModifiedTime(index);
        byte[] staged = index(object("blob", "class Other {}".getBytes(UTF_8)));
        assertEquals(Files.size(index), staged.length);
        assertChangedDuringRead(() -> {
            Files.write(index, staged);
            Files.setLastModifiedTime(index, time);
        });
        assertArrayEquals(staged, Files.readAllBytes(index));
        assertEquals(time, Files.getLastModifiedTime(index));
    }

    private void assertChangedDuringRead(Executable change) throws WorkspaceException {
        SecureFileAccess files = new ForwardingFileAccess() {

            private boolean changed;

            @Override
            public ByteBuffer read(ReadRequest request) throws WorkspaceException {
                ByteBuffer bytes = super.read(request);
                if (!changed && request.relative.equals(Path.of(SOURCE))) {
                    assertDoesNotThrow(change);
                    changed = true;
                }
                return bytes;
            }
        };
        assertEquals(CHANGED, assertThrows(WorkspaceException.class, () -> freeze(files, true)).reason());
    }

    private InputManifest freeze(SecureFileAccess files, boolean authorized) throws WorkspaceException {
        return preparePlan(files, authorized).freeze((entries, included) -> {}).manifest();
    }

    private InputPlan preparePlan(SecureFileAccess files, boolean authorized) throws WorkspaceException {
        DiscoveryPolicy policy = new DiscoveryPolicy(Set.of(input), Set.of(), null,
                authorized ? Set.of(input) : Set.of());
        WorkspaceRequest request = WorkspaceRequest.create(directory, List.of(input), null, List.of());
        OutputPlan plan = OutputPlan.create(directory, directory, output, scratch, Path.of("result"));
        return WorkspaceDiscovery.prepare(request, policy, TaskBudget.defaults(), plan, files)
                .register(registry);
    }

    private static JsonNode repository(InputManifest manifest) {
        return JSON.readTree(manifest.bytes()).at("/repositories/0");
    }

    /**
     * 同时跟踪选中的源码与未选中的说明文件，生成不带工作树时间缓存的 v2 索引
     */
    private String commit() throws IOException, NoSuchAlgorithmException {
        ObjectId blob = object("blob", Files.readAllBytes(source));
        readme = object("blob", "example".getBytes(UTF_8));
        Files.writeString(input.resolve("README.md"), "example");
        ObjectId id = blob;
        for (String name : List.of("Order.java", "java", "main", "src")) {
            TreeFormatter tree = new TreeFormatter();
            if (name.equals("src")) {
                tree.append("README.md", FileMode.REGULAR_FILE, readme);
            }
            tree.append(name, name.equals("Order.java") ? FileMode.REGULAR_FILE : FileMode.TREE, id);
            id = object("tree", tree.toByteArray());
        }
        String author = "Example <user@example.invalid> 1234567890 +0000\n";
        String content = "tree " + id.name() + "\nauthor " + author + "committer " + author + "\nexample\n";
        String revision = object("commit", content.getBytes(UTF_8)).name();
        Files.writeString(git.resolve("HEAD"), "ref: refs/heads/main\n");
        Files.writeString(Files.createDirectories(git.resolve("refs/heads")).resolve("main"), revision + "\n");
        Files.write(git.resolve("index"), index(blob));
        return revision;
    }

    private byte[] index(ObjectId blob) throws NoSuchAlgorithmException {
        byte[] readmeEntry = entry("README.md", readme);
        byte[] sourceEntry = entry(SOURCE, blob);
        int size = 12 + readmeEntry.length + sourceEntry.length;
        ByteBuffer index = ByteBuffer.allocate(size + 20);
        index.put("DIRC".getBytes(UTF_8)).putInt(2).putInt(2).put(readmeEntry).put(sourceEntry);
        MessageDigest digest = MessageDigest.getInstance("SHA-1");
        digest.update(index.slice(0, size));
        return index.put(digest.digest()).array();
    }

    private static byte[] entry(String path, ObjectId blob) {
        byte[] name = path.getBytes(UTF_8);
        ByteBuffer entry = ByteBuffer.allocate((62 + name.length + 8) / 8 * 8);
        entry.position(24).putInt(0100644);
        blob.copyRawTo(entry.position(40));
        return entry.putShort((short) name.length).put(name).array();
    }

    private ObjectId object(String type, byte[] value) throws IOException, NoSuchAlgorithmException {
        byte[] header = (type + " " + value.length + "\0").getBytes(UTF_8);
        MessageDigest digest = MessageDigest.getInstance("SHA-1");
        digest.update(header);
        ObjectId id = ObjectId.fromRaw(digest.digest(value));
        Path folder = Files.createDirectories(git.resolve("objects/" + id.name().substring(0, 2)));
        Path file = folder.resolve(id.name().substring(2));
        try (DeflaterOutputStream compressed = new DeflaterOutputStream(Files.newOutputStream(file))) {
            compressed.write(header);
            compressed.write(value);
        }
        return id;
    }

    @Test
    void preservesVerifiedRevisionOfIndependentProjectWhenAnotherProjectHasGaps() throws Exception {
        String revision = commit();
        Path other = Files.createDirectory(directory.resolve("other"));
        Path root = Files.createDirectories(other.resolve("src/main/java"));
        Files.writeString(root.resolve("Large.java"), "class VeryLargeOrder {}");
        Set<Path> roots = Set.of(input, other);
        DiscoveryPolicy policy = new DiscoveryPolicy(roots, Set.of(), null, roots);
        WorkspaceRequest request = WorkspaceRequest.create(directory, List.of(input, other), null, List.of());
        OutputPlan out = OutputPlan.create(directory, directory, output, scratch, Path.of("result"));
        TaskBudget budget = TaskBudget.defaults().with(JAVA_BYTES, Files.size(source));
        InputPlan.Result result = WorkspaceDiscovery.prepare(request, policy, budget, out, FileAccessProvider.current())
                .register(registry).freeze((entries, included) -> {});
        assertFalse(result.inventory().complete());
        int verified = 0;
        for (JsonNode repository : JSON.readTree(result.manifest().bytes()).get("repositories")) {
            if (!repository.get("files").isEmpty()) {
                assertEquals(revision, repository.get("revision").stringValue());
                verified++;
            }
        }
        assertEquals(1, verified);
    }
}
