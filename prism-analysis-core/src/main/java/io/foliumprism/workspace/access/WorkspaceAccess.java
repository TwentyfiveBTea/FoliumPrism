package io.foliumprism.workspace.access;

import io.foliumprism.api.task.enums.ResourceLimit;
import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.execution.ExecutionResources;
import io.foliumprism.execution.capability.AnalysisPlan;
import io.foliumprism.execution.isolation.WorkerIsolation;
import io.foliumprism.workspace.access.SecureFileAccess.DirectoryRequest;
import io.foliumprism.workspace.access.SecureFileAccess.Identity;
import io.foliumprism.workspace.access.SecureFileAccess.ReadRequest;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.policy.DisclosurePolicy;

import java.nio.ByteBuffer;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.*;

/**
 * 宿主单次任务的目录授权。只接受明确指定的物理目录，临时和输出目录不授予源码读取权
 */
final class WorkspaceAccess {

    private static final int MAX_ROOT_DEPTH = 128;

    private static final Pattern PRIVATE_NAME = Pattern.compile(
            "(?i)(^|[-_.])(prod|production|private|keystore)([-_.]|$)");

    private final SecureFileAccess files;
    private final Root input;
    private final Root scratch;
    private final Root output;

    private WorkspaceAccess(SecureFileAccess files, Root input, Root scratch, Root output) {
        this.files = files;
        this.input = input;
        this.scratch = scratch;
        this.output = output;
    }

    /**
     * 在打开第一个目录之前复验隔离能力。仅在成功时向宿主提供绑定本次授权的访问器
     */
    static GuardedFileAccess requireIsolation(WorkerIsolation isolation, ExecutionResources resources,
                                              TaskBudget budget, Runnable check, FileAccessProvider provider,
                                              AnalysisPlan plan) throws WorkspaceException {
        WorkerIsolation.Session session = isolation.open(resources, budget, check, plan);
        return new GuardedFileAccess(provider.open(), session);
    }

    // 包内单文件宿主边界测试。正式工作区只使用逐次复验的访问器
    static WorkspaceAccess authorize(Path input, Path scratch, Path output) throws WorkspaceException {
        SecureFileAccess files = FileAccessProvider.current();
        Root source = root(files, input, false);
        Root temporary = root(files, scratch, true);
        Root destination = root(files, output, true);
        if (source.overlaps(temporary) || source.overlaps(destination) || temporary.overlaps(destination)) {
            throw new WorkspaceException(OVERLAPPING_ROOTS);
        }
        return new WorkspaceAccess(files, source, temporary, destination);
    }

    /**
     * 只为任务内的静态处理提供只读视图。没有返回原路径、执行程序或写文件的能力
     */
    InputSnapshot read(Path relative) throws WorkspaceException {
        checkRelative(relative);
        int limit = limit(relative.getFileName().toString());
        revalidate();
        ByteBuffer bytes = files.read(new ReadRequest(input.request.path, input.chain.getLast(), relative, limit));
        revalidate();
        return new InputSnapshot(bytes);
    }

    /**
     * 对尚未打开的路径先保守排除大小写及规范等价别名，不能替代物理身份检查
     */
    static Path folded(Path path) {
        return Path.of(Normalizer.normalize(path.toString(), Normalizer.Form.NFC).toUpperCase(Locale.ROOT));
    }

    static boolean restricted(String name) {
        return name.isBlank() || name.startsWith(".") || PRIVATE_NAME.matcher(name).find()
                || name.codePoints().anyMatch(Character::isISOControl);
    }

    static void checkRelative(Path relative) throws WorkspaceException {
        if (relative == null || relative.getFileSystem() != FileSystems.getDefault() || relative.getRoot() != null
                || relative.getNameCount() > ResourceLimit.DIRECTORY_DEPTH.maximum() + 1
                || !relative.equals(relative.normalize())) {
            throw new WorkspaceException(INVALID_PATH);
        }
        for (Path part : relative) {
            if (restricted(part.toString())) {
                throw new WorkspaceException(INVALID_PATH);
            }
        }
    }

    static int limit(String name) throws WorkspaceException {
        if (name.endsWith(".java")) {
            return ResourceLimit.JAVA_BYTES.maximum();
        }
        if (DisclosurePolicy.sensitive(name)) {
            throw new WorkspaceException(INVALID_PATH);
        }
        if (name.endsWith(".yaml") || name.endsWith(".yml") || name.endsWith(".properties")
                || name.equals("pom.xml") || name.equals("build.gradle") || name.equals("build.gradle.kts")) {
            return ResourceLimit.CONFIG_BYTES.maximum();
        }
        throw new WorkspaceException(INVALID_PATH);
    }

    private void revalidate() throws WorkspaceException {
        input.revalidate(files);
        scratch.revalidate(files);
        output.revalidate(files);
    }

    static Root root(SecureFileAccess files, Path path, boolean writable) throws WorkspaceException {
        if (path == null || path.getFileSystem() != FileSystems.getDefault() || !path.isAbsolute()
                || path.getParent() == null || path.getNameCount() > MAX_ROOT_DEPTH || !path.equals(path.normalize())) {
            throw new WorkspaceException(INVALID_PATH);
        }
        DirectoryRequest request = new DirectoryRequest(path, writable);
        return new Root(request, files.inspect(request));
    }

    record Root(DirectoryRequest request, List<Identity> chain) {

        void revalidate(SecureFileAccess files) throws WorkspaceException {
            if (!chain.equals(files.inspect(request))) {
                throw new WorkspaceException(CHANGED);
            }
        }

        boolean overlaps(Root other) {
            return chain.contains(other.chain.getLast()) || other.chain.contains(chain.getLast());
        }
    }
}
