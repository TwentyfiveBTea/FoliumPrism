package io.foliumprism.query;

/**
 * 单次执行期间的守卫，超时、撤权和取消时立即中止
 */
public interface QueryControl {

    void check();

    /**
     * 在检查每条边之前扣减跨页共享的访问额度
     */
    void visitEdge();

    /**
     * 只允许当前主体读取的记录参与结果投影
     */
    boolean visible(String id);
}
