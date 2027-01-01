package io.foliumprism.query;

import java.util.Map;

/**
 * 一次检索或追踪的私有进度。仅由当前请求或单个有效游标持有，不在两次请求间保留授权
 */
public interface ResultStream {

    /**
     * 逐条生成已核验的 JSON 投影，返回空引用表示耗尽
     */
    Map<String, Object> next(QueryControl control);

    /**
     * 当前进度占用字节，不含各读者共享的不可变语义图
     */
    long retainedBytes();
}
