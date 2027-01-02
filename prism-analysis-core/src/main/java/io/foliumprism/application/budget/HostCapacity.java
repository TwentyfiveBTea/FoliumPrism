package io.foliumprism.application.budget;

import com.sun.management.OperatingSystemMXBean;
import io.foliumprism.execution.ExecutionResources;
import io.foliumprism.execution.isolation.WorkerIsolation;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 宿主瞬时观测。物理空闲量未知时记零，不推断 Worker 通过了完整性或权限预检
 */
public record HostCapacity(int processors, long heapAvailable, long physicalFree, boolean workerPlatform,
                           ExecutionResources.Usage usage, Storage storage) {

    private static final long DISK_FLOOR = 256L << 20;

    public HostCapacity {
        Objects.requireNonNull(usage);
        Objects.requireNonNull(storage);
        if (processors < 1 || heapAvailable < 0 || physicalFree < 0) {
            throw new IllegalArgumentException("宿主资源观测无效");
        }
    }

    /**
     * 只检查宿主已授权的现存目录，禁止将目标项目路径直接传入。无法确认磁盘空间时拒绝预估
     */
    public static HostCapacity inspect(ExecutionResources resources, UUID workspace, Path state, Path temp, Path out)
            throws IOException {
        Storage storage = new Storage(probe(state), probe(temp), probe(out));
        Runtime runtime = Runtime.getRuntime();
        long heap = runtime.maxMemory() - runtime.totalMemory() + runtime.freeMemory();
        long free = ManagementFactory.getOperatingSystemMXBean() instanceof OperatingSystemMXBean os
                ? Math.max(0, os.getFreeMemorySize()) : 0;
        return new HostCapacity(runtime.availableProcessors(), Math.max(0, heap), free,
                WorkerIsolation.supportedPlatform(), resources.usage(workspace), storage);
    }

    private static Disk probe(Path path) throws IOException {
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("无法确认资源目录");
        }
        // 无卷标识的平台合并记账，避免把同一容量反复分配
        long volume = path.getFileSystem().supportedFileAttributeViews().contains("unix")
                ? ((Number) Files.getAttribute(path, "unix:dev", LinkOption.NOFOLLOW_LINKS)).longValue() : 0;
        return new Disk(volume, Files.getFileStore(path).getUsableSpace());
    }

    public record Disk(long volume, long usable) {}

    /**
     * 同卷取最小观测值后依次扣减，避免多个目录共享空闲量及求和溢出
     */
    public record Storage(Disk state, Disk temp, Disk output) {

        public boolean fits(long stateBytes, long tempBytes, long outputBytes) {
            Map<Long, Long> remaining = new HashMap<>();
            for (Disk disk : new Disk[]{state, temp, output}) {
                if (disk.usable < DISK_FLOOR) {
                    return false;
                }
                remaining.merge(disk.volume, disk.usable - DISK_FLOOR, Math::min);
            }
            return charge(remaining, state, stateBytes) && charge(remaining, temp, tempBytes)
                    && charge(remaining, output, outputBytes);
        }

        private boolean charge(Map<Long, Long> remaining, Disk disk, long bytes) {
            long available = remaining.get(disk.volume);
            if (bytes < 0 || bytes > available) {
                return false;
            }
            remaining.put(disk.volume, available - bytes);
            return true;
        }
    }
}
