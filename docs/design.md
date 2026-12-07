# JDep 架构与详细设计

## 1. 目标与核心原则

JDep 将 Java 项目的已解析依赖源码以只读普通文件的形式暴露在各模块 `.dependency/<package>/<Class>.java` 下，使任意具备文件读取能力的 AI Agent 能按全限定类名直接定位依赖源码。

核心原则：

- **Filesystem-First**：不引入 MCP、LSP、常驻守护进程或 Agent 专用 Skill；一切交互收敛为标准文件与目录约定。
- **Agent-Agnostic & 零侵入 Agent 配置**：不绑定任何 IDE/Agent，不自动修改各 Agent 配置文件，仅通过 `jdep guide` 提供通用 Markdown 约定片段。
- **单文件自包含原生分发**：主程序基于 GraalVM Native Image 编译为唯一单文件可执行程序 `jdep`（内嵌 Java 8 薄 Maven 扩展资源），运行时不依赖外部 JDK。
- **零业务仓库侵入**：不修改业务项目 `pom.xml`，不提交 `.mvn/extensions.xml`，不修改 `.gitignore` 或任何业务源码。
- **一次配置、全机无感且 Fail-Open**：开发者执行一次 `jdep setup` 完成本机接入；此后本机开发构建自动增量更新、使用 Git 忽略规则减少工作区噪音；未安装机器、CI 与部署构建零感知；JDep 任何异常绝不阻断业务构建。

---

## 2. 总体架构与单文件双组件模型

尽管对外只分发**单一原生二进制 `jdep`**，内部由两个完全隔离的运行单元组成：

| 组件 | 打包与运行形态 | 目标字节码 / 依赖 | 职责边界 |
| --- | --- | --- | --- |
| `jdep`（主 CLI，已实现） | GraalVM Native Image（`target/jdep`），构建期将 `jdep-maven-ext.jar` 内嵌于资源 `META-INF/jdep/jdep-maven-ext.jar` | Java 17 编译 → 原生二进制（Picocli、Jackson、Vineflower） | 依赖解析、源码缓存、Vineflower 反编译、Classpath 视图构建、原子软链接、缓存 GC、本机环境一站式安装/自检/卸载（`setup`/`doctor`/`teardown`） |
| `jdep-maven-ext`（已实现） | 由 `jdep setup` 自动释放至 `~/.jdep/ext/jdep-maven-ext.jar`（`< 50KB`） | Java 8 字节码、零第三方依赖（仅 `provided` Maven API） | 通过 Maven 原生 `~/.mavenrc`（Windows 用 `mavenrc_pre.bat`）按 `-Dmaven.ext.class.path` 加载，覆盖系统 `mvn`、`./mvnw`、多版本 Maven 及非交互 Shell；在构建收尾完成开发/部署判定与毫秒级指纹比对，仅对脏模块导出快照并后台异步拉起原生 `jdep` |

拆分与内嵌收益：

1. **JDK 版本完全解耦**：业务项目常用 JDK 8/11 运行 Maven，而 `jdep` 主程序与 Vineflower 基于 Java 17；Java 8 零依赖薄扩展可安全加载于任意 JDK 8+ Maven 进程且零 classpath 污染。
2. **零二次依赖解析**：扩展直接读取当次 Maven 内存中的最终依赖结果，彻底省去二次 `mvn dependency:list`，天然继承 `-P`、`-s`、`-D`、`.mvn/maven.config` 与 snapshot 更新结果。
3. **单文件交付**：升级 `jdep` 后，`jdep setup` 按 SHA-256 自动刷新内嵌扩展，杜绝双文件版本失配或漏拷。

### 2.1 三入口端到端数据流

```mermaid
flowchart TD
    subgraph Manual["主动 / 按需入口"]
        CLI["jdep sync [--if-changed] [--mvn ...]"] --> PomCheck{"--if-changed 且 POM 指纹未变且链接健康?"}
        PomCheck -->|是| SkipCli["毫秒级跳过（exit 0）"]
        PomCheck -->|否| FastPom{"LocalPomResolver：本地 ~/.m2 齐全且可静态求值?"}
        FastPom -->|是（亚秒零 mvn）| Pipeline
        FastPom -->|否（缺失/动态/强制 -U）| Resolver["MavenDependencyResolver（mvn 权威兜底）"]
    end

    subgraph GitAuto["可选本机 Git Hook（--git-hook）"]
        GitEv["git checkout（切分支）/ git pull"] --> GitDiff{"变更命中 pom.xml / .mvn/maven.config?"}
        GitDiff -->|否| GitSkip["直接返回（< 10ms）"]
        GitDiff -->|是| GitSpawn["后台拉起 jdep sync --if-changed --auto"]
        GitSpawn --> PomCheck
    end

    subgraph Auto["本机 Maven 自动更新入口（jdep setup 默认开启）"]
        Mvn["系统 mvn / ./mvnw / 多版本 Maven / 非交互 Shell / 配 VM Options 的 IDEA"] --> Rc["~/.mavenrc / mavenrc_pre.bat（合并 -Dmaven.ext.class.path）"]
        Rc --> Ext["jdep-maven-ext (EventSpy @ SessionEnded)"]
        Ext --> Guard{"触发判定：非递归 / 非CI / 非deploy / 开发目标 / 非排除目录?"}
        Guard -->|否| Noop["直接返回（0 影响）"]
        Guard -->|是| Dirty{"按模块比对 fastFingerprint 与 .dependency 健康度，筛选脏模块"}
        Dirty -->|无脏模块| FastSkip["毫秒级跳过（不启动子进程）"]
        Dirty -->|有脏模块| Snapshot["仅对脏模块写出 resolved-snapshot.json"]
        Snapshot --> Spawn["后台异步拉起 jdep sync --from-resolved（JDEP_HOOK_ACTIVE=1）"]
    end

    Resolver --> Pipeline["SourceProvider.Session（缓存 / 本地 sources / 批量拉取 / Vineflower 反编译）"]
    Spawn --> Coalesce["AsyncSyncCoordinator（项目锁 + pending.json 合并）"] --> Pipeline
    Pipeline --> Store["~/.jdep/repository（不可变只读源码仓）"]
    Store --> View["ClasspathViewBuilder（Package 级符号链接树 + manifest/conflicts/aliases）"]
    View --> Linker["ProjectLinker（原子切换 <module>/.dependency -> ~/.jdep/views/<hash>）"]
    Linker --> Ignore["IgnoreChecker（全局 core.excludesFile / .git/info/exclude / .gitignore）"]
```

### 2.2 代码结构与模块边界

多模块构建布局（父 POM 聚合 `jdep-maven-ext` 与 `jdep-cli`，其中 `jdep-cli` 构建期将 `jdep-maven-ext.jar` 打包进自身 resources 后产出原生二进制 `target/jdep`）：

| 包 / 模块 | 核心类 | 状态 | 职责 |
| --- | --- | --- | --- |
| `io.jdep` | `JdepApplication`、`JdepService`、`JdepException`、`Log` | 已实现 | 入口编排、参数与执行异常处理、退出码与 stderr 日志 |
| `io.jdep.cli` | `JdepCommand`、`BaseCommand`、`SyncCommand`、`StatusCommand`、`CleanCommand`、`GuideCommand` | 已实现 | Picocli 子命令与输出格式化 |
| `io.jdep.cli` | `SetupCommand`、`DoctorCommand`、`TeardownCommand` | 已实现 | 一站式安装、全链路诊断、无损卸载 |
| `io.jdep.config` | `JdepPaths`、`JdepConfig` | 已实现（待扩） | 中央目录定位（`JDEP_HOME` 覆盖）与 `config.json` 加载 |
| `io.jdep.model` | `ProjectContext`、`ModuleDescriptor`、`ResolvedProject`、`ResolvedModule`、`ResolvedArtifact`、`SourceArtifact`、`SourceMetadata`、`ViewManifest` 等 | 已实现（待扩） | 不可变领域模型；新增 `ResolvedSnapshot` 协议模型 |
| `io.jdep.resolver` | `BuildSystem`、`PomModules`、`Xmls` | 已实现 | 构建系统抽象、多模块与 Profile 模块发现、父 POM 链式 JDK 版本解析 |
| `io.jdep.resolver.maven` | `MavenBuildSystem`、`MavenDependencyResolver`、`MavenInvocation`、`MavenExecutor`；`LocalPomResolver` | 已实现（待扩） | Maven CLI 构造、`-mvn` 透传、Reactor 精准重试、批量 `resolve-sources`；前置纯本地快速 POM 解析与两级 `settings.xml` 发现 |
| `io.jdep.resolver.snapshot` | `SnapshotBuildSystem` | 已实现 | 从 `resolved-snapshot.json` 直接构造 `ResolvedProject`，复用原构建 JDK/Maven/Settings |
| `io.jdep.source` | `SourceProvider`、`SourceJarLocator`、`ZipExtractor`、`SourceCoverageChecker`、`decompiler/VineflowerDecompiler` | 已实现 | Session 级去重、源码覆盖率检测、安全解压与进程内反编译 |
| `io.jdep.store` | `SourceStore`、`MetadataFiles`、`HashUtils`、`Fs` | 已实现（待扩） | 不可变源码仓、元数据读写、文件锁、TTL 缓存回收、安全递归删除 |
| `io.jdep.view` | `ClassFileInspector`、`ClassFiles`、`ClasspathViewBuilder` | 已实现 | Multi-Release `.class` 解析、`SourceFile` 映射、视图哈希、冲突与别名 |
| `io.jdep.linker` | `ProjectLinker`、`IgnoreChecker` | 已实现（待扩） | 原子符号链接、Windows Junction 回退、缓存 GC、全局/本地 Git 隔离检查 |
| `io.jdep.setup` | `SetupManager`、`MavenRcInstaller`、`GlobalGitIgnoreInstaller`、`GitHookInstaller`、`PomFingerprint`、`AsyncSyncCoordinator` | 已实现 | 内嵌扩展释放、`~/.mavenrc` 注入、全局 Git 忽略、可选 Git Hook、POM 指纹与后台合并调度 |
| `io.jdep.guide` | `AgentGuideTemplate` | 已实现 | 与 Agent 无关的英文标准约定模板 |
| 模块 `jdep-maven-ext` | `JdepEventSpy`、`TriggerGuard`、`ReactorScanner`、`FastFingerprint`、`SnapshotWriter` | 已实现 | Java 8 零依赖 Maven Core Extension |

---

## 3. 中央存储、配置与元数据契约

### 3.1 目录布局（`~/.jdep`，支持 `JDEP_HOME` 覆盖）

```text
~/.jdep/
├── config.json                                       # 全局配置
├── setup.json                                        # setup 状态清单（jdepBin、扩展哈希、mavenrc/gitIgnore/libExt/gitHook 记录）
├── ext/
│   └── jdep-maven-ext.jar                            # 从原生二进制释放的 Java 8 薄扩展
├── repository/
│   └── <groupPath>/<artifactId>/<version>/<cacheKey>/
│       ├── metadata.json                             # SourceMetadata（含 lastUsedAt 供 TTL GC）
│       └── sources/                                  # 只读源码目录
├── views/
│   └── <classpathHash>/
│       ├── .jdep/
│       │   ├── manifest.json                         # ViewManifest
│       │   ├── conflicts.json                        # 同路径冲突裁决记录
│       │   ├── aliases.json                          # 非同名顶级类映射
│       │   └── modules/<safeCoord>/module-info.java  # 隔离存放的 module-info
│       └── <package>/<Class>.java -> .../sources/... # 绝对路径文件级符号链接
├── projects/
│   └── <sha256(modulePath)>/
│       ├── project.json                              # 链接、fastFingerprint、pomFingerprint、scope、lastMavenArgs、syncState、lastTrigger、lastError
│       └── pending.json                              # 异步并发合并时的最新待处理快照指针
├── locks/
│   ├── repo-*.lock / view-*.lock                     # 仓库与视图构建互斥锁
│   └── auto-<projectHash>.lock                       # 后台异步同步项目锁
├── logs/
│   └── auto-sync-<projectHash>.log                   # 后台自动更新日志
└── tmp/
    └── resolved-<uuid>.json / src-* / dec-*          # 临时工作目录与快照文件
```

### 3.2 `config.json` 配置结构

```json
{
  "parallelism": 4,
  "maxZipBytes": 536870912,
  "maxEntryBytes": 67108864,
  "maxZipEntries": 200000,
  "cache": {
    "repoUnusedTtlDays": 30,
    "logRetentionDays": 7
  },
  "autoSync": {
    "enabled": true,
    "defaultScope": "compile",
    "notifyStderr": true,
    "excludePaths": []
  }
}
```

### 3.3 缓存标识与生命周期治理

- **`cacheKey`**：`sha256(binaryHash + "\n" + strategy)` 前 32 位十六进制。
  - 同一 `binaryHash` 存在多个 `COMPLETE` 缓存时，按 `ORIGINAL > MIXED > DECOMPILED` 择优。
  - `DECOMPILED` 缓存仅当 `cacheKey` 匹配当前反编译器策略（`vineflower:1.11.1:v2`）视为新鲜；命中新鲜缓存不重复触发远程拉取或反编译。
  - 瞬态网络/认证错误（`UNAVAILABLE`）不写入可复用缓存。
- **`classpathHash`**：对 `schemaVersion`、`classpathType`、`javaVersion`、`conflict=first-wins`、视图格式版本及有序依赖明细取 SHA-256。未传 `--force` 且 `manifest.json` 完整时直接复用；`--force` 时先将旧目录重命名为 `*.stale-<uuid>` 再原子替换。
- **磁盘膨胀治理（GC）**：
  - `jdep clean --gc` 依次清理：① 无健康项目引用的 `views/` 与损坏的 `projects/`；② 不在任何存活视图 `manifest.json` 中且距上次访问超过 `repoUnusedTtlDays`（默认 30 天）的 `repository/` 缓存目录；③ 过期 `logs/`、`tmp/` 残留与空闲 `locks/`。
  - 后台自动更新按低频周期（如距上次轻量清理超过 7 天）自动清扫过期日志与残留临时文件，不阻塞主流程。

---

## 4. 核心管线设计

### 4.1 依赖解析与 Reactor 过滤

1. **本地快速 POM 解析（`LocalPomResolver`，优先尝试的快路径）**
   - 借鉴 `java-analyzer` 离线解析思路，在不启动 `mvn` 进程的前提下，纯内存读取项目 `pom.xml`、`.mvn/maven.config`、`-mvn` 参数、两级 `settings.xml`（优先 `-Dmaven.repo.local` → `MAVEN_OPTS` → 用户 `~/.m2/settings.xml` → `$MAVEN_HOME/conf/settings.xml`）与本地 `~/.m2/repository`：
     - 支持多模块 Reactor、父 POM 链式继承、属性插值（含 `${revision}` 等 CI-friendly 属性）、`<dependencyManagement>` 与 BOM `import`、Profile 激活（显式 `-P`、`activeByDefault` 及 JDK/OS/property/file 条件）、BFS 最近者优先版本仲裁、`exclusions`、`optional`、`relocation` 与 scope 传递过滤。
   - **回退条件**：命中以下任一条件立即静默回退至 `MavenDependencyResolver`（权威 `mvn`）：
     - 任一父 POM、BOM、传递 POM 或目标 JAR 在本地仓库中缺失；
     - 存在版本区间（如 `[1.0,2.0)`）、`LATEST`/`RELEASE` 或传入 `-U`/`--update-snapshots`；
     - 存在无法消解的属性占位符（`${...}`）或项目包含 `.mvn/extensions.xml` 等可能动态改写模型的扩展；
     - 用户显式指定 `--strict-maven`。
   - 收益：在本地仓库齐全的场景（包括 IDEA Reload 已将新 JAR 下入 `~/.m2`、Git Hook 切分支后同步、以及重复热同步），零 `mvn` 启动开销，可将解析时间压缩至亚秒级。
2. **权威 `mvn` 解析模式（`MavenDependencyResolver`，已实现且作为兜底）**
   - `MavenInvocation` 封装调用：可重复 `-mvn`/`--mvn`（支持单值引号与转义拆分，不吞后续 JDep 参数）；合并 `-P` 与 `--profile`；用户显式指定 `-f`/`-o`/`-pl`/`-DskipTests` 时抑制重复追加，并将用户参数置于 `-B` 之后保证优先权。
   - `PomModules` 结合激活 Profile 与 `<profile><modules>` 发现多模块，并沿本地仓库父 POM 链解析模块目标 Java 版本。
   - 通过 `maven-dependency-plugin:3.8.1` 的 `list` 与 `build-classpath` 对齐顺序与绝对路径。
   - **Reactor 跳过**：当前仓库内的模块坐标一律标记 `reactor=true`（`SourceType.REACTOR` / `SourceStatus.SKIPPED`），不拉取源码、不反编译、不链入 `.dependency`。
   - **Reactor 精准重试**：仅当 Maven 失败输出明确缺少某个 Reactor 兄弟模块 JAR 时，清理本地仓库对应无 JAR 污染版本目录并以 `package -DskipTests` 重试一次；其他 Maven 失败直接抛错并提示使用 `-mvn`。
3. **快照注入模式（`jdep sync --from-resolved <file>`）**
   - `SnapshotBuildSystem` 直接读取 `resolved-snapshot.json` 构造 `ResolvedProject`，零二次依赖解析。
   - 若本次存在缓存未命中且本地无 `*-sources.jar` 的依赖且 `offline=false`，后台复用快照里记录的当次真实 `javaHome`、`mavenExecutable`、`userSettingsFile`/`globalSettingsFile` 与 `activeProfiles` 执行一次 `dependency:resolve-sources`（同时注入 `JDEP_HOOK_ACTIVE=1` 与 `-Djdep.skip=true` 防递归）。

### 4.2 源码获取、覆盖率校验与反编译

- **Session 级去重**：`SourceProvider.Session` 在一次同步内复用同一 JAR 的 SHA-256、class 检查与准备结果。
- **获取顺序**：中央缓存 → 本地同目录 `*-sources.jar` → 单次批量 `resolve-sources` → Vineflower 进程内反编译。
- **瞬态错误保护**：识别超时、连接拒绝、401/403、SSL/PKIX 等网络/认证错误，阻断反编译并标记 `UNAVAILABLE`。
- **覆盖率判定**：覆盖率 `>= 0.999` 判为 `ORIGINAL`；部分缺失时反编译补全判为 `MIXED`；无源码时整包反编译判为 `DECOMPILED` 并写入标准注释头；空 JAR（仅 `module-info` 或纯资源）判为 `SKIPPED`。
- **安全解压**：防 Zip Slip，校验单文件体积、总解压体积与条目上限，仅保留 `.java` 与 `LICENSE`/`NOTICE`，发布后置只读权限。

### 4.3 Classpath 视图、原子链接与三层隔离

- **类到路径映射**：`ClassFileInspector` 按目标 Java 版本启用 Multi-Release JAR 视图，解析常量池 `SourceFile`：内部类折叠至外层文件；非同名顶级类额外建立常规类名链接并记录至 `.jdep/aliases.json`；`module-info.class` 隔离存放于 `.jdep/modules/<safeCoord>/module-info.java`。
- **冲突裁决**：严格按 Classpath 顺序 First-Wins，被遮蔽来源记录至 `.jdep/conflicts.json`。
- **安全原子链接**：拒绝覆盖/删除非 JDep 管理的普通目录/文件或外部符号链接；通过 `.dependency.tmp-<uuid>` 原子替换；Windows 优先符号链接，无权限回退 NTFS Junction（`mklink /J`）。
- **搜索与提交隔离**：源码视图通过隐藏的符号链接暴露。`IgnoreChecker` 用 `git check-ignore` 核对模块的 `.dependency`，由 Git 处理 worktree、规则优先级、否定规则和已跟踪文件。

---

## 5. 一站式无感接入与自动更新设计（核心增量）

### 5.1 为什么是一条 `jdep setup` 而非零散手工步骤

| 痛点 | 传统做法 | JDep 无感设计 |
| --- | --- | --- |
| 生成的依赖链接出现在 Git 状态中 | 在项目添加 `.dependency` 忽略规则 | `jdep setup` 可写入用户级忽略文件。`jdep status` 以各模块实际的 Git 忽略结果为准 |
| 注入 Maven 污染 `.zshrc` 且需重开终端 | 改 `~/.zshrc` 写 `MAVEN_OPTS`，非交互 Shell 漏掉 | **改用 Maven 原生 `~/.mavenrc`（Windows `mavenrc_pre.bat`）**：`bin/mvn` 与标准 `./mvnw` 入口直接加载，**装完秒级生效、不碰 Shell 配置、非交互 Shell / Agent 子进程 / 多版本 / `./mvnw` 全覆盖** |
| 分发要同时拷两个文件 | 二进制 + 外部扩展 JAR | **单文件自包含**：扩展 JAR 内嵌进原生二进制，执行 `jdep setup` 自动释放与同步升级 |
| 业务仓库零侵入 vs 全机自动化 | 写项目 `pom.xml` 插件或 `.mvn/extensions.xml` | 钩子只存在于装了 JDep 的本机；未安装机、CI、部署机 0 影响 |

### 5.2 `jdep setup` / `jdep doctor` / `jdep teardown`

1. **`jdep setup [--no-git-ignore] [--lib-ext] [--maven-home <dir>] [--git-hook]`**（幂等，可重复执行）：
   - **步骤 1（释放扩展）**：从内嵌资源释放 `jdep-maven-ext.jar` 至 `~/.jdep/ext/jdep-maven-ext.jar`（校验 SHA-256，版本升级自动覆盖）。
   - **步骤 2（写入 Maven 启动钩子）**：
     - macOS / Linux：向 `~/.mavenrc` 写入由 `# >>> jdep >>>` 与 `# <<< jdep <<<` 包裹的幂等脚本块，按以下逻辑无损合并 `MAVEN_OPTS`（不覆盖用户原有参数与已有的 `-Dmaven.ext.class.path`，含项目 `.mvn/jvm.config`）：
       - 若 `$MAVEN_OPTS` 中已含 `-Dmaven.ext.class.path=<old>` 且未包含 JDep 扩展，则原地替换为 `-Dmaven.ext.class.path=<old>:$HOME/.jdep/ext/jdep-maven-ext.jar`；
       - 否则追加 `-Dmaven.ext.class.path="$HOME/.jdep/ext/jdep-maven-ext.jar"`。
     - Windows：写入 `%USERPROFILE%\mavenrc_pre.bat`，以 `;` 做等价合并。
   - **步骤 3（本机全局 Git 忽略，默认开启，可通过 `--no-git-ignore` 跳过）**：
     - 已设置 `core.excludesFile` 时使用该用户级文件。否则使用 Git 默认的 XDG 忽略文件。JDep 写入带标记的 `.dependency` 规则。
     - 仓库可用自己的规则覆盖用户级设置。Git 已跟踪的链接也需要单独处理。
   - **步骤 4（可选 `--lib-ext`）**：将内嵌扩展 JAR 复制到指定 Maven 的 `lib/ext`。
   - **步骤 5（可选 `--git-hook`）**：在当前仓库安装同步 Hook（详见 5.7 节）。
   - **步骤 6（落盘状态与引导）**：写入 `~/.jdep/setup.json`，并提示用户运行 `jdep guide` 按需将英文目录约定贴入所用 Agent 的用户级全局规则（一次贴入全机复用）或单项目规则。
2. **`jdep doctor`**：
   - 一键全面自检：`jdep` 二进制路径与可执行性、`~/.jdep/ext/jdep-maven-ext.jar` 版本哈希是否与当前二进制一致、`~/.mavenrc` / `mavenrc_pre.bat` 语法与加载状态、全局 Git 忽略是否生效（含 `core.excludesFile`）、可选 `lib/ext` 与 Git Hook 状态、最近后台自动同步日志摘要，并打印 IDEA Maven Runner VM Options 一行配置引导。
3. **`jdep teardown [--keep-cache]`**：
   - 移除 Maven 启动脚本和 Git 忽略文件中的 JDep 标记块，清理本机记录中的扩展和仓库 Hook。默认清理中央缓存，使用 `--keep-cache` 可保留。

### 5.3 开发构建 vs 部署构建判定矩阵

`JdepEventSpy` 按以下顺序**短路求值**，命中任一排除项即零开销退出：

| 顺序 | 判定维度 | 规则 | 动作 |
| --- | --- | --- | --- |
| 1 | 防递归与显式关闭 | 环境变量 `JDEP_HOOK_ACTIVE=1` 或 `JDEP_AUTO_SYNC=0`，或系统属性 `-Djdep.skip=true`，或 `config.json` 中 `autoSync.enabled=false` | 跳过 |
| 2 | CI / 部署环境探测 | 检测到任一 CI 环境变量非空：`CI`、`JENKINS_URL`、`HUDSON_URL`、`GITHUB_ACTIONS`、`GITLAB_CI`、`BUILD_ID`、`TEAMCITY_VERSION`、`BITBUCKET_BUILD_NUMBER`、`AZURE_PIPELINES`、`CODEBUILD_BUILD_ID`、`TF_BUILD`、`CIRCLECI`、`TRAVIS` | 跳过 |
| 3 | 目标黑名单（优先于白名单） | `MavenExecutionRequest.getGoals()` 包含 `deploy`、任意 `*:deploy`、`release:*`、`site`、`site:*`、`gpg:*`、`nexus-staging:*` | 跳过 |
| 4 | 目标白名单 | Goals 至少包含一个开发生命周期或依赖解析目标：`compile`、`test-compile`、`test`、`package`、`verify`、`install`、`process-classes`、`process-test-classes`、`prepare-package`、`dependency:resolve`、`spring-boot:run`、`quarkus:dev`（排除纯 `clean`、`validate`、`help:*`、`versions:*`） | 未命中则跳过 |
| 5 | 路径排除 | 项目根位于 `~/.m2`、`JDEP_HOME`、`java.io.tmpdir`，或命中 `config.json` 中 `autoSync.excludePaths` | 跳过 |
| 6 | 生效范围 | 通过以上 5 步的**本机所有 Maven 项目**自动进入脏模块比对 | 继续 |

### 5.4 会话钩点、Reactor 完整识别与 Scope 稳定化

1. **钩点选择**：实现 `org.apache.maven.eventspy.AbstractEventSpy`，在 `ExecutionEvent.Type.SessionEnded` 汇总一次，避免多模块构建中每编译一个子模块都拉起子进程。
2. **部分失败容错**：
   - 仅提取非 `pom` 打包且依赖已解析完成的模块；若会话因 POM 错误或依赖下载失败中断，直接跳过并保留项目原有 `.dependency`。
   - 若依赖解析已成功但业务代码编译报错（如刚引入新依赖、调用代码未写完），照常提取已解析依赖并更新 `.dependency`，让 Agent 能立即查阅新依赖源码。
3. **Reactor 完整识别（防局部 `-pl` 误判）**：
   - `ReactorScanner` 合并两处来源构成全量 Reactor 坐标集合：① `MavenSession.getAllProjects()` 全部 `groupId:artifactId`；② 从当前模块向上定位仓库根 `pom.xml` 并递归扫描其声明的 `<modules>`。
   - 即使开发者执行 `mvn -pl service-module compile`（未带兄弟模块），兄弟模块依然被准确识别为 `reactor=true`，绝不作为外部依赖链入 `.dependency`。
4. **Scope 稳定化（防 `compile`/`test` 视图抖动）**：
   - 优先沿用模块 `project.json` 已记录的 `scope`；首次同步使用 `config.json` 的 `autoSync.defaultScope`（默认 `compile`）。
   - 扩展在内存中按目标 scope 过滤 `project.getArtifacts()`，并按对应 classpath 元素列表还原严格 Classpath 顺序。

### 5.5 脏模块快路径 + 后台异步合并

1. **模块级快路径（Fast Skip，扩展进程内完成，目标 `< 30ms`）**：
   - 逐模块计算轻量指纹：
     `fastFingerprint = sha256(scope + "|" + javaVersion + "|" + ordered(G:A:V:classifier:artifactScope:jarAbsPath:fileSize:lastModifiedMillis))`
   - 对比 `~/.jdep/projects/<sha256(moduleDir)>/project.json` 的 `fastFingerprint`，并检查 `<moduleDir>/.dependency` 软链接是否指向有效视图。
   - **仅收集指纹变化或链接异常的脏模块（Dirty Modules）**。若脏模块为空 → 直接结束，不写快照、不启子进程。
2. **后台异步拉起（Async Dispatch，不阻塞 Maven）**：
   - 仅将脏模块写出至 `~/.jdep/tmp/resolved-<uuid>.json`（完整协议见 5.6），读取 `setup.json` 中的 `jdepBin`，后台脱离启动：
     ```text
     <jdepBin> sync --from-resolved <snapshotPath> --auto
     ```
   - 环境变量注入 `JDEP_HOOK_ACTIVE=1`，继承 `JDEP_HOME`、`JAVA_HOME`、`PATH`；stdout/stderr 重定向至 `~/.jdep/logs/auto-sync-<projectHash>.log`。
   - 主 Maven 进程不等待子进程，立即返回原退出码；`notifyStderr=true` 时在 stderr 输出单行极简提示：`[jdep] 检测到 <N> 个模块依赖变更，已在后台更新 .dependency`。
3. **并发去重与最新快照合并（Coalescing）**：
   - 后台进程抢占非阻塞项目锁 `~/.jdep/locks/auto-<projectHash>.lock`。
   - 未抢到锁：原子更新 `pending.json` 指向最新快照后退出。
   - 抢到锁：将 `project.json` 的 `syncState` 标为 `RUNNING`，执行同步后检查 `pending.json`，若有新快照则继续消费最新一次，完成后更新 `syncState`（`IDLE`/`PARTIAL`/`FAILED`）、`lastTrigger`、`lastError`、`fastFingerprint`、`pomFingerprint` 并清理已完成快照。
4. **Fail-Open 强保证**：
   - `JdepEventSpy` 外层全程 `try { ... } catch (Throwable ignored)`，任何异常一律静默降级，绝不影响 Maven 构建退出码。

### 5.6 `resolved-snapshot.json` 协议格式

```json
{
  "schemaVersion": 1,
  "generatedAt": "2026-12-04T18:30:00Z",
  "trigger": "maven-hook",
  "projectRoot": "/path/to/repo",
  "offline": false,
  "javaHome": "/opt/jdk8",
  "mavenExecutable": "/opt/maven/bin/mvn",
  "localRepository": "/home/developer/.m2/repository",
  "userSettingsFile": "/home/developer/.m2/settings.xml",
  "globalSettingsFile": null,
  "activeProfiles": ["dev", "integration"],
  "modules": [
    {
      "groupId": "com.example",
      "artifactId": "example-app",
      "baseDir": "/path/to/repo/example-app",
      "javaVersion": 8,
      "scope": "COMPILE",
      "fastFingerprint": "sha256:...",
      "pomFingerprint": "sha256:...",
      "artifacts": [
        {
          "groupId": "com.example",
          "artifactId": "example-api",
          "version": "1.0.0",
          "classifier": "",
          "type": "jar",
          "scope": "compile",
          "jar": "/path/to/repo/example-api/target/example-api-1.0.0.jar",
          "reactor": true
        }
      ]
    }
  ]
}
```

### 5.7 可选本机 Git Hook 与 `jdep sync --if-changed`

补齐「`git checkout` / `git pull` 后尚未编译，立即开始开发或使用 Agent」的空窗期：

1. **`PomFingerprint` 与上下文记忆**：
   - 扫描项目根下所有模块 `pom.xml`、`.mvn/maven.config`、`.mvn/extensions.xml` 的相对路径与内容 SHA-256 得到 `pomFingerprint`。
   - `project.json` 记录指纹、scope、允许复用的 Maven 参数和最近的 Java 路径。参数仍可能含 Profile 和 settings 文件路径。
   - 明确边界：远程 `-SNAPSHOT` 原地更新且本地 `pom.xml` 未改动时，`PomFingerprint` 不会变化，需由 `mvn -U` 触发的 `fastFingerprint` 或手动 `jdep sync` 捕获。
2. **`jdep sync --if-changed`**：
   - 检查 POM 指纹和链接状态。需要重建时可复用上次的 scope 和部分 Maven 参数，使用当前进程环境启动 Maven。
3. **本机 Git Hook（`jdep setup --git-hook`，默认关闭、显式开启）**：
   - 在当前仓库的 Git 公共目录安装可用的 `post-checkout` 和 `post-merge`。保留已有同名 Hook，仓库设置了自定义 `core.hooksPath` 时跳过安装。升级时移除旧版 JDep 持有的全局 Hook 路径。
   - 分支切换和合并时检查 POM 与 `.mvn/maven.config` 的变更，命中时在后台执行 `jdep sync --if-changed --auto`。

### 5.8 安全护栏与 IDEA 边界

1. **目录保护**：已存在非 JDep 管理的普通目录/文件 `.dependency` 或外部符号链接时拒绝覆盖，仅记录日志。
2. **仓库洁净**：全局 Git 忽略已在 `jdep setup` 完成，全机自动同步零修改任何项目的 `.gitignore` 与 `.git/info/exclude`。
3. **离线一致**：`mvn -o` 产生的快照携带 `offline=true`，后台严格离线不发外网请求。
4. **IDEA（含 Bundled Maven）边界与指引**：
   - **禁止修改 IDE 安装包**：绝不向 `IntelliJ IDEA.app/.../plugins/maven/lib/maven3/lib/ext` 写文件（会破坏 macOS 代码签名且升级即丢失）。
   - **IDEA Maven 构建（同时覆盖 Bundled Maven 与本机 Maven）**：GUI 启动的 IDEA 不走 `bin/mvn` 脚本；`jdep doctor` 提供一步复制指引——在 `Settings -> Build Tools -> Maven -> Runner -> VM Options` 填入 `-Dmaven.ext.class.path=<HOME>/.jdep/ext/jdep-maven-ext.jar`（若已改用本机 Maven 且开启了 `jdep setup --lib-ext`，则无需填此项）。
   - IDEA 的 Maven Reload 可配合手动执行 `jdep sync --if-changed`。

---

## 6. CLI 命令规范

### 6.1 子命令总览

| 命令 | 状态 | 核心参数 | 行为说明 |
| --- | --- | --- | --- |
| `jdep setup` | 已实现 | `--no-git-ignore`、`--lib-ext`、`--maven-home`、`--git-hook` | 一站式释放内置扩展、配置 `~/.mavenrc`、配置全局 Git 忽略（及可选 `lib/ext` / Git Hook） |
| `jdep doctor` | 已实现 | 无 | 自检二进制、扩展版本、Maven/Git 挂载、后台同步状态，并输出 IDEA 配置指引 |
| `jdep teardown` | 已实现 | `--keep-cache` | 无损撤销 `jdep setup` 写入的本机配置与挂载 |
| `jdep sync` | 已实现 | `--project`、`--module`、`--scope`、`--profile`、`--offline`、`--force`、可重复 `-mvn`/`--mvn`；`--from-resolved`、`--if-changed`、`--auto`、`--strict-maven` | 同步依赖源码并原子切换 `.dependency` |
| `jdep status` | 已实现 | `--project`、`--module` | 查看链接健康度、视图统计、搜索隔离状态；展示后台同步状态（`syncState`/`lastTrigger`/`lastError`） |
| `jdep clean` | 已实现（待扩 Repo GC） | `--project`、`--module`、`--gc`、`--all` | 默认仅删当前项目链接；`--gc` 回收孤立视图、超时未引用 `repository` 缓存、孤立记录、过期日志、临时项与空闲锁；`--all` 清空全部缓存 |
| `jdep guide` | 已实现 | `--project` | 向 stdout 输出英文 Agent 目录约定（供用户手动贴入全局用户规则或单项目规则），向 stderr 输出隔离检查状态 |

### 6.2 流分离与退出码

- **流分离**：主输出写 `stdout`（`jdep guide` 支持重定向）；过程日志、警告、参数提示、`-v` 堆栈写 `stderr`。
- **退出码**：`0` 成功（`COMPLETE`）；`2` 参数错误、`PARTIAL` 或 `status`/`doctor` 检测到异常；`1` 致命运行错误。

---

## 7. Agent 通用接入规范（Agent-Agnostic）

保持零自动侵入 Agent 配置文件，仅需极简手动贴入一次：

1. 本机执行一次 `jdep setup`（完成自动同步与全局 Git 忽略）。
2. 执行 `jdep guide` 获取标准英文目录约定，由开发者自行决定贴入所用 Agent 的**用户级全局规则**（如 `~/.claude/CLAUDE.md`、`~/.codex/AGENTS.md`、Cursor User Rules，一次贴入全机所有 Java 仓库通用，零仓库修改）或单个项目的规则文件：
   - FQCN 直达路径：`org.springframework.jdbc.core.JdbcTemplate` → `.dependency/org/springframework/jdbc/core/JdbcTemplate.java`；
   - 多模块项目按当前所在模块目录读取对应的 `.dependency/`；
   - 内部类回退外层文件：`com.example.Outer$Inner` → `.dependency/com/example/Outer.java`；
   - 默认不递归扫描、不修改 `.dependency/`，仅按任务按需读取；
   - 缺失或同名冲突时查阅 `.dependency/.jdep/` 下的 `aliases.json`、`conflicts.json`、`manifest.json`。

---

## 8. 跨平台兼容性与单文件原生构建规范

- **聚合构建布局**：父 POM 聚合 `jdep-maven-ext`（`--release 8`，零依赖 JAR）与 `jdep-cli`（`--release 17`，打包阶段将 `jdep-maven-ext.jar` 拷入 `target/classes/META-INF/jdep/` 后由 `native-maven-plugin` 编入原生二进制）。
- **GraalVM Native Image**：
  - GraalVM CE 25，支持 `-DskipNative` 快速调试；
  - 必须保留 `-H:-ParseRuntimeOptions`，防止启动器拦截用户通过 `-mvn` 传入的 `-D*`/`-X*`；
  - `META-INF/native-image/io.jdep/jdep/reachability-metadata.json` 注册 Jackson、Vineflower 与内嵌扩展资源 `META-INF/jdep/jdep-maven-ext.jar`；`picocli-codegen` 自动维护 CLI 反射。
- **跨平台文件系统**：
  - 统一规范化绝对路径；`Fs.deleteRecursive` 不跟随符号链接深入删除，删除前清除只读属性兼容 Windows；
  - 符号链接支持 macOS/Linux Symlink 与 Windows Symlink / Junction 回退；Maven 启动钩子分平台支持 `~/.mavenrc` 与 `%USERPROFILE%\mavenrc_pre.bat`。
- **Windows 原生发布**：`.github/workflows/release-windows.yml` 在 `windows-latest` 上使用 GraalVM CE 25 构建 x64 原生可执行文件，生成独立 `.exe`、ZIP 和 LF 校验文件并上传 GitHub Release。该流程验证构建、打包、启动冒烟与附件回下载，不替代 Windows 全链路实机验收。

---

## 9. 验收场景

- 用公开 Maven 依赖验证同步、源码查找、状态查询和清理。
- 核对自定义 Git Hook、相反的忽略规则和卸载后的配置。
- 比较本地快速解析和 Maven 解析的有序依赖清单。复杂模型可用 `--strict-maven` 核对。
- 验证 Maven 开发构建的自动同步和部署、CI、离线场景的触发规则。
