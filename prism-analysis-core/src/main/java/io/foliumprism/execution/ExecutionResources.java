package io.foliumprism.execution;

import io.foliumprism.execution.policy.ExecutionPolicy;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

import static io.foliumprism.api.task.enums.ResourceLimit.MEMORY_BYTES;
import static io.foliumprism.api.task.enums.ResourceLimit.TEMP_BYTES;

/**
 * 一个受信宿主显式持有一份执行资源。借用方共享准入、工作集和串行处理许可
 * 资源锁只保护登记和计量，不能持锁回调协调器、等待许可或等待线程退出
 */
public final class ExecutionResources implements AutoCloseable {

    private static final ThreadFactory COMMUNICATION = Thread.ofVirtual()
            .inheritInheritableThreadLocals(false).name("prism-probe-io-", 1).factory();

    private final ExecutionPolicy policy;
    private final ThreadFactory threads;
    private final ScheduledThreadPoolExecutor timer;
    private final Semaphore processing;
    private final Map<UUID, Lease> active = new HashMap<>();
    private long reservedMemory;
    private long reservedTemp;
    private volatile boolean closed;

    /**
     * 使用独立的守护定时线程，任务使用默认调度器上的虚拟线程
     */
    public ExecutionResources(ExecutionPolicy policy) {
        this(policy, Thread.ofVirtual().inheritInheritableThreadLocals(false).factory(),
                new ScheduledThreadPoolExecutor(1, Thread.ofPlatform().inheritInheritableThreadLocals(false)
                        .daemon().name("prism-deadline").factory()));
    }

    ExecutionResources(ExecutionPolicy policy, ThreadFactory threads, ScheduledThreadPoolExecutor timer) {
        this.policy = Objects.requireNonNull(policy);
        this.threads = Objects.requireNonNull(threads);
        this.timer = Objects.requireNonNull(timer);
        timer.setRemoveOnCancelPolicy(true);
        processing = new Semaphore(policy.processingParallelism(), true);
    }

    static Thread communicationThread(Runnable work) {
        return COMMUNICATION.newThread(work);
    }

    /**
     * 同时检查两级额度，满额返回 null，关闭后拒绝登记。回调只负责取消及标记回收超时
     * 调用方持任务锁至启动或回滚，以便关闭与登记互斥
     */
    public synchronized Lease tryAdmit(UUID workspace, UUID id, Runnable work, Runnable cancel, Runnable expired) {
        if (closed) {
            throw new RejectedExecutionException();
        }
        Objects.requireNonNull(workspace);
        Objects.requireNonNull(id);
        Objects.requireNonNull(cancel);
        Objects.requireNonNull(expired);
        reap();
        long local = active.values().stream().filter(lease -> lease.workspace.equals(workspace)).count();
        if (active.size() >= policy.maxInFlight() || local >= policy.maxPerWorkspace()) {
            return null;
        }
        // 先确保定时线程可启动，避免首次调度在任务入队后才因创建线程失败而丢失取消句柄
        if (timer.getPoolSize() == 0 && !timer.prestartCoreThread()) {
            throw new RejectedExecutionException();
        }
        Thread thread = Objects.requireNonNull(threads.newThread(work));
        thread.setName("prism-task-" + id);
        Lease lease = new Lease(workspace, thread, cancel, expired);
        if (active.putIfAbsent(id, lease) != null) {
            throw new IllegalStateException("重复登记任务");
        }
        return lease;
    }

    /**
     * 返回包含等待及未退出工作在内的宿主占用
     */
    public synchronized int inFlight() {
        reap();
        return active.size();
    }

    /**
     * 退出回调仍在线程内执行。按需核对实际终止状态，避免为每个任务再创建一个等待线程
     */
    private void reap() {
        active.values().removeIf(lease -> {
            if (!lease.started || lease.thread.isAlive()) {
                return false;
            }
            reservedMemory -= lease.memory;
            reservedTemp -= lease.temp;
            return true;
        });
    }

    /**
     * 核对回执对应的线程是否仍占用额度
     */
    public synchronized boolean isActive(UUID id) {
        reap();
        return active.containsKey(id);
    }

    /**
     * 正常完成后在任务锁外等待退出，避免调用方马上重试时仍占用上一项的额度
     */
    public void awaitExit(UUID id) throws InterruptedException {
        Lease lease;
        synchronized (this) {
            lease = active.get(id);
        }
        if (lease != null && lease.thread != Thread.currentThread()) {
            lease.thread.join(Duration.ofMillis(policy.shutdownMillis()));
            synchronized (this) {
                reap();
            }
        }
    }

    /**
     * 宿主已停止准入，执行中的任务也须停止派发
     */
    public boolean isClosed() {
        return closed;
    }

    /**
     * 关闭后仍可检查残留工作和定时线程的退出情况
     */
    public synchronized boolean isTerminated() {
        return closed && inFlight() == 0 && timer.isTerminated();
    }

    /**
     * 单次尝试的资源凭据。启动失败或执行退出时归还，取消请求和任务终态不触发归还
     */
    public final class Lease {

        private final UUID workspace;
        private final Thread thread;
        private final Runnable cancel;
        private final Runnable expired;
        private boolean started;
        private boolean processingHeld;
        private long memory;
        private long temp;

        private Lease(UUID workspace, Thread thread, Runnable cancel, Runnable expired) {
            this.workspace = workspace;
            this.thread = thread;
            this.cancel = cancel;
            this.expired = expired;
        }

        /**
         * 在登记和定时注册成功后启动
         */
        public void start() {
            synchronized (ExecutionResources.this) {
                if (closed || !active.containsValue(this)) {
                    throw new RejectedExecutionException();
                }
                thread.start();
                started = true;
            }
        }

        /**
         * 中断等待或处理，资源保留至执行方退出
         */
        public void interrupt() {
            thread.interrupt();
        }

        /**
         * 为任务注册一次性回调，返回值由协调器在切换阶段时取消
         */
        public ScheduledFuture<?> schedule(Runnable action, long nanos) {
            return timer.schedule(action, nanos, TimeUnit.NANOSECONDS);
        }

        /**
         * 等待发现和处理的共享许可，返回 false 表示已用尽本次等待时间
         */
        public boolean acquireProcessing(long nanos) throws InterruptedException {
            if (Thread.currentThread() != thread || processingHeld) {
                throw new IllegalStateException("只能由当前任务申请处理许可");
            }
            processingHeld = processing.tryAcquire(nanos, TimeUnit.NANOSECONDS);
            return processingHeld;
        }

        /**
         * 仅在成功获取后调用，校验阶段不再占用处理许可
         */
        public void releaseProcessing() {
            if (Thread.currentThread() != thread || !processingHeld) {
                throw new IllegalStateException("当前任务未持有处理许可");
            }
            processingHeld = false;
            processing.release();
        }

        /**
         * 逐项同时预留两种资源，失败时不扣减任何一种
         */
        public boolean reserve(long memoryBytes, long tempBytes) {
            synchronized (ExecutionResources.this) {
                reap();
                if (Thread.currentThread() != thread || !processingHeld || memoryBytes < 0 || tempBytes < 0
                        || memoryBytes > MEMORY_BYTES.maximum() - reservedMemory
                        || tempBytes > TEMP_BYTES.maximum() - reservedTemp) {
                    return false;
                }
                reservedMemory += memoryBytes;
                reservedTemp += tempBytes;
                memory += memoryBytes;
                temp += tempBytes;
                return true;
            }
        }

        /**
         * 仅撤销从未启动的登记。已运行的任务由宿主按线程终止状态回收
         */
        public void rollback() {
            synchronized (ExecutionResources.this) {
                if (!started) {
                    active.values().remove(this);
                }
            }
        }
    }

    /**
     * 先取消全部工作，再用同一截止时间等待退出。超时或中断时保留未退出的占用
     * 关闭返回后可通过 {@link #isTerminated()} 检查是否已全部回收
     */
    @Override
    public void close() {
        List<Lease> pending;
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            reap();
            pending = List.copyOf(active.values());
        }
        long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(policy.shutdownMillis());
        try {
            pending.forEach(lease -> lease.cancel.run());
            for (Lease lease : pending) {
                long left = until - System.nanoTime();
                if (left > 0 && lease.thread != Thread.currentThread() && lease.thread.isAlive()) {
                    lease.thread.join(Duration.ofNanos(left));
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            try {
                pending.forEach(lease -> lease.expired.run());
            } finally {
                timer.shutdown();
            }
        }
        try {
            timer.awaitTermination(until - System.nanoTime(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            synchronized (this) {
                reap();
            }
        }
    }
}
