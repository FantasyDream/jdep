# JDep

[简体中文](README.md)

JDep gives AI coding agents a file-based view of the Java dependencies resolved for each Maven module. If a module uses Guava, an agent can open `.dependency/com/google/common/base/Strings.java` directly from that module.

JDep prefers published source JARs and uses Vineflower where source files are missing. Each module gets its own view, and the underlying dependency sources are shared through a local cache. The manifest records resolved coordinates and source provenance.

## Build

From the repository root, run the following with GraalVM Community Edition for JDK 25, Maven 3.8 or newer, and a local C toolchain.

```sh
mvn -B clean verify
```

The build produces `target/jdep` (`target/jdep.exe` on Windows) with the Maven extension embedded. Put the executable on your `PATH`. The native CLI starts without a JVM. If it invokes Maven, Maven uses the JDK required by the project being analyzed.

For a JVM-only build check, run `mvn -B -DskipNative=true clean verify` with JDK 17 or newer.

## Use

Run these commands at the root of a Maven project.

```sh
jdep sync
jdep status
jdep guide
```

`sync` creates the module-level `.dependency/` views. `status` reports which dependency sources are available. `guide` prints instructions you can add to your agent's global configuration. To search the generated sources, point your search tool at the module's `.dependency/` directory.

Run `jdep setup` to enable background sync after supported Maven builds. This configures your Maven startup script and global Git ignore rules. Run `jdep setup --git-hook` from a repository to install checkout and merge hooks for that repository. JDep preserves existing hooks and skips hook installation when the repository uses a custom `core.hooksPath`. Use `jdep doctor` to check setup and `jdep teardown --keep-cache` to remove the integration while retaining cached sources.

JDep currently supports Maven. The Maven extension targets Java 8, and the CLI targets Java 17 before native compilation. Windows x64 native binaries are built and released through GitHub Actions and pass a `jdep --version` smoke test on the Windows runner. End-to-end verification of `mavenrc_pre.bat`, junctions, Git hooks, and the full sync flow on Windows, as well as Linux integration, is still pending. See the [Chinese README](README.md) for command options and the [design notes](docs/design.md) for architecture and cache layout.

## Local diagnostics

Snapshots, logs, and manifests in `JDEP_HOME` (default `~/.jdep`) may contain private dependency coordinates, Maven profile names, and absolute paths. Review them before sharing diagnostic excerpts.

## License

[Apache License 2.0](LICENSE).
