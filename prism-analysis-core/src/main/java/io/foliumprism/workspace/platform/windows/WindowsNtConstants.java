package io.foliumprism.workspace.platform.windows;

import com.sun.jna.platform.win32.WinNT;

/**
 * Windows 句柄访问使用的 NT 对象属性、打开选项和路径前缀。
 */
final class WindowsNtConstants {

    /**
     * 禁止解析对象名称时跟随重解析点。遇到需要重解析的路径时，系统拒绝打开。
     *
     * @see <a href="https://learn.microsoft.com/en-us/windows/win32/api/ntdef/ns-ntdef-_object_attributes">
     *     Microsoft ntdef.h — OBJ_DONT_REPARSE</a>
     */
    static final int OBJ_DONT_REPARSE = 0x00001000;

    /**
     * 使用同步 I/O，等待期间不接受警报。打开句柄时须同时请求 {@code SYNCHRONIZE} 权限。
     *
     * @see <a href="https://learn.microsoft.com/en-us/windows-hardware/drivers/ddi/ntifs/nf-ntifs-ntcreatefile">
     *     Microsoft ntifs.h — FILE_SYNCHRONOUS_IO_NONALERT</a>
     */
    static final int FILE_SYNCHRONOUS_IO_NONALERT = 0x00000020;

    /**
     * 打开重解析点本身以检查并拒绝它。保留 {@code NtOpenFile} 的选项名，复用 JNA 对应的 Win32 标志值。
     *
     * @see <a href="https://learn.microsoft.com/en-us/windows-hardware/drivers/ddi/ntifs/nf-ntifs-ntcreatefile">
     *     Microsoft ntifs.h — FILE_OPEN_REPARSE_POINT</a>
     * @see WinNT#FILE_FLAG_OPEN_REPARSE_POINT
     */
    static final int FILE_OPEN_REPARSE_POINT = WinNT.FILE_FLAG_OPEN_REPARSE_POINT;

    /**
     * Win32 扩展路径前缀，打开盘符根和核对句柄返回的完整路径时使用。
     *
     * @see <a href="https://learn.microsoft.com/en-us/windows/win32/fileio/naming-a-file#win32-file-namespaces">
     *     Microsoft — Win32 File Namespaces</a>
     */
    static final String DOS_PREFIX = "\\\\?\\";

    /**
     * 仅供同包的文件访问实现静态引用。
     */
    private WindowsNtConstants() {}
}
