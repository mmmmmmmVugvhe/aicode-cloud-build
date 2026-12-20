"""JVM opcode 表 + 栈效应模型。

只做「切指令边界」和「算栈深变化」两件事，不涉及 dalvik。

decode(op) → (name, operand_width, target_resolver)

target_resolver(pc, args) 只在分支指令上非空，负责算出 JVM 目标 pc；
它是 JVM 语义（相对偏移），不是 dalvik 语义。
"""

import struct

# 名称 → (操作数宽度, 是否有目标, 目标宽度/是否大端 s4)
_TABLE = {}


def _reg(lo, hi, width, has_target=False, target_kind=None):
    for op in range(lo, hi + 1):
        _TABLE[op] = (width, has_target, target_kind)


# ── 变长操作数宽度表（JVMS §6）──
_SIMPLE = {
    0x00: 0,   # nop
    # 0x01 aconst_null, 0x02-0x08 iconst, 0x09-0x0a lconst, 0x0b-0x0d fconst,
    # 0x0e-0x0f dconst, 0x10 bipush(1), 0x11 sipush(2), 0x12 ldc(1)...
}
for op in [0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08,
           0x09, 0x0a, 0x0b, 0x0c, 0x0d, 0x0e, 0x0f,
           0x2e, 0x2f, 0x30, 0x31, 0x32, 0x33, 0x34, 0x35,
           0x4e, 0x4f, 0x50, 0x51, 0x52, 0x53, 0x54, 0x55,
           0x56, 0x57, 0x58, 0x59, 0x5a, 0x5b, 0x5c, 0x5d,
           0x5e, 0x5f, 0x60, 0x61, 0x62, 0x63, 0x64, 0x65,
           0x66, 0x67, 0x68, 0x69, 0x6a, 0x6b, 0x6c, 0x6d,
           0x6e, 0x6f, 0x70, 0x71, 0x72, 0x73, 0x74, 0x75,
           0x76, 0x77, 0x78, 0x79, 0x7a, 0x7b, 0x7c, 0x7d,
           0x7e, 0x7f, 0x80, 0x81, 0x82, 0x83,
           0x94, 0x95, 0x96, 0x97, 0x98,
           0xac, 0xad, 0xae, 0xaf, 0xb0, 0xb1,
           0xbe, 0xbf, 0xc2, 0xc3]:
    _TABLE[op] = (0, False, None)

for op in [0x10, 0x15, 0x16, 0x17, 0x18, 0x19, 0x36, 0x37, 0x38, 0x39, 0x3a,
           0xbc]:                      # bipush, xload(1), xstore(1), newarray
    _TABLE[op] = (1, False, None)

# xload_0..3 / xstore_0..3：只有操作码没有操作数
for op in range(0x1a, 0x2e):
    _TABLE[op] = (0, False, None)
for op in range(0x3b, 0x4f):
    _TABLE[op] = (0, False, None)

for op in [0x11, 0x13, 0x14, 0x84, 0xb2, 0xb3, 0xb4, 0xb5, 0xb6, 0xb7, 0xb8,
           0xbb, 0xbd, 0xc0, 0xc1]:    # sipush, ldc_w, ldc2_w, iinc, get/put*, invoke*, new, anewarray, checkcast, instanceof
    _TABLE[op] = (2, False, None)

_TABLE[0x12] = (1, False, None)          # ldc
_TABLE[0xb9] = (4, False, None)          # invokeinterface
_TABLE[0xba] = (4, False, None)          # invokedynamic
_TABLE[0xc5] = (3, False, None)          # multianewarray
_TABLE[0xc8] = (4, True, "s4")           # goto_w
_TABLE[0xc9] = (4, True, "s4")           # jsr_w
_TABLE[0xc4] = (0, False, "wide")        # wide 特殊处理

# 条件跳转（s2 相对）
for op in range(0x99, 0xa9):             # ifXX, goto, jsr, ret
    _TABLE[op] = (2, True, "s2")
_TABLE[0xa9] = (1, False, None)          # ret 是 local 索引，不是目标
for op in [0xaa, 0xab]:                  # tableswitch / lookupswitch
    _TABLE[op] = (0, True, "switch")
for op in range(0xb6, 0xb9):
    pass

_NAME = {
    0x00: "nop", 0x01: "aconst_null",
    0x02: "iconst_m1", 0x03: "iconst_0", 0x04: "iconst_1", 0x05: "iconst_2",
    0x06: "iconst_3", 0x07: "iconst_4", 0x08: "iconst_5",
    0x09: "lconst_0", 0x0a: "lconst_1", 0x0b: "fconst_0", 0x0c: "fconst_1",
    0x0d: "fconst_2", 0x0e: "dconst_0", 0x0f: "dconst_1",
    0x10: "bipush", 0x11: "sipush", 0x12: "ldc", 0x13: "ldc_w", 0x14: "ldc2_w",
    0x15: "iload", 0x16: "lload", 0x17: "fload", 0x18: "dload", 0x19: "aload",
    0x1a: "iload_0", 0x1b: "iload_1", 0x1c: "iload_2", 0x1d: "iload_3",
    0x1e: "lload_0", 0x1f: "lload_1", 0x20: "lload_2", 0x21: "lload_3",
    0x22: "fload_0", 0x23: "fload_1", 0x24: "fload_2", 0x25: "fload_3",
    0x26: "dload_0", 0x27: "dload_1", 0x28: "dload_2", 0x29: "dload_3",
    0x2a: "aload_0", 0x2b: "aload_1", 0x2c: "aload_2", 0x2d: "aload_3",
    0x2e: "iaload", 0x2f: "laload", 0x30: "faload", 0x31: "daload",
    0x32: "aaload", 0x33: "baload", 0x34: "caload", 0x35: "saload",
    0x36: "istore", 0x37: "lstore", 0x38: "fstore", 0x39: "dstore", 0x3a: "astore",
    0x3b: "istore_0", 0x3c: "istore_1", 0x3d: "istore_2", 0x3e: "istore_3",
    0x3f: "lstore_0", 0x40: "lstore_1", 0x41: "lstore_2", 0x42: "lstore_3",
    0x43: "fstore_0", 0x44: "fstore_1", 0x45: "fstore_2", 0x46: "fstore_3",
    0x47: "dstore_0", 0x48: "dstore_1", 0x49: "dstore_2", 0x4a: "dstore_3",
    0x4b: "astore_0", 0x4c: "astore_1", 0x4d: "astore_2", 0x4e: "astore_3",
    0x4f: "iastore", 0x50: "lastore", 0x51: "fastore", 0x52: "dastore",
    0x53: "aastore", 0x54: "bastore", 0x55: "castore", 0x56: "sastore",
    0x57: "pop", 0x58: "pop2", 0x59: "dup", 0x5a: "dup_x1", 0x5b: "dup_x2",
    0x5c: "dup2", 0x5d: "dup2_x1", 0x5e: "dup2_x2", 0x5f: "swap",
    0x60: "iadd", 0x61: "ladd", 0x62: "fadd", 0x63: "dadd",
    0x64: "isub", 0x65: "lsub", 0x66: "fsub", 0x67: "dsub",
    0x68: "imul", 0x69: "lmul", 0x6a: "fmul", 0x6b: "dmul",
    0x6c: "idiv", 0x6d: "ldiv", 0x6e: "fdiv", 0x6f: "ddiv",
    0x70: "irem", 0x71: "lrem", 0x72: "frem", 0x73: "drem",
    0x74: "ineg", 0x75: "lneg", 0x76: "fneg", 0x77: "dneg",
    0x78: "ishl", 0x79: "lshl", 0x7a: "ishr", 0x7b: "lshr",
    0x7c: "iushr", 0x7d: "lushr", 0x7e: "iand", 0x7f: "land",
    0x80: "ior", 0x81: "lor", 0x82: "ixor", 0x83: "lxor",
    0x84: "iinc",
    0x85: "i2l", 0x86: "i2f", 0x87: "i2d", 0x88: "l2i", 0x89: "l2f",
    0x8a: "l2d", 0x8b: "f2i", 0x8c: "f2l", 0x8d: "f2d", 0x8e: "d2i",
    0x8f: "d2l", 0x90: "d2f", 0x91: "i2b", 0x92: "i2c", 0x93: "i2s",
    0x94: "lcmp", 0x95: "fcmpl", 0x96: "fcmpg", 0x97: "dcmpl", 0x98: "dcmpg",
    0x99: "ifeq", 0x9a: "ifne", 0x9b: "iflt", 0x9c: "ifge", 0x9d: "ifgt",
    0x9e: "ifle", 0x9f: "if_icmpeq", 0xa0: "if_icmpne", 0xa1: "if_icmplt",
    0xa2: "if_icmpge", 0xa3: "if_icmpgt", 0xa4: "if_icmple",
    0xa5: "if_acmpeq", 0xa6: "if_acmpne",
    0xa7: "goto", 0xa8: "jsr", 0xa9: "ret",
    0xaa: "tableswitch", 0xab: "lookupswitch",
    0xac: "ireturn", 0xad: "lreturn", 0xae: "freturn", 0xaf: "dreturn",
    0xb0: "areturn", 0xb1: "return",
    0xb2: "getstatic", 0xb3: "putstatic", 0xb4: "getfield", 0xb5: "putfield",
    0xb6: "invokevirtual", 0xb7: "invokespecial", 0xb8: "invokestatic",
    0xb9: "invokeinterface", 0xba: "invokedynamic",
    0xbb: "new", 0xbc: "newarray", 0xbd: "anewarray",
    0xbe: "arraylength", 0xbf: "athrow",
    0xc0: "checkcast", 0xc1: "instanceof",
    0xc2: "monitorenter", 0xc3: "monitorexit",
    0xc4: "wide", 0xc5: "multianewarray",
    0xc6: "ifnull", 0xc7: "ifnonnull",
    0xc8: "goto_w", 0xc9: "jsr_w",
}

_LOAD_KINDS = "ilfda"
for _i in range(4):
    for _k in range(5):
        _NAME[0x1a + _k * 4 + _i] = f"{_LOAD_KINDS[_k]}load_{_i}"
        _NAME[0x3b + _k * 4 + _i] = f"{_LOAD_KINDS[_k]}store_{_i}"

_XFORM = ["i2l", "i2f", "i2d", "l2i", "l2f", "l2d", "f2i", "f2l",
          "f2d", "d2i", "d2l", "d2f", "i2b", "i2c", "i2s",
          "lcmp", "fcmpl", "fcmpg", "dcmpl", "dcmpg"]
for _n, _op in enumerate(range(0x85, 0x99)):
    _NAME[_op] = _XFORM[_n]

# 转换/比较类：无操作数，操作码 0x85..0x98
for _op in range(0x85, 0x99):
    _TABLE[_op] = (0, False, None)

_TABLE[0x00] = (0, False, None)          # nop
_TABLE[0xc6] = (2, True, "s2")           # ifnull
_TABLE[0xc7] = (2, True, "s2")           # ifnonnull


def decode(op):
    """→ (name, operand_bytes, spec)；spec 是分支目标解析器的类型标记。"""
    if op in _TABLE:
        width, has_target, tkind = _TABLE[op]
    else:
        raise ValueError(f"未知 JVM opcode 0x{op:02x}")
    name = _NAME.get(op, f"op_{op:02x}")
    return name, width, tkind


# ── 栈效应 ──
CALL_OPS = {"invokevirtual", "invokespecial", "invokestatic",
            "invokeinterface", "invokedynamic"}
LOAD_OPS = {"iload", "lload", "fload", "dload", "aload"}
STORE_OPS = {"istore", "lstore", "fstore", "dstore", "astore"}
FIELD_OPS = {"getstatic", "putstatic", "getfield", "putfield"}
UNCOND_JUMP = {"goto", "goto_w", "jsr", "jsr_w", "ret",
               "tableswitch", "lookupswitch"}
RETURN = {"ireturn", "lreturn", "freturn", "dreturn", "areturn", "return"}

_DELTA = {
    "nop": 0, "aconst_null": 1,
    "iconst_m1": 1, "iconst_0": 1, "iconst_1": 1, "iconst_2": 1,
    "iconst_3": 1, "iconst_4": 1, "iconst_5": 1,
    "lconst_0": 2, "lconst_1": 2, "fconst_0": 1, "fconst_1": 1,
    "fconst_2": 1, "dconst_0": 2, "dconst_1": 2,
    "iload": 1, "lload": 2, "fload": 1, "dload": 2, "aload": 1,
    "istore": -1, "lstore": -2, "fstore": -1, "dstore": -2, "astore": -1,
    "iadd": -1, "ladd": -2, "fadd": -1, "dadd": -2,
    "isub": -1, "lsub": -2, "fsub": -1, "dsub": -2,
    "imul": -1, "lmul": -2, "fmul": -1, "dmul": -2,
    "idiv": -1, "ldiv": -2, "fdiv": -1, "ddiv": -2,
    "irem": -1, "lrem": -2, "frem": -1, "drem": -2,
    "ineg": 0, "lneg": 0, "fneg": 0, "dneg": 0,
    "ishl": -1, "lshl": -1, "ishr": -1, "lshr": -1,
    "iushr": -1, "lushr": -1, "iand": -1, "land": -2,
    "ior": -1, "lor": -2, "ixor": -1, "lxor": -2,
    "iinc": 0,
    "i2l": 1, "i2f": 0, "i2d": 1, "l2i": -1, "l2f": -1, "l2d": 0,
    "f2i": 0, "f2l": 1, "f2d": 1, "d2i": -1, "d2l": 0, "d2f": -1,
    "i2b": 0, "i2c": 0, "i2s": 0,
    "lcmp": -3, "fcmpl": -1, "fcmpg": -1, "dcmpl": -3, "dcmpg": -3,
    "ifeq": -1, "ifne": -1, "iflt": -1, "ifge": -1, "ifgt": -1, "ifle": -1,
    "if_icmpeq": -2, "if_icmpne": -2, "if_icmplt": -2, "if_icmpge": -2,
    "if_icmpgt": -2, "if_icmple": -2, "if_acmpeq": -2, "if_acmpne": -2,
    "ifnull": -1, "ifnonnull": -1,
    "goto": 0, "goto_w": 0, "jsr": 1, "jsr_w": 1, "ret": 0,
    "ireturn": -1, "lreturn": -2, "freturn": -1, "dreturn": -2,
    "areturn": -1, "return": 0,
    "arraylength": 0,
    "athrow": -1,
    "monitorenter": -1, "monitorexit": -1,
    "checkcast": 0, "instanceof": 0,
    "new": 1, "anewarray": 0,
    "newarray": 0,
    "iaload": -1, "laload": 0, "faload": -1, "daload": 0,
    "aaload": -1, "baload": -1, "caload": -1, "saload": -1,
    "iastore": -3, "lastore": -4, "fastore": -3, "dastore": -4,
    "aastore": -3, "bastore": -3, "castore": -3, "sastore": -3,
    "pop": -1, "pop2": -2, "dup": 1, "dup_x1": 1, "dup_x2": 1,
    "dup2": 2, "dup2_x1": 2, "dup2_x2": 2, "swap": 0,
}

for i in range(4):
    _DELTA[f"iload_{i}"] = 1
    _DELTA[f"lload_{i}"] = 2
    _DELTA[f"fload_{i}"] = 1
    _DELTA[f"dload_{i}"] = 2
    _DELTA[f"aload_{i}"] = 1
    _DELTA[f"istore_{i}"] = -1
    _DELTA[f"lstore_{i}"] = -2
    _DELTA[f"fstore_{i}"] = -1
    _DELTA[f"dstore_{i}"] = -2
    _DELTA[f"astore_{i}"] = -1

_FLOAT_TYPES = ("F",)


def _desc_width(desc):
    if desc == "V":
        return 0
    if desc in ("J", "D"):
        return 2
    return 1


def stack_delta(name, args, desc):
    """返回栈深变化（槽数）。desc 供字段/调用类指令查询签名。"""
    if name == "ldc":
        return 1
    if name in ("ldc_w",):
        return 1
    if name in ("ldc2_w",):
        return 2
    if name == "bipush" or name == "sipush":
        return 1
    if name in FIELD_OPS:
        if name == "getstatic":
            return _desc_width(desc)
        if name == "getfield":
            return _desc_width(desc) - 1
        if name == "putstatic":
            return -_desc_width(desc)
        return -(_desc_width(desc) + 1)   # putfield 弹接收者 + 值
    if name in CALL_OPS:
        return _call_delta(desc)
    if name == "tableswitch" or name == "lookupswitch":
        return -1
    if name == "multianewarray":
        return 1 - args[2]
    if name == "wide":
        return 0
    if name in _DELTA:
        return _DELTA[name]
    if name.startswith("op_"):
        raise ValueError(f"栈效应未知: {name}")
    raise ValueError(f"栈效应未知: {name}")


def _call_delta(desc, is_static=False):
    """调用指令的栈深变化。is_static 时不扣接收者。"""
    if desc is None:
        raise ValueError("调用指令缺少签名")
    i = 1
    n = 0
    while desc[i] != ")":
        s = i
        while desc[i] == "[":
            i += 1
        if desc[i] == "L":
            i = desc.index(";", i) + 1
        else:
            i += 1
        n += _desc_width(desc[s:i])
    ret = desc[i + 1:]
    return _desc_width(ret) - n - (0 if is_static else 1)


def branch_bounds(op):
    """给 dalvik 分支指令返回可编码的偏移范围（含末字节）。"""
    if op in (0x28, 0x29, 0x2a, 0x32, 0x33, 0x34, 0x35,
              0x36, 0x37, 0x38, 0x39, 0x3a, 0x3b, 0x3c, 0x3d):
        return (-128, 127)
    if op in (0x2b, 0x2c, 0x2d, 0x2e, 0x2f, 0x30, 0x31):
        return (-32768, 32767)
    return (-2 ** 31, 2 ** 31 - 1)
