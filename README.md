# FoliumPrism

面向 Spring 生态的静态语义分析工具。当前工程提供构建和依赖自检，使用内置 Java 样例验证独立 JDT 进程。暂不接受项目路径或外部源码。

## 构建与自检

在仓库根目录使用 JDK 21。已验证的组合为 macOS arm64、Eclipse Temurin 21.0.10+7 和 Maven 3.9.16。若终端默认使用其他 JDK，可在当前终端先选择已安装的 JDK 21。

```sh
# macOS
export JAVA_HOME="$(/usr/libexec/java_home -v 21)"
export PATH="$JAVA_HOME/bin:$PATH"

./mvnw -v
./mvnw -B -ntp clean verify
java -cp 'prism-analysis-cli/target/probe/lib/*' io.foliumprism.cli.PrismCli --self-test
```

首次构建需要获取 Wrapper 指定的 Maven 和构建依赖。准备好缓存后，可用 `./mvnw -o -B -ntp clean verify` 复验。构建按根 POM 顺序串行执行。请仅在本项目使用这些命令。

预期输出为一行 JSON，`offset` 是内置源码中方法名的 UTF-16 起始偏移，按零计数。

```json
{"type":"UserService","method":"getUserName","returnType":"String","offset":41}
```

## 模块与验证范围

- `prism-analysis-core` 负责工作区授权、文件发现、输入冻结、标识计算和任务编排，并提供 Java 自检入口，启动独立 JVM 并校验结果。
- `prism-analysis-worker` 用 JDT 解析内置样例，只接受固定的自检请求。
- `prism-analysis-cli` 通过 picocli 调用 Core，组装 `target/probe/lib/` 和 `target/probe/worker/lib/` 两组原始 JAR。自检时请保留两者的相对位置，只运行自己构建的受信产物。

`verify` 会核对两个目录的文件及其内容，并从独立进程执行命令行和 Java 调用测试。使用 `--help` 查看参数。自检只验证工程连通性与样例行为，尚未实现对真实仓库的安全隔离和语义分析。

### 双仓验收语料

步骤 02 提供 [e01-mini-v1 虚构订单仓与商品仓](prism-analysis-core/src/test/resources/corpus/e01-mini-v1/README.md)。分题答案和源码证据分别保存在 `cases.jsonl` 和 `evidence.jsonl` 中，每行一个对象。在根目录单独运行以下命令，核对输入字节、源码位置、独立预期、变更序列和宿主读取边界。

```sh
./mvnw -B -ntp -pl prism-analysis-core '-Dtest=E01*Test' test
```

这些测试只使用自带材料。CLI 和 SDK 仍只支持自检，Feign 与 MVC 跨仓匹配留待后续实现。

### 分析任务控制

步骤 03 在 Core 内提供[任务协调器](prism-analysis-core/src/main/java/io/foliumprism/application/task/TaskCoordinator.java)。同一结果会话共享一个协调器，通过 [TaskSource](prism-analysis-core/src/main/java/io/foliumprism/application/task/TaskSource.java) 提供当前权限、输入和工作单元。下面的命令运行专项测试，包括虚构仓库的只读联验。

```sh
./mvnw -B -ntp -pl prism-analysis-core '-Dtest=Task*Test' test
```

| 操作 | 会话内行为 |
| --- | --- |
| `start`、`status`、`await` | 受理时分配独立任务号，可查看阶段、耗时、文件计数和诊断，或等待终态。完成发现前总数未知 |
| `cancel`、`retry` | 取消请求可重复提交，最终状态通过回执核对。重试重新鉴权并获取当前输入，产生关联父任务的新任务号 |
| `lastSuccess` | 仅返回同一授权、工作区和范围内最近一次完整结果。提交前核对输入、授权、代次和结果引用，旧任务不能覆盖新结果 |
| `releaseReceipt`、`close` | 已回收的终态任务可显式释放回执。关闭协调器时停止接收新任务并取消尚未提交的工作 |

[资源预算](prism-analysis-core/src/main/java/io/foliumprism/api/task/enums/ResourceLimit.java)可按请求下调。工作集和暂存按宿主申报的字节预留，工作单元未退出时继续占用额度。诊断使用固定分类与获准的逻辑位置，超出展示上限仍保留分类计数。

测试使用受控执行结果。主动少选仓库、缺少配置等情况可保留完整的已选范围。已选文件处理失败时，仅经核验的独立部分可作为 `PARTIAL` 返回。无可用结果时任务失败。当前结果引用只在本次宿主会话内有效，不写入磁盘。正式 Worker 隔离、真实解析和快照恢复仍待后续步骤接入。

### 统一执行资源与并发控制

步骤 03-A 在 Core 内按受信宿主限制并发。[执行策略](prism-analysis-core/src/main/java/io/foliumprism/execution/policy/ExecutionPolicy.java)默认允许宿主最多 4 个在途任务、每工作区最多 2 个。任务各用一个虚拟线程，发现和处理输入共用一路许可，校验期间其他任务可进入处理。等待计入总时限，启动和重试满额时立即返回 `BUSY`。这些默认值只允许收紧，尚未做性能校准。

- 独立使用 `TaskCoordinator(source)` 时，协调器创建并关闭自己的资源。
- 同一宿主有多个入口时，创建一份 [ExecutionResources](prism-analysis-core/src/main/java/io/foliumprism/execution/ExecutionResources.java)，通过 `TaskCoordinator(source, resources)` 传入。各协调器共享并发、工作集、暂存额度和定时器，回执与结果代次仍属于各自会话。关闭借用方只取消自己的工作。独立 JVM 各自计量。
- 宿主关闭时统一取消并等待，默认共用 2 秒宽限。`CLEANUP_TIMEOUT` 表示未按时回收，迟到结果不会生效。通过 `inFlight()` 和 `isTerminated()` 核对实际退出，任务线程退出后才归还额度。
- 内置自检单独管理通信虚拟线程与子进程，超时或中断时一起回收。正式 Worker 隔离留待步骤 05-A 验收。

在项目根目录复验任务控制、并发限制和自检通信。

```sh
./mvnw -B -ntp -pl prism-analysis-core '-Dtest=Execution*Test,Task*Test,ProbeProcessTest' test
```

### 工作区文件发现

步骤 04 由受信宿主在 Core 中执行。传入 1～16 个显式项目根即可使用默认约定，也可单独选择外置工作区 YAML。两种来源都要通过本次授权，YAML 只描述范围，不能授权访问仓库。当前仅用临时目录中的虚构项目验收，正式入口在打开仓库或描述前检查隔离能力。

- [工作区请求](prism-analysis-core/src/main/java/io/foliumprism/workspace/configuration/WorkspaceRequest.java)按调用基准解析直接路径。每根只发现 `src/main/java` 下的生产源码和 `src/main/resources` 下的 `application.properties`、`application.yml`、`application.yaml`。不搜索子工程。外置描述按文件所在目录解析仓库根，显式空配置列表保持为空。
- [工作区发现](prism-analysis-core/src/main/java/io/foliumprism/workspace/access/WorkspaceDiscovery.java)通过平台句柄核对目录及文件身份。每层名称先计量、再排序，排除构建、依赖、工具和测试目录。生成源码须由宿主另行授权。默认上限为 32 层目录、100,000 个枚举项、10,000 个纳入文件及 128 MiB 净输入。
- [发现清单](prism-analysis-core/src/main/java/io/foliumprism/workspace/discovery/DiscoveryResult.java)只保留仓库引用、相对路径、类别、观测大小和跳过原因等元数据。主动少选仓库、非 Git 和缺少可选配置均可完整成功。已选仓库消失时标出缺口，只有独立可用的部分可返回 `PARTIAL`。身份变化或越界拒绝交付。
- 由 `TaskCoordinator.startDiscovery` 接入宿主共享资源。通过 `status` 获取枚举、纳入数量，使用 `cancel` 停止扫描。`discoveryResult` 随回执释放，独立扫描不推进分析代次，不写快照或产物。
- 分析请求额外预检 `~/.foliumprism/outputs/<workspace_id>/<analysis_run_id>/` 或指定的全新最终目录，检查与源码、状态、暂存的隔离。预检不创建目录，后续安装时仍须复核。当前 CLI 仍只提供自检。

在仓库根目录执行步骤 04 专项测试。

```sh
./mvnw -B -ntp -pl prism-analysis-core '-Dtest=WorkspaceDiscoveryTest,Discovery*Test,E01DiscoveryTest,WorkspaceRequestTest,WorkspaceYamlTest,OutputPlanTest,NativeDirectoryTest,WindowsDirectoryTest' test
```

### 固定输入与身份

步骤 05 在 Core 内把一次文件发现变成可复核的输入清单。相同登记下，交换项目参数、文件枚举顺序或暂存位置，输入标识保持一致。改动源码或人工服务绑定会改变输入标识。单独扫描不建档。

- [会话登记](prism-analysis-core/src/main/java/io/foliumprism/workspace/access/WorkspaceRegistry.java)按主体、状态根和完整根集合核对物理身份。目录替换会被拒绝，迁移必须重新授权并明确指定原仓库键。登记只在当前会话内有效。
- [读取与复核](prism-analysis-core/src/main/java/io/foliumprism/workspace/access/InputFreeze.java)在宿主共享许可内检查已发现的文件版本，建立任务私有只读副本，再比对原始字节和选中范围。撤权、取消或混用版本时不交付。只有独立可用的部分能以 `PARTIAL` 返回。
- [输入清单](prism-analysis-core/src/main/java/io/foliumprism/workspace/input/InputManifest.java)记录逻辑仓库、源根、相对路径、指纹、版本与绑定。Java 按原始字节计算摘要，证据位置保留 BOM 和 CRLF。配置只允许公开投影，缺少受限提取结果时标为 `UNAVAILABLE`，不返回配置原文摘要和长度。F01 的公开投影由测试明确提供，正式配置提取留到步骤 08。
- [Git 状态](prism-analysis-core/src/main/java/io/foliumprism/workspace/git/GitState.java)需宿主对相应根显式批准 `gitMetadataRoots`。只读本仓的 HEAD、本地松散分支、松散提交与树对象和 v2 索引，比较选中范围的变更，不执行 Git。核实没有 `.git` 才标为 `DIRECTORY`。未授权时不探测，无法核实、遇到打包对象或不支持的布局时标为 `UNKNOWN`，不推断工作树干净。
- [稳定标识](prism-analysis-core/src/main/java/io/foliumprism/identity/StableIds.java)分别计算范围、输入、分析配置、逻辑对象及修订标识。修订分开记录语义、证据位置和判定依据的变化。

受信宿主通过 `TaskCoordinator.startInput` 提交分析预检计划和会话登记，使用返回的工作区与任务号查询 `inputResult`。受理时固定范围基准，完成时复核代次。这个阶段不推进有效版本、不封存分析快照，也不产生交付包。正式入口仍先检查 Worker 隔离，当前仅在测试中使用虚构仓库。

在仓库根目录执行步骤 05 专项测试。

```sh
./mvnw -B -ntp -pl prism-analysis-core '-Dtest=CanonicalJsonTest,StableIdsTest,RevisionTest,WorkspaceRegistryTest,ObservedReadTest,SourceTextTest,FileFingerprintTest,GitStateTest,GitInputTest,E01InputTest,InputConsistencyTest,InputTaskTest,TaskCoordinatorTest,TaskControlTest' test
```

### Core 包结构

以 [`io.foliumprism`](prism-analysis-core/src/main/java/io/foliumprism) 为根包，按功能域组织代码。异常和枚举分别放在所属功能域的 `exception` 和 `enums` 子包。

| 包 | 职责 | 主要类型 |
| --- | --- | --- |
| `api` | Java 自检入口 | `EngineProbe` |
| `api.task`、`api.task.enums` | 请求、回执、预算、诊断及状态约束 | `AnalysisRequest`、`TaskReceipt`、`TaskBudget`、`Diagnostic`、`TaskState` |
| `application.task` | 登记、调度、计量、取消、校验与生效决定 | `TaskCoordinator`、`TaskRun`、`TaskSource` |
| `application.task.enums`、`application.task.exception` | 输入类型和受控拒绝原因 | `InputKind`、`TaskException` |
| `execution` | 宿主共享额度、任务线程、定时器与 Worker 自检通信 | `ExecutionResources`、`ProbeProcess` |
| `execution.policy` | 受信宿主的并发与关闭策略 | `ExecutionPolicy` |
| `execution.enums` | Worker 输入类别 | `WorkerInput` |
| `identity` | 规范 JSON、逻辑身份、范围、配置与修订摘要 | `CanonicalJson`、`StableIds` |
| `workspace.configuration` | 路径和外置描述的归一化、仓库选择 | `WorkspaceRequest`、`WorkspaceDescription`、`Repository`、`WorkspaceYaml` |
| `workspace.access` | 授权和输出预检、只读发现、会话登记及输入复核 | `DiscoveryPlan`、`WorkspaceDiscovery`、`OutputPlan`、`WorkspaceAccess`、`SecureFileAccess`、`WorkspaceRegistry`、`InputPlan`、`InputFreeze` |
| `workspace.input` | 输入清单、文件指纹和位置验证 | `InputManifest`、`FileFingerprint`、`SourceText` |
| `workspace.git` | 受控的仓库版本与变更核验 | `GitState`、`GitInspection` |
| `workspace.discovery` | 文件清单、覆盖缺口、统计和发现预算 | `DiscoveryInventory`、`DiscoveryResult` |
| `workspace.platform.macos` | 用 macOS 文件描述符逐段打开路径、核对身份和权限 | `MacOsSecureFileAccess`、`DarwinHandle`、`DarwinNative`、`DarwinConstants` |
| `workspace.platform.windows` | 校验 Windows 路径、NTFS 句柄和目录权限 | `WindowsSecureFileAccess`、`WindowsHandle`、`WindowsNative`、`WindowsNtConstants`、`WindowsPath`、`WindowsPermissions` |
| `workspace.policy` | 限定发现授权、识别敏感字段并限制披露 | `DiscoveryPolicy`、`DisclosurePolicy` |
| `workspace.exception` | 传递工作区访问异常 | `WorkspaceException` |
| `workspace.enums` | 标识纳入依据、跳过与拒绝原因、指纹与投影状态 | `Inclusion`、`DiscoveryReason`、`WorkspaceRejectionReason`、`FingerprintKind`、`ProjectionState` |

## 工作区访问边界

步骤 01 在虚构项目上验证宿主单文件读取。CLI 和 SDK 仍只运行内置自检，仓库分析在打开目录前返回 `ISOLATION_UNAVAILABLE`。

Core 使用 JNA 和 JNA Platform 5.16.0。`DarwinNative` 和 `WindowsNative` 复用 JNA Platform 的声明，集中定义缺少的原生接口和结构体。`DarwinHandle` 和 `WindowsHandle` 负责打开、核验和关闭文件描述符或句柄。

步骤 01 单文件读取使用的输入、临时和输出根须为已存在、互不包含、无链接的物理绝对路径。临时和输出目录须归当前用户独占。无法验证时拒绝访问。

| 宿主环境 | 文件访问范围 | 当前验证状态 |
| --- | --- | --- |
| macOS 26 arm64 | 本地 APFS，临时和输出目录权限为 `0700` 且无扩展 ACL | 已用虚构输入验证，含[并发替换和权限测试](prism-analysis-core/src/test/java/io/foliumprism/workspace/access/MacOsWorkspaceAccessTest.java) |
| Windows x64 / ARM64 JVM | 本地固定盘 NTFS，拒绝重解析点，临时和输出目录的 DACL 仅允许当前用户 | 已实现适配并测试[路径规则](prism-analysis-core/src/test/java/io/foliumprism/workspace/platform/windows/WindowsPathTest.java)，[目录记录解码](prism-analysis-core/src/test/java/io/foliumprism/workspace/platform/windows/WindowsDirectoryTest.java)使用合成输入验证，本机接口待 Windows 实测 |
| Linux 及其他未适配环境 | 宿主文件访问返回 `UNSUPPORTED` | 尚未实现，不回退到普通路径读取 |

[通用工作区测试](prism-analysis-core/src/test/java/io/foliumprism/workspace/access/WorkspaceAccessTest.java)覆盖目录授权、链接、越界、读取上限和最小披露。符号链接用例需要创建链接的权限。只读取指定的 Java 源码、目标配置和受支持的构建描述。Java 文件上限为 2 MiB，其他输入为 256 KiB。只读副本保留在任务内存中，不落盘，不写入源码、临时或输出目录。日志和 JSON 不返回输入内容。

[Worker 隔离测试](prism-analysis-worker/src/test/java/io/foliumprism/worker/WorkerIsolationTest.java)使用普通 JVM 和 macOS 实验策略对照，探测虚构屏障文件、本机回环连接、子进程和输入写入。实验只在测试代码中调用 `sandbox-exec`，无法据此确认正式分发的隔离能力。

**05-A 正式 Worker 安全隔离与真实项目访问准入** 安排在步骤 05 固定输入之后、步骤 06 建立语义模型之前。只有对应平台组合通过隔离验收、取得当次项目授权并通过运行时检查，宿主才可读取指定仓库。Worker 只接收本次任务的模块只读副本。

本项目采用 [Apache License 2.0](LICENSE)。
