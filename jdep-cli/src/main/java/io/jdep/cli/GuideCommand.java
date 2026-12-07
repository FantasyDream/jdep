package io.jdep.cli;

import io.jdep.JdepService;
import io.jdep.guide.AgentGuideTemplate;
import io.jdep.linker.IgnoreChecker;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.nio.file.Path;

@Command(name = "guide", mixinStandardHelpOptions = true, description = "输出与 Agent 无关的依赖源码目录约定")
public class GuideCommand extends BaseCommand {
    @Option(names = "--project", description = "项目目录，默认当前目录")
    Path project;

    @Override
    public Integer call() {
        System.out.print(AgentGuideTemplate.TEXT);
        IgnoreChecker.IgnoreStatus status = JdepService.create().checkIgnore(project(project));
        printIgnoreStatus(System.err, status);
        return 0;
    }
}
