package io.foliumprism.model.enums;

/**
 * 首版语义记录字典
 */
public enum RecordType {

    /**
     * 隔离逻辑身份的工作区
     */
    WORKSPACE,

    /**
     * 有稳定键和源码版本的仓库
     */
    REPOSITORY,

    /**
     * 仓库内的模块与源集
     */
    MODULE,

    /**
     * 逻辑服务及可见名称
     */
    SERVICE,

    /**
     * 已固定的文件与内容指纹
     */
    FILE,

    /**
     * 允许披露的配置投影
     */
    CONFIG,

    /**
     * 语言声明
     */
    SYMBOL,

    /**
     * 调用者内部的独立引用位置
     */
    OCCURRENCE,

    /**
     * 声明所承载的框架实体
     */
    ENTITY,

    /**
     * 给定上下文中的一次静态判断
     */
    DECISION,

    /**
     * 带来源和方向的一条关系
     */
    RELATION,

    /**
     * 指向固定来源的直接证据
     */
    SOURCE_EVIDENCE,

    /**
     * 与语义对象关联的稳定诊断
     */
    DIAGNOSTIC
}
