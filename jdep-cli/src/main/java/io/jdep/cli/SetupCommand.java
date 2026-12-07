package io.jdep.cli;

import io.jdep.setup.SetupManager;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.nio.file.Path;
import java.util.concurrent.Callable;

@Command(name = "setup", mixinStandardHelpOptions = true, description = "安装本机无侵入 Maven 扩展与全局 Git 忽略")
public class SetupCommand implements Callable<Integer> {
    @Option(names = "--lib-ext", description = "同时安装扩展到 Maven lib/ext")
    boolean libExt;

    @Option(names = "--maven-home", description = "指定 Maven 安装目录（配合 --lib-ext）")
    Path mavenHome;

    @Option(names = "--no-git-ignore", description = "跳过配置全局 Git 忽略规则")
    boolean noGitIgnore;

    @Option(names = "--git-hook", description = "为当前 Git 仓库安装可用的 post-checkout/post-merge 钩子")
    boolean gitHook;

    @Override
    public Integer call() {
        SetupManager.SetupResult result = SetupManager.setup(libExt, mavenHome, noGitIgnore, gitHook);
        System.out.println("JDep 可执行文件: " + result.jdepBin());
        System.out.println("已释放 Maven 扩展: " + result.extJar());
        System.out.println("已配置 Maven 启动注入: " + result.mavenRcFile());
        if (result.globalIgnoreFile() != null) {
            System.out.println("已配置全局 Git 忽略: " + result.globalIgnoreFile());
        }
        for (Path target : result.libExtTargets()) {
            System.out.println("已安装到 Maven lib/ext: " + target);
        }
        if (result.gitHookInstalled()) {
            System.out.println("已安装当前仓库的 Git 同步钩子");
        }
        System.out.println("若 IDEA 使用内置 Maven Runner，可在 Settings -> Build Tools -> Maven -> Runner -> VM Options 添加:");
        System.out.println("  -Dmaven.ext.class.path=" + result.extJar());
        return 0;
    }
}
