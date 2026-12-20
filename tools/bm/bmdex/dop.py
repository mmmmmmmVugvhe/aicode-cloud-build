"""Dalvik 指令编码器。

只做「按格式族拼字节」一件事：给定 opcode 与各字段值，产出正确的指令字。
格式族见 Dex 规范 instruction-formats 一节，这里覆盖本项目用到的族：

  10x  op
  12x  op vA, vB              (4+4)
  11n  op vA, #+B             (4+4, B 为有符号半字节)
  11x  op vAA                 (8)
  10t  op +AA                 (8, 分支)
  20t  op +AAAA               (16, 分支)
  22x  op vAA, vBBBB          (8+16)
  21t  op vAA, +BBBB          (8+16, 分支)
  21s  op vAA, #+BBBB         (8+16, 有符号)
  21h  op vAA, #+BBBB0000     (8+16, 高位字面量)
  21c  op vAA, type@BBBB      (8+16, 索引)
  23x  op vAA, vBB, vCC       (8+8+8)
  22b  op vAA, vBB, #+CC      (8+8+8, 有符号字节)
  22t  op vA, vB, +CCCC       (4+4+16, 分支)
  22s  op vA, vB, #+CCCC      (4+4+16, 有符号)
  22c  op vA, vB, ref@CCCC    (4+4+16, 索引)
  32x  op vAAAA, vBBBB        (16+16)
  30t  op +AAAAAAAA           (32, 分支)
  31t  op vAA, +BBBBBBBB      (8+32, 分支)
  31i  op vAA, #+BBBBBBBB     (8+32, 字面量)
  31c  op vAA, str@BBBBBBBB   (8+32, 索引)
  35c  op {vC,vD,vE,vF,vG}, meth@BBBB
  3rc  op {vCCCC .. vNNNN}, meth@BBBB
  45cc op {vC,vD,vE,vF,vG}, meth@BBBB, proto@HHHH
  4rcc op {vCCCC .. vNNNN}, meth@BBBB, proto@HHHH
  51l  op vAA, #+BBBBBBBBBBBBBBBB

命名与 R8/D8 的潜在冲突：本模块不依赖任何外部实现，opcode 数值直接取自
Dex 格式公开规范。
"""

import struct

# ── opcode（取自 Dalvik 格式规范，仅列本项目使用的部分）──
NOP = 0x00
MOVE = 0x01
MOVE_FROM16 = 0x02
MOVE_16 = 0x03
MOVE_WIDE = 0x04
MOVE_WIDE_FROM16 = 0x05
MOVE_WIDE_16 = 0x06
MOVE_OBJECT = 0x07
MOVE_OBJECT_FROM16 = 0x08
MOVE_OBJECT_16 = 0x09
MOVE_RESULT = 0x0A
MOVE_RESULT_WIDE = 0x0B
MOVE_RESULT_OBJECT = 0x0C
MOVE_EXCEPTION = 0x0D
RETURN_VOID = 0x0E
RETURN = 0x0F
RETURN_WIDE = 0x10
RETURN_OBJECT = 0x11
CONST_4 = 0x12
CONST_16 = 0x13
CONST = 0x14
CONST_HIGH16 = 0x15
CONST_WIDE_16 = 0x16
CONST_WIDE_32 = 0x17
CONST_WIDE = 0x18
CONST_WIDE_HIGH16 = 0x19
CONST_STRING = 0x1A
CONST_STRING_JUMBO = 0x1B
CONST_CLASS = 0x1C
MONITOR_ENTER = 0x1D
MONITOR_EXIT = 0x1E
CHECK_CAST = 0x1F
INSTANCE_OF = 0x20
ARRAY_LENGTH = 0x21
NEW_INSTANCE = 0x22
NEW_ARRAY = 0x23
FILLED_NEW_ARRAY = 0x24
FILLED_NEW_ARRAY_RANGE = 0x25
FILL_ARRAY_DATA = 0x26
THROW = 0x27
GOTO = 0x28
GOTO_16 = 0x29
GOTO_32 = 0x2A
PACKED_SWITCH = 0x2B
SPARSE_SWITCH = 0x2C
CMPL_FLOAT = 0x2D
CMPG_FLOAT = 0x2E
CMPL_DOUBLE = 0x2F
CMPG_DOUBLE = 0x30
CMP_LONG = 0x31
IF_EQ = 0x32
IF_NE = 0x33
IF_LT = 0x34
IF_GE = 0x35
IF_GT = 0x36
IF_LE = 0x37
IF_EQZ = 0x38
IF_NEZ = 0x39
IF_LTZ = 0x3A
IF_GEZ = 0x3B
IF_GTZ = 0x3C
IF_LEZ = 0x3D
AGET = 0x44
AGET_WIDE = 0x45
AGET_OBJECT = 0x46
AGET_BOOLEAN = 0x47
AGET_BYTE = 0x48
AGET_CHAR = 0x49
AGET_SHORT = 0x4A
APUT = 0x4B
APUT_WIDE = 0x4C
APUT_OBJECT = 0x4D
APUT_BOOLEAN = 0x4E
APUT_BYTE = 0x4F
APUT_CHAR = 0x50
APUT_SHORT = 0x51
IGET = 0x52
IGET_WIDE = 0x53
IGET_OBJECT = 0x54
IGET_BOOLEAN = 0x55
IGET_BYTE = 0x56
IGET_CHAR = 0x57
IGET_SHORT = 0x58
IPUT = 0x59
IPUT_WIDE = 0x5A
IPUT_OBJECT = 0x5B
IPUT_BOOLEAN = 0x5C
IPUT_BYTE = 0x5D
IPUT_CHAR = 0x5E
IPUT_SHORT = 0x5F
SGET = 0x60
SGET_WIDE = 0x61
SGET_OBJECT = 0x62
SGET_BOOLEAN = 0x63
SGET_BYTE = 0x64
SGET_CHAR = 0x65
SGET_SHORT = 0x66
SPUT = 0x67
SPUT_WIDE = 0x68
SPUT_OBJECT = 0x69
SPUT_BOOLEAN = 0x6A
SPUT_BYTE = 0x6B
SPUT_CHAR = 0x6C
SPUT_SHORT = 0x6D
INVOKE_VIRTUAL = 0x6E
INVOKE_SUPER = 0x6F
INVOKE_DIRECT = 0x70
INVOKE_STATIC = 0x71
INVOKE_INTERFACE = 0x72
INVOKE_VIRTUAL_RANGE = 0x74
INVOKE_SUPER_RANGE = 0x75
INVOKE_DIRECT_RANGE = 0x76
INVOKE_STATIC_RANGE = 0x77
INVOKE_INTERFACE_RANGE = 0x78
NEG_INT = 0x7B
NOT_INT = 0x7C
NEG_LONG = 0x7D
NOT_LONG = 0x7E
NEG_FLOAT = 0x7F
NEG_DOUBLE = 0x80
INT_TO_LONG = 0x81
INT_TO_FLOAT = 0x82
INT_TO_DOUBLE = 0x83
LONG_TO_INT = 0x84
LONG_TO_FLOAT = 0x85
LONG_TO_DOUBLE = 0x86
FLOAT_TO_INT = 0x87
FLOAT_TO_LONG = 0x88
FLOAT_TO_DOUBLE = 0x89
DOUBLE_TO_INT = 0x8A
DOUBLE_TO_LONG = 0x8B
DOUBLE_TO_FLOAT = 0x8C
INT_TO_BYTE = 0x8D
INT_TO_CHAR = 0x8E
INT_TO_SHORT = 0x8F
ADD_INT = 0x90
SUB_INT = 0x91
MUL_INT = 0x92
DIV_INT = 0x93
REM_INT = 0x94
AND_INT = 0x95
OR_INT = 0x96
XOR_INT = 0x97
SHL_INT = 0x98
SHR_INT = 0x99
USHR_INT = 0x9A
ADD_LONG = 0x9B
SUB_LONG = 0x9C
MUL_LONG = 0x9D
DIV_LONG = 0x9E
REM_LONG = 0x9F
AND_LONG = 0xA0
OR_LONG = 0xA1
XOR_LONG = 0xA2
SHL_LONG = 0xA3
SHR_LONG = 0xA4
USHR_LONG = 0xA5
ADD_FLOAT = 0xA6
SUB_FLOAT = 0xA7
MUL_FLOAT = 0xA8
DIV_FLOAT = 0xA9
REM_FLOAT = 0xAA
ADD_DOUBLE = 0xAB
SUB_DOUBLE = 0xAC
MUL_DOUBLE = 0xAD
DIV_DOUBLE = 0xAE
REM_DOUBLE = 0xAF
ADD_INT_2ADDR = 0xB0
SUB_INT_2ADDR = 0xB1
MUL_INT_2ADDR = 0xB2
DIV_INT_2ADDR = 0xB3
REM_INT_2ADDR = 0xB4
AND_INT_2ADDR = 0xB5
OR_INT_2ADDR = 0xB6
XOR_INT_2ADDR = 0xB7
SHL_INT_2ADDR = 0xB8
SHR_INT_2ADDR = 0xB9
USHR_INT_2ADDR = 0xBA
ADD_LONG_2ADDR = 0xBB
SUB_LONG_2ADDR = 0xBC
MUL_LONG_2ADDR = 0xBD
DIV_LONG_2ADDR = 0xBE
REM_LONG_2ADDR = 0xBF
AND_LONG_2ADDR = 0xC0
OR_LONG_2ADDR = 0xC1
XOR_LONG_2ADDR = 0xC2
SHL_LONG_2ADDR = 0xC3
SHR_LONG_2ADDR = 0xC4
USHR_LONG_2ADDR = 0xC5
ADD_FLOAT_2ADDR = 0xC6
SUB_FLOAT_2ADDR = 0xC7
MUL_FLOAT_2ADDR = 0xC8
DIV_FLOAT_2ADDR = 0xC9
REM_FLOAT_2ADDR = 0xCA
ADD_DOUBLE_2ADDR = 0xCB
SUB_DOUBLE_2ADDR = 0xCC
MUL_DOUBLE_2ADDR = 0xCD
DIV_DOUBLE_2ADDR = 0xCE
REM_DOUBLE_2ADDR = 0xCF
ADD_INT_LIT16 = 0xD0
RSUB_INT = 0xD1
MUL_INT_LIT16 = 0xD2
DIV_INT_LIT16 = 0xD3
REM_INT_LIT16 = 0xD4
AND_INT_LIT16 = 0xD5
OR_INT_LIT16 = 0xD6
XOR_INT_LIT16 = 0xD7
ADD_INT_LIT8 = 0xD8
RSUB_INT_LIT8 = 0xD9
MUL_INT_LIT8 = 0xDA
DIV_INT_LIT8 = 0xDB
REM_INT_LIT8 = 0xDC
AND_INT_LIT8 = 0xDD
OR_INT_LIT8 = 0xDE
XOR_INT_LIT8 = 0xDF
SHL_INT_LIT8 = 0xE0
SHR_INT_LIT8 = 0xE1
USHR_INT_LIT8 = 0xE2

# 指令长度（单位：16 位 code unit），按 opcode
_LEN = {}


def _len(lo, hi, n):
    for op in range(lo, hi + 1):
        _LEN[op] = n


_len(0x00, 0x01, 1)
_len(0x02, 0x02, 2)
_len(0x03, 0x03, 3)
_len(0x04, 0x04, 1)
_len(0x05, 0x05, 2)
_len(0x06, 0x06, 3)
_len(0x07, 0x07, 1)
_len(0x08, 0x08, 2)
_len(0x09, 0x09, 3)
_len(0x0A, 0x12, 1)
_len(0x13, 0x13, 2)
_len(0x14, 0x14, 3)
_len(0x15, 0x15, 2)
_len(0x16, 0x16, 2)
_len(0x17, 0x17, 3)
_len(0x18, 0x18, 5)
_len(0x19, 0x19, 2)
_len(0x1A, 0x1A, 2)
_len(0x1B, 0x1B, 3)
_len(0x1C, 0x1C, 2)
_len(0x1D, 0x1E, 1)
_len(0x1F, 0x20, 2)
_len(0x21, 0x21, 1)
_len(0x22, 0x23, 2)
_len(0x24, 0x24, 3)
_len(0x25, 0x25, 3)
_len(0x26, 0x26, 3)
_len(0x27, 0x27, 1)
_len(0x28, 0x28, 1)
_len(0x29, 0x29, 2)
_len(0x2A, 0x2A, 3)
_len(0x2B, 0x2C, 3)
_len(0x2D, 0x31, 2)
_len(0x32, 0x37, 2)
_len(0x38, 0x3D, 2)
_len(0x44, 0x51, 2)
_len(0x52, 0x5F, 2)
_len(0x60, 0x6D, 2)
_len(0x6E, 0x72, 3)
_len(0x74, 0x78, 3)
_len(0x7B, 0x8F, 1)
_len(0x90, 0xAF, 2)
_len(0xB0, 0xCF, 2)
_len(0xD0, 0xD7, 2)
_len(0xD8, 0xE2, 2)
_len(0xFA, 0xFB, 4)
_len(0xFC, 0xFD, 3)
_len(0xFE, 0xFF, 2)
# 补全：未登记的 opcode 会让反解器直接放弃整个方法
_len(0x3E, 0x43, 2)     # unused-3E..43 / 早期版本分支占位
_len(0x73, 0x73, 3)     # unused-73
_len(0x79, 0x7A, 2)     # unused-79/7A
_len(0xE3, 0xF9, 1)     # unused-E3..F9


def instr_len(op):
    return _LEN.get(op, 1)


# ── 编码器 ──

def _units(*vals):
    return b"".join(struct.pack("<H", v & 0xFFFF) for v in vals)


def f10x(op):
    return _units(op)


def f11x(op, a):
    return _units(op | ((a & 0xFF) << 8))


def f11n(op, a, b):
    return _units(op | ((a & 0xF) << 8) | ((b & 0xF) << 12))


def f12x(op, a, b):
    return _units(op | ((a & 0xF) << 8) | ((b & 0xF) << 12))


def f10t(op, off):
    assert -128 <= off <= 127, off
    return _units(op | ((off & 0xFF) << 8))


def f20t(op, off):
    assert -32768 <= off <= 32767, off
    return _units(op, off & 0xFFFF)


def f20bc(op, kind, idx):
    return _units(op, idx)


def f22x(op, a, b):
    assert 0 <= a <= 0xFF and 0 <= b <= 0xFFFF
    return _units(op | (a << 8), b)


def f21t(op, a, off):
    return _units(op | (a << 8), off & 0xFFFF)


def f21s(op, a, lit):
    assert -32768 <= lit <= 32767, lit
    return _units(op | (a << 8), lit & 0xFFFF)


def f21h(op, a, lit):
    assert lit & 0xFFFF == 0, hex(lit)
    return _units(op | (a << 8), (lit >> 16) & 0xFFFF)


def f21c(op, a, idx):
    return _units(op | (a << 8), idx & 0xFFFF)


def f23x(op, a, b, c):
    return _units(op | (a << 8), (b & 0xFF) | ((c & 0xFF) << 8))


def f22b(op, a, b, lit):
    assert -128 <= lit <= 127, lit
    return _units(op | (a << 8), (b & 0xFF) | ((lit & 0xFF) << 8))


def f22t(op, a, b, off):
    """22t：A 在低 nibble、B 在高 nibble。

    以 d8 产物为准：`static boolean gt(int a,int b){return a>b;}` 编成
    `3710 0400` = if-le v0, v1 —— unit0=0x1037，低字节 0x37 是 op，
    bit8..11=0（A=v0）、bit12..15=1（B=v1）。以前写成 (b<<8)|(a<<12)，
    A/B 对调，导致所有双操作数比较的分支方向反转（严格大于/小于互换），
    且 ART verifier 不报错，只有运行时对照能抳。
    """
    return _units(op | ((a & 0xF) << 8) | ((b & 0xF) << 12), off & 0xFFFF)


def f22s(op, a, b, lit):
    return _units(op | ((b & 0xF) << 8) | ((a & 0xF) << 12), lit & 0xFFFF)


def f22c(op, a, b, idx):
    return _units(op | ((b & 0xF) << 8) | ((a & 0xF) << 12), idx & 0xFFFF)


def f32x(op, a, b):
    return _units(op, a & 0xFFFF, b & 0xFFFF)


def f30t(op, off):
    return _units(op, off & 0xFFFF, (off >> 16) & 0xFFFF)


def f31t(op, a, off):
    # 寄存器字段只有 8 位：a > 0xFF 时 `op | (a << 8)` 会把高位并进 opcode，
    # 静默编出一条完全不同的指令。调用方（_emit_switch）已对选择子做中转，
    # 这里补最后一道断言，把未来新调用方的同类回归变成响亮失败。
    assert 0 <= a <= 0xFF, f"31t 寄存器超出 8bit: v{a}"
    return _units(op | (a << 8), off & 0xFFFF, (off >> 16) & 0xFFFF)


def f31i(op, a, lit):
    assert 0 <= a <= 0xFF, f"31i 寄存器超出 8bit: v{a}"
    return _units(op | (a << 8), lit & 0xFFFF, (lit >> 16) & 0xFFFF)


def f31c(op, a, idx):
    assert 0 <= a <= 0xFF, f"31c 寄存器超出 8bit: v{a}"
    return _units(op | (a << 8), idx & 0xFFFF, (idx >> 16) & 0xFFFF)


def f51l(op, a, lit):
    assert 0 <= a <= 0xFF, f"51l 寄存器超出 8bit: v{a}"
    return _units(op | (a << 8),
                  lit & 0xFFFF,
                  (lit >> 16) & 0xFFFF,
                  (lit >> 32) & 0xFFFF,
                  (lit >> 48) & 0xFFFF)


def f35c(op, regs, idx):
    """regs 为 0~5 个寄存器的列表；不足 5 个按规范填 0。

    AOSP 35c 三个码元依次是：
      unit0 = op | (G << 8) | (A << 12)                  — A=参数个数，G=第5个寄存器
      unit1 = method_idx                                  — 方法索引在前
      unit2 = (F << 12) | (E << 8) | (D << 4) | C         — 寄存器列表在后

    两个错误都曾发生：
      1) A 与 G 位置对调 → verifier 读到 count=0（invalid arg count (0)）
      2) unit1 与 unit2 对调 → method_idx 与寄存器字节互换，dexdump 解出
         `invoke-direct {v15}` + 错误方法名（实测 Router.<init>）
    以 d8 产物为基准：`7010 c0fb 0000` = invoke-direct {v0}, method@fbc0。
    """
    assert len(regs) <= 5
    g = regs[4] if len(regs) > 4 else 0
    d = regs[3] if len(regs) > 3 else 0
    e = regs[2] if len(regs) > 2 else 0
    b = regs[1] if len(regs) > 1 else 0
    c = regs[0] if len(regs) > 0 else 0
    for r in regs:
        assert 0 <= r <= 15, f"35c 寄存器超出 4bit: v{r}"
    # 不检查寄存器唯一：35c 的 4 个寄存器字段本来就是独立槽位，
    # 同一个寄存器重复出现完全合法（`f(a, a)` / `x.foo(x)` 这类调用）。
    # 以前这里加了“列表必须唯一”的断言，实测直接把构建打断：
    #   AssertionError: 35c 寄存器列表必须唯一
    # 编码无影响：每个字段各写各的 nibble，重复值天然表示重复传参。
    first = op | ((g & 0xF) << 8) | ((len(regs) & 0xF) << 12)
    unit2 = ((d & 0xF) << 12) | ((e & 0xF) << 8) | ((b & 0xF) << 4) | (c & 0xF)
    return _units(first, idx & 0xFFFF, unit2)


def f3rc(op, first_reg, count, idx):
    """AOSP 3rc: unit0 = op | (AA << 8)，unit1 = method_idx，unit2 = CCCC(first_reg)。"""
    assert 0 <= first_reg <= 0xFFFF
    assert 0 <= count <= 0xFF, count
    return _units(op | ((count & 0xFF) << 8), idx & 0xFFFF, first_reg)


def f45cc(op, regs, m_idx, proto_idx):
    assert len(regs) <= 5
    g = regs[4] if len(regs) > 4 else 0
    d = regs[3] if len(regs) > 3 else 0
    e = regs[2] if len(regs) > 2 else 0
    b = regs[1] if len(regs) > 1 else 0
    c = regs[0] if len(regs) > 0 else 0
    for r in regs:
        assert 0 <= r <= 15
    first = op | ((len(regs) & 0xF) << 8) | ((g & 0xF) << 12)
    return _units(first, m_idx & 0xFFFF,
                  proto_idx & 0xFFFF,
                  ((d & 0xF) << 12) | ((e & 0xF) << 8) | ((b & 0xF) << 4) | (c & 0xF))


def f4rcc(op, first_reg, count, m_idx, proto_idx):
    return _units(op | ((count & 0xFF) << 8), m_idx & 0xFFFF,
                  proto_idx & 0xFFFF, first_reg)


def f10x_payload(*vals):
    return _units(*vals)
