package io.jdep.cli;

import io.jdep.BuildInfo;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.ScopeType;
import picocli.CommandLine.Spec;

@Command(
        name = "jdep",
        mixinStandardHelpOptions = true,
        versionProvider = BuildInfo.class,
        description = "准备 Java 依赖源码的文件系统视图",
        subcommands = {
                SyncCommand.class,
                StatusCommand.class,
                CleanCommand.class,
                GuideCommand.class,
                SetupCommand.class,
                DoctorCommand.class,
                TeardownCommand.class
        }
)
public class JdepCommand implements java.util.concurrent.Callable<Integer> {
    @Option(names = {"-v", "--verbose"}, scope = ScopeType.INHERIT, description = "输出详细日志")
    boolean verbose;

    @Spec
    CommandSpec spec;

    @Override
    public Integer call() {
        spec.commandLine().usage(System.out);
        return 0;
    }
}
