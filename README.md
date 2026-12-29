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

- `prism-analysis-core` 提供 Java 自检入口，启动独立 JVM 并校验结果。
- `prism-analysis-worker` 用 JDT 解析内置样例，只接受固定的自检请求。
- `prism-analysis-cli` 通过 picocli 调用 Core，组装 `target/probe/lib/` 和 `target/probe/worker/lib/` 两组原始 JAR。自检时请保留两者的相对位置，只运行自己构建的受信产物。

`verify` 会核对两个目录的文件及其内容，并从独立进程执行命令行和 Java 调用测试。使用 `--help` 查看参数。自检只验证工程连通性与样例行为，尚未实现对真实仓库的安全隔离和语义分析。

本项目采用 [Apache License 2.0](LICENSE)。
