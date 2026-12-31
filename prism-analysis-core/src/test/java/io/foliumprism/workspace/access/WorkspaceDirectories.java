package io.foliumprism.workspace.access;

import io.foliumprism.workspace.enums.WorkspaceRejectionReason;
import io.foliumprism.workspace.exception.WorkspaceException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.EnumSet;
import java.util.List;

/**
 * 为文件访问契约测试创建真实的独占临时目录，测试本身不依赖平台权限表示
 */
abstract class WorkspaceDirectories {

    private static final Runtime.Version TEST_JDK = Runtime.Version.parse("21.0.99+9");

    @TempDir
    Path directory;

    Path input;
    Path scratch;
    Path output;

    /**
     * 用虚构的补丁版本测试目录操作，生产准入另由真实环境及不支持平台的对照覆盖
     */
    static InventoryAdmission.Host inventoryHost() {
        return new InventoryAdmission.Host("Mac OS X", "26.9.42", "aarch64", TEST_JDK, true, "local-apfs-metadata-v1");
    }

    static boolean hasFileAccess() throws WorkspaceException {
        try {
            FileAccessProvider.current();
            return true;
        } catch (WorkspaceException failure) {
            if (failure.reason() == WorkspaceRejectionReason.UNSUPPORTED) {
                return false;
            }
            throw failure;
        }
    }

    @BeforeEach
    void roots() throws IOException {
        directory = directory.toRealPath();
        input = Files.createDirectory(directory.resolve("input"));
        scratch = privateDirectory(directory.resolve("scratch"));
        output = privateDirectory(directory.resolve("output"));
    }

    Path privateDirectory(Path path) throws IOException {
        if (path.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            return Files.createDirectory(path, PosixFilePermissions.asFileAttribute(
                    PosixFilePermissions.fromString("rwx------")));
        }
        Files.createDirectory(path);
        AclFileAttributeView view = Files.getFileAttributeView(path, AclFileAttributeView.class);
        AclEntry owner = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(view.getOwner())
                .setPermissions(EnumSet.allOf(AclEntryPermission.class)).build();
        view.setAcl(List.of(owner));
        return path;
    }
}
