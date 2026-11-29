# 手机上的低干扰构建

用户要求保留现有功能、签名和安装包类型，同时减少手机卡顿。此入口不改全局 Gradle 配置，不安装应用、不重启 AiCode，也不停止其他任务。

## 使用

在本项目容器中先检查，不启动 Gradle：

```sh
python3 scripts/build_phone.py --dry-run
```

条件允许时，仅构建当前 ARM beta 变体：

```sh
python3 scripts/build_phone.py
```

若从 AiCode 的外层执行环境进入现有容器，把整条命令作为一个字符串交给 fastx：

```sh
fastx 'cd /root/workspace/aicode-src-tmp/AiCode-main && python3 scripts/build_phone.py --dry-run'
```

显式版本或专项测试可以传给同一入口，例如：

```sh
python3 scripts/build_phone.py -- :app:assembleArmsoloBeta -PAICODE_VERSION_CODE=1342 -PAICODE_VERSION_NAME=1.3.42
python3 scripts/build_phone.py -- :app:testArmsoloBetaUnitTest --tests '*WorkspacePreviewGeometryTest'
```

默认重建会沿用现有 ARM beta 产物元数据中的版本号和版本名，显式版本参数优先，避免无意退回项目默认旧版本。

## 用户明确要求低内存继续构建时

使用独立的低内存模式，不修改默认限额：

```sh
python3 scripts/build_phone.py --low-memory -- :app:assembleArmsoloBeta -PAICODE_VERSION_CODE=1343 -PAICODE_VERSION_NAME=1.3.43
```

- 启动门槛 1.5GiB，只允许 1 个低容量 CPU，`nice +19`、1 worker。
- 默认 JVM 堆 1GiB、元空间 320MiB、Serial GC；压缩、签名和构建类型不变。
- 若实际观察到 1GiB 堆持续 Full GC，可显式选择 `--low-memory-heap-mib 1280`（要求 2304MiB 可用）或 `1536`（要求 2688MiB 可用）；两档仍为单核、nice 19，并保留持续内存保护。
- 每 3 秒检查系统内存，连续三次低于 512MiB 时，仅停止本轮唯一标记对应的 Gradle 进程并保留缓存。
- 该模式优先保持响应，可能更慢或因 JVM 内存不足失败；不会自动提高限额或停止其他任务。
- 已核验实际 Gradle 进程的 CPU、优先级、堆参数，以及唯一标记可被保护器识别。

## 默认模式的限制

- 启动前检查 `MemAvailable`：不足 3.5GiB 直接退出；不把交换空间当可用内存。
- 构建子进程只允许使用当前可用集合中的两个低容量 CPU；不扩大系统允许的 CPU 集合。
- `nice +15`、1 个 Gradle worker、关闭项目并行；JVM 可见处理器数为 2，GC 工作线程为 1。
- JVM 堆上限 2GiB、元空间上限 512MiB；Kotlin 留在同一个 JVM，避免另起编译守护进程。
- 默认 `--no-daemon`，完成后释放本轮单次 JVM；不会为了释放内存运行全局 `gradle --stop`。
- 对自己新建的子进程尽力设置 `oom_score_adj=500`；不调整其他进程和系统设置。
- 启用构建缓存、配置缓存和 Kotlin 增量编译；不自动执行 `clean`、刷新依赖或强制重算。
- 默认离线使用现有依赖；依赖确实缺失时会报错，不擅自下载或清缓存。
- 拒绝全变体聚合任务、安装/卸载任务及覆盖这些资源限额的选项。
- 同一入口设有项目构建锁，避免自己重复启动两轮；直接运行其他命令不受此锁控制。

这限制的是 JVM 堆、CPU 和启动条件，并不是操作系统级的进程总内存硬上限。编译开始后其他应用仍可能占用内存，因此不能保证在任意后台负载下完全不卡。

## 速度与功能

真正减少重复工作的方式是保留缓存，只构建实际需要的变体和测试。现有源码和版本没有变化时，优先直接复用已验证的 APK，不再编译一次。

本入口不改代码、不关闭 R8、不改签名、不切换成 debug。CPU 限额优先保证手机响应；完整冷编译不承诺更快。本轮没有为了测速再跑一次几十分钟的构建。频繁的完整打包更适合已有电脑或远程构建环境，手机只处理小改动和增量验证。

## ARM 构建工具

本机已验证的 aapt2 缓存在 `~/.cache/aicode-phone-build/aapt2`。脚本可通过 `PHONE_AAPT2` 指向另一个已验证的可执行文件；不自动下载安装。工作区本身可能不可执行，因此不把可执行工具放进工作区。

日志为 `.gradle/phone-build/latest.log`。工作区 FUSE 不支持 `flock`，因此项目专用构建锁放在 `/tmp/aicode-phone-build-<项目路径摘要>.lock`，不会因同目录锁失败而阻止启动。缓存、日志和锁不进入安装包。

## 本次低内存入口核验

- 17 项轻量检查通过，包含真实工作区启动、单核最低优先级、仅终止本轮标记进程、保留无关进程、持续低内存保护，以及 1.25/1.5GiB 堆档独立门槛验证。
- 当前 1343 的实际编译结果以 `.gradle/phone-build/result-1343.json` 与 Gradle 日志为准；脚本测试通过不等于 APK 已构建。

## 初次默认入口核验（1342）

- 低资源入口的 8 项轻量测试通过，含真实子进程 CPU/优先级验证、父进程保持不变、低内存拦截、版本参数保留。
- 实际 JVM 接受处理器数、GC 线程和堆限额参数。
- 在约 1.9GiB 可用内存下，真实入口退出码为 2，未启动 Gradle。
- 既有 1.3.42（1342）APK 保持不变：`dc10757223015086db4970e6af5aecda31d7862124f8c785256f65c7f0ffc2e3`。
- 该 APK 来自此前已成功的构建；三类原生专项单测合计 20 项通过。本次优化没有重新编译它。
