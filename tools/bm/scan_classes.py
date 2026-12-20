#!/usr/bin/env python3
"""对一批真实 .class 逐方法跑 bmdex 映射，按异常类型归类统计，用于定位翻译链缺口。

用法：python3 scan_classes.py <classes目录> [样本条数]
"""
import collections
import os
import sys
import traceback

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from bmdex import assemble, classfile as CF, ctx as CX, dexfmt as F, dexassemble as DA
from bmdex.jvm2dalvik import map_method


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        return 2
    root = sys.argv[1]
    sample = int(sys.argv[2]) if len(sys.argv) > 2 else 3

    paths = sorted(assemble._iter_class_files([root]))
    pool = F.Pool()
    stats = collections.Counter()
    samples = collections.defaultdict(list)
    total = ok = fb = 0

    for p in paths:
        c = CF.parse_file(p)
        cname = DA.normalize_class_name(c.name)
        ctx = CX.Bridge(c.cp, pool, c.bootstrap_methods, owner=cname)
        for m in c.methods:
            code = m.attr("Code")
            if code is None:
                continue
            total += 1
            try:
                mc = map_method(code, ctx, m.descriptor,
                                bool(m.access & 0x0008), bool(m.access & 0x0020))
            except Exception as e:  # noqa: BLE001
                key = f"{type(e).__name__}: {str(e)[:70]}"
                stats[key] += 1
                if len(samples[key]) < sample:
                    samples[key].append(f"{cname}.{m.name}{m.descriptor}")
                continue
            if not mc.insns:
                key = getattr(mc, "fallback_reason", "empty")
                key = "回退: " + str(key)[:70]
                stats[key] += 1
                if len(samples[key]) < sample:
                    samples[key].append(f"{cname}.{m.name}{m.descriptor}")
                fb += 1
                continue
            ok += 1

    print(f"class {len(paths)}  方法 {total}  成功 {ok}  回退 {fb}  异常 {total - ok - fb}")
    print(f"成功率 {ok / total * 100:.1f}%" if total else "")
    print()
    for key, n in stats.most_common(40):
        print(f"{n:5d}  {key}")
        for s in samples[key]:
            print(f"         └ {s}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
