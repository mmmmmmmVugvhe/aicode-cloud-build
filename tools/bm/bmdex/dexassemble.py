"""DEX 装配：ClassFile 列表 → 完整 .dex 字节串。

设计要点（相对 d8 的差别）：
  「三表预计算」——在写任何字节之前，把 (a) 各 section 的起止 offset、
  (b) 每个数据项（type_list / string_data / class_data / code_item）的 offset、
  (c) 每段的大小，全部算出来放进表里；写阶段只有一个顺序 append 的游标，
  用 assert 校验游标与预算一致。因此写出过程不存在 seek / 回填，
  出任何偏差会立即在断言处炸出来，而不是产出一个"看起来对"的坏文件。

指令编码在此阶段保持原样（直接搬运 JVM 字节码），
真正的字节码→dalvik 转换由 opcode 模块完成，本模块收到的是已转换的 insns。
"""

import struct

from .dexfmt import (
    NO_INDEX, HEADER_ITEM_SIZE, uleb_size, mutf8, parse_method_desc, _align4,
    uleb as _uleb, sleb as _sleb,
    ACC_SYNCHRONIZED, ACC_NATIVE, ACC_CONSTRUCTOR, ACC_DECLARED_SYNCHRONIZED,
)
from .dexwrite import DexWriter
from . import jvmops
from . import dop as DOP
from . import dexfmt as _F
from . import annotations as _AN
from .ctx import utf16_sort_key as _utf16_sort_key

# string_ids 必须按 UTF-16 码元序升序（ART 的 FindStringId 二分查找依赖它），
# type_ids 按 descriptor 的 string 索引升序。dexfmt.Pool.freeze 用的是 Python
# 的码点序，两者在「增补平面字符 vs U+E000..U+FFFF」上不一致。这里把 freeze
# 整体换成码元序版本：排序规则、_frozen/_dirty 语义与原实现逐行一致，唯一差别
# 是字符串比较键；这样重复调用依然幂等，不会像「freeze 后再补一次重排」那样
# 每次都把 _dirty 置回去、逼 assemble 无穷重跑 R3。
def _freeze_utf16(self):
    if self._frozen and not self._dirty:
        return self
    self._dirty = False

    str_list = sorted(self.strings.keys(), key=_utf16_sort_key)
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
    self._tid_cache.clear()
    self._mid_cache.clear()
    return self


_F.Pool.freeze = _freeze_utf16

T_HEADER = 0x0000
T_STRING_ID = 0x0001
T_TYPE_ID = 0x0002
T_PROTO_ID = 0x0003
T_FIELD_ID = 0x0004
T_METHOD_ID = 0x0005
T_CLASS_DEF = 0x0006
T_MAP_LIST = 0x1000
T_ENCODED_ARRAY = 0x2005
T_TYPE_LIST = 0x1001
T_CLASS_DATA = 0x2000
T_CODE = 0x2001
T_STRING_DATA = 0x2002
T_ANNOTATION_SET_REF = 0x1002
T_ANNOTATION_SET = 0x1003
T_ANNOTATION = 0x2004
T_ANNOTATIONS_DIRECTORY = 0x2006

_SIGNATURE_TYPE = "Ldalvik/annotation/Signature;"


def _signature(cf, member):
    attributes = [a for a in member.attributes if a.name == "Signature"]
    if not attributes:
        return None
    if len(attributes) != 1 or len(attributes[0].data) != 2:
        raise ValueError(f"Invalid Signature attribute in {cf.name}")
    index = struct.unpack(">H", attributes[0].data)[0]
    if not 0 < index < len(cf.cp.entries):
        raise ValueError(f"Invalid Signature constant index in {cf.name}: {index}")
    signature = cf.cp.utf8(index)
    if not signature:
        raise ValueError(f"Empty Signature attribute in {cf.name}")
    return signature


def _register_signature(cf, member, pool):
    signature = _signature(cf, member)
    if signature is not None:
        pool.add_type(_SIGNATURE_TYPE)
        pool.add_string("value")
        pool.add_string(signature)


def _signature_annotation(pool, signature):
    index = pool.str_idx[signature]
    size = max(1, (index.bit_length() + 7) // 8)
    return (b"\x02" + _uleb(pool.type_idx[_SIGNATURE_TYPE]) + _uleb(1) +
            _uleb(pool.str_idx["value"]) + b"\x1c" + _uleb(1) +
            bytes([0x17 | ((size - 1) << 5)]) + index.to_bytes(size, "little"))


def _cv_index(cf, f):
    a = f.attr("ConstantValue")
    if a is None or len(a.data) < 2:
        return None
    return struct.unpack(">H", a.data[:2])[0]


def _uleb(v):
    out = bytearray()
    while True:
        b = v & 0x7F
        v >>= 7
        if v:
            out.append(b | 0x80)
        else:
            out.append(b)
            return bytes(out)


def _enc_const(p, cf, desc, cv_idx):
    """ConstantValue → DEX encoded_value（或字段类型的默认值）。"""
    e = cf.cp.entries[cv_idx] if cv_idx is not None else None
    if desc == "Ljava/lang/String;":
        if e is None:
            return bytes([0x1E])                    # VALUE_NULL
        idx = p.str_idx[cf.cp.utf8(e[1])]
        # DEX 的 VALUE_STRING 索引是 value_arg+1 字节小端，不是 uleb128
        # （uleb 会让 >127 的索引被 ART 读错一位，320 个字符串的类直接验签失败）。
        if idx < 0x100:
            nb = 1
        elif idx < 0x10000:
            nb = 2
        else:
            nb = 4
        return bytes([0x17 | ((nb - 1) << 5)]) + idx.to_bytes(nb, "little")
    if desc == "J":
        v = e[1] if e else 0
        if v >= (1 << 63):          # 常量池是 unsigned 64 位
            v -= 1 << 64
        return bytes([0x06 | (7 << 5)]) + struct.pack("<q", v)
    if desc == "D":
        v = e[1] if e else 0
        return bytes([0x11 | (7 << 5)]) + struct.pack("<Q", v)
    if desc == "F":
        v = (e[1] & 0xFFFFFFFF) if e else 0
        return bytes([0x10 | (3 << 5)]) + struct.pack("<I", v)
    if desc == "S":
        v = e[1] if e else 0
        return bytes([0x02 | (1 << 5)]) + struct.pack("<h", v)
    if desc == "C":
        v = e[1] if e else 0
        return bytes([0x03 | (1 << 5)]) + struct.pack("<H", v & 0xFFFF)
    if desc == "B":
        v = e[1] if e else 0
        v = v & 0xFF
        if v >= 128:
            v -= 256
        return bytes([0x00]) + struct.pack("<b", v)
    if desc == "Z":
        v = 1 if (e and e[1]) else 0
        # VALUE_BOOLEAN：值在 value_arg，无负载字节（带负载会被 ART 判错）。
        return bytes([0x1F | (v << 5)])
    v = e[1] if e else 0
    if desc[:1] in ("L", "["):
        return bytes([0x1E])                    # 引用类型默认 null
    return bytes([0x04 | (3 << 5)]) + struct.pack("<i", v)


def _static_values_blob(cf, p, cname):
    stat = sorted([f for f in cf.fields if f.access & 0x0008],
                  key=lambda f: p.field_idx[(cname, f.name, f.descriptor)])
    if not stat:
        return None
    cvs = [_cv_index(cf, f) for f in stat]
    # DEX 的 static_values 必须覆盖**全部**静态字段（位置对应），
    # 缺失的用类型默认值补齐；只写到最后一个常量会让 ART 把后续 padding
    # 当成新 value → `Bogus encoded_value value_type`。
    out = bytearray(_uleb(len(stat)))
    for i, f in enumerate(stat):
        out += _enc_const(p, cf, f.descriptor, cvs[i])
    return bytes(out)


def normalize_class_name(internal_name):
    if internal_name.startswith("["):
        return internal_name
    return "L" + internal_name + ";"


# JVM 指令里带 u2 常量池索引的 opcode。
# 探针 opcode 不在此列：它们携带 u1/u2 混合操作数。
_CP_U2_OPS = frozenset({
    0x12, 0x13, 0x14,            # ldc / ldc_w / ldc2_w
    0xB2, 0xB3, 0xB4, 0xB5,      # get/put static/field
    0xB6, 0xB7, 0xB8, 0xB9,      # invoke virtual/special/static/interface
})

_CALL_OPS = frozenset({0xB6, 0xB7, 0xB8, 0xB9})
_FIELD_OPS = frozenset({0xB2, 0xB3, 0xB4, 0xB5})


def _shorty_char(desc):
    # shorty 里所有数组（含 [B/[I/[Ljava...;）统一记作 L
    if desc.startswith("["):
        return "L"
    return "L" if desc.startswith("L") else desc[0]


def shorty_of(ret, params):
    return _shorty_char(ret) + "".join(_shorty_char(p) for p in params)


class _Cursor:
    """顺序写游标，append 且校验位置。"""

    def __init__(self):
        self.buf = bytearray()

    @property
    def pos(self):
        return len(self.buf)

    def u1(self, v):
        self.buf.append(v & 0xFF)

    def u2(self, v):
        self.buf += struct.pack("<H", v & 0xFFFF)

    def u4(self, v):
        self.buf += struct.pack("<I", v & 0xFFFFFFFF)

    def raw(self, b):
        self.buf += b

    def uleb(self, v):
        if v < 0:
            raise ValueError("uleb128 不接受负数: %d" % v)
        while True:
            b = v & 0x7F
            v >>= 7
            if v:
                self.buf.append(b | 0x80)
            else:
                self.buf.append(b)
                return

    def align(self, a=4):
        pad = (-len(self.buf)) % a
        if pad:
            self.buf += b"\x00" * pad


class DexBuilder:
    def __init__(self, pool):
        self.pool = pool
        self.classes = []
        self._seen = set()
        # (class_desc, name, proto_key) -> MappedCode；外部 freeez 后填
        self.mapped = {}
        self._annotation_models = {}

    # ───────────── 收集 ─────────────
    def add_class(self, cf):
        name = normalize_class_name(cf.name)
        if name in self._seen:
            return
        self._seen.add(name)
        self.classes.append(cf)
        p = self.pool
        self._annotation_models[id(cf)] = _AN.collect(cf, p)
        _register_signature(cf, cf, p)
        p.add_type(name)
        if cf.super_name:
            p.add_type(normalize_class_name(cf.super_name))
        for i in cf.interfaces:
            p.add_type(normalize_class_name(cf.cp.class_name(i)))
        for f in cf.fields:
            _register_signature(cf, f, p)
            p.add_type(f.descriptor)
            p.add_field(name, f.name, f.descriptor, f.access)
            if f.access & 0x0008:
                cv = _cv_index(cf, f)
                if cv is not None:
                    e = cf.cp.entries[cv]
                    if e and e[0] == 8:
                        p.add_string(cf.cp.utf8(e[1]))
        for m in cf.methods:
            _register_signature(cf, m, p)
            ret, params = parse_method_desc(m.descriptor)
            p.add_type(ret)
            for prm in params:
                p.add_type(prm)
            p.add_proto(ret, params)
            p.add_method(name, m.name, (ret, tuple(params)))
        if cf.source:
            p.add_string(cf.source)

    # ───────────── 预处理 ─────────────
    def _finalize_pool(self):
        """收集轮结束后调用：补 shorty 字符串并冻结索引。"""
        p = self.pool
        for ret, params in list(p.protos.keys()):
            p.add_string(shorty_of(ret, params))
        p.freeze()

    def _prepare(self):
        p = self.pool
        if not p._frozen:
            raise RuntimeError("_prepare 必须在 _finalize_pool 之后调用")
        # normalize_class_name 对每个类只要算一次；以前写成排序 key 内联调用，
        # 排序要多次求值（多次比较），而且 emit 里补齐 shorty 后会再跑一遍 _prepare。
        _names = {id(c): normalize_class_name(c.name) for c in self.classes}
        # DEX 039 验证器要求 class_defs 按继承关系拓扑排序：
        # 父类与直接接口必须先于实现类定义（d8 产物实测 871 对 super、5036 个接口
        # 均满足）。仅按 type_idx 排会报
        # `Invalid class definition ordering: class ... defined before implemented
        #  interface ...`，ART 直接拒绝整个 dex。
        _by_name = {_names[id(c)]: c for c in self.classes}
        _seen = set()
        _order = []

        def _visit(c, stack):
            n = _names[id(c)]
            if n in _seen or n in stack:
                return
            stack.add(n)
            sup = c.super_name
            if sup and normalize_class_name(sup) in _by_name:
                _visit(_by_name[normalize_class_name(sup)], stack)
            for iidx in c.interfaces:
                inm = normalize_class_name(c.cp.class_name(iidx))
                if inm in _by_name:
                    _visit(_by_name[inm], stack)
            stack.discard(n)
            _seen.add(n)
            _order.append(c)

        for c in sorted(self.classes, key=lambda x: p.type_idx[_names[id(x)]]):
            _visit(c, set())
        self.classes = _order

        # 每类的字段/方法分组
        self._class_data = []
        self._sv_blobs = []
        _desc_cache = p._desc_cache
        for cf in self.classes:
            cname = _names[id(cf)]
            sf, inf, dm, vm = [], [], [], []
            for f in cf.fields:
                idx = p.field_idx[(cname, f.name, f.descriptor)]
                (sf if f.access & 0x0008 else inf).append((idx, f.access))
            for m in cf.methods:
                k = _desc_cache.get(m.descriptor)
                if k is None:
                    ret, params = parse_method_desc(m.descriptor)
                    k = (ret, tuple(params))
                    _desc_cache[m.descriptor] = k
                idx = p.method_idx[(cname, m.name, k)]
                code = m.attr("Code")
                cfg = self.mapped.get((cname, m.name, k))
                # mapped 里存的是已翻译好的代码或桩；缺失说明该方法的 class
                # 没经过 R3，只能回落桩（绝不能把 JVM 字节写进 dex）。
                if cfg is not None:
                    code = cfg
                elif code is not None:
                    from .assemble import _stub_for
                    code = _stub_for(m.descriptor, bool(m.access & 0x0008))
                access = m.access
                if access & ACC_SYNCHRONIZED:
                    access |= ACC_DECLARED_SYNCHRONIZED
                    if not (access & ACC_NATIVE):
                        access &= ~ACC_SYNCHRONIZED
                if m.name in ("<init>", "<clinit>"):
                    access |= ACC_CONSTRUCTOR
                # direct 方法 = static / private / 构造器（dex 规范）。
                # 不能把 ACC_ABSTRACT(0x0400) 或 ACC_NATIVE(0x0100) 当 direct：
                # 接口/抽象方法、native 实例方法都属于 virtual，错了会让
                # dexdump 报 `Direct/virtual method N(...) not in expected list`，
                # ART 整个 dex 拒绝加载（实测 LambdaSmoke$Six.f）。
                if m.access & (0x0008 | 0x0002) or m.name in ("<init>", "<clinit>"):
                    dm.append((idx, access, code))
                else:
                    vm.append((idx, access, code))
            # DEX 要求字段/方法按索引严格升序，否则 uleb 增量编码为负
            sf.sort(key=lambda x: x[0]); inf.sort(key=lambda x: x[0])
            dm.sort(key=lambda x: x[0]); vm.sort(key=lambda x: x[0])
            self._class_data.append((sf, inf, dm, vm))
            self._sv_blobs.append(
                _static_values_blob(cf, p, normalize_class_name(cf.name)))

        self._annotation_blobs = {}
        self._annotation_sets = {}
        self._parameter_lists = {}
        self._class_annotations = []

        def annotation_set(values, signature=None):
            items = [(p.type_idx[value[1]], _AN.encode(p, value)) for value in values]
            if signature is not None:
                items.append((p.type_idx[_SIGNATURE_TYPE], _signature_annotation(p, signature)))
            items.sort(key=lambda item: item[0])
            if len({index for index, _ in items}) != len(items):
                raise _AN.AnnotationError("Duplicate annotation type in declaration")
            if not items:
                return None
            key = tuple(blob for _, blob in items)
            for blob in key:
                self._annotation_blobs.setdefault(blob, blob)
            self._annotation_sets.setdefault(key, None)
            return key

        for cf in self.classes:
            cname = _names[id(cf)]
            class_values, field_values, method_values, parameter_values = self._annotation_models[id(cf)]
            class_set = annotation_set(class_values, _signature(cf, cf))
            fields = []
            methods = []
            parameters = []
            for field, values in field_values:
                key = annotation_set(values, _signature(cf, field))
                if key is not None:
                    fields.append((p.field_idx[(cname, field.name, field.descriptor)], key))
            for method, values in method_values:
                key = annotation_set(values, _signature(cf, method))
                if key is not None:
                    ret, params = parse_method_desc(method.descriptor)
                    index = p.method_idx[(cname, method.name, (ret, tuple(params)))]
                    methods.append((index, key))
            for method, slots in parameter_values:
                keys = tuple(annotation_set(values) for values in slots)
                if any(key is not None for key in keys):
                    self._parameter_lists.setdefault(keys, None)
                    ret, params = parse_method_desc(method.descriptor)
                    index = p.method_idx[(cname, method.name, (ret, tuple(params)))]
                    parameters.append((index, keys))
            self._class_annotations.append((class_set, sorted(fields), sorted(methods), sorted(parameters)))

        # type_list 去重（接口列表与 proto 参数共用一个池，同 key 不可写两次）
        seen = set()
        self._iface_keys = []
        for cf in self.classes:
            key = tuple(normalize_class_name(cf.cp.class_name(i)) for i in cf.interfaces)
            if key and key not in seen:
                seen.add(key)
                self._iface_keys.append(key)
        self._param_keys = []
        for ret, params in p.proto_list:
            key = tuple(params)
            if key and key not in seen:
                seen.add(key)
                self._param_keys.append(key)

    # ───────────── 布局 ─────────────
    def _layout(self):
        p = self.pool
        self._n_str = len(p.str_list)
        self._n_typ = len(p.type_list)
        self._n_pro = len(p.proto_list)
        self._n_fld = len(p.field_list)
        self._n_mth = len(p.method_list)
        self._n_cls = len(self.classes)

        self._str_ids_off = HEADER_ITEM_SIZE
        self._type_ids_off = self._str_ids_off + 4 * self._n_str
        self._proto_ids_off = self._type_ids_off + 4 * self._n_typ
        self._field_ids_off = self._proto_ids_off + 12 * self._n_pro
        self._method_ids_off = self._field_ids_off + 8 * self._n_fld
        self._class_defs_off = self._method_ids_off + 8 * self._n_mth
        self._data_off = _align4(self._class_defs_off + 32 * self._n_cls)

        cur = self._data_off

        # type_lists（接口 + proto 参数共用一池）
        self._tl_off = {}
        for key in self._iface_keys + self._param_keys:
            self._tl_off[key] = cur
            cur = _align4(cur + 4 + 2 * len(key))

        # string_data
        self._str_off = []
        for s in p.str_list:
            self._str_off.append(cur)
            # 长度字段是 UTF-16 码元数；字符串可能含孤立代理（classfile 用
            # surrogatepass 解码得到），编码时必须同样放行，否则全量构建会抛
            # UnicodeEncodeError。
            cur += uleb_size(len(s.encode("utf-16-le", "surrogatepass")) // 2) + len(mutf8(s)) + 1

        # code_item 先于 class_data：class_data 的 code_off 长度依赖实际偏移
        cur = _align4(cur)
        self._code_off = []
        for (sf, inf, dm, vm) in self._class_data:
            row = []
            for (_, _, code) in dm + vm:
                if code is None:
                    row.append(0)
                    continue
                row.append(cur)
                cur = _align4(cur + _code_item_size(code))
            self._code_off.append(row)

        # class_data
        cur = _align4(cur)
        self._cd_off = []
        for i, (sf, inf, dm, vm) in enumerate(self._class_data):
            if not (sf or inf or dm or vm):
                self._cd_off.append(0)
                continue
            self._cd_off.append(cur)
            # class_data_item 是纯 uleb 流，**不做 4 字节对齐**：
            # 多出的 00 填充会被 dexdump 当作下一条记录开头，导致
            # method_idx 读出垃圾值（实测报 0x1a >= 3）。
            cur += _class_data_size(sf, inf, dm, vm, self._code_off[i])

        # static_values（ConstantValue → encoded_array）
        cur = _align4(cur)
        cur = _align4(cur)
        self._sv_off = []
        for blob in self._sv_blobs:
            if blob is None:
                self._sv_off.append(0)
                continue
            self._sv_off.append(cur)
            cur += len(blob)

        cur = _align4(cur)
        self._annotation_off = {}
        for blob in self._annotation_blobs:
            self._annotation_off[blob] = cur
            cur += len(blob)
        cur = _align4(cur)
        self._annotation_set_off = {}
        for key in self._annotation_sets:
            self._annotation_set_off[key] = cur
            cur += 4 + 4 * len(key)
        self._parameter_list_off = {}
        for key in self._parameter_lists:
            self._parameter_list_off[key] = cur
            cur += 4 + 4 * len(key)
        self._annotations_directory_off = []
        for class_set, fields, methods, parameters in self._class_annotations:
            if class_set is None and not (fields or methods or parameters):
                self._annotations_directory_off.append(0)
                continue
            self._annotations_directory_off.append(cur)
            cur += 16 + 8 * (len(fields) + len(methods) + len(parameters))

        self._map_off = cur

    # ───────────── 写出 ─────────────
    def emit(self, debug_info=False):
        if not self.pool._frozen:
            self._finalize_pool()
        self._prepare()
        # R3 阶段会新增 proto（方法体里引用到的 Object.<init> 等），
        # 它们的 shorty 字符串没经过 _finalize_pool 那一轮补充，
        # 直接写 proto_ids 会 KeyError（实测 'ZLLZIL'）。
        # 这里在索引固定后、布局之前补齐缺失的 shorty。
        missing = []
        _seen = set()
        for r, ps in self.pool.proto_list:
            s = shorty_of(r, ps)
            if s in self.pool.str_idx or s in _seen:
                continue
            _seen.add(s)
            missing.append(s)
        if missing:
            self.pool._frozen = False
            for s in missing:
                self.pool.add_string(s)
            self.pool._dirty = True
            self.pool.freeze()
            self._prepare()
        self._layout()
        p = self.pool
        w = _Cursor()

        # header 占位
        w.raw(b"\x00" * HEADER_ITEM_SIZE)

        # string_ids
        assert w.pos == self._str_ids_off
        for o in self._str_off:
            w.u4(o)

        # type_ids
        assert w.pos == self._type_ids_off
        for desc in p.type_list:
            w.u4(p.str_idx[desc])

        # proto_ids
        assert w.pos == self._proto_ids_off
        for ret, params in p.proto_list:
            w.u4(p.str_idx[shorty_of(ret, params)])
            w.u4(p.type_idx[ret])
            w.u4(self._tl_off.get(tuple(params), 0))

        # field_ids
        assert w.pos == self._field_ids_off
        for cls, name, typ in p.field_list:
            w.u2(p.type_idx[cls])
            w.u2(p.type_idx[typ])
            w.u4(p.str_idx[name])

        # method_ids
        assert w.pos == self._method_ids_off
        for cls, name, proto_key in p.method_list:
            w.u2(p.type_idx[cls])
            w.u2(p.proto_idx[proto_key])
            w.u4(p.str_idx[name])

        # class_defs
        assert w.pos == self._class_defs_off
        for i, cf in enumerate(self.classes):
            cname = normalize_class_name(cf.name)
            iface_key = tuple(normalize_class_name(cf.cp.class_name(x)) for x in cf.interfaces)
            w.u4(p.type_idx[cname])
            w.u4(cf.access & 0xFFFF)
            w.u4(p.type_idx[normalize_class_name(cf.super_name)] if cf.super_name else NO_INDEX)
            w.u4(self._tl_off.get(iface_key, 0))
            w.u4(p.str_idx[cf.source] if cf.source else NO_INDEX)
            w.u4(self._annotations_directory_off[i])
            w.u4(self._cd_off[i])
            w.u4(self._sv_off[i])         # static_values_off

        w.align(4)
        assert w.pos == self._data_off

        # type_lists
        for key in self._iface_keys + self._param_keys:
            want = self._tl_off[key]
            assert w.pos == want, (w.pos, want)
            w.u4(len(key))
            for d in key:
                w.u2(p.type_idx[d])
            w.align(4)

        # string_data
        assert w.pos == self._str_off[0] if self._str_off else True
        for i, s in enumerate(p.str_list):
            assert w.pos == self._str_off[i], (w.pos, self._str_off[i])
            w.uleb(len(s.encode("utf-16-le", "surrogatepass")) // 2)
            w.raw(mutf8(s))
            w.u1(0)
        w.align(4)

        # code_item（先于 class_data）
        for i, (sf, inf, dm, vm) in enumerate(self._class_data):
            row = self._code_off[i]
            k = 0
            for (_, _, code) in dm + vm:
                off = row[k]; k += 1
                if not off:
                    continue
                assert w.pos == off, (w.pos, off)
                _write_code_item(w, code)
                w.align(4)

        # class_data（后于 code_item，code_off 已确定）
        for i, (sf, inf, dm, vm) in enumerate(self._class_data):
            if not self._cd_off[i]:
                continue
            assert w.pos == self._cd_off[i], (w.pos, self._cd_off[i])
            w.uleb(len(sf)); w.uleb(len(inf)); w.uleb(len(dm)); w.uleb(len(vm))
            prev = 0
            for idx, acc in sf:
                w.uleb(idx - prev); prev = idx
                w.uleb(acc & 0xFFFF)
            prev = 0
            for idx, acc in inf:
                w.uleb(idx - prev); prev = idx
                w.uleb(acc & 0xFFFF)
            row = self._code_off[i]
            k = 0
            prev = 0
            for idx, acc, _ in dm:
                w.uleb(idx - prev); prev = idx
                w.uleb(acc)
                w.uleb(row[k]); k += 1
            prev = 0
            for idx, acc, _ in vm:
                w.uleb(idx - prev); prev = idx
                w.uleb(acc)
                w.uleb(row[k]); k += 1

        # static_values 数据段：map 里是连续段，数组之间不能插对齐填充
        _first = True
        _first = True
        for i, blob in enumerate(self._sv_blobs):
            if blob is None:
                continue
            if _first:
                while w.pos < self._sv_off[i]:
                    w.raw(b"\x00")
                _first = False
            assert w.pos == self._sv_off[i], (w.pos, self._sv_off[i])
            w.raw(blob)
        w.align(4)

        for blob in self._annotation_blobs:
            assert w.pos == self._annotation_off[blob], (w.pos, self._annotation_off[blob])
            w.raw(blob)
        w.align(4)
        for key in self._annotation_sets:
            assert w.pos == self._annotation_set_off[key]
            w.u4(len(key))
            for blob in key:
                w.u4(self._annotation_off[blob])
        for key in self._parameter_lists:
            assert w.pos == self._parameter_list_off[key]
            w.u4(len(key))
            for annotations in key:
                w.u4(self._annotation_set_off[annotations] if annotations is not None else 0)
        for index, (class_set, fields, methods, parameters) in enumerate(self._class_annotations):
            offset = self._annotations_directory_off[index]
            if not offset:
                continue
            assert w.pos == offset, (w.pos, offset)
            w.u4(self._annotation_set_off[class_set] if class_set is not None else 0)
            w.u4(len(fields))
            w.u4(len(methods))
            w.u4(len(parameters))
            for member_index, value in fields + methods:
                w.u4(member_index)
                w.u4(self._annotation_set_off[value])
            for member_index, value in parameters:
                w.u4(member_index)
                w.u4(self._parameter_list_off[value])

        # map_list
        w.align(4)
        assert w.pos == self._map_off, (w.pos, self._map_off)
        entries = [(T_HEADER, 1, 0)]
        if self._n_str: entries.append((T_STRING_ID, self._n_str, self._str_ids_off))
        if self._n_typ: entries.append((T_TYPE_ID, self._n_typ, self._type_ids_off))
        if self._n_pro: entries.append((T_PROTO_ID, self._n_pro, self._proto_ids_off))
        if self._n_fld: entries.append((T_FIELD_ID, self._n_fld, self._field_ids_off))
        if self._n_mth: entries.append((T_METHOD_ID, self._n_mth, self._method_ids_off))
        if self._n_cls: entries.append((T_CLASS_DEF, self._n_cls, self._class_defs_off))
        if self._tl_off:
            entries.append((T_TYPE_LIST, len(self._tl_off), min(self._tl_off.values())))
        if self._str_off:
            entries.append((T_STRING_DATA, self._n_str, self._str_off[0]))
        cd = [x for x in self._cd_off if x]
        if cd:
            entries.append((T_CLASS_DATA, len(cd), min(cd)))
        sv = [x for x in getattr(self, "_sv_off", []) if x]
        if sv:
            entries.append((T_ENCODED_ARRAY, len(sv), min(sv)))
        if self._annotation_off:
            entries.append((T_ANNOTATION, len(self._annotation_off),
                            min(self._annotation_off.values())))
            entries.append((T_ANNOTATION_SET, len(self._annotation_set_off),
                            min(self._annotation_set_off.values())))
        if self._parameter_list_off:
            entries.append((T_ANNOTATION_SET_REF, len(self._parameter_list_off),
                            min(self._parameter_list_off.values())))
        directories = [offset for offset in self._annotations_directory_off if offset]
        if directories:
            entries.append((T_ANNOTATIONS_DIRECTORY, len(directories), min(directories)))
        codes = [x for row in self._code_off for x in row if x]
        if codes:
            entries.append((T_CODE, len(codes), min(codes)))
        entries.append((T_MAP_LIST, 1, self._map_off))
        entries.sort(key=lambda e: e[2])

        w.u4(len(entries))
        for typ, size, offset in entries:
            w.u2(typ)
            w.u2(0)
            w.u4(size)
            w.u4(offset)

        file_size = w.pos
        header = _build_header(
            file_size=file_size,
            map_off=self._map_off,
            data_off=self._data_off,
            n_str=self._n_str, str_ids_off=self._str_ids_off,
            n_typ=self._n_typ, type_ids_off=self._type_ids_off,
            n_pro=self._n_pro, proto_ids_off=self._proto_ids_off,
            n_fld=self._n_fld, field_ids_off=self._field_ids_off,
            n_mth=self._n_mth, method_ids_off=self._method_ids_off,
            n_cls=self._n_cls, class_defs_off=self._class_defs_off,
        )
        w.buf[0:HEADER_ITEM_SIZE] = header

        body = bytes(w.buf)
        sig = hashlib_sha1(body[32:])
        w.buf[12:32] = sig
        checksum = _adler32(bytes(w.buf[12:]))
        struct.pack_into("<I", w.buf, 8, checksum)
        return bytes(w.buf)


def _build_header(**f):
    h = bytearray()
    h += b"dex\n039\x00"
    h += struct.pack("<I", 0)          # checksum 占位
    h += b"\x00" * 20                  # signature 占位
    h += struct.pack(
        "<18I",
        f["file_size"], HEADER_ITEM_SIZE, 0x12345678,
        0, 0,
        f["map_off"],
        f["n_str"], f["str_ids_off"] if f["n_str"] else 0,
        f["n_typ"], f["type_ids_off"] if f["n_typ"] else 0,
        f["n_pro"], f["proto_ids_off"] if f["n_pro"] else 0,
        f["n_fld"], f["field_ids_off"] if f["n_fld"] else 0,
        f["n_mth"], f["method_ids_off"] if f["n_mth"] else 0,
        f["n_cls"], f["class_defs_off"] if f["n_cls"] else 0,
    )
    h += struct.pack("<II", f["file_size"] - f["data_off"], f["data_off"])
    assert len(h) == HEADER_ITEM_SIZE, len(h)
    return bytes(h)


def _class_data_size(sf, inf, dm, vm, code_off):
    n = uleb_size(len(sf)) + uleb_size(len(inf)) + uleb_size(len(dm)) + uleb_size(len(vm))
    prev = 0
    for idx, acc in sf:
        n += uleb_size(idx - prev) + uleb_size(acc & 0xFFFF); prev = idx
    prev = 0
    for idx, acc in inf:
        n += uleb_size(idx - prev) + uleb_size(acc & 0xFFFF); prev = idx
    prev = 0
    k = 0
    for idx, acc, _ in dm:
        n += uleb_size(idx - prev) + uleb_size(acc) + uleb_size(code_off[k]); k += 1; prev = idx
    prev = 0
    for idx, acc, _ in vm:
        n += uleb_size(idx - prev) + uleb_size(acc) + uleb_size(code_off[k]); k += 1; prev = idx
    # class_data_item 不做对齐：它是纯 uleb 流，补 00 会被当成下一条记录。
    return n


def _code_item_size(code):
    insns = code.insns if hasattr(code, "insns") else code.code
    # header 16 = registers/ins/outs/tries (4×u2) + debug_info_off(u4) + insns_size(u4)
    n = 16 + len(insns)
    n = _align4(n)
    tries, handlers, _ = _encode_tries(code)
    return n + len(tries) + len(handlers)


def _encode_tries(code):
    """根据 MappedCode.exception_table 生成 try_item[] + encoded_catch_handler_list。

    MappedCode.exception_table 是 JVM 异常表的映射结果，每行：
      (start_pc, end_pc, handler_pc, catch_type_idx, start_addr, end_addr,
       handler_addr)
    catch_type_idx=None 表示 catch-all；行序即 JVM 匹配优先级。

    DEX 的 try_item 必须按 start_addr 升序、互不重叠，所以这里以所有
    start/end 地址为切点，把重叠的 JVM 区间切成不重叠的段；同一段内按 JVM
    表顺序收集 handler，遇到 catch-all 就不再收集其后的（DEX 的 catch_all
    总在最后，之后的 typed 永远不可达，与 JVM 语义一致）。相邻且 handler
    列表相同的段合并。

    返回 (try_item 字节, 处理器列表字节, try 数量)。
    """
    rows = getattr(code, "exception_table", None) or []
    if not rows:
        return b"", b"", 0

    addrs = sorted({r[4] for r in rows} | {r[5] for r in rows})
    segments = []
    for a, b in zip(addrs, addrs[1:]):
        if b <= a:
            continue
        handlers = []
        seen = set()
        for r in rows:
            if r[4] <= a and b <= r[5]:
                item = (r[3], r[6])
                if item in seen:
                    continue
                seen.add(item)
                handlers.append(item)
                if r[3] is None:      # catch-all 之后的 typed 不可达
                    break
        if not handlers:
            continue
        hkey = tuple(handlers)
        if segments and segments[-1][1] == a and segments[-1][2] == hkey:
            segments[-1] = (segments[-1][0], b, hkey)
        else:
            segments.append((a, b, hkey))

    if not segments:
        return b"", b"", 0
    segments = _split_try_segments(code, segments)

    # handler 列表去重：相同 (type_addr 序列, catch-all addr) 只编码一份。
    order = []
    enc = []
    for _, _, hkey in segments:
        if hkey in enc:
            continue
        enc.append(hkey)
        order.append(_encode_handler(hkey))

    head = _uleb(len(order))
    offsets = {}
    body = bytearray()
    for i, hkey in enumerate(enc):
        offsets[hkey] = len(head) + len(body)
        body += order[i]
    handler_list = bytes(head) + bytes(body)

    try_items = bytearray()
    for start, end, hkey in segments:
        off = offsets[hkey]
        if off > 0xFFFF:
            raise ValueError(f"handler_off 超出 u2: {off}")
        # try_item 布局：u4 start_addr | u2 insn_count | u2 handler_off
        try_items += struct.pack("<IHH", start, end - start, off)
    return bytes(try_items), handler_list, len(segments)


def _split_try_segments(code, segments):
    """拆开超过 try_item u2 长度上限的区间，且不覆盖 switch/array payload。"""
    insns = code.insns if hasattr(code, "insns") else code.code
    units = struct.unpack("<%dH" % (len(insns) // 2), insns)
    spans = []
    boundaries = set()
    i = run_start = 0
    while i < len(units):
        word = units[i]
        if word in (0x0100, 0x0200, 0x0300):
            if run_start < i:
                spans.append((run_start, i))
            boundaries.add(i)
            if word == 0x0100:
                length = 4 + 2 * units[i + 1]
            elif word == 0x0200:
                length = 2 + 4 * units[i + 1]
            else:
                width = units[i + 1]
                size = units[i + 2] | (units[i + 3] << 16)
                length = 4 + (width * size + 1) // 2
            i += length
            run_start = i
            continue
        boundaries.add(i)
        i += DOP.instr_len(word & 0xff)
    if run_start < len(units):
        spans.append((run_start, len(units)))
    boundaries.add(len(units))

    out = []
    for start, end, hkey in segments:
        for span_start, span_end in spans:
            cur = max(start, span_start)
            stop = min(end, span_end)
            while cur < stop:
                limit = min(stop, cur + 0xffff)
                ends = [b for b in boundaries if cur < b <= limit]
                if not ends:
                    raise ValueError(f"try 区间无法按指令边界拆分: {cur}..{limit}")
                chunk_end = max(ends)
                out.append((cur, chunk_end, hkey))
                cur = chunk_end
    return out


def _encode_handler(hkey):
    """编码一个 encoded_catch_handler。

    sleb size > 0：紧跟 size 个 (type_idx, addr)，无 catch-all。
    sleb size <= 0：紧跟 abs(size) 个 typed，再跟 catch_all_addr。
    """
    typed = [p for p in hkey if p[0] is not None]
    has_all = len(typed) != len(hkey)
    out = bytearray(_sleb(-len(typed) if has_all else len(typed)))
    for tidx, addr in typed:
        out += _uleb(tidx)
        out += _uleb(addr)
    if has_all:
        out += _uleb(hkey[-1][1])
    return bytes(out)


def _write_code_item(w, code):
    insns = code.insns if hasattr(code, "insns") else code.code
    tries, handler_list, n_tries = _encode_tries(code)
    w.u2(getattr(code, "registers_size", code.max_locals))
    w.u2(getattr(code, "ins_size", 0))
    w.u2(getattr(code, "outs_size", 0))
    w.u2(n_tries)
    w.u4(0)  # debug_info_off
    if len(insns) % 2:
        raise ValueError(f"insns 字节数必须为偶数, got {len(insns)}")
    w.u4(len(insns) // 2)
    w.raw(insns)
    w.align(4)
    if n_tries:
        # try_item 必须紧贴在 insns（含 4 字节对齐填充）之后，
        # 紧跟 encoded_catch_handler_list；handler_off 相对后者首字节。
        w.raw(tries)
        w.raw(handler_list)


def hashlib_sha1(b):
    import hashlib
    return hashlib.sha1(b).digest()


def _adler32(data):
    MOD = 65521
    a = 1
    b = 0
    for i in range(0, len(data), 5552):
        for c in data[i:i + 5552]:
            a += c
            b += a
        a %= MOD
        b %= MOD
    return (b << 16) | a
