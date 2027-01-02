# FoliumPrism

面向 Spring 生态的静态语义分析工具。当前 CLI 仅提供构建和依赖自检，使用内置 Java 样例验证独立 JDT 进程。Core 已提供授权清单、工程识别、受限配置提取、模块内 Java 静态调用分析、Spring MVC 端点目录和直接 OpenFeign 请求的跨仓匹配，CLI 暂不接受项目路径。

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

- `prism-analysis-core` 负责工作区授权、文件发现、输入冻结、标识计算、工程归属、服务身份、Java 事实核验、MVC 目录、Feign 请求及服务和端点判定、任务编排、内存语义图及固定版本查询，并提供 Java 自检入口，启动独立 JVM 并校验结果。
- `prism-analysis-worker` 保留内置 JDT 自检入口，另在受限进程内核验输入、提取配置、解析同模块 Java 源码及定位直接 MVC 和 OpenFeign 注解。
- `prism-analysis-cli` 通过 picocli 调用 Core，组装 `target/probe/lib/` 和 `target/probe/worker/lib/` 两组原始 JAR。自检时请保留两者的相对位置，只运行自己构建的受信产物。

`verify` 会核对两个目录的文件及其内容，并从独立进程执行命令行和 Java 调用测试。使用 `--help` 查看参数。自检只验证工程连通性与样例行为。当前分装没有绑定受限分析应用，不能用来分析真实仓库。

### 双仓验收语料

步骤 02 提供 [e01-mini-v1 虚构订单仓与商品仓](prism-analysis-core/src/test/resources/corpus/e01-mini-v1/README.md)。分题答案和源码证据分别保存在 `cases.jsonl` 和 `evidence.jsonl` 中，每行一个对象。在根目录单独运行以下命令，核对输入字节、源码位置、独立预期、变更序列和宿主读取边界。

```sh
./mvnw -B -ntp -pl prism-analysis-core '-Dtest=E01*Test' test
```

这些测试只使用自带材料。CLI 和 SDK 仍只支持自检。[受限跨仓验证](#openfeign-跨仓匹配)另在 macOS 临时签名应用中运行。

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

测试使用受控执行结果。主动少选仓库、缺少配置等情况可保留完整的已选范围。已选文件处理失败时，仅经核验的独立部分可作为 `PARTIAL` 返回。无可用结果时任务失败。当前结果引用只在本次宿主会话内有效，不写入磁盘。工程解析通过 `startProject` 接入受限 Worker，快照恢复仍待后续步骤接入。

### 统一执行资源与并发控制

步骤 03-A 在 Core 内按受信宿主限制并发。[执行策略](prism-analysis-core/src/main/java/io/foliumprism/execution/policy/ExecutionPolicy.java)默认允许宿主最多 4 个在途任务、每工作区最多 2 个。任务各用一个虚拟线程，发现和处理输入共用一路许可，校验期间其他任务可进入处理。等待计入总时限，启动和重试满额时立即返回 `BUSY`。这些默认值只允许收紧，尚未做性能校准。

- 独立使用 `TaskCoordinator(source)` 时，协调器创建并关闭自己的资源。
- 同一宿主有多个入口时，创建一份 [ExecutionResources](prism-analysis-core/src/main/java/io/foliumprism/execution/ExecutionResources.java)，通过 `TaskCoordinator(source, resources)` 传入。各协调器共享并发、工作集、暂存额度和定时器，回执与结果代次仍属于各自会话。关闭借用方只取消自己的工作。独立 JVM 各自计量。
- 宿主关闭时统一取消并等待，默认共用 2 秒宽限。`CLEANUP_TIMEOUT` 表示未按时回收，迟到结果不会生效。通过 `inFlight()` 和 `isTerminated()` 核对实际退出，任务线程及其关联进程和通信线程全部退出后才归还额度。
- 内置自检单独管理通信虚拟线程与子进程，超时或中断时一起回收。正式进程的额度与隔离验收见 [Worker 隔离与仓库准入](#worker-隔离与仓库准入)。

在项目根目录复验任务控制、并发限制和自检通信。

```sh
./mvnw -B -ntp -pl prism-analysis-core '-Dtest=Execution*Test,Task*Test,ProbeProcessTest' test
```

### 工作区文件发现

步骤 04 由受信宿主在 Core 中执行。传入 1～16 个显式项目根即可使用默认约定，也可单独选择外置工作区 YAML。两种来源都要通过本次授权，YAML 只描述范围，不能授权访问仓库。独立清单由受信调用方提交 `DiscoveryPlan.forScan`，仅授权清单时使用 `DiscoveryPolicy.forInventory()`。清单计划不能传给分析入口，反向混用也会被拒绝。

**独立清单已在 Core 接入。** [宿主准入](prism-analysis-core/src/main/java/io/foliumprism/workspace/access/InventoryAdmission.java)按 macOS 26.x arm64、正式版 JDK 21、64 位原生桥和同版本的 JNA / JNA Platform 检查。目录句柄还要核实本地 APFS、卷和根身份。兼容补丁升级无需登记，运行中环境变化则停止。实机覆盖 macOS 26.3.1、Temurin 21.0.10+7-LTS 和 JNA 5.16.0，其他补丁只做兼容性对照。CLI `scan` 和 SDK `inventory` 分别留到步骤 15、16 接入。

清单只占用在途和扫描额度，不检查 Worker，不申请进程许可，也不启动探针。除另行授权的外置 YAML 外，只枚举获准的文件元数据，不读取源码、配置正文或 Git 数据，不建档、不写缓存或结果。分析中的扫描仍先走[完整准入](#worker-隔离与仓库准入)，不能沿用清单授权。

- [工作区请求](prism-analysis-core/src/main/java/io/foliumprism/workspace/configuration/WorkspaceRequest.java)按调用基准解析直接路径。每根只发现 `src/main/java` 下的生产源码和 `src/main/resources` 下的 `application.properties`、`application.yml`、`application.yaml`。不搜索子工程。外置描述按文件所在目录解析仓库根，显式空配置列表保持为空。
- [工作区发现](prism-analysis-core/src/main/java/io/foliumprism/workspace/access/WorkspaceDiscovery.java)通过平台句柄核对目录及文件身份。读取外置描述前检查其父目录与获准根的物理身份，读取后复核所选根。敏感名称在返回清单时遮蔽。每层名称先计量、再排序，排除构建、依赖、工具和测试目录。生成源码须由宿主另行授权。默认上限为 32 层目录、100,000 个枚举项、10,000 个纳入文件及 128 MiB 净输入。
- [发现清单](prism-analysis-core/src/main/java/io/foliumprism/workspace/discovery/DiscoveryResult.java)只保留仓库引用、相对路径、类别、观测大小和跳过原因等元数据。主动少选仓库、非 Git 和缺少可选配置均可完整成功。已选仓库消失时标出缺口，只有独立可用的部分可返回 `PARTIAL`。身份变化或越界拒绝交付。
- 由 `TaskCoordinator.startDiscovery` 接入宿主共享资源。通过 `status` 获取枚举、纳入数量，使用 `cancel` 停止扫描。`discoveryResult` 随回执释放，独立扫描不推进分析代次，不写快照或产物。
- 分析请求额外预检 `~/.foliumprism/outputs/<workspace_id>/<analysis_run_id>/` 或指定的全新最终目录，检查与源码、状态、暂存的隔离。预检不创建目录，后续安装时仍须复核。当前 CLI 仍只提供自检。

在仓库根目录执行步骤 04 专项测试。

```sh
./mvnw -B -ntp -pl prism-analysis-core '-Dtest=Inventory*Test,WorkspaceDiscoveryTest,Discovery*Test,E01DiscoveryTest,WorkspaceRequestTest,WorkspaceYamlTest,OutputPlanTest,NativeDirectoryTest,WindowsDirectoryTest' test
```

### 固定输入与身份

步骤 05 在 Core 内把一次文件发现变成可复核的输入清单。相同登记下，交换项目参数、文件枚举顺序或暂存位置，输入标识保持一致。改动源码或人工服务绑定会改变输入标识。单独扫描不建档。

- [会话登记](prism-analysis-core/src/main/java/io/foliumprism/workspace/access/WorkspaceRegistry.java)按主体、状态根和完整根集合核对物理身份。目录替换会被拒绝，迁移必须重新授权并明确指定原仓库键。登记只在当前会话内有效。
- [读取与复核](prism-analysis-core/src/main/java/io/foliumprism/workspace/access/InputFreeze.java)在宿主共享许可内检查已发现的文件版本，建立任务私有只读副本，再比对原始字节和选中范围。撤权、取消或混用版本时不交付。只有独立可用的部分能以 `PARTIAL` 返回。
- [输入清单](prism-analysis-core/src/main/java/io/foliumprism/workspace/input/InputManifest.java)记录逻辑仓库、源根、相对路径、指纹、版本与绑定。Java 按原始字节计算摘要，证据位置保留 BOM 和 CRLF。配置只允许公开投影，缺少受限提取结果时标为 `UNAVAILABLE`，不返回配置原文摘要和长度。工程任务使用[受限配置提取](#受限配置提取)计算配置指纹。
- [Git 状态](prism-analysis-core/src/main/java/io/foliumprism/workspace/git/GitState.java)需宿主对相应根显式批准 `gitMetadataRoots`。只读本仓的 HEAD、本地松散分支、松散提交与树对象和 v2 索引，比较选中范围的变更，不执行 Git。核实没有 `.git` 才标为 `DIRECTORY`。未授权时不探测，无法核实、遇到打包对象或不支持的布局时标为 `UNKNOWN`，不推断工作树干净。
- [稳定标识](prism-analysis-core/src/main/java/io/foliumprism/identity/StableIds.java)分别计算范围、输入、分析配置、逻辑对象及修订标识。修订分开记录语义、证据位置和判定依据的变化。

受信宿主通过 `TaskCoordinator.startInput` 提交分析预检计划和会话登记，使用返回的工作区与任务号查询 `inputResult`。受理时固定范围基准，完成时复核代次。这个阶段不推进有效版本、不封存分析快照，也不产生交付包。正式入口仍先检查 Worker 隔离，当前仅在测试中使用虚构仓库。

在仓库根目录执行步骤 05 专项测试。

```sh
./mvnw -B -ntp -pl prism-analysis-core '-Dtest=CanonicalJsonTest,StableIdsTest,RevisionTest,WorkspaceRegistryTest,ObservedReadTest,SourceTextTest,FileFingerprintTest,GitStateTest,GitInputTest,E01InputTest,InputConsistencyTest,InputTaskTest,TaskCoordinatorTest,TaskControlTest' test
```

### Worker 隔离与仓库准入

**05-A 已通过 macOS 26.3.1 arm64 单用户本地验收，满足步骤 06 至 10 的隔离前置条件。** [本机实测](docs/project/技术设计/开发前设计/08-验收语料与标准答案.md#单用户本地复验)使用虚构项目和临时绑定的受限应用。当前 CLI 仅支持自检，常规自检分装不提供真实项目分析。

本地验收允许系统确认给定路径的存在性，也允许同一应用身份的测试探针在自有容器内互见合成标记。两项均单独记录。正式 Worker 不得主动探查其他路径、读取外部正文、列目录、写入项目数据或串用其他任务的输入。多用户、远程运行或引入可执行扩展前须重新评估。

- [分析准入检查](prism-analysis-core/src/main/java/io/foliumprism/execution/isolation/WorkerIsolation.java)适用于 `analyze` 及其内部扫描、分析重试、指定来源的 `doctor`、`workspace init` 及片段回源。先核对当次授权、在途额度、系统和 JDK 系列、协议、策略及宿主构建时绑定的应用摘要。再用受控输入完成受限启动、握手、往返与回收，成功后才创建文件访问器。分析隔离预检失败不探测目标，不降级为清单。
- [macOS 启动器](prism-analysis-core/src/main/java/io/foliumprism/execution/platform/macos/MacOsWorker.java)只选择与宿主分装的固定应用，在启动前和输入交付前分别核对包与运行进程。辅助程序清空环境、关闭多余句柄、核验沙盒、设置资源限制，使用包内运行时从 JNI 启动固定入口。普通 JVM 和实验策略不能替代这一过程。
- [输入交付](prism-analysis-core/src/main/java/io/foliumprism/workspace/access/InputFreeze.java)复核授权、物理根和固定字节后按模块分配只读槽位。[Core](prism-analysis-core/src/main/java/io/foliumprism/execution/protocol/WorkerProtocol.java) 和 [Worker](prism-analysis-worker/src/main/java/io/foliumprism/worker/protocol/WorkerMain.java) 通过 [PrismLink V1](#prismlink-内部协议) 在专有管道传输有界 JSONL。每块最多 96 KiB 原始字节，单文件可跨多帧。序号、身份、长度、摘要、封口、结果位置、尾帧和正常退出均须核验。
- [进程监督](prism-analysis-core/src/main/java/io/foliumprism/execution/WorkerProcess.java)在预检和模块处理之间共用一个进程名额，与扫描许可分开。使用两条短期平台线程处理协议和错误流。任务总时限包括预检和排队，预检与各模块共享日志上限。撤权、超时、崩溃或协议异常均停止交付。回收超时保留相关额度，重试须重新准入和固定输入。

当前策略 `macos-app-sandbox-v3` 不为 Worker 分配可写的任务临时区。JVM 堆、直接内存、元空间分别限制为 512、128、128 MiB。宿主在放行管道前取首个 RSS 样本，之后循环检查直至进程退出，每轮最多等待 20 ms。1 GiB 等值允许，首次观测超额或确认 JVM 内存耗尽时终止并返回 `RESOURCE_LIMIT`，监测失效返回 `UNSUPPORTED`。采样可能漏掉短时峰值。已有有效样本后内核若明确报告进程消失，宿主最多等 20 ms 确认退出，仍核对退出码及协议完整性。

常规 `clean verify` 包含宿主准入、进程回收、协议双方测试以及独立分装的[跨进程联验](prism-analysis-cli/src/test/java/io/foliumprism/cli/WorkerProtocolIT.java)。可分别运行下面的专项测试。

```sh
./mvnw -B -ntp -pl prism-analysis-core '-Dtest=Repository*Test,Inventory*Test,Worker*Test,MacCodeSignatureTest,MacOsWorkerTest,ExecutionResourcesTest' test
./mvnw -B -ntp -pl prism-analysis-worker '-Dtest=WorkerMainTest,WorkerIsolationTest' test
```

项目不要求 Apple Developer ID 正式代码签名。当前 [macOS 启动校验](prism-analysis-core/src/main/java/io/foliumprism/execution/platform/macos/MacCodeSignature.java)允许本地临时签名（ad hoc）。启动前校验整个应用包，交付前核对运行进程，均要求宿主预先固定的 CodeDirectory 摘要、`io.foliumprism.worker` 标识和唯一的布尔真 App Sandbox 授权。常规自检分装不含受信应用摘要，不能用于分析。原生对照只绑定本轮临时宿主副本，运行时不接受配置、环境变量或待验应用自行提供摘要。

[原生隔离对照](prism-analysis-worker/src/test/native/macos/verify.py)独立于 Maven 回归。macOS arm64 可先用 Command Line Tools 和 Python 3 仅检查普通进程能否访问虚构屏障及本机自建端点。此命令不启动受限应用。

```sh
python3 -B -m unittest discover -s prism-analysis-worker/src/test/native/macos -p test_verify.py
python3 -B prism-analysis-worker/src/test/native/macos/verify.py --controls-only
```

完整本机对照使用 macOS arm64 非特权账号，可选独立测试账号。先用 JDK 21 完成 `clean verify`。脚本只使用虚构输入，压力探针最多分配 1,152 MiB 测试内存。系统可能保留应用容器，脚本仅清理本轮材料。默认只使用自建 IPv4、IPv6 回环监听，普通与受限探针对照 TCP、UDP、模拟 DNS、代理及继承套接字。无需设置网络别名。退出码 `0` 表示所选对照通过，`1` 表示存在失败，`2` 表示没有失败但缺少必测证据。

```sh
python3 -B prism-analysis-worker/src/test/native/macos/verify.py
```

可选 `--with-aliases` 额外检查已绑定的本机测试地址 `192.0.2.51`、`198.51.100.51`、`2001:db8:1::51`、`2001:db8:2::51`。脚本不修改网络，不连接未能绑定的地址。步骤 32 对实际发行物补验隔离实网、系统 DNS、宿主转发和独立流量记录。

### PrismLink 内部协议

Core 在打开目标目录前用一字节受控输入预检。每个模块使用独立通道，沿用同一份[能力计划](prism-analysis-core/src/main/java/io/foliumprism/execution/capability/AnalysisPlan.java)。独立清单不启动 Worker，固定输入任务的能力集合为空，完整工程启用下表四项。调用方无需配置协议。

| 能力 | 直接依赖 | 对应输入和输出 |
| --- | --- | --- |
| `CONFIG` | 无 | YAML 和 Properties 的受限配置字段或拒绝原因 |
| `JAVA` | 无 | 同模块 Java 声明、调用、位置和诊断 |
| `SPRING_MVC` | `JAVA` | 控制器与服务端直接映射证据 |
| `OPEN_FEIGN` | `JAVA` | 客户端接口与直接请求映射证据 |

例如只请求 `OPEN_FEIGN` 时，Core 补齐 `JAVA`，不会另外提取配置或 MVC。两项框架能力同时启用时复用同一模块的语法树和绑定。服务身份判定和跨仓匹配仍由 Core 完成。

- 握手包含 `protocol="PrismLink"`、`version=1` 和按名称排序的能力与版本对。Worker 必须精确确认。未知、缺项、多项和版本不符均在发送源码前拒绝，不自动降级。
- FACT 和 PROBLEM 统一携带能力、代码、槽位、文件和载荷。[宿主接收器](prism-analysis-core/src/main/java/io/foliumprism/execution/protocol/FactDispatcher.java)复核每项证据，分别核对已启用框架的数量，保留零命中与解析拒绝的区别。
- 扩展时在 [Core](prism-analysis-core/src/main/java/io/foliumprism/execution/capability/CapabilityRegistry.java) 和 [Worker](prism-analysis-worker/src/main/java/io/foliumprism/worker/protocol/CapabilityRegistry.java) 同步登记能力、事实版本、依赖和输入范围，配套实现提取与校验。仅允许随发行物编入的实现。兼容扩展沿用协议版本，破坏握手或帧结构的变更须另行升级。
- 旧 `worker_protocol=1` 只保留显式兼容入口，固定为 `VERIFY_INPUT`、`CONFIG_V1`、`PROJECT_V1`、`MVC_V1` 和 `FEIGN_V1`。旧版 MVC 快捷注解仍限 GET、POST。正式环境须成对更新宿主和 Worker。

```sh
./mvnw -B -ntp -pl prism-analysis-core '-Dtest=CapabilityRegistryTest,AnalysisPlanTest,PrismLink*Test,WorkerProtocolTest,WorkerIsolationTest' test
./mvnw -B -ntp -pl prism-analysis-worker '-Dtest=CapabilityRegistryTest,WorkerMainTest,JavaModuleTest,*CapabilitiesTest' test
```

完整构建覆盖所有 16 种请求组合及新旧投影对照。macOS 受限验证另用[步骤 11 的整图摘要](prism-analysis-worker/src/test/native/macos/graphs-bf5fb80.json)检查 31 组共 33 张语义图，独立核对 E01 人工答案。

### 语义事实与不确定性

步骤 06 在 Core 内使用已固定的输入和人工提供的声明、映射及候选依据构建[只读语义图](prism-analysis-core/src/main/java/io/foliumprism/model/graph/SemanticGraph.java)。当前没有自动提取项目语义或查询整条调用链的 CLI 命令。

以 [E01 双仓样例](prism-analysis-core/src/test/java/io/foliumprism/corpus/E01SemanticTest.java)为例，同一行的两次 `client.find(id)` 共享方法声明，分别保留调用位置。从商品端点反查得到一个请求、一个客户端方法、两个调用点和一个调用者。未被调用的端点仍在目录内。

- [单值判定](prism-analysis-core/src/main/java/io/foliumprism/resolution/Decision.java)依次检查冲突、无可行目标、条件不足或选择不唯一、依据充分。对应状态为 `CONFLICT`、`UNRESOLVED`、`CANDIDATE`、`RESOLVED`。确认只适用于本次静态输入。排除理由可查，排除项不产生边。
- [推导依据](prism-analysis-core/src/main/java/io/foliumprism/model/Basis.java)记录规则版本、直接证据和使用过的修订维度。图会检查对象归属、引用闭合、文件指纹及依据环。方法可以递归，推导不能循环自证。
- [直接证据](prism-analysis-core/src/main/java/io/foliumprism/model/evidence/SourceEvidence.java)仅保留定位信息。回源须另行授权并核对同版文件，当前只允许返回符合披露规则的简单 Java 调用表达式。配置、人工绑定和无法安全判断的内容不提供片段。
- 建图在任务内串行执行，复用任务预算和取消检查。默认最多 30 万条记录，其中关系默认最多 10 万条，每个判定最多 1,000 个选项。超限拒绝建图。诊断仅限制展示条数，分类总数保留。

在仓库根目录运行步骤 06 专项测试。

```sh
./mvnw -B -ntp -pl prism-analysis-core '-Dtest=FactTest,InputFactTest,BasisTest,GraphTest,RecursiveCallTest,RelationTest,SymbolTest,EntityTest,OccurrenceTest,SourceEvidenceTest,SourceTextTest,SourceSnippetTest,DecisionTest,E01Semantic*Test,CanonicalJsonTest,StableIdsTest' test
```

### 工程边界与服务身份

步骤 07 由受信宿主调用 `TaskCoordinator.startProject`。沿用分析准入、会话登记和输入复核，在本次模块副本全部派发成功后，用 `projectResult` 取得内存中的 [ProjectIndex](prism-analysis-core/src/main/java/io/foliumprism/workspace/project/ProjectIndex.java)。读取该任务的工程图、输入清单或发现清单时，均复核原始请求和登记范围的授权。结果随回执释放，不推进生效版本。独立清单和 `startInput` 保留原有行为。

- 直接传入的每个根只识别 `app` 模块的 `main` 源集，默认源根为 `src/main/java`。外置描述可指定模块、生产源根和配置清单。生成源码目录需要单独授权。缺失生产源根时保留缺口，提示传入实际模块根或修改 `source_root`，不下探子工程。
- 工程任务按已归入模块的源码和配置统计成功数，扣除整文件解析失败的配置。缺少源根的仓库中发现的配置计入跳过。若没有任何文件归入模块，只保留发现清单，不交付工程图或输入清单。发现阶段的缺口保留 `DISCOVERY` 标识。
- `sources(moduleId)` 仅返回该模块已核验的生产 Java 文件。配置单独归属，测试目录、其他仓库、宿主类路径不补充可见声明。当前不解析 Maven 多模块依赖。
- 服务身份由仓库和模块键确定。人工绑定优先，保留被覆盖的配置证据。选中的人工名称须符合语义模型的名称约束，保留大小写。非法名称在登记前返回 YAML 字段及行列，不回显名称。没有可靠名称时保留服务和 `UNKNOWN_SERVICE` 诊断，不从目录名推定。
- `services(environment, name)` 在本次范围内按环境和名称精确查找，按稳定标识返回全部候选。超出候选预算时拒绝建图，不截断候选或自动选定远程目标。
- 配置只消费已核验的 `spring.application.name` 投影。显式空列表表示无需检查配置文件。预算耗尽导致的未检查项阻止自动推定服务名，不据此报告文件缺失。投影不可用时保留缺口。当前没有新增 CLI 命令。

在仓库根目录运行步骤 07 专项测试。

```sh
./mvnw -B -ntp -pl prism-analysis-core '-Dtest=ProjectInputTest,ProjectBoundaryTest,ServiceIdentityTest,E01ProjectTest,E01InputTest,E01Semantic*Test,GitInputTest,FileFingerprintTest,InputTaskTest,RepositoryAdmissionTest,InventoryAdmissionTest,WorkspaceYamlTest,WorkspaceDiscoveryTest,DiscoveryInventoryTest,GraphTest' test
```

### 受限配置提取

步骤 08 在 `startProject` 中按仓库、模块和选定环境提取 `spring.application.name`。每个模块的 [Worker](prism-analysis-worker/src/main/java/io/foliumprism/worker/config/ConfigProjection.java) 只读取本次固定的只读副本。[宿主](prism-analysis-core/src/main/java/io/foliumprism/execution/protocol/ConfigReceipt.java) 核对声明、原文区间、允许公开的值和返回的槽位。所有模块正常结束后才生成最终输入标识和工程图。

- 支持 UTF-8 properties 的直接键，以及单文档 YAML 的直接键、层次键和单行行内映射。区间从声明键开始，以原文 UTF-16 码元计，保留 BOM、CRLF 和补充字符的偏移。
- properties 键支持点转义，服务名值只接受直接写法。无关值的合法转义不参与取名，续行和非法 Unicode 转义仍拒绝。普通 `spring.config.*` 键可与服务名共存，导入、加载位置和条件激活等配置仍按覆盖处理。
- 每文件最多 256 KiB、16 层、2,048 个键，单个标量最多 8 KiB。拒绝锚点、别名、标签、合并键和多文档覆盖。遇到 profile、外部加载或受限语法时保留原因，不读取宿主环境、系统属性或远程配置。
- 只有可公开的直接名称能参与自动推定。文件内重复声明保留冲突位置，同级文件异值保留各自依据。占位符、默认值和动态表达式不求值，敏感值和地址字面量不公开。人工绑定优先，撤销后按本次配置重算。
- 字段未解不影响文件采集成功数。整份配置无法解析时记录 `PARSE` 缺口，有其他可用输入则交付 `PARTIAL`，否则只保留发现清单和任务回执。诊断展示上限不影响失败总数或配置拒绝帧的接收。协议、授权和进程安全检查失败时停止交付。独立清单和 `startInput` 均不提取配置。

在仓库根目录运行配置与宿主专项测试，再按[隔离复验说明](#worker-隔离与仓库准入)验证实际分装和受限进程。

```sh
./mvnw -B -ntp -pl prism-analysis-worker '-Dtest=*Config*Test,WorkerMainTest' test
./mvnw -B -ntp -pl prism-analysis-core '-Dtest=ConfigReceiptTest,WorkerProtocolTest,WorkerIsolationTest,RepositoryAdmissionTest,FileFingerprintTest,ServiceIdentityTest,ProjectBoundaryTest,E01ProjectTest' test
```

### 模块内 Java 调用

步骤 09 通过 `startProject` 处理已授权、冻结的源码。[语言进程](prism-analysis-worker/src/main/java/io/foliumprism/worker/java/JavaModule.java)使用 Eclipse JDT 的 ECJ 前端，在内存中联合解析同一模块的 Java 21 文件。类型环境只含本次可见源码与包内 JRT，不加载宿主类路径、其他仓库、构建脚本或注解处理器，不生成字节码。

- 提取类型、字段、方法、显式构造器和形参，利用包、导入、可访问性和擦除签名区分声明。已知接收者和实参按编译期绑定核验重载，接口调用指向静态声明。缺失依赖、歧义、未解实参和回调保留候选或原因，不能据此断言运行时分派。
- [宿主](prism-analysis-core/src/main/java/io/foliumprism/execution/protocol/JavaReceipt.java)按原始 UTF-16 区间核验声明名、调用表达式、调用方和同模块目标。图中同一行的重复调用分别建点，按 `CONTAINS` 查调用方，按 `JAVA_CALL` 正反查目标、判定和两端证据。插入空行不改变结构身份，删除调用后全量重建不再保留旧边。
- 整文件语法失败与配置失败合并计入 `PARSE`。局部缺失依赖不抹除可核验的独立声明。当前覆盖可识别的方法体调用，局部类、匿名类、依赖转义才能识别的语法结构等保留缺口。继承替换和补充生成签名仅做受控验证，不推断 Lombok 成员或远程调用。

在仓库根目录运行专项测试。完整 `clean verify` 包含独立分装的混合槽位联验，macOS 受限应用另按[隔离复验说明](#worker-隔离与仓库准入)运行，使用虚构的 E01 双仓输入。

```sh
./mvnw -B -ntp -pl prism-analysis-worker '-Dtest=Java*Test,WorkerMainTest' test
./mvnw -B -ntp -pl prism-analysis-core '-Dtest=Java*Test,WorkerProtocolTest,WorkerIsolationTest,RepositoryAdmissionTest,E01ProjectTest' test
```

### Spring MVC 端点目录

步骤 10 在 `startProject` 完成后，通过 [ProjectIndex](prism-analysis-core/src/main/java/io/foliumprism/workspace/project/ProjectIndex.java) 的 `endpoints()` 读取[当前版本的端点目录](prism-analysis-core/src/main/java/io/foliumprism/workspace/project/EndpointCatalog.java)。`list(serviceId)` 包括无调用、重复和未确定的端点。比如按服务稳定标识、`HttpMethods.of("GET")` 和 `List.of("products", "{}")` 调用 `find`，可找到 `GET /products/{sku}`，还可附加已知条件。查询按声明的完整方法集合和路径段精确比较。用 `HANDLED_BY` 双向查询处理方法，`sources` 回查声明、注解、导入和常量证据。

- [语言进程](prism-analysis-worker/src/main/java/io/foliumprism/worker/java/MvcAnnotations.java)仅识别以全限定名或唯一显式导入直接声明的 `Controller`、`RestController`、`RequestMapping`、`GetMapping`、`PostMapping`、`PutMapping`、`DeleteMapping` 和 `PatchMapping`。这是语法及导入证据，不代表框架类型已绑定或应用运行时已注册。组件名不作为路径。暂不展开继承、自定义组合注解或请求响应模型。
- [宿主](prism-analysis-core/src/main/java/io/foliumprism/execution/protocol/MvcReceipt.java)按原文核验注解和属性位置。支持字面量、可追溯的同文件字符串常量和拼接。类前缀与方法路径按声明顺序组合，仅归一完整单段变量名。保留大小写、内部重复斜杠、尾斜杠和百分号编码。
- 区分明确方法集合、未限定和未知。保留参数、请求头、消费及生成媒体条件。敏感值不公开，动态表达式和不支持的路径保留未知原因。同服务不同方法声明的已知映射完全重复时保留各项并标记冲突。

专项复验使用虚构输入。完整构建另含跨进程协议联验，受限应用沿用[隔离复验说明](#worker-隔离与仓库准入)。

```sh
./mvnw -B -ntp -pl prism-analysis-worker '-Dtest=Mvc*Test,Java*Test,WorkerMainTest' test
./mvnw -B -ntp -pl prism-analysis-core '-Dtest=Mvc*Test,EntityTest,EndpointCatalogTest,JavaFactsTest,WorkerProtocolTest,JavaReceiptTest' test
```

### OpenFeign 跨仓匹配

步骤 11 通过 `TaskCoordinator.startProject` 建立当前授权范围的内存图。选中多个仓库时，Java 名称解析仍限于各自模块。[客户端提取](prism-analysis-core/src/main/java/io/foliumprism/workspace/project/FeignSemantics.java)识别直接标注 `@FeignClient` 的接口及其直接声明的抽象映射方法。没有调用点也保留请求契约。

- 识别 `name`、`value`、`contextId`、`path` 和 `url`。上下文标识不参与服务选择。固定直连和未解地址都停止本地匹配。结果不保留地址原文或占位符默认值。
- 两端支持五种快捷注解和 `RequestMapping` 显式的 GET、HEAD、POST、PUT、PATCH、DELETE、OPTIONS、TRACE。按默认 Spring MVC 契约，Feign 省略方法时采用 GET，MVC 未限定方法时保留 ANY。未解枚举和当前无法确定版本支持的 QUERY 保留未知。多路径和多方法请求保留声明及不确定性。
- [服务及端点判定](prism-analysis-core/src/main/java/io/foliumprism/workspace/project/FeignResolver.java)先在同一环境按人工绑定或应用名定位服务，再比较完整模板、方法、参数、请求头及媒体条件。缺少决定性条件时即使只有一个可见目标也保留候选。重复映射保留冲突，排除项仅在判定中可查。
- 使用 `projectResult` 的 `graph()`，从调用点按 `JAVA_CALL → DECLARES_REQUEST → HTTP_MATCH → HANDLED_BY` 查到处理方法。请求的 `TARGET_SERVICE` 指向目标服务。用 `incoming` 反查，继续沿 `CONTAINS` 回到调用者。用 `decisions` 读取状态、选项及原因，用 `sources` 查证据。重建时按本次输入重新匹配，既有图保持不变。

这些关系只反映静态源码。暂不展开继承接口、定制 Contract、网关转发、重试或降级。正则、复杂通配及动态表达式保留未知，不访问注册中心或发起请求。

```sh
./mvnw -B -ntp -pl prism-analysis-worker '-Dtest=Feign*Test,Mvc*Test,Java*Test,WorkerMainTest' test
./mvnw -B -ntp -pl prism-analysis-core '-Dtest=Feign*Test,HttpMatcherTest,EndpointCatalogTest,Mvc*Test,WorkerProtocolTest' test
```

运行完整构建后按[隔离复验说明](#worker-隔离与仓库准入)运行本机对照。[验收脚本](prism-analysis-worker/src/test/native/macos/verify.py)在宿主进程外读取冻结答案，核对 E01 的 28 个 F 用例及基准证据。八种方法共用同一路径的附加用例单独验证。

### 固定版本检索与追踪

步骤 12 在 Core 提供[只读查询会话](prism-analysis-core/src/main/java/io/foliumprism/application/query/QuerySession.java)。受信宿主创建 `TaskCoordinator` 时传入共享执行资源和该 Worker 平台类型库的 SHA-256 摘要。工程任务完成后，以 `openQuery(runId, access)` 固定本次分析。原有构造方式仍可分析，缺少受信平台摘要时打开查询返回 `UNSUPPORTED`。独立的已核验内存图可用 `QueryWorkspace.open`，没有回源能力。

| 操作 | 读取与判断 |
| --- | --- |
| `open` | 查看工作区、范围、输入、规则配置、快照、覆盖缺口、缺失依赖和支持的检索类型。当前或历史视图都不保证磁盘文件未变 |
| `query` | 按记录 ID 定位，或对类型、服务名、保存的接口模板、限定签名取交集。大小写精确匹配。通过来源和方法集区分同名服务及同路径接口 |
| `trace` | 按方向、关系种类、状态和深度逐层展开。保留原始边方向、调用位置、路径、回指、排除依据和未解断点。深度默认 6，最大 12 |
| `evidence` | 默认返回证据摘要。位置和原文分别授权。只有本机再次通过授权、隔离、文件身份及内容校验时才返回可安全展示的 Java 调用片段，最多 4 KiB 或 20 行 |

例如查找 `products` 服务的 `HTTP_ENDPOINT` 和模板 `/products/{sku}`，先用 `methods` 区分 GET 和 POST，再按 GET 端点 ID 反查。两次调用同一方法会保留两处位置。可通过 `source_evidence_ids` 调取证据。多候选仍要核对原判定及各项原因，不能凭一页只有一条记录认定唯一。

默认每页 100 项，最多 500 项、1,000 个节点、2,000 条边和 2 MiB 响应。继续查询时传入原条件、预算及一次性游标，累计最多访问 20,000 条边、执行 10 秒。每工作区最多 128 个游标，每个进度最多 1 MiB，15 分钟过期。查看 `page.has_more` 和 `page.reason` 区分可续页与不可续截断。完整范围无命中返回 `NO_MATCH`，指定记录缺失返回 `NOT_FOUND`，范围不全或请求的片段不可交付时保留可见内容并返回 `PARTIAL`。无法安全交付时由 `QueryException` 提供稳定状态。

关闭会话会释放自己的续查进度。换版后旧游标失效，原回执仍保留且授权有效时可从旧版重新查询。局部分析不替换最近完整分析。当前仅支持宿主进程内的查询，尚未提供持久历史、交换包读写或面向用户的 CLI 和 SDK 查询入口。

```sh
./mvnw -B -ntp -pl prism-analysis-core '-Dtest=*Query*Test,*TraceTest,TraceBreakTest,GraphSearchTest,VisibleDetailsTest,PageProgressTest,CursorStoreTest,*Evidence*Test,RepositoryAdmissionTest' test
```

完整构建后按[隔离复验说明](#worker-隔离与仓库准入)运行本机对照。[查询联验](prism-analysis-worker/src/test/native/macos/QueryTrial.java)使用独立临时语料，覆盖反查、删除调用、缩小页长、取得片段和源码变更后拒绝交付原文。

### 资源预算与输出命名

步骤 12-A 在 Core 中提供宿主配置、清单评估和按任务计量。当前公开 CLI 仍只提供自检。

- [ConfigurationManager](prism-analysis-core/src/main/java/io/foliumprism/configuration/ConfigurationManager.java) 支持逐项列出、读取、设置、删除和校验。优先级从高到低为本次参数、工作区会话、全局配置、内置策略。本次参数不写盘。全局层只访问已授权主目录中的 `~/.foliumprism/config.yaml`，当前支持 macOS 本机 APFS。工作区覆盖仅保存在同一宿主会话中。
- [BudgetPlanner](prism-analysis-core/src/main/java/io/foliumprism/application/budget/BudgetPlanner.java) 先检查宿主授权和可用资源。独立评估可对获准的扫描清单调用 `ProjectScale.measure` 和 `estimate`，无需读取源码正文。分析时用 `discovery()` 创建请求，将同一规划器传给 `startProject`，由任务根据自己的清单固定后续额度。需要重试时传入可重新采样的 `Probe`。原任务保留原评估，重试沿用原配置并复核资源。
- `auto` 默认按完整清单的仓库数、枚举数、文件数和净输入量各留 25% 余量，受宿主授权约束。`conservative` 对未指定的规模项使用默认值的一半，`custom` 沿用固定默认值。显式超额拒绝。扩大默认值需要受信宿主授权。单文件、单模块、候选、隔离和查询仍独立限额。
- `budgetResult` 提供本次评估，`usage` 和 `SemanticGraph.usage` 分别提供宿主预留与图记录计量。[BudgetCalibration](prism-analysis-core/src/main/java/io/foliumprism/application/budget/BudgetCalibration.java) 使用同类完整样本估算记录、关系、预留和耗时。缺少样本、规模差异过大或清单有缺口时返回空。预留字节与进程实际内存分开统计。
- 默认 `readable` 预留形如 `~/.foliumprism/outputs/orders_9j2abdrls0/2027-01-02_03-04-05_tjbwk8bt33/` 的目录。两层分别从完整 UUIDv4 的小写 Base36 编码取末 10 位。确认不同身份发生短码冲突后，逐级扩展到 12、16、20、25 位。未知归属拒绝。可选择 `uuid` 两级完整标识或显式目的地。当前仅预检和会话内预留，PrismExchange 交换协议的 PrismPack 目录包写出留给步骤 13。

步骤 12-A 通过了 981 项 Maven 测试、两轮受限进程对照和两项独立规模试验。两轮各有 33 张语义图与历史摘要一致。在 22 份同类留出样本上，自动预算的记录数、关系数、累计预留字节和耗时平均绝对百分比误差分别为 2.46%、10.54%、3.18% 和 3.44%。单例关系数误差最高达 33.33%，预测仅供规划参考。

以下试验分别验证大于默认窗口的输入冻结和语义图装配。输入采用空白文件，图采用合成事实，不能据此推断实际项目的解析容量。

```sh
./mvnw -B -ntp -pl prism-analysis-core -Dtest=InputScaleTrial test
./mvnw -B -ntp -pl prism-analysis-core -Dtest=GraphScaleTrial -DargLine=-Xmx512m test
```

### Core 包结构

以 [`io.foliumprism`](prism-analysis-core/src/main/java/io/foliumprism) 为根包，按功能域组织代码。异常和枚举分别放在所属功能域的 `exception` 和 `enums` 子包。

| 包 | 职责 | 主要类型 |
| --- | --- | --- |
| `api` | Java 自检入口 | `EngineProbe` |
| `api.task`、`api.task.enums` | 请求、回执、预算、诊断及状态约束 | `AnalysisRequest`、`TaskReceipt`、`TaskBudget`、`Diagnostic`、`TaskState` |
| `api.query`、`api.query.enums`、`api.query.exception` | 只读请求、响应、预算和状态 | `SearchQuery`、`TraceQuery`、`QueryLimits`、`QueryResponse`、`QueryStatus`、`QueryException` |
| `application.budget` | 资源探测、清单评估和经验校准 | `HostCapacity`、`BudgetPlanner`、`BudgetPlan`、`BudgetCalibration` |
| `configuration` | 宿主配置与分层覆盖 | `ConfigurationManager`、`Settings`、`SettingsYaml` |
| `application.query` | 固定版本、核验权限、计量、分页和交付 | `QueryWorkspace`、`QuerySnapshot`、`QueryAccess`、`QuerySession` |
| `query`、`query.search`、`query.trace`、`query.evidence` | 逐项检索、双向遍历及证据披露 | `ResultStream`、`GraphSearch`、`GraphTrace`、`EvidenceReader` |
| `application.task` | 登记、调度、计量、取消、校验与生效决定 | `TaskCoordinator`、`TaskRun`、`TaskSource` |
| `application.task.enums`、`application.task.exception` | 输入类型和受控拒绝原因 | `InputKind`、`TaskException` |
| `execution` | 宿主共享额度、任务线程、定时器、进程监督和自检 | `ExecutionResources`、`WorkerProcess`、`ProbeProcess` |
| `execution.isolation` | 运行环境兼容性、逐次预检及会话 | `WorkerRuntime`、`WorkerIsolation` |
| `execution.platform.macos` | 签名校验、固定程序启动、进程内存监测 | `MacOsWorker`、`MacCodeSignature`、`SecurityNative` |
| `execution.capability` | 内置能力契约、依赖解析与执行范围 | `AnalysisPlan`、`CapabilityRegistry` |
| `execution.protocol` | PrismLink 协商、分块交付与事实核验 | `WorkerProtocol`、`PrismLink`、`FactDispatcher` |
| `execution.exception` | 受控进程错误 | `WorkerException` |
| `execution.policy` | 受信宿主的并发与关闭策略 | `ExecutionPolicy` |
| `execution.enums` | Worker 输入类别 | `WorkerInput` |
| `identity` | 规范 JSON、逻辑身份、范围、配置与修订摘要 | `CanonicalJson`、`StableIds` |
| `model`、`model.enums` | 记录身份、三维修订、固定输入和依据 | `ModelVersion`、`Fact`、`SemanticRecord`、`Basis` |
| `model.symbol`、`model.entity` | 语言声明、调用点、框架实体和条件 | `Symbol`、`Occurrence`、`Entity`、`HttpMethods`、`Condition` |
| `model.evidence`、`model.diagnostic` | 版本化来源、片段披露及语义诊断 | `EvidenceSource`、`SourceEvidence`、`SourceSnippet`、`ModelDiagnostic` |
| `model.relation`、`model.graph` | 关系投影、同版校验、双向索引和证据反查 | `Relation`、`SemanticGraph`、`GraphValidator` |
| `resolution`、`resolution.enums` | 单值判定、候选合并和排除依据 | `Decision`、`Option`、`State`、`Verdict` |
| `workspace.configuration` | 路径和外置描述的归一化、仓库选择 | `WorkspaceRequest`、`WorkspaceDescription`、`Repository`、`WorkspaceYaml` |
| `workspace.access` | 授权和输出预检、只读发现、会话登记及输入复核 | `DiscoveryPlan`、`InventoryAdmission`、`GuardedFileAccess`、`WorkspaceDiscovery`、`OutputPlan`、`WorkspaceAccess`、`SecureFileAccess`、`WorkspaceRegistry`、`InputPlan`、`InputFreeze`、`ProjectInput` |
| `workspace.project` | 工程归属、可见源码、服务身份、MVC 目录与 Feign 跨仓判定 | `ProjectIndex`、`ServiceIdentity`、`EndpointCatalog`、`FeignResolver` |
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

[05-A 正式 Worker 安全隔离与真实项目访问准入](#worker-隔离与仓库准入)位于步骤 05 与 06 之间。只有对应平台组合通过隔离验收、取得当次项目授权并通过运行时检查，宿主才可读取指定仓库内容进行分析。[独立清单](#工作区文件发现)另按宿主条件验收。Worker 只接收本次任务的模块只读副本。

本项目采用 [Apache License 2.0](LICENSE)。
