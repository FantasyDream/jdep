package io.jdep.cli;

import io.jdep.setup.SetupManager;
import picocli.CommandLine.Command;

import java.util.concurrent.Callable;

@Command(name = "doctor", mixinStandardHelpOptions = true, description = "诊断本机 JDep 自动同步与全局配置健康度")
public class DoctorCommand implements Callable<Integer> {
    @Override
    public Integer call() {
        SetupManager.DoctorReport report = SetupManager.doctor();
        for (SetupManager.CheckItem item : report.items()) {
            System.out.printf("[%s] %s: %s%n", item.ok() ? "OK" : "FAIL", item.name(), item.detail());
        }
        if (!report.ok()) {
            System.out.println("可执行 `jdep setup` 修复缺失配置。");
            return 2;
        }
        return 0;
    }
}
