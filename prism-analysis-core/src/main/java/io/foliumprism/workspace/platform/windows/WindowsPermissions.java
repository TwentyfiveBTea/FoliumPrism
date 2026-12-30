package io.foliumprism.workspace.platform.windows;

import com.sun.jna.Pointer;
import com.sun.jna.platform.win32.Advapi32;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.PointerByReference;
import io.foliumprism.workspace.exception.WorkspaceException;

import java.lang.ref.Reference;

import static com.sun.jna.platform.win32.AccCtrl.SE_OBJECT_TYPE.SE_FILE_OBJECT;
import static com.sun.jna.platform.win32.WinNT.*;
import static com.sun.jna.platform.win32.WinNT.TOKEN_INFORMATION_CLASS.TokenUser;
import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.*;

/**
 * 直接核对目录句柄的所有者和 DACL。只有当前进程用户独占的目录才可作为暂存或输出根。
 */
final class WindowsPermissions {

    private static final Advapi32 SECURITY = Advapi32.INSTANCE;
    private static final Kernel32 KERNEL = Kernel32.INSTANCE;

    private WindowsPermissions() {}

    private record Token(HANDLE handle) implements AutoCloseable {

        @Override
        public void close() throws WorkspaceException {
            if (!KERNEL.CloseHandle(handle)) {
                throw new WorkspaceException(IO_FAILURE);
            }
        }
    }

    private record Descriptor(Pointer data) implements AutoCloseable {

        @Override
        public void close() throws WorkspaceException {
            if (KERNEL.LocalFree(data) != null) {
                throw new WorkspaceException(IO_FAILURE);
            }
        }
    }

    static void requirePrivate(HANDLE directory) throws WorkspaceException {
        HANDLEByReference token = new HANDLEByReference();
        if (!SECURITY.OpenProcessToken(KERNEL.GetCurrentProcess(), TOKEN_QUERY, token)) {
            throw new WorkspaceException(NOT_PRIVATE);
        }
        try (Token process = new Token(token.getValue())) {
            IntByReference length = new IntByReference();
            if (SECURITY.GetTokenInformation(process.handle(), TokenUser, null, 0, length)
                    || KERNEL.GetLastError() != ERROR_INSUFFICIENT_BUFFER || length.getValue() < new TOKEN_USER().size()) {
                throw new WorkspaceException(NOT_PRIVATE);
            }
            TOKEN_USER user = new TOKEN_USER(length.getValue());
            if (!SECURITY.GetTokenInformation(process.handle(), TokenUser, user, length.getValue(), length)) {
                throw new WorkspaceException(NOT_PRIVATE);
            }
            try {
                checkOwnerAndAcl(directory, user.User.Sid);
            } finally {
                // SID 指向令牌缓冲区内部，比较完成之前必须保留整个缓冲区。
                Reference.reachabilityFence(user);
            }
        }
    }

    private static void checkOwnerAndAcl(HANDLE directory, PSID user) throws WorkspaceException {
        PointerByReference owner = new PointerByReference();
        PointerByReference acl = new PointerByReference();
        PointerByReference descriptor = new PointerByReference();
        if (SECURITY.GetSecurityInfo(directory, SE_FILE_OBJECT, OWNER_SECURITY_INFORMATION | DACL_SECURITY_INFORMATION,
                owner, null, acl, null, descriptor) != ERROR_SUCCESS) {
            throw new WorkspaceException(NOT_PRIVATE);
        }
        try (Descriptor ignored = new Descriptor(descriptor.getValue())) {
            if (user == null || owner.getValue() == null || !SECURITY.EqualSid(user, new PSID(owner.getValue()))
                    || acl.getValue() == null || !SECURITY.IsValidAcl(acl.getValue())) {
                throw new WorkspaceException(NOT_PRIVATE);
            }
            checkEntries(new ACL(acl.getValue()), user);
        }
    }

    /**
     * 逐项核对显式和继承的授权。拒绝项不增加权限，不能识别的授权形式一律拒绝。
     */
    private static void checkEntries(ACL acl, PSID user) throws WorkspaceException {
        int count = Short.toUnsignedInt(acl.AceCount);
        PointerByReference entry = new PointerByReference();
        for (int index = 0; index < count; index++) {
            if (!SECURITY.GetAce(acl, index, entry)) {
                throw new WorkspaceException(NOT_PRIVATE);
            }
            ACE_HEADER header = new ACE_HEADER(entry.getValue());
            if (header.AceType == ACCESS_DENIED_ACE_TYPE) {
                continue;
            }
            if (header.AceType != ACCESS_ALLOWED_ACE_TYPE
                    || !SECURITY.EqualSid(new ACCESS_ALLOWED_ACE(entry.getValue()).getSID(), user)) {
                throw new WorkspaceException(NOT_PRIVATE);
            }
        }
    }
}
