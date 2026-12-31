package io.foliumprism.execution.platform.macos;

import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.NativeLibrary;
import com.sun.jna.platform.mac.CoreFoundation.CFAllocatorRef;
import com.sun.jna.platform.mac.CoreFoundation.CFDictionaryRef;
import com.sun.jna.platform.mac.CoreFoundation.CFIndex;
import com.sun.jna.platform.mac.CoreFoundation.CFStringRef;
import com.sun.jna.platform.mac.CoreFoundation.CFTypeRef;
import com.sun.jna.ptr.PointerByReference;

/**
 * 仅在 macOS 核验发行物时加载系统框架，复用 JNA 的 Core Foundation 对象和引用计数
 */
final class SecurityNative {

    /**
     * 禁止证书信任求值联网。离线检查不提供在线吊销或公证状态保证
     *
     * @see <a href="https://github.com/apple-oss-distributions/Security/blob/main/OSX/libsecurity_codesigning/lib/CSCommon.h">
     *     Apple CSCommon.h — kSecCSNoNetworkAccess</a>
     */
    static final int NO_NETWORK = 1 << 29;

    /**
     * 对所有架构和嵌套代码执行严格校验，限定单线程验证资源
     *
     * @see <a href="https://github.com/apple-oss-distributions/Security/blob/main/OSX/libsecurity_codesigning/lib/SecStaticCode.h">
     *     Apple SecStaticCode.h — kSecCSCheckAllArchitectures、kSecCSCheckNestedCode、
     *     kSecCSStrictValidate、kSecCSSingleThreaded</a>
     */
    static final int STRICT_BUNDLE = NO_NETWORK | 1 | (1 << 3) | (1 << 4) | (1 << 12);

    private static final String FRAMEWORK = "/System/Library/Frameworks/Security.framework/Security";
    static final Signing SIGNING = Native.load(FRAMEWORK, Signing.class);
    static final Url URL = Native.load("/System/Library/Frameworks/CoreFoundation.framework/CoreFoundation", Url.class);

    /**
     * 读取系统导出的进程选择键，常量由 Security 框架持有
     *
     * @see <a href="https://developer.apple.com/documentation/security/ksecguestattributepid">
     *     Apple SecCode.h — kSecGuestAttributePid</a>
     */
    static final CFStringRef PID = key("kSecGuestAttributePid");

    /**
     * 读取签名中嵌入的授权字典，无授权或格式异常时不提供此项
     *
     * @see <a href="https://github.com/apple-oss-distributions/Security/blob/main/OSX/libsecurity_codesigning/lib/SecCode.h">
     *     Apple SecCode.h — kSecCodeInfoEntitlementsDict</a>
     */
    static final CFStringRef ENTITLEMENTS = key("kSecCodeInfoEntitlementsDict");

    private SecurityNative() {}

    private static CFStringRef key(String symbol) {
        return new CFStringRef(NativeLibrary.getInstance(FRAMEWORK).getGlobalVariableAddress(symbol).getPointer(0));
    }

    interface Signing extends Library {

        int SecRequirementCreateWithString(CFStringRef text, int flags, PointerByReference result);
        int SecStaticCodeCreateWithPath(CFTypeRef path, int flags, PointerByReference result);
        int SecStaticCodeCheckValidity(CFTypeRef code, int flags, CFTypeRef requirement);
        int SecCodeCopyGuestWithAttributes(CFTypeRef host, CFDictionaryRef attributes, int flags,
                                           PointerByReference result);
        int SecCodeCheckValidity(CFTypeRef code, int flags, CFTypeRef requirement);
        int SecCodeCopySigningInformation(CFTypeRef code, int flags, PointerByReference result);
    }

    interface Url extends Library {

        CFTypeRef CFURLCreateFromFileSystemRepresentation(CFAllocatorRef allocator, byte[] path, CFIndex bytes,
                                                         byte directory);
    }
}
