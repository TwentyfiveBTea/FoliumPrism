package io.foliumprism.workspace.platform.windows;

import com.sun.jna.Pointer;
import com.sun.jna.platform.win32.NTSecApi.LSA_UNICODE_STRING;
import com.sun.jna.platform.win32.WinNT.HANDLE;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 在 64 位 JVM 上用合成数据核对结构布局，不加载 Windows 系统库。
 */
@EnabledIfSystemProperty(named = "os.arch", matches = "amd64|x86_64|aarch64")
class WindowsLayoutTest {

    @Test
    void readsNativeFileInformationWithDwordAlignment() {
        WindowsNative.FileInformation info = new WindowsNative.FileInformation();
        assertEquals(52, info.size());
        Pointer data = info.getPointer();
        data.setInt(4, 101);
        data.setInt(24, 102);
        data.setInt(28, 103);
        data.setInt(32, 104);
        data.setInt(36, 105);
        data.setInt(40, 2);
        data.setInt(44, 106);
        data.setInt(48, 107);
        info.read();
        assertEquals(101, info.created.dwLowDateTime);
        assertEquals(102, info.modified.dwHighDateTime);
        assertEquals(103, info.volume);
        assertEquals(104, info.sizeHigh);
        assertEquals(105, info.sizeLow);
        assertEquals(2, info.links);
        assertEquals(106, info.indexHigh);
        assertEquals(107, info.indexLow);
    }

    @Test
    void passesParentAndNameByReference() {
        WindowsNative.ObjectAttributes attributes = new WindowsNative.ObjectAttributes();
        assertEquals(48, attributes.size());
        attributes.root = new HANDLE(Pointer.createConstant(101));
        attributes.name = new LSA_UNICODE_STRING.ByReference();
        attributes.name.Length = 12;
        attributes.attributes = WindowsNtConstants.OBJ_DONT_REPARSE;
        attributes.write();
        Pointer data = attributes.getPointer();
        assertEquals(101, Pointer.nativeValue(data.getPointer(8)));
        assertEquals(attributes.name.getPointer(), data.getPointer(16));
        assertEquals(12, attributes.name.getPointer().getShort(0));
        assertEquals(0x1000, data.getInt(24));
    }
}
