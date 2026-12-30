package io.foliumprism.workspace.access;

import io.foliumprism.execution.enums.WorkerInput;
import io.foliumprism.workspace.access.SecureFileAccess.DirectoryRequest;
import io.foliumprism.workspace.access.SecureFileAccess.Identity;
import io.foliumprism.workspace.access.SecureFileAccess.ReadRequest;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.policy.DisclosurePolicy;

import java.nio.ByteBuffer;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.*;

/**
 * 宿主单次任务的目录授权。只接受明确指定的物理目录，临时和输出目录不授予源码读取权。
 */
final class WorkspaceAccess {

    private static final int MAX_ROOT_DEPTH = 128;

    private static final int MAX_DIRECTORY_DEPTH = 32;
    private static final int MAX_JAVA_BYTES = 2 * 1024 * 1024;
    private static final int MAX_CONFIG_BYTES = 256 * 1024;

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
     * 仓库分析必须在首次打开目录前核验隔离能力。实验策略、环境变量和仓库配置都不能授予资格。
     */
    static WorkspaceAccess forAnalysis(Path input, Path scratch, Path output) throws WorkspaceException {
        if (!WorkerInput.REPOSITORY.isSupported()) {
            throw new WorkspaceException(ISOLATION_UNAVAILABLE);
        }
        return authorize(input, scratch, output);
    }

    // 独立验证宿主读写边界，不启动解析器。分析入口只走 forAnalysis。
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
     * 只为任务内的静态处理提供只读视图。没有返回原路径、执行程序或写文件的能力。
     */
    InputSnapshot read(Path relative) throws WorkspaceException {
        if (relative == null || relative.getFileSystem() != FileSystems.getDefault() || relative.getRoot() != null
                || relative.getNameCount() > MAX_DIRECTORY_DEPTH + 1 || !relative.equals(relative.normalize())) {
            throw new WorkspaceException(INVALID_PATH);
        }
        for (Path part : relative) {
            if (part.toString().isBlank() || part.toString().startsWith(".")
                    || PRIVATE_NAME.matcher(part.toString()).find()) {
                throw new WorkspaceException(INVALID_PATH);
            }
        }
        int limit = limit(relative.getFileName().toString());
        revalidate();
        ByteBuffer bytes = files.read(new ReadRequest(input.request.path, input.chain.getLast(), relative, limit));
        revalidate();
        return new InputSnapshot(bytes);
    }

    private static int limit(String name) throws WorkspaceException {
        if (name.endsWith(".java")) {
            return MAX_JAVA_BYTES;
        }
        if (DisclosurePolicy.sensitive(name)) {
            throw new WorkspaceException(INVALID_PATH);
        }
        if (name.endsWith(".yaml") || name.endsWith(".yml") || name.endsWith(".properties")
                || name.equals("pom.xml") || name.equals("build.gradle") || name.equals("build.gradle.kts")) {
            return MAX_CONFIG_BYTES;
        }
        throw new WorkspaceException(INVALID_PATH);
    }

    private void revalidate() throws WorkspaceException {
        input.revalidate(files);
        scratch.revalidate(files);
        output.revalidate(files);
    }

    private static Root root(SecureFileAccess files, Path path, boolean writable) throws WorkspaceException {
        if (path == null || path.getFileSystem() != FileSystems.getDefault() || !path.isAbsolute()
                || path.getParent() == null || path.getNameCount() > MAX_ROOT_DEPTH || !path.equals(path.normalize())) {
            throw new WorkspaceException(INVALID_PATH);
        }
        DirectoryRequest request = new DirectoryRequest(path, writable);
        return new Root(request, files.inspect(request));
    }

    private record Root(DirectoryRequest request, List<Identity> chain) {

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
