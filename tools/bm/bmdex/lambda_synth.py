"""invokedynamic → 合成类。dex 没有 invokedynamic，必须物化成普通类。

对每个 lambda/metafactory 调用点生成：

    final class Owner$$Lambda$N implements SAM界面 {
        private final <捕获...>;
        <init>(捕获...)      // 原样倒进字段
        SAM(callArgs...) { return ImplTarget(捕获..., callArgs...); }
        equals/hashCode
    }

调用点用 new-instance + invoke-direct 替身，语义等价于一次 LambdaMetafactory
在运行期做的链接，但**在打包期完成**，产物不需要 java.lang.invoke 支持。

差异点（相对 d8）：
  - d8 把捕获变量装进 Object[] 数组，字段名 arg$1..arg$N；
  - 本实现按真实类型逐个建字段（名字 cap$N），避免装箱/拆箱指令，
    生成体少两条 invoke-static，且不需要 Integer.valueOf 之类的运行时引用。
"""

import struct

from . import classfile as CF


# 常量池 tag（与 classfile 保持一致，这里只用到写侧）
_T_UTF8, _T_INT, _T_FLOAT, _T_LONG, _T_DOUBLE = 1, 3, 4, 5, 6
_T_CLASS, _T_STRING, _T_FIELD, _T_METHOD, _T_IFACE = 7, 8, 9, 10, 11
_T_NAT, _T_MHANDLE, _T_MTYPE, _T_INDY = 12, 15, 16, 18

_ACC_PRIVATE = 0x0002
_ACC_STATIC = 0x0008
_ACC_FINAL = 0x0010
_ACC_SUPER = 0x0020
_ACC_SYNTHETIC = 0x1000

# LambdaMetafactory 的 instantiatedMethodType 把泛型换成 primitive 时，
# 桥接方法要先把 Object 实参拆箱再交给实现方法（javac 生成的就是
# checkcast 包装类 + xxxValue()）。反向则要把 primitive 返回值装箱。
_BOX = {
    "Z": ("java/lang/Boolean", "booleanValue"),
    "B": ("java/lang/Byte", "byteValue"),
    "C": ("java/lang/Character", "charValue"),
    "S": ("java/lang/Short", "shortValue"),
    "I": ("java/lang/Integer", "intValue"),
    "J": ("java/lang/Long", "longValue"),
    "F": ("java/lang/Float", "floatValue"),
    "D": ("java/lang/Double", "doubleValue"),
}


class _PoolWriter:
    """只够合成类使用的极小常量池构造器：写Utf8/Class/NameAndType/... 。"""

    def __init__(self):
        # 索引从 1 起；entries[i] = (tag, ...payload)
        self.entries = [None]
        self._utf8 = {}

    def utf8(self, s):
        if s in self._utf8:
            return self._utf8[s]
        b = s.encode("utf-8") if isinstance(s, str) else s
        self.entries.append((_T_UTF8, b))
        i = len(self.entries) - 1
        self._utf8[s] = i
        return i

    def classref(self, internal):
        self.entries.append((_T_CLASS, self.utf8(internal)))
        return len(self.entries) - 1

    def nat(self, name, desc):
        self.entries.append((_T_NAT, self.utf8(name), self.utf8(desc)))
        return len(self.entries) - 1

    def methodref(self, owner, name, desc, *, interface=False):
        tag = _T_IFACE if interface else _T_METHOD
        self.entries.append((tag, self.classref(owner), self.nat(name, desc)))
        return len(self.entries) - 1

    def fieldref(self, owner, name, desc):
        self.entries.append((_T_FIELD, self.classref(owner), self.nat(name, desc)))
        return len(self.entries) - 1

    def serialize(self):
        out = bytearray(struct.pack(">H", len(self.entries)))
        for e in self.entries[1:]:
            tag = e[0]
            out.append(tag)
            if tag == _T_UTF8:
                b = e[1]
                out += struct.pack(">H", len(b))
                out += b
            elif tag in (_T_INT, _T_FLOAT):
                out += struct.pack(">i", e[1])
            elif tag == _T_LONG:
                out += struct.pack(">q", e[1])
                out.append(0)  # Long/Double 占两个槽
            elif tag == _T_DOUBLE:
                out += struct.pack(">d", e[1])
                out.append(0)
            elif tag == _T_CLASS:
                out += struct.pack(">H", e[1])
            elif tag in (_T_FIELD, _T_METHOD, _T_IFACE):
                out += struct.pack(">HH", e[1], e[2])
            elif tag == _T_NAT:
                out += struct.pack(">HH", e[1], e[2])
            else:
                raise ValueError(f"合成类不该出现 tag={tag}")
        return bytes(out)


class _Code:
    """Code 属性的最小字节序列生成器。"""

    def __init__(self, max_stack, max_locals):
        self.max_stack = max_stack
        self.max_locals = max_locals
        self.buf = bytearray()

    def op(self, *b):
        self.buf += bytes(b)
        return self

    def u2(self, v):
        self.buf += struct.pack(">H", v)
        return self

    def u1(self, v):
        self.buf.append(v & 0xFF)
        return self

    def i2(self, v):
        self.buf += struct.pack(">h", v)
        return self

    def serialize(self):
        code = bytes(self.buf)
        # exception_table_length = 0，attributes_count = 0
        return struct.pack(">HHI", self.max_stack, self.max_locals, len(code)) + code + struct.pack(">HH", 0, 0)


class _MethodWriter:
    def __init__(self, pool, name_idx, desc_idx, access):
        self.pool = pool
        self.name_idx = name_idx
        self.desc_idx = desc_idx
        self.access = access
        self.code = None  # _Code

    def serialize(self):
        out = struct.pack(">HHH", self.access, self.name_idx, self.desc_idx)
        if self.code is None:
            return out + struct.pack(">H", 0)
        code_attr = self.code.serialize()
        out += struct.pack(">H", 1)
        out += struct.pack(">HI", self.pool.utf8("Code"), len(code_attr)) + code_attr
        return out


def _load_local_kind(code, idx, kind):
    bases = {"i": (0x15, 0x1A), "l": (0x16, 0x1E), "f": (0x17, 0x22),
             "d": (0x18, 0x26), "a": (0x19, 0x2A)}
    generic, compact = bases[kind]
    if idx <= 3:
        code.op(compact + idx)
    else:
        code.op(generic, idx)


def _kind_of(desc):
    d = desc[0]
    if d == "J":
        return "l"
    if d in "IZBCS":
        return "i"
    if d == "F":
        return "f"
    if d == "D":
        return "d"
    if d in "L[":
        return "a"
    raise ValueError(f"不支持的参数类型 {desc}")


def _internal_of_desc(desc):
    """类型描述符 → class 常量名：对象去 L;，数组保留描述符。"""
    if desc.startswith("["):
        return desc
    return desc[1:-1]



def _ret_opcode(desc):
    if desc == "V":
        return 0xB1
    d = desc[0]
    if d == "J":
        return 0xAD
    if d == "F":
        return 0xAE
    if d == "D":
        return 0xAF
    if d in "L[":
        return 0xB0
    return 0xAC


def parse_desc(desc):
    """'I(Ljava/lang/String;J)' → ('I', ['Ljava/lang/String;', 'J'])"""
    assert desc[0] == "("
    i = 1
    params = []
    while desc[i] != ")":
        j = i
        while desc[j] == "[":
            j += 1
        if desc[j] == "L":
            j = desc.index(";", j) + 1
        else:
            j += 1
        params.append(desc[i:j])
        i = j
    return desc[i + 1:], params


def is_sam(desc):
    """LambdaMetafactory 的 SAM 方法签名是 (参数...)返回。"""
    return desc.startswith("(")


def slot_size(desc):
    return 2 if desc[0] in "JD" else 1


class LambdaSpec:
    """一个 invokedynamic 站点展开所需的事实。"""

    __slots__ = ("impl_owner", "impl_name", "impl_desc", "ref_kind",
                 "sam_name", "sam_desc", "captures", "instantiated", "interface_desc")

    def __init__(self, impl_owner, impl_name, impl_desc, ref_kind,
                 sam_name, sam_desc, captures, instantiated, interface_desc):
        self.impl_owner = impl_owner
        self.impl_name = impl_name
        self.impl_desc = impl_desc
        self.ref_kind = ref_kind
        self.sam_name = sam_name
        self.sam_desc = sam_desc
        self.captures = captures          # [(desc, jvm_slot)]
        self.instantiated = instantiated  # LambdaMetafactory 第 3 参：实例化后的 SAM 类型
        self.interface_desc = interface_desc


def decode_site(ctx, indy_idx):
    """从常量池还原一个 lambda 站点。非 LambdaMetafactory 返回 None。

    indy_site 的第三个返回值就是 bootstrap 方法句柄本身，形如
    (kind, owner, name, desc)，owner 即 LambdaMetafactory。

    合成类的接口取自 indy 描述符的返回类型 —— LambdaMetafactory 保证返回类型
    就是 SAM 接口，这是唯一可靠的来源（instantiatedMethodType 是擦除后的实现签名，
    泛型情况下与接口名不同）。

    结果挂到 Pool 上按 (类名, indy 索引) 缓存：同一个调用点在 R2/R2.5/R3
    三轮里各要解码一次，还要反复解常量池、重算描述符，不缓存就是纯浪费。
    """
    cache = ctx.pool._lambda_cache
    key = (ctx.owner, indy_idx)
    if key in cache:
        return cache[key]
    sam_name, sam_desc, (bsm_kind, bsm_owner, bsm_name, bsm_desc), args = ctx.indy_site(indy_idx)
    if "LambdaMetafactory" not in bsm_owner:
        cache[key] = None
        return None
    if bsm_name not in ("metafactory", "altMetafactory"):
        cache[key] = None
        return None
    try:
        spec = _decode_with(sam_name, sam_desc, args, ctx)
    except (ValueError, KeyError, IndexError):
        # 非标准 LambdaMetafactory 参数布局（如 bsm 静态参数是别的常量类型）。
        # 解不出来就当作不支持，交给调用方走 string-concat / 其它回退路径，
        # 不能让单个站点把整轮构建打断。
        cache[key] = None
        return None
    cache[key] = spec
    return spec

def _decode_with(sam_name, sam_desc, args, ctx):
    call_desc = sam_desc          # 调用点描述符（含捕获值），后面会被 SAM 签名覆盖
    if len(args) < 3:
        raise ValueError(f"LambdaMetafactory 参数不足 {len(args)}")

    # args = (samMethodType, implMethod:MethodHandle, instantiatedMethodType)
    sam_method_type = ctx.type_desc_of_const(args[0])
    inst = ctx.type_desc_of_const(args[2])
    h_kind, h_owner, h_name, h_desc = ctx.method_handle(args[1])

    # 实现接口取调用点 NameAndType 的返回类型（就是 SAM 接口）；
    # 合成类要实现的方法签名则取 samMethodType —— 调用点自带的 sam_desc
    # 是 lambda 工厂方法的签名（可能返回接口本身），不是 SAM 方法签名。
    ret, _params = parse_desc(sam_desc)
    if not ret.startswith("L") or not ret.endswith(";"):
        raise ValueError(f"SAM 返回类型不是接口: {ret}")
    if sam_method_type:
        sam_desc = sam_method_type

    # 捕获值 = impl 参数里比 SAM 方法多的那部分，按顺序位于栈上
    _, sam_params = parse_desc(sam_desc)
    # 捕获值 = 调用点描述符的形参 − SAM 形参（绑定方法引用的接收者只在
    # 调用点描述符里，impl_desc 不含接收者）
    _, call_params = parse_desc(call_desc)
    n_cap = len(call_params)
    caps = [(d, None) for d in call_params]

    return LambdaSpec(
        impl_owner=h_owner[1:-1] if h_owner.startswith("L") else h_owner,
        impl_name=h_name,
        impl_desc=h_desc,
        ref_kind=h_kind,
        sam_name=sam_name,
        sam_desc=sam_desc,
        captures=caps,
        instantiated=inst,
        interface_desc=ret,
    )


def build_synthetic_class(spec, captured, class_name, source=None):
    """生成一个实现 SAM 的合成类。

    captured: [(desc, jvm_slot)] —— 调用点处从局部变量捕获的值，按出现顺序。
    class_name: 合成类内部名，例如 'p/Hello$$Lambda$1'。
    """
    w = _PoolWriter()

    this_idx = w.classref(class_name)
    super_idx = w.classref("java/lang/Object")
    iface_idx = w.classref(_iface_internal(spec))

    # 字段：捕获值
    field_defs = []
    for i, (desc, _slot) in enumerate(captured):
        field_defs.append((w.utf8(f"cap${i}"), w.utf8(desc), desc))

    ret, params = parse_desc(spec.sam_desc)
    impl_ret, impl_params = parse_desc(spec.impl_desc)
    is_constructor_target = spec.ref_kind == 8
    if is_constructor_target:
        if spec.impl_name != "<init>" or impl_ret != "V" or ret[:1] not in ("L", "V"):
            raise ValueError("Invalid REF_newInvokeSpecial constructor method reference")
        impl_ret = "L" + spec.impl_owner + ";"
    # LambdaMetafactory 的 instantiatedMethodType 是 SAM 方法签名把泛型换成
    # 具体类型后的形态，SAM 桥接方法必须按它 checkcast 实参（javac 生成的
    # lambda 类就是这么做）。用 SAM 的擦除签名（通常是 Object）去调实现方法，
    # ART 会报参数类型不匹配。
    _, inst_params = parse_desc(spec.instantiated) if spec.instantiated else (None, [])

    # 必须在 w.serialize() 前把方法体用的 Utf8 全部登记，否则索引指向不存在的槽
    w.utf8("Code")

    # 构造器 (捕获类型...)V
    ctor_desc = "(" + "".join(d for d, _ in captured) + ")V"
    ctor = _MethodWriter(w, w.utf8("<init>"), w.utf8(ctor_desc), 0x0001)
    c = _Code(2, 1 + sum(slot_size(d) for d, _ in captured))
    c.op(0x2A)  # aload_0
    c.op(0xB7).u2(w.methodref("java/lang/Object", "<init>", "()V"))  # invokespecial super.<init>
    argv_slot = 1
    for i, (desc, _slot) in enumerate(captured):
        c.op(0x2A)  # aload_0
        _load_local_kind(c, argv_slot, _kind_of(desc))
        c.op(0xB5).u2(w.fieldref(class_name, f"cap${i}", desc))  # putfield
        argv_slot += slot_size(desc)
    c.op(0xB1)  # return
    ctor.code = c

    # SAM 实现：this.cap$i ... + 参数 → 调 impl
    sam = _MethodWriter(w, w.utf8(spec.sam_name), w.utf8(spec.sam_desc), 0x0001)
    sam_locals = 1 + sum(slot_size(d) for d in params)

    target_params = list(impl_params)
    if spec.ref_kind in (5, 7, 9):
        receiver = spec.impl_owner if spec.impl_owner.startswith("[") else "L" + spec.impl_owner + ";"
        target_params.insert(0, receiver)
    _cap_off = len(captured)

    def _param_target(j, desc):
        # 拆箱与否看实现方法的形参类型：instantiatedMethodType 里可能是
        # 包装类（如 Integer），但实现方法要 primitive I，桥接必须
        # checkcast Integer + intValue。捕获值占据了 impl 形参的前缀。
        k = _cap_off + j
        if k < len(target_params) and target_params[k] not in ("V",):
            return target_params[k]
        return inst_params[j] if j < len(inst_params) else None

    unbox_extra = 0
    for j, desc in enumerate(params):
        t = _param_target(j, desc)
        if t and t in _BOX and desc[:1] in ("L", "["):
            unbox_extra += slot_size(t) - slot_size(desc)
    sam_stack = (2 + sum(slot_size(d) for d, _ in captured)
                 + sum(slot_size(d) for d in params) + unbox_extra
                 + (slot_size(impl_ret) if impl_ret[:1] not in ("L", "[") else 0))
    s = _Code(sam_stack, sam_locals)

    is_static_target = spec.ref_kind in (6,)  # REF_invokeStatic
    if is_constructor_target:
        s.op(0xBB).u2(w.classref(spec.impl_owner))
        s.op(0x59)
    for i, (desc, _slot) in enumerate(captured):
        s.op(0x2A)  # aload_0
        s.op(0xB4).u2(w.fieldref(class_name, f"cap${i}", desc))  # getfield
    argv_slot = 1
    for j, desc in enumerate(params):
        _load_local_kind(s, argv_slot, _kind_of(desc))
        # Metafactory 桥接方法接收的是 SAM 的擦除形参类型（通常是 Object），
        # 而实现方法要求更具体的类型。javac 生成的 lambda 类在这里会插
        # checkcast，缺失时 ART 报
        # `register v5 has type Reference: java.lang.Object but expected
        #  Precise Reference: ...JsonBuilder` 并拒整个合成类（JsonKt$$Lambda$177）。
        # 目标类型取 instantiated 形参；拿不到时退回 impl 形参（无捕获场景）。
        target = _param_target(j, desc)
        if _kind_of(desc) == "a" and target and target[:1] in ("L", "[") \
                and target != "Ljava/lang/Object;":
            s.op(0xC0).u2(w.classref(_internal_of_desc(target)))
        elif _kind_of(desc) == "a" and target and target in _BOX:
            # Object → primitive：拆箱（checkcast 包装类 + xxxValue）
            box_cls, value_fn = _BOX[target]
            s.op(0xC0).u2(w.classref(box_cls))
            s.op(0xB6).u2(w.methodref(box_cls, value_fn, "()" + target))
        argv_slot += slot_size(desc)

    if is_constructor_target:
        s.op(0xB7).u2(w.methodref(spec.impl_owner, spec.impl_name, spec.impl_desc))
        if ret == "V":
            s.op(0x57)
    elif is_static_target:
        s.op(0xB8).u2(w.methodref(spec.impl_owner, spec.impl_name, spec.impl_desc))
    elif spec.ref_kind == 9:
        # 接口方法引用必须 invokeinterface，并按实参槽数填 count
        s.op(0xB9).u2(w.methodref(spec.impl_owner, spec.impl_name, spec.impl_desc, interface=True))
        cnt = 1 + sum(slot_size(d) for d in impl_params)
        s.u1(cnt).u1(0)
    else:
        s.op(0xB6).u2(w.methodref(spec.impl_owner, spec.impl_name, spec.impl_desc))
    # 返回值：实现方法出 primitive 而 SAM 返回引用时装箱。
    if impl_ret in _BOX and ret[:1] in ("L", "["):
        box_cls, _ = _BOX[impl_ret]
        s.op(0xB8).u2(w.methodref(box_cls, "valueOf",
                                 "(" + impl_ret + ")L" + box_cls + ";"))
    s.op(_ret_opcode(ret))
    sam.code = s

    # 拼 class 文件
    out = bytearray()
    out += struct.pack(">IHH", 0xCAFEBABE, 0, 52)
    out += w.serialize()
    out += struct.pack(">HHH", _ACC_FINAL | _ACC_SUPER | _ACC_SYNTHETIC, this_idx, super_idx)
    out += struct.pack(">H", 1) + struct.pack(">H", iface_idx)
    out += struct.pack(">H", len(field_defs))
    for name_idx, desc_idx, _ in field_defs:
        out += struct.pack(">HHH", _ACC_PRIVATE | _ACC_FINAL, name_idx, desc_idx)
        out += struct.pack(">H", 0)
    # 方法数 = 2；注意 _MethodWriter.pool 指向 w
    out += struct.pack(">H", 2)
    out += ctor.serialize()
    out += sam.serialize()
    # 类属性
    attrs = 0
    out += struct.pack(">H", attrs)
    return bytes(out)


def _iface_internal(spec):
    """合成类的接口内部名：全限定限定类型是 L 开头即取中段，否则补 Object。"""
    it = spec.interface_desc
    if it and it.startswith("L"):
        return it[1:-1]
    return "java/lang/Object"
