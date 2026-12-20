"""JVM 字节码 → Dalvik 寄存器指令。

自研核心。与 d8 的差异：

1. **寄存器分配是「栈深度直接映射」**
   d8 用 SSA + 寄存器重排（把栈上的值压进尽量少的物理寄存器，还要处理
   join 点的 φ）。这里走另一条路：把 JVM 的操作数栈整条镜像成 Dalvik 寄存器。
   做法是静态数据流分析，对每条指令算它的「进入栈深 h」：
     - 顺序流：h_out = h_in + delta(opcode)
     - 分支目标：取所有前驱 h 的最小公共值（必须相等，不等则报不可映射）
   然后栈上第 k 个槽就落在 v(reg_base + k)，方法参数占 v0..，locals 紧随其后。
   
   代价是寄存器用量比 d8 略多（不会重排复用），收益是**没有 SSA、没有 φ、
   没有支配树**，映射过程是一次线性扫描 + 一次不动点迭代，代码量少一个量级，
   且能保证语义等价（每个栈槽位置恒等）。

2. **wide 值占两槽**
   long/double 在栈上占两槽（JVM 语义），映射到寄存器也占两个相邻寄存器。
   dex 的 move-wide 需要寄存器对，这里的栈位映射天然满足。

3. **指令序列在入口处做一次「指令边界扫描」**
   JVM 指令变长且混着立即数，必须先从字节流中切出指令边界，否则会把操作数
   当成 opcode。这一步用一张 (opcode → 长度) 表，分支类指令按目标是否对齐做校验。
"""

import struct

from . import jvmops as J


class _Insn:
    __slots__ = ("pc", "name", "args", "size", "target")

    def __init__(self, pc, name, args, size, target=None):
        self.pc = pc
        self.name = name
        self.args = args
        self.size = size
        self.target = target

    def __repr__(self):
        return f"<{self.pc} {self.name} {self.args}>"


def split_instructions(code):
    """把字节流切成 _Insn 列表。遇到未知 opcode 会抛错（说明解析表不完整）。"""
    out = []
    pos = 0
    n = len(code)
    while pos < n:
        op = code[pos]
        name, w, spec = J.decode(op)
        if spec == "wide":
            # wide 前缀：下一字节是实际 opcode，索引/常量扩成 u2；
            # iinc 是 u2 + i2。旧实现把 0xc4 当成无操作数指令，下一字节
            # 的 0x84 被当新指令重新解析，最终读越界报「未知 opcode 0xff」
            # （实测 androidx.core.location.GpsStatusWrapper.getSvidFromPrn）。
            if pos + 2 > n:
                raise ValueError(f"wide 截断 pc={pos}")
            op2 = code[pos + 1]
            name2, _, _ = J.decode(op2)
            if name2 == "iinc":
                size = 6
                args = code[pos + 2:pos + 6]
            elif name2 in ("iload", "lload", "fload", "dload", "aload",
                           "istore", "lstore", "fstore", "dstore", "astore", "ret"):
                size = 4
                args = code[pos + 2:pos + 4]
            else:
                raise ValueError(f"wide 修饰不支持 pc={pos} op2=0x{op2:02x}")
            if pos + size > n:
                raise ValueError(f"wide 指令截断 pc={pos}")
            out.append(_Insn(pos, name2, args, size))
            pos += size
            continue
        if spec == "switch":
            size = 1 + switch_operand_size(code, pos)
            if pos + size > n:
                raise ValueError(f" switch 截断 pc={pos}")
            # 操作数里塞不下跳转表本身，这里保留「字节数」供后续拆分使用
            insn = _Insn(pos, name, code[pos + 1:pos + size], size)
            insn.target = None
            out.append(insn)
            pos += size
            continue
        size = 1 + w
        if pos + size > n:
            raise ValueError(f"指令截断 pc={pos} op=0x{op:02x}")
        args = code[pos + 1:pos + size]
        insn = _Insn(pos, name, args, size)
        if spec:
            insn.target = _resolve_target(spec, pos, args)
        out.append(insn)
        pos += size
    return _fold_nops(out)


def _fold_nops(insns):
    """摘掉 nop，并把指向 nop 的分支目标重定向到其后第一条真实指令。

    kotlinc 会在循环/条件汇合点插 nop 当占位（如 `ifeq -> nop -> 后续`）。
    此时「跳到 nop」与「前面指令 fall-through」两条路径栈深本该相同，
    但任何反直观差异都会让不定点迭代误报冲突。nop 的语义就是空操作，
    且始终是指令边界，折掉它、让跳转落到后继指令完全等价。
    """
    nops = {ins.pc for ins in insns if ins.name == "nop"}
    if not nops:
        return insns
    nxt = {ins.pc: insns[i + 1].pc for i, ins in enumerate(insns[:-1])}

    def redirect(pc):
        guard = 0
        while pc in nops:
            if pc not in nxt:
                break
            pc = nxt[pc]
            guard += 1
            if guard > len(insns):
                break
        return pc

    keep = [ins for ins in insns if ins.name != "nop"]
    for ins in keep:
        if ins.target is not None:
            ins.target = redirect(ins.target)
        if ins.name in ("tableswitch", "lookupswitch"):
            ins.args = _redirect_switch_args(ins, redirect)
    return keep


def _redirect_switch_args(ins, redirect):
    """把 switch payload 里存的绝对 pc 也做 nop 折叠重定向。

    switch 的目标不在 ins.target，而是编码在 args 的跳转表里，
    _fold_nops 必须一并改写，否则 payload 会指向已被摘掉的 nop。
    """
    raw = bytearray(ins.args)
    pad = (4 - ((ins.pc + 1) & 3)) & 3

    def fix(off):
        if off + 4 > len(raw):
            return
        tgt = struct.unpack_from(">i", raw, off)[0]
        new = redirect(ins.pc + tgt)
        struct.pack_into(">i", raw, off, new - ins.pc)

    if ins.name == "tableswitch":
        if len(raw) < pad + 12:
            return bytes(raw)
        lo, hi = struct.unpack_from(">ii", raw, pad + 4)
        fix(pad)
        for k in range(hi - lo + 1):
            fix(pad + 12 + 4 * k)
    else:
        if len(raw) < pad + 8:
            return bytes(raw)
        npairs = struct.unpack_from(">i", raw, pad + 4)[0]
        fix(pad)
        for k in range(npairs):
            fix(pad + 8 + 8 * k + 4)
    return bytes(raw)


def switch_operand_size(code, pc):
    """switch 的「opcode 之后」字节数。`args` 切片与 `_emit_switch` 的
    `pad = (4 - ((pc+1) & 3)) & 3` 都以此为基准，两边必须一致。"""
    n = len(code)
    pad = (4 - ((pc + 1) & 3)) & 3   # opcode 之后纯填充字节数
    p = pc + 1 + pad                 # 对齐后数据起点（绝对地址）
    if p + 4 > n:
        raise ValueError(f"switch 头截断 pc={pc}")
    op = code[pc]
    if op == 0xaa:                       # tableswitch
        if p + 12 > n:
            raise ValueError(f"tableswitch 头截断 pc={pc}")
        lo, hi = struct.unpack(">ii", code[p + 4:p + 12])
        if hi < lo:
            raise ValueError(f"tableswitch 区间非法 pc={pc} lo={lo} hi={hi}")
        count = hi - lo + 1
        if count > n:
            raise ValueError(f"tableswitch 项数异常 pc={pc} count={count}")
        return pad + 12 + count * 4
    # lookupswitch
    if p + 8 > n:
        raise ValueError(f"lookupswitch 头截断 pc={pc}")
    npairs = struct.unpack(">i", code[p + 4:p + 8])[0]
    if npairs < 0 or npairs > n:
        raise ValueError(f"lookupswitch 项数异常 pc={pc} npairs={npairs}")
    return pad + 8 + npairs * 8


def _resolve_target(kind, pc, args):
    """按分支类型算出 JVM 绝对目标 pc（switch 由映射阶段单独展开）。"""
    if kind == "s2":
        return pc + struct.unpack(">h", args)[0]
    if kind == "s4":
        return pc + struct.unpack(">i", args)[0]
    return None


class Unmappable(Exception):
    pass


class ClassMapper:
    """把单个方法的 JVM 指令映射成 dalvik 指令序列。

    寄存器布局（本文档约定）：
      v0 .. v(ins-1)         方法的输入参数（含 this）
      v(ins) .. v(ins+d-1)   方法的 local 变量（JVM local 槽，宽值占两槽）
      其后为「栈镜像区」，第 k 层栈占 v(stack_base + k)
    """

    def __init__(self, classfile, method, pool, ctx):
        self.cf = classfile
        self.m = method
        self.pool = pool
        self.ctx = ctx      # 提供 resolve 能力的上下文（类/字段/方法解析）

    # ─────────────────────────────────────────────
    def map_method(self):
        code_attr = self.m.attr("Code")
        if code_attr is None:
            return None
        from .jvm2dalvik import map_method as _map
        import inspect as _inspect

        sig = _inspect.signature(_map)
        kw = {}
        if "is_static" in sig.parameters:
            kw["is_static"] = bool(self.m.access & 0x0008)
        if "is_synchronized" in sig.parameters:
            kw["is_synchronized"] = bool(self.m.access & 0x0020)
        mc = _map(code_attr, self.ctx, self.m.descriptor, **kw)
        if not mc.insns:
            raise Unmappable(mc.fallback_reason or "unmapped")
        return mc

    # ─────────────────────────────────────────────
    def _analyze_depths(self, insns):
        """每字节偏移处的「进入栈深」。

        JVM 栈深是静态的；这里做不动点：从入口深度 0 出发，沿控制流传播，
        join 点取一致值，不一致就说明是异常栈或我做错了，直接报。
        """
        by_pc = {i.pc: i for i in insns}
        depth_in = {}
        work = [(insns[0].pc, 0)]
        while work:
            pc, d = work.pop()
            cur = by_pc.get(pc)
            if cur is None:
                raise Unmappable(f"跳转到指令中间 pc={pc}")
            old = depth_in.get(pc)
            if old is not None:
                if old != d:
                    raise Unmappable(f"栈深不一致 pc={pc}: {old} vs {d}")
                continue
            depth_in[pc] = d
            dout = d + J.stack_delta(cur.name, cur.args, self._desc_of(cur))
            nxt = pc + cur.size
            if cur.target is not None:
                work.append((cur.target, dout))
            if cur.name in J.UNCOND_JUMP:
                continue
            if cur.name in J.RETURN:
                continue
            if nxt in by_pc:
                work.append((nxt, dout))
            elif nxt != len(insns[-1].pc + insns[-1].size):
                # 顺序落到方法尾但有指令缺失
                pass
        return depth_in

    def _desc_of(self, insn):
        """取指令涉及的描述符：字段/方法签名要用来判断栈 delta 和槽宽。"""
        if insn.name in J.CALL_OPS:
            idx = struct.unpack(">H", insn.args)[0]
            name, desc, owner = self.ctx.method_ref(idx)
            return desc
        if insn.name in J.FIELD_OPS:
            idx = struct.unpack(">H", insn.args)[0]
            name, desc, owner = self.ctx.field_ref(idx)
            return desc
        return None

    # ─────────────────────────────────────────────
    def _emit_one(self, insn, depths, ins, stack_base, out, fixups):
        eff = self.ctx.effective_locals(ins)
        handler = _HANDLERS.get(insn.name)
        if handler is None:
            raise Unmappable(f"未实现: {insn.name}")
        stack_top_reg = stack_base + depths[insn.pc]
        handler(self, insn, stack_top_reg, out, fixups)


# ─────────────── 描述符工具 ───────────────

def _split_desc(desc):
    assert desc.startswith("(")
    i = 1
    params = []
    while desc[i] != ")":
        s = i
        while desc[i] == "[":
            i += 1
        if desc[i] == "L":
            i = desc.index(";", i) + 1
        else:
            i += 1
        params.append(desc[s:i])
    return params, desc[i + 1:]


def _slots(desc):
    return 2 if desc in ("J", "D") else (0 if desc == "V" else 1)


class MappedCode:
    __slots__ = ("insns", "max_stack", "max_locals", "exception_table",
                 "fallback_reason", "ins_size", "outs_size", "registers_size")

    def __init__(self, insns, max_stack, max_locals,
                 ins_size=0, outs_size=0):
        self.insns = insns
        self.max_stack = max_stack
        self.max_locals = max_locals
        self.ins_size = ins_size
        self.outs_size = outs_size
        self.exception_table = []
        self.fallback_reason = None
        # code_item 的 registers_size 必须显式给出：写入器原来用
        # getattr(code, "registers_size", code.max_locals) 回退到 max_locals，
        # 而回退分支（Unmappable）构造的 max_locals 不可靠，写出 registers_size=0
        # → ART 拒绝加载该类（实测 66 处），表现为进程活着但网关起不来。
        self.registers_size = max_locals


_HANDLERS = {}
