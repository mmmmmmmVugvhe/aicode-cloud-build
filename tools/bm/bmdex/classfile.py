""".class 二进制格式读取。

只做读，不做语义解释。输出是扁平结构，由上层（dexgen）决定怎么组织。

JVMS 第 4 章。所有多字节整数大端。
"""

import struct


# ── 常量池 tag ──
CONSTANT_Utf8 = 1
CONSTANT_Integer = 3
CONSTANT_Float = 4
CONSTANT_Long = 5
CONSTANT_Double = 6
CONSTANT_Class = 7
CONSTANT_String = 8
CONSTANT_Fieldref = 9
CONSTANT_Methodref = 10
CONSTANT_InterfaceMethodref = 11
CONSTANT_NameAndType = 12
CONSTANT_MethodHandle = 15
CONSTANT_MethodType = 16
CONSTANT_Dynamic = 17
CONSTANT_InvokeDynamic = 18
CONSTANT_Module = 19
CONSTANT_Package = 20

# 属性名常量，避免反复查表
ATTR_CODE = "Code"
ATTR_CONSTANT_VALUE = "ConstantValue"
ATTR_SIGNATURE = "Signature"
ATTR_EXCEPTIONS = "Exceptions"
ATTR_INNER_CLASSES = "InnerClasses"
ATTR_ENCLOSING_METHOD = "EnclosingMethod"
ATTR_SOURCE_FILE = "SourceFile"
ATTR_LINE_NUMBER_TABLE = "LineNumberTable"
ATTR_LOCAL_VARIABLE_TABLE = "LocalVariableTable"
ATTR_LOCAL_VARIABLE_TYPE_TABLE = "LocalVariableTypeTable"
ATTR_STACK_MAP_TABLE = "StackMapTable"
ATTR_ANNOTATION_DEFAULT = "AnnotationDefault"
ATTR_RUNTIME_VISIBLE_ANNOTATIONS = "RuntimeVisibleAnnotations"
ATTR_RUNTIME_INVISIBLE_ANNOTATIONS = "RuntimeInvisibleAnnotations"
ATTR_RUNTIME_VISIBLE_PARAMETER_ANNOTATIONS = "RuntimeVisibleParameterAnnotations"
ATTR_RUNTIME_INVISIBLE_PARAMETER_ANNOTATIONS = "RuntimeInvisibleParameterAnnotations"
ATTR_RUNTIME_VISIBLE_TYPE_ANNOTATIONS = "RuntimeVisibleTypeAnnotations"
ATTR_RUNTIME_INVISIBLE_TYPE_ANNOTATIONS = "RuntimeInvisibleTypeAnnotations"
ATTR_ANNOTATION = "Annotation"
ATTR_BOOTSTRAP_METHODS = "BootstrapMethods"
ATTR_NEST_HOST = "NestHost"
ATTR_NEST_MEMBERS = "NestMembers"
ATTR_PERMITTED_SUBCLASSES = "PermittedSubclasses"
ATTR_RECORD = "Record"
ATTR_METHOD_PARAMETERS = "MethodParameters"


class Reader:
    """带越界检查的大端读取器。"""

    __slots__ = ("b", "p", "n")

    def __init__(self, data, pos=0):
        self.b = data
        self.p = pos
        self.n = len(data)

    def u1(self):
        v = self.b[self.p]
        self.p += 1
        return v

    def u2(self):
        v = struct.unpack_from(">H", self.b, self.p)[0]
        self.p += 2
        return v

    def u4(self):
        v = struct.unpack_from(">I", self.b, self.p)[0]
        self.p += 4
        return v

    def s1(self):
        v = struct.unpack_from(">b", self.b, self.p)[0]
        self.p += 1
        return v

    def s2(self):
        v = struct.unpack_from(">h", self.b, self.p)[0]
        self.p += 2
        return v

    def s4(self):
        v = struct.unpack_from(">i", self.b, self.p)[0]
        self.p += 4
        return v

    def bytes(self, k):
        v = self.b[self.p:self.p + k]
        if len(v) != k:
            raise EOFError("unexpected end of class file")
        self.p += k
        return v

    def skip(self, k):
        self.p += k


# ── 常量池条目的轻量表示 ──
# 用 tuple 存：(tag, payload...)，避免建 8 种类
#  Utf8        : (1, str)
#  Integer     : (3, int)
#  Float       : (4, float_ish int bits)
#  Long        : (5, int)
#  Double      : (6, int bits)
#  Class       : (7, name_index)
#  String      : (8, utf8_index)
#  Fieldref    : (9, class_index, nat_index)
#  Methodref   : (10, class_index, nat_index)
#  IfaceMref   : (11, class_index, nat_index)
#  NameAndType : (12, name_index, desc_index)
#  MethodHandle: (15, ref_kind, ref_index)
#  MethodType  : (16, desc_index)
#  Dynamic     : (17, bootstrap_index, nat_index)
#  InvokeDyn   : (18, bootstrap_index, nat_index)
#  Module      : (19, name_index)
#  Package     : (20, name_index)


def _read_modified_utf8(r):
    """读 CONSTANT_Utf8 的 modified UTF-8。

    与标准 UTF-8 的差别：U+0000 编成 C0 80；补充平面字符编成两个三字节序列
    （代理对各自编码）。这里还原成 Python str（可能含孤立代理，用 surrogatepass）。
    """
    n = r.u2()
    raw = r.bytes(n)
    if b"\xc0\x80" not in raw and b"\xed" not in raw:
        return raw.decode("utf-8", "surrogatepass")
    out = bytearray()
    i = 0
    ln = len(raw)
    while i < ln:
        c = raw[i]
        if c == 0xC0 and i + 1 < ln and raw[i + 1] == 0x80:
            out += b"\x00"
            i += 2
        else:
            out.append(c)
            i += 1
    return out.decode("utf-8", "surrogatepass")


class ConstantPool:
    """只读常量池视图。"""

    __slots__ = ("entries",)

    def __init__(self, entries):
        self.entries = entries  # list，下标即池索引；None 表示不可用槽（long/double 占位）

    def __getitem__(self, i):
        return self.entries[i]

    def utf8(self, i):
        e = self.entries[i]
        if e is None or e[0] != CONSTANT_Utf8:
            raise ValueError(f"constant #{i} is not Utf8")
        return e[1]

    def class_name(self, i):
        """#i 是 CONSTANT_Class，返回其内部名（a/b/C）。"""
        e = self.entries[i]
        if e is None or e[0] != CONSTANT_Class:
            raise ValueError(f"constant #{i} is not Class")
        return self.utf8(e[1])

    def nat(self, i):
        e = self.entries[i]
        if e is None or e[0] != CONSTANT_NameAndType:
            raise ValueError(f"constant #{i} is not NameAndType")
        return self.utf8(e[1]), self.utf8(e[2])

    def string(self, i):
        """#i 是 CONSTANT_String，返回其字面量。"""
        e = self.entries[i]
        if e is None or e[0] != 8:
            raise ValueError(f"constant #{i} is not String")
        return self.utf8(e[1])

    def method_handle(self, i):
        """返回 (ref_kind, ref_index)。ref_kind 1..9。"""
        e = self.entries[i]
        if e is None or e[0] != 15:
            raise ValueError(f"constant #{i} is not MethodHandle")
        return e[1], e[2]

    def method_type(self, i):
        """#i 是 CONSTANT_MethodType，返回方法描述符。"""
        e = self.entries[i]
        if e is None or e[0] != 16:
            raise ValueError(f"constant #{i} is not MethodType")
        return self.utf8(e[1])

    def ref(self, i):
        """#i 是 Fieldref/Methodref/InterfaceMethodref。

        返回 (tag, owner_class_name, member_name, member_desc)。
        """
        e = self.entries[i]
        if e is None or e[0] not in (9, 10, 11):
            raise ValueError(f"constant #{i} is not a member ref")
        owner = self.class_name(e[1])
        name, desc = self.nat(e[2])
        return e[0], owner, name, desc

    def int_value(self, i):
        e = self.entries[i]
        if e is None or e[0] != 3:
            raise ValueError(f"constant #{i} is not Integer")
        return e[1]


def parse_constant_pool(r):
    count = r.u2()
    entries = [None] * count
    i = 1
    while i < count:
        tag = r.u1()
        if tag == CONSTANT_Utf8:
            entries[i] = (1, _read_modified_utf8(r))
        elif tag == CONSTANT_Integer:
            entries[i] = (3, r.s4())
        elif tag == CONSTANT_Float:
            entries[i] = (4, r.u4())
        elif tag == CONSTANT_Long:
            hi = r.u4()
            lo = r.u4()
            entries[i] = (5, (hi << 32) | lo)
            i += 1
        elif tag == CONSTANT_Double:
            hi = r.u4()
            lo = r.u4()
            entries[i] = (6, (hi << 32) | lo)
            i += 1
        elif tag == CONSTANT_Class:
            entries[i] = (7, r.u2())
        elif tag == CONSTANT_String:
            entries[i] = (8, r.u2())
        elif tag == CONSTANT_Fieldref:
            entries[i] = (9, r.u2(), r.u2())
        elif tag == CONSTANT_Methodref:
            entries[i] = (10, r.u2(), r.u2())
        elif tag == CONSTANT_InterfaceMethodref:
            entries[i] = (11, r.u2(), r.u2())
        elif tag == CONSTANT_NameAndType:
            entries[i] = (12, r.u2(), r.u2())
        elif tag == CONSTANT_MethodHandle:
            entries[i] = (15, r.u1(), r.u2())
        elif tag == CONSTANT_MethodType:
            entries[i] = (16, r.u2())
        elif tag == CONSTANT_Dynamic:
            entries[i] = (17, r.u2(), r.u2())
        elif tag == CONSTANT_InvokeDynamic:
            entries[i] = (18, r.u2(), r.u2())
        elif tag == CONSTANT_Module:
            entries[i] = (19, r.u2())
        elif tag == CONSTANT_Package:
            entries[i] = (20, r.u2())
        else:
            raise ValueError(f"unknown constant pool tag {tag} at #{i}")
        i += 1
    return ConstantPool(entries)


# ── 属性 ──

class Attribute:
    """通用属性：保留原始字节，按需二次解析。"""

    __slots__ = ("name", "data")

    def __init__(self, name, data):
        self.name = name
        self.data = data

    def __repr__(self):
        return f"<Attribute {self.name} {len(self.data)}B>"


class CodeAttribute:
    __slots__ = ("name", "max_stack", "max_locals", "code", "exception_table", "attributes")

    def __init__(self, max_stack, max_locals, code, exception_table, attributes):
        self.name = ATTR_CODE
        self.max_stack = max_stack
        self.max_locals = max_locals
        self.code = code
        self.exception_table = exception_table  # list[(start_pc, end_pc, handler_pc, catch_type)]
        self.attributes = attributes

    def __repr__(self):
        return f"<Code stack={self.max_stack} locals={self.max_locals} {len(self.code)}B>"


class MemberInfo:
    __slots__ = ("access", "name", "descriptor", "attributes")

    def __init__(self, access, name, descriptor, attributes):
        self.access = access
        self.name = name
        self.descriptor = descriptor
        self.attributes = attributes

    def attr(self, name):
        for a in self.attributes:
            if a.name == name:
                return a
        return None

    def __repr__(self):
        return f"<Member {self.name}{self.descriptor}>"


def _OPS_DECODE(op):
    from . import jvmops as _j
    return _j.decode(op)


def _scan_indy(cp, member, mi, code):
    out = []
    pc = 0
    n = len(code)
    while pc < n:
        op = code[pc]
        name, w, _spec = _OPS_DECODE(op)
        if name == "invokedynamic":
            cp_i = struct.unpack_from(">H", code, pc + 1)[0]
            e = cp[cp_i]
            if e and e[0] == 18:  # CONSTANT_InvokeDynamic
                bsm_i, nat_i = e[1], e[2]
                mname, mdesc = cp.nat(nat_i)
                out.append((mi, pc, cp_i, bsm_i, mname, mdesc))
        pc += 1 + w
    return out


class ClassFile:
    __slots__ = (
        "minor", "major", "cp", "access", "this_class", "super_class",
        "interfaces", "fields", "methods", "attributes", "source",
        "bootstrap_methods",
    )

    def __init__(self, **kw):
        for k, v in kw.items():
            setattr(self, k, v)

    @property
    def name(self):
        return self.cp.class_name(self.this_class)

    @property
    def super_name(self):
        return self.cp.class_name(self.super_class) if self.super_class else None

    @property
    def invokedynamic_sites(self):
        """解析所有 invokedynamic 调用点。

        返回 [(method_index, local_pc, cp_index, bootstrap_index, indy_name, indy_desc)]。
        """
        out = []
        for mi, m in enumerate(self.methods):
            code_attr = m.attr(ATTR_CODE)
            if code_attr is None:
                continue
            out.extend(_scan_indy(self.cp, m, mi, code_attr.code))
        return out


def _parse_attributes(r, cp):
    count = r.u2()
    out = []
    for _ in range(count):
        name_i = r.u2()
        length = r.u4()
        name = cp.utf8(name_i)
        data = r.bytes(length)
        if name == ATTR_CODE:
            cr = Reader(data)
            max_stack = cr.u2()
            max_locals = cr.u2()
            code_len = cr.u4()
            code = cr.bytes(code_len)
            etl = cr.u2()
            et = []
            for _ in range(etl):
                et.append((cr.u2(), cr.u2(), cr.u2(), cr.u2()))
            sub = _parse_attributes(cr, cp)
            out.append(CodeAttribute(max_stack, max_locals, code, et, sub))
        else:
            out.append(Attribute(name, data))
    return out


def _parse_members(r, cp):
    count = r.u2()
    out = []
    for _ in range(count):
        access = r.u2()
        name = cp.utf8(r.u2())
        desc = cp.utf8(r.u2())
        attrs = _parse_attributes(r, cp)
        out.append(MemberInfo(access, name, desc, attrs))
    return out


def parse(data):
    """.class bytes → ClassFile。"""
    r = Reader(data)
    magic = r.u4()
    if magic != 0xCAFEBABE:
        raise ValueError(f"not a class file (magic=0x{magic:08x})")
    minor = r.u2()
    major = r.u2()
    cp = parse_constant_pool(r)
    access = r.u2()
    this_class = r.u2()
    super_class = r.u2()
    ifc_count = r.u2()
    interfaces = [r.u2() for _ in range(ifc_count)]
    fields = _parse_members(r, cp)
    methods = _parse_members(r, cp)
    attrs = _parse_attributes(r, cp)
    source = None
    for a in attrs:
        if a.name == ATTR_SOURCE_FILE:
            source = cp.utf8(struct.unpack_from(">H", a.data, 0)[0])
    bsm = _parse_bootstrap_methods(cp, attrs)
    return ClassFile(
        minor=minor, major=major, cp=cp, access=access,
        this_class=this_class, super_class=super_class,
        interfaces=interfaces, fields=fields, methods=methods,
        attributes=attrs, source=source, bootstrap_methods=bsm,
    )


def _parse_bootstrap_methods(cp, attrs):
    """解析 BootstrapMethods 属性 → [(method_handle_index, [arg_index...]), ...]。

    method_handle_index 指向 CONSTANT_MethodHandle，arg 指向常量池项
    （通常是 MethodType / MethodHandle / String / Integer 等）。
    """
    for a in attrs:
        if a.name != ATTR_BOOTSTRAP_METHODS:
            continue
        r = Reader(a.data)
        count = r.u2()
        out = []
        for _ in range(count):
            ref = r.u2()
            nargs = r.u2()
            args = [r.u2() for _ in range(nargs)]
            out.append((ref, args))
        return out
    return []


def parse_file(path):
    with open(path, "rb") as f:
        return parse(f.read())
