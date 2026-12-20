#!/usr/bin/env python3
"""构建门禁：用设备侧 dexdump 做 DEX 结构校验（不装机）。

ART 在加载时会拒掉结构错误的 dex（class_data direct/virtual 错、方法索引
乱序、payload 未对齐等），表现是 ClassNotFoundException/VerifyError，
很难从构建日志看出来。这个脚本在出包前把每个 dex 丢给设备 dexdump，
出现 `Failure to verify dex file` 直接失败。

用法：
  python3 tools/build_gate.py --dex build/bm/pure.dex [--dex ...]
"""
import argparse
import importlib.util
import os
import subprocess
import sys

ADB = "/root/adb5555"
REMOTE = "/data/local/tmp/bmdex_gate_%d.dex"


def _load_veridex():
    path = os.path.join(
        os.path.dirname(os.path.abspath(__file__)), os.pardir,
        "bmdex", "veridex.py")
    spec = importlib.util.spec_from_file_location("bmdex.veridex", path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def local_verify(path):
    """本地结构门禁（含寄存器字段越界），设备不可用时的兑底。"""
    veridex = _load_veridex()
    with open(path, "rb") as f:
        data = f.read()
    _, errs = veridex.verify(data)
    return errs


def run(cmd, **kw):
    return subprocess.run(cmd, capture_output=True, text=True,
                          encoding="utf-8", errors="replace", **kw)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--dex", action="append", required=True)
    ap.add_argument("--adb", default=ADB)
    a = ap.parse_args()

    rc = 0
    for i, path in enumerate(a.dex):
        errs = local_verify(path)
        if errs:
            print("FAIL %s (本地 veridex)" % path)
            for e in errs[:40]:
                print("  -", e)
            if len(errs) > 40:
                print("  ... 共 %d 处" % len(errs))
            rc = 1
            continue
        if not (os.path.isfile(a.adb) and os.access(a.adb, os.X_OK)):
            print("ok   %s (仅本地 veridex，无 adb)" % path)
            continue
        remote = REMOTE % i
        p = run([a.adb, "push", path, remote])
        if p.returncode != 0:
            print("FAIL push %s: %s" % (path, p.stderr.strip()))
            rc = 1
            continue
        try:
            out = run([a.adb, "shell",
                       "/apex/com.android.art/bin/dexdump %s" % remote],
                      timeout=600)
            text = (out.stdout or "") + (out.stderr or "")
            bad = [l for l in text.splitlines() if "Failure to verify" in l]
            if bad:
                print("FAIL %s" % path)
                for l in bad:
                    print("  " + l.strip())
                rc = 1
            else:
                print("ok   %s" % path)
        finally:
            run([a.adb, "shell", "rm -f %s" % remote])
    return rc


if __name__ == "__main__":
    sys.exit(main())
