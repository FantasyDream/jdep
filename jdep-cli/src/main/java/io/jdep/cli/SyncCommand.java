package io.jdep.cli;

import io.jdep.JdepService;
import io.jdep.model.ClasspathType;
import io.jdep.model.ModuleSyncResult;
import io.jdep.model.ProjectContext;
import io.jdep.model.SyncResult;
import io.jdep.resolver.maven.MavenInvocation;
import io.jdep.setup.AsyncSyncCoordinator;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Stack;

@Command(name = "sync", mixinStandardHelpOptions = true, description = "同步依赖源码并链接 .dependency")
public class SyncCommand extends BaseCommand {
    @Option(names = "--project", description = "项目目录，默认当前目录")
    Path project;

    @Option(names = "--offline", description = "不访问远程仓库")
    boolean offline;

    @Option(names = "--force", description = "重新构建 Classpath 视图")
    boolean force;

    @Option(names = "--profile", split = ",", description = "Maven Profile，逗号分隔")
    List<String> profiles = new ArrayList<>();

    @Option(names = "--scope", defaultValue = "compile", description = "依赖范围，可选: ${COMPLETION-CANDIDATES}（默认 compile）")
    ClasspathType scope;

    @Option(names = "--module", description = "只同步指定模块")
    String module;

    @Option(names = {"--mvn", "-mvn"}, paramLabel = "ARG", parameterConsumer = MavenArgConsumer.class,
            description = "传给 Maven 的参数（可重复，支持引号传多参，如 -mvn \"-Ptest1 -Dkey=val -U\"）")
    List<String> mavenArgs = new ArrayList<>();

    @Option(names = "--from-resolved", description = "从 Maven 扩展生成的依赖快照直接同步")
    Path fromResolved;

    @Option(names = "--if-changed", description = "仅在 POM 或链接变更时执行同步")
    boolean ifChanged;

    @Option(names = "--auto", description = "自动触发模式（非交互、静默容错）")
    boolean auto;

    @Option(names = "--strict-maven", description = "跳过本地快速 POM 解析，强制调用 mvn")
    boolean strictMaven;

    @Override
    public Integer call() {
        if (fromResolved != null) {
            return AsyncSyncCoordinator.runFromResolved(fromResolved, auto, force);
        }
        if (ifChanged) {
            return AsyncSyncCoordinator.runIfChanged(
                    project(project), module, scope, profiles, offline, force, mavenArgs, strictMaven, auto);
        }
        ProjectContext raw = new ProjectContext(
                project(project), scope, profiles, offline, force, module, mavenArgs, strictMaven, auto);
        ProjectContext context = new ProjectContext(
                raw.projectDir(),
                raw.scope(),
                raw.profiles(),
                MavenInvocation.effectiveOffline(raw),
                raw.force(),
                raw.module(),
                raw.mavenArgs(),
                raw.strictMaven(),
                raw.autoMode()
        );
        SyncResult result = JdepService.create().sync(context);
        for (ModuleSyncResult item : result.modules()) {
            printModule(item);
        }
        if (result.partial()) {
            System.out.printf("同步结束，存在不可用或未完整的源码，状态为 PARTIAL（%.1f 秒）%n", result.elapsedSeconds());
        } else {
            System.out.printf("同步完成（%.1f 秒）%n", result.elapsedSeconds());
        }
        printIgnoreStatus(System.out, result.ignoreStatus());
        System.out.println("接入说明: jdep guide");
        return result.partial() ? 2 : 0;
    }

    private static void printModule(ModuleSyncResult result) {
        System.out.println("模块: " + result.module());
        System.out.println("  依赖: " + (result.original() + result.decompiled() + result.mixed() + result.unavailable() + result.reactor()));
        System.out.println("  原始源码: " + result.original());
        System.out.println("  反编译源码: " + result.decompiled());
        System.out.println("  混合源码: " + result.mixed());
        System.out.println("  不可用: " + result.unavailable());
        System.out.println("  Reactor 跳过: " + result.reactor());
        System.out.println("  视图: " + result.view().classpathHash());
        System.out.println("  链接: " + result.link() + " -> " + result.view().path());
        System.out.println("  状态: " + result.view().manifest().status());
        if (!result.failures().isEmpty()) {
            System.out.println("  失败:");
            for (String failure : result.failures()) {
                System.out.println("    " + failure);
            }
        }
    }

    public static final class MavenArgConsumer implements CommandLine.IParameterConsumer {
        @Override
        @SuppressWarnings("unchecked")
        public void consumeParameters(Stack<String> args, CommandLine.Model.ArgSpec argSpec, CommandLine.Model.CommandSpec commandSpec) {
            if (args.isEmpty()) {
                throw new CommandLine.ParameterException(commandSpec.commandLine(), "选项 -mvn 需要一个参数值，例如 -mvn \"-Pprofile -U\"");
            }
            List<String> current = argSpec.getValue();
            if (current == null) {
                current = new ArrayList<>();
                argSpec.setValue(current);
            }
            current.addAll(MavenInvocation.splitShellArgs(args.pop()));
        }
    }
}
