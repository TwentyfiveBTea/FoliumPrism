package io.foliumprism.workspace.enums;

/**
 * 工作区访问拒绝的固定分类。枚举名同时用作异常消息，不附带输入数据
 */
public enum WorkspaceRejectionReason {

    /**
     * 工作区描述或来源组合不合法
     */
    INVALID_INPUT,

    /**
     * 请求的仓库或生成源码未获本次宿主授权
     */
    DENIED,

    /**
     * 请求的最终产物位置已存在，禁止覆盖
     */
    OUTPUT_EXISTS,

    /**
     * 当前平台、文件系统或本机接口无法提供所需的安全读取能力
     */
    UNSUPPORTED,

    /**
     * 工作进程缺少已验证的隔离能力，宿主在打开仓库目录前拒绝分析
     */
    ISOLATION_UNAVAILABLE,

    /**
     * 路径格式、目录深度、文件名或文件类型不符合工作区访问规则
     */
    INVALID_PATH,

    /**
     * 无法打开或检查指定路径，例如路径不存在或当前用户权限不足
     */
    INACCESSIBLE,

    /**
     * 输入、临时和输出目录中有两个指向同一物理目录，或一个位于另一个之内
     */
    OVERLAPPING_ROOTS,

    /**
     * 临时或输出目录的所有者、权限或扩展访问控制列表无法保证仅当前用户可访问
     */
    NOT_PRIVATE,

    /**
     * 路径包含符号链接、存在链接循环，或目标文件的硬链接数不为一
     */
    LINK,

    /**
     * 路径的中间层不是目录，或最终读取目标不是普通文件
     */
    NOT_REGULAR,

    /**
     * 目标文件或其父目录与授权输入根目录位于不同的文件系统卷
     */
    DIFFERENT_VOLUME,

    /**
     * 复核时发现目录或文件身份、文件状态或实际读取长度与先前检查结果不一致
     */
    CHANGED,

    /**
     * 文件长度无效或超过该类文件的单次读取上限
     */
    LIMIT_EXCEEDED,

    /**
     * 无法为固定输入及其复核预留工作集
     */
    RESOURCE_LIMIT,

    /**
     * 获取已打开文件的状态、读取内容或释放系统资源时发生错误
     */
    IO_FAILURE
}
