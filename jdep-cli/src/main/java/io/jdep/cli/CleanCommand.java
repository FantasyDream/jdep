package io.jdep.cli;

import io.jdep.JdepService;
import io.jdep.model.CleanResult;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.nio.file.Path;

@Command(name = "clean", mixinStandardHelpOptions = true, description = "清理项目 .dependency 链接或中央缓存")
public class CleanCommand extends BaseCommand {
    @Option(names = "--project", description = "项目目录，默认当前目录")
    Path project;

    @Option(names = "--module", description = "只清理指定模块")
    String module;

    @Option(names = "--gc", description = "回收无项目引用的视图、过期仓库缓存、日志、孤立项目记录、临时文件与空闲锁")
    boolean gc;

    @Option(names = "--all", description = "清空全部中央缓存并清理当前项目链接")
    boolean all;

    @Override
    public Integer call() {
        CleanResult result = JdepService.create().clean(project(project), module, gc, all);
        for (CleanResult.ModuleClean item : result.modules()) {
            System.out.println(item.removed() ? "已删除 " + item.link() : "无需清理 " + item.module());
        }
        if (result.gc() != null) {
            CleanResult.GcStats stats = result.gc();
            System.out.printf("缓存回收完成: 视图 %d、仓库缓存 %d、项目记录 %d、日志 %d、临时项 %d、空闲锁 %d%n",
                    stats.removedViews(), stats.removedRepoEntries(), stats.removedProjects(),
                    stats.removedLogs(), stats.removedTmp(), stats.removedLocks());
        }
        if (result.cacheCleared()) {
            System.out.println("已清空中央缓存");
        }
        return 0;
    }
}
