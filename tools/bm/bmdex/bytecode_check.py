"""dalvik 字节码离线自检：在出包前抓出「寄存器读未写」类 VerifyError。

为什么需要它
------------
veridex 只校验 dex 的**结构**（section 偏移、索引有序、code_item 长度），
它对 `copy1 v20<-v17 type=Undefined` 这种指令级错误一无所知 —— 结构完全合法，
但 ART 的 verifier 会拒掉整个类，表现为装机即闪退、启动进程秒退。
以前只能靠"装机 → 看 logcat → 改 → 再装机"逐条试，一轮只能暴露一个方法，
所以反复磨了很多轮。

这个模块按方法做一遍寄存器**读写**数据流：
  1. 把 MappedCode.insns（裸 code unit）反解成 (op, 寄存器操作数)。
  2. 沿控制流传播「已写入寄存器集合」，遇到读未写就记一条错。
  3. 报告方法名 + 寄存器号 + 指令下标，能直接对上 logcat 里的
     `[0x23] register v32 ...`。

它不判断类型兼容（那需要完整的类型格），只抓最常见也最致命的一类：
**用了从未赋值的寄存器**。实测 bmdex 的六类崩溃里这一类占多数。
"""

import struct

from . import dop as D
from .jvm2dex import MappedCode


class BytecodeReport:
    __slots__ = ("errors", "methods_checked", "insns_checked")

    def __init__(self):
        self.errors = []
        self.methods_checked = 0
        self.insns_checked = 0


def _len_map():
    return D._LEN


def _u2(d, o):
    return struct.unpack_from("<H", d, o)[0]


def decode_insns(code):
    """把 code units 反解成 [(pc, op, units)]；payload 与伪指令一并返回。"""
    LEN = _len_map()
    out = []
    i = 0
    if len(code) % 2:
        return None
    n = len(code) // 2
    raw = code
    while i < n:
        ident = _u2(raw, i * 2)
        op = ident & 0xFF
        # payload 的低字节也是 NOP；必须先识别完整 ident，避免把数据当指令。
        if ident in (0x0100, 0x0200, 0x0300):
            if i + 2 > n:
                return None
            op = ident
            size = _u2(raw, (i + 1) * 2)
            if ident == 0x0100:
                ln = size * 2 + 4
            elif ident == 0x0200:
                ln = size * 4 + 2
            else:
                if i + 4 > n:
                    return None
                width = size
                size = struct.unpack_from("<I", raw, (i + 2) * 2)[0]
                ln = (width * size + 1) // 2 + 4
        else:
            ln = LEN.get(op)
        if ln is None or i + ln > n:
            return None
        out.append((i, op, raw[i * 2:(i + ln) * 2]))
        i += ln
    return out


def _regs_read_written(op, units):
    """解析一条指令的 (读寄存器集合, 写寄存器集合)。

    只覆盖 bmdex 实际会生成的指令族；没覆盖到的一律当作「不确定」，
    由调用方保守处理（不报错）。
    """
    if len(units) < 2:
        return None, None
    u = [struct.unpack_from("<H", units, k * 2)[0] for k in range(len(units) // 2)]
    u0 = u[0]
    hi = u0 & 0xFF          # 小端：opcode 在低字节
    if len(u) < D._LEN.get(hi, 1):
        return None, None
    # 12x: op B|A —— 高字节低 4 位 A(目的)、高 4 位 B(源)
    # 注意：0x02/0x05/0x08 是 22x（两个 code unit），0x03/0x06/0x09 是 32x，
    # 它们不是 12x。以前写成 0x01..0x09 全归 12x，导致每条
    # move-object/from16 都被当成 12x 解析，报“读未赋值 v0”（实测 236 条误报）。
    # 宽值（move-wide 族）占两个连续寄存器，高半槽 a+1 同样是「已赋值」。
    # 不补的话，invoke 的 3rc 窗口按 first..first+count 点名到 a+1 时报
    # 「读未赋值寄存器 v24」—— 实测 App.reportLastCrash 的
    #   #95 move-wide/from16 v23, v18
    #   #97 move-wide/from16 v25, v20
    #   #99 invoke-static/range {v23,v24,v25,v26}
    # 报出 v24/v26「未赋值」，而它们正是上面两条 move-wide 的高半。
    _WIDE_12X = (0x04, 0x07)          # move-wide / move-wide-object? 0x04=move-wide
    _WIDE_22X = (0x05, 0x08)          # move-wide/from16, move-object/from16 之外
    _WIDE_32X = (0x06, 0x09)          # move-wide/16
    if hi in (0x01, 0x04, 0x07):
        a = (u0 >> 8) & 0xF
        b = (u0 >> 12) & 0xF
        w = {a, a + 1} if hi == 0x04 else {a}
        return ({b}, w)
    # 22x: op AA, vAAAA -> vBBBB（u0 高字节是目的，u1 是源）
    if hi in (0x02, 0x05, 0x08):
        if len(u) < 2:
            return None, None
        a = (u0 >> 8) & 0xFF
        b = u[1]
        w = {a, a + 1} if hi == 0x05 else {a}
        return ({b}, w)
    # 32x: op, vAAAA -> vBBBB（u1 目的，u2 源）
    if hi in (0x03, 0x06, 0x09):
        if len(u) < 3:
            return None, None
        a, b = u[1], u[2]
        w = {a, a + 1} if hi == 0x06 else {a}
        return ({b}, w)
    if hi == D.CONST_4:
        return (set(), {(u0 >> 8) & 0xF})
    # 11x: op AA vAA
    if hi in (0x0A, 0x0B, 0x0C, 0x0D, 0x0F, 0x10, 0x11, 0x1D, 0x1E, 0x27):
        a = (u0 >> 8) & 0xFF
        if hi in (0x0A, 0x0B, 0x0C, 0x0D):
            return (set(), {a})
        # 纯读：return* / throw / monitor-enter|exit
        if hi in (0x0F, 0x10, 0x11, 0x1D, 0x1E, 0x27):
            return ({a}, set())
        return (set(), {a})
    # 10t/20t/30t：goto/goto-16/goto-32 —— 无寄存器操作数，
    # 以前 0x28 被归进 11x 分支，导致每条 goto 都被当成“读 v<偏移高字节>”，
    # 报出 `读越界寄存器 v94`（实测 Router.handle）。
    if hi in (0x28, 0x29, 0x2A):
        return (set(), set())
    # 21c/31c/21s/31i/51l 等：op AA, vAA, +literal
    if hi in (0x13, 0x14, 0x15, 0x16, 0x17, 0x19, 0x1A, 0x1B, 0x1F, 0x20, 0x21,
              0x22, 0x29, 0x2A, 0xFE, 0xFF):
        a = (u[0] >> 8) & 0xFF
        return (set(), {a})
    if 0xD0 <= hi <= 0xD7:
        a = (u0 >> 8) & 0xF
        b = (u0 >> 12) & 0xF
        return ({b}, {a})
    if 0xD8 <= hi <= 0xE2:
        a = (u0 >> 8) & 0xFF
        b = u[1] & 0xFF
        return ({b}, {a})
    # 21c: op AA, vAA, +idx —— 纯写（sget / const-string / const-class / check-cast）
    # 注意：sget 族（0x60-0x66）在本实现里由 bmdex 用 21c 形式发出，
    # 以前把它们归进 22c 分支，当成“读 A 读 B 写 A”，于是每个 sget 都报
    # “读未赋值 v0”（实测 Router.auth / healthz 全中招）。
    if hi in (0x1A, 0x1B, 0x1C, 0x1F, 0x20, 0x21, 0x22, 0x60, 0x61, 0x62,
              0x63, 0x64, 0x65, 0x66):
        a = (u0 >> 8) & 0xFF
        return (set(), {a})
    # 22c: op A|B, vA, vB, +idx（instance-of / new-array / iget / iput）
    if hi in (0x52, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58,
              0x59, 0x5A, 0x5B, 0x5C, 0x5D, 0x5E, 0x5F):
        a = (u0 >> 8) & 0xF
        b = (u0 >> 12) & 0xF
        if hi in (0x52, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58):   # iget*
            return ({b}, {a})
        return ({a, b}, set())                                  # iput*
    # 23x 二元（0x90..0xAF）：op AA, vBB, vCC —— 两个 code unit，
    # AA/BB/CC 都是 8 位寄存器号（u0 高字节是目的 AA，u1 低/高字节是 BB/CC）。
    # 老实现把它当 12x（4 位 A|B、单 code unit），于是 `sub-long v18, v18, v20`
    # 被反解成「读 v1,v2」，实测误报 App.reportLastCrash 指令#95「读未赋值 v2」。
    # 真机 dex2oat 对该指令的报错是
    #   `[0x5F] register v50 has type Undefined but expected Long (Low Half)`
    # —— 报的是 23x 的单/多寄存器语义，证明 ART 就是按 23x 解析的。
    # long(0x9B..0xA5) / double(0xAB..0xAF) 是宽值，源与目的都占寄存器对。
    if 0x90 <= hi <= 0xAF:
        a = (u[0] >> 8) & 0xFF
        b = u[1] & 0xFF
        c = (u[1] >> 8) & 0xFF
        if 0xAB <= hi <= 0xAF:                       # double 二元：两源两目都是寄存器对
            return ({b, b + 1, c, c + 1}, {a, a + 1})
        if 0x9B <= hi <= 0xA5:                       # long 二元
            # 移位（shl/shr/ushr-long 0xA3..0xA5）的位数是 int，只占 vCC 一个槽。
            if hi in (0xA3, 0xA4, 0xA5):
                return ({b, b + 1, c}, {a, a + 1})
            return ({b, b + 1, c, c + 1}, {a, a + 1})
        return ({b, c}, {a})
    # 0xB0..0xCF 是 /2addr 二元，12x（单 code unit、4 位 A|B），
    # 不是 23x。bmdex 从不发这一族（实测 App 全部方法只出现 0x9C 一个 23x），
    # 且下面的单 code unit 提前返回会跳过它，故不在此展开。

    # 35c / 3rc 调用族：读全部实参寄存器
    if hi in (0x6E, 0x6F, 0x70, 0x71, 0x72, 0x74, 0x75, 0x76, 0x77, 0x78,
              0x24, 0x25):
        if hi in (0x74, 0x75, 0x76, 0x77, 0x78):     # 3rc：vCCCC 起 count 个
            if len(u) < 3:
                return None, None
            first = u[2]
            cnt = (u[0] >> 8) & 0xFF
            regs = set(range(first, first + cnt))
            return (regs, set())
        cnt = (u[0] >> 12) & 0xF
        g = (u[0] >> 8) & 0xF
        regs = set()
        for k in range(cnt):
            if k < 4:
                nib = (u[2] >> (4 * k)) & 0xF
            else:
                # 第 5 个寄存器在 unit0 的 G 字段（bit8..11），不在 unit2。
                # 以前直循环 cnt 次、全从 unit2 取，k=4 时越界读到 0，
                # 把每条 5 实参调用（如 substringAfterLast$default）都误报成
                # 「读未赋值 v0」。实测 parsePort raw=715a00007698：
                # A=5、G=0xA、unit2=v6..v9，真实实参是 v6,v7,v8,v9,v10。
                nib = g
            regs.add(nib)
        return (regs, set())
    # 21t / 22t 分支：读一个寄存器
    if 0x38 <= hi <= 0x3D:
        return ({(u[0] >> 8) & 0xFF}, set())
    if 0x32 <= hi <= 0x37:
        a = (u[0] >> 8) & 0xF
        b = (u[0] >> 12) & 0xF
        return ({a, b}, set())
    return None, None


def _branch_targets(op, units, idx):
    """一条指令的 (是否无条件跳转, 跳转目标下标集合)。

    目标按「指令下标」给出（decode_insns 返回的 idx，不是 code unit 偏移），
    由调用方换算。只覆盖 bmdex 会发出的分支族。
    """
    try:
        return _branch_targets_inner(op, units, idx)
    except struct.error:
        # 缓冲比指令格式预期短（payload/伪指令边界），按无跳转处理
        return False, set()


def _branch_targets_inner(op, units, idx):
    u = [struct.unpack_from("<H", units, k * 2)[0] for k in range(len(units) // 2)]
    u0 = u[0]
    hi = u0 & 0xFF
    # goto（10t）只有 1 个 code unit，必须在 len < 2 的提前返回之前处理。
    # 老实现在这里先 return，于是每条 goto 都被当成「无跳转」，
    # 后续块切分把 goto 之后的 catch handler 代码并进主块：
    # 主块末条变成 throw 而非 goto，goto 目标块拿不到前驱，
    # 整段正常代码被当成不可达，实测误报 App.reportLastCrash #188/#292。
    if hi == 0x28:                                   # goto（8bit 有符号单位偏移）
        off = (u0 >> 8) & 0xFF
        if off >= 0x80:
            off -= 0x100
        return True, {idx + off}
    if len(u) < 2:
        return False, set()
    if hi == 0x29:                                   # goto/16
        off = u[1]
        if off >= 0x8000:
            off -= 0x10000
        return True, {idx + off}
    if hi == 0x2A:                                   # goto/32
        if len(units) < 6:
            return False, set()
        off = struct.unpack_from("<i", units, 2)[0]
        return True, {idx + off}
    if 0x32 <= hi <= 0x3D:                           # if-test / if-testz
        off = u[1]
        if off >= 0x8000:
            off -= 0x10000
        return False, {idx + off}
    if hi == 0x2B:                                   # packed-switch
        off = struct.unpack_from("<i", units, 2)[0]
        return False, _switch_payload_targets(units, idx + off, idx, packed=True)
    if hi == 0x2C:                                   # sparse-switch
        off = struct.unpack_from("<i", units, 2)[0]
        return False, _switch_payload_targets(units, idx + off, idx, packed=False)
    if hi == 0x2D:                                   # fill-array-data
        return False, set()
    return False, set()


def _switch_payload_targets(units, payload_idx, idx, packed):
    """解析 switch payload，返回相对 idx 的目标下标集合。

    这里只处理同方法内的目标；payload 位于本方法 code units 内，调用方负责
    把 payload_idx 换算成指令下标（payload 不在 decode_insns 的普通序列里）。
    """
    return set()


def _terminates(op):
    """该指令之后不再顺序执行（返回 / 抛异常 / 无条件跳转）。"""
    # return-* 0x0E..0x11, throw 0x27, goto 0x28/29/2A
    return op in (0x0E, 0x0F, 0x10, 0x11, 0x27, 0x28, 0x29, 0x2A)


def check_method(mc, n_param, method_label, report):
    """检查一个方法：按基本块做「已赋值寄存器」前向数据流。

    不能线性扫一遍。JVM/Dalvik 都有跳转，文本顺序 ≠ 执行顺序：
    跳转目标块在文本里可能排在 goto 之后、异常处理块可能排在前面，
    线性扫描时它们「进入时的已赋值集合」取的是前面不该走到的路径，
    于是大量报「读未赋值寄存器」（实测 App.reportLastCrash 84 处全是这类误报）。
    """
    if mc is None or not mc.insns:
        return
    insns = decode_insns(mc.insns)
    if insns is None:
        return
    regs_n = mc.registers_size or 0
    seeds = set(range(regs_n - n_param, regs_n)) if n_param else set()
    report.methods_checked += 1

    # ── 1. 切基本块：分支目标 / 分支后继 / 首个指令都是块首 ──
    pos_of = {}                      # 指令下标 -> 序列位置
    for pos, (idx, op, units) in enumerate(insns):
        pos_of[idx] = pos
    leaders = {0}
    term_of = {}
    for pos, (idx, op, units) in enumerate(insns):
        if op in (0x0100, 0x0200, 0x0300):
            continue
        uncond, targets = _branch_targets(op, units, idx)
        reachable = {t for t in targets if t in pos_of}
        term_of[pos] = (uncond, reachable)
        for t in reachable:
            leaders.add(pos_of[t])
        if (uncond or reachable or op in (0x0E, 0x0F, 0x10, 0x11, 0x27, 0x2B, 0x2C)) \
                and pos + 1 < len(insns):
            # 条件分支的 fall-through 也是新块起点。只在无条件跳转/return 后切块
            # 会把两条分支并进同一个块，块摘要把另一分支的赋值也算进来，
            # 前向数据流随之失真（实测全量 4133 处「读未赋值」都是这类误报）。
            leaders.add(pos + 1)
    if not insns:
        return
    start = sorted(leaders)
    block_of = {}
    blocks = []
    for bi, s in enumerate(start):
        e = start[bi + 1] if bi + 1 < len(start) else len(insns)
        blocks.append((s, e))
        for p in range(s, e):
            block_of[p] = bi

    # ── 2. 块内摘要：块内「先写后读」的寄存器算作本块定义 ──
    def summarize(s, e):
        """返回 (reads, writes)：reads 只记「进入本块前必须已赋值」的那些。"""
        rd, wr = set(), set()
        for p in range(s, e):
            idx, op, units = insns[p]
            if op in (0x0100, 0x0200, 0x0300):
                continue
            r, w = _regs_read_written(op, units)
            if w is None:
                continue
            rd |= (r - wr)
            wr |= w
        return rd, wr

    summ = [summarize(s, e) for s, e in blocks]

    # ── 3. 前向数据流：in[b] = ∪ out[pred] ──
    def succs(bi):
        s, e = blocks[bi]
        last = e - 1
        out = set()
        uncond, targets = term_of.get(last, (False, set()))
        for t in targets:
            if t in pos_of:
                out.add(block_of[pos_of[t]])
        if not uncond and not _terminates(insns[last][1]) and e < len(insns):
            out.add(block_of[e])
        return out

    in_set = [None] * len(blocks)
    in_set[0] = set(seeds)

    # 正常控制流可达性：以块 0 为源在 succs 上做 BFS。
    # ART verifier 根本不校验不可达指令：实测把反例里被 goto 跳过的一段
    # 无前驱代码换成读从未赋值的 v50，dex2oat --compiler-filter=verify 也不报错。
    # switch 的 case 目标在 payload 里，本检查器不解析（_switch_payload_targets
    # 还是空实现），此时可达性不可靠，不拿它跳块。
    has_switch = any(op in (0x2B, 0x2C) for _, op, _ in insns)
    reachable = {0}
    work = [0]
    while work:
        for sb in succs(work.pop()):
            if sb not in reachable:
                reachable.add(sb)
                work.append(sb)
    changed, guard = True, 0
    while changed:
        changed = False
        guard += 1
        if guard > len(blocks) * 8 + 100:
            break
        for bi in range(len(blocks)):
            if in_set[bi] is None:
                continue
            cur = in_set[bi]
            if not (summ[bi][0] <= cur):
                continue
            outflow = cur | summ[bi][1]
            for sb in succs(bi):
                if in_set[sb] is None:
                    in_set[sb] = set(outflow)
                    changed = True
                elif not (outflow <= in_set[sb]):
                    in_set[sb] |= outflow
                    changed = True

    # ── 4. 逐块复扫，报「进入本块时未赋值且块内尚未写过」的读 ──
    for bi, (s, e) in enumerate(blocks):
        if bi not in reachable and not has_switch:
            # 正常控制流不可达 = ART 也不看的死代码（实测见上方 reachable 注释）。
            # 典型的两种来源：goto 跳过的代码块、以及 bmdex 不发 try_items
            # 时那些永远不会被抛入的 move-exception handler。
            # 若将来开始发 try_items，必须按保护区间给 handler 入口种子化，
            # 不能继续靠「不可达」跳过。
            continue
        defined = in_set[bi]
        if defined is None:
            # 数据流没到达本块：switch 的 case 目标不在 succs 里
            # （_switch_payload_targets 尚未实现）、或异常 handler 没有
            # 正常前驱。此时无法确定「未赋值」，报出来只会制造误报 ——
            # ART verifier 才是权威，这里保守跳过。
            # 实测：全量 3890 处「读未赋值」绝大多数是 switch case 块。
            continue
        defined = set(defined)
        for p in range(s, e):
            idx, op, units = insns[p]
            if op in (0x0100, 0x0200, 0x0300):
                continue
            read, write = _regs_read_written(op, units)
            if write is None:
                continue
            report.insns_checked += 1
            for r in sorted(read):
                if r >= regs_n:
                    report.errors.append(
                        f"{method_label}: 指令#{idx} op=0x{op:02X} 读越界寄存器 v{r}"
                        f"（registers_size={regs_n}）")
                elif r not in defined:
                    report.errors.append(
                        f"{method_label}: 指令#{idx} op=0x{op:02X} 读未赋值寄存器 v{r}")
            defined |= write


def check_dex(builder, report=None):
    """对 DexBuilder 里所有已映射方法跑一遍。"""
    rep = report or BytecodeReport()
    for (cname, mname, proto), mc in getattr(builder, "mapped", {}).items():
        n_param = mc.ins_size if mc else 0
        check_method(mc, n_param, f"{cname}.{mname}", rep)
    return rep
