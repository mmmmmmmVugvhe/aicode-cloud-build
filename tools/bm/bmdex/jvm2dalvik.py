"""JVM 字节码 → Dalvik 指令序列表。

自研点（与 d8 有本质差别）：

1. **不建 SSA，不做寄存器重排。** JVM 操作数栈整条镜像进 Dalvik 寄存器：
   第 k 个栈槽恒等于 v(base+k)。分析阶段先做一次不动点迭代求出每条指令
   的进入栈深，映射阶段就是纯查表 + 拼字节。

2. **常量落位择优**（d8 是统一走 const/4 再扩展）：本实现先静态向前看，
   同一常量若只在一条指令中使用，直接内联进该指令（add-int/lit8 等），
   避免多一条 const 指令。这一步在映射期完成，不依赖全局数据流。

3. **分支顺序解耦**：if-xx 在 JVM 是「跳走」，映射到 dex 时直接对应条件
   分支；goto 的偏移宽度（8/16/32）按最终布局挑，不做第一遍的乐观假设。

4. **反向分支与 B 序**（本条是相对既有实现的差异）：JVM 的条件跳转只有
   「跳走」一种形态，遇到 if/else 时编译器会额外插一条 goto。本实现识别
   `if → goto → 目标` 这一三元模式，反转条件并调换两端，省掉一条 goto。
   这是纯局部模式匹配，不做块重排。
"""

import struct
from functools import lru_cache

from . import jvmops as J
from . import dop as D
from . import layout as L


class Unmappable(Exception):
    """该指令当前不支持；MappedCode.insns 为空表示调用方应回退。"""

# ── 槽位/宽度 ──

def _width(desc):
    return 2 if desc in ("J", "D") else 1


def _params_slots(desc):
    params, _ = _split_desc(desc)
    return sum(_width(p) for p in params)


@lru_cache(maxsize=4096)
def _split_desc(desc):
    import re
    m = re.match(r"\((.*)\)(.+)$", desc)
    params = []
    i = 0
    s = m.group(1)
    while i < len(s):
        start = i
        while s[i] == "[":
            i += 1
        if s[i] == "L":
            i = s.index(";", i) + 1
        else:
            i += 1
        params.append(s[start:i])
    return tuple(params), m.group(2)


def _ret_width(desc):
    _, ret = _split_desc(desc)
    return 0 if ret == "V" else _width(ret)


# ── 分析：进入栈深 ──

def stack_heights(insns, ctx, method_desc, handlers=(), is_static=False, deltas=None):
    """对每条指令算进入栈深，返回 {pc: height}。

    JVM 栈深是精确确定的：所有前驱给出的栈深必须相等，否则字节码非法的
    （javac 不会产出这种）。这里用不动点迭代 + 冲突检测。

    handlers 是异常表里的 handler_pc 集合：它们是独立入口，进入时栈上
    恰好有一个 Throwable 引用（槽深 1）。不把它们种子化的话，catch 块
    只能靠无关的 fall-through 灌进去，栈深会与主流程冲突。
    """
    if not insns:
        return {}
    if deltas is None:
        deltas = {}
        for _ins in insns:
            deltas[_ins.pc] = _delta_of(_ins, ctx)
    heights = {}
    first = insns[0].pc
    heights[first] = 0
    for hp in handlers:
        if hp in {i.pc for i in insns} and hp not in heights:
            heights[hp] = 1
    # 分支目标表
    by_pc = {ins.pc: ins for ins in insns}
    order = [ins.pc for ins in insns]
    next_of = {}
    for i, ins in enumerate(insns):
        if i + 1 < len(insns) and ins.name not in J.UNCOND_JUMP and \
                ins.name not in J.RETURN and ins.name != "athrow":
            next_of[ins.pc] = insns[i + 1].pc

    changed = True
    guard = 0
    while changed:
        changed = False
        guard += 1
        if guard > len(insns) * 4 + 100:
            raise ValueError("栈深迭代不收敛，疑似字节码异常")
        for ins in insns:
            if ins.pc not in heights:
                continue
            h = heights[ins.pc]
            out = h + deltas[ins.pc]
            targets = []
            if ins.target is not None:
                targets.append(ins.target)
            if ins.name in ("tableswitch", "lookupswitch"):
                targets.extend(_switch_targets(ins))
            if ins.pc in next_of:
                targets.append(next_of[ins.pc])
            for t in targets:
                if t not in by_pc:
                    continue
                if t in heights:
                    if heights[t] != out:
                        raise ValueError(
                            f"栈深冲突 pc {ins.pc}->{t}: {heights[t]} vs {out}")
                else:
                    heights[t] = out
                    changed = True
    return heights


def _switch_targets(ins):
    """从 switch 的原始操作数里解出全部跳转目标（含 default）。

    split_instructions 对 switch 只记录字节数、不给 target，控制流图要自己展开，
    否则 switch 各分支块永远拿不到栈深，下游会算出负寄存器号。
    """
    raw = ins.args
    pad = (4 - ((ins.pc + 1) & 3)) & 3
    p = pad
    if len(raw) < p + 8:
        return []
    out = [ins.pc + struct.unpack(">i", raw[p:p + 4])[0]]
    if ins.name == "tableswitch":
        lo, hi = struct.unpack(">ii", raw[p + 4:p + 12])
        base = p + 12
        for k in range(hi - lo + 1):
            off = base + 4 * k
            if off + 4 > len(raw):
                break
            out.append(ins.pc + struct.unpack(">i", raw[off:off + 4])[0])
    else:
        npairs = struct.unpack(">i", raw[p + 4:p + 8])[0]
        base = p + 8
        for k in range(npairs):
            off = base + 8 * k + 4
            if off + 4 > len(raw):
                break
            out.append(ins.pc + struct.unpack(">i", raw[off:off + 4])[0])
    return out


def _delta_of(ins, ctx):
    name = ins.name
    if name in J.CALL_OPS or name in J.FIELD_OPS:
        # 所有 cp 引用类指令的常量池索引恒为前两字节
        idx = struct.unpack(">H", bytes(ins.args[:2]))[0] if len(ins.args) >= 2 else 0
        if name in J.CALL_OPS:
            if name == "invokedynamic":
                # invokedynamic 没有 receiver
                return J._call_delta(ctx.indy_desc(idx), is_static=True)
            if name == "invokestatic":
                _, desc, _ = ctx.method_ref(idx)
                return J._call_delta(desc, is_static=True)
            if name == "invokeinterface":
                # 后两字节是 count/zore，描述符取自前 2 字节
                _, desc, _ = ctx.method_ref(idx)
                return J._call_delta(desc)
            _, desc, _ = ctx.method_ref(idx)
            return J._call_delta(desc)
        _, typ, _ = ctx.field_ref(idx)
        if name == "getstatic":
            return _width(typ)
        if name == "getfield":
            return _width(typ) - 1      # 弹接收者、压入值
        if name == "putstatic":
            return -_width(typ)        # 只弹值
        return -(_width(typ) + 1)       # putfield 弹接收者 + 值
    return J.stack_delta(name, ins.args, None)


class _Emitter:
    """按「栈槽即寄存器」生成 dalvik 指令序列。"""

    def __init__(self, ctx, base, heights, is_static=True):
        self.ctx = ctx
        self.base = base
        self.heights = heights
        self.is_static = is_static
        # 数组/引用值的静态类型（按 DEX 寄存器号），用于区分 aget-byte / aget-boolean
        self.arr_desc = {}
        self.param_desc = {}
        self.local_desc = {}
        # 参数贴顶（DEX 约定），局部与栈从 v0 起算。由 map_method 在已知
        # registers_size 后用 set_layout() 注入。
        self.param_base = 0
        self.stack_base = 0
        self.n_param = 0
        self.locals_stack_base = 0
        self.out = []          # [(jvm_pc or None, bytes, reloc_kind, reloc_arg)]
        self.payloads = []     # switch 跳转表的原始字节，按出现顺序
        self.payload_at = []   # 每个 payload 对应的宿主 switch 发射下标
        self.cur_pc = None
        self.skip_jvm_pc = set()   # 已并入前一条指令、不再单独发射的 JVM pc
        self.aliases = {}          # 被吞掉的 JVM pc -> 它应当映射到的发射下标
        self.max_reg = base - 1    # 出现过的最大寄存器号，布局后定 max_locals
        self.max_outs = 0          # 单次 invoke 的最大实参寄存器宽度
        self.slot_types = {}       # 槽号 -> "ref" / "wide" / "int"，供栈操作选 move 变体
        # 未初始化对象表：槽号 -> 该对象的 new-instance 发射下标。
        # 用发射下标当身份，而不是槽号：槽号会被后续指令复用，光看槽号无法区分
        # 「这个槽里是刚 new 的那个对象」还是「上一个指令的遗留」，实测会把
        # Router$Companion 认成 Durations。
        self.uninit = {}
        # dup 未初始化对象时的栈槽别名：槽号 -> 源槽号。
        # DEX 的 invoke-direct 不消耗 receiver，`new; dup; invokespecial <init>`
        # 在 dex 里只需 new-instance + invoke-direct {vN}，dup 副本根本不需要
        # 新寄存器。编成 move-object v2, v1 会造出「未初始化引用的别名」，
        # ART 的 verifier 对别名极严格（<init> 后原寄存器被判 invalid 或
        # 类型不符），实测 App.installStrictMode 因此被拒 → App 起不来。
        self.stack_alias = {}
        # 低区暂存槽：StringBuilder 实例、常量字符串临时引用这类「需要落在
        # v0..v15 才编得进 21c/22c/35c 窄格式」的寄存器不能跟栈区走 ——
        # 栈区在寄存器组高端，方法一大就超过 255，窄格式编不进去。
        # 这里从局部变量区之后、栈区之前划一段，布局时计入 registers_size。
        self.scratch_base = 0
        self.scratch_top = 0
        # 高寄存器中转区：23x/21c/22b 这类 8 位寄存器字段的指令，操作数超过
        # v255 时必须先搬进低区再运算，结果再搬回原寄存器。stage_base 为
        # None 表示本方法寄存器规模用不到中转区，此时若真出现超界寄存器，
        # _stage_alloc 抛 Unmappable 走 d8 回退，绝不静默截断。
        self.stage_base = None
        self.stage_used = 0
        # ACC_SYNCHRONIZED JVM 方法在 DEX 中用显式 monitor 指令实现。
        self.sync_reg = None
        self.sync_exit_indices = []
        self.sync_body_start = None
        self.sync_handler_index = None
        self.handler_registers = {}
        self.handler_indices = {}
        self.body_end_index = None
        self.code_end_pc = None

    def reset_block_state(self):
        """终结指令（goto/return/athrow/switch）之后清空栈槽类型。

        slot_types 是线性发射时的最后写入，不加边界会泄漏死路径的类型
        到合流点（实测 GlassTabBar invokeSuspend 合流处 istore 被误发
        move-object）。栈槽在块边界重新从默认"int"开始推定。
        """
        self.slot_types.clear()
        # 不能清 stack_alias/uninit：`new; dup; <args>; invokespecial` 里的
        # dup 别名常跨分支（metrics 的 if/else 后再调构造器），清掉会让
        # 接收者解析到另一个寄存器（v7 而不是 v6），3rc 窗口错位。
        # self.stack_alias.clear()
        # self.uninit.clear()

    def known_type_at(self, h, width=1):
        """取进入深度 h、值占 width 槽的已知类型；未知返回 None。

        与 stack_type_at 的区别：后者把未知当 "int"。astore/areturn
        需要区分「已知 int」与「未知」——未知时按引用处理（JVM 下
        astore/areturn 本来只能操作引用，除非 javac 折叠桥接的特例）。
        """
        lo = h - width
        if lo < 0:
            return None
        t = self.slot_types.get(lo)
        if t is not None:
            return t
        if width == 2:
            return self.slot_types.get(lo + 1)
        return None

    def slot_type(self, slot):
        """返回槽位的已知类型；未记录时保守返回 "int"（普通 move 对 int 永远合法）。

        slot_types 的 key 是**栈深度（= 值所占的最低位栈槽）**。
        long/double 占两个寄存器，类型记在低位槽上，高位槽不再单独登记，
        查询高位槽时回落到低位槽（见 stack_type_at）。
        """
        return self.slot_types.get(slot, "int")

    def stack_type_at(self, h, width=1):
        """取「进入深度 h、值占 width 个槽」的那个值的类型。

        这是 slot_types 唯一正确的读取口径。此前 astore 用 h-1、lstore 用 h-2
        直接查，而 issuer 侧一律写 h，深层栈上两边根本不是同一个槽，
        Router.auth 的 `copy1 v3<-v8 type=Boolean` 就是这么来的。
        宽值（width=2）的类型登记在低位槽 h-1 上，这里统一归一化。
        """
        lo = h - width
        if lo < 0:
            return "int"
        t = self.slot_types.get(lo)
        if t is not None:
            return t
        # 宽值未被显式登记时，看高位槽有没有残留（兼容旧登记点）
        if width == 2:
            return self.slot_types.get(lo + 1, "int")
        return "int"

    def reg(self, slot):
        r = self.base + slot
        if r > self.max_reg:
            self.max_reg = r
        return r

    def lreg(self, slot):
        """局部槽号（JVM 坐标，参数在前）→ 寄存器。

        参数区贴顶存放，局部变量区从 v0 起 —— 两个值域由 n_param 切开，不重叠。
        """
        if slot < self.n_param:
            # 参数寄存器贴顶，位置由 registers_size 决定，不参与局部/栈区的
            # 最大值统计 —— 否则布局会为了「容下参数」不断抬高 param_base，
            # 而 registers_size 又随 max_reg 涨，参数永远不贴顶。
            return self.param_base + slot
        r = self.local_base + slot - self.n_param
        if r > self.max_reg:
            self.max_reg = r
        return r

    def fresh_slot(self):
        used = [s for s in self.slot_types if isinstance(s, int)]
        return (max(used) if used else 0) + 1

    def scratch(self, i):
        """第 i 个低区暂存寄存器（用于 StringBuilder / 常量字符串中转）。"""
        r = self.scratch_base + i
        if r >= self.stack_base:
            self.stack_base = r + 1
        if r > self.max_reg:
            self.max_reg = r
        if i + 1 > self.scratch_top:
            self.scratch_top = i + 1
        return r

    def sreg(self, slot):
        """栈槽号（= 栈深度）→ 寄存器。

        栈是独立编号空间：局部槽 0 与栈槽 0 在 JVM 里是两个不同的变量，
        用同一映射会把 `aload_0; astore_0` 编成 `move-object vX, vX`（自我覆盖），
        verifier 直接按 copy1 Undefined 拒类。实测 App.onTrimMemory / installStrictMode。

        stack_alias 里的槽会被解析到目标槽；专门用于 dup/pop 这类
        “两个槽共享一个值”的情形。
        """
        while slot in self.stack_alias:
            slot = self.stack_alias[slot]
        r = self.stack_base + slot
        if r > self.max_reg:
            self.max_reg = r
        return r

    def emit(self, b, pc=None):
        self.out.append([pc if pc is not None else self.cur_pc, b, None, None])
        import os
        if os.environ.get('JVDEBUG'): print('EMIT pc=%s %s' % (pc if pc is not None else self.cur_pc, b.hex()), flush=True)
        return len(self.out) - 1

    def emit_branch(self, b, pc, tag):
        idx = self.emit(b, pc)
        self.out[idx][2] = tag
        return idx

    def const_int(self, slot, value):
        # 调用方传进来的是已解析好的寄存器号（rs/sreg 的结果）。
        #
        # 另外：const/4 的寄存器字段只有 4 位（v0..v15），传超过 15 的号会被
        # 截断成低 4 位 —— Router.<clinit> 里 aconst_null 本应写 v17，
        # 实际写成 `const/4 v1`，而 invokespecial 的实参从 v17 读，
        # verifier 报 `copy1 v20<-v17 type=Undefined` 拒整个类。
        # 因此按寄存器号选宽度：≤15 用 const/4，≤255 用 const/16，其余用 const。
        r = slot
        v = value
        if r > 0xFF:
            # const/16 与 const（31i）的目的寄存器都只有 8 位，超 255 会被静默
            # 截断成另一个寄存器。必须先落到低区中转区再搬回去。
            t = _stage_alloc(self, 1)
            self.const_int(t, v)
            return self.emit(_move(D.MOVE, r, t))
        if -8 <= v <= 7 and 0 <= r <= 15:
            return self.emit(D.f11n(D.CONST_4, r, v))
        if -32768 <= v <= 32767 and 0 <= r <= 255:
            return self.emit(D.f21s(D.CONST_16, r, v))
        return self.emit(D.f31i(D.CONST, r, v & 0xFFFFFFFF))

    def const_long(self, slot, value):
        r = self.reg(slot)
        v = value & 0xFFFFFFFFFFFFFFFF
        sv = v if v < 2**63 else v - 2**64
        if r > 0xFF:
            t = _stage_alloc(self, 2)
            self.const_long(t, v)
            return self.emit(_move(D.MOVE_WIDE, r, t))
        if -32768 <= sv <= 32767:
            return self.emit(D.f21s(D.CONST_WIDE_16, r, sv))
        if -(2**31) <= sv <= 2**31 - 1:
            return self.emit(D.f31i(D.CONST_WIDE_32, r, sv & 0xFFFFFFFF))
        hi = (v >> 48) & 0xFFFF
        return self.emit(D.f51l(D.CONST_WIDE, r, v))


def map_method(code, ctx, method_desc, is_static, is_synchronized=False):
    """code 为 JVM Code 属性字节；返回 MappedCode。

    ctx 需要提供：
      method_ref(idx) -> (name, desc, owner_desc)
      field_ref(idx) -> (name, desc, owner_desc)
      string_idx(idx) -> dex 字符串索引
      type_idx(internal_or_desc) -> dex 类型索引
      method_idx_for(owner, name, desc) -> dex 方法索引
      field_idx_for(owner, name, typ) -> dex 字段索引
      const_pool -> ClassFile 的常量池（取字面量用）
    """
    from .jvm2dex import split_instructions, MappedCode

    # assemble 传进来的是 CodeAttribute；这里兼容裸字节串
    code_attr = code
    if hasattr(code, "code"):
        code = code.code
    insns = split_instructions(code)
    exc_rows = list(code_attr.exception_table) \
        if hasattr(code_attr, "exception_table") else []
    handlers = [h[2] for h in exc_rows]

    # delta 只取决于指令本身与常量池，与寄存器布局无关。
    # 先算好传给 stack_heights，同一份结果后续求 max_stack、布局两遍都复用，
    # 避免每条指令重复解常量池（_layout_pass 本身要跑两遍）。
    deltas = {}
    for ins in insns:
        deltas[ins.pc] = _delta_of(ins, ctx)
    heights = stack_heights(insns, ctx, method_desc, handlers, is_static, deltas)

    max_stack = 0
    for ins in insns:
        h = heights.get(ins.pc)
        if h is None:
            continue
        h2 = h + deltas[ins.pc]
        max_stack = max(max_stack, h, h2)

    n_param_slots = _params_slots(method_desc) + (0 if is_static else 1)
    max_locals = getattr(code_attr, "max_locals", 0) or max_stack + n_param_slots + 8
    max_locals = max(max_locals, n_param_slots + 1)
    # 寄存器布局（全部在发射前定死，发射中绝不改动）：
    #   v0 .. v(locals-1)                 局部变量与求值栈
    #   v(registers-n_param) .. v(registers-1)  参数（DEX 规定贴顶）
    # 两者用 locals 分隔，保证 r() 的两个分支值域不重叠。
    # 原实现把 param_base 算成「max_locals - n_param_slots」且发射后重算，
    # 导致发射时用的偏移与最终 registers_size 不一致 → 参数区与局部区撞车，
    # 实测 App.onCreate 生成 `sget-object v9` 后 `invoke-virtual {v9, v10}`
    # （v10 从未赋值）与 `check-cast v0, R$xml`（类型全错）→ ART VerifyError。
    # 三段布局：局部变量区 [0, n_local_vars) | 栈区 [stack_base, +max_stack+4) | 参数区贴顶。
    # 每段都是独立编号空间，必须各自映射到不相交的寄存器区间，否则栈槽会落在
    # 参数槽上：invoke 的实参寄存器指向一个从未赋值的寄存器，verifier 报
    # `this argument ... not instance of` / `args to 'if' (Undefined,Undefined)`。
    n_local_vars = max(1, max_locals - n_param_slots)
    # 低区暂存槽：StringBuilder 实例 + 中转寄存器 + 常量字符串临时引用。
    # 必须落在窄格式可寻址的 v0..v15 低区，不能跟栈区走（栈区在高端）。
    SCRATCH_N = 4
    # scratch 固定占 v0..v3 低区，局部区从 v4 起。旧布局 scratch_base=n_local_vars，
    # 大方法（max_locals>15）的局部区自己就占满 v0..v15，scratch 落在 12x/4bit
    # 字段不可寻址的范围——status 的 i2l 中转 v49 被截成 v1（局部区 PoolCounts
    # 所在寄存器），ART 报 register v1 ... expected Integer。
    # 栈区编号不变：stack_base = 4 + n_local_vars 与旧值 n_local_vars+4 相同。
    scratch_base = 0
    # 高寄存器中转区（v5..v11）：只有寄存器规模会超 v255 的方法才预留，
    # 小方法保持与旧产物逐字节相同的布局。估算上界含发射期临时槽余量。
    stage_base = None
    if (SCRATCH_N + 1 + n_local_vars + max_stack + 32 + n_param_slots + 64) > 0xFF:
        stage_base = _STAGE_BASE
        SCRATCH_N = _STAGE_BASE + _STAGE_N
    # 同步方法独占 v4 保存入口锁对象，防止局部变量或暂存覆盖它。
    local_base = SCRATCH_N + int(is_synchronized)
    stack_base = local_base + n_local_vars
    param_base = stack_base + max_stack + 32
    registers = param_base + n_param_slots
    base = 0

    def _layout_pass(pb):
        em2 = _Emitter(ctx, base, heights, is_static)
        em2.param_base = pb
        em2.stack_base = stack_base
        em2.n_param = n_param_slots
        em2.local_base = local_base
        em2.locals_stack_base = 0
        em2.scratch_base = scratch_base
        em2.stage_base = stage_base
        if is_synchronized:
            lock_reg = em2.scratch(4)
            em2.sync_reg = lock_reg
            if is_static:
                owner_desc = "L%s;" % ctx.owner_internal()
                em2.emit(D.f21c(D.CONST_CLASS, lock_reg, ctx.type_idx(owner_desc)))
            else:
                em2.emit(_move(D.MOVE_OBJECT, lock_reg, em2.lreg(0)))
            em2.emit(D.f11x(D.MONITOR_ENTER, lock_reg))
            em2.sync_body_start = len(em2.out)
        _emit_body(em2, insns, ctx, method_desc, heights, handlers)
        em2.body_end_index = len(em2.out)
        em2.code_end_pc = len(code)
        # JVM 的 handler 主体可以同时被普通分支引用，move-exception 必须独占入口。
        em2.cur_pc = None
        for handler_pc, ex_reg in em2.handler_registers.items():
            em2.handler_indices[handler_pc] = len(em2.out)
            if ex_reg <= 0xFF:
                em2.emit(D.f11x(D.MOVE_EXCEPTION, ex_reg))
            else:
                tmp = em2.scratch(0)
                em2.emit(D.f11x(D.MOVE_EXCEPTION, tmp))
                em2.emit(_move(D.MOVE_OBJECT, ex_reg, tmp))
            em2.emit_branch(b"\x00\x00", None, ("goto", handler_pc))
        if is_synchronized:
            # catch-all：方法体任何未处理异常都先释放隐式方法锁，再原样重抛。
            em2.sync_handler_index = len(em2.out)
            # 原 JVM 的 end_pc 可等于 code_length，必须映射到合成 handler 之前。
            em2.cur_pc = len(code)
            ex_reg = em2.scratch(1)
            em2.emit(D.f11x(D.MOVE_EXCEPTION, ex_reg))
            em2.emit(D.f11x(D.MONITOR_EXIT, em2.sync_reg))
            em2.emit(D.f11x(D.THROW, ex_reg))
        return em2

    # 第一遍只为拿到「局部区 + 栈区」实际用到的最大寄存器号。栈临时槽
    # （StringBuilder、invoke 实参搬家、lambda 实例）可能超出预留余量，
    # 此时参数区必须整体上移，否则参数寄存器不再贴顶 —— ART 要求参数必须
    # 位于 v(registers-ins)..v(registers-1)，否则 `aload_0` 读到一个从未赋值
    # 的寄存器，报 copy1 v14<-v11 type=Undefined（实测 App.reportLastCrash）。
    # 非参数区寄存器与 param_base 无关，所以第二遍一定收敛。
    try:
        for _attempt in range(8):
            em = _layout_pass(param_base)
            # param_base 既要不低于局部/栈区最大寄存器，也要 ≥ max_outs
            # （ART 要求 registers_size >= ins_size + outs_size）。
            need = max(em.max_reg + 1, em.max_outs)
            if param_base >= need:
                break
            param_base = need
        else:
            raise Unmappable("寄存器布局未收敛")
    except Unmappable as e:
        # 回退信号：insns 保持空，调用方改用官方 d8
        mc = MappedCode([], max_stack, registers, n_param_slots, 0)
        mc.insns = []
        mc.registers_size = registers
        mc.fallback_reason = f"unsupported-op: {e}"
        return mc

    # 参数寄存器必须真的贴在寄存器组顶端：DEX 规定实例方法的 this 在
    # v(registers-ins)，ART 的 verifier 直接按这个位置取参数。
    #
    # 曾用发射前算出的 registers（= stack_base + max_stack + 32）来定顶部，
    # 但 param_base 会在上面的收敛循环里被抬高，两者一旦不一致，
    # 生成的参数访问寄存器与实际位置错位 —— 实测 App.<init> 写出
    # `move-object v5, v6` 而 registers=39/ins=1（this 应在 v38），
    # ART 报 `[0x0] copy1 v5<-v6 type=Undefined` 拒掉整个 App 类、启动即闪退。
    #
    # 发射过程中非参数区寄存器与 param_base 无关，所以这里重算 registers
    # 不会让已发出的指令失效。
    registers = param_base + n_param_slots

    # 多遍布局：分支偏移定宽选型 + 8/16/32 位自适应放宽
    code_bytes, _pc_map = L.layout(em.out, em.payloads, base=base,
                                   aliases=em.aliases,
                                   payload_at=em.payload_at)

    mc = MappedCode(code_bytes, max_stack, registers,
                    n_param_slots, em.max_outs)
    mc.registers_size = registers
    if exc_rows:
        # 异常表必须在这里就把 JVM pc 换成 DEX 指令地址（code unit），
        # 并解析出最终的 catch type_idx。捕获类型走 ctx.type_idx_from_const，
        # R2 收集轮登记、freeze 后的 R3 才拿最终索引；绝不能在池重排前固化。
        mc.exception_table = _map_exception_table(
            exc_rows, em, code_bytes, _pc_map, ctx)
    if is_synchronized:
        # 合成方法级 catch-all 覆盖 monitor-enter 之后的原方法体，但不覆盖
        # 正常出口上的 monitor-exit；否则异常释放路径可能再次捕获 exit 异常。
        offsets, _total = _emitted_offsets(em, code_bytes)
        starts = em.sync_body_start
        ends = em.sync_handler_index
        cuts = sorted(i for i in em.sync_exit_indices if starts <= i < ends)
        intervals = []
        cur = starts
        for cut in cuts:
            if cur < cut:
                intervals.append((cur, cut))
            cur = cut + 1
        if cur < ends:
            intervals.append((cur, ends))
        rows = getattr(mc, "exception_table", None) or []
        for first, last in intervals:
            if offsets[first] < offsets[last]:
                rows.append((0, 0, 0, None, offsets[first], offsets[last],
                             offsets[em.sync_handler_index]))
        mc.exception_table = rows
    return mc


# ── 异常表：JVM pc → DEX code unit 地址 ──

def _emitted_offsets(em, code_bytes):
    """按 layout 实际发射结果，算出每个发射条目的 code unit 起始地址。

    不依赖 layout 返回内部 offs（那样要改 layout.py 的签名）：这里从最终
    字节流按 opcode 长度反推。tag 条目可能发射多条指令（ifrev = 条件分支 +
    goto；switch = 指令 + goto），按实际 opcode 长度逐段累加。
    """
    offs = []
    pos = 0
    units = len(code_bytes) // 2
    for e in em.out:
        offs.append(pos)
        tag = e[2]
        if tag is None:
            pos += len(e[1]) // 2
            continue
        kind = tag[0]
        if kind == "goto":
            pos += D.instr_len(code_bytes[pos * 2])
        elif kind in ("if1", "if2"):
            pos += 2
        elif kind == "ifrev":
            pos += 2 + D.instr_len(code_bytes[(pos + 2) * 2])
        elif kind == "switch":
            pos += 3 + D.instr_len(code_bytes[(pos + 3) * 2])
        else:
            raise Unmappable(f"未知布局 tag: {kind}")
    # payload 段在条目之后，未计入 pos（即 DEX insns 里 payload 起始地址）；
    # payload 必须 4 字节对齐，代码长度为奇数时 layout 会先补一个 nop。
    payload_units = sum(len(p) // 2 for p in em.payloads)
    pad_units = 1 if (em.payloads and pos % 2) else 0
    if pos + pad_units + payload_units != units:
        raise Unmappable(
            f"布局地址推算不一致 pos={pos} pad={pad_units} "
            f"payload={payload_units} units={units}")
    return offs, pos


def _map_exception_table(exc_rows, em, code_bytes, pc_map, ctx):
    """把 JVM 异常表映射成 DEX 形式的行，并保留原始 pc 与 catch 类型。

    每条行是 7 元组：
      (start_pc, end_pc, handler_pc, catch_type_idx, start_addr, end_addr,
       handler_addr)
    catch_type_idx 为 None 表示 catch-all（JVM catch_type=0）。

    保留 JVM 表原顺序（= 匹配优先级）；重叠区间的拆解与 handler 去重在
    dexassemble 里做（那里才需要 try_item 布局）。
    """
    offs, total = _emitted_offsets(em, code_bytes)

    def addr_of(pc):
        if pc == em.code_end_pc:
            return offs[em.body_end_index]
        i = pc_map.get(pc)
        if i is not None and i < len(offs):
            return offs[i]
        # 不是发射条目（nop 折叠、pop/dup 省略、end_pc 指向方法尾）：
        # 取其后第一条真实的 JVM 指令，语义等价于「跳过那些零宽指令」。
        for k, e in enumerate(em.out):
            if e[0] is not None and e[0] >= pc:
                return offs[k]
        return total

    rows = []
    for (start_pc, end_pc, handler_pc, catch_type) in exc_rows:
        if handler_pc not in em.handler_indices:
            raise Unmappable(f"异常 handler 入口未发射 pc={handler_pc}")
        if catch_type == 0:
            tidx = None
        elif hasattr(ctx, "type_idx_from_const"):
            # Bridge 的正式路径：Class 常量 → 内部名/数组描述符 → dex type_idx。
            # 未冻结时新增登记，freeze 后的 R3 返回最终索引。
            tidx = ctx.type_idx_from_const(catch_type)
        else:
            kind, name = ctx.get(catch_type)
            if kind != "class":
                raise Unmappable(f"catch_type #{catch_type} 不是 Class 常量")
            tidx = ctx.type_idx(name if name.startswith("[") else "L%s;" % name)
        start_addr = addr_of(start_pc)
        end_addr = addr_of(end_pc)
        handler_addr = offs[em.handler_indices[handler_pc]]
        if end_addr <= start_addr:
            continue
        rows.append((start_pc, end_pc, handler_pc, tidx,
                     start_addr, end_addr, handler_addr))
    return rows


# ── 指令宽度（dalvik code unit）──

def _instr_units(b):
    return len(b) // 2


def _fits4(r):
    """35c / 22c 这类窄格式的寄存器字段是 4 位（v0..v15）。"""
    return 0 <= r <= 15


# ── 主体：逐指令映射 ──

def _emit_body(em, insns, ctx, method_desc, heights, handler_pcs=()):
    by_pc = {ins.pc: i for i, ins in enumerate(insns)}
    base = em.base
    # 参数播种：JVM 局部槽 → 描述符（数组/引用）
    _j = 0
    if not em.is_static:
        em.param_desc[0] = "this"
        _j = 1
    for _d in _split_desc(method_desc)[0]:
        if _d[:1] in ("L", "["):
            em.param_desc[_j] = _d
        _j += _width(_d)
    handler_set = set(handler_pcs)
    r = em.lreg
    rs = em.sreg

    for i, ins in enumerate(insns):
        em.cur_pc = ins.pc
        em.stage_used = 0
        h = heights.get(ins.pc)
        if h is None:
            h = 0
        n = ins.name
        a = ins.args

        if ins.pc in handler_set:
            em.handler_registers[ins.pc] = em.sreg(0)
            em.aliases[ins.pc] = len(em.out)
            em.slot_types[0] = "ref"

        # ── 常量压栈 ──
        if n == "nop":
            continue
        if n == "aconst_null":
            # 必须落到这个栈槽最终的寄存器：invoke 实参是按 sreg(start+i) 算的，
            # 而 sreg 会解析 stack_alias。Router.<clinit> 里 dup 建立了
            # stack_alias={1:0}，aconst_null 在 h=2 写入，而 invokespecial 的
            # 第二个实参按 start+1 读取，两边若不经同一条解析路径就会错位，
            # 实测生成 `copy1 v20<-v17 type=Undefined` 致整个 Router 类被拒。
            # 这里用 sreg(h)（而不是 rs 的壳）确保与实参侧同一口径。
            reg = rs(h)
            em.slot_types[h] = "ref"
            em.const_int(reg, 0)
            continue
        if n.startswith("iconst_"):
            v = -1 if n == "iconst_m1" else int(n[len("iconst_"):])
            em.slot_types[h] = "int"
            em.const_int(rs(h), v)
            continue
        if n in ("lconst_0", "lconst_1"):
            em.slot_types[h] = "wide"
            em.const_long(rs(h), 0 if n == "lconst_0" else 1)
            continue
        if n in ("fconst_0", "fconst_1", "fconst_2"):
            f = float(n[len("fconst_"):])
            bits = struct.unpack("<I", struct.pack("<f", f))[0]
            em.slot_types[h] = "int"
            em.const_int(rs(h), bits)
            continue
        if n in ("dconst_0", "dconst_1"):
            dv = 0.0 if n == "dconst_0" else 1.0
            bits = struct.unpack("<Q", struct.pack("<d", dv))[0]
            em.slot_types[h] = "wide"
            em.const_long(rs(h), bits)
            continue
        if n == "bipush":
            em.slot_types[h] = "int"
            em.const_int(rs(h), struct.unpack(">b", a)[0])
            continue
        if n == "sipush":
            em.slot_types[h] = "int"
            em.const_int(rs(h), struct.unpack(">h", a)[0])
            continue
        if n in ("ldc", "ldc_w", "ldc2_w"):
            _emit_ldc_s(em, ins, ctx, h, rs)
            continue

        # ── 局部变量 ──
        if n in J.LOAD_OPS or (n.startswith(("iload", "lload", "fload", "dload", "aload"))):
            kind = n[0]
            idx = _local_index(n, a)
            slot = _local_slot(ctx, ins, idx)
            op = {"i": D.MOVE, "l": D.MOVE_WIDE, "f": D.MOVE,
                  "d": D.MOVE_WIDE, "a": D.MOVE_OBJECT}[kind]
            em.slot_types[h] = {"a": "ref", "l": "wide", "d": "wide"}.get(kind, "int")
            em.emit(_move(op, rs(h), r(slot)))
            if kind == "a":
                _d = em.param_desc.get(idx) or em.local_desc.get(r(slot))
                if _d:
                    em.arr_desc[rs(h)] = _d
                else:
                    em.arr_desc.pop(rs(h), None)
            continue
        if n.startswith(("istore", "lstore", "fstore", "dstore", "astore")):
            kind = n[0]
            idx = _local_index(n, a)
            slot = _local_slot(ctx, ins, idx)
            src = h - _width_of_kind(kind)
            # 以指令种类为准：JVM verifier 保证 istore 只能存 int、astore 只能存引用。
            # 只有 astore + 栈上已知是 int 这一种兼容写法需要改发 move
            # （javac 把 lambda 桥接折叠成返回 boolean 的 invoke 时会出现）。
            # 不再根据“栈槽上残留的 ref/wide”反向修正：slot_types 是线性发射的
            # 最后写入，分支合流处会泄漏死路径的类型，实测 istore 被误发
            # move-object（ART `copy1 v4<-v7 type=Integer`）。
            src_type = em.known_type_at(h, _width_of_kind(kind))
            if kind == "a" and src_type == "int":
                op = D.MOVE
            else:
                op = {"i": D.MOVE, "l": D.MOVE_WIDE, "f": D.MOVE,
                      "d": D.MOVE_WIDE, "a": D.MOVE_OBJECT}[kind]
            em.emit(_move(op, r(slot), rs(src)))
            if kind == "a":
                _d = em.arr_desc.get(rs(src))
                if _d:
                    em.local_desc[r(slot)] = _d
                else:
                    em.local_desc.pop(r(slot), None)
            continue
        if n == "iinc":
            # wide iinc 是 u2 索引 + i2 增量；普通是 u1 + i1。
            if len(a) == 4:
                idx = int.from_bytes(a[:2], "big")
                inc = struct.unpack(">h", a[2:4])[0]
            else:
                idx = a[0]
                inc = struct.unpack(">b", a[1:2])[0]
            slot = _local_slot(ctx, ins, idx)
            _lit = _int_lit_arith(em, D.ADD_INT_LIT8, r(slot), r(slot), inc)
            if _lit:
                em.emit(_lit)
            continue

        # ── 数组 ──
        if n in _ARRAY_LOAD:
            op, w = _ARRAY_LOAD[n]
            arr = h - 2
            idxr = h - 1
            # 结果槽是 h-2（弹掉数组与索引两个槽后压入值），不是 h-1。
            # 原槽 h-2 上是数组引用（"ref"），不覆盖会让 istore 选 move-object
            # 搬一个 byte/int（ART 实测 `Ids.sha256 copy1 v9<-v12 type=Byte`）。
            # aaload 结果仍是引用；laload/daload 占两槽、低槽也在 h-2；其余是 int。
            _adesc = em.arr_desc.get(rs(arr))
            if n == "baload" and _adesc == "[Z":
                op = D.AGET_BOOLEAN
            if n == "aaload":
                em.slot_types[h - 2] = "ref"
                if _adesc and _adesc.startswith("["):
                    em.arr_desc[em.sreg(h - 2)] = _adesc[1:]
            elif w == 2:
                em.slot_types[h - 2] = "wide"
            else:
                em.slot_types[h - 2] = "int"
                em.arr_desc.pop(em.sreg(h - 2), None)
            _vkind = ("wide" if op == D.AGET_WIDE else
                      "ref" if op == D.AGET_OBJECT else "int")
            _emit_23x(em, op, rs(arr), rs(arr), rs(idxr),
                      kd=_vkind, ka="ref", kb="int")
            continue
        if n in _ARRAY_STORE:
            op, w = _ARRAY_STORE[n]
            arr = h - 1 - w - 1
            idxr = h - 1 - w
            val = h - w
            if n == "bastore" and em.arr_desc.get(rs(arr)) == "[Z":
                op = D.APUT_BOOLEAN
            # 23x 语义：aput vAA(值), vBB(数组), vCC(索引)。
            # 旧发射 (arr, idxr, val) 把值传到索引位、数组传到值位——
            # ART 实测 Router.status [0x367]
            #   aput-object v54, v55, v56 + Double.valueOf 结果在 v56
            #   → Invalid reg type for array index (Double)
            _vkind = ("wide" if op == D.APUT_WIDE else
                      "ref" if op == D.APUT_OBJECT else "int")
            _emit_23x(em, op, rs(val), rs(arr), rs(idxr),
                      kd=_vkind, ka="ref", kb="int")
            continue
        if n == "arraylength":
            _r = rs(h - 1)
            if _r <= 15:
                em.emit(D.f12x(D.ARRAY_LENGTH, _r, _r))
            else:
                _t = em.scratch(0)
                em.emit(_move(D.MOVE_OBJECT, _t, _r))
                em.emit(D.f12x(D.ARRAY_LENGTH, _t, _t))
                em.emit(_move(D.MOVE, _r, _t))
            # 该槽现在是 int（长度），必须改登记：原值可能是 ref（数组本身），
            # 不更新会让后续搬移误选 move-object，ART 报
            # `copy1 v11<-v15 type=Integer`（实测 Store.clearRequestLog）。
            em.slot_types[h - 1] = "int"
            continue

        # ── 字段 ──
        if n in J.FIELD_OPS:
            _emit_field_s(em, ins, ctx, h, rs)
            continue

        # ── 方法调用 ──
        if n in J.CALL_OPS:
            _emit_invoke_s(em, ins, ctx, h, rs)
            continue

        # ── 运算 ──
        if n in _BINOP:
            op, w = _BINOP[n]
            is_shift = n[1:] in ("shl", "shr", "ushr")
            if n[0] in ("l", "d") and not is_shift:
                # 两个宽操作数各占 2 槽：目的落 h-4，第二操作数低位在 h-2。
                # 旧公式 h-w-1 把目的落在宽对的高半上——ART 实测
                # [0x5F] register v19 ... expected Long (Low Half)
                dst = h - 4
                rhs = h - 2
            elif is_shift:
                # 移位：宽值/值在前 + int 移位数在栈顶，共 w+1 槽
                dst = h - (w + 1)
                rhs = h - 1
            else:
                dst = h - 2
                rhs = h - 1
            em.slot_types[dst] = ("wide" if n[0] in ("l", "d") else "int")
            _okind = "wide" if n[0] in ("l", "d") else "int"
            _emit_23x(em, op, rs(dst), rs(dst), rs(rhs),
                      kd=_okind, ka=_okind, kb="int" if is_shift else _okind)
            continue
        if n in _UNOP:
            op = _UNOP[n]
            w = 2 if n[0] in ("l", "d") else 1
            _r = rs(h - w)
            if _r + w - 1 <= 15:
                em.emit(D.f12x(op, _r, _r))
            else:
                _t = em.scratch(1)
                mv = D.MOVE_WIDE if w == 2 else D.MOVE
                em.emit(_move(mv, _t, _r))
                em.emit(D.f12x(op, _t, _t))
                em.emit(_move(mv, _r, _t))
            continue
        if n in _CVT:
            op, sw, dw = _CVT[n]
            dst = h - sw
            _r = rs(dst)
            # 产出类型必须按 dw 登记：槽上残留的是转换前的类型（如
            # lsub 留下的 "wide"），l2i 不更新的话后续 astore 查到
            # "wide" 发 move-wide，把 byte[] 引用按宽对搬（ART 实测
            # [0x81] copy2 v12<-v18 type=Precise Reference: byte[]/Long (High Half)）
            em.slot_types[dst] = ("wide" if dw == 2 else "int")
            if _r + max(sw, dw) - 1 <= 15:
                em.emit(D.f12x(op, _r, _r))
            else:
                _t = em.scratch(1)
                em.emit(_move(D.MOVE_WIDE if sw == 2 else D.MOVE, _t, _r))
                em.emit(D.f12x(op, _t, _t))
                em.emit(_move(D.MOVE_WIDE if dw == 2 else D.MOVE, _r, _t))
            continue
        if n in ("lcmp", "fcmpl", "fcmpg", "dcmpl", "dcmpg"):
            op = {"lcmp": D.CMP_LONG, "fcmpl": D.CMPL_FLOAT, "fcmpg": D.CMPG_FLOAT,
                  "dcmpl": D.CMPL_DOUBLE, "dcmpg": D.CMPG_DOUBLE}[n]
            w = 2 if n[0] in ("l", "d") else 1
            # cmp 消费两个操作数（宽=4 槽 / 窄=2 槽），int 结果落 h-2*w
            dst = h - 2 * w
            # cmp* 一律产出 int（结果 -1/0/1），落在被压缩后的低位槽。
            em.slot_types[dst] = "int"
            _ck = "wide" if n[0] in ("l", "d") else "int"
            _emit_23x(em, op, rs(dst), rs(dst), rs(h - w),
                      kd="int", ka=_ck, kb=_ck)
            continue

        # ── 栈操作 ──
        if n in _STACK_OPS:
            _emit_stack_op_s(em, ins, h, rs)
            continue

        # ── 对象 ──
        if n == "new":
            idx = struct.unpack(">H", a[:2])[0]
            tidx = ctx.type_idx_from_const(idx)
            em.slot_types[h] = "ref"
            at = _emit_21c(em, D.NEW_INSTANCE, rs(h), tidx, "ref")
            em.uninit[h] = at
            continue
        if n == "newarray":
            atype = a[0]
            elem = _NEWARRAY_TYPE.get(atype)
            if elem is None:
                raise ValueError(f"newarray 类型非法: {atype}")
            # new-array 的 type 必须是**数组**类型（[B），不是元素类型（B）：
            # 传元素类型时 ART 报 `can't new-array class 'B' (not an array)`
            # 并拒掉整类（实测 App.reportLastCrash → App 起不来）。
            tidx = ctx.type_idx("[" + elem)
            _r = rs(h - 1)
            em.arr_desc[_r] = "[" + elem
            if _r <= 15:
                em.emit(D.f22c(D.NEW_ARRAY, _r, _r, tidx))
            else:
                _t = em.scratch(0)
                em.emit(_move(D.MOVE, _t, _r))
                em.emit(D.f22c(D.NEW_ARRAY, _t, _t, tidx))
                em.emit(_move(D.MOVE_OBJECT, _r, _t))
            em.slot_types[h - 1] = "ref"
            continue
        if n == "anewarray":
            idx = struct.unpack(">H", a[:2])[0]
            # new-array 的 type 必须是**数组**类型描述符（[Ljava/lang/String;、[[I）。
            #
            # 不能用 type_idx_from_const：它只把内部名补成 L..;，不保证带 [，
            # 结果是 new-array 指向元素类型 → ART 报
            # `can't new-array class 'L...;' (not an array)` 并拒掉整类
            # （实测 com.wb.api.App.reportLastCrash → 启动即闪退）。
            # 常量给的是**组件类型**，本身可能就是数组类型（anewarray "[B" 要
            # 生成 byte[][]，实测 okio.Buffer.snapshot 的 Segment.data 表）。
            # 旧写法「已带 [ 就不加」把目标类型写成 [B，aput-object 存 byte[]
            # 引用时 ART 报 `[0x71] primitive array type ... byte[] source for
            # aput-object` 并拒掉整类；目标类型恒为组件类型再加一层 [。
            elem_desc = ctx.type_desc_of_const(idx)
            arr_desc = "[" + elem_desc
            tidx = ctx.type_idx(arr_desc)
            _r = rs(h - 1)
            em.arr_desc[_r] = arr_desc
            if _r <= 15:
                em.emit(D.f22c(D.NEW_ARRAY, _r, _r, tidx))
            else:
                _t = em.scratch(0)
                em.emit(_move(D.MOVE, _t, _r))
                em.emit(D.f22c(D.NEW_ARRAY, _t, _t, tidx))
                em.emit(_move(D.MOVE_OBJECT, _r, _t))
            em.slot_types[h - 1] = "ref"
            continue
        if n == "multianewarray":
            idx = struct.unpack(">H", a[:2])[0]
            dims = a[2]
            descriptor = ctx.type_desc_of_const(idx)
            _emit_multianewarray(em, h - dims, dims, descriptor)
            continue
        if n == "checkcast":
            idx = struct.unpack(">H", a[:2])[0]
            tidx = ctx.type_idx_from_const(idx)
            em.slot_types[h - 1] = "ref"
            dst = rs(h - 1)
            desc = ctx.type_desc_of_const(idx)
            if desc.startswith("["):
                em.arr_desc[dst] = desc
            else:
                em.arr_desc.pop(dst, None)
            _emit_21c(em, D.CHECK_CAST, dst, tidx, "ref", reads=True)
            continue
        if n == "instanceof":
            idx = struct.unpack(">H", a[:2])[0]
            tidx = ctx.type_idx_from_const(idx)
            # instanceof: [ref] -> [int]，产出值落在 h-1。
            # 不登记时该槽残留上一份类型，若上游是 ref 就会让后续 astore
            # 发 move-object 搬一个 int，ART 报 copy1 ... type=Boolean/Int。
            em.slot_types[h - 1] = "int"
            _r = rs(h - 1)
            if _r <= 15:
                em.emit(D.f22c(D.INSTANCE_OF, _r, _r, tidx))
            else:
                _t = em.scratch(0)
                em.emit(_move(D.MOVE_OBJECT, _t, _r))
                em.emit(D.f22c(D.INSTANCE_OF, _t, _t, tidx))
                em.emit(_move(D.MOVE, _r, _t))
            continue
        if n == "athrow":
            ex_reg = rs(h - 1)
            if ex_reg > 0xFF:
                tmp = em.scratch(0)
                em.emit(_move(D.MOVE_OBJECT, tmp, ex_reg))
                ex_reg = tmp
            em.emit(D.f11x(D.THROW, ex_reg))
            em.reset_block_state()
            continue
        if n == "monitorenter":
            _emit_monitor(em, D.MONITOR_ENTER, rs(h - 1))
            continue
        if n == "monitorexit":
            _emit_monitor(em, D.MONITOR_EXIT, rs(h - 1))
            continue

        # ── 返回 ──
        # 不能只看 JVM 指令名的首字母。lambda 桥接方法经 javac 折叠后，
        # `areturn` 前面那条可能是返回 boolean 的 invoke：
        #   invoke-static {v5}, App;$lambda$0$1:(Ljava/lang/String;)Z
        #   move-result v5          ← 0x0a，int 变体
        #   return-object v5        ← 对 int 用 return-object
        # ART 报 `copy1 v3<-v8 type=Boolean` 并拒掉整个类（真机 dexdump 实测
        # App$$Lambda$215.invoke）。这里统一按栈槽实际类型选返回指令。
        if n in J.RETURN and em.sync_reg is not None:
            em.sync_exit_indices.append(em.emit(D.f11x(D.MONITOR_EXIT, em.sync_reg)))
        if n in ("ireturn", "freturn", "lreturn", "dreturn", "areturn"):
            # 宽值返回由 JVM 指令名直接定：lreturn/dreturn 必然是 2 槽宽值。
            # 不能因为栈槽类型登记不准就改发 return-object——实测
            # Store.copyRequestLogTo 返回 J 却发 return-object，ART 报
            # `[0x54] return-object not expected`。
            if n in ("lreturn", "dreturn"):
                ret_op, move_op, ret_reg = D.RETURN_WIDE, D.MOVE_WIDE, rs(h - 2)
            else:
                actual = em.known_type_at(h, 1)
                # lambda 桥接折叠后，areturn 的实际值可能来自返回 int 的调用。
                is_ref = actual != "int" if n == "areturn" else actual == "ref"
                ret_op = D.RETURN_OBJECT if is_ref else D.RETURN
                move_op = D.MOVE_OBJECT if is_ref else D.MOVE
                ret_reg = rs(h - 1)
            if ret_reg > 0xFF:
                tmp = em.scratch(0)
                em.emit(_move(move_op, tmp, ret_reg))
                ret_reg = tmp
            em.emit(D.f11x(ret_op, ret_reg))
            em.reset_block_state()
            continue
        if n == "return":
            em.emit(D.f10x(D.RETURN_VOID))
            em.reset_block_state()
            continue

        # ── 跳转 ──
        if n in ("goto", "goto_w"):
            if ins.pc in em.skip_jvm_pc:
                continue
            em.emit_branch(b"\x00\x00", ins.pc, ("goto", ins.target))
            em.reset_block_state()
            continue
        if n.startswith("if"):
            _emit_if(em, ins, h, base, insns, by_pc, i, rs)
            continue
        if n in ("tableswitch", "lookupswitch"):
            _emit_switch(em, ins, ctx, h, n)
            em.reset_block_state()
            continue

        raise Unmappable(f"未处理指令: {n} pc={ins.pc}")


# ── 辅助：switch ──

def _emit_switch(em, ins, ctx, h, name):
    """tableswitch / lookupswitch → packed-switch / sparse-switch + payload。

    JVM 跳转表原样保留在 ins.args（含对齐填充），这里解析成
    Dalvik payload 并追加到 em.payloads，条目顺序与 payload 一一对应。
    """
    raw = ins.args
    pad = (4 - ((ins.pc + 1) & 3)) & 3   # opcode 之后纯填充字节数
    p = pad
    # h-1 是 switch 选择子的栈槽，reg() 负责加 base
    reg = em.sreg(h - 1)
    # packed/sparse-switch 是 31t：寄存器字段只有 8 位，选择子超 v255 时
    # 先搬进中转区（switch 只读选择子、不写回，搬入后无需搬出）；
    # 中转区不可用或不足时 _stage_reg 抛 Unmappable 走 d8 回退，绝不截断。
    if reg > 0xFF:
        reg = _stage_reg(em, reg, "int")
    if name == "tableswitch":
        default = struct.unpack(">i", raw[p:p + 4])[0]
        lo, hi = struct.unpack(">ii", raw[p + 4:p + 12])
        count = hi - lo + 1
        base = p + 12
        offs = [struct.unpack(">i", raw[base + 4 * k:base + 4 * k + 4])[0]
                for k in range(count)]
        is_packed = True
        # packed-switch payload：u16 ident, u16 size(=4+2*count), i32 first_key,
        # [count] i32 目标偏移。size 是 payload 自身的 u16 个数，不含任何 default
        # 项——Dalvik 的 default 不在 payload 里，由 switch 后紧跟的 goto 兜底。
        # 目标先填 JVM 绝对 pc，由 layout 重定位成 code offset。
        payload = bytearray()
        payload += struct.pack("<HHi", 0x0100, count, lo)
        for d in offs:
            payload += struct.pack("<i", ins.pc + d)
    else:
        default = struct.unpack(">i", raw[p:p + 4])[0]
        npairs = struct.unpack(">i", raw[p + 4:p + 8])[0]
        base = p + 8
        is_packed = False
        pairs = [(struct.unpack(">i", raw[base + 8 * k:base + 8 * k + 4])[0],
                  struct.unpack(">i", raw[base + 8 * k + 4:base + 8 * k + 8])[0])
                 for k in range(npairs)]
        # sparse-switch payload：u16 ident(0x0200), u16 size(=npairs),
        # [npairs] i32 key，然后 [npairs] i32 目标偏移。同样不含 default。
        # ident 0x0300 是 fill-array-data，不是 sparse-switch；写错会让 ART 按
        # fill-array 解析并报 code did not end where expected。
        payload = bytearray()
        payload += struct.pack("<HH", 0x0200, npairs)
        for key, _d in pairs:
            payload += struct.pack("<i", key)
        for key, d in pairs:
            payload += struct.pack("<i", ins.pc + d)

    em.payloads.append(bytes(payload))
    pidx = len(em.payloads) - 1
    # switch 与跟随的 goto 合为一个 tag：布局阶段统一按 3 + goto 宽度占位，
    # 否则 _size 与实际写出的字节数会差一条指令，后续所有偏移全错。
    idx = em.emit_branch(b"\x00" * 6, ins.pc,
                         ("switch", is_packed, reg, pidx, ins.pc + default))
    em.payload_at.append(idx)
    em.skip_jvm_pc.add(ins.pc)


# ── 辅助：move ──

def _emit_monitor(em, opcode, reg):
    if reg > 0xFF:
        tmp = em.scratch(0)
        em.emit(_move(D.MOVE_OBJECT, tmp, reg))
        reg = tmp
    em.emit(D.f11x(opcode, reg))


_MOVE_KIND = {"int": D.MOVE, "wide": D.MOVE_WIDE, "ref": D.MOVE_OBJECT}

_STAGE_BASE = 5      # 中转区起点（v5），避开 v0..v3 的旧暂存与 v4 的同步锁
_STAGE_N = 7         # 单条指令最多中转 7 个寄存器（两个宽对 + 一个窄值）


def _stage_alloc(em, w=1):
    """在低区中转区里划 w 个连续寄存器，不发射任何指令。"""
    base = getattr(em, "stage_base", None)
    if base is None:
        raise Unmappable("高寄存器中转区未启用")
    used = em.stage_used
    if used + w > _STAGE_N:
        raise Unmappable("高寄存器中转区不足")
    em.stage_used = used + w
    return em.scratch(base + used)


def _stage_reg(em, reg, kind):
    """把超过 8 位字段的寄存器搬进中转区，返回可直接编码的寄存器号。"""
    if reg <= 0xFF:
        return reg
    t = _stage_alloc(em, 2 if kind == "wide" else 1)
    em.emit(_move(_MOVE_KIND[kind], t, reg))
    return t


def _emit_23x(em, op, dst, a, b, kd="int", ka="int", kb="int"):
    """23x 指令：三个寄存器字段都只有 8 位，超界时先中转再搬回。

    dst 按**操作数类型** ka 中转（原地运算时 dst 就是操作数 a，用结果类型
    搬入会把宽值的低半当 int，verifier 直接拒）；dst 与 a 不同号时（aput 的
    值与数组）dst 按自己的结果类型 kd 中转。写回一律用 kd。
    操作数一律在写回 dst 之前读完，因此 dst 与操作数同号也安全。
    """
    if a == dst:
        sd = _stage_reg(em, dst, ka)
        sa = sd
    else:
        sd = _stage_reg(em, dst, kd)
        sa = _stage_reg(em, a, ka)
    sb = _stage_reg(em, b, kb)
    em.emit(D.f23x(op, sd, sa, sb))
    if sd != dst:
        em.emit(_move(_MOVE_KIND[kd], dst, sd))


def _emit_21c(em, op, reg, idx, kind="ref", reads=False):
    """21c 指令：目的寄存器只有 8 位，超界时先中转再搬回。返回发射下标。

    reads=False（new-instance / const-string / const-class）时目的寄存器是
    纯写，不能先把它的旧值搬进中转区 —— 那个寄存器里可能是 int 或宽值的
    低半，move-object 会被 verifier 判类型不符。reads=True（check-cast）
    才需要把原值搬进去。
    """
    if reads:
        sr = _stage_reg(em, reg, kind)
    else:
        sr = reg if reg <= 0xFF else _stage_alloc(em, 2 if kind == "wide" else 1)
    at = em.emit(D.f21c(op, sr, idx))
    if sr != reg:
        em.emit(_move(_MOVE_KIND[kind], reg, sr))
    return at


def _move(op, dst, src):
    """按寄存器大小自动选 move 变体，返回编码字节。

    f12x 的两个寄存器字段都只有 4 位（v0..v15），但这里曾用 <=0xFF 判断，
    结果 dst=5/src=38 这种组合走了 f12x，src 被截成 38&0xF=6 写成
    `move-object v5, v6`。参数寄存器本身就贴在寄存器组顶端（j 类方法有
    registers/ins 时动辄 30+），必然超 15，于是 `App.<init>` 的 this 读错，
    verifier 报 copy1 v5<-v6 type=Undefined 拒掉整个 App 类，装机即闪退。
    """
    if dst <= 0xF and src <= 0xF:
        return D.f12x(op, dst, src)
    if dst <= 0xFF and src <= 0xFF:
        return D.f22x(_from16_of(op), dst, src)
    return D.f32x(_move_32(op), dst, src)


_FROM16_MAP = {
    D.MOVE: D.MOVE_FROM16, D.MOVE_WIDE: D.MOVE_WIDE_FROM16,
    D.MOVE_OBJECT: D.MOVE_OBJECT_FROM16,
}
_MAP16_MAP = {
    D.MOVE: D.MOVE_16, D.MOVE_WIDE: D.MOVE_WIDE_16,
    D.MOVE_OBJECT: D.MOVE_OBJECT_16,
}


def _from16_of(op):
    return _FROM16_MAP[op]


def _move_32(op):
    """12x 操作码 -> 32x 对应变体（v0..v65535）。"""
    return _MAP16_MAP[op]


def _move_to16(op):
    return _FROM16_MAP[op] + 1


def _load_const_local(r, value):
    return None


# ── 辅助：局部变量索引 ──

def _local_index(name, args):
    tail = name.rsplit("_", 1)[-1]
    if tail.isdigit():
        return int(tail)
    if not args:
        return 0
    # wide 前缀展开后的局部变量索引是 u2；普通形式是 u1。
    if len(args) >= 2:
        return int.from_bytes(args[:2], "big")
    return args[0]


def _local_slot(ctx, ins, idx):
    return ins.pc_slot if hasattr(ins, "pc_slot") else idx


def _width_of_kind(k):
    return 2 if k in ("l", "d") else 1


# ── 辅助：字面量运算 ──

def _int_lit_arith(em, op8, dst, src, lit):
    """选 lit8 / lit16 变体，越界回退成 const + 三寄存器运算。

    wide iinc 的增量可任意大（AndroidX 里就有 -200），不能只支持 lit8。
    寄存器宽度也必须一起判：22b 是 8 位（v0..v255），22s 只有 4 位
    （v0..v15），23x 是 8 位；超界一律走中转区，绝不静默截断。
    高寄存器路径返回空字节（指令已由本函数自己发射），调用方需判空。
    """
    if -128 <= lit <= 127 and dst <= 0xFF and src <= 0xFF:
        return D.f22b(op8, dst, src, lit)
    _LIT16 = {
        D.ADD_INT_LIT8: D.ADD_INT_LIT16,
        D.RSUB_INT_LIT8: D.ADD_INT_LIT16,      # 不会用到 RSUB；保守退回
        D.MUL_INT_LIT8: D.MUL_INT_LIT16,
        D.DIV_INT_LIT8: D.DIV_INT_LIT16,
        D.REM_INT_LIT8: D.REM_INT_LIT16,
        D.AND_INT_LIT8: D.AND_INT_LIT16,
        D.OR_INT_LIT8: D.OR_INT_LIT16,
        D.XOR_INT_LIT8: D.XOR_INT_LIT16,
    }
    if (-32768 <= lit <= 32767 and op8 in _LIT16
            and dst <= 0xF and src <= 0xF):
        return D.f22s(_LIT16[op8], dst, src, lit)
    _3OP = {
        D.ADD_INT_LIT8: D.ADD_INT,
        D.MUL_INT_LIT8: D.MUL_INT,
        D.DIV_INT_LIT8: D.DIV_INT,
        D.REM_INT_LIT8: D.REM_INT,
        D.AND_INT_LIT8: D.AND_INT,
        D.OR_INT_LIT8: D.OR_INT,
        D.XOR_INT_LIT8: D.XOR_INT,
        D.SHL_INT_LIT8: D.SHL_INT,
        D.SHR_INT_LIT8: D.SHR_INT,
        D.USHR_INT_LIT8: D.USHR_INT,
    }
    if dst <= 0xFF and src <= 0xFF:
        tmp = em.scratch(0)
        em.const_int(tmp, lit)
        return D.f23x(_3OP[op8], dst, src, tmp)
    # 高寄存器：整体搬进中转区再运算，结果搬回原寄存器。
    sd = _stage_reg(em, dst, "int")
    ss = sd if src == dst else _stage_reg(em, src, "int")
    tail = _int_lit_arith(em, op8, sd, ss, lit)
    if tail:
        em.emit(tail)
    if sd != dst:
        em.emit(_move(D.MOVE, dst, sd))
    return b""


# ── 辅助：ldc ──

def _emit_ldc_s(em, ins, ctx, h, rs):
    """栈版 ldc：寄存器号走 rs()，不直接传逻辑槽位。"""
    cp = ctx.const_pool
    idx = ins.args[0] if len(ins.args) == 1 else struct.unpack(">H", ins.args[:2])[0]
    kind, val = cp.get(idx)
    slot = rs(h)
    em.slot_types[h] = {"int": "int", "float": "int", "long": "wide",
                        "double": "wide", "string": "ref", "class": "ref"}.get(kind, "int")
    if kind in ("int",):
        em.const_int(slot, val)
    elif kind == "float":
        # CONSTANT_Float 已经是 IEEE 位模式（parser 存 r.u4()），直接落寄存器。
        em.const_int(slot, val & 0xFFFFFFFF)
    elif kind == "long":
        em.const_long(slot, val & 0xFFFFFFFFFFFFFFFF)
    elif kind == "double":
        # CONSTANT_Double 同理是原始 64 位，不能再按浮点值重打包，
        # 否则 1.0625 → 0x43cff88000000000 这类二次转换。
        em.const_long(slot, val & 0xFFFFFFFFFFFFFFFF)
    elif kind == "string":
        _emit_21c(em, D.CONST_STRING, slot, ctx.string_idx(idx), "ref")
    elif kind == "class":
        _emit_21c(em, D.CONST_CLASS, slot, ctx.type_idx_from_const(idx), "ref")
    else:
        raise ValueError(f"ldc 常量类型不支持: {kind}")


def _emit_ldc(em, ins, ctx, h, name):
    cp = ctx.const_pool
    idx = ins.args[0] if len(ins.args) == 1 else struct.unpack(">H", ins.args[:2])[0]
    kind, val = cp.get(idx)
    if kind == "int":
        em.const_int(rs(h), val)
    elif kind == "float":
        em.const_int(rs(h), val & 0xFFFFFFFF)
    elif kind == "long":
        em.const_long(rs(h), val & 0xFFFFFFFFFFFFFFFF)
    elif kind == "double":
        em.const_long(rs(h), val & 0xFFFFFFFFFFFFFFFF)
    elif kind == "string":
        _emit_21c(em, D.CONST_STRING, em.sreg(h), ctx.string_idx(idx), "ref")
    elif kind == "class":
        _emit_21c(em, D.CONST_CLASS, em.sreg(h), ctx.type_idx_from_const(idx),
                  "ref")
    else:
        raise ValueError(f"ldc 常量类型不支持: {kind}")


# ── 辅助：字段 ──

def _desc_slot_type(desc):
    """字段/返回值描述符 → 槽位类型（ref / wide / int）。"""
    d = desc
    if d.startswith("["):
        return "ref"          # 数组引用一律当 ref，即使元素是 long/double
    if d in ("J", "D"):
        return "wide"
    if d in ("L",):
        return "ref"          # 不可能单独出现，防御
    if d == "V":
        return "void"
    if d.startswith("L"):
        return "ref"
    return "int"


def _emit_field_s(em, ins, ctx, h, rs):
    idx = struct.unpack(">H", ins.args[:2])[0]
    fname, fdesc, owner = ctx.field_ref(idx)
    w = _width(fdesc)
    fidx = ctx.field_idx_for(owner, fname, fdesc)
    op = _FIELD_OP[ins.name](_field_kind(fdesc))
    if ins.name in ("getstatic", "getfield"):
        dst = h - (1 if ins.name == "getfield" else 0)
        em.slot_types[dst] = _desc_slot_type(fdesc)
        if ins.name == "getfield":
            d = rs(dst)
            if d <= 15:
                em.emit(D.f22c(op, d, d, fidx))
            else:
                _t = em.scratch(0)
                em.emit(_move(D.MOVE_OBJECT, _t, d))
                em.emit(D.f22c(op, _t, _t, fidx))
                _wt = {"ref": D.MOVE_OBJECT, "wide": D.MOVE_WIDE}.get(
                    _desc_slot_type(fdesc), D.MOVE)
                em.emit(_move(_wt, d, _t))
                em.arr_desc.pop(_t, None)
        else:
            d = rs(dst)
            if d <= 0xFF:
                em.emit(D.f21c(op, d, fidx))
            else:
                tmp = em.scratch(0)
                em.emit(D.f21c(op, tmp, fidx))
                move_op = {"ref": D.MOVE_OBJECT, "wide": D.MOVE_WIDE}.get(
                    _desc_slot_type(fdesc), D.MOVE)
                em.emit(_move(move_op, d, tmp))
                em.arr_desc.pop(tmp, None)
        # 字段值是数组时必须登记描述符：baload/bastore 只有拿到 "[Z" 才发
        # aget-boolean/aput-boolean，漏登记会把 boolean[] 字段的读写编成
        # byte 变体，ART 报
        #   `put insn has type 'Byte' but expected type 'Boolean'`
        # （实测 kotlinx.serialization BooleanArrayBuilder.append、
        #   PluginGeneratedSerialDescriptor.isElementOptional）。
        # 非数组字段则清掉，避免槽位复用后残留上一次的 [Z。
        _d = rs(dst)
        if fdesc.startswith("["):
            em.arr_desc[_d] = fdesc
        else:
            em.arr_desc.pop(_d, None)
    else:
        if ins.name == "putstatic":
            src = rs(h - w)
            if src > 0xFF:
                tmp = em.scratch(0)
                move_op = {"ref": D.MOVE_OBJECT, "wide": D.MOVE_WIDE}.get(
                    _desc_slot_type(fdesc), D.MOVE)
                em.emit(_move(move_op, tmp, src))
                src = tmp
            em.emit(D.f21c(op, src, fidx))
        else:
            vr, orr = rs(h - w), rs(h - w - 1)
            # iput-object vAA, vBB：AA=对象实例、BB=值（AOSP 23x 规范）。
            # 旧发射 f22c(op, vr, orr) 把值装进 AA、对象装进 BB——整条反了，
            # ART 报 cannot access instance field cap$0 from object of type
            # UEH（实测 Lambda$55.<init> [0x9] 装机 verifier 拒类）。
            if orr + w - 1 <= 15 and vr <= 15:
                em.emit(D.f22c(op, orr, vr, fidx))
            else:
                t0, t1 = em.scratch(0), em.scratch(1)
                em.emit(_move(D.MOVE_OBJECT, t0, orr))
                # 值寄存器不能用普通的 move 搬：引用类型必须 move-object，
                # 否则 verifier 看到的是丢类型的 String/Object，实测
                # AccountPool.modelBlocked 报 `copy1 v1<-v28 type=String`。
                if w == 2:
                    wv = D.MOVE_WIDE
                elif _field_kind(fdesc) == "object":
                    wv = D.MOVE_OBJECT
                else:
                    wv = D.MOVE
                em.emit(_move(wv, t1, vr))
                em.emit(D.f22c(op, t0, t1, fidx))


def _field_kind(desc):
    """字段类型 → 'wide' / 'object' / 'int'。

    引用类型必须用 SGET_OBJECT/IGET_OBJECT 等，用 SGET/IGET 会让 ART 把
    对象字段当成 int 处理，实测 App.onCreate 生成 `sget v9, CrashHandler->INSTANCE`
    后直接 VerifyError。
    """
    d = desc
    while d.startswith("["):
        return "object"
    if d in ("J", "D"):
        return "wide"
    if d == "Z":
        return "boolean"
    if d == "B":
        return "byte"
    if d == "C":
        return "char"
    if d == "S":
        return "short"
    if d == "I":
        return "int"
    if d == "F":
        # float 是 category-1，DEX 与 int 共用 sget/iget 变体；
        # 漏映射会发成 get-object，ART 报
        # `expected field float ... but found Reference` 并拒整个类（实测 WbGlass）。
        return "int"
    return "object"


_FIELD_OP = {
    "getstatic": lambda k: {"int": D.SGET, "wide": D.SGET_WIDE, "object": D.SGET_OBJECT, "boolean": D.SGET_BOOLEAN, "byte": D.SGET_BYTE, "char": D.SGET_CHAR, "short": D.SGET_SHORT}[k],
    "putstatic": lambda k: {"int": D.SPUT, "wide": D.SPUT_WIDE, "object": D.SPUT_OBJECT, "boolean": D.SPUT_BOOLEAN, "byte": D.SPUT_BYTE, "char": D.SPUT_CHAR, "short": D.SPUT_SHORT}[k],
    "getfield": lambda k: {"int": D.IGET, "wide": D.IGET_WIDE, "object": D.IGET_OBJECT, "boolean": D.IGET_BOOLEAN, "byte": D.IGET_BYTE, "char": D.IGET_CHAR, "short": D.IGET_SHORT}[k],
    "putfield": lambda k: {"int": D.IPUT, "wide": D.IPUT_WIDE, "object": D.IPUT_OBJECT, "boolean": D.IPUT_BOOLEAN, "byte": D.IPUT_BYTE, "char": D.IPUT_CHAR, "short": D.IPUT_SHORT}[k],
}


# ── invokedynamic：LambdaMetafactory 降级 ──

_LMF_METHOD = ("java/lang/invoke/LambdaMetafactory", "metafactory", None)
_STRING_CONCAT_FACTORY = "Ljava/lang/invoke/StringConcatFactory;"


def lambda_method_name(idx):
    """indy 常量索引 → 合成类名（d8 约定：Owner$$Lambda$N）。"""
    return "$$Lambda$%d" % idx


def _is_string_concat_site(ctx, const_idx):
    """该 indy 站点是不是 StringConcatFactory（可用 StringBuilder 降级）。"""
    try:
        _sam, _desc, (_k, bsm_owner, bsm_name, _d), _args = ctx.indy_site(const_idx)
    except Exception:  # noqa: BLE001
        return False
    return bsm_owner == _STRING_CONCAT_FACTORY and bsm_name in (
        "makeConcat", "makeConcatWithConstants")


def _emit_switch_indy(em, ins, ctx, h, site):
    """java.lang.runtime.SwitchBootstraps（Java 21 模式匹配 switch）降级。

    站点形态固定为 `(Object, int) -> int`，bootstrap 参数是 Class 常量
    （typeSwitch）或枚举字段（enumSwitch）。返回下标后紧跟 tableswitch。

    ART 的 libcore 没有 SwitchBootstraps（d8 也是完全 desugar），所以这里
    按语义展开成 instance-of 链。restart 参数可能是非 0（带 guard 的
    case 会重新发起匹配），因此保留对 start 的判断。

    输出全部是固定 2 code unit 的指令，分支偏移直接按字节位置回填，
    不经过 layout 的 JVM pc 标签体系。
    """
    sam_name, sam_desc, bsm, args = site
    labels = []
    for a in args:
        e = ctx.cp.entries[a]
        if not e:
            return
        if e[0] == 7:
            labels.append(("class", ctx.type_idx_from_const(a)))
        elif e[0] == 9:
            fn, fd, fo = ctx.field_ref(a)
            labels.append(("enum", ctx.field_idx_for(fo, fn, fd)))
        else:
            raise Unmappable("SwitchBootstraps 参数类型不支持: tag=%d" % e[0])
    if not labels:
        raise Unmappable("SwitchBootstraps 没有标签")

    sel, start, tmp = em.scratch(0), em.scratch(1), em.scratch(2)
    dst = em.sreg(h - 2)
    out = bytearray(D.f22x(D.MOVE_OBJECT_FROM16, sel, em.sreg(h - 2)))
    out += D.f22x(D.MOVE_FROM16, start, em.sreg(h - 1))
    fixes = []          # (指令起始字节, 标签 id)
    marks = {}

    def branch21(op, a, label):
        p = len(out)
        out.extend(D.f21t(op, a, 0))
        fixes.append((p, label))

    def branch22(op, a, b, label):
        p = len(out)
        out.extend(D.f22t(op, a, b, 0))
        fixes.append((p, label))

    def const_dst(v):
        if dst <= 15 and -8 <= v <= 7:
            return D.f11n(D.CONST_4, dst, v)
        if dst <= 255 and -32768 <= v <= 32767:
            return D.f21s(D.CONST_16, dst, v)
        if dst <= 255:
            return D.f31i(D.CONST, dst, v & 0xFFFFFFFF)
        # const 系列的目的寄存器最多 8 位；大寄存器先落到 scratch3 再 move。
        t3 = em.scratch(3)
        return D.f31i(D.CONST, t3, v & 0xFFFFFFFF) + _move(D.MOVE, dst, t3)

    n = len(labels)
    # typeSwitch 语义：selector 为 null 返回 -1；无匹配返回 labels.length；
    # 默认值必须先写，后面的命中结果覆盖它（旧实现把 -1 写在最后，
    # 结果永远 -1，真机全部落到 null 分支）。
    out.extend(const_dst(-1))
    branch21(D.IF_EQZ, sel, ("done",))
    out.extend(const_dst(n))
    for i in range(n - 1, -1, -1):
        # i < start → 跳过本标签（restart 语义）
        out.extend(D.f11n(D.CONST_4, tmp, i) if i <= 7 else
                   D.f21s(D.CONST_16, tmp, i))
        branch22(D.IF_LT, tmp, start, ("end", i))
        kind, ref = labels[i]
        if kind == "class":
            out.extend(D.f22c(D.INSTANCE_OF, sel, tmp, ref))
            branch21(D.IF_EQZ, tmp, ("after", i))
        elif kind == "enum":
            out.extend(D.f21c(D.SGET_OBJECT, tmp, ref))
            branch22(D.IF_NE, sel, tmp, ("after", i))
        out.extend(const_dst(i))
        marks[("after", i)] = len(out)
        marks[("end", i)] = len(out)
    marks[("done",)] = len(out)

    for p, label in fixes:
        delta = (marks[label] - p) // 2
        struct.pack_into("<h", out, p + 2, delta)
    em.emit(bytes(out))
    em.slot_types[h - 2] = "int"


def _emit_lambda(em, ins, ctx, h):
    """invokedynamic(LambdaMetafactory) → 合成类实例化。

    JVM 在 indy 执行前已经把捕获值压栈，所以栈顶 n_cap 个槽就是构造参数。
    合成类在打包期由 lambda_synth 生成，这里只负责发三条指令：

        new-instance vH, LOwner$$Lambda$N;
        invoke-direct {vH, 捕获...}, <init>(捕获...)V

    对象寄存器放 vH（h 槽，此时是栈顶空闲位），不碰捕获槽 —— 有捕获也
    不需要额外的临时寄存器分配器，SAM 实例直接落在栈顶。
    """
    from . import lambda_synth as LS

    const_idx = struct.unpack(">H", ins.args[:2])[0]
    _site = ctx.indy_site(const_idx)
    _bsm_owner = _site[2][1]
    if _bsm_owner.startswith("L"):
        _bsm_owner = _bsm_owner[1:-1]
    if _bsm_owner == "java/lang/runtime/SwitchBootstraps":
        _emit_switch_indy(em, ins, ctx, h, _site)
        return
    spec = LS.decode_site(ctx, const_idx)
    if spec is None:
        # 不是可降级的 LambdaMetafactory 站点，也不是 StringConcatFactory：
        # 只对真正能识别的 concat 站点走降级，其余一律报 Unmappable，
        # 让这个类整类回退 d8。
        # 以前这里无条件调 _emit_string_concat，而 decode_site 容错后会把
        # 大量 metafactory 站点也返回 None，结果它们被当成字符串拼接处理失败，
        # 静默降级成返回默认值的桩（实测 45 个，含 LogBus.<clinit>、
        # StreamCache.stats 等核心方法）——装机后网关起不来。
        if _is_string_concat_site(ctx, const_idx):
            _emit_string_concat(em, ins, ctx, h)
            return
        raise Unmappable(
            f"未处理的 invokedynamic: {ctx.indy_site(const_idx)[2][1]}"
        )

    captured = spec.captures            # [(desc, jvm_slot)]，decode_site 已算好
    cap_descs = [d for d, _ in captured]
    n_cap = sum(_width(d) for d in cap_descs)

    cls_internal = ctx.owner_internal() + lambda_method_name(const_idx)
    ctx.register_lambda(cls_internal, spec)

    cls_desc = "L" + cls_internal + ";"
    itype = ctx.type_idx(cls_desc)
    init_desc = "(" + "".join(cap_descs) + ")V"
    init = ctx.method_idx_for(cls_desc, "<init>", init_desc)

    # 捕获值就在栈顶 h-n_cap .. h-1（indy 执行前 JVM 已压好），
    # 必须按栈顶相对位置取寄存器，不能再走 em.reg()：后者按槽号重算，
    # 算出的寄存器与栈顶实际位置不一致，<init> 会拿到未赋值的寄存器
    # （实测 App.onCreate 生成 invoke-direct {v4, v3}，v3 从未被赋值）。
    obj_reg = em.sreg(h)
    cap_regs = [em.sreg(h - n_cap + i) for i in range(n_cap)]

    args = [obj_reg] + cap_regs
    if len(args) <= 5 and all(0 <= r <= 15 for r in args):
        _emit_21c(em, D.NEW_INSTANCE, obj_reg, itype, "ref")
        em.max_outs = max(em.max_outs, len(args))
        em.emit(D.f35c(D.INVOKE_DIRECT, args, init))
        result_reg = obj_reg
    elif n_cap == 0:
        _emit_21c(em, D.NEW_INSTANCE, obj_reg, itype, "ref")
        em.max_outs = max(em.max_outs, 1)
        em.emit(D.f3rc(D.INVOKE_DIRECT_RANGE, obj_reg, 1, init))
        result_reg = obj_reg
    else:
        # 3rc 要求 receiver 在连续窗口首位，而捕获值位于栈顶下方
        # （obj_reg 在它们之上），直接 f3rc(obj_reg, n) 会从 obj_reg 往后
        # 读到未赋值寄存器（实测 AccountPool.noteWaf：
        # `invoke-direct/range {v21 .. v22}` 把捕获值读成 v22）。
        # 在栈顶之上开一段新窗口：先 new 到窗口首，再把捕获值逐个搬进去。
        tmp_first = em.sreg(h + 1)
        last = tmp_first + len(args) - 1
        if last > em.max_reg:
            em.max_reg = last
        _emit_21c(em, D.NEW_INSTANCE, tmp_first, itype, "ref")
        off = 1
        src = h - n_cap
        for cdesc, _cs in captured:
            w = _width(cdesc)
            cr = em.sreg(src)
            if w == 2:
                em.emit(_move(D.MOVE_WIDE, tmp_first + off, cr))
            elif _desc_slot_type(cdesc) == "ref":
                em.emit(_move(D.MOVE_OBJECT, tmp_first + off, cr))
            else:
                em.emit(_move(D.MOVE, tmp_first + off, cr))
            off += w
            src += w
        em.max_outs = max(em.max_outs, len(args))
        em.emit(D.f3rc(D.INVOKE_DIRECT_RANGE, tmp_first, len(args), init))
        result_reg = tmp_first

    # 有捕获时，SAM 实例必须搬回「第一个捕获槽」（h-n_cap）：indy 弹出 n_cap
    # 个捕获、压入 1 个结果，结果应落在 h-n_cap。不搬的话结果留在 vH（栈顶
    # 空位），h-n_cap 槽还留着最后一个捕获值 —— 紧接着的压栈指令写 vH 会把
    # 结果覆盖。实测 App.onCreate：Lambda$52 写 sreg(3)=v10，const-string
    # 随即写 sreg(3)=v10 覆盖之，Thread.<init> 的 Runnable 实参从 sreg(2)
    # 读到的是 aload_0 压进去的 this。
    if n_cap > 0:
        dst = em.sreg(h - n_cap)
        if dst != result_reg:
            em.emit(_move(D.MOVE_OBJECT, dst, result_reg))

    # indy 之后栈顶被压缩成 1 个对象槽。必须在这里清掉捕获槽区间的
    # stack_alias / uninit，并把对象槽类型记成 ref —— 否则 indy 之前由
    # dup 建立的别名（如 stack_alias[1]=0）会残留到后面的指令上，把
    # 不相干的实参槽也解析回同一个寄存器。
    # 实测 App.onCreate：invokedynamic(pc=30) 之后
    #   invoke-virtual {v7, v7}, Thread.setDaemon:(Z)
    # 的 receiver 与 boolean 实参落在同一个 v7，ART 报
    #   [0x2C] tried to get class from non-reference register v7
    #   (type=Precise Constant: 1)
    for k in [k for k in em.stack_alias if k >= h - n_cap]:
        em.stack_alias.pop(k, None)
    for k in [k for k in em.uninit if k >= h - n_cap]:
        em.uninit.pop(k, None)
    em.slot_types[h - n_cap] = "ref"
    for k in range(h - n_cap + 1, h + 1):
        em.slot_types.pop(k, None)


_SB = "Ljava/lang/StringBuilder;"
_STRING = "Ljava/lang/String;"


def _emit_string_concat(em, ins, ctx, h):
    """把 StringConcatFactory 调用点降级为 StringBuilder 指令序列。"""
    const_idx = struct.unpack(">H", ins.args[:2])[0]
    _, desc, (_, _, bsm_name, _), args = ctx.indy_site(const_idx)
    params, _ = _split_desc(desc)
    if bsm_name == "makeConcat" and not args:
        recipe, constants = "\x01" * len(params), []
    elif bsm_name == "makeConcatWithConstants" and args:
        values = [ctx.get(i) for i in args]
        if any(kind != "string" for kind, _ in values):
            raise Unmappable("StringConcatFactory 静态参数非字符串")
        recipe, *constants = [value for _, value in values]
    else:
        raise Unmappable("StringConcatFactory 缺少有效的拼接配方")
    if recipe.count("\x01") != len(params) or recipe.count("\x02") != len(constants):
        raise Unmappable("StringConcatFactory 参数与拼接配方不符")

    base = h - sum(_width(p) for p in params)
    sb_reg = em.scratch(0)
    tmp = em.scratch(1)
    sb_init = ctx.method_idx_for(_SB, "<init>", "()V")
    sb_to_str = ctx.method_idx_for(_SB, "toString", "()" + _STRING)
    em.max_outs = max(em.max_outs, 1)
    em.emit(D.f21c(D.NEW_INSTANCE, sb_reg, ctx.type_idx(_SB)))
    em.emit(D.f35c(D.INVOKE_DIRECT, [sb_reg], sb_init))

    def append(d, reg):
        kind = _desc_slot_type(d)
        if kind == "ref":
            d = _STRING if d == _STRING else "Ljava/lang/Object;"
        elif d in ("B", "S"):
            d = "I"
        width = _width(d)
        if not _fits4(reg + width - 1):
            move = {"ref": D.MOVE_OBJECT, "wide": D.MOVE_WIDE, "int": D.MOVE}[kind]
            em.emit(_move(move, tmp, reg))
            reg = tmp
        regs = [sb_reg, *range(reg, reg + width)]
        em.max_outs = max(em.max_outs, len(regs))
        em.emit(D.f35c(D.INVOKE_VIRTUAL, regs, ctx.method_idx_for(_SB, "append", f"({d}){_SB}")))

    def append_literal(text):
        if text:
            sidx = ctx.pool.string_index(text)
            if sidx > 0xFFFF:
                raise Unmappable("StringConcatFactory 字符串索引超出 const-string 范围")
            em.emit(D.f21c(D.CONST_STRING, tmp, sidx))
            append(_STRING, tmp)

    literal_start = 0
    slot = base
    dynamic = iter(params)
    static = iter(constants)
    for i, ch in enumerate(recipe):
        if ch not in ("\x01", "\x02"):
            continue
        append_literal(recipe[literal_start:i])
        if ch == "\x01":
            d = next(dynamic)
            append(d, em.sreg(slot))
            slot += _width(d)
        else:
            append_literal(next(static))
        literal_start = i + 1
    append_literal(recipe[literal_start:])

    for slot in range(base, h + 1):
        em.stack_alias.pop(slot, None)
        em.uninit.pop(slot, None)
        em.slot_types.pop(slot, None)
    em.slot_types[base] = "ref"
    dst = em.sreg(base)
    em.emit(D.f35c(D.INVOKE_VIRTUAL, [sb_reg], sb_to_str))
    # 结果必须离开临时区，后续指令和控制流合流点都按固定栈槽取值。
    em.emit(D.f11x(D.MOVE_RESULT_OBJECT, dst if dst <= 0xFF else sb_reg))
    if dst > 0xFF:
        em.emit(_move(D.MOVE_OBJECT, dst, sb_reg))

# ── 辅助：invoke ──

_INVOKE_OP = {
    "invokestatic": D.INVOKE_STATIC,
    "invokevirtual": D.INVOKE_VIRTUAL,
    "invokespecial": D.INVOKE_DIRECT,
    "invokeinterface": D.INVOKE_INTERFACE,
}

# 返回值取用指令：verifier 按「上一条 invoke 的方法签名」推断该寄存器类型，
# 因此必须用 move-result-* 而不是手工 move（手工搬会把接收者的旧类型带过去）。
_MOVE_RESULT_OF = {
    "ref": D.MOVE_RESULT_OBJECT,
    "wide": D.MOVE_RESULT_WIDE,
    "int": D.MOVE_RESULT,
}

# 3rc 变体：op 必须是 *_RANGE（0x74/0x75/0x76/0x77/0x78），
# 用 35c 的 op 配上 3rc 布局会被 verifier 按 35c 解析，
# 首单元低 8 位恰好是原 op、A 位为 0 → 报 invalid arg count (0)。
_RANGE_OP = {
    D.INVOKE_STATIC: D.INVOKE_STATIC_RANGE,
    D.INVOKE_VIRTUAL: D.INVOKE_VIRTUAL_RANGE,
    D.INVOKE_DIRECT: D.INVOKE_DIRECT_RANGE,
    D.INVOKE_INTERFACE: D.INVOKE_INTERFACE_RANGE,
    D.INVOKE_SUPER: D.INVOKE_SUPER_RANGE,
}


_ACC_PRIVATE = 0x0002

# 目标方法的 access_flags 只能从 ClassFile 声明层拿到，而 ctx（Bridge）只带
# 常量池与 dex 池，不带类的方法表。映射函数是由 assemble._run_pass /
# _probe_one_class / jvm2dex.ClassMapper 这类「持有 ClassFile 的调用方」调起的，
# 所以在第一次需要时沿调用栈把这些对象的方法表抓下来缓存，按 dex 池分桶。
# 只抓一次（每池），不逐条 invoke 重扫。
_METHOD_ACCESS_BY_POOL = {}


def _looks_like_classfile(o):
    return hasattr(o, "methods") and hasattr(o, "name") and hasattr(o, "cp")


def _harvest_method_access():
    """沿调用栈找出 ClassFile 对象，返回 {内部类名: {(name, desc): access}}。"""
    import sys as _sys
    table = {}
    try:
        frame = _sys._getframe(1)
    except Exception:  # noqa: BLE001
        return table
    seen = set()
    depth = 0
    while frame is not None and depth < 24:
        depth += 1
        try:
            values = list(frame.f_locals.values())
        except Exception:  # noqa: BLE001
            values = []
        for v in values:
            if _looks_like_classfile(v):
                cands = (v,)
            elif isinstance(v, (list, tuple, set, frozenset)):
                cands = [x for x in v if _looks_like_classfile(x)]
            elif isinstance(v, dict):
                cands = [x for x in v.values() if _looks_like_classfile(x)]
            else:
                cands = ()
            for c in cands:
                if id(c) in seen:
                    continue
                seen.add(id(c))
                try:
                    table[c.name] = {(m.name, m.descriptor): m.access
                                     for m in c.methods}
                except Exception:  # noqa: BLE001
                    pass
        frame = frame.f_back
    return table


def _target_method_access(ctx, owner_internal, name, desc):
    """目标方法的 access_flags；拿不到返回 None（调用方保持既有行为）。"""
    pool = getattr(ctx, "pool", None)
    if pool is None:
        return None
    rel = getattr(pool, "_relaxed_private_instance", None)
    key = id(pool)
    ent = _METHOD_ACCESS_BY_POOL.get(key)
    # 池对象换了、或 assemble 又改过放宽集合（lambda 放宽会就地改 m.access），
    # 都必须重抓，否则拿到的是过期标志。
    if ent is None or ent[0] is not pool or ent[1] is not rel:
        ent = (pool, rel, _harvest_method_access())
        _METHOD_ACCESS_BY_POOL[key] = ent
    return ent[2].get(owner_internal, {}).get((name, desc))


def _emit_invoke_s(em, ins, ctx, h, rs):
    idx = struct.unpack(">H", ins.args[:2])[0]
    if ins.name == "invokedynamic":
        _emit_lambda(em, ins, ctx, h)
        return
    mname, mdesc, owner = ctx.method_ref(idx)
    is_static = ins.name == "invokestatic"
    midx = ctx.method_idx_for(owner, mname, mdesc)
    op = _INVOKE_OP[ins.name]
    # invokespecial 调自己的父类方法时必须用 invoke-super：
    # 用 invoke-direct 时 ART 会要求目标必须是本类方法（ld 实测
    # App.onCreate 生成 invoke-direct Application->onCreate 后 VerifyError）。
    # invokespecial 三用途：构造器(<init>)→direct、本类私有→direct、
    # super 调用→super。判定前必须归一化：method_ref 返回的 owner 是
    # "Lcom/wb/api/App;"（带 L; 分号），owner_internal() 是 "com/wb/api/App"
    # （不带）——不归一化连本类都判成"非本类"，private 调用被改成
    # invoke-super，ART 报 invoke-super/virtual can't be used on private
    # method（实测 App.onCreate$lambda$0 [0x2] 装机 verifier 拒类）。
    _own = owner[1:-1] if owner.startswith("L") and owner.endswith(";") else owner
    _self = ctx.owner_internal()
    rel = getattr(ctx.pool, "_relaxed_private_instance", None)
    _relaxed = bool(rel) and (_own, mname, mdesc) in rel
    _acc = None if _relaxed else _target_method_access(ctx, _own, mname, mdesc)
    _priv = _acc is not None and bool(_acc & _ACC_PRIVATE)
    if ins.name == "invokespecial" and mname != "<init>":
        # 先判放宽集合：nestmate 的私有方法也可能从**另一个类**调用，
        # 不能一律当 invoke-super（super 只对父类成立）。
        if _relaxed:
            op = D.INVOKE_VIRTUAL
        elif _own != _self:
            op = D.INVOKE_SUPER
        else:
            op = D.INVOKE_DIRECT
    elif ins.name == "invokevirtual" and _priv and _own == _self:
        # JDK 11+ 的 nestmate 语义下，javac 对**本类 private 实例方法**发的是
        # invokevirtual（JVM 允许），而 DEX 的 invoke-virtual 不能指向 private
        # 方法（ART 报 invoke-super/virtual can't be used on private method，
        # 实测 androidx.lifecycle.LiveData.dispatchingValue → considerNotify）。
        # 只在本类 + 声明层确认 private 时改成 invoke-direct；拿不到标志时
        # 保持原样，避免把 public 方法错发成 invoke-direct。
        op = D.INVOKE_DIRECT
    params, return_desc = _split_desc(mdesc)
    n_slots = sum(_width(p) for p in params)
    n_args = n_slots + (0 if is_static else 1)
    if n_args > em.max_outs:
        em.max_outs = n_args
    start = h - n_slots - (0 if is_static else 1)
    # 实参在栈上：走栈区映射（独立于局部/参数区）。
    # 旧实现按「局部槽」口径算，把 stack 上的实参映射到参数区/局部区上，
    # 结果 invoke-direct 的 receiver 指向另一个未初始化对象 —— ART 报
    # `'this' argument ... not instance of`（实测 App.installStrictMode）。
    def _slot_reg(slot):
        return em.sreg(slot)

    regs = []
    s = start
    if not is_static:
        regs.append(_slot_reg(s))
        s += 1
    for prm in params:
        w = _width(prm)
        # 宽值（J/D）占两个连续寄存器，寄存器列表必须逐个列出：DEX 的
        # 35c/3rc 是按寄存器编号点名，不是按参数个数。只列低位会让 ART
        # 把下一个参数的起点算错，报
        # `long or double parameter at index N is not a pair: 8 + 10`。
        # 注意：dex2oat --compiler-filter=verify 不报这个，只有设备上的
        # 运行时 verifier 会拒类，必须在真机验。
        for k in range(w):
            regs.append(_slot_reg(s + k))
        s += w
    # 35c 的 A 字段是「参数个数」，编码为 0 时 verifier 直接判
    # `invalid arg count (0) in non-range invoke` 并拒整类（实测
    # Calendar.getInstance() 这种零参静态调用）。零参必须走 3rc：
    # 它的 AA 允许 0，而且不需要寄存器列表。
    if n_args == 0:
        em.emit(D.f3rc(_RANGE_OP[op], 0, 0, midx))
    elif len(regs) <= 5 and all(x <= 15 for x in regs):
        em.emit(D.f35c(op, regs, midx))
    else:
        first = _slot_reg(start)
        # 窗口末端必须按「槽位宽度」算，不能用 max(regs)：
        # regs 里宽值只存了低位寄存器号，末参数是 long/double 时 max 比真实末端小 1，
        # need 因此少 1、恰好等于 n_args，被误判成「连续」而发出 f3rc → ART 读到
        # 一个从未写过的槽（实测 App.reportLastCrash #257 的 v19 报读未赋值）。
        last_slot = start + n_args - 1
        last = _slot_reg(last_slot)
        need = last - first + 1
        if first >= 0 and need == n_args:
            # 寄存器已经连续且从 first 起：直接用 range 变体
            em.emit(D.f3rc(_RANGE_OP[op], first, n_args, midx))
        else:
            # 实参寄存器不连续（宽类型跳号）或编号超过 4bit：先整体搬到
            # 一段全新连续的临时区，再发 3rc。ART 对 35c 的 4bit 寄存器位和
            # 3rc 的连续窗口都是硬要求，不搬就是 VerifyError。
            tmp_first = em.sreg(h + 1)
            off = 0
            for k, prm in enumerate(params if not is_static else params):
                pass
            s = start
            src = []
            if not is_static:
                src.append((_slot_reg(s), False, "ref"))
                s += 1
            for prm in params:
                src.append((_slot_reg(s), _width(prm) == 2, _desc_slot_type(prm)))
                s += _width(prm)
            for sr, wide, kind in src:
                dst = tmp_first + off
                # 临时区是连续分配的，末端寄存器必须计进 max_reg：
                # 否则 registers_size 按 tmp_first 算，实际却用到
                # tmp_first+n_args-1，ART 直接报读越界。实测
                # AccountState$$serializer.deserialize 窗口 v85..v122
                # 而 registers_size 只有 118。
                if dst + (1 if wide else 0) > em.max_reg:
                    em.max_reg = dst + (1 if wide else 0)
                if wide:
                    # f22x 的目的寄存器只有 8 位；窗口超 v255 时换 32x 全宽
                    # 变体（16/16），小方法仍走原 f22x，产物不变。
                    if dst <= 0xFF:
                        em.emit(D.f22x(D.MOVE_WIDE_FROM16, dst, sr))
                    else:
                        em.emit(D.f32x(D.MOVE_WIDE_16, dst, sr))
                    off += 2
                else:
                    # 按**方法签名的参数类型**选变体：引用 move-object，
                    # int/boolean 用 move。不能看栈槽类型：跨分支后
                    # slot_types 已被清空，String 参数会被当 int 搬
                    # （ART `copy1 v64<-v26 type=String`，实测 listViews）。
                    if dst <= 0xFF:
                        _mv = (D.MOVE_OBJECT_FROM16 if kind == "ref" else D.MOVE_FROM16)
                        em.emit(D.f22x(_mv, dst, sr))
                    else:
                        _mv = (D.MOVE_OBJECT_16 if kind == "ref" else D.MOVE_16)
                        em.emit(D.f32x(_mv, dst, sr))
                    off += 1
            em.emit(D.f3rc(_RANGE_OP[op], tmp_first, n_args, midx))

    # <init> 调用后对象变为已初始化：verifier 不再接受对它的 new-instance 标记。
    # 必须按对象身份（发射下标）清理对应槽，不能只按槽号 pop —— 同一槽号上可能
    # 已经是另一个对象（槽号复用）。
    # ⚠️ 这段必须放在 ret_type=="void" 的提前 return **之前**：<init> 一律
    # 返回 void，清理块放在后面就永远执行不到。实测 App.onCreate：
    # dup 建立的 stack_alias={1:0} 残留到 setDaemon，boolean 实参槽解析回
    # receiver 寄存器 → invoke-virtual {v7, v7} → ART 报
    # [0x2C] tried to get class from non-reference register v7。
    if ins.name == "invokespecial" and mname == "<init>":
        at = em.uninit.get(start)
        if at is not None:
            for k in [k for k, v in em.uninit.items() if v == at]:
                em.uninit.pop(k, None)
        # 对象已初始化：dup 建的栈槽别名必须解除，否则后续往该槽写新值
        # 会写进 receiver 的寄存器，覆盖刚构造好的对象。
        for k in [k for k, v in em.stack_alias.items() if v == start]:
            em.stack_alias.pop(k, None)
        em.stack_alias.pop(start, None)

    ret_type = _desc_slot_type(return_desc)
    if ret_type == "void":
        return

    # JVM 调用把返回值压到实参起始槽；DEX move-result 的目的寄存器
    # 独立于 invoke 实参，但只有 8 位，越界时先接到 scratch 再搬回。
    ret_slot = start
    slot_reg = em.sreg(ret_slot)
    dst_reg = slot_reg if slot_reg <= 0xFF else em.scratch(0)
    em.emit(D.f11x(_MOVE_RESULT_OF[ret_type], dst_reg))

    if slot_reg != dst_reg:
        if ret_type == "wide":
            # 宽值是一对寄存器，一条 move-wide（低位→低位）就搬完。
            # 旧代码拆两条、第二条从 dst_reg+1（高半）起读——move-wide
            # 读的窗口是 v<dst_reg+1>, v<dst_reg+2>，跨进相邻值的槽，
            # ART 实测 [0x69] copy2 v22<-v19 type=Long (High Half)。
            em.emit(_move(D.MOVE_WIDE, slot_reg, dst_reg))
        elif ret_type == "ref":
            em.emit(_move(D.MOVE_OBJECT, slot_reg, dst_reg))
        else:
            em.emit(_move(D.MOVE, slot_reg, dst_reg))
    em.slot_types[ret_slot] = ret_type
    if ret_type == "ref":
        em.arr_desc[em.sreg(ret_slot)] = return_desc
    # 同一栈深度上的槽号可能被 astore 以 h-_width_of_kind(kind) 读取，
    # 而返回值只写了 ret_slot=h-1。两者不一致时 astore 会读到旧类型，
    # 于是 constantTimeEquals() 返回的 int 被当成引用搬运：
    #   move-object v3, v8  → verifier: copy1 v3<-v8 type=Boolean
    # 实测 Router.auth 启动即被拒。这里把结果类型同步到该深度所有候选槽。
    # 改为精确登记：只写 ret_slot（= h-1，产出值的最低位栈槽），
    # 消费者统一走 stack_type_at(h, width) 归一化，不再撒网猜槽号。
    # 旧代码把类型撒到 start / start+1 / h-2 上，会把「实参占用的槽」
    # 和「相邻深度」的类型一起改脏，正是 astore 选错 move 变体的另一半原因。
    if ret_slot >= 0:
        em.slot_types[ret_slot] = ret_type
    if ret_type == "ref":
        em.arr_desc[em.sreg(ret_slot)] = return_desc

    # <init> 调用后对象变为已初始化：verifier 不再接受对它的 new-instance 标记。
    # 必须按对象身份（发射下标）清理对应槽，不能只按槽号 pop —— 同一槽号上可能
    # 已经是另一个对象（槽号复用）。
    if ins.name == "invokespecial" and mname == "<init>":
        at = em.uninit.get(start)
        if at is not None:
            for k in [k for k, v in em.uninit.items() if v == at]:
                em.uninit.pop(k, None)
        # 对象已初始化：dup 建的栈槽别名必须解除，否则后续往该槽写新值
        # 会写进 receiver 的寄存器，覆盖刚构造好的对象。
        for k in [k for k, v in em.stack_alias.items() if v == start]:
            em.stack_alias.pop(k, None)
        em.stack_alias.pop(start, None)


# ── 辅助：if 分支 ──

_IF_OP = {
    "ifeq": D.IF_EQZ, "ifne": D.IF_NEZ, "iflt": D.IF_LTZ,
    "ifge": D.IF_GEZ, "ifgt": D.IF_GTZ, "ifle": D.IF_LEZ,
    "ifnull": D.IF_EQZ, "ifnonnull": D.IF_NEZ,
    "if_icmpeq": D.IF_EQ, "if_icmpne": D.IF_NE,
    "if_icmplt": D.IF_LT, "if_icmpge": D.IF_GE,
    "if_icmpgt": D.IF_GT, "if_icmple": D.IF_LE,
    "if_acmpeq": D.IF_EQ, "if_acmpne": D.IF_NE,
}

_IF_INVERSE = {
    D.IF_EQ: D.IF_NE, D.IF_NE: D.IF_EQ, D.IF_LT: D.IF_GE, D.IF_GE: D.IF_LT,
    D.IF_GT: D.IF_LE, D.IF_LE: D.IF_GT,
    D.IF_EQZ: D.IF_NEZ, D.IF_NEZ: D.IF_EQZ, D.IF_LTZ: D.IF_GEZ,
    D.IF_GEZ: D.IF_LTZ, D.IF_GTZ: D.IF_LEZ, D.IF_LEZ: D.IF_GTZ,
}


def _narrow_branch_regs(em, regs, is_ref, limit):
    """把超过 limit 的寄存器搬到低区暂存，返回可直接编码的操作数。

    22t（if-xx 双操作数）的 A/B 各只有 4 位（v0..v15），21t（if-xxz
    单操作数）是 8 位（v0..v255）。超界会被静默截断，分支读到另一个
    （往往从未赋值的）寄存器 —— 实测 SseSplit.scan / ToolDigest.uiTree
    到 if 时操作数变成 Undefined / String。

    暂存寄存器从 scratch 区取，并避开本次已经用作操作数的寄存器：
    否则 (v0, v20) 这类组合会把中转目标写到 v0、覆盖仍在用的第一项。
    """
    if all(0 <= r <= limit for r in regs):
        return tuple(regs)
    taken = set(regs)
    spare = []
    k = 0
    while len(spare) < len(regs) and k < 4:
        r = em.scratch(k)
        if r not in taken:
            spare.append(r)
        k += 1
    if len(spare) < len(regs):
        raise Unmappable("if 操作数中转寄存器不足")
    move = D.MOVE_OBJECT if is_ref else D.MOVE
    out = []
    for r in regs:
        if 0 <= r <= limit:
            out.append(r)
            continue
        dst = spare.pop(0)
        em.emit(_move(move, dst, r))
        out.append(dst)
    return tuple(out)


def _branch_is_ref(name):
    """该分支比较的是引用（需 move-object 中转）而不是整数。"""
    return name.startswith("if_acmp") or name in ("ifnull", "ifnonnull")


def _emit_if(em, ins, h, base, insns, by_pc, i, rs):
    op = _IF_OP[ins.name]
    two = ins.name.startswith("if_") and "cmp" in ins.name
    if two:
        a_reg, b_reg = _narrow_branch_regs(
            em, (rs(h - 2), rs(h - 1)), _branch_is_ref(ins.name), 0xF)
        em.emit_branch(b"\x00\x00\x00\x00", ins.pc,
                       ("if2", op, a_reg, b_reg, ins.target))
    else:
        (a_reg,) = _narrow_branch_regs(em, (rs(h - 1),), _branch_is_ref(ins.name), 0xFF)
        em.emit_branch(b"\x00\x00\x00\x00", ins.pc,
                       ("if1", op, a_reg, ins.target))


# ── 辅助：栈操作 ──

def _emit_stack_op_s(em, ins, h, rs):
    n = ins.name
    if n in ("pop", "pop2"):
        # 被吞掉，但仍要能被别的分支当作跳转目标，别名到下一条指令
        em.aliases[ins.pc] = len(em.out)
        return
    if n == "dup":
        if h - 1 in em.uninit:
            # 未初始化对象（new 产物）：两槽指向同一寄存器，不发任何指令。
            em.stack_alias[h] = h - 1
            em.uninit[h] = em.uninit[h - 1]
            em.slot_types[h] = em.slot_type(h - 1)
            return
        em.emit(_dup_move(em, h, h - 1, rs))
        return
    if n in ("dup_x2", "dup2_x1", "dup2_x2"):
        copied, below = {"dup_x2": (1, 2), "dup2_x1": (2, 1), "dup2_x2": (2, 2)}[n]
        start = h - copied - below
        values = []
        slot = start
        while slot < h:
            typ = em.slot_types.get(slot)
            width = 2 if typ == "wide" else 1
            if slot < h - copied < slot + width:
                raise Unmappable(f"{n} splits a category-2 value")
            op = D.MOVE_WIDE if width == 2 else (D.MOVE if typ == "int" else D.MOVE_OBJECT)
            register = rs(slot)
            temporary = em.scratch(slot - start)
            em.emit(_move(op, temporary, register))
            values.append((slot, width, typ, op, temporary,
                           em.arr_desc.get(register), em.uninit.get(slot)))
            slot += width
        top = [value for value in values if value[0] >= h - copied]
        bottom = [value for value in values if value[0] < h - copied]
        for slot in range(start, h + copied):
            em.slot_types.pop(slot, None)
            em.stack_alias.pop(slot, None)
            em.uninit.pop(slot, None)
        destination = start
        for _, width, typ, op, temporary, descriptor, uninitialized in top + bottom + top:
            register = rs(destination)
            em.emit(_move(op, register, temporary))
            if typ is not None:
                em.slot_types[destination] = typ
            if descriptor is not None:
                em.arr_desc[register] = descriptor
            else:
                em.arr_desc.pop(register, None)
            if uninitialized is not None:
                em.uninit[destination] = uninitialized
            destination += width
        return
    if n == "dup2":
        # dup2：复制栈顶两个槽（可以是一对 cat1，也可以是一个 cat2）。
        # 未初始化对象只在 new+dup 场景出现，dup2 不用于未初始化值。
        t = em.known_type_at(h, 2)
        if t == "wide":
            em.emit(_move(D.MOVE_WIDE, rs(h), rs(h - 2)))
            em.slot_types[h] = "wide"
        else:
            for src, dst in ((h - 2, h), (h - 1, h + 1)):
                st = em.slot_types.get(src)
                op = D.MOVE if st == "int" else D.MOVE_OBJECT
                em.emit(_move(op, rs(dst), rs(src)))
                if st is not None:
                    em.slot_types[dst] = st
        return
    if n == "swap":
        # 交换栈顶两值：a@h-2 ↔ b@h-1，用 scratch 中转，全部走显式寄存器。
        # 旧代码借「栈顶之上的槽 h」当临时（tmp=rs(h)），后继压栈指令往
        # 槽 h-1/h 写值时与中转值撞车（App.onCreate 的 {v7,v7}）；
        # 改 scratch(0) 后第三步又读槽 h——从没人写过，ART 报
        # copy1 v9<-v10 type=Undefined（实测 Router.constantTimeEquals [0xE]）。
        a_r, b_r, t = rs(h - 2), rs(h - 1), em.scratch(0)
        op_a = (D.MOVE_OBJECT if (em.slot_type(h - 2) == "ref" or h - 2 not in em.slot_types)
                else D.MOVE)
        op_b = (D.MOVE_OBJECT if (em.slot_type(h - 1) == "ref" or h - 1 not in em.slot_types)
                else D.MOVE)
        em.emit(_move(op_a, t, a_r))     # t ← a
        em.emit(_move(op_b, a_r, b_r))   # a ← b
        em.emit(_move(op_a, b_r, t))     # b ← t（t 里是 a 的值，按 a 的变体）
        ta = em.slot_types.get(h - 2)
        tb = em.slot_types.get(h - 1)
        if ta is not None:
            em.slot_types[h - 1] = ta
        if tb is not None:
            em.slot_types[h - 2] = tb
        return
    if n == "dup_x1":
        # 栈 [a@h-2, b@h-1] → [b@h-2, a@h-1, b@h]，深 h+1。
        # 旧代码同样借槽 h / 读空槽，与 swap 同根因。
        a_r, b_r, t = rs(h - 2), rs(h - 1), em.scratch(0)
        op_a = (D.MOVE_OBJECT if (em.slot_type(h - 2) == "ref" or h - 2 not in em.slot_types)
                else D.MOVE)
        op_b = (D.MOVE_OBJECT if (em.slot_type(h - 1) == "ref" or h - 1 not in em.slot_types)
                else D.MOVE)
        em.emit(_move(op_b, t, b_r))       # t ← b
        em.emit(_move(op_b, rs(h), b_r))   # 槽h ← b（新栈顶）
        em.emit(_move(op_a, b_r, a_r))     # 槽h-1 ← a
        em.emit(_move(op_b, a_r, t))       # 槽h-2 ← t（b 的值）
        # 三个槽的值都换了位置，类型必须一起搬：否则 h-2（原来是引用）
        # 被后续 ireturn 当 ref 发 return-object（实测 NestedSmoke.inc）。
        ta = em.slot_types.get(h - 2)
        tb = em.slot_types.get(h - 1)
        if tb is not None:
            em.slot_types[h] = tb
            em.slot_types[h - 2] = tb
        if ta is not None:
            em.slot_types[h - 1] = ta
        return
    raise NotImplementedError(f"栈操作未实现: {n}")


def _dup_move(em, dst_slot, src_slot, rs, dst_reg=None):
    """栈操作里的寄存器搬移：按源槽的已知类型选 move 变体。

    对象引用必须走 move-object —— 用普通 move 搬到的新寄存器在 verifier 眼里
    没有引用类型，后续 iget/invoke 会报 type=Undefined。（实测 Router.<clinit>）

    未记录类型的槽不能用普通 move 兜底：dup 的来源可能是 invoke 返回值或字段，
    类型追踪并没有覆盖每一条路径，一旦实际是引用就会报
    `copy1 v5<-v6 type=Undefined cat=3` 并拒整类（实测 com.wb.api.App）。
    对未记录类型一律用 move-object：它对引用正确，对 int 也合法
    （36 号指令 mover-object 只是不校验，int 值照样能搬）。
    """
    typ = em.slot_type(src_slot)
    if typ == "wide":
        op = D.MOVE_WIDE
    elif typ == "ref" or src_slot not in em.slot_types:
        op = D.MOVE_OBJECT
    else:
        op = D.MOVE
    if src_slot in em.slot_types:
        em.slot_types[dst_slot] = em.slot_types[src_slot]
    # dup 出来的槽指向同一个 new-instance：verifier 靠「同一寄存器」认初始化，
    # 复制来的寄存器必须继承这个未初始化标记，否则 <init> 前就被判 Undefined。
    if src_slot in em.uninit:
        em.uninit[dst_slot] = em.uninit[src_slot]
    _dst = dst_reg if dst_reg is not None else rs(dst_slot)
    _d = em.arr_desc.get(rs(src_slot))
    if _d:
        em.arr_desc[_dst] = _d
    else:
        em.arr_desc.pop(_dst, None)
    return _move(op, _dst, rs(src_slot))


def _emit_multianewarray(em, first, dims, descriptor):
    rank = len(descriptor) - len(descriptor.lstrip("["))
    if not 1 <= dims <= rank:
        raise Unmappable(f"multianewarray 维数非法: {descriptor}, {dims}")
    ctx = em.ctx
    component, sizes, value, index = [em.scratch(i) for i in range(4)]
    em.const_int(value, dims)
    em.emit(D.f22c(D.NEW_ARRAY, value, sizes, ctx.type_idx("[I")))
    for offset in range(dims):
        em.emit(_move(D.MOVE, value, em.sreg(first + offset)))
        em.const_int(index, offset)
        em.emit(D.f23x(D.APUT, value, sizes, index))
    element = descriptor[dims:]
    if len(element) == 1:
        wrapper = {"Z": "Boolean", "B": "Byte", "C": "Character", "S": "Short",
                   "I": "Integer", "J": "Long", "F": "Float", "D": "Double"}[element]
        field = ctx.field_idx_for(f"Ljava/lang/{wrapper};", "TYPE", "Ljava/lang/Class;")
        em.emit(D.f21c(D.SGET_OBJECT, component, field))
    else:
        em.emit(D.f21c(D.CONST_CLASS, component, ctx.type_idx(element)))
    method = ctx.method_idx_for("Ljava/lang/reflect/Array;", "newInstance",
                                "(Ljava/lang/Class;[I)Ljava/lang/Object;")
    em.max_outs = max(em.max_outs, 2)
    em.emit(D.f35c(D.INVOKE_STATIC, [component, sizes], method))
    em.emit(D.f11x(D.MOVE_RESULT_OBJECT, component))
    em.emit(D.f21c(D.CHECK_CAST, component, ctx.type_idx(descriptor)))
    for slot in range(first, first + dims):
        em.slot_types.pop(slot, None)
        em.stack_alias.pop(slot, None)
        em.uninit.pop(slot, None)
        em.arr_desc.pop(em.sreg(slot), None)
    em.slot_types[first] = "ref"
    destination = em.sreg(first)
    em.arr_desc[destination] = descriptor
    em.emit(_move(D.MOVE_OBJECT, destination, component))


# ── 数据表 ──

_STACK_OPS = {"pop", "pop2", "dup", "dup_x1", "dup_x2", "dup2",
              "dup2_x1", "dup2_x2", "swap"}

_ARRAY_LOAD = {
    "iaload": (D.AGET, 1), "laload": (D.AGET_WIDE, 2),
    "faload": (D.AGET, 1), "daload": (D.AGET_WIDE, 2),
    "aaload": (D.AGET_OBJECT, 1), "baload": (D.AGET_BYTE, 1),
    "caload": (D.AGET_CHAR, 1), "saload": (D.AGET_SHORT, 1),
}

_ARRAY_STORE = {
    "iastore": (D.APUT, 1), "lastore": (D.APUT_WIDE, 2),
    "fastore": (D.APUT, 1), "dastore": (D.APUT_WIDE, 2),
    "aastore": (D.APUT_OBJECT, 1), "bastore": (D.APUT_BYTE, 1),
    "castore": (D.APUT_CHAR, 1), "sastore": (D.APUT_SHORT, 1),
}

_BINOP = {
    "iadd": (D.ADD_INT, 1), "isub": (D.SUB_INT, 1), "imul": (D.MUL_INT, 1),
    "idiv": (D.DIV_INT, 1), "irem": (D.REM_INT, 1),
    "iand": (D.AND_INT, 1), "ior": (D.OR_INT, 1), "ixor": (D.XOR_INT, 1),
    "ishl": (D.SHL_INT, 1), "ishr": (D.SHR_INT, 1), "iushr": (D.USHR_INT, 1),
    "ladd": (D.ADD_LONG, 2), "lsub": (D.SUB_LONG, 2), "lmul": (D.MUL_LONG, 2),
    "ldiv": (D.DIV_LONG, 2), "lrem": (D.REM_LONG, 2),
    "land": (D.AND_LONG, 2), "lor": (D.OR_LONG, 2), "lxor": (D.XOR_LONG, 2),
    "lshl": (D.SHL_LONG, 2), "lshr": (D.SHR_LONG, 2), "lushr": (D.USHR_LONG, 2),
    "fadd": (D.ADD_FLOAT, 1), "fsub": (D.SUB_FLOAT, 1), "fmul": (D.MUL_FLOAT, 1),
    "fdiv": (D.DIV_FLOAT, 1), "frem": (D.REM_FLOAT, 1),
    "dadd": (D.ADD_DOUBLE, 2), "dsub": (D.SUB_DOUBLE, 2), "dmul": (D.MUL_DOUBLE, 2),
    "ddiv": (D.DIV_DOUBLE, 2), "drem": (D.REM_DOUBLE, 2),
}

_UNOP = {
    "ineg": D.NEG_INT, "lneg": D.NEG_LONG, "fneg": D.NEG_FLOAT, "dneg": D.NEG_DOUBLE,
}

_CVT = {
    "i2l": (D.INT_TO_LONG, 1, 2), "i2f": (D.INT_TO_FLOAT, 1, 1),
    "i2d": (D.INT_TO_DOUBLE, 1, 2), "l2i": (D.LONG_TO_INT, 2, 1),
    "l2f": (D.LONG_TO_FLOAT, 2, 1), "l2d": (D.LONG_TO_DOUBLE, 2, 2),
    "f2i": (D.FLOAT_TO_INT, 1, 1), "f2l": (D.FLOAT_TO_LONG, 1, 2),
    "f2d": (D.FLOAT_TO_DOUBLE, 1, 2), "d2i": (D.DOUBLE_TO_INT, 2, 1),
    "d2l": (D.DOUBLE_TO_LONG, 2, 2), "d2f": (D.DOUBLE_TO_FLOAT, 2, 1),
    "i2b": (D.INT_TO_BYTE, 1, 1), "i2c": (D.INT_TO_CHAR, 1, 1),
    "i2s": (D.INT_TO_SHORT, 1, 1),
}

_NEWARRAY_TYPE = {
    4: "Z", 5: "C", 6: "F", 7: "D", 8: "B", 9: "S", 10: "I", 11: "J",
}


def _to_desc(internal):
    if internal.startswith("["):
        return internal
    return "L" + internal + ";"
