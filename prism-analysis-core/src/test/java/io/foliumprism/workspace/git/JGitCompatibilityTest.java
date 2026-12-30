package io.foliumprism.workspace.git;

import org.eclipse.jgit.errors.RepositoryNotFoundException;
import org.eclipse.jgit.lib.CommitBuilder;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.lib.TreeFormatter;
import org.eclipse.jgit.storage.file.FileBasedConfig;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.util.FS;
import org.eclipse.jgit.util.SystemReader;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 验证 JGit 显式指定元数据目录时的读取边界。临时替换进程级配置读取器，避免读取用户配置。
 */
@Isolated
class JGitCompatibilityTest {

    private static final SystemReader ORIGINAL = SystemReader.getInstance();

    @TempDir
    static Path root;
    private static ObjectId commitId;

    @BeforeAll
    static void createFixture() throws IOException {
        SystemReader.setInstance(new SystemReader.Delegate(ORIGINAL) {

            private final StoredConfig config = new FileBasedConfig(root.resolve("config").toFile(), FS.DETECTED);

            @Override
            public StoredConfig getUserConfig() {
                return config;
            }

            @Override
            public StoredConfig getJGitConfig() {
                return config;
            }
        });

        // 直接写入临时对象库，避免调用提交命令、钩子或工作树过滤器。
        Path git = root.resolve(".git");
        Files.createDirectories(git.resolve("objects"));
        Files.createDirectories(git.resolve("refs/heads"));
        Files.writeString(git.resolve("HEAD"), "ref: refs/heads/main\n");
        try (Repository repository = open(root);
             ObjectInserter objects = repository.newObjectInserter()) {
            PersonIdent author = new PersonIdent("示例", "author@example.invalid", Instant.EPOCH, ZoneOffset.UTC);
            CommitBuilder commit = new CommitBuilder();
            commit.setTreeId(objects.insert(new TreeFormatter()));
            commit.setAuthor(author);
            commit.setCommitter(author);
            commit.setMessage("样例提交");
            commitId = objects.insert(commit);
            objects.flush();
        }
        Files.writeString(git.resolve("refs/heads/main"), commitId.name() + "\n");
    }

    @AfterAll
    static void restoreConfiguration() {
        SystemReader.setInstance(ORIGINAL);
    }

    @Test
    void readsLocalHeadAndCommit() throws IOException {
        try (Repository repository = open(root)) {
            ObjectId head = repository.resolve(Constants.HEAD);
            assertEquals(commitId, head);
            assertEquals("样例提交", repository.parseCommit(head).getShortMessage());
        }
    }

    @Test
    void doesNotDiscoverParentRepositoryOrCreateMissingMetadata() throws IOException {
        Path nested = Files.createDirectory(root.resolve("non-repository"));
        assertThrows(RepositoryNotFoundException.class, () -> open(nested).close());
        assertFalse(Files.exists(nested.resolve(".git")));
    }

    @Test
    void rejectsGitFilePointingOutsideTheSelectedDirectory() throws IOException {
        Path nested = Files.createDirectory(root.resolve("linked"));
        Files.writeString(nested.resolve(".git"), "gitdir: ../.git\n");
        assertThrows(RepositoryNotFoundException.class, () -> open(nested).close());
    }

    @Test
    void rejectsExternalCommonObjectDirectory() throws IOException {
        Path nested = Files.createDirectory(root.resolve("worktree"));
        Path git = Files.createDirectory(nested.resolve(".git"));
        Files.writeString(git.resolve("commondir"), "../../.git\n");
        assertThrows(RepositoryNotFoundException.class, () -> open(nested).close());
    }

    private static Repository open(Path directory) throws IOException {
        File git = directory.resolve(".git").toFile();
        return new FileRepositoryBuilder()
                .setWorkTree(directory.toFile())
                .setGitDir(git)
                .setGitCommonDir(git)
                .setMustExist(true)
                .build();
    }
}
