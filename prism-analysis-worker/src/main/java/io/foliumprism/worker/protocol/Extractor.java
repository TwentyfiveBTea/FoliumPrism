package io.foliumprism.worker.protocol;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.Set;

/**
 * 同一内置提取器共享同类输入的一次模块准备，只接收本次授权的只读副本和能力标识
 * 框架能力可以复用语言提取器，配置则推迟到对应槽位才解析
 */
@FunctionalInterface
interface Extractor {

    Prepared prepare(String kind, Map<String, ByteBuffer> files, Set<String> capabilities, Runnable check)
            throws IOException;

    /**
     * 按宿主槽位顺序交付结果，不得自行指定文件、帧序号或结束状态
     */
    interface Prepared {

        void emit(String file, Output output) throws IOException;
    }

    /**
     * 能力、事实和问题代码由协议层按注册表复核
     */
    interface Output {

        void send(String type, String capability, String code, Map<String, ?> payload) throws IOException;
    }
}
