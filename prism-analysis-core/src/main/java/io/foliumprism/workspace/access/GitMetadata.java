package io.foliumprism.workspace.access;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.api.task.enums.ResourceLimit;
import io.foliumprism.identity.CanonicalJson;
import io.foliumprism.workspace.access.SecureFileAccess.Entry;
import io.foliumprism.workspace.access.SecureFileAccess.Lookup;
import io.foliumprism.workspace.access.SecureFileAccess.ReadRequest;
import io.foliumprism.workspace.access.WorkspaceDiscovery.Source;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.git.GitState;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.*;

/**
 * 只在已授权仓库的 .git 内按白名单读取，不跟随工作树文件、外置对象库或仓库配置
 * 前后两次核验提交及可变元数据，树对象由 Git 读取器逐个验证内容与对象名
 */
final class GitMetadata implements GitState.Metadata {

    private static final Path GIT = Path.of(".git");
    private static final Pattern ALLOWED = Pattern.compile(
            "HEAD|index|refs/heads/[a-zA-Z0-9._/-]+|objects/[0-9a-f]{2}/[0-9a-f]{38}");
    private static final int MAX_REF_BYTES = 1024;
    private static final int MAX_FILE_BYTES = 2 * 1024 * 1024;
    private static final int MAX_READ_BYTES = 16 * 1024 * 1024;
    private static final int MAX_OBJECTS = 10_000;

    private final SecureFileAccess files;
    private final Source source;
    private final InputPlan.Checkpoint checkpoint;
    private final Map<String, Stamp> mutable = new HashMap<>();
    private final Map<String, Boolean> modes = new HashMap<>();
    private int remaining = MAX_READ_BYTES;
    private int count;

    private record Stamp(Entry entry, String digest) {}

    record Version(String vcs, String revision, Map<String, Stamp> mutable) {}

    record Observation(GitState state, Version version) {}

    void mode(String path, Entry file) {
        modes.put(path, file.version().executable());
    }

    @Override
    public Boolean executable(String path) {
        return modes.get(path);
    }

    GitMetadata(SecureFileAccess files, Source source, InputPlan.Checkpoint checkpoint) {
        this.files = files;
        this.source = source;
        this.checkpoint = checkpoint;
    }

    Observation observe(boolean granted, Map<String, ByteBuffer> inputs, TaskBudget budget, InputPlan.Checkpoint reserve)
            throws WorkspaceException {
        if (!granted) {
            return new Observation(GitState.unknown(), new Version("UNKNOWN", null, Map.of()));
        }
        Entry directory = lookup(GIT);
        GitState state;
        if (directory == null) {
            state = GitState.directory();
        } else if (!directory.directory() || lookup(GIT.resolve("commondir")) != null
                || lookup(GIT.resolve("objects/info/alternates")) != null) {
            state = GitState.unknown();
        } else {
            reserve.check();
            mutable.put(".git", new Stamp(directory, null));
            state = GitState.inspect(this, inputs, path -> DiscoveryWalk.selected(source, path,
                    budget.limit(ResourceLimit.DIRECTORY_DEPTH)), budget);
            if (!directory.equals(lookup(GIT))) {
                throw new WorkspaceException(CHANGED);
            }
        }
        return new Observation(state, new Version(state.vcs(), state.revision(), Map.copyOf(mutable)));
    }

    private Entry lookup(Path path) throws WorkspaceException {
        check();
        return files.lookup(new Lookup(source.root().request().path, source.root().chain().getLast(), path));
    }

    @Override
    public void check() throws WorkspaceException {
        checkpoint.check();
    }

    @Override
    public ByteBuffer read(String path) throws WorkspaceException {
        if (!ALLOWED.matcher(path).matches() || path.contains("..") || path.contains("/./") || path.contains("//")) {
            throw new WorkspaceException(DENIED);
        }
        Path relative = GIT.resolve(path);
        if (++count > MAX_OBJECTS || relative.getNameCount() > ResourceLimit.DIRECTORY_DEPTH.maximum() + 1) {
            return null;
        }
        Entry entry = lookup(relative);
        int limit = path.equals("HEAD") || path.startsWith("refs/") ? MAX_REF_BYTES : MAX_FILE_BYTES;
        if (entry == null || entry.directory() || entry.size() > Math.min(remaining, limit)) {
            return null;
        }
        remaining -= (int) entry.size();
        check();
        ByteBuffer bytes = files.read(new ReadRequest(source.root().request().path, source.root().chain().getLast(),
                relative, limit, entry));
        check();
        if (!path.startsWith("objects/")) {
            mutable.put(path, new Stamp(entry, CanonicalJson.raw(bytes)));
        }
        return bytes;
    }
}
