package io.foliumprism.workspace.platform.macos;

import com.sun.jna.Pointer;
import com.sun.jna.platform.mac.SystemB.Statfs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 对照 macOS arm64 SDK 中的 struct stat 和 struct statfs，防止升级依赖后字段错位。
 */
@EnabledOnOs(value = OS.MAC, architectures = "aarch64")
class DarwinLayoutTest {

    @Test
    void mapsIdentityLengthAndVolumeAtNativeOffsets() {
        DarwinNative.Stat stat = new DarwinNative.Stat();
        assertEquals(144, stat.size());
        Pointer data = stat.getPointer();
        data.setShort(6, (short) 2);
        data.setLong(8, 101);
        data.setLong(80, 102);
        data.setLong(96, 103);
        stat.read();
        assertEquals(2, stat.links);
        assertEquals(101, stat.inode);
        assertEquals(102, stat.birthSeconds);
        assertEquals(103, stat.size);

        Statfs volume = new Statfs();
        assertEquals(2168, volume.size());
        volume.getPointer().setInt(64, 104);
        volume.getPointer().setByte(72, (byte) 'a');
        volume.read();
        assertEquals(104, volume.f_flags);
        assertEquals('a', volume.f_fstypename[0]);
    }
}
