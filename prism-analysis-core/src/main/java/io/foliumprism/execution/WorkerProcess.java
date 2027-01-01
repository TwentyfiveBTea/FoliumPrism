package io.foliumprism.execution;

import io.foliumprism.execution.exception.WorkerException;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static io.foliumprism.api.task.enums.ResourceLimit.*;
import static io.foliumprism.api.task.enums.TaskCode.*;

/**
 * 单模块进程的宿主监督。启动、管道和退出共用同一截止时间
 * 启动器负责先施加系统隔离和进程资源上限，此处的派生观察只提供额外防御
 */
public final class WorkerProcess {

    private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(20);
    private static final int DISCARD_BYTES = 8192;

    private final Thread channel;
    private final Thread diagnostics;
    private final CountDownLatch authorized = new CountDownLatch(1);
    private final AtomicReference<WorkerException> failure = new AtomicReference<>();
    private final Set<ProcessHandle> descendants = new HashSet<>();
    private volatile Process child;
    private volatile boolean stopping;
    private long discarded;

    /**
     * 仅供受信宿主选择固定的受限启动器。启动失败时启动器负责清理尚未交接的资源
     */
    @FunctionalInterface
    public interface Launcher {

        Process start() throws IOException;

        /**
         * 在宿主监督线程上核验已启动进程，第一次核验通过前不会派发输入
         * 进程可在任意一次核验期间退出，平台应同时检查已观测的限额事件
         */
        default void inspect(Process process) throws WorkerException, InterruptedException {}

        /**
         * 只按该受信启动器约定的退出状态识别内存拒绝，不能从错误流推断
         */
        default boolean memoryLimitExit(int status) {
            return false;
        }
    }

    /**
     * 在专用通信线程内交互。协议校验失败时抛出异常，正常返回也须等候进程退出
     */
    @FunctionalInterface
    public interface Exchange {

        void transfer(InputStream fromWorker, OutputStream toWorker) throws IOException;
    }

    private WorkerProcess(Launcher launcher, Exchange exchange, long logBytes) {
        diagnostics = ExecutionResources.workerThread(() -> discard(logBytes));
        channel = ExecutionResources.workerThread(() -> communicate(launcher, exchange));
        // 通信线程意外中止也必须失败，不能走进程级默认处理器输出未净化的堆栈
        Thread.UncaughtExceptionHandler abort = (thread, cause) ->
                failure.compareAndSet(null, new WorkerException(WORKER_FAILED));
        channel.setUncaughtExceptionHandler(abort);
        diagnostics.setUncaughtExceptionHandler(abort);
    }

    /**
     * 采用宿主默认错误流预算，其余约束同指定错误流预算的重载
     */
    public static void run(ExecutionResources resources, Launcher launcher, Exchange exchange, Runnable check,
                           long timeoutNanos, long cleanupNanos) throws IOException, InterruptedException {
        run(resources, launcher, exchange, check, timeoutNanos, cleanupNanos, LOG_BYTES.maximum());
    }

    /**
     * 按剩余时限等待独占进程许可并监督本次交互，排队期间也检查取消和授权
     * 宿主检查在调用线程上执行，拒绝时原样向上传递。清理超时则优先报告残留
     *
     * @param timeoutNanos 含排队和启动的剩余时长，收紧至模块上限
     * @param cleanupNanos 进程和全部线程共用的回收宽限
     * @param logBytes 错误流累计字节上限，错误原文不会传递给宿主调用方
     * @return 本次已丢弃的错误流字节数，调用方据此扣减任务的剩余额度
     * @throws WorkerException 启动、协议、进程退出或回收未通过核验
     * @throws InterruptedException 调用线程被中断
     */
    public static long run(ExecutionResources resources, Launcher launcher, Exchange exchange, Runnable check,
                           long timeoutNanos, long cleanupNanos, long logBytes) throws IOException, InterruptedException {
        Objects.requireNonNull(resources);
        Objects.requireNonNull(launcher);
        Objects.requireNonNull(exchange);
        Objects.requireNonNull(check);
        if (cleanupNanos <= 0 || logBytes < 0 || logBytes > LOG_BYTES.maximum()) {
            throw new IllegalArgumentException("工作进程预算无效");
        }
        if (timeoutNanos <= 0) {
            throw new WorkerException(MODULE_TIMEOUT);
        }
        long until = System.nanoTime() + Math.min(timeoutNanos, TimeUnit.MILLISECONDS.toNanos(MODULE_MILLIS.maximum()));
        check(resources, check, until);
        WorkerProcess worker = new WorkerProcess(launcher, exchange, logBytes);
        while (!resources.claimWorker(worker)) {
            pause(until);
            check(resources, check, until);
        }
        WorkerException rejected;
        try {
            check(resources, check, until);
            worker.channel.start();
            worker.supervise(resources, launcher, check, until);
            return worker.discarded;
        } catch (WorkerException failure) {
            rejected = failure;
        } catch (InterruptedException cancelled) {
            // 回收超时会替代中断异常，仍向上层保留取消信号
            Thread.currentThread().interrupt();
            throw cancelled;
        } finally {
            try {
                worker.stop(Math.min(cleanupNanos, TimeUnit.MILLISECONDS.toNanos(CLEANUP_MILLIS.maximum())));
            } finally {
                resources.retireWorker();
            }
        }
        // 退出时最后一次采样或管道可能先失效。回收完成后以受信启动器确认的内存退出码为准
        if ((rejected.code() == UNSUPPORTED || rejected.code() == PROTOCOL_ERROR || rejected.code() == WORKER_FAILED)
                && worker.child != null && launcher.memoryLimitExit(worker.child.exitValue())) {
            throw new WorkerException(RESOURCE_LIMIT);
        }
        throw rejected;
    }

    private static void check(ExecutionResources resources, Runnable check, long until)
            throws InterruptedException, WorkerException {
        if (Thread.interrupted()) {
            throw new InterruptedException();
        }
        if (resources.isClosed()) {
            throw new WorkerException(CANCELLED);
        }
        check.run();
        if (until - System.nanoTime() <= 0) {
            throw new WorkerException(MODULE_TIMEOUT);
        }
    }

    static void pause(long until) throws InterruptedException {
        TimeUnit.NANOSECONDS.sleep(Math.min(POLL_NANOS, until - System.nanoTime()));
    }

    /**
     * 以启动完成为界复核一次授权。等待期间持续看护进程，不在调用线程上读写管道
     */
    private void supervise(ExecutionResources resources, Launcher launcher, Runnable check, long until)
            throws WorkerException, InterruptedException {
        while (true) {
            boolean finished = exited();
            Process started = child;
            if (started != null) {
                launcher.inspect(started);
                observe(started);
                if (!descendants.isEmpty()) {
                    throw new WorkerException(UNSUPPORTED);
                }
                if (!started.isAlive() && started.exitValue() != 0) {
                    throw new WorkerException(WORKER_FAILED);
                }
            }
            check(resources, check, until);
            WorkerException problem = failure.get();
            if (problem != null) {
                throw problem;
            }
            if (finished) {
                if (started == null) {
                    throw new WorkerException(WORKER_FAILED);
                }
                return;
            }
            if (started != null) {
                authorized.countDown();
            }
            pause(until);
        }
    }

    private void communicate(Launcher launcher, Exchange exchange) {
        if (stopping) {
            return;
        }
        try {
            child = Objects.requireNonNull(launcher.start());
        } catch (IOException | RuntimeException e) {
            failure.compareAndSet(null, new WorkerException(UNSUPPORTED));
            return;
        }
        try (InputStream response = child.getInputStream(); OutputStream request = child.getOutputStream()) {
            diagnostics.start();
            if (stopping) {
                return;
            }
            authorized.await();
            if (!stopping) {
                exchange.transfer(response, request);
            }
        } catch (InterruptedException e) {
            failure.compareAndSet(null, new WorkerException(CANCELLED));
            Thread.currentThread().interrupt();
        } catch (WorkerException e) {
            failure.compareAndSet(null, new WorkerException(e.code()));
        } catch (IOException | RuntimeException e) {
            failure.compareAndSet(null, new WorkerException(PROTOCOL_ERROR));
        } finally {
            if (stopping && child.isAlive()) {
                child.toHandle().destroyForcibly();
            }
        }
    }

    private void discard(long left) {
        byte[] buffer = new byte[DISCARD_BYTES];
        try (InputStream errors = child.getErrorStream()) {
            int size;
            while ((size = errors.read(buffer, 0, (int) Math.min(buffer.length, left + 1))) >= 0) {
                discarded += size;
                left -= size;
                if (left < 0) {
                    failure.compareAndSet(null, new WorkerException(RESOURCE_LIMIT));
                    return;
                }
            }
        } catch (IOException | RuntimeException e) {
            failure.compareAndSet(null, new WorkerException(WORKER_FAILED));
        }
    }

    private void observe(Process process) {
        if (process.isAlive()) {
            process.descendants().forEach(descendants::add);
        }
    }

    boolean onChannel() {
        return Thread.currentThread() == channel;
    }

    boolean exited() {
        return !channel.isAlive() && !diagnostics.isAlive() && (child == null || !child.isAlive())
                && descendants.stream().noneMatch(ProcessHandle::isAlive);
    }

    /**
     * 直接向进程句柄发终止请求，避免在监督线程上关闭阻塞中的管道
     * 重复中断不重置宽限，退出后恢复回收期间收到的中断
     */
    private void stop(long grace) throws WorkerException {
        long until = System.nanoTime() + grace;
        stopping = true;
        boolean interrupted = Thread.interrupted();
        try {
            while (!exited()) {
                Process started = child;
                if (started != null) {
                    observe(started);
                    descendants.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
                    if (started.isAlive()) {
                        started.toHandle().destroyForcibly();
                    }
                }
                channel.interrupt();
                diagnostics.interrupt();
                if (until - System.nanoTime() <= 0) {
                    throw new WorkerException(CLEANUP_TIMEOUT);
                }
                try {
                    pause(until);
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
