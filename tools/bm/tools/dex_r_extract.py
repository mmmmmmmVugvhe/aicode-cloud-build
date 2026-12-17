#!/usr/bin/env python3
"""从 d8 依赖 dex 提取 AGP 生成的 R / R$* 类，生成等价 .class。

R 类只有静态常量：
  - int（资源 id）→ ConstantValue
  - int[]（styleable）→ dex 里由 <clinit> 动态构造，static_values 是 null；
    从 baksmali 的 smali 解析 <clinit> 的 filled-new-array / new-array+aput
    还原数组，再重新生成 <clinit>。

用法：
  python3 tools/dex_r_extract.py --dex a.dex --dex b.dex \
      --smali-dir ds1 --smali-dir ds2 --out DIR
"""
import argparse
import re
import struct
import sys
from pathlib import Path


def uleb(d, p):
    v = 0
    sh = 0
    while True:
        b = d[p]
        p += 1
        v |= (b & 0x7F) << sh
        if not b & 0x80:
            return v, p
        sh += 7


class Reader:
    def __init__(self, data):
        self.d = data
        self.u4 = lambda o: struct.unpack_from("<I", data, o)[0]

    def string(self, i):
        off = self.u4(self.u4(60) + 4 * i)
        p = off
        n = 0
        sh = 0
        while True:
            b = self.d[p]
            p += 1
            n |= (b & 0x7F) << sh
            if not b & 0x80:
                break
            sh += 7
        return self.d[p:p + n].decode("utf-8", "replace")


class ClassWriter:
    def __init__(self):
        self.cp = []
        self.utf8 = {}

    def u(self, s):
        if s not in self.utf8:
            self.utf8[s] = len(self.cp) + 1
            self.cp.append((1, s.encode("utf-8")))
        return self.utf8[s]

    def cls(self, name):
        self.cp.append((7, self.u(name)))
        return len(self.cp)

    def integer(self, v):
        self.cp.append((3, v & 0xFFFFFFFF))
        return len(self.cp)

    def nat(self, a, b):
        self.cp.append((12, (self.u(a), self.u(b))))
        return len(self.cp)

    def field(self, cls_idx, name, desc):
        self.cp.append((9, (cls_idx, self.nat(name, desc))))
        return len(self.cp)

    def const(self, v):
        if 0 <= v <= 5:
            return bytes([0x03 + v])
        if -128 <= v <= 127:
            return bytes([0x10, v & 0xFF])
        if -32768 <= v <= 32767:
            return bytes([0x11]) + struct.pack(">h", v)
        idx = self.integer(v)
        if idx < 256:
            return bytes([0x12, idx])
        return bytes([0x13]) + struct.pack(">H", idx)

    def serialize(self, access, this_idx, super_idx, fields, clinit=None):
        # CP 表长度在下面一次性写出；后面再调 self.u() 会追加到表尾造成
        # 非法常量池索引（实测 ConstantValue/Code 索引越界）。先预登记。
        if any(f[3] is not None for f in fields):
            self.u("ConstantValue")
        if clinit is not None:
            for _s in ("<clinit>", "()V", "Code"):
                self.u(_s)
        out = bytearray(b"\xca\xfe\xba\xbe")
        out += struct.pack(">HH", 0, 52)
        out += struct.pack(">H", len(self.cp) + 1)
        for tag, payload in self.cp:
            out.append(tag)
            if tag == 1:
                out += struct.pack(">H", len(payload)) + payload
            elif tag in (3, 4):
                out += struct.pack(">I", payload)
            elif tag in (7, 8, 16):
                out += struct.pack(">H", payload)
            elif tag in (9, 10, 11, 12):
                out += struct.pack(">HH", payload[0], payload[1])
            else:
                raise ValueError("cp tag %d" % tag)
        out += struct.pack(">HHH", access, this_idx, super_idx)
        out += struct.pack(">H", 0)
        out += struct.pack(">H", len(fields))
        for acc, name_idx, desc_idx, cval in fields:
            attrs = 1 if cval is not None else 0
            out += struct.pack(">HHHH", acc, name_idx, desc_idx, attrs)
            if cval is not None:
                out += struct.pack(">HI", self.u("ConstantValue"), 2)
                out += struct.pack(">H", cval)
        if clinit is None:
            out += struct.pack(">H", 0)
        else:
            code, max_stack = clinit
            body = struct.pack(">HH", max_stack, 0)
            body += struct.pack(">I", len(code)) + code
            body += struct.pack(">HH", 0, 0)
            out += struct.pack(">H", 1)
            out += struct.pack(">HHHH", 0x0008, self.u("<clinit>"), self.u("()V"), 1)
            out += struct.pack(">HI", self.u("Code"), len(body)) + body
        out += struct.pack(">H", 0)
        return bytes(out)


CONST_RE = re.compile(r"^\s*const(?:/4|/16|/high16)?\s+v(\d+),\s*(0x[0-9a-fA-F]+|-?\d+)")
NEWARR_RE = re.compile(r"^\s*new-array\s+v(\d+),\s*v(\d+),\s*\[I")
FILL_RE = re.compile(r"^\s*filled-new-array\s*\{(.*?)\},\s*\[I")
MOVERES_RE = re.compile(r"^\s*move-result-object\s+v(\d+)")
APUT_RE = re.compile(r"^\s*aput\s+v(\d+),\s*v(\d+),\s*v(\d+)")
SPUT_RE = re.compile(r"^\s*sput-object\s+v(\d+),\s*L(.*?);->([^:]+):\[I")


def parse_smali_arrays(smali_dirs):
    arrays = {}
    for sd in smali_dirs:
        for path in Path(sd).rglob("R$*.smali"):
            text = path.read_text(errors="replace")
            m = re.search(r"^\.class .*?L(.*R\$styleable);", text, re.M)
            if not m:
                continue
            owner = m.group(1)
            for mm in re.finditer(
                    r"\.method[^\n]*static constructor <clinit>\(\)V(.*?)\.end method",
                    text, re.S):
                regs = {}
                last = None
                for line in mm.group(1).splitlines():
                    m1 = CONST_RE.match(line)
                    if m1:
                        regs[int(m1.group(1))] = int(m1.group(2), 0)
                        continue
                    m1 = NEWARR_RE.match(line)
                    if m1:
                        dst, size_reg = int(m1.group(1)), int(m1.group(2))
                        regs[dst] = ("buf", [None] * regs.get(size_reg, 0))
                        continue
                    m1 = FILL_RE.match(line)
                    if m1:
                        vals = []
                        for r in m1.group(1).split(","):
                            r = r.strip()
                            if r:
                                vals.append(regs.get(int(r.lstrip("v"))))
                        last = vals
                        continue
                    m1 = MOVERES_RE.match(line)
                    if m1:
                        if last is not None:
                            regs[int(m1.group(1))] = list(last)
                        last = None
                        continue
                    m1 = APUT_RE.match(line)
                    if m1:
                        vr, ar, ir = (int(m1.group(1)), int(m1.group(2)),
                                      int(m1.group(3)))
                        buf = regs.get(ar)
                        if isinstance(buf, tuple) and buf[0] == "buf":
                            idx = regs.get(ir)
                            if isinstance(idx, int) and 0 <= idx < len(buf[1]):
                                buf[1][idx] = regs.get(vr)
                        continue
                    m1 = SPUT_RE.match(line)
                    if m1:
                        vr = int(m1.group(1))
                        fowner = "L" + m1.group(2) + ";"
                        fname = m1.group(3)
                        val = regs.get(vr)
                        if isinstance(val, tuple) and val[0] == "buf":
                            val = [v for v in val[1] if v is not None]
                        if isinstance(val, list):
                            arrays[(fowner, fname)] = [int(v) for v in val]
    return arrays


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--dex", action="append", required=True)
    ap.add_argument("--smali-dir", action="append", default=[])
    ap.add_argument("--out", required=True)
    a = ap.parse_args()
    smali_arrays = parse_smali_arrays(a.smali_dir)
    print("smali styleable arrays:", len(smali_arrays))
    outdir = Path(a.out)
    n = 0
    missing = []
    for fn in a.dex:
        d = Path(fn).read_bytes()
        r = Reader(d)
        types = [r.string(r.u4(r.u4(68) + 4 * i)) for i in range(r.u4(64))]
        co = r.u4(100)
        cn = r.u4(96)
        for ci in range(cn):
            name = types[r.u4(co + 32 * ci)]
            if not (name.endswith("/R;") or "/R$" in name):
                continue
            cdata = r.u4(co + 32 * ci + 24)
            svo = r.u4(co + 32 * ci + 28)
            if not cdata:
                continue
            p = cdata
            sf, p = uleb(d, p)
            inf, p = uleb(d, p)
            dm, p = uleb(d, p)
            vm, p = uleb(d, p)
            if inf or vm or not sf:
                continue
            fo = r.u4(84)
            idx = 0
            finfo = []
            for _ in range(sf):
                diff, p = uleb(d, p)
                idx += diff
                acc, p = uleb(d, p)
                fdesc = types[struct.unpack_from("<H", d, fo + 8 * idx + 2)[0]]
                fname = r.string(struct.unpack_from("<I", d, fo + 8 * idx + 4)[0])
                finfo.append((acc, fname, fdesc))
            w = ClassWriter()
            ci_self = w.cls(name[1:-1])
            ci_super = w.cls("java/lang/Object")
            fields = []
            clinit = bytearray()
            max_stack = 0
            for (acc, fname, fdesc) in finfo:
                if fdesc == "[I":
                    arr = smali_arrays.get((name, fname))
                    if arr is None:
                        missing.append((name, fname))
                        arr = []
                    fidx = w.field(ci_self, fname, fdesc)
                    clinit += w.const(len(arr)) + bytes([0xBC, 0x0A])
                    for v in arr:
                        clinit += bytes([0x59]) + w.const(v) + bytes([0x4F])
                    clinit += b"\xb3" + struct.pack(">H", fidx)
                    max_stack = max(max_stack, 3)
                    fields.append((acc & ~0x0010 | 0x0001, w.u(fname),
                                   w.u(fdesc), None))
                else:
                    fields.append((acc | 0x0001, w.u(fname), w.u(fdesc), None))
            if svo:
                q = svo
                vn, q = uleb(d, q)
                for k in range(min(vn, len(finfo))):
                    ev, q = uleb(d, q)
                    tag = ev & 0x1F
                    arg = ev >> 5
                    if tag in (0x00, 0x02, 0x03, 0x04):
                        nb = arg + 1
                        v = int.from_bytes(d[q:q + nb], "little")
                        q += nb
                        if v & (1 << (8 * nb - 1)):
                            v -= 1 << (8 * nb)
                        if finfo[k][2] == "I":
                            fields[k] = (fields[k][0], fields[k][1],
                                         fields[k][2], w.integer(v))
                    elif tag == 0x17:
                        _, q = uleb(d, q)
                    elif tag == 0x1E:
                        pass
                    else:
                        raise SystemExit("未处理 encoded_value tag=0x%x in %s"
                                         % (tag, name))
            method = None
            if clinit:
                clinit += b"\xb1"
                method = (bytes(clinit), max_stack)
            data = w.serialize(0x0031, ci_self, ci_super, fields, method)
            dst = outdir / (name[1:-1] + ".class")
            dst.parent.mkdir(parents=True, exist_ok=True)
            dst.write_bytes(data)
            n += 1
    print("extracted R classes:", n, "missing styleable arrays:", len(missing))
    for m in missing[:10]:
        print("  missing", m)


if __name__ == "__main__":
    sys.exit(main())
