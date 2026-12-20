# Android 36 资源工具链（resource_toolchain）

## 结论

- 本机所有 arm64 AAPT2 都是 `2.19`（`/usr/bin/aapt2` 2.19-debian 等），对 Android 36 `android.jar`：`compile` 成功，`link` 失败（`LoadedArsc.cpp:94 RES_TABLE_TYPE_TYPE entry offsets overlap actual entry data` / `Failed to load resources table in APK android.jar`）。
- 官方 AAPT2 8.9.3 仅发布 x86-64（`com.android.tools.build:aapt2:8.9.3-12782657:linux`，ELF machine 62，sha256 `9fa58e01…d2081`，与 `aicode_beta_sources.json` 中 executable_sha256 一致）。
- 已在**项目内**部署 aarch64 静态 `qemu-x86_64` 10.2.1 + 最小 x86-64 glibc/libgcc rootfs + 官方 8.9.3 aapt2，可真实完成 Android 36 最小资源 `compile` + `link`（未改系统目录、无全局安装、未降低语义）。
- AiCode armsoloBeta：4 个源码资源目录（app main/beta、terminal-view、generated resValues）真实 `compile` 全部 rc=0；用官方已经合并的 156 个 `.flat` 直接 `link` 失败，原因是缺少依赖库资源（`abc_*` 等，来自 AAR，官方 Gradle 中间目录里未包含其 flat），完整 armsoloBeta link 未达成。

## 目录

- `android36_aapt2.py`：封装（校验哈希、把二进制暂存到 `/tmp/bm-resource-toolchain` 并 chmod 755，然后 `qemu-x86_64 -L vendor/x86root <aapt2>`）。
- `vendor/aapt2-8.9.3/aapt2`：官方 8.9.3 二进制（x86-64）。
- `vendor/qemu-x86_64/usr/bin/qemu-x86_64`：Ubuntu 26.04 `qemu-user 1:10.2.1+ds-1ubuntu3` 包内静态 aarch64 可执行文件。
- `vendor/x86root/`：从 Ubuntu amd64 `libc6 2.43-2ubuntu2`、`libgcc-s1 16-20260322-1ubuntu1` deb 提取的 `ld-linux-x86-64.so.2`、`libc/libm/libdl/libpthread/librt/libgcc_s` 实体文件（工作区不放符号链接）。
- `fixtures/min36/`：最小 Android 36 资源夹具（AndroidManifest.xml + res/values/strings.xml）。
- `evidence/`：可复跑命令的真实输出与产物（`unittest_output.txt`、`repro_2_19_and_vendor_check.txt`、`min36/`、`armsoloBeta/`）。
- `provenance.json`：来源 URL、原包/二进制 SHA256、版本输出。
- `SHA256SUMS.txt`：本模块全部文件哈希。
- `../tests/test_resource_toolchain.py`：4 项回归测试。

## 工作区执行位限制

工作区 FUSE 挂载不保留可执行位（写入后为 `660`，`chmod +x` 不生效），直接执行 vendor 内二进制报 `Permission denied`。`android36_aapt2.py` 会在运行时把 qemu 与 aapt2 复制到 `/tmp/bm-resource-toolchain/` 并 `chmod 755` 后调用，源文件哈希保持不变。

## 复现命令

```sh
cd ~/workspace/40_bm构建器/resource_toolchain
python3 android36_aapt2.py check
python3 android36_aapt2.py version
# 最小闭环（等价于 evidence/min36/run 里的命令）
python3 - <<'EOF'
from pathlib import Path
from resource_toolchain import android36_aapt2 as rt
rt.compile_dir(Path('fixtures/min36/res'), Path('evidence/min36/compiled.zip'))
rt.link(manifest=Path('fixtures/min36/AndroidManifest.xml'),
        android_jar=Path('/root/workspace/aicode-src-tmp/android-sdk/platforms/android-36/android.jar'),
        inputs=[Path('evidence/min36/compiled.zip')],
        output=Path('evidence/min36/out.apk'), java_dir=Path('evidence/min36/gen'))
EOF
cd ~/workspace/40_bm构建器 && python3 -m unittest tests.test_resource_toolchain -v
```

## 真实证据（详见 evidence/）

1. 本机 2.19 复现（`evidence/repro_2_19_and_vendor_check.txt`）：
   - `/usr/bin/aapt2 version` → `2.19-debian`，sha256 `6c903616…c26c`
   - compile rc=0；link rc=1：`RES_TABLE_TYPE_TYPE entry offsets overlap actual entry data`、`Failed to load resources table in APK .../android-36/android.jar`、`error: failed to load include path ...`
2. 官方 8.9.3 via QEMU（`evidence/min36/`）：
   - `version` → `Android Asset Packaging Tool (aapt) 2.19-12782657`（对应 AGP 8.9.3 构建号 12782657）
   - compile rc=0 → `evidence/min36/compiled.zip` sha256 `34b519bb…f536`
   - link rc=0 → `evidence/min36/out.apk` sha256 `534f0214…ff11`，包含 `AndroidManifest.xml`、`resources.arsc`；R.java 生成 `package probe.rt;` 与 `app_name=0x7f010000`
   - `dump badging`：`package: name='probe.rt' ... compileSdkVersion='36'`、`application-label:'Probe'`
   - `dump resources`：`type string id=01 entryCount=1 resource 0x7f010000 string/app_name () "Probe"`
   - 与 2.19 对照：同一 fixture 两者 compile 均 rc=0，但 zip 哈希不同（8.9.3 `34b519bb…f536` vs 2.19 `15b9c779…2177`），且解出的 `values_strings.arsc.flat` 负载哈希也不同（8.9.3 `06e60865…8761` vs 2.19 `69e96415…2311`，见 `evidence/compare_2_19_vs_8_9_3.txt`），未做逐字段等价证明；2.19 无法 link Android 36，8.9.3 可 link。
3. AiCode armsoloBeta（`evidence/armsoloBeta/`）：
   - 源码资源 compile 全部 rc=0：`compiled_main.zip`（51 文件源目录，788528 字节，sha256 `da413ee5…0204`）、`compiled_beta.zip`（`5b0f6836…46f2`）、`compiled_terminalview.zip`（`8807166d…a9e4`）、`compiled_gen_resvalues.zip`（`8739c76e…6d85`）。
   - 直接 link 官方 156 个 merged flat（`mergeArmsoloBetaResources/*.flat` + 官方 merged manifest + android-36 android.jar）rc=1：`values.xml:2931+ error: resource layout/abc_alert_dialog_material ... not found`（依赖库 AAR 资源未包含在该中间目录），完整 armsoloBeta link 未完成（见 `link_attempt.log`）。
   - 对照：官方 Gradle 产物 `app/build/intermediates/linked_resources_binary_format/armsoloBeta/processArmsoloBetaResources/linked-resources-binary-format-armsoloBeta.ap_`（2315977 字节，415 文件，resources.arsc 1856224 字节，package `com.aicode.beta` vc1384）可由本工具链 QEMU 8.9.3 正常 `dump badging`（26091 行 dump resources），说明该官方产物可读；但未从源码重新生成同等 AP_。

## 测试

`cd ~/workspace/40_bm构建器 && python3 -m unittest tests.test_resource_toolchain -v` → 4 tests OK（7.088s）：
- `test_vendor_hashes_and_official_version`：校验 vendor 二进制 sha256 与 `2.19-12782657`
- `test_min36_compile_and_link_with_official_8_9_3`：真实 compile+link、APK 内容、R.java、dump badging
- `test_local_aapt2_2_19_cannot_link_android_36`：真实复现本机 2.19 link 失败且不生成 APK
- `test_aicode_armsolo_source_resources_compile`：真实 compile AiCode 三个源码 res 目录并校验 zip

## armsoloBeta 完整资源 link（2026-12-16 最终验证）

- 输入来源：`app/build/intermediates/incremental/armsoloBeta/mergeArmsoloBetaResources/merger.xml`
  发现 60 个有 res 的 AAR 与 app main/beta、terminal-view 模块及 generated resValues 目录；
  依赖库清单（含无 res 的 AAR，如 `dev.rikka.shizuku:provider:13.1.5`）从
  `app/build/outputs/logs/manifest-merger-armsolo-beta-report.txt` 的 MERGED 行读取，
  按原顺序传给官方 manifest-merger；`.ts`/Gradle 配置 `packaging.jniLibs.useLegacyPackaging = true`
  时给合并清单注入 `android:extractNativeLibs="true"`。未把官方 merged flat/linked ap_ 作为输入。
- 最终命令（最后一次代码修改后执行）：
  `python3 -m unittest tests.test_agent_resources tests.test_resource_toolchain -v` → 9 tests OK（20.697s，exit 0）；
  `python3` 调用 `resource_toolchain.armsolo_beta.run_armsolo_beta_link(version_code=1384, version_name="1.3.84")`
  并把 `compare_with_official` 结果写 `evidence/armsolo_beta_full_link/report.json`。
- 结果：link 耗时 58.493s（含 compare 总 65.928s）；`linked.ap_` 2,327,549 字节、415 ZIP 条目、413 个 res 条目；
  package `com.aicode.beta` vc1384 vn1.3.84 compileSdk 36；R.java 关键字段（string/styleable/attr/id/drawable/
  app_name/Widget）全部存在；`dump badging` 130=130 行且完全一致（含 shizuku 权限与 extractNativeLibs）。
- 对照官方 `linked-resources-binary-format-armsoloBeta.ap_`（2026-12-12 10:32）：条目集合一致、0 缺失；
  多 24 个 `string/*`（chat_mention_* 3 个、settings_token_stats_* 21 个）、4 个 string 值不同，
  `resources.arsc` 1,867,928 vs 1,856,224 字节。
- 归因（`evidence/armsolo_beta_full_link/baseline_attribution.txt`）：当前源码
  `app/src/main/res/values/strings.xml` 与 `values-en/strings.xml` 包含这 24 个名字；
  官方 armsoloBeta 中间产物（2026-12-12）相对当前源码缺这 24 个且 4 个 string 值不同；
  官方 armsoloRelease 合并产物（2026-12-13）与当前源码 0 缺失、0 值变更。
  因此差异来自官方 armsoloBeta 基线陈旧，不是资源收集偏差；与旧基线逐字相等未能达成，
  `compare_with_official.accepted` 仍为 false（仅因旧基线差异），由用户/验收方判定。
- 其余：`manifest-merger-report.txt` 内容为 `Manifest merger executed successfully`；
  `/tmp/resproto` 仍是旧临时目录（`proto.py`、`merged_manifest.xml`、`out/aNNN.zip`），本次未修改。

## 同源资源等价验收（2026-12-16，evidence/same_baseline/）

- 重新运行同源官方资源任务：`gradlew --offline --no-configuration-cache -Pandroid.aapt2FromMavenOverride=/root/.cache/aicode-phone-build/aapt2 -PAICODE_VERSION_CODE=1384 -PAICODE_VERSION_NAME=1.3.84 :app:mergeArmsoloBetaResources :app:processArmsoloBetaResources --rerun`（JDK 17），exit 0，BUILD SUCCESSFUL 1m54s；官方输出为 proto 格式 `linked-resources-proto-format-armsoloBeta.ap_`（sha256 `e42d3050…ffeea`），经 `aapt2 convert --output-format binary` 转成只读参照 `official_same_source_binary.ap_`（`4372ba32…885f7`）。
- 与 BM `evidence/armsolo_beta_full_link/linked.ap_` 对比（`same_source_report.json` / `.txt`）：ZIP 条目 415=415 完全一致；资源 4016=4016，0 缺失、0 多余、0 值差异；`dump badging` 130 行完全一致；合并 manifest 规范 XML 一致、AP_ 内编译 manifest `dump xmltree` 413 行完全一致（纯文本字节因属性换行/顺序不同，非语义差异）；`compare_with_official.accepted=true`。旧基线 24 个 string + 4 个值差异已由同源官方结果消除，无未解释的二进制资源差异。
- 剩余 R.java 范围差异（未修改 BM 实现）：官方 AGP 使用非传递 R，`com.aicode.R` 仅含应用自有资源 2457 个字段，BM 单次 aapt2 link 生成传递 R 4012 字段（官方字段 0 缺失、0 值差异，BM 多 1555 个依赖符号/10 个类）；官方 R.jar 有 110 个包，BM java 输出 63 个（47 个官方包无对应 BM R.java）；重叠 63 包中官方库 R 有 550 个符号缺失（如 `androidx.appcompat.R$styleable.ActionBar_*`，因 BM 把主 R.java 复制到库包而非按库生成非传递 R），0 值差异，多出 29862 个字段。若验收要求库级 R.java 完全同构，需改为按库生成非传递 R。
- 测试：`python3 -m unittest tests.test_agent_resources tests.test_resource_toolchain -v` → 9 tests OK（21.895s，exit 0），输出在 `evidence/same_baseline/unittest_same_baseline.txt`。

## 仍未验证

- QEMU 为 x86-64 模拟（非 arm64 原生），BM 完整 AiCode link 单次耗时约 58.5s；多次稳定性未验证。
- 2.19 与 8.9.3 compile 的 `.flat` 负载字节不同（哈希见上），未逐字段反编译 `.flat` 做语义等价证明。
- 官方同源任务只跑了 `mergeArmsoloBetaResources` 与 `processArmsoloBetaResources`（proto 输出），未跑完整 `assembleArmsoloBeta`，未将 `resources.pb` 与二进制 arsc 做字节级同构证明；仅经 `aapt2 convert` 后逐资源块比较。
- R.java 库级非传递范围差异如上，尚需修复或由验收方判定是否接受。
