package io.foliumprism.execution.platform.macos;

import com.sun.jna.Platform;
import com.sun.jna.Pointer;
import com.sun.jna.platform.mac.CoreFoundation;
import com.sun.jna.platform.mac.CoreFoundation.CFBooleanRef;
import com.sun.jna.platform.mac.CoreFoundation.CFDictionaryRef;
import com.sun.jna.platform.mac.CoreFoundation.CFIndex;
import com.sun.jna.platform.mac.CoreFoundation.CFMutableDictionaryRef;
import com.sun.jna.platform.mac.CoreFoundation.CFNumberRef;
import com.sun.jna.platform.mac.CoreFoundation.CFNumberType;
import com.sun.jna.platform.mac.CoreFoundation.CFStringRef;
import com.sun.jna.platform.mac.CoreFoundation.CFTypeRef;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.PointerByReference;
import io.foliumprism.execution.exception.WorkerException;

import java.io.IOException;
import java.nio.file.Path;

import static io.foliumprism.api.task.enums.TaskCode.UNSUPPORTED;
import static io.foliumprism.execution.platform.macos.SecurityNative.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 在可信安装目录内核验完整发行物，启动后再用同一构建摘要核验管道对端
 * 两次校验均不访问网络，也不将本机路径、进程号和签名详情带入诊断
 */
final class MacCodeSignature {

    private static final String APP_SANDBOX = "com.apple.security.app-sandbox";

    private MacCodeSignature() {}

    static void verifyBundle(Path app, String cdHash) throws IOException {
        if (app == null || !app.isAbsolute()) {
            throw new WorkerException(UNSUPPORTED);
        }
        verify(app, 0, cdHash);
    }

    static void verifyProcess(long pid, String cdHash) throws IOException {
        if (pid <= 0 || pid > Integer.MAX_VALUE) {
            throw new WorkerException(UNSUPPORTED);
        }
        verify(null, (int) pid, cdHash);
    }

    private static void verify(Path app, int pid, String cdHash) throws IOException {
        try {
            CFTypeRef rule = requirement(cdHash);
            try {
                CFTypeRef code = app == null ? guest(pid) : installed(app);
                try {
                    int status = app == null ? SIGNING.SecCodeCheckValidity(code, NO_NETWORK, rule)
                            : SIGNING.SecStaticCodeCheckValidity(code, STRICT_BUNDLE, rule);
                    if (status != 0 || !hasOnlySandbox(code)) {
                        throw new WorkerException(UNSUPPORTED);
                    }
                } finally {
                    code.release();
                }
            } finally {
                rule.release();
            }
        } catch (LinkageError | RuntimeException failure) {
            throw new WorkerException(UNSUPPORTED);
        }
    }

    /**
     * 只允许插入受信宿主中的定长小写摘要，禁止把配置内容当作要求表达式
     * 本地临时签名不证明发布者身份，信任依据来自宿主构建时绑定的摘要
     *
     * @see <a href="https://developer.apple.com/library/archive/documentation/Security/Conceptual/CodeSigningGuide/RequirementLang/RequirementLang.html">
     *     Apple 代码签名要求语法</a>
     */
    static CFTypeRef requirement(String cdHash) throws IOException {
        if (cdHash == null || !cdHash.matches("[0-9a-f]{40}") || !Platform.isMac()) {
            throw new WorkerException(UNSUPPORTED);
        }
        CFStringRef expression = CFStringRef.createCFString("identifier \"io.foliumprism.worker\""
                + " and entitlement[\"" + APP_SANDBOX + "\"] and cdhash H\"" + cdHash + "\"");
        try {
            PointerByReference output = new PointerByReference();
            return owned(SIGNING.SecRequirementCreateWithString(expression, 0, output), output);
        } finally {
            expression.release();
        }
    }

    /**
     * 签名有效后才读取授权。要求表达式无法区分字符串和布尔真，也不能排除额外授权
     * 两层字典和授权值均由签名信息持有，仅读取默认字段，不请求证书链
     */
    private static boolean hasOnlySandbox(CFTypeRef code) throws IOException {
        PointerByReference output = new PointerByReference();
        CFTypeRef info = owned(SIGNING.SecCodeCopySigningInformation(code, 0, output), output);
        try {
            Pointer dictionary = new CFDictionaryRef(info.getPointer()).getValue(ENTITLEMENTS);
            if (dictionary == null) {
                return false;
            }
            CFDictionaryRef grants = new CFDictionaryRef(dictionary);
            CFStringRef key = CFStringRef.createCFString(APP_SANDBOX);
            try {
                Pointer enabled = grants.getValue(key);
                return grants.getCount() == 1 && enabled != null && new CFBooleanRef(enabled).booleanValue();
            } finally {
                key.release();
            }
        } finally {
            info.release();
        }
    }

    private static CFTypeRef installed(Path app) throws IOException {
        byte[] bytes = app.toString().getBytes(UTF_8);
        CFTypeRef url = URL.CFURLCreateFromFileSystemRepresentation(null, bytes, new CFIndex(bytes.length), (byte) 1);
        try {
            PointerByReference output = new PointerByReference();
            return owned(SIGNING.SecStaticCodeCreateWithPath(url, 0, output), output);
        } finally {
            url.release();
        }
    }

    /**
     * 字典使用原生键指针且不接管键值，进程号必须保持存活直至查询返回
     */
    static CFTypeRef guest(int pid) throws IOException {
        CoreFoundation core = CoreFoundation.INSTANCE;
        CFNumberRef number = core.CFNumberCreate(null, CFNumberType.kCFNumberSInt32Type.typeIndex(),
                new IntByReference(pid));
        try {
            CFMutableDictionaryRef attributes = core.CFDictionaryCreateMutable(null, new CFIndex(1), null, null);
            try {
                attributes.setValue(PID, number);
                PointerByReference output = new PointerByReference();
                return owned(SIGNING.SecCodeCopyGuestWithAttributes(null, attributes, 0, output), output);
            } finally {
                attributes.release();
            }
        } finally {
            number.release();
        }
    }

    private static CFTypeRef owned(int status, PointerByReference output) throws IOException {
        if (status != 0 || output.getValue() == null) {
            throw new WorkerException(UNSUPPORTED);
        }
        return new CFTypeRef(output.getValue());
    }
}
