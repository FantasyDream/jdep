# JDep

[English](README.en.md)

JDep 为 Maven 项目生成 `.dependency/` 目录，让 AI Coding Agent 可以按 Java 包名直接读取项目实际使用的依赖源码。例如，`com.google.common.base.Strings` 对应 `.dependency/com/google/common/base/Strings.java`。

JDep 优先使用发布的 `sources.jar`，在源码缺失时尝试用 Vineflower 反编译。它按 Maven 模块生成视图，并在本机缓存中复用依赖源码。Agent 可以用已有的文件读取工具访问该目录。

## 一键安装

macOS（Apple Silicon）：

```bash
curl -fsSL https://raw.githubusercontent.com/FantasyDream/jdep/main/scripts/install.sh | sh
```

Windows x64（PowerShell）：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -Command "irm https://raw.githubusercontent.com/FantasyDream/jdep/main/scripts/install.ps1 | iex"
```

安装脚本会从最新 GitHub Release 下载对应二进制并校验 SHA-256。macOS 默认安装到 `~/.local/bin/jdep`；Windows 默认安装到 `%LOCALAPPDATA%\JDep\bin\jdep.exe` 并加入用户 `PATH`。若终端仍找不到 `jdep`，重新打开终端；macOS 在安装目录不在 `PATH` 时会输出对应的 `export` 命令。

## 一键配置（可选）

安装后运行：

```bash
jdep setup
```

`setup` 会释放内嵌 Maven 扩展，配置 `~/.mavenrc`（Windows 为 `mavenrc_pre.bat`）和全局 Git 忽略。随后可用 `jdep doctor` 检查配置。需要为当前仓库安装 `post-checkout` / `post-merge` 同步钩子时，运行 `jdep setup --git-hook`；已有钩子会被保留，仓库使用自定义 `core.hooksPath` 时会跳过安装。

加载扩展后，`mvn compile`、`test`、`package`、`install` 等开发构建可触发后台增量同步。仅运行 `clean`、部署构建和 CI 构建会跳过。使用 `-Djdep.skip=true` 临时关闭自动同步，或运行 `jdep teardown --keep-cache` 撤销本机配置并保留缓存。

## 从源码构建

原生构建使用 GraalVM CE JDK 25（含 `native-image`）、Maven 3.8+ 和本机 C 工具链。原生 CLI 启动无需 JVM。同步时可能调用 Maven，目标项目应使用它所需的 JDK。随 CLI 分发的 Maven 扩展以 Java 8 字节码编译。

```bash
mvn -B clean verify
```

产物为 `target/jdep`（Windows 上为 `target/jdep.exe`），其中内嵌 Maven 扩展。将它放入 `PATH` 即可使用。只做 JVM 构建检查时，可使用 JDK 17+ 运行 `mvn -B -DskipNative=true clean verify`。

## 快速开始

在 Maven 项目根目录运行：

```bash
jdep sync
jdep status
jdep guide
```

`sync` 为模块生成 `.dependency/`，`status` 显示源码覆盖情况，`guide` 输出供 Agent 使用的目录约定。可以将 `guide` 的输出加入 `~/.codex/AGENTS.md` 等 Agent 全局规则。默认的 `rg` 搜索会跳过隐藏目录，查依赖时可指定 `.dependency/` 路径。

## CLI 命令

| 命令 | 说明 | 常用选项 |
| --- | --- | --- |
| `jdep setup` | 释放内嵌扩展、配置 `~/.mavenrc`（Windows 为 `mavenrc_pre.bat`）与全局 Git 忽略 | `--git-hook`（安装当前仓库的同步钩子）、`--lib-ext`、`--maven-home <dir>`、`--no-git-ignore` |
| `jdep doctor` | 诊断可执行文件、扩展 JAR、Maven 启动注入、全局 Git 忽略与 Hook 状态 | 无 |
| `jdep teardown` | 移除 `jdep setup` 写入的配置，默认清理中央缓存 | `--keep-cache`（保留缓存） |
| `jdep sync` | 解析依赖、准备源码并原子更新 `.dependency` 软链接 | `--project <dir>`、`--module <name>`、`--scope <compile\|test\|runtime>`、`--profile <p1,p2>`、`--offline`、`--force`、`-mvn "<args>"`、`--if-changed`、`--strict-maven`、`--from-resolved <file>`、`--auto` |
| `jdep status` | 查看模块 `.dependency` 链接、源码覆盖明细与后台同步状态 | `--project <dir>`、`--module <name>` |
| `jdep clean` | 删除当前项目 `.dependency` 软链接或回收中央缓存 | `--project <dir>`、`--module <name>`、`--gc`（回收未引用且过期的源码缓存等文件）、`--all`（清空中央缓存） |
| `jdep guide` | 向 stdout 输出 Agent 接入指引（同时在 stderr 检查 `.dependency` Git 忽略状态） | `--project <dir>` |

### 常用透传与控制参数
- **透传 Maven 参数**：支持多次指定 `-mvn` / `--mvn`（支持引号多参数），例如：`jdep sync -mvn "-Pdev -DskipTests -s custom-settings.xml"`。
- **强制走权威 Maven 解析**：`jdep sync --strict-maven`。
- **临时跳过自动触发**：执行 Maven 时添加 `-Djdep.skip=true` 或设置环境变量 `JDEP_AUTO_SYNC=0`。
- **中央缓存目录**：默认 `~/.jdep`（可通过环境变量 `JDEP_HOME` 覆盖）；支持通过 `~/.jdep/config.json` 调整并发度、`repoUnusedTtlDays`、`autoSync.enabled`、`autoSync.defaultScope`、`autoSync.excludePaths` 等。

### 生成目录结构
```text
<module>/
└── .dependency/
    ├── <package>/.../*.java   # 按 Java 包路径展开的三方依赖源码（含原始与反编译补全）
    └── .jdep/
        ├── manifest.json      # 依赖清单、源码来源、获取状态和版本信息
        ├── conflicts.json     # 同路径类文件跨 JAR 覆盖记录
        └── aliases.json       # 反编译兜底或外部源码包路径映射
```

## 当前边界

1. **Gradle 构建支持**：当前仅支持 Maven 项目；Gradle（Groovy / Kotlin DSL）依赖解析、构建钩子与多构建系统自动探测尚未开发。
2. **IDE 插件与无终端 Reload 联动**：未提供 IntelliJ IDEA / VS Code 插件；在 IDEA 中直接点击 Maven Reload（未执行外部 `mvn` Lifecycle）不会自动触发后台同步，目前需手动运行 `jdep sync --if-changed`、配置 IDEA Maven Runner VM Options 或配合 `--git-hook`。
3. **文件监听守护模式（Watch Mode）**：尚未实现 `jdep watch` 等本地文件监听，现阶段依赖 Maven 构建钩子、Git Hook 或显式 `sync --if-changed` 触发更新。
4. **本地快速 POM 解析（`LocalPomResolver`）边界补全**：
   - 当本地仓库缺少 POM/BOM/JAR、使用动态/区间版本、传入 `-U`、存在 `.mvn/extensions.xml` 或包含运行时动态占位符时，当前会自动静默回退 `mvn` 权威解析；
   - 部分复杂扩展属性、特殊 `classifier` 变体及极端 Maven 继承边界仍可继续增强。
5. **跨平台验证与分发能力**：
   - **Windows x64 原生构建与发布**：GitHub Actions 已在 `windows-latest` 上构建并发布 Windows x64 原生二进制，CI 内通过 `jdep --version` 启动冒烟；Windows 下的 `mavenrc_pre.bat`、Junction 目录链接、Git Hook 及完整 `sync` 流程仍需端到端实机验收。Linux 暂无构建与发布。
6. **命令行自更新与包管理器分发**：尚未实现 `jdep upgrade` 自更新命令以及 Homebrew / Scoop 安装源。

## 本地诊断文件

`JDEP_HOME`（默认 `~/.jdep`）中的快照、日志和依赖清单可能包含私有依赖坐标、Maven Profile 和绝对路径。分享排查材料前，先检查这些内容并摘取必要片段。

## 开发与许可

CLI 代码位于 `jdep-cli`，Maven 扩展位于 `jdep-maven-ext`。架构、缓存布局和模块分工见[设计文档](docs/design.md)。

本项目使用 [Apache License 2.0](LICENSE)。
