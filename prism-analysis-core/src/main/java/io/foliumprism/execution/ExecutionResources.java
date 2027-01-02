package io.foliumprism.execution;

import io.foliumprism.api.query.QueryLimits;
import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.execution.policy.ExecutionPolicy;

import java.time.Duration;
import java.util.ArrayList;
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

    /**
     * JDK 21 的进程管道可能在持有内部监视器时阻塞。正式进程限一个，分别用一条短期
     * 平台线程处理双向协议和错误流，避免占满宿主虚拟线程的载体而无法执行取消
     */
    private static final ThreadFactory WORKER_IO = Thread.ofPlatform().daemon()
            .inheritInheritableThreadLocals(false).name("prism-worker-io-", 1).factory();

    private final ExecutionPolicy policy;
    private final TaskBudget grant;
    private final QueryLimits queryLimits;
    private final ThreadFactory threads;
    private final ScheduledThreadPoolExecutor timer;
    private final Semaphore processing;
    private final Map<UUID, Lease> active = new HashMap<>();
    private final List<Reservation> reservations = new ArrayList<>();
    private long reservedMemory;
    private long reservedTemp;
    private volatile boolean closed;
    private WorkerProcess worker;
    private Thread workerOwner;
    private Reservation workerReservation;
    private boolean retiring;

    /**
     * 使用独立的守护定时线程，任务使用默认调度器上的虚拟线程
     */
    public ExecutionResources(ExecutionPolicy policy) {
        this(policy, TaskBudget.defaults());
    }

    /**
     * 仅由受信宿主按已验收的资源范围创建，所有协调器共享同一授权上限
     */
    public ExecutionResources(ExecutionPolicy policy, TaskBudget grant) {
        this(policy, grant, QueryLimits.maximum());
    }

    public ExecutionResources(ExecutionPolicy policy, TaskBudget grant, QueryLimits queryLimits) {
        this(policy, grant, queryLimits, Thread.ofVirtual().inheritInheritableThreadLocals(false).factory(),
                new ScheduledThreadPoolExecutor(1, Thread.ofPlatform().inheritInheritableThreadLocals(false)
                        .daemon().name("prism-deadline").factory()));
    }

    ExecutionResources(ExecutionPolicy policy, ThreadFactory threads, ScheduledThreadPoolExecutor timer) {
        this(policy, TaskBudget.defaults(), QueryLimits.maximum(), threads, timer);
    }

    private ExecutionResources(ExecutionPolicy policy, TaskBudget grant, QueryLimits queryLimits,
                               ThreadFactory threads,
                               ScheduledThreadPoolExecutor timer) {
        this.grant = Objects.requireNonNull(grant);
        this.queryLimits = Objects.requireNonNull(queryLimits);
        this.policy = Objects.requireNonNull(policy);
        this.threads = Objects.requireNonNull(threads);
        this.timer = Objects.requireNonNull(timer);
        timer.setRemoveOnCancelPolicy(true);
        processing = new Semaphore(policy.processingParallelism(), true);
    }

    /**
     * 宿主上限独立于单次请求，构造更大的请求本身不产生授权
     */
    public TaskBudget grant() {
        return grant;
    }

    public QueryLimits queryLimits() {
        return queryLimits;
    }

    public boolean permits(TaskBudget request) {
        return grant.covers(request);
    }

    static Thread communicationThread(Runnable work) {
        return COMMUNICATION.newThread(work);
    }

    static Thread workerThread(Runnable work) {
        return WORKER_IO.newThread(work);
    }

    /**
     * 预检和正式处理竞争同一个进程名额，不占用或借用扫描许可
     */
    synchronized boolean claimWorker(WorkerProcess candidate) {
        if (closed || hasWorker()) {
            return false;
        }
        worker = candidate;
        workerOwner = Thread.currentThread();
        workerReservation = reservations.reversed().stream()
                .filter(item -> !item.released && item.owner == workerOwner)
                .findFirst().orElse(null);
        retiring = false;
        return true;
    }

    synchronized void retireWorker() {
        retiring = true;
        hasWorker();
    }

    /**
     * 回收超时后保留占用，直到核实迟退出的进程和通信线程均已停止
     */
    private synchronized boolean hasWorker() {
        if (worker != null && retiring && worker.exited()) {
            worker = null;
            workerOwner = null;
            workerReservation = null;
        }
        return worker != null;
    }

    /**
     * 当次预检在申请线程内同步执行，先占用在途额度，不创建任务号、线程或定时器
     * 满额返回 null，关闭后拒绝预留。收到的凭据必须由申请方在预检结束时关闭
     */
    public synchronized Reservation reserveAdmission(UUID workspace) {
        if (closed) {
            throw new RejectedExecutionException();
        }
        Objects.requireNonNull(workspace);
        reap();
        if (full(workspace, null)) {
            return null;
        }
        Reservation reservation = new Reservation(workspace);
        reservations.add(reservation);
        return reservation;
    }

    /**
     * 一次预检的容量凭据。兑换为正式任务后关闭不会归还任务占用
     */
    public final class Reservation implements AutoCloseable {

        private final UUID workspace;
        private final Thread owner = Thread.currentThread();
        private final long startedNanos = System.nanoTime();
        private boolean released;
        private long readingMemory;

        private Reservation(UUID workspace) {
            this.workspace = workspace;
        }

        /**
         * 任务总时间从预检预留时开始累计，时钟与 System.nanoTime 相同
         */
        public long startedNanos() {
            return startedNanos;
        }

        /**
         * 受限片段预检完成后在当前线程内借用同一处理许可和工作集，不能插队或兑换任务
         * 未取得时不等待，关闭本次预留时一并归还
         *
         * @param bytes 本次读取及检查所需的正字节数
         * @return 是否已取得两项资源
         */
        public boolean tryAcquireReading(long bytes) {
            synchronized (ExecutionResources.this) {
                reap();
                if (closed || released || owner != Thread.currentThread() || readingMemory != 0
                        || !reservations.contains(this) || workerReservation == this || bytes <= 0
                        || bytes > grant.limit(MEMORY_BYTES) - reservedMemory) {
                    return false;
                }
                try {
                    if (!processing.tryAcquire(0, TimeUnit.NANOSECONDS)) {
                        return false;
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return false;
                }
                readingMemory = bytes;
                reservedMemory += bytes;
                return true;
            }
        }

        @Override
        public void close() {
            synchronized (ExecutionResources.this) {
                if (readingMemory > 0) {
                    reservedMemory -= readingMemory;
                    readingMemory = 0;
                    processing.release();
                }
                released = true;
                reap();
            }
        }
    }

    private boolean full(UUID workspace, Reservation replacing) {
        int count = active.size() + reservations.size() - (replacing == null ? 0 : 1);
        return count >= policy.maxInFlight() || localTasks(workspace, replacing) >= policy.maxPerWorkspace();
    }

    private long localTasks(UUID workspace, Reservation replacing) {
        return active.values().stream().filter(lease -> lease.workspace.equals(workspace)).count()
                + reservations.stream().filter(item -> item != replacing && item.workspace.equals(workspace)).count();
    }

    /**
     * 同一时点的在途任务和预留字节，仅供评估，不能用作准入凭证
     */
    public record Usage(int tasks, int workspaceTasks, boolean workerBusy, long memory, long temporary,
                        int availableSlots) {}

    public synchronized Usage usage(UUID workspace) {
        Objects.requireNonNull(workspace);
        reap();
        int total = active.size() + reservations.size();
        int local = (int) localTasks(workspace, null);
        int slots = Math.min(policy.maxInFlight() - total, policy.maxPerWorkspace() - local);
        return new Usage(total, local, worker != null, reservedMemory, reservedTemp, closed ? 0 : slots);
    }

    /**
     * 同时检查两级额度，满额返回 null，关闭后拒绝登记。回调只负责取消及标记回收超时
     * 调用方持任务锁至启动或回滚，以便关闭与登记互斥
     */
    public Lease tryAdmit(UUID workspace, UUID id, Runnable work, Runnable cancel, Runnable expired) {
        return tryAdmit(workspace, id, work, cancel, expired, null);
    }

    /**
     * 在同一锁内核对登记后的工作区容量并兑换预检凭据，未预留的任务传 null
     * 拒绝跨宿主、重复使用或尚未结束受限进程的预留。失败时申请方仍须关闭原凭据
     */
    public synchronized Lease tryAdmit(UUID workspace, UUID id, Runnable work, Runnable cancel, Runnable expired,
                                       Reservation reservation) {
        return tryAdmit(workspace, id, work, cancel, expired, reservation, grant);
    }

    /**
     * 准入与逐次预留共同约束任务上限，拒绝由调用者自行扩大宿主授权
     */
    public synchronized Lease tryAdmit(UUID workspace, UUID id, Runnable work, Runnable cancel, Runnable expired,
                                       Reservation reservation, TaskBudget budget) {
        if (!permits(budget)) {
            throw new IllegalArgumentException("请求超出宿主资源范围");
        }
        if (closed) {
            throw new RejectedExecutionException();
        }
        Objects.requireNonNull(workspace);
        Objects.requireNonNull(id);
        Objects.requireNonNull(cancel);
        Objects.requireNonNull(expired);
        reap();
        if (reservation != null && (!reservations.contains(reservation) || reservation.released
                || reservation == workerReservation || reservation.readingMemory > 0)) {
            throw new IllegalStateException("预检凭据不可用");
        }
        if (full(workspace, reservation)) {
            return null;
        }
        // 先确保定时线程可启动，避免首次调度在任务入队后才因创建线程失败而丢失取消句柄
        if (timer.getPoolSize() == 0 && !timer.prestartCoreThread()) {
            throw new RejectedExecutionException();
        }
        Thread thread = Objects.requireNonNull(threads.newThread(work));
        thread.setName("prism-task-" + id);
        Lease lease = new Lease(workspace, thread, cancel, expired, budget);
        if (active.putIfAbsent(id, lease) != null) {
            throw new IllegalStateException("重复登记任务");
        }
        if (reservation != null) {
            reservations.remove(reservation);
        }
        return lease;
    }

    /**
     * 返回包含预检、等待及未退出工作在内的宿主占用
     */
    public synchronized int inFlight() {
        reap();
        return active.size() + reservations.size();
    }

    /**
     * 退出回调仍在线程内执行。按需核对实际终止状态，避免为每个任务再创建一个等待线程
     */
    private void reap() {
        // 回收超时的通信线程仍可能持有冻结字节，必须连同所属任务或预检一起保留额度
        hasWorker();
        reservations.removeIf(item -> item.released && item != workerReservation);
        active.values().removeIf(lease -> {
            if (!lease.started || lease.thread.isAlive() || lease.thread == workerOwner) {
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
        return closed && inFlight() == 0 && !hasWorker() && timer.isTerminated();
    }

    /**
     * 宿主为同一任务累计预留的工作集与暂存字节
     */
    public record Allocation(long memory, long temporary) {}

    /**
     * 单次尝试的资源凭据。启动失败或执行退出时归还，取消请求和任务终态不触发归还
     */
    public final class Lease {

        private final UUID workspace;
        private final TaskBudget budget;
        private final Thread thread;
        private final Runnable cancel;
        private final Runnable expired;
        private boolean started;
        private boolean processingHeld;
        private long memory;
        private long temp;

        public Allocation allocation() {
            synchronized (ExecutionResources.this) {
                return new Allocation(memory, temp);
            }
        }

        private Lease(UUID workspace, Thread thread, Runnable cancel, Runnable expired, TaskBudget budget) {
            this.budget = budget;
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
         * 逐项预留资源。扫描许可归还后，仅允许当前任务的在用协议线程追加内存，沿用任务退出回收机制
         */
        public boolean reserve(long memoryBytes, long tempBytes) {
            synchronized (ExecutionResources.this) {
                reap();
                boolean owner = Thread.currentThread() == thread && processingHeld;
                boolean channel = workerOwner == thread && worker != null && !retiring && worker.onChannel()
                        && tempBytes == 0;
                if (!owner && !channel || memoryBytes < 0 || tempBytes < 0
                        || !budget.fits(MEMORY_BYTES, memory, memoryBytes) || !budget.fits(TEMP_BYTES, temp, tempBytes)
                        || memoryBytes > grant.limit(MEMORY_BYTES) - reservedMemory
                        || tempBytes > grant.limit(TEMP_BYTES) - reservedTemp) {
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
            while (hasWorker() && until - System.nanoTime() > 0) {
                WorkerProcess.pause(until);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            synchronized (this) {
                reap();
            }
        }
    }
}
