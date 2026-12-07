package io.jdep.cli;

import io.jdep.linker.IgnoreChecker;

import java.io.PrintStream;
import java.nio.file.Path;
import java.util.concurrent.Callable;

public abstract class BaseCommand implements Callable<Integer> {
    protected Path project(Path project) {
        return project == null ? Path.of("").toAbsolutePath() : project.toAbsolutePath();
    }

    protected static void printIgnoreStatus(PrintStream out, IgnoreChecker.IgnoreStatus status) {
        if (status.ignored()) {
            String where;
            if (status.global()) {
                where = "全局 " + status.matchedFile();
            } else if (status.exclude()) {
                where = ".git/info/exclude";
            } else {
                where = status.gitRoot().relativize(status.matchedFile()).toString().replace('\\', '/');
            }
            out.println("搜索隔离: 已配置 (" + where + ")");
            return;
        }
        if (status.gitRoot() == null) {
            out.println("搜索隔离: 未检测到 Git 仓库。若 Agent 会扫描隐藏目录，请排除 .dependency/");
            return;
        }
        out.println("搜索隔离: 未配置");
        out.println("请使用 git check-ignore -v .dependency 检查规则优先级，并确认链接尚未被 Git 跟踪。");
        out.println("忽略符号链接时使用 .dependency 规则。");
    }
}
