package io.jdep.cli;

import io.jdep.JdepService;
import io.jdep.model.StatusResult;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.nio.file.Path;

@Command(name = "status", mixinStandardHelpOptions = true, description = "查看依赖源码链接状态")
public class StatusCommand extends BaseCommand {
    @Option(names = "--project", description = "项目目录，默认当前目录")
    Path project;

    @Option(names = "--module", description = "只查看指定模块")
    String module;

    @Override
    public Integer call() {
        StatusResult status = JdepService.create().status(project(project), module);
        for (StatusResult.ModuleStatus item : status.modules()) {
            System.out.println("项目: " + item.module());
            System.out.println("构建工具: " + status.buildSystem());
            System.out.println("目录: " + item.moduleDir());
            System.out.println("链接: " + item.linkState().text());
            if (item.syncState() != null) {
                System.out.println("同步状态: " + item.syncState()
                        + (item.lastTrigger() == null ? "" : "（触发: " + item.lastTrigger() + "）"));
            }
            if (item.lastError() != null) {
                System.out.println("最近错误: " + item.lastError());
            }
            if (item.manifest() != null) {
                System.out.println("依赖: " + item.manifest().artifacts().size());
                System.out.println("原始源码: " + item.original());
                System.out.println("反编译源码: " + item.decompiled());
                System.out.println("混合源码: " + item.mixed());
                System.out.println("不可用: " + item.unavailable());
                System.out.println("Reactor 跳过: " + item.reactor());
                System.out.println("Classpath 视图: " + item.manifest().classpathHash());
                System.out.println("状态: " + item.manifest().status());
            }
            System.out.println();
        }
        printIgnoreStatus(System.out, status.ignoreStatus());
        return status.healthy() ? 0 : 2;
    }
}
