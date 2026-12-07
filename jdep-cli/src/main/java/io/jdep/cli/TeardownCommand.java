package io.jdep.cli;

import io.jdep.setup.SetupManager;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.util.List;
import java.util.concurrent.Callable;

@Command(name = "teardown", mixinStandardHelpOptions = true, description = "无损卸载本机 JDep 注入配置与扩展")
public class TeardownCommand implements Callable<Integer> {
    @Option(names = "--keep-cache", description = "保留 ~/.jdep 中央缓存目录")
    boolean keepCache;

    @Override
    public Integer call() {
        List<String> actions = SetupManager.teardown(keepCache);
        if (actions.isEmpty()) {
            System.out.println("未发现需要清理的 JDep 安装配置");
        } else {
            for (String action : actions) {
                System.out.println(action);
            }
        }
        return 0;
    }
}
