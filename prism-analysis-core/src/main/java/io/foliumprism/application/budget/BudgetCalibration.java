package io.foliumprism.application.budget;

import io.foliumprism.workspace.discovery.ProjectScale;

import java.util.Optional;

/**
 * 由受信宿主按同一机器、能力与项目族提供的完整样本。只累计规模和消耗统计，不保存源码或路径
 * 记录、关系和预留按 Java 字节密度估算，时间按启动模块数估算。不能用于放宽权限或截断分析
 */
public final class BudgetCalibration {

    private static final int MIN_SAMPLES = 3;
    private static final int MAX_FACTOR = 2;
    private long samples;
    private long modules;
    private long javaBytes;
    private long files;
    private Forecast total = new Forecast(0, 0, 0, 0);

    /**
     * 分析结果的记录数、关系数、宿主累计预留字节和受理至结束的毫秒数
     * 预留不等于 JVM 实际内存，暂存及包大小在没有写出样本时保持未知
     */
    public record Forecast(long records, long relations, long reservedBytes, long millis) {

        public Forecast {
            if (records < 0 || relations < 0 || relations > records || reservedBytes < 0 || millis < 0) {
                throw new IllegalArgumentException("校准指标无效");
            }
        }
    }

    /**
     * 仅纳入独立的成功分析。先完整计算，任一累计溢出都保留原模型
     */
    public synchronized void observe(ProjectScale scale, Forecast actual) {
        if (!usable(scale) || actual.records == 0 || actual.millis == 0 || actual.reservedBytes == 0) {
            throw new IllegalArgumentException("校准需要完整的非空样本");
        }
        long nextBytes = Math.addExact(javaBytes, scale.javaBytes());
        long nextFiles = Math.addExact(files, scale.files());
        long nextModules = Math.addExact(modules, scale.repositories());
        total = new Forecast(Math.addExact(total.records, actual.records),
                Math.addExact(total.relations, actual.relations),
                Math.addExact(total.reservedBytes, actual.reservedBytes), Math.addExact(total.millis, actual.millis));
        javaBytes = nextBytes;
        files = nextFiles;
        modules = nextModules;
        samples++;
    }

    /**
     * 只估计与样本平均规模相近的完整清单。无样本、缺口或超出范围时返回空
     */
    public synchronized Optional<Forecast> predict(ProjectScale scale) {
        if (samples < MIN_SAMPLES || !usable(scale) || !near(scale.javaBytes(), javaBytes)
                || !near(scale.files(), files) || !near(scale.repositories(), modules)) {
            return Optional.empty();
        }
        double ratio = (double) scale.javaBytes() / javaBytes;
        return Optional.of(new Forecast(Math.round(total.records * ratio), Math.round(total.relations * ratio),
                Math.round(total.reservedBytes * ratio), Math.round(total.millis * ((double) scale.repositories() / modules))));
    }

    private static boolean usable(ProjectScale scale) {
        return scale.complete() && scale.repositories() > 0 && scale.javaBytes() > 0 && scale.javaFiles() > 0;
    }

    private boolean near(long value, long sum) {
        double average = (double) sum / samples;
        return value >= average / MAX_FACTOR && value <= average * MAX_FACTOR;
    }
}
