package io.foliumprism.cli;

import io.foliumprism.api.EngineProbe;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Spec;
import picocli.CommandLine.Model.CommandSpec;

import java.io.IOException;
import java.io.PrintWriter;
import java.util.concurrent.Callable;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 仅提供初始化自检与帮助，不接受工作区、源码及外部进程路径。
 */
@Command(name = "prism-analysis", description = "FoliumPrism 工程自检")
public final class PrismCli implements Callable<Integer> {

    @Option(names = {"-h", "--help"}, usageHelp = true, description = "显示帮助")
    private boolean help;

    @Option(names = "--self-test", required = true, description = "通过独立工作进程解析内置 Java 样例")
    private boolean selfTest;

    @Spec
    private CommandSpec spec;

    /**
     * 成功返回 0，自检失败返回 1，参数有误返回 2。
     */
    public static void main(String[] args) {
        System.exit(execute(new PrintWriter(System.out, true, UTF_8),
                new PrintWriter(System.err, true, UTF_8), args));
    }

    static int execute(PrintWriter out, PrintWriter err, String... args) {
        return new CommandLine(new PrismCli()).setOut(out).setErr(err)
                .setExpandAtFiles(false)
                .setParameterExceptionHandler((exception, arguments) -> {
                    err.println("参数无效，请使用 --help 查看用法");
                    return CommandLine.ExitCode.USAGE;
                })
                .execute(args);
    }

    @Override
    public Integer call() {
        if (!selfTest) {
            return CommandLine.ExitCode.USAGE;
        }
        try {
            PrintWriter out = spec.commandLine().getOut();
            out.println(EngineProbe.verify());
            return out.checkError() ? CommandLine.ExitCode.SOFTWARE : CommandLine.ExitCode.OK;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            spec.commandLine().getErr().println("自检中断");
        } catch (IOException e) {
            spec.commandLine().getErr().println("自检失败，请检查构建目录与工作进程");
        }
        return CommandLine.ExitCode.SOFTWARE;
    }
}
