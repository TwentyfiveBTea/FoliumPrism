import io.foliumprism.api.EngineProbe;
import io.foliumprism.execution.ProbeProcess;

import java.io.IOException;
import java.nio.file.Path;

/**
 * 由独立 JDK 进程从源文件启动，只提供 SDK 运行依赖。
 */
class ProbeConsumer {

    public static void main(String[] args) throws Exception {
        for (String resource : new String[]{"picocli/CommandLine.class", "io/foliumprism/cli/PrismCli.class",
                "io/foliumprism/worker/WorkerProbe.class", "org/eclipse/jdt/core/dom/ASTParser.class",
                "org/junit/jupiter/api/Test.class", "META-INF/services/org.slf4j.spi.SLF4JServiceProvider"}) {
            if (ClassLoader.getSystemResource(resource) != null) {
                throw new IllegalStateException("SDK 类路径混入额外依赖");
            }
        }
        if (args.length == 1) {
            try {
                ProbeProcess.verify(Path.of(args[0]));
                throw new AssertionError("不允许替换工作进程类路径");
            } catch (IOException failure) {
                if (!"仅允许随包工作进程".equals(failure.getMessage())) {
                    throw failure;
                }
            }
            return;
        }
        System.out.println(EngineProbe.verify());
    }
}
