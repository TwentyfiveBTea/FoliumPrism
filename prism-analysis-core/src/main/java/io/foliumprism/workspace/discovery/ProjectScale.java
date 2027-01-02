package io.foliumprism.workspace.discovery;

import io.foliumprism.workspace.discovery.DiscoveryResult.File;
import io.foliumprism.workspace.discovery.DiscoveryResult.Project;
import io.foliumprism.workspace.enums.DiscoveryReason;

import java.util.HashMap;
import java.util.Map;

/**
 * 从当次已授权清单提取的统计，不包含路径或正文。每个仓库仅选择一个生产模块，
 * 有缺口时仅代表已观察的部分，不能当作实际解析量
 */
public record ProjectScale(int repositories, int enumerated, int javaFiles, int configFiles,
                           long javaBytes, long configBytes, long largest, long largestJava,
                           long largestModuleBytes, long pathChars, Map<DiscoveryReason, Integer> exclusions,
                           boolean complete) {

    private static final long FILE_OVERHEAD_BYTES = 2048;
    private static final long PATH_WORK_BYTES_PER_CHAR = 16;
    private static final long REREAD_FACTOR = 4;
    private static final long JAVA_WORK_BYTES_PER_SOURCE_BYTE = 10;

    public ProjectScale {
        exclusions = Map.copyOf(exclusions);
        if (repositories < 0 || enumerated < 0 || javaFiles < 0 || configFiles < 0 || javaBytes < 0
                || configBytes < 0 || largest < 0 || largestJava < 0 || largestModuleBytes < 0 || pathChars < 0) {
            throw new IllegalArgumentException("无效清单统计");
        }
    }

    /**
     * 复用已完成的有界枚举，读取原始清单时可精确计算路径记账，脱敏清单仅能估算
     */
    public static ProjectScale measure(DiscoveryResult inventory) {
        Map<Project, Long> sizes = new HashMap<>();
        int java = 0;
        long bytes = 0;
        long largest = 0;
        long largestJava = 0;
        long module = 0;
        long chars = 0;
        for (File file : inventory.files()) {
            long size = file.bytes();
            largest = Math.max(largest, size);
            module = Math.max(module, sizes.merge(file.project(), size, Math::addExact));
            chars += file.path().length();
            if (file.inclusion().isJavaSource()) {
                java++;
                bytes = Math.addExact(bytes, size);
                largestJava = Math.max(largestJava, size);
            }
        }
        return new ProjectScale(inventory.projects().size(), inventory.enumerated(), java,
                inventory.files().size() - java, bytes, inventory.bytes() - bytes, largest, largestJava,
                module, chars, inventory.counts(), inventory.complete());
    }

    public int files() {
        return Math.addExact(javaFiles, configFiles);
    }

    public long inputBytes() {
        return Math.addExact(javaBytes, configBytes);
    }

    public long skipped() {
        return exclusions.values().stream().mapToLong(Integer::longValue).sum();
    }

    /**
     * 输入冻结时一次预留的副本、文件管理及串行复核工作集，不包含枚举、Git、语义图或 Worker RSS
     */
    public long copyReservation(boolean analyze) {
        long filesCost = Math.addExact(inputBytes(), FILE_OVERHEAD_BYTES * files());
        long overhead = Math.addExact(Math.multiplyExact(PATH_WORK_BYTES_PER_CHAR, pathChars),
                Math.multiplyExact(REREAD_FACTOR, largest));
        return Math.addExact(Math.addExact(filesCost, overhead),
                analyze ? Math.multiplyExact(JAVA_WORK_BYTES_PER_SOURCE_BYTE, largestJava) : 0);
    }
}
