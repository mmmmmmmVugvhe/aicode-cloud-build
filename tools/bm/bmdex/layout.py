"""多遍指令布局：解决 get/goto 的宽度自适应与分支回填。

与 jvm2dex 的单遍 + 事后回填不同，这里先按「最窄宽度」估一遍尺寸，
再反复迭代把超范围的 goto 升宽（8 → 16 → 32），直到稳定，最后一次性写出。

entries: [[pc, bytes, tag, extra], ...]
  pc    原始（JVM）字节偏移，仅用于把分支目标映射回来
  bytes 该条指令的原始字节（tag 为 None 时直接拼接）
  tag   分支描述，None 表示普通指令

tag 形式：
  ("goto", target_pc)
  ("if1", op, reg, target_pc)
  ("if2", op, r1, r2, target_pc)
  ("ifrev", op, operands, fall_tgt, else_tgt)
      operands = (reg,) 或 (r1, r2)
      条件成立 → fall_tgt，否则 → else_tgt
  ("switch", is_packed, reg, payload_index)

payloads 按出现顺序追加在 code 末尾；switch 的 offset 相对 payload 起始。
"""

import struct

from . import dop as D


class LayoutError(Exception):
    pass


def _is_branch(tag):
    return tag is not None and tag[0] in ("goto", "if1", "if2", "ifrev", "switch")


def _size(entry, gw):
    """本条指令占多少 code unit。goto 宽度由外部决定，其余固定。"""
    tag = entry[2]
    if tag is None:
        return len(entry[1]) // 2
    kind = tag[0]
    if kind == "goto":
        return gw
    if kind in ("if1", "if2"):
        return 2
    if kind == "ifrev":
        return 3
    if kind == "switch":
        # 无匹配时顺序落到紧跟的 goto，故 switch + goto 一起按 3+1 占位
        return 3 + gw
    raise LayoutError(f"未知 tag: {kind}")


def _offsets(entries, gw):
    offs = []
    pos = 0
    for i, e in enumerate(entries):
        offs.append(pos)
        pos += _size(e, gw[i])
    return offs, pos


def layout(entries, payloads, base, aliases=None, payload_at=None):
    """返回 (code_bytes, pc_map)。

    base: this 与参数占用的寄存器数，用于 reg 的寄存器号偏移。
    aliases: 被吞掉的 JVM pc -> 发射下标，用于分支目标解析。
    payload_at: 每个 payload 对应的宿主指令发射下标，用于重定位表内目标。
    """
    import os
    pc_to_idx = {}
    for i, e in enumerate(entries):
        if e[0] is not None:
            pc_to_idx.setdefault(e[0], i)
    for pc, idx in (aliases or {}).items():
        pc_to_idx.setdefault(pc, min(idx, len(entries) - 1 if entries else 0))

    def _idx_of(pc):
        """跳转目标 -> 发射下标。

        目标 pc 可能落在被吞掉的指令上（pop/dup 之类不发字节码），那种情况
        只在 aliases 里有记录；若两边都查不到，不能直接报错让整轮构建失败，
        而是**前向找第一个真正发射的条目**——等价于“跳到那条指令”。
        以前这里直接 raise LayoutError（实测 pc=148），整类被踢回 d8，
        离线校验也就跑不下去了。
        """
        i = pc_to_idx.get(pc)
        if i is not None:
            return i
        for k, e in enumerate(entries):
            if e[0] is not None and e[0] > pc:
                return k
        return len(entries) - 1 if entries else 0

    # 初始全按最窄 goto 估算，再迭代升宽
    gw = [1 if (e[2] is not None and e[2][0] in ("goto", "switch")) else 0 for e in entries]
    offs, total = _offsets(entries, gw)

    for _ in range(8):
        changed = False
        for i, e in enumerate(entries):
            tag = e[2]
            if tag is None or tag[0] not in ("goto", "switch"):
                continue
            tgt = _target_of(tag)
            delta = offs[_idx_of(tgt)] - offs[i]
            if -128 <= delta <= 127:
                w = 1
            elif -32768 <= delta <= 32767:
                w = 2
            else:
                w = 3
            if w != gw[i]:
                gw[i] = w
                changed = True
        offs, total = _offsets(entries, gw)
        if not changed:
            break

    # 校验条件跳转目标（dalvik 条件跳转只有 16 位偏移）
    for i, e in enumerate(entries):
        tag = e[2]
        if tag is None or tag[0] not in ("if1", "if2", "ifrev"):
            continue
        for tgt in _all_targets(tag):
            delta = offs[_idx_of(tgt)] - offs[i]
            if not (-32768 <= delta <= 32767):
                raise LayoutError(
                    f"条件跳转超出 16 位: delta={delta} pc={e[0]}"
                )

    # payload 段紧跟在 code 之后，块内 offset 相对 payload 起始。
    # DEX 要求 packed/sparse-switch payload 4 字节对齐（code unit 地址为偶数），
    # 代码长度为奇数时必须先补一个 nop，否则 ART 报
    # `unaligned switch table` 并拒掉整个类（实测 GatewayConfig$$serializer）。
    payload_start = total + (1 if (payloads and total % 2) else 0)
    pbase = []
    acc = 0
    for p in (payloads or []):
        pbase.append(acc)
        acc += len(p) // 2
    payload_seg = _relocate_payloads(payloads, pbase, offs, pc_to_idx, payload_at)

    out = bytearray()
    for i, e in enumerate(entries):
        pc, raw, tag, extra = e
        pos = len(out) // 2
        if tag is None:
            out += raw
            continue
        kind = tag[0]
        if kind == "goto":
            delta = offs[_idx_of(_target_of(tag))] - pos
            w = gw[i]
            if w == 1:
                out += D.f10t(D.GOTO, delta)
            elif w == 2:
                out += D.f20t(D.GOTO_16, delta)
            else:
                out += D.f30t(D.GOTO_32, delta)
        elif kind == "if1":
            _, op, reg, tgt = tag
            out += D.f21t(op, base + reg, offs[_idx_of(tgt)] - pos)
        elif kind == "if2":
            _, op, r1, r2, tgt = tag
            out += D.f22t(op, base + r1, base + r2, offs[_idx_of(tgt)] - pos)
        elif kind == "ifrev":
            _, op, operands, fall_tgt, else_tgt = tag
            d_fall = offs[_idx_of(fall_tgt)] - pos
            if not (-32768 <= d_fall <= 32767):
                raise LayoutError(f"反转 if 超出 16 位: delta={d_fall}")
            if len(operands) == 2:
                out += D.f22t(op, base + operands[0], base + operands[1], d_fall)
            else:
                out += D.f21t(op, base + operands[0], d_fall)
            d_else = offs[_idx_of(else_tgt)] - pos - (len(out) // 2 - pos)
            out += D.f10t(D.GOTO, d_else)
        elif kind == "switch":
            _, is_packed, reg, pidx, default_tgt = tag
            # 规范：payload 偏移相对 packed/sparse-switch 指令自身（含 3 个
            # code unit 的指令整体），不是之后。减 pos+3 会让 ART 算出
            # 一个奇数地址并报 `unaligned switch table`（实测
            # GatewayConfig$$serializer.deserialize）。
            rel = (payload_start + pbase[pidx]) - pos
            if os.environ.get("JVDEBUG"):
                print("SWITCH pos=%d payload_start=%d pbase=%d rel=%d" % (pos, payload_start, pbase[pidx], rel))
            op = D.PACKED_SWITCH if is_packed else D.SPARSE_SWITCH
            out += D.f31t(op, base + reg, rel)
            # 无匹配落到下一条：goto default（宽度与布局时的 gw 一致）
            d_def = offs[_idx_of(default_tgt)] - (pos + 3)
            if gw[i] == 1:
                out += D.f10t(D.GOTO, d_def)
            elif gw[i] == 2:
                out += D.f20t(D.GOTO_16, d_def)
            else:
                out += D.f30t(D.GOTO_32, d_def)
        else:
            raise LayoutError(f"未知 tag: {kind}")

    if payloads and total % 2:
        out += b"\x00\x00"          # nop，把 payload 推到 4 字节边界
    out += payload_seg
    return bytes(out), pc_to_idx


def _relocate_payloads(payloads, pbase, offs, pc_to_idx, payload_at):
    """把 packed/sparse-switch payload 里的 JVM 绝对 pc 改写成 Dalvik code offset。

    payload 布局（相对 payload 起始）：
      packed: u16 ident(0x0100), u16 size(=count), i32 first_key, [count] i32 targets
      sparse: u16 ident(0x0200), u16 size(=npairs), [npairs] i32 keys,
              [npairs] i32 targets
    两者都不含 default：Dalvik 的 switch 无匹配时顺序落到下一条指令，
    默认分支由 emit 阶段在 switch 后追加的 goto 承担。
    target 一律是「相对该 switch 指令自身的偏移」，故写作 target_off - switch_off。
    这里需要 switch 指令所在 code offset，由 pbase 反查 —— 调用方把每个 payload
    的宿主 switch 偏移记在 payloads 的同序列表 payload_at 里。
    """
    import os
    if os.environ.get("JVDEBUG"):
        print("RELOC payloads=%d at=%s pc_to_idx=%s" % (len(payloads or []), payload_at, sorted(pc_to_idx)))
        for p in payloads:
            print("  payload:", p.hex())
    if not payloads:
        return b""
    out = bytearray()
    for pi, p in enumerate(payloads):
        head = struct.unpack_from("<HH", p, 0)
        ident = head[0]
        sub = bytearray(p)
        if ident == 0x0100:
            n = head[1]                   # packed payload 里 size 就是目标个数
            for k in range(n):
                o = 8 + 4 * k             # ident/size/first_key 共 8 字节，之后每目标 4 字节
                tgt_pc = struct.unpack_from("<i", sub, o)[0]
                d = _reloc(tgt_pc, pi, pbase, payload_at, offs, pc_to_idx)
                struct.pack_into("<i", sub, o, d)
        elif ident == 0x0200:
            # sparse payload：ident, size(=npairs), keys[n], targets[n]
            n = head[1]
            base = 4 + 4 * n             # 跳过 ident/size 与 keys，targets 从这里开始
            for k in range(n):
                o = base + 4 * k
                tgt_pc = struct.unpack_from("<i", sub, o)[0]
                d = _reloc(tgt_pc, pi, pbase, payload_at, offs, pc_to_idx)
                struct.pack_into("<i", sub, o, d)
        else:
            raise LayoutError(f"未知 payload ident: {ident:#x}")
        out += sub
    return bytes(out)


def _reloc(tgt_pc, pi, pbase, payload_at, offs, pc_to_idx):
    if payload_at is None:
        return tgt_pc
    if tgt_pc not in pc_to_idx:
        raise LayoutError(f"switch 目标不在方法内: pc={tgt_pc}")
    switch_off = offs[payload_at[pi]]
    return offs[pc_to_idx[tgt_pc]] - switch_off


def _target_of(tag):
    kind = tag[0]
    if kind in ("goto", "if1", "if2"):
        return tag[-1]
    if kind == "ifrev":
        return tag[3]
    if kind == "switch":
        return tag[4]          # switch 唯一的单目标就是 default
    raise LayoutError(f"tag 无单一目标: {kind}")


def _all_targets(tag):
    kind = tag[0]
    if kind == "ifrev":
        return (tag[3], tag[4])
    return (_target_of(tag),)
