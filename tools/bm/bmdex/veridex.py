"""DEX 结构校验器：只读字节、按规范逐项断言，不依赖任何外部工具。

校验内容：
  - header 各字段与文件实际内容一致（checksum / signature / file_size）
  - map_list 覆盖全部 section、偏移有序、条目数与 section 实际长度自洽
  - string_ids / type_ids / proto_ids / field_ids / method_ids / class_defs
    每个 section 的条目落在 map 声明的区间内且不越界
  - string_ids 按 UTF-16 码元严格升序、type_ids 按描述符严格升序（ART
    FindStringId/FindTypeId 二分查找依赖，逆序直接类加载失败）
  - class_defs 按拓扑序：父类与实现接口必须先于引用它们的类出现
    （规范不要求 class_idx 升序，ART FindClassDef 为线性扫描）
  - proto/field/method 的索引指向合法区间
  - class_defs 的 class_idx 互不重复
  - code_item 的 insns_size 与寄存器约束
"""

import struct
import zlib
import hashlib

NO_INDEX = 0xFFFFFFFF

# ── 寄存器字段越界门禁：自包含的指令解码表 ──
#
# 不复用 bytecode_check/dop 的解码器：那边 payload 伪指令的 ident 分支在
# opcode 查表之后永远走不到（0x0100/0x0200/0x0300 的低字节 0x00 在长度表里
# 命中），会把 switch/fill-array-data 的数据当指令解析。这里的解码器把
# ident 判定放在最前面，payload 按规范宽度整块跳过。
#
# opcode -> (code units, 寄存器字段提取标识)。未登记的 opcode 视为未知并报错。
_FMT = {}


def _fmt(ops, units, kind):
    for o in ops:
        _FMT[o] = (units, kind)


_fmt([0x00, 0x0E], 1, "10x")            # nop / return-void
_fmt([0x28], 1, "10t")
_fmt([0x29], 2, "20t")
_fmt([0x2A], 3, "30t")
_fmt([0x01, 0x04, 0x07, 0x21], 1, "12x")
_fmt(range(0x7B, 0x90), 1, "12x")
_fmt(range(0xB0, 0xD0), 1, "12x")
_fmt([0x0A, 0x0B, 0x0C, 0x0D, 0x0F, 0x10, 0x11, 0x1D, 0x1E, 0x27], 1, "11x")
_fmt([0x12], 1, "11n")
_fmt([0x13, 0x15, 0x16, 0x19, 0x1A, 0x1C, 0x1F, 0x22], 2, "21x")
_fmt(range(0x38, 0x3E), 2, "21x")          # if-testz（21t）
_fmt(range(0x60, 0x6E), 2, "21x")          # sget/sput（21c）
_fmt([0x14, 0x17, 0x1B, 0x26, 0x2B, 0x2C], 3, "21x")
_fmt([0x18], 5, "21x")
_fmt([0x02, 0x05, 0x08], 2, "22x")
_fmt([0x03, 0x06, 0x09], 3, "32x")
_fmt([0x20, 0x23], 2, "22c")            # instance-of / new-array
_fmt(range(0x52, 0x60), 2, "22c")
_fmt(range(0xD0, 0xD8), 2, "22c")
_fmt(range(0x32, 0x38), 2, "22t")
_fmt(range(0xD8, 0xE3), 2, "22b")
_fmt(range(0x2D, 0x32), 2, "23x")
_fmt(range(0x44, 0x52), 2, "23x")
_fmt(range(0x90, 0xB0), 2, "23x")
_fmt([0x24] + list(range(0x6E, 0x73)), 3, "35c")
_fmt([0xFA, 0xFB], 4, "35c")
_fmt([0x25] + list(range(0x74, 0x79)) + [0xFC, 0xFD], 3, "3rc")

# 宽值指令：单个字段代表 vN、vN+1 两个槽，高半槽必须一并检查。
# 掩码按发射字段顺序定义，避免「某字段恰好同值」的错位命中。
_W12_BOTH = ({0x04}                              # move-wide
             | set(range(0xBB, 0xC6))            # long /2addr
             | set(range(0xCB, 0xD0)))            # double /2addr
# shl/shr/ushr-long/2addr（0xC3-0xC5）的移位量是 int，不算宽源
_W12_B = ({0x7D, 0x7E, 0x80, 0x84, 0x85, 0x86, 0x8B,
           0x8C}                                 # unop 宽源（float 源不是宽值）
          | (_W12_BOTH - {0xC3, 0xC4, 0xC5}))
_W12_A = ({0x7D, 0x80, 0x81, 0x83, 0x86, 0x88, 0x89}   # unop 宽目的
          | _W12_BOTH)
_W21_A = ({0x16, 0x17, 0x18, 0x19}              # const-wide 族
          | {0x61})                             # sget-wide
_W22_BOTH = {0x05}                             # move-wide/from16
_W32_BOTH = {0x06}                             # move-wide/16
_W22C_A = {0x53, 0x5A, 0x61, 0x68}             # iget/iput/sget/sput-wide
_W23_A = ({0x45, 0x4C}                          # aget/aput-wide（宽在 A）
          | set(range(0x9B, 0xA6)) | set(range(0xAB, 0xB0)))   # binop 宽值
_W23_B = set(range(0x9B, 0xA6)) | set(range(0xAB, 0xB0)) | {0x31}   # binop 宽源 / cmp-long
# shl/shr/ushr-long（0xA3-0xA5）的移位量 vCC 是 int，不算宽源
_W23_C = _W23_B - {0xA3, 0xA4, 0xA5}
_W11_A = {0x10}                                # return-wide


def reg_field_values(u):
    """从一条指令的 code units 提取寄存器字段值。

    返回 [(width_bits, value)]；含宽值高半槽（value+1）与 3rc 窗口末槽。
    无法解析返回 None。
    """
    op = u[0] & 0xFF
    ent = _FMT.get(op)
    if ent is None:
        return None
    _units, kind = ent
    if len(u) < _units:
        return None
    out = []
    u0 = u[0]

    def emit(w, v, wide):
        out.append((w, v))
        if wide:
            out.append((w, v + 1))

    if kind == "10x" or kind in ("10t", "20t", "30t"):
        pass
    elif kind == "12x":
        emit(4, (u0 >> 8) & 0xF, op in _W12_A)
        emit(4, (u0 >> 12) & 0xF, op in _W12_B)
    elif kind == "11n":
        out.append((4, (u0 >> 8) & 0xF))
    elif kind == "11x":
        emit(8, (u0 >> 8) & 0xFF, op in _W11_A)
    elif kind == "21x":
        emit(8, (u0 >> 8) & 0xFF, op in _W21_A)
    elif kind == "22x":
        both = op in _W22_BOTH
        emit(8, (u0 >> 8) & 0xFF, both)
        emit(16, u[1], both)
    elif kind == "32x":
        both = op in _W32_BOTH
        emit(16, u[1], both)
        emit(16, u[2], both)
    elif kind in ("22c", "22t"):
        # 22c 的宽值（iget/iput/sget/sput-wide）是 A（值/目的）；B 恒为对象引用
        emit(4, (u0 >> 8) & 0xF, op in _W22C_A)
        out.append((4, (u0 >> 12) & 0xF))
    elif kind == "22b":
        out.append((8, (u0 >> 8) & 0xFF))
        out.append((8, u[1] & 0xFF))
    elif kind == "23x":
        # binop 宽值三方都宽；aget-wide 宽在 A（目的）、aput-wide 宽在 A（值）；
        # cmp-long 宽在 BB/CC，结果 AA 是 int
        emit(8, (u0 >> 8) & 0xFF, op in _W23_A)
        emit(8, u[1] & 0xFF, op in _W23_B)
        emit(8, (u[1] >> 8) & 0xFF, op in _W23_C)
    elif kind == "35c":
        # 普通版 3 units：regs 在 u[2]；invoke-custom 4 units：在 u[3]
        ru = u[_units - 1]
        cnt = (u0 >> 12) & 0xF
        g = (u0 >> 8) & 0xF
        regs = [ru & 0xF, (ru >> 4) & 0xF,
                (ru >> 8) & 0xF, (ru >> 12) & 0xF, g]
        for r in regs[:cnt]:
            out.append((4, r))
    elif kind == "3rc":
        cnt = (u0 >> 8) & 0xFF
        first = u[_units - 1]
        if cnt:
            out.append((16, first))
            out.append((16, first + cnt - 1))
    return out


def _payload_units(u, i, n):
    """payload 伪指令（ident 0x0100/0x0200/0x0300）占的 code unit 数。

    i+1/i+2 越界时返回 None（由调用方记错误并终止解码）。
    """
    ident = u[i]
    if ident == 0x0100:                     # packed-switch-payload
        if i + 1 >= n:
            return None
        return u[i + 1] * 2 + 4
    if ident == 0x0200:                     # sparse-switch-payload
        if i + 1 >= n:
            return None
        return u[i + 1] * 4 + 2
    if i + 3 >= n:                         # fill-array-data-payload
        return None
    width = u[i + 1]
    size = u[i + 2] | (u[i + 3] << 16)
    return (width * size + 1) // 2 + 4


class VerifyError(Exception):
    pass


def _fail(msg):
    raise VerifyError(msg)


def _u2(d, o):
    return struct.unpack_from("<H", d, o)[0]


def _u4(d, o):
    return struct.unpack_from("<I", d, o)[0]


def _uleb(d, o, limit=None):
    r = 0
    s = 0
    end = len(d) if limit is None else min(limit, len(d))
    while True:
        if o >= end:
            raise VerifyError(f"uleb 越界读取 off={o:#x} limit={end:#x}")
        b = d[o]
        o += 1
        r |= (b & 0x7F) << s
        if not b & 0x80:
            return r, o
        s += 7
        if s > 35:
            raise VerifyError(f"uleb 过长 off={o:#x}")


def _sleb(d, o, limit=None):
    """有符号 LEB128 读取。"""
    r = 0
    s = 0
    end = len(d) if limit is None else min(limit, len(d))
    while True:
        if o >= end:
            raise VerifyError(f"sleb 越界读取 off={o:#x} limit={end:#x}")
        b = d[o]
        o += 1
        r |= (b & 0x7F) << s
        s += 7
        if not b & 0x80:
            if s < 64 and (b & 0x40):
                r |= -(1 << s)
            return r, o
        if s > 35:
            raise VerifyError(f"sleb 过长 off={o:#x}")


def _read_mutf8(d, o, n_units, limit):
    """按 UTF-16 码元数 n_units 读一段 MUTF-8，返回 (原始字节, 结束偏移)。

    string_data 的长度前缀是**码元数**，一个码元可能是 1~3 字节（C0 80 这种
    两字节编码的 NUL 也算一个码元），所以不能用 n_units 直接当字节数切片。
    """
    start = o
    units = 0
    end = min(limit, len(d))
    while units < n_units:
        if o >= end:
            break
        b = d[o]
        if b < 0x80:
            o += 1
        elif b & 0xE0 == 0xC0:
            o += 2
        elif b & 0xF0 == 0xE0:
            o += 3
        else:
            o += 1
        units += 1
    return d[start:o], o


class Dex:
    def __init__(self, data):
        self.d = data
        self.errs = []
        self.checks = 0
        self.reg_stats = {"methods": 0, "insns": 0, "boundary": 0, "hist": {}}

    def check(self, cond, msg):
        self.checks += 1
        if not cond:
            self.errs.append(msg)
        return cond

    # ---- header ----
    def header(self):
        d = self.d
        if len(d) < 112:
            _fail("文件不足 112 字节，无法容纳 header")
        self.check(d[:8] in (b"dex\n035\0", b"dex\n037\0",
                            b"dex\n038\0", b"dex\n039\0"),
                   f"magic 非法: {d[:8]!r}")
        self.check(_u4(d, 8) == zlib.adler32(d[12:]) & 0xFFFFFFFF, "checksum 不符")
        self.check(
            d[12:32] == hashlib.sha1(d[32:]).digest(), "signature(sha1) 不符"
        )
        self.file_size = _u4(d, 32)
        self.check(self.file_size == len(d),
                   f"file_size={self.file_size} 实际={len(d)}")
        self.check(_u4(d, 36) == 112, f"header_size={_u4(d, 36)} 应为 112")
        self.endian = _u4(d, 40)
        self.check(self.endian == 0x12345678, f"endian_tag={self.endian:#x}")
        self.link_size = _u4(d, 44)
        self.check(self.link_size == 0, "link_size 非 0（不支持）")
        self.check(_u4(d, 48) == 0, "link_off 应为 0")
        self.map_off = _u4(d, 52)
        self.check(self.map_off != 0, "map_off 为 0")
        self.check(self.map_off % 4 == 0, f"map_off={self.map_off:#x} 未 4 对齐")
        self.strings_size = _u4(d, 56)
        self.strings_off = _u4(d, 60)
        self.types_size = _u4(d, 64)
        self.types_off = _u4(d, 68)
        self.protos_size = _u4(d, 72)
        self.protos_off = _u4(d, 76)
        self.fields_size = _u4(d, 80)
        self.fields_off = _u4(d, 84)
        self.methods_size = _u4(d, 88)
        self.methods_off = _u4(d, 92)
        self.classes_size = _u4(d, 96)
        self.classes_off = _u4(d, 100)
        self.data_size = _u4(d, 104)
        self.data_off = _u4(d, 108)
        self.check(self.data_off % 4 == 0, f"data_off={self.data_off:#x} 未 4 对齐")
        self.check(self.data_off + self.data_size == self.file_size,
                   "data 区未覆盖到文件尾")
        # id 区必须严格位于 data 之前
        for name, off, size, esz in [
            ("string_ids", self.strings_off, self.strings_size, 4),
            ("type_ids", self.types_off, self.types_size, 4),
            ("proto_ids", self.protos_off, self.protos_size, 12),
            ("field_ids", self.fields_off, self.fields_size, 8),
            ("method_ids", self.methods_off, self.methods_size, 8),
            ("class_defs", self.classes_off, self.classes_size, 32),
        ]:
            if size == 0:
                self.check(off == 0, f"{name} 为空但 off={off:#x}")
                continue
            self.check(off % 4 == 0, f"{name} off={off:#x} 未 4 对齐")
            end = off + size * esz
            self.check(end <= self.data_off,
                       f"{name} 越界: end={end:#x} > data_off={self.data_off:#x}")

    # ---- map ----
    def map_list(self):
        d = self.d
        n = _u4(d, self.map_off)
        self.check(n > 0, "map_list 为空")
        self.check(self.map_off + 4 + n * 12 <= self.file_size,
                   "map_list 越界")
        items = []
        last_off = -1
        for i in range(n):
            base = self.map_off + 4 + i * 12
            t = _u2(d, base)
            unused = _u2(d, base + 2)
            size = _u4(d, base + 4)
            off = _u4(d, base + 8)
            self.check(unused == 0, f"map[{i}] type={t:#06x} unused={unused} 应为 0")
            self.check(size > 0, f"map[{i}] type={t:#06x} size=0")
            self.check(off % 4 == 0, f"map[{i}] type={t:#06x} off={off:#x} 未对齐")
            self.check(off >= last_off,
                       f"map[{i}] type={t:#06x} off={off:#x} 小于前项 {last_off:#x}")
            last_off = off
            items.append((t, size, off))
        self.map_items = items
        types = [t for t, _, _ in items]
        self.check(len(set(types)) == len(types), "map_list 中 type 重复")
        self.check(types[0] == 0x0000, "map_list 首项必须是 header_item")
        self.check(types[-1] == 0x1000, "map_list 末项必须是 map_list")

    def _section_by_type(self, t):
        for tt, size, off in self.map_items:
            if tt == t:
                return size, off
        return None

    def crosscheck_map(self):
        """map 声明与 header 声明必须一致。"""
        for t, hsize, hoff, esz, name in [
            (0x0001, self.strings_size, self.strings_off, 4, "string_id"),
            (0x0002, self.types_size, self.types_off, 4, "type_id"),
            (0x0003, self.protos_size, self.protos_off, 12, "proto_id"),
            (0x0004, self.fields_size, self.fields_off, 8, "field_id"),
            (0x0005, self.methods_size, self.methods_off, 8, "method_id"),
            (0x0006, self.classes_size, self.classes_off, 32, "class_def"),
        ]:
            got = self._section_by_type(t)
            if hsize == 0:
                self.check(got is None, f"header 说 {name} 为空但 map 里有")
                continue
            if not self.check(got is not None, f"map 缺少 {name} 段"):
                continue
            msize, moff = got
            self.check(msize == hsize,
                       f"{name} 数量不一致: map={msize} header={hsize}")
            self.check(moff == hoff,
                       f"{name} 偏移不一致: map={moff:#x} header={hoff:#x}")

    # ---- strings ----
    def strings(self):
        d = self.d
        self.strs = []
        for i in range(self.strings_size):
            off = _u4(d, self.strings_off + i * 4)
            if not self.check(off + 1 < self.file_size,
                              f"string_id[{i}] off={off:#x} 越界"):
                self.strs.append(b"")
                continue
            try:
                n, p = _uleb(d, off)
            except VerifyError as ex:
                self.errs.append(f"string[{i}] {ex}")
                self.strs.append(b"")
                continue
            # n 是 UTF-16 码元数，不是字节数：MUTF-8 里一个码元可能占 1~3 字节
            raw, end = _read_mutf8(d, p, n, self.file_size)
            if not self.check(end <= self.file_size, f"string[{i}] 数据越界"):
                self.strs.append(b"")
                continue
            self.strs.append(raw)
            # MUTF-8：不允许出现裸 0 字节
            if b"\x00" in raw:
                self.check(raw.count(b"\x00") == raw.count(b"\xc0\x80"),
                           f"string[{i}] 含非法 0 字节")
        # 严格升序（UTF-16 码元序，逐码元比较，不按 Unicode 码点合并代理对）。
        # 首个逆序对单独标注，便于在 dex 内定位。
        for i in range(1, len(self.strs)):
            a = self._utf16_key(self.strs[i - 1])
            b = self._utf16_key(self.strs[i])
            self.check(a < b,
                       f"string_ids 未按 UTF-16 码元序升序: "
                       f"string_id[{i-1}](off={self.strings_off + (i-1)*4:#x})={self.strs[i-1]!r} "
                       f">= string_id[{i}](off={self.strings_off + i*4:#x})={self.strs[i]!r}")
        self.num_strings = len(self.strs)

    @staticmethod
    def _utf16_key(raw):
        """把 MUTF-8 解成 UTF-16 码元序列，dex 排序按码元比较。"""
        out = []
        i = 0
        n = len(raw)
        while i < n:
            b = raw[i]
            if b < 0x80:
                out.append(b)
                i += 1
            elif b & 0xE0 == 0xC0:
                if i + 1 >= n:
                    break
                c = ((b & 0x1F) << 6) | (raw[i + 1] & 0x3F)
                out.append(c)
                i += 2
            elif b & 0xF0 == 0xE0:
                if i + 2 >= n:
                    break
                c = ((b & 0x0F) << 12) | ((raw[i + 1] & 0x3F) << 6) | (raw[i + 2] & 0x3F)
                out.append(c)
                i += 3
            else:
                i += 1
        # 每个元素就是一个 UTF-16 码元（3 字节序列只可能解出 0x800-0xFFFF，
        # 代理对保持两个独立码元）；元组字典序即码元序，与 Python str 按码点
        # 比较在增补平面字符上会分出不同顺序，此处不能合并代理对。
        return tuple(out)

    # ---- types ----
    def types(self):
        d = self.d
        self.type_str = []
        for i in range(self.types_size):
            si = _u4(d, self.types_off + i * 4)
            ok = self.check(si < self.num_strings,
                            f"type_id[{i}] string_idx={si} 越界({self.num_strings})")
            self.type_str.append(si if ok else 0)
        for i in range(1, len(self.type_str)):
            a = self._utf16_key(self.strs[self.type_str[i - 1]])
            b = self._utf16_key(self.strs[self.type_str[i]])
            self.check(a < b,
                       f"type_ids 未按 descriptor 升序: "
                       f"type_id[{i-1}](off={self.types_off + (i-1)*4:#x})={self.strs[self.type_str[i-1]]!r} "
                       f">= type_id[{i}](off={self.types_off + i*4:#x})={self.strs[self.type_str[i]]!r}")

    # ---- protos ----
    def protos(self):
        d = self.d
        for i in range(self.protos_size):
            base = self.protos_off + i * 12
            shorty = _u4(d, base)
            ret = _u4(d, base + 4)
            params = _u4(d, base + 8)
            self.check(shorty < self.num_strings,
                       f"proto_id[{i}] shorty={shorty} 越界")
            self.check(ret < self.types_size,
                       f"proto_id[{i}] return_type={ret} 越界({self.types_size})")
            if params != 0:
                self.check(params % 4 == 0,
                           f"proto_id[{i}] parameters_off={params:#x} 未对齐")
                self.check(params + 4 <= self.file_size,
                           f"proto_id[{i}] parameters_off 越界")
                if params + 4 <= self.file_size:
                    n = _u4(d, params)
                    size = 4 + n * 2
                    self.check(params + size <= self.file_size,
                               f"proto_id[{i}] type_list 越界")
                    for k in range(n):
                        ti = _u2(d, params + 4 + k * 2)
                        self.check(ti < self.types_size,
                                   f"proto_id[{i}] param[{k}] type={ti} 越界({self.types_size})")

    # ---- fields/methods ----
    def members(self):
        d = self.d
        for i in range(self.fields_size):
            base = self.fields_off + i * 8
            cls = _u2(d, base)
            typ = _u2(d, base + 2)
            name = _u4(d, base + 4)
            self.check(cls < self.types_size, f"field_id[{i}] class_idx={cls} 越界")
            self.check(typ < self.types_size, f"field_id[{i}] type_idx={typ} 越界")
            self.check(name < self.num_strings, f"field_id[{i}] name_idx={name} 越界")
        for i in range(self.methods_size):
            base = self.methods_off + i * 8
            cls = _u2(d, base)
            proto = _u2(d, base + 2)
            name = _u4(d, base + 4)
            self.check(cls < self.types_size, f"method_id[{i}] class_idx={cls} 越界")
            self.check(proto < self.protos_size,
                       f"method_id[{i}] proto_idx={proto} 越界({self.protos_size})")
            self.check(name < self.num_strings, f"method_id[{i}] name_idx={name} 越界")

    # ---- class_defs ----
    def classes(self):
        d = self.d
        seen = set()
        self.class_defs = []
        for i in range(self.classes_size):
            base = self.classes_off + i * 32
            c = _u4(d, base)
            acc = _u4(d, base + 4)
            sup = _u4(d, base + 8)
            ifaces = _u4(d, base + 12)
            src = _u4(d, base + 16)
            anno = _u4(d, base + 20)
            cd = _u4(d, base + 24)
            sv = _u4(d, base + 28)
            self.check(c < self.types_size, f"class_def[{i}] class_idx={c} 越界")
            self.check(c not in seen, f"class_def[{i}] class_idx={c} 重复")
            seen.add(c)
            if sup != NO_INDEX:
                self.check(sup < self.types_size,
                           f"class_def[{i}] superclass_idx={sup} 越界")
            if src != NO_INDEX:
                self.check(src < self.num_strings,
                           f"class_def[{i}] source_file_idx={src} 越界")
            if ifaces != 0:
                self.check(ifaces + 4 <= self.file_size,
                           f"class_def[{i}] interfaces_off 越界")
                n = _u4(d, ifaces)
                self.check(ifaces + 4 + n * 2 <= self.file_size,
                           f"class_def[{i}] interfaces type_list 越界")
                for k in range(n):
                    ti = _u2(d, ifaces + 4 + k * 2)
                    self.check(ti < self.types_size,
                               f"class_def[{i}] iface[{k}] type={ti} 越界")
            if cd != 0:
                self._class_data(i, cd)
            self.class_defs.append(
                dict(class_idx=c, access=acc, superclass=sup,
                     interfaces=ifaces, source=src, class_data_off=cd)
            )
        self._class_order()

    def _class_order(self):
        """class_defs 顺序门禁：规范要求的是拓扑序，不是 class_idx 升序。

        官方 DEX 规范：class_defs 中父类与实现的接口必须先于引用它们的类
        出现；违反会被 DEX 039 验证器以 Invalid class definition ordering
        整包拒绝。而 class_idx 升序不是规范要求——ART 的 FindClassDef 对
        class_defs 线性扫描（libdexfile/dex/dex_file.cc，6.0~main 均如此），
        class_idx 乱序但拓扑合法的 dex 实测可正常加载，按升序误报会拦死
        所有合法产物，故本门禁只查拓扑序。
        """
        d = self.d
        pos = {}
        for i, e in enumerate(self.class_defs):
            pos.setdefault(e["class_idx"], i)
        for i, e in enumerate(self.class_defs):
            base = self.classes_off + i * 32
            for kind, t in self._super_and_ifaces(e):
                j = pos.get(t)
                if j is not None and j > i:
                    desc = self.strs[self.type_str[t]] if t < len(self.type_str) else b"?"
                    self.check(
                        False,
                        f"class_defs 拓扑逆序: class_def[{i}](off={base:#x}) 的"
                        f"{kind} {desc!r} 定义在 class_def[{j}]"
                        f"(off={self.classes_off + j * 32:#x}) 之后")

    def _super_and_ifaces(self, cd):
        if cd["superclass"] != NO_INDEX:
            yield "父类", cd["superclass"]
        off = cd["interfaces"]
        if off:
            n = _u4(self.d, off)
            for k in range(n):
                yield "接口", _u2(self.d, off + 4 + k * 2)

    def _class_data(self, ci, off):
        d = self.d
        self.check(off < self.file_size, f"class_def[{ci}] class_data_off 越界")
        p = off
        try:
            sf, p = _uleb(d, p)
            inf, p = _uleb(d, p)
            dm, p = _uleb(d, p)
            vm, p = _uleb(d, p)
        except VerifyError as ex:
            self.errs.append(f"class_def[{ci}] class_data {ex}")
            return
        self.check(sf + inf <= self.fields_size,
                   f"class_def[{ci}] 静态+实例字段数 {sf}+{inf} 超出 field_ids {self.fields_size}")
        self.check(dm + vm <= self.methods_size,
                   f"class_def[{ci}] 直接+虚方法数 {dm}+{vm} 超出 method_ids {self.methods_size}")
        for kind, cnt, total, label in [
            ("field", sf, self.fields_size, "field"),
            ("field", inf, self.fields_size, "field"),
            ("method", dm, self.methods_size, "method"),
            ("method", vm, self.methods_size, "method"),
        ]:
            idx = 0
            for k in range(cnt):
                try:
                    diff, p = _uleb(d, p)
                    acc, p = _uleb(d, p)
                    if kind == "method":
                        code_off, p = _uleb(d, p)
                except VerifyError as ex:
                    self.errs.append(f"class_def[{ci}] {label}[{k}] {ex}")
                    return
                if k > 0:
                    idx += diff
                self.check(idx < total,
                           f"class_def[{ci}] {label} 索引 {idx} 越界({total})")
                if kind == "method" and code_off != 0:
                    self._code_item(ci, idx, code_off)

    def _code_item(self, ci, mi, off):
        d = self.d
        self.check(off % 4 == 0, f"class_def[{ci}] code_off={off:#x} 未 4 对齐")
        self.check(off + 16 <= self.file_size, f"class_def[{ci}] code_item 越界")
        regs = _u2(d, off)
        ins = _u2(d, off + 2)
        outs = _u2(d, off + 4)
        tries = _u2(d, off + 6)
        dbg = _u4(d, off + 8)
        n = _u4(d, off + 12)
        self.check(regs > 0, f"class_def[{ci}] method[{mi}] registers_size=0")
        self.check(ins <= regs,
                   f"class_def[{ci}] method[{mi}] ins_size={ins} > registers={regs}")
        self.check(outs <= regs,
                   f"class_def[{ci}] method[{mi}] outs_size={outs} > registers={regs}")
        self.check(off + 16 + n * 2 <= self.file_size,
                   f"class_def[{ci}] method[{mi}] insns 越界")
        if off + 16 + n * 2 <= self.file_size and n:
            self._reg_bounds(ci, mi, off + 16, n, regs)
        if dbg != 0:
            self.check(dbg < self.file_size,
                       f"class_def[{ci}] method[{mi}] debug_info_off 越界")
        # try_item 紧跟在 insns 之后，4 字节对齐（try_item 自身 8 字节）
        if tries:
            tbase = off + 16 + n * 2
            if tbase % 4:
                tbase += 4 - tbase % 4
            tend = tbase + tries * 8
            if not self.check(tend <= self.file_size,
                              f"class_def[{ci}] method[{mi}] try_item 越界"):
                return
            # encoded_catch_handler_list 紧跟 try_item
            hstart = tend
            try:
                nh, p = _uleb(d, hstart)
            except VerifyError as ex:
                self.errs.append(f"class_def[{ci}] method[{mi}] {ex}")
                return
            self.check(nh > 0, f"class_def[{ci}] method[{mi}] tries={tries} 但无 handler")
            handler_offs = set()
            try:
                for _ in range(nh):
                    handler_offs.add(p - hstart)
                    hsz, p = _sleb(d, p)
                    typed = abs(hsz)
                    for _k in range(typed):
                        t, p = _uleb(d, p)
                        a, p = _uleb(d, p)
                        self.check(t < self.types_size,
                                   f"class_def[{ci}] handler type_idx={t} 越界")
                        self.check(a < n,
                                   f"class_def[{ci}] handler addr={a} >= insns_size={n}")
                    if hsz <= 0:
                        a, p = _uleb(d, p)
                        self.check(a < n,
                                   f"class_def[{ci}] catch_all addr={a} >= insns_size={n}")
            except VerifyError as ex:
                self.errs.append(f"class_def[{ci}] method[{mi}] {ex}")
                return
            # try_item：u4 start_addr | u2 insn_count | u2 handler_off；
            # 按 start 升序、互不重叠、地址在方法内
            prev_end = 0
            for k in range(tries):
                b0 = tbase + k * 8
                s = _u4(d, b0)
                cnt = _u2(d, b0 + 4)
                hoff = _u2(d, b0 + 6)
                self.check(cnt > 0,
                           f"class_def[{ci}] try[{k}] insn_count=0")
                self.check(s >= prev_end,
                           f"class_def[{ci}] try[{k}] start={s} 与前段 end={prev_end} 重叠/乱序")
                self.check(s + cnt <= n,
                           f"class_def[{ci}] try[{k}] 区间 {s}+{cnt} 超出 insns_size={n}")
                self.check(hoff in handler_offs,
                           f"class_def[{ci}] try[{k}] handler_off={hoff} 不指向 handler 首字节 {sorted(handler_offs)}")
                prev_end = s + cnt

    def _reg_bounds(self, ci, mi, ioff, n, regs):
        """寄存器字段越界门禁：逐指令解码，断言每个寄存器字段值 < registers_size。

        纯结构检查：只看字段值与字段位宽，不做数据流分析；payload 伪指令
        按 ident + 规范宽度整块跳过（payload 数据不是指令）。位宽截断本身
        事后无法恢复（截断后的值往往合法），只能通过边界迹象统计观察。
        """
        d = self.d
        u = struct.unpack_from("<%dH" % n, d, ioff)
        self.reg_stats["methods"] += 1
        max_field = 0
        i = 0
        while i < n:
            w0 = u[i]
            if w0 in (0x0100, 0x0200, 0x0300):
                ln = _payload_units(u, i, n)
                if ln is None:
                    self.check(False, f"class_def[{ci}] method[{mi}] 指令#{i} "
                                      f"payload 头截断 (insns_size={n})")
                    return
                if not self.check(i + ln <= n,
                                  f"class_def[{ci}] method[{mi}] 指令#{i} "
                                  f"payload 越出 insns_size={n}"):
                    return
                i += ln
                continue
            ent = _FMT.get(w0 & 0xFF)
            if ent is None:
                self.check(False, f"class_def[{ci}] method[{mi}] 指令#{i} "
                                  f"未知 opcode {w0 & 0xFF:#04x}")
                return
            units_n, kind = ent
            if not self.check(i + units_n <= n,
                              f"class_def[{ci}] method[{mi}] 指令#{i} 截断 "
                              f"(op={w0 & 0xFF:#04x} 需 {units_n} units, 剩 {n - i})"):
                return
            fields = reg_field_values(u[i:i + units_n])
            self.reg_stats["insns"] += 1
            for width, v in fields or []:
                if v > max_field:
                    max_field = v
                if (width, v) == (4, 0xF) and regs > 16:
                    self.reg_stats["boundary"] += 1
                if (width, v) == (8, 0xFF) and regs > 256:
                    self.reg_stats["boundary"] += 1
                self.check(v < regs,
                          f"class_def[{ci}] method[{mi}] 指令#{i} "
                          f"op={w0 & 0xFF:#04x} 寄存器 v{v} 越界 "
                          f"({width} 位字段, registers_size={regs})")
            i += units_n
        hist = self.reg_stats["hist"]
        slack = regs - 1 - max_field
        hist[slack] = hist.get(slack, 0) + 1

    def run(self):
        self.header()
        self.map_list()
        self.crosscheck_map()
        self.strings()
        self.types()
        self.protos()
        self.members()
        self.classes()
        return self.errs


def verify(data):
    dx = Dex(data)
    try:
        errs = dx.run()
    except VerifyError as ex:
        errs = dx.errs + [f"致命: {ex}"]
    except (IndexError, struct.error) as ex:
        errs = dx.errs + [f"致命: 结构越界读取 ({type(ex).__name__}: {ex})"]
    return dx, errs


def main(argv):
    import sys

    if not argv:
        print("用法: veridex.py <file.dex>")
        return 2
    data = open(argv[0], "rb").read()
    dx, errs = verify(data)
    if errs:
        print(f"FAIL  {len(errs)} 处问题（共 {dx.checks} 项检查）")
        for e in errs[:40]:
            print("  -", e)
        return 1
    print(f"OK    {dx.checks} 项检查全部通过")
    st = dx.reg_stats
    if st["methods"]:
        print(f"      寄存器门禁: methods={st['methods']} insns={st['insns']} "
              f"边界迹象={st['boundary']}")
        print(f"      max_field 与 registers-1 的差值分布: "
              f"{dict(sorted(st['hist'].items()))}")
    print(f"      strings={dx.strings_size} types={dx.types_size} "
          f"protos={dx.protos_size} fields={dx.fields_size} "
          f"methods={dx.methods_size} classes={dx.classes_size}")
    return 0


if __name__ == "__main__":
    import sys

    sys.exit(main(sys.argv[1:]))
