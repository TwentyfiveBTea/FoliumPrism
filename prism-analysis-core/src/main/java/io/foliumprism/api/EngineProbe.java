package io.foliumprism.api;

import io.foliumprism.execution.ProbeProcess;

import java.io.IOException;

/**
 * 验证本地构建目录里的宿主与独立工作进程能否协作。
 * 仅用于工程初始化，固定使用随包样例，不读取工作区。
 */
public final class EngineProbe {

    private EngineProbe() {}

    /**
     * 从受信构建目录的 lib 加载当前核心库，在相邻的 worker/lib 启动配套进程。
     * 调用结束前回收进程，不接受用户提供的工作目录或源码。
     *
     * @return 已核对的单行 JSON 样例结果
     * @throws IOException 缺少分装目录、启动失败、超时或结果不符合预期
     * @throws InterruptedException 调用线程被中断
     */
    public static String verify() throws IOException, InterruptedException {
        return ProbeProcess.verify();
    }
}
