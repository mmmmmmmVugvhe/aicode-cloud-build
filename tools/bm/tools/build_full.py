#!/usr/bin/env python3
"""全量自研出包：把一批 class 拆成多个 dex（每 dex 不超上限）并做结构门禁。

为什么要拆：DEX 单文件 type/method/field/proto 上限 65535。本工具按 class
文件体积贪心分组（体积是方法体大小的近似），逐个调用 assemble.build；
若某个 dex 仍超限（build 抛 AsmError）则把该组对半再拆，直到合法。

用法：
  python3 tools/build_full.py --classes DIR [--classes DIR] \
      --outdir /tmp/full_dex [--max-bytes 3000000] [--no-gate]
"""
import argparse
import json
import os
import subprocess
import sys

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
from bmdex.assemble import build, AsmError


def walk(dirs):
    out = []
    for d in dirs:
        for r, _, files in os.walk(d):
            for f in sorted(files):
                if f.endswith(".class"):
                    out.append(os.path.join(r, f))
    return sorted(out)


def group(paths, max_bytes):
    """按「外层类」聚成原子组再贪心装箱。

    Foo.class、Foo$Inner.class、Foo$1.class 必须同 dex：nestmate 私有访问
    放宽和 lambda 目标放宽都是按类内引用做的，跨 dex 会漏放宽，运行时
    IllegalAccessError。按文件名第一个 '$' 作为外层类 key。
    """
    from collections import defaultdict
    units = defaultdict(list)
    for p in paths:
        base = os.path.basename(p).split("$", 1)[0]
        units[(os.path.dirname(p), base)].append(p)
    ordered = [sorted(v) for _, v in sorted(units.items())]
    groups = []
    cur = []
    size = 0
    for unit in ordered:
        s = sum(os.path.getsize(p) for p in unit)
        if cur and size + s > max_bytes:
            groups.append(cur)
            cur, size = [], 0
        cur.extend(unit)
        size += s
    if cur:
        groups.append(cur)
    return groups


def build_one(paths, outdex):
    return build(None, outdex, class_list=paths, class_budget=None, verbose=False)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--classes", action="append", required=True)
    ap.add_argument("--outdir", required=True)
    ap.add_argument("--max-bytes", type=int, default=3_000_000)
    ap.add_argument("--no-gate", action="store_true")
    a = ap.parse_args()

    os.makedirs(a.outdir, exist_ok=True)
    paths = walk(a.classes)
    print("classes:", len(paths), "bytes:", sum(os.path.getsize(p) for p in paths))

    pending = group(paths, a.max_bytes)
    done = []
    idx = 0
    while pending:
        g = pending.pop(0)
        outdex = os.path.join(a.outdir, "classes%d.dex" % (idx + 1))
        try:
            r = build_one(g, outdex)
        except AsmError as e:
            if len(g) == 1:
                raise
            mid = len(g) // 2
            print("split (%s): %d classes -> %d + %d" % (e, len(g), mid, len(g) - mid))
            pending[:0] = [g[:mid], g[mid:]]
            continue
        idx += 1
        r["file"] = outdex
        r["classes_in_dex"] = len(g)
        done.append(r)
        print("%s  classes=%d ok=%d fail=%d ids(m/t/f/p/s)=%d/%d/%d/%d/%d  %.1fKB"
              % (outdex, len(g), r["methods_ok"], r["methods_failed"],
                 r["method_ids"], r["type_ids"], r["field_ids"], r["proto_ids"],
                 r["strings"], r["size"] / 1024))

    with open(os.path.join(a.outdir, "build_full.json"), "w") as f:
        json.dump(done, f, ensure_ascii=False, indent=1)

    if not a.no_gate:
        cmd = [sys.executable,
               os.path.join(os.path.dirname(os.path.abspath(__file__)), "build_gate.py")]
        for r in done:
            cmd += ["--dex", r["file"]]
        p = subprocess.run(cmd)
        if p.returncode != 0:
            print("门禁失败")
            return 1
    print("done:", len(done), "dex")
    return 0


if __name__ == "__main__":
    sys.exit(main())
