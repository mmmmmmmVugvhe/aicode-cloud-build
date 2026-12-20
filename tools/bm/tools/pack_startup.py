#!/usr/bin/env python3
"""整包真机冷启动验收工具：组装 → 签名 → 安装 → 冷启动验收。

链路（沿用 2026-11-23 那轮真机验收，见 40_bm构建器/开发日记.md §4.11）：

  pack    以已配套的测试底包（资源 + manifest）为基础，UTF-16 等长替换 manifest
          里的包名，剔除底包原 classes*.dex，按 classes.dex..classesN.dex 连续
          编号写入新 dex（bmdex 打头，d8 垫后）；用 bmdex.veridex 做逐 dex
          结构校验 + 跨 dex 类定义查重；再调 bmsign.sign_apk_file 签
          v1+对齐+v2/v3。
  verify  pm install -r -g 后核对安装产物 sha256；am start -W 两次冷启动；
          判据 = MainActivity 出现 am_on_resume_call（logcat -b events）、
          启动后 6 秒 PID 不变、crash buffer 无新增；前后核对正式包
          com.wb.api 与 com.wb.api.slimtest 的 versionCode/lastUpdateTime 未变；
          结束清理远端临时文件。

安全边界（硬编码，参数无法绕过）：
  - 目标安装包名拒绝 com.wb.api / com.wb.api.slimtest（正式包与共存测试包）。
  - 安装前若目标包已存在（pm path 非空）则拒绝覆盖，需先手动卸载。
  - keystore 口令只从环境变量读（--pass-env 指定变量名），不落参数、不打印。

已知坑（判据据此设计，勿改回）：
  - 首次冷启动可能被 POST_NOTIFICATIONS 系统弹窗接管，am start -W 的
    TotalTime 会记到 permissioncontroller 上；判据不依赖该值，也不依赖
    topResumedActivity 的瞬时值。
  - dex 文件名必须连续编号，跳号（如 classes2/4/5）会让 DexPathList 停在
    缺号处，后面的 dex 不加载。

用法示例：

  # 组装（纯 bmdex）
  python3 pack_startup.py pack --base-apk res_base.apk \
      --package com.wb.api.bmstart5 --dex out1.dex --dex out2.dex \
      --keystore ks.jks --pass-env BM_SIGN_PASS --out /tmp/test.apk

  # 组装（bmdex + d8 混合）：--dex 顺序即编号顺序，bmdex 的在前
  python3 pack_startup.py pack --base-apk res_base.apk \
      --package com.wb.api.bmstart5 --mode mixed \
      --dex bmdex.dex --dex d8_part1.dex --dex d8_part2.dex \
      --keystore ks.jks --out /tmp/test.apk

  # 真机验收（默认 adb 入口 /root/adb5555）
  python3 pack_startup.py verify --apk /tmp/test.apk \
      --package com.wb.api.bmstart5

  # 只看将要执行的步骤，不装机器
  python3 pack_startup.py verify --apk /tmp/test.apk --package com.wb.api.bmstart5 --dry-run
"""

import argparse
import hashlib
import os
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import time
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
BM_ROOT = HERE.parent          # 40_bm构建器
sys.path.insert(0, str(BM_ROOT))

FORBIDDEN_PACKAGES = ("com.wb.api", "com.wb.api.slimtest")
GUARD_PACKAGES = ("com.wb.api", "com.wb.api.slimtest")
DEFAULT_ADB = "/root/adb5555"
REMOTE_DIR = "/data/local/tmp"


def die(msg):
    print(f"FAIL: {msg}", file=sys.stderr)
    sys.exit(1)


def info(msg):
    print(msg)


def check_package_allowed(pkg):
    # 只精确匹配两个包名；com.wb.api.bmstartN 这类测试包名是允许的
    if pkg in FORBIDDEN_PACKAGES:
        die(f"目标包名 {pkg} 是正式包/共存测试包，拒绝操作")
    if not re.fullmatch(r"[A-Za-z][A-Za-z0-9_.]*", pkg):
        die(f"包名不合法：{pkg}")


# ─────────────────────────── 组装 ───────────────────────────


def read_manifest(base_apk):
    with zipfile.ZipFile(base_apk) as z:
        return z.read("AndroidManifest.xml")


def replace_utf16_equal(data, old, new):
    """在二进制 AXML 里做 UTF-16 等长替换，返回 (新数据, 替换次数)。"""
    if len(old) != len(new):
        raise ValueError(
            f"UTF-16 等长替换要求新旧字符串码元数相同：{old!r}({len(old)}) != {new!r}({len(new)})")
    ob, nb = old.encode("utf-16-le"), new.encode("utf-16-le")
    assert len(ob) == len(nb)
    n = data.count(ob)
    if n == 0:
        raise ValueError(f"manifest 里没找到字符串 {old!r}")
    return data.replace(ob, nb), n


def dex_defined_classes(data, strict=False):
    """解析 dex 头 + class_defs，返回本 dex 定义的类 descriptor 集合。

    strict=True 时先跑 bmdex.veridex 全量结构校验——只对 bmdex 产物开；
    d8 的 039 格式 map 对齐等与 veridex 的严格断言不兼容（真机可正常加载）。
    """
    if len(data) < 112 or data[:4] != b"dex\n":
        raise ValueError("不是合法 dex 文件（magic 错误）")
    if strict:
        from bmdex import veridex
        dx, errs = veridex.verify(data)
        if errs:
            raise ValueError(f"veridex 结构校验失败（{len(errs)} 处）：{errs[:5]}")
        strs, type_str, class_defs = dx.strs, dx.type_str, dx.class_defs
    else:
        strings_size, strings_off = struct.unpack_from("<II", data, 56)
        types_size, types_off = struct.unpack_from("<II", data, 64)
        classes_size, classes_off = struct.unpack_from("<II", data, 96)
        strs, type_str, class_defs = [], [], []
        for i in range(strings_size):
            off = struct.unpack_from("<I", data, strings_off + i * 4)[0]
            n = 0
            shift = 0
            while True:
                b = data[off]
                off += 1
                n |= (b & 0x7F) << shift
                shift += 7
                if not b & 0x80:
                    break
            end = data.index(b"\x00", off)
            strs.append(data[off:end])
        for i in range(types_size):
            type_str.append(struct.unpack_from("<I", data, types_off + i * 4)[0])
        for i in range(classes_size):
            class_defs.append(dict(class_idx=struct.unpack_from(
                "<I", data, classes_off + i * 32)[0]))
    out = {}
    for cd in class_defs:
        raw = strs[type_str[cd["class_idx"]]]
        out[raw.decode("utf-8", "replace")] = None
    return out, class_defs


def _entry_layout(path):
    """返回 {文件名: (method, 数据区起始偏移)}。偏移从 local header 实际解析。"""
    layout = {}
    with open(path, "rb") as f, zipfile.ZipFile(path) as z:
        for i in z.infolist():
            f.seek(i.header_offset)
            hdr = f.read(30)
            if hdr[:4] != b"PK\x03\x04":
                raise ValueError(f"local header 标记错误：{i.filename}")
            nlen, elen = struct.unpack_from("<HH", hdr, 26)
            layout[i.filename] = (i.compress_type, i.header_offset + 30 + nlen + elen)
    return layout


def assert_apk_structure(apk, base, dex_names, stage="", check_alignment=True):
    """安装前结构断言，失败即 die：
    - resources.arsc 必须 STORED 且（签名后）数据区 4 字节对齐（targetSdk>=30 硬要求）；
    - .so 压缩方式必须与底包一致；原 STORED 的 .so 必须 STORED 且（签名后）4096 对齐；
    - dex 编号必须连续（classes.dex..classesN.dex，无缺号）。

    对齐由 bmsign.align_zip 在签名阶段完成，所以组装初稿只查压缩方式与 dex 编号
    （check_alignment=False），对齐断言只在签名产物上跑。"""
    lay = _entry_layout(apk)
    base_lay = _entry_layout(base)

    if "resources.arsc" not in lay:
        die(f"[{stage}] 包里没有 resources.arsc")
    m, off = lay["resources.arsc"]
    if m != 0:
        die(f"[{stage}] resources.arsc 必须 STORED：compress_type={m}")
    if check_alignment and off % 4 != 0:
        die(f"[{stage}] resources.arsc 数据区必须 4 字节对齐：data_off={off}（%4={off % 4}）")
    info(f"[{stage}] resources.arsc: STORED, data_off={off}"
         + (f"（%4=0）" if check_alignment else "（对齐待签名阶段断言）"))

    for name, (m, off) in sorted(lay.items()):
        if not name.endswith(".so"):
            continue
        bm = base_lay.get(name)
        if bm is None:
            info(f"[{stage}] 新增 .so {name}: method={m}（底包无此条目）")
        elif m != bm[0]:
            die(f"[{stage}] .so {name} 压缩方式与底包不一致：{bm[0]} -> {m}")
        if m == 0:
            if check_alignment and off % 4096 != 0:
                die(f"[{stage}] STORED 的 .so {name} 必须 4096 对齐：data_off={off}")
            info(f"[{stage}] .so {name}: STORED, data_off={off}"
                 + (f"（%4096=0）" if check_alignment else "（对齐待签名阶段断言）"))
        else:
            info(f"[{stage}] .so {name}: DEFLATED（与底包一致）")

    have = {n for n in lay if re.fullmatch(r"classes\d*\.dex", n)}
    expect = set(dex_names)
    if have != expect:
        die(f"[{stage}] dex 集合不连续/不匹配：有 {sorted(have)}，应为 {sorted(expect)}")
    # classes.dex 即 1 号，classesN.dex 是 N 号；要求 1..N 连续无缺号
    idxs = sorted(1 if n == "classes.dex" else int(n[len("classes"):-len(".dex")])
                 for n in have)
    if idxs != list(range(1, len(idxs) + 1)):
        die(f"[{stage}] dex 编号不连续：{idxs}（跳号会让 DexPathList 停在缺号处）")
    info(f"[{stage}] dex 编号连续：{len(idxs)} 个（classes.dex..classes{idxs[-1]}.dex）")


def cmd_pack(a):
    check_package_allowed(a.package)
    base = Path(a.base_apk)
    if not base.exists():
        die(f"底包不存在：{base}")
    if not a.dex:
        die("至少提供一个 --dex")
    if a.mode == "full-bmdex" and a.d8_dex:
        die("模式 full-bmdex 不接受 --d8-dex（那是 mixed 模式用的）")
    if a.mode == "mixed" and not (a.dex and a.d8_dex):
        die("模式 mixed 要求 --dex（bmdex）与 --d8-dex（d8）都至少一个")

    ordered = [(Path(p), "bmdex") for p in a.dex]
    if a.mode == "mixed":
        ordered += [(Path(p), "d8") for p in a.d8_dex]
    for p, _ in ordered:
        if not p.exists():
            die(f"dex 不存在：{p}")

    manifest = read_manifest(base)
    try:
        manifest, nhits = replace_utf16_equal(manifest, a.rename_from, a.package)
    except ValueError as e:
        die(str(e))
    info(f"manifest 包名替换：{a.rename_from} -> {a.package}（{nhits} 处，UTF-16 等长）")

    # 逐 dex 结构校验 + 跨 dex 类定义查重
    seen = {}
    for i, (p, src) in enumerate(ordered):
        data = p.read_bytes()
        try:
            classes, _cds = dex_defined_classes(data, strict=(src == "bmdex"))
        except ValueError as e:
            die(f"{p}：{e}")
        dup = set(classes) & set(seen)
        if dup:
            die(f"{p}（{src}）与前面的 dex 类定义重复：{sorted(dup)[:5]}")
        for c in classes:
            seen[c] = f"{p.name}({src})"
        info(f"  [{i}] {p.name}({src}) 通过，定义 {len(classes)} 类")
    info(f"跨 dex 类定义查重通过：共 {len(seen)} 类，无重复")

    names = []
    for i in range(len(ordered)):
        names.append("classes.dex" if i == 0 else f"classes{i + 1}.dex")

    if a.dry_run:
        info(f"[dry-run] 将从 {base} 剔除原 classes*.dex，写入：")
        for (p, src), name in zip(ordered, names):
            info(f"[dry-run]   {name} <- {p}（{src}，{p.stat().st_size} 字节）")
        info("[dry-run] 签名与输出跳过")
        return 0

    out = Path(a.out or "packed-unsigned.apk")
    tmp = out.with_suffix(".tmp")
    with zipfile.ZipFile(base) as zin, \
            zipfile.ZipFile(tmp, "w") as zout:
        for item in zin.infolist():
            if re.fullmatch(r"classes\d*\.dex", item.filename):
                continue
            if item.filename == "AndroidManifest.xml":
                continue  # 后面统一写入替换过包名的版本
            # 逐条目显式沿用底包的压缩方式：STORED 保持 STORED，DEFLATED 保持
            # DEFLATED。不能靠 zf.compression 默认值——resources.arsc 被压缩后
            # targetSdk>=30 直接 INSTALL_PARSE_FAILED。
            zi = zipfile.ZipInfo(item.filename, date_time=item.date_time)
            zi.compress_type = item.compress_type
            zi.external_attr = item.external_attr
            zi.internal_attr = item.internal_attr
            zi.create_system = item.create_system
            zout.writestr(zi, zin.read(item.filename))
        zout.writestr("AndroidManifest.xml", manifest)
        for (p, _), name in zip(ordered, names):
            zout.write(p, name)
    # 组装后先对未签名初稿断言一遍：压缩方式与 dex 编号不能被改坏
    # （对齐此时还没做，check_alignment=False）
    assert_apk_structure(tmp, base, names, stage="组装初稿", check_alignment=False)
    os.replace(tmp, out)
    info(f"组装完成（未签名初稿）：{out}")

    if not a.keystore:
        die("需要 --keystore 才能出可安装包（或加 --dry-run 只做组装校验）")
    pw = os.environ.get(a.pass_env)
    if not pw:
        die(f"环境变量 {a.pass_env} 未设置（keystore 口令只从环境变量读，不打印）")
    from bmsign import sign_apk_file
    sign_apk_file(str(out), a.keystore, pw, min_sdk=a.min_sdk)
    # 签名/对齐会重写 zip，最终产物再断言一遍（对齐在 align_zip 里做）
    assert_apk_structure(out, base, names, stage="签名产物")
    h = hashlib.sha256(out.read_bytes()).hexdigest()
    info(f"签名完成：{out}")
    info(f"sha256 = {h}")
    info(f"目标包名：{a.package}（共 {len(ordered)} 个 dex：{', '.join(names)}）")
    return 0


# ─────────────────────────── 真机验收 ───────────────────────────


def sh(adb, *args, check=True):
    r = subprocess.run([adb, *args], capture_output=True, text=True, timeout=120)
    if check and r.returncode != 0:
        die(f"命令失败：adb {' '.join(args)}\n{r.stdout}{r.stderr}")
    return r.stdout.strip()


def guard_state(adb, pkg):
    out = sh(adb, "shell", "dumpsys", "package", pkg, check=False)
    vc = re.search(r"versionCode=(\d+)", out)
    lut = re.search(r"lastUpdateTime=([\d\-: ]+)", out)
    if not vc or not lut:
        return None
    return (vc.group(1), lut.group(1))


def cmd_verify(a):
    check_package_allowed(a.package)
    adb = a.adb
    apk = Path(a.apk)
    if not apk.exists():
        die(f"APK 不存在：{apk}")
    if not os.access(adb, os.X_OK):
        die(f"adb 入口不可执行：{adb}（默认 {DEFAULT_ADB}）")

    state = subprocess.run([adb, "get-state"], capture_output=True, text=True)
    if state.stdout.strip() != "device":
        die(f"设备未连接：{state.stdout.strip() or state.stderr.strip()}")

    # 安全：目标包必须不存在
    existing = sh(adb, "shell", "pm", "path", a.package, check=False)
    if existing:
        die(f"目标包 {a.package} 已安装，拒绝覆盖（先手动卸载）：{existing}")

    local_sha = hashlib.sha256(apk.read_bytes()).hexdigest()
    guards_before = {p: guard_state(adb, p) for p in GUARD_PACKAGES}
    for p in GUARD_PACKAGES:
        info(f"守卫包 {p}：versionCode/lastUpdateTime = {guards_before[p]}")

    remote = f"{REMOTE_DIR}/{a.package}-{int(time.time())}.apk"

    steps = [
        ("push", ["push", str(apk), remote]),
        ("install", ["shell", "pm", "install", "-r", "-g", remote]),
        ("sha256", ["shell", "sha256sum", f"$({ 'pm path ' + a.package } | cut -d: -f2)"]),
        ("cold start x2", ["shell", "am", "start", "-W", "-n", f"{a.package}/.MainActivity"]),
        ("onResume/PID/crash", ["logcat/events 检查"]),
        ("guards after", ["dumpsys package 两个守卫包"]),
        ("cleanup", ["shell", "rm", "-f", remote]),
    ]
    if a.dry_run:
        info(f"[dry-run] 本地 APK sha256 = {local_sha}")
        for name, cmd in steps:
            info(f"[dry-run] {name}: {cmd}")
        return 0

    info(f"push -> {remote}")
    sh(adb, "push", str(apk), remote)
    info("pm install -r -g ...")
    install_out = sh(adb, "shell", "pm", "install", "-r", "-g", remote)
    if "Success" not in install_out:
        die(f"安装失败：{install_out}")

    device_path = sh(adb, "shell", "pm", "path", a.package).split(":", 1)[1]
    dev_sha = sh(adb, "shell", "sha256sum", device_path).split()[0]
    if dev_sha != local_sha:
        die(f"安装产物 sha256 不一致：本地 {local_sha} != 设备 {dev_sha}")
    info(f"安装产物 sha256 一致：{dev_sha}")

    # 清空相关日志缓冲，避免旧记录污染判据
    sh(adb, "logcat", "-c")
    sh(adb, "logcat", "-b", "events", "-c")
    sh(adb, "logcat", "-b", "crash", "-c")

    ok_all = True
    for i in (1, 2):
        if i == 2:
            sh(adb, "shell", "am", "force-stop", a.package)
            time.sleep(1)
        r = subprocess.run([adb, "shell", "am", "start", "-W", "-n",
                            f"{a.package}/.MainActivity"],
                           capture_output=True, text=True, timeout=60)
        out = r.stdout
        total = re.search(r"TotalTime[:\s]+(\d+)", out)
        status = re.search(r"Status[:\s]+(\d+)", out)
        # TotalTime 可能被 POST_NOTIFICATIONS 弹窗记到 permissioncontroller，只记录不作判据
        info(f"冷启动 #{i}: Status={status.group(1) if status else '?'} "
             f"TotalTime={total.group(1) if total else '?'} ms（仅参考）")
        if not status or status.group(1) != "1":
            ok_all = False
            info(f"  启动 Status 异常：{out.strip()[:200]}")
        pid = sh(adb, "shell", "pidof", a.package, check=False)
        if not pid:
            die(f"冷启动 #{i} 后进程不存在")
        time.sleep(6)
        pid2 = sh(adb, "shell", "pidof", a.package, check=False)
        if pid != pid2 or not pid2:
            ok_all = False
            info(f"  FAIL 6 秒 PID 变化：{pid} -> {pid2}")
        else:
            info(f"  PID {pid} 稳定 6 秒")

    # 判据：MainActivity 的 onResume 事件（不依赖 topResumedActivity 瞬时值）
    ev = sh(adb, "logcat", "-b", "events", "-d", check=False)
    resumes = [l for l in ev.splitlines()
               if "am_on_resume_call" in l and a.package in l and "MainActivity" in l]
    if len(resumes) < 2:
        ok_all = False
        info(f"FAIL onResume 事件不足（{len(resumes)}/2）：{resumes[:3]}")
    else:
        info(f"MainActivity onResume 事件 {len(resumes)} 次（两次冷启动均到前台）")

    crash = sh(adb, "logcat", "-b", "crash", "-d", check=False)
    if a.package in crash:
        ok_all = False
        info(f"FAIL crash buffer 有 {a.package} 记录：\n{crash[:800]}")
    else:
        info("crash buffer 无目标包记录")

    guards_after = {p: guard_state(adb, p) for p in GUARD_PACKAGES}
    for p in GUARD_PACKAGES:
        if guards_after[p] != guards_before[p]:
            ok_all = False
            info(f"FAIL 守卫包 {p} 状态变化：{guards_before[p]} -> {guards_after[p]}")
        else:
            info(f"守卫包 {p} 未被触碰：{guards_after[p]}")

    sh(adb, "shell", "rm", "-f", remote)
    info(f"已清理远端临时文件：{remote}")

    if not ok_all:
        die("验收未通过（见上方 FAIL 行）")
    info("验收通过：onResume×2 + PID 稳定 + 无 crash + 守卫包未变 + sha256 一致")
    return 0


def main(argv=None):
    ap = argparse.ArgumentParser(
        description="整包真机冷启动验收工具（组装/签名/验收）",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog=__doc__.split("用法示例")[0])
    sub = ap.add_subparsers(dest="cmd", required=True)

    p = sub.add_parser("pack", help="组装并签名 APK")
    p.add_argument("--base-apk", required=True, help="已配套测试底包（资源+manifest）")
    p.add_argument("--package", required=True, help="新目标包名（等 UTF-16 长度）")
    p.add_argument("--rename-from", required=True,
                   help="底包 manifest 里的原包名（等长替换成 --package）")
    p.add_argument("--dex", action="append", default=[],
                   help="bmdex 产出的 dex，按编号顺序（bmdex 打头），可多次")
    p.add_argument("--d8-dex", action="append", default=[],
                   help="d8 产出的 dex，垫在 bmdex 之后，可多次（仅 mixed 模式）")
    p.add_argument("--mode", choices=["full-bmdex", "mixed"], default="full-bmdex")
    p.add_argument("--keystore", help="keystore 路径（dry-run 可省）")
    p.add_argument("--pass-env", default="BM_SIGN_PASS",
                   help="keystore 口令所在环境变量名（默认 BM_SIGN_PASS；口令不进参数不打印）")
    p.add_argument("--out", default="/tmp/packed-signed.apk")
    p.add_argument("--min-sdk", type=int, default=24)
    p.add_argument("--dry-run", action="store_true", help="只做校验与计划输出，不产包")
    p.set_defaults(fn=cmd_pack)

    v = sub.add_parser("verify", help="真机安装 + 冷启动验收")
    v.add_argument("--apk", required=True)
    v.add_argument("--package", required=True)
    v.add_argument("--adb", default=DEFAULT_ADB,
                   help=f"adb 入口（默认 {DEFAULT_ADB}）")
    v.add_argument("--dry-run", action="store_true", help="只打印计划，不装机")
    v.set_defaults(fn=cmd_verify)

    a = ap.parse_args(argv)
    return a.fn(a)


if __name__ == "__main__":
    sys.exit(main())
