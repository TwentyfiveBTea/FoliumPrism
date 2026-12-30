package io.foliumprism.workspace.platform.windows;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.NTSecApi.LSA_UNICODE_STRING;
import com.sun.jna.win32.StdCallLibrary;
import com.sun.jna.win32.W32APIOptions;

import static com.sun.jna.platform.win32.WinNT.*;
import static io.foliumprism.workspace.platform.windows.WindowsNtConstants.*;

/**
 * Windows x64 和 ARM64 的文件访问绑定。单独使用嵌套结构体时不会加载 Windows 系统库。
 */
final class WindowsNative {

    private static final NtDll NT = Native.load("ntdll", NtDll.class);
    static final Kernel KERNEL = Native.load("kernel32", Kernel.class, W32APIOptions.UNICODE_OPTIONS);

    private WindowsNative() {}

    /**
     * 补充 JNA Platform 尚未提供的按句柄查询卷、路径及文件信息的接口。
     */
    interface Kernel extends Kernel32 {

        boolean GetVolumeInformationByHandleW(HANDLE file, Pointer name, int nameLength, Pointer serial,
                                              Pointer componentLength, Pointer flags, char[] format, int length);
        int GetFinalPathNameByHandleW(HANDLE file, char[] path, int length, int flags);
        boolean GetFileInformationByHandle(HANDLE file, FileInformation info);
    }

    private interface NtDll extends StdCallLibrary {

        int NtOpenFile(HANDLEByReference handle, int access, ObjectAttributes attributes, Pointer status,
                       int share, int options);
    }

    /**
     * 补充 JNA Platform 未封装的 BY_HANDLE_FILE_INFORMATION。
     * 文件大小和索引用高低两个 DWORD 表示，时间戳保留原始精度。
     */
    @Structure.FieldOrder({"attributes", "created", "accessed", "modified", "volume", "sizeHigh",
            "sizeLow", "links", "indexHigh", "indexLow"})
    public static final class FileInformation extends Structure {

        public int attributes;
        public FILETIME created;
        public FILETIME accessed;
        public FILETIME modified;
        public int volume;
        public int sizeHigh;
        public int sizeLow;
        public int links;
        public int indexHigh;
        public int indexLow;
    }

    /**
     * OBJECT_ATTRIBUTES 以父目录句柄为根，名称为指向单个 UTF-16 路径分量的指针。
     */
    @Structure.FieldOrder({"length", "root", "name", "attributes", "securityDescriptor", "securityQuality"})
    public static final class ObjectAttributes extends Structure {

        public int length;
        public HANDLE root;
        public LSA_UNICODE_STRING.ByReference name;
        public int attributes;
        public Pointer securityDescriptor;
        public Pointer securityQuality;
    }

    /**
     * 将已校验的单个路径分量封装为相对于父目录句柄的 NT 对象名。
     * 名称缓冲区和状态块仅在同步调用期间有效。返回原始 NTSTATUS，由句柄层处理失败。
     */
    static int openRelative(HANDLEByReference child, HANDLE parent, String component, int access) {
        int length = component.length() * Character.BYTES;
        // IO_STATUS_BLOCK 的两个字段均占一个指针宽度，仅用于接收本机调用结果。
        try (Memory text = new Memory(length + Character.BYTES);
             Memory status = new Memory(2L * Native.POINTER_SIZE)) {
            text.setWideString(0, component);
            ObjectAttributes attributes = new ObjectAttributes();
            attributes.length = attributes.size();
            attributes.root = parent;
            attributes.name = new LSA_UNICODE_STRING.ByReference();
            attributes.name.Length = (short) length;
            attributes.name.MaximumLength = (short) text.size();
            attributes.name.Buffer = text;
            attributes.attributes = OBJ_DONT_REPARSE;
            return NT.NtOpenFile(child, access | SYNCHRONIZE, attributes, status, FILE_SHARE_READ,
                    FILE_OPEN_REPARSE_POINT | FILE_SYNCHRONOUS_IO_NONALERT);
        }
    }
}
