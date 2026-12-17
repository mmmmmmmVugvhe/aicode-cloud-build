"""DEX 文件写出。

与 d8 的差异在布号策略：这里用「先收集后排序再一次性布号」，所有索引在写之前
就确定，写出阶段只有顺序 append，没有任何 seek 回填。

模块分层：
  MUTF8    modified-UTF-8 编解码 + uleb128 变长整数
  Pool     字符串/类型/原型/字段/方法 的统一布号池
  DexWriter 数据区 → header → 各 section 的组装
"""

import hashlib
import struct


# ───────────────────────── 变长整数与编码 ─────────────────────────

def uleb(v):
    """无符号 LEB128。"""
    if v < 0:
        raise ValueError(f"uleb128 needs non-negative, got {v}")
    out = bytearray()
    while True:
        b = v & 0x7F
        v >>= 7
        if v:
            out.append(b | 0x80)
        else:
            out.append(b)
            return bytes(out)


def uleb_size(v):
    n = 1
    while v >= 0x80:
        v >>= 7
        n += 1
    return n


def uleb_sp(v, out):
    """写入 bytearray，返回字节数。"""
    n = 0
    while True:
        b = v & 0x7F
        v >>= 7
        if v:
            out.append(b | 0x80)
            n += 1
        else:
            out.append(b)
            return n + 1


def sleb(v):
    """有符号 LEB128。"""
    out = bytearray()
    more = True
    while more:
        b = v & 0x7F
        v >>= 7
        if (v == 0 and not (b & 0x40)) or (v == -1 and (b & 0x40)):
            more = False
        else:
            b |= 0x80
        out.append(b)
    return bytes(out)


def sleb_size(v):
    return len(sleb(v))


def mutf8(s):
    """Python str → modified UTF-8。

    d8 与 AOSP 都用 modified UTF-8：U+0000 → C0 80；补充平面字符按代理对
    各自三字节编码。这里对孤立代理用 surrogatepass 直通。
    """
    if s.isascii() and "\x00" not in s:
        return s.encode("ascii")
    raw = s.encode("utf-8", "surrogatepass")
    if b"\x00" not in raw and not any(0xD0 <= s_ord <= 0xDF for s_ord in ()):
        # 无 NUL 且无补充平面时，标准 utf-8 与 mutf8 一致
        if not any(ord(ch) > 0xFFFF for ch in s):
            return raw
    out = bytearray()
    for ch in s:
        o = ord(ch)
        if o == 0:
            out += b"\xc0\x80"
        elif o < 0x80:
            out.append(o)
        elif o < 0x800:
            out.append(0xC0 | (o >> 6))
            out.append(0x80 | (o & 0x3F))
        else:
            # BMP 与孤立代理均为三字节；补充平面字符在上面已被拆成代理对
            out.append(0xE0 | (o >> 12))
            out.append(0x80 | ((o >> 6) & 0x3F))
            out.append(0x80 | (o & 0x3F))
    return bytes(out)


def mutf8_size(s):
    return len(mutf8(s))


def encode_uleb128p1(v):
    """dex 的「uleb128+1」编码，用于 method_idx_diff / access_flags 链路。"""
    return uleb(v + 1)


def mutf8_sorted_key(s):
    """dex 的比对顺序是「UTF-16 码元序」，不是字节序。

    直接按码元列表比较即可，Python str 的比较正是码元序。
    """
    return s


# ───────────────────────── 布号池 ─────────────────────────

class Pool:
    """统一管理 dex 的五张索引表。

    布号策略：先 add_* 收集，全部收集完再调用 freeze()。freeze 时对每张表排序
    并生成字符串池。排序规则遵循 dex 规范的「必须有序」约束：
      string_ids  按 UTF-16 码元序
      type_ids    按字符串索引升序
      proto_ids   按 (return_type, params...) 排序
      field_ids   按 (class, name, type)
      method_ids  按 (class, name, proto)
    """

    def __init__(self):
        self.strings = {}       # str -> idx
        self.types = {}         # descriptor str -> idx
        self.protos = {}        # (ret, params tuple) -> idx
        self.fields = {}        # (cls, name, type) -> idx
        self.field_access = {}  # (cls, name, type) -> access_flags
        self.methods = {}       # (cls, name, proto_key) -> idx
        self._frozen = False
        self._dirty = False      # freeze 后又新增了引用，写出前必须重排
        # 索引缓存：同一类型/方法引用在全库出现成千上万次，每次都走
        # add_type->add_string 级联并重算描述符是主要开销。
        # 缓存挂在 Pool 上，R2/R2.5/R3 三轮共享，才能跨类命中。
        self._tid_cache = {}
        self._mid_cache = {}
        # indy 站点与 MethodHandle 解析结果。同一个调用点在整个 R2/R2.5/R3
        # 三轮里会被反复解析，一次都不能重算。
        self._indy_cache = {}
        self._mh_cache = {}
        # 方法描述符 → (ret, params)。全库上万方法共享，避免重复字符串解析。
        self._desc_cache = {}
        # lambda 站点解码结果，按 (owner, indy_idx) 缓存。
        # decode_site 每次要解常量池 + 重算描述符，R2/R3 各一遍。
        self._lambda_cache = {}

    # ── 收集 ──
    def _guard(self, d, key, what):
        """freeze 后新增键时，把池标记为「需重新排序」。

        原本这里直接抛 KeyError，思路是「R2 应登记齐」。但 R2 遇到任何映射异常会跳过
        整个方法体，里面引用到的 Object.<init> / StringBuilder.append 这类就漏登记；
        R3 再遇到时池已 freeze，旧实现直接抛错，异常又被吞 → 方法 code 漏写，
        dex 里 method_idx 越界、装机就闪退。
        现在改为允许新增并标记 dirty，写出前重新排序。
        """
        if self._frozen and key not in d:
            self._dirty = True

    def add_string(self, s):
        # 与 add_field/add_method 同理：freeze 之后索引已按排序重算，
        # 必须读 str_idx。旧实现直接返回 self.strings 里的插入顺序值，
        # R3 正式轮拿到的全是错索引 —— 结果就是 dex 里 type_ids 整体错位，
        # 实测 `new-instance v1, StrictMode$ThreadPolicy$Builder` 被写成
        # 某个 lambda 合成类，ART 直接 VerifyError 拒整类（App 起不来）。
        # 热点路径：未冻结时先走一次普通查找，命中就直接返回，
        # 避开 _guard 的两次字典查找。字符串池命中率很高（同一字面量在
        # 全库重复上万次），这一步能省掉大部分开销。
        if not self._frozen:
            idx = self.strings.get(s)
            if idx is not None:
                return idx
            return self.strings.setdefault(s, len(self.strings))
        if s in self.strings:
            return self.str_idx[s]
        # 冻结后新增：先登表，再统一重排一次，然后取排序后的索引。
        self._frozen = False
        self.strings.setdefault(s, len(self.strings))
        self._dirty = True
        self.freeze()
        return self.str_idx[s]

    def add_type(self, desc):
        if not self._frozen:
            idx = self.types.get(desc)
            if idx is not None:
                return idx
            self.strings.setdefault(desc, len(self.strings))
            return self.types.setdefault(desc, len(self.types))
        if desc in self.types:
            return self.type_idx[desc]
        # 冻结后新增：字符串与类型都要先登表，再重排一次。
        # 不能调 self.add_string —— 它会把 _frozen 置 false 并自己重排一遍，
        # 那次重排时 types 里还没有 desc，type_idx[desc] 必然 KeyError
        # （实测 Ljava/lang/invoke/CallSite;）。
        self._frozen = False
        self.strings.setdefault(desc, len(self.strings))
        self.types.setdefault(desc, len(self.types))
        self._dirty = True
        self.freeze()
        return self.type_idx[desc]

    def add_proto(self, ret, params):
        key = (ret, tuple(params))
        if self._frozen and key in self.protos:
            return self.proto_idx[key]
        if not self._frozen:
            self.add_type(ret)
            for p in params:
                self.add_type(p)
            return self.protos.setdefault(key, len(self.protos))
        # 冻结后新增：先把依赖的类型登齐，再一起重排。
        self._frozen = False
        self.add_type(ret)
        for p in params:
            self.add_type(p)
        self.protos.setdefault(key, len(self.protos))
        self._dirty = True
        self.freeze()
        return self.proto_idx[key]

    def add_field(self, cls, name, typ, access=0):
        key = (cls, name, typ)
        # freeze 之后字段索引按排序重算过，self.fields 里存的插入顺序索引已失效；
        # 必须优先读 field_idx，否则指令里的 field_idx 与 field_ids 表错位
        # （实测 d8 报 IndexOutOfBoundsException）。
        if self._frozen and key in self.field_idx:
            return self.field_idx[key]
        self.add_type(cls)
        self.add_string(name)
        self.add_type(typ)
        # dexdump 要求 field_ids 里同一类的 static 字段整体排在 instance 之前，
        # 排序键要用到它，先记下来。
        # 必须用 max：引用路径传 access=0，定义路径传真实 flags，
        # setdefault 会让先登记的一方赢，静态字段被当成 instance 排错位。
        self.field_access[key] = self.field_access.get(key, 0) | access
        if not self._frozen:
            return self.fields.setdefault(key, len(self.fields))
        self._frozen = False
        self.fields.setdefault(key, len(self.fields))
        self._dirty = True
        self.freeze()
        return self.field_idx[key]

    def add_method(self, cls, name, proto_key):
        key = (cls, name, proto_key)
        # 同 add_field：freeze 后索引已按排序重算，必须读 method_idx。
        if self._frozen and key in self.method_idx:
            return self.method_idx[key]
        self.add_type(cls)
        self.add_string(name)
        if not self._frozen:
            return self.methods.setdefault(key, len(self.methods))
        # 冻结后新增：登表 -> 重排 -> 取排序后索引。
        # （旧实现直接返回自增号会越界：实测 Object.<init>()V 拿到
        #  5683 == method_ids 总数，verifier 读不出 proto，整类被拒）
        self._frozen = False
        self.methods.setdefault(key, len(self.methods))
        self._dirty = True
        self.freeze()
        return self.method_idx[key]

    # ── order 查询（未排序时不保证稳定，故 freeze 后才可用）──
    def freeze(self):
        """排序并重映射索引。返回 self。

        重新布号后，所有已收集的 idx 失效，因此此方法只能在「所有引用都已登记、
        但尚未写出」时调用。
        """
        if self._frozen and not self._dirty:
            return self
        self._dirty = False

        str_list = sorted(self.strings.keys())
        self.str_idx = {s: i for i, s in enumerate(str_list)}
        self.str_list = str_list

        type_list = sorted(self.types.keys(), key=lambda d: self.str_idx[d])
        self.type_idx = {d: i for i, d in enumerate(type_list)}
        self.type_list = type_list

        proto_list = sorted(self.protos.keys(), key=lambda k: (
            self.type_idx[k[0]], tuple(self.type_idx[p] for p in k[1])
        ))
        self.proto_idx = {k: i for i, k in enumerate(proto_list)}
        self.proto_list = proto_list

        # DEX 规范：field_ids 按 (class_idx, name_idx, type_idx) 排序。
        # 不能把 static 是否前置算进排序键：d8 产物实测严格按名/类型排，
        # 带上 static 分组会被 dexdump 判 `Out-of-order field_ids`。
        # static/instance 的先后只影响 class_data 内部排列，不影响 field_ids。
        field_list = sorted(self.fields.keys(), key=lambda k: (
            self.type_idx[k[0]], self.str_idx[k[1]], self.type_idx[k[2]]
        ))
        self.field_idx = {k: i for i, k in enumerate(field_list)}
        self.field_list = field_list

        method_list = sorted(self.methods.keys(), key=lambda k: (
            self.type_idx[k[0]], self.str_idx[k[1]], self.proto_idx[k[2]]
        ))
        self.method_idx = {k: i for i, k in enumerate(method_list)}
        self.method_list = method_list

        self._frozen = True
        # 重排后所有索引都变了，缓存整体作废（否则会返回旧索引）。
        self._tid_cache.clear()
        self._mid_cache.clear()
        return self

    # ── 写出阶段查索引 ──
    def s(self, v):
        return self.str_idx[v]

    def t(self, desc):
        return self.type_idx[desc]

    def p(self, ret, params):
        return self.proto_idx[(ret, tuple(params))]

    def f(self, cls, name, typ):
        return self.field_idx[(cls, name, typ)]

    def m(self, cls, name, proto_key):
        return self.method_idx[(cls, name, proto_key)]

    # ── 便捷封装（ctx 用）──
    def string_index(self, s):
        return self.add_string(s)

    def type_index(self, desc):
        c = self._tid_cache.get(desc)
        if c is not None:
            return c
        v = self.add_type(desc)
        self._tid_cache[desc] = v
        return v

    def method_index(self, owner, name, desc):
        key = (owner, name, desc)
        c = self._mid_cache.get(key)
        if c is not None:
            return c
        ret, params = parse_method_desc(desc)
        self.add_proto(ret, params)
        v = self.add_method(owner, name, (ret, tuple(params)))
        self._mid_cache[key] = v
        return v

    def field_index(self, owner, name, typ):
        return self.add_field(owner, name, typ)


# ───────────────────────── 描述符工具 ─────────────────────────

def parse_method_desc(desc):
    """'([Ljava/lang/String;I)V' → ('V', ['Ljava/lang/String;', 'I'])"""
    if not desc.startswith("("):
        raise ValueError(f"bad method descriptor: {desc}")
    i = 1
    params = []
    while desc[i] != ")":
        start = i
        while desc[i] == "[":
            i += 1
        if desc[i] == "L":
            i = desc.index(";", i) + 1
        else:
            i += 1
        params.append(desc[start:i])
    ret = desc[i + 1:]
    return ret, params


def type_width(desc):
    """一个类型在寄存器中占的槽数。"""
    if desc in ("J", "D"):
        return 2
    if desc == "V":
        return 0
    return 1


# ───────────────────────── DEX 常量 ─────────────────────────

NO_INDEX = 0xFFFFFFFF

# 访问标志（与 dex 一致，直接复用 class 文件的值即可，语义相同）
ACC_PUBLIC = 0x0001
ACC_PRIVATE = 0x0002
ACC_PROTECTED = 0x0004
ACC_STATIC = 0x0008
ACC_FINAL = 0x0010
ACC_SYNCHRONIZED = 0x0020
ACC_VOLATILE = 0x0040
ACC_BRIDGE = 0x0040
ACC_TRANSIENT = 0x0080
ACC_VARARGS = 0x0080
ACC_NATIVE = 0x0100
ACC_INTERFACE = 0x0200
ACC_ABSTRACT = 0x0400
ACC_STRICT = 0x0800
ACC_SYNTHETIC = 0x1000
ACC_ANNOTATION = 0x2000
ACC_ENUM = 0x4000
ACC_CONSTRUCTOR = 0x10000
ACC_DECLARED_SYNCHRONIZED = 0x20000

# dex 头部常量
ENDIAN_CONSTANT = 0x12345678
HEADER_ITEM_SIZE = 0x70
NO_INDEX_16 = 0xFFFF


def _align4(n):
    return (n + 3) & ~3


def _align(n, a):
    return (n + a - 1) & ~(a - 1)
