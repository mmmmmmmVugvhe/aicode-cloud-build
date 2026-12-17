"""把 ClassFile 常量池和 dex Pool 桥接成 jvm2dalvik 需要的 ctx 接口。

常量池 tag（JVMS 4.4）：
  3 Integer  4 Float  5 Long  6 Double  7 Class  8 String
  9 Fieldref 10 Methodref 11 InterfaceMethodref 12 NameAndType
"""

import struct

from . import classfile as cf


def utf16_sort_key(s):
    """dex string_ids 的排序键：按 UTF-16 码元逐个比较。

    Python 的 str 比较是码点序，与 UTF-16 码元序在「增补平面字符 vs
    U+E000..U+FFFF」上不一致（U+10000 的首码元是 0xD800，小于 0xFFFF）。
    dex 规范与 ART 的 FindStringId 都按码元序二分，故这里显式展开成码元元组。
    """
    b = s.encode("utf-16-le", "surrogatepass")
    return struct.unpack("<%dH" % (len(b) // 2), b)

_TAG_INT = 3
_TAG_FLOAT = 4
_TAG_LONG = 5
_TAG_DOUBLE = 6
_TAG_CLASS = 7
_TAG_STRING = 8
_TAG_FIELD = 9
_TAG_METHOD = 10
_TAG_IFACE = 11
_TAG_NAT = 12
_TAG_MHANDLE = 15
_TAG_MTYPE = 16
_TAG_INDY = 18

_KIND = {
    _TAG_INT: "int",
    _TAG_FLOAT: "float",
    _TAG_LONG: "long",
    _TAG_DOUBLE: "double",
    _TAG_CLASS: "class",
    _TAG_STRING: "string",
}


def _desc_to_dex_type(desc):
    """JVM 描述符 → dex 类型索引用的类型串。

    'I' -> 'I'、'[I' -> '[I'、'Ljava/lang/String;' -> 'Ljava/lang/String;'
    与 dex 一致，无需转换；primitive 单字母也一致。
    """
    return desc


class Bridge:
    """实现 jvm2dalvik 文档里列出的 ctx 协议。"""

    __slots__ = ("cp", "pool", "bootstrap_methods", "owner", "lambdas", "super_owner",
                 "_lam_seen")

    def __init__(self, cp, pool, bootstrap_methods=(), owner=None, super_owner=None):
        self.cp = cp
        self.pool = pool
        self.bootstrap_methods = bootstrap_methods
        self.owner = owner
        self.super_owner = super_owner
        self.lambdas = []
        self._lam_seen = set()

    # ── lambda 合成 ──

    def owner_internal(self):
        """当前类的内部名（'p/Hello'），用于命名合成类。"""
        if self.owner is None:
            raise ValueError("Bridge 未绑定类名，无法合成 lambda")
        return self.owner

    def is_super_method(self, target_owner, self_internal):
        """invokespecial 的目标是否为祖先类方法（应译成 invoke-super）。

        只靠单类信息无法走完整继承链，这里的判据是 JVM 规范可行的一条：
        invokespecial 的目标 owner 等于当前类的父类时必然是 invoke-super。
        父类由当前 ClassFile 的 super_class 给出，由调用方通过 super_owner 传入。
        """
        if target_owner == self_internal:
            return False
        sup = self.super_owner
        return sup is not None and target_owner == sup

    def register_lambda(self, internal_name, spec):
        """登记待生成的合成类；去重后由 assemble 在打包期产出。"""
        if internal_name in self._lam_seen:
            return
        self._lam_seen.add(internal_name)
        self.lambdas.append((internal_name, spec))

    # ── 常量池原始访问 ──

    def _entry(self, idx):
        e = self.cp.entries[idx]
        if e is None:
            raise ValueError(f"constant #{idx} 是 long/double 占位槽，不可直接引用")
        return e

    def utf8(self, idx):
        return self.cp.utf8(idx)

    # ── ctx: 字面量 ──

    def get(self, idx):
        """返回 (kind, value)：kind ∈ int/float/class/string/None。"""
        e = self._entry(idx)
        tag = e[0]
        kind = _KIND.get(tag)
        if kind is None:
            return (None, None)
        if kind in ("int", "float", "long", "double"):
            return (kind, e[1])
        # class / string 指向一个 Utf8
        return (kind, self.cp.utf8(e[1]))

    const_pool = property(lambda self: _PoolView(self))  # jvm2dalvik 用 ctx.const_pool.get(i)

    # ── ctx: 引用解析 ──

    def method_ref(self, idx):
        """(name, desc, owner_desc)"""
        e = self._entry(idx)
        if e[0] not in (_TAG_METHOD, _TAG_IFACE):
            raise ValueError(f"constant #{idx} 不是 Methodref")
        owner = self.cp.class_name(e[1])
        name, desc = self.cp.nat(e[2])
        # 数组类型（clone 等）的 owner 本身就是 dex 描述符，不能再包 L;。
        return (name, desc, owner if owner.startswith("[") else "L" + owner + ";")

    def field_ref(self, idx):
        """(name, desc, owner_desc)"""
        e = self._entry(idx)
        if e[0] != _TAG_FIELD:
            raise ValueError(f"constant #{idx} 不是 Fieldref")
        owner = self.cp.class_name(e[1])
        name, desc = self.cp.nat(e[2])
        return (name, desc, owner if owner.startswith("[") else "L" + owner + ";")

    def indy_desc(self, idx):
        """CONSTANT_InvokeDynamic → CallSite 描述符。

        invokedynamic 的 #2 是 NameAndType，其中 desc 即该调用点的完整方法签名；
        bootstrap 固定吃掉 (Lookup, String, MethodType[, 静态参数...])，
        折算到 JVM 栈上等价于「按 desc 描述的普通调用」，故栈增量与 CALL_OPS 同源。
        """
        e = self._entry(idx)
        if e[0] != _TAG_INDY:
            raise ValueError(f"constant #{idx} 不是 InvokeDynamic")
        _, desc = self.cp.nat(e[2])
        return desc

    def method_handle(self, idx):
        """CONSTANT_MethodHandle → (ref_kind, owner, name, desc)。"""
        _ck = (self.owner, idx)   # idx 是「当前类原池索引」，不同类的同号常量不同；
                                  # 全局按 idx 缓存会让 CrashHandler 拿到别的类的
                                  # mh#44（StringConcat 句柄），caps 全错
        c = self.pool._mh_cache.get(_ck)
        if c is not None:
            return c
        e = self._entry(idx)
        if e[0] != _TAG_MHANDLE:
            raise ValueError(f"constant #{idx} 不是 MethodHandle")
        ref_kind, ref_idx = e[1], e[2]
        target = self._entry(ref_idx)
        if target[0] in (_TAG_METHOD, _TAG_IFACE):
            owner = self.cp.class_name(target[1])
            name, desc = self.cp.nat(target[2])
        elif target[0] == _TAG_FIELD:
            owner = self.cp.class_name(target[1])
            name, desc = self.cp.nat(target[2])
        else:
            raise ValueError(f"MethodHandle #{idx} 引用了不支持的 tag {target[0]}")
        r = (ref_kind, owner if owner.startswith("[") else "L" + owner + ";",
             name, desc)
        self.pool._mh_cache[_ck] = r
        return r

    def indy_site(self, idx):
        """CONSTANT_InvokeDynamic → (sam_name, sam_desc, bsm, bsm_args_raw)。

        bsm_args_raw 保留常量池索引，由调用方按需解码：
        LambdaMetafactory 的参数是 (MethodType, MethodHandle[, MethodType])。
        """
        _ck = (self.owner, idx)
        c = self.pool._indy_cache.get(_ck)
        if c is not None:
            return c
        e = self._entry(idx)
        if e[0] != _TAG_INDY:
            raise ValueError(f"constant #{idx} 不是 InvokeDynamic")
        bsm_index, nat_index = e[1], e[2]
        sam_name, sam_desc = self.cp.nat(nat_index)
        if bsm_index >= len(self.bootstrap_methods):
            raise ValueError(f"BootstrapMethods #{bsm_index} 越界")
        ref, args = self.bootstrap_methods[bsm_index]
        r = (sam_name, sam_desc, self.method_handle(ref), args)
        self.pool._indy_cache[_ck] = r
        return r

    def string_idx(self, idx):
        e = self._entry(idx)
        if e[0] != _TAG_STRING:
            raise ValueError(f"constant #{idx} 不是 String")
        s = self.cp.utf8(e[1])
        return self.pool.string_index(s)

    def type_idx(self, internal_or_desc):
        return self.pool.type_index(_desc_to_dex_type(internal_or_desc))

    def class_name_from_const(self, idx):
        """Class 常量 → 内部名（不带 L;）。"""
        e = self._entry(idx)
        if e[0] != _TAG_CLASS:
            raise ValueError(f"constant #{idx} 不是 Class")
        return self.cp.utf8(e[1])

    def type_idx_from_const(self, idx):
        """Class 常量 → dex type_idx。

        CONSTANT_Class 的 utf8 是内部名（java/lang/String）或数组描述符（[Ljava/lang/String;）。
        前者需补 L..;，后者已是合法 dex 类型。
        """
        name = self.class_name_from_const(idx)
        return self.pool.type_index(name if name.startswith("[") else "L%s;" % name)

    def type_desc_of_const(self, idx):
        """Class 或 MethodType 常量 → JVM 类型/方法描述符。

        LambdaMetafactory 的 instantiatedMethodType 是 CONSTANT_MethodType，
        其 utf8 已经是完整方法描述符，直接返回。
        """
        e = self._entry(idx)
        if e[0] == _TAG_MTYPE:
            return self.cp.utf8(e[1])
        name = self.class_name_from_const(idx)
        return name if name.startswith("[") else "L%s;" % name

    def method_idx_for(self, owner, name, desc):
        return self.pool.method_index(owner, name, desc)

    def field_idx_for(self, owner, name, typ):
        return self.pool.field_index(owner, name, typ)


class _PoolView:
    """jvm2dalvik 内部写的是 ctx.const_pool.get(idx) -> (kind, val)。"""

    __slots__ = ("b",)

    def __init__(self, b):
        self.b = b

    def get(self, idx):
        return self.b.get(idx)
