"""端到端入口：.class 文件 → dex 字节。

分三轮，避免 Pool 索引在映射中途变化：

  R1 声明轮：把每个 class 的 myself 类型、字段、方法、descriptor 登记进 Pool。
  R2 收集轮：触发 Bridge 的所有 add_*，并保存可复用的映射模板；
             此时池索引还不稳定，模板里的索引不能直接使用。
  R3 正式轮：Pool.freeze() 后索引固定。可复用模板只重绑定索引，
             其余方法完整重映射；产物必须与不复用模板时逐字节一致。

R3 中禁止新增引用；若真的新增，说明 R2 收集不全（例如某条指令依赖运行时
才能确定引用），此时 freeze 已生效，新键会追加到末尾破坏排序 → 直接抛错，
宁可报错也不静默出坏 dex。
"""

import os
import pickle
from pathlib import Path
import tempfile
from . import classfile as cf
from . import dexassemble as DA
from . import dexfmt as F
from .ctx import Bridge
from .jvm2dalvik import map_method


class AsmError(Exception):
    pass


def _iter_class_files(paths):
    for p in paths:
        if os.path.isdir(p):
            for root, _, files in os.walk(p):
                for fn in sorted(files):
                    if fn.endswith(".class"):
                        yield os.path.join(root, fn)
        elif p.endswith(".class"):
            yield p



# 未映射方法的合法桩：按返回类型生成 return-*/return-void，保证 code_item 结构正确
_RETURN_OP = {
    "V": b"\x0e\x00",          # return-void
    "D": b"\x10\x00",          # return-wide v0
    "J": b"\x10\x00",          # return-wide v0
    "F": b"\x0f\x00",          # return v0
}
_RETURN_DEFAULT = b"\x12\x00\x0f\x00"   # const/4 v0,#0 + return v0


def _probe_one_class(args):
    """单类试译（子进程入口）：整类每个带 Code 的方法都能在预算内翻译才算可出包。

    Compose/Activity 巨型类单类可达 20s+，它们占不了多少类却烧掉了整个构建时间。
    这里给单类设时间预算，超预算就整类判 fallback 交给官方 d8，
    既不拖慢 bmdex，也不会产出半截字节码。
    """
    import time as _t
    budget = args[1] if len(args) > 1 else 8.0
    c = args[0]
    pool = F.Pool()
    db = DA.DexBuilder(pool)
    db.add_class(c)
    ctx = Bridge(c.cp, pool, c.bootstrap_methods, owner=c.name, super_owner=c.super_name)
    t0 = _t.time()
    for m in c.methods:
        code = m.attr("Code")
        if code is None:
            continue
        if _t.time() - t0 > budget:
            return c.name, f"超时预算 {budget:.0f}s"
        try:
            mc = map_method(code, ctx, m.descriptor,
                            bool(m.access & 0x0008), bool(m.access & 0x0020))
        except Exception as e:  # noqa: BLE001
            return c.name, f"{type(e).__name__}: {str(e)[:60]}"
        if not mc.insns:
            return c.name, str(getattr(mc, "fallback_reason", "empty"))[:80]
    return c.name, None


def _probe_fork(objs, workers, budget=8.0):
    """按类分片、os.fork 分担试译。

    不能用 multiprocessing/ProcessPoolExecutor：容器里建锁会直接失败
    （multiprocessing/synchronize.py: ctx.Lock() 报错）。fork 后子进程只写
    临时文件、父进程 waitpid + 读回，避开一切同步原语。
    """
    import tempfile
    n = len(objs)
    chunk = (n + workers - 1) // workers
    shards = [objs[i:i + chunk] for i in range(0, n, chunk)]
    tmpdir = tempfile.mkdtemp(prefix="bmdex_probe_")
    pids = []
    for si, shard in enumerate(shards):
        pid = os.fork()
        if pid == 0:
            code = 0
            try:
                out = [_probe_one_class((c, budget)) for c in shard]
                with open(os.path.join(tmpdir, f"{si}.pkl"), "wb") as f:
                    pickle.dump(out, f)
            except BaseException:  # noqa: BLE001
                code = 1
            finally:
                os._exit(code)
        pids.append(pid)
    results = []
    for pid in pids:
        _, status = os.waitpid(pid, 0)
        if status != 0:
            raise AsmError(f"试译子进程异常退出 status={status}")
    for si in range(len(shards)):
        with open(os.path.join(tmpdir, f"{si}.pkl"), "rb") as f:
            results.extend(pickle.load(f))
        os.unlink(os.path.join(tmpdir, f"{si}.pkl"))
    os.rmdir(tmpdir)
    return results


def classify_translatable(classes_dirs, verbose=False, workers=None, budget=8.0):
    """把 class 分成「整类能翻译」与「需回退 d8」两组，返回 (能翻译内部名集合, 统计)。

    为什么要整类判定：同一 class 里真实翻译与桩混写时，d8 读回会报
    IndexOutOfBoundsException（纯真实、纯桩都正常），根因尚未定位。
    先把「全类每个带 Code 的方法都能翻译」的类挑出来交出去，
    其余整类留给官方 d8，产物既不会坏也能用上自研链路。

    统计里带回解析好的 class 对象，供 build(parsed=...) 复用，
    否则分类与出包各解析一遍全部 class。

    试译按类并行：实测 AppRootKt 单类 39s、ComponentsKt 25s，串行下整轮
    要 9 分钟以上；按类分给多进程后压到最慢那个类的耗时。
    budget 给单类设时间预算，超预算的巨型类（Activity/Compose）整类判 fallback，
    否则它们会拖慢分类，还会让后续 build 的 R2/R3 每轮重复陪跑。
    """
    paths = sorted(_iter_class_files(classes_dirs))
    objs = [cf.parse_file(p) for p in paths]

    good = set()
    reasons = {}
    if workers is None:
        workers = min(os.cpu_count() or 4, 8)
    if workers > 1 and len(objs) > 8:
        results = _probe_fork(objs, workers, budget)
    else:
        results = [_probe_one_class((c, budget)) for c in objs]
    for name, reason in results:
        if reason is None:
            good.add(name)
        else:
            reasons[name] = reason
    stats = {
        "total": len(objs),
        "good": len(good),
        "fallback": len(objs) - len(good),
        "reasons": reasons,
        "parsed": objs,
    }
    if verbose:
        print(f"  整类可翻译 {stats['good']} / {stats['total']}，回退 d8 {stats['fallback']} 个")
    return good, stats


def _stub_for(desc, is_static=True):
    """回退桩：直接返回默认值。

    ins_size 必须等于 code_item 读入的参数槽数：实例方法还要多算一个 this，
    否则 d8/dexopt 会按声明宽度读入参，寄存器越界。
    """
    ret, params = DA.parse_method_desc(desc)
    insns = _RETURN_OP.get(ret, _RETURN_DEFAULT)
    from .jvm2dex import MappedCode
    n_args = sum(2 if p in ("J", "D") else 1 for p in params) + (0 if is_static else 1)
    mc = MappedCode(insns, 0, max(1, n_args), n_args, 0)
    mc.fallback_reason = "stub"
    return mc


def _run_pass(class_objs, pool, tag, verbose, collect=None, lambdas=None, budget=None,
              collect_stubs=True, templates=None, index_maps=None, rebind_classes=frozenset(),
              reused=None):
    """对全部方法跑一遍映射。collect 传入 dict 时顺带收集 MappedCode。

    返回 (ok, fail, missing, stub_classes)：stub_classes 是「含至少一个桩方法」的类名集合，
    由调用方从本 dex 剔除并交给 d8。
    混写真实字节码与桩的类，d8 读回会报 IndexOutOfBoundsException（实测），
    必须整类只留一种来源。
    """
    ok = fail = 0
    missing = []
    stub_classes = set()
    _desc_cache = pool._desc_cache
    if templates is not None:
        from .rebind import rebind_mapped
    for c in class_objs:
        cname = DA.normalize_class_name(c.name)
        ctx = Bridge(c.cp, pool, c.bootstrap_methods, owner=c.name, super_owner=c.super_name)
        for m in c.methods:
            code = m.attr("Code")
            if code is None:
                continue
            is_static = bool(m.access & 0x0008)
            is_sync = bool(m.access & 0x0020)
            k = _desc_cache.get(m.descriptor)
            if k is None:
                ret, params = DA.parse_method_desc(m.descriptor)
                k = (ret, tuple(params))
                _desc_cache[m.descriptor] = k
            key = (cname, m.name, k)
            mc = None
            if (templates is not None and c.name.split("$", 1)[0] not in rebind_classes):
                template = templates.get(key)
                if template is not None and template.insns and not template.fallback_reason:
                    try:
                        mc = rebind_mapped(template, *index_maps)
                    except Exception:
                        mc = None
                    if mc is not None and reused is not None:
                        reused.append(key)
            try:
                if mc is None:
                    mc = map_method(code, ctx, m.descriptor, is_static, is_sync)
            except Exception as e:  # noqa: BLE001
                if tag == "R3":
                    raise
                fail += 1
                stub_classes.add(c.name)
                if len(missing) < 200:
                    missing.append((cname, m.name, m.descriptor, f"{type(e).__name__}: {e}"))
                continue
            if not mc.insns:
                fail += 1
                stub_classes.add(c.name)
                if len(missing) < 200:
                    missing.append((cname, m.name, m.descriptor,
                                    getattr(mc, "fallback_reason", "empty")))
                if collect is not None and collect_stubs:
                    collect[key] = _stub_for(m.descriptor, is_static)
                continue
            ok += 1
            if collect is not None:
                collect[key] = mc
        if lambdas is not None:
            for internal, spec in ctx.lambdas:
                if internal not in lambdas:
                    lambdas[internal] = (spec, cname)
    return ok, fail, missing, stub_classes


def _would_drop(cls, class_budget=20_000):
    """该类是否会被 build() 预剔除（不进 bmdex，交 d8）。

    抽成函数供调用方（bm.py）在调 build() **之前**就把这些类从 only_classes 里减掉。
    否则 build() 只把它们从自己写的 dex 里剔出去，而调用方仍把这些文件交给 d8，
    结果是同一个类在两个 dex 里各定义一份 → ART 加载失败、装机闪退。
    """
    body = sum(len(m.attr("Code").code) for m in cls.methods
               if m.attr("Code") is not None)
    nindy = len(getattr(cls, "bootstrap_methods", ()) or ())
    return body > class_budget or nindy > 4


def _relax_nest_access(objs):
    """把被跨类引用的 private 成员放宽成 public（nestmate 语义）。

    Java 11+ 的 class 文件（major>=55）用 NestHost/NestMembers 允许内部类
    直接访问外部类的 private 字段/方法，javac 不再生成 access$ 桥。DEX 没有
    nest 概念，原样翻译会在 ART 运行时报 IllegalAccessError（字段）或验签失败
    （方法）。d8 的做法也是放宽可见性；这里按引用扫描只放宽真正需要的成员。

    返回实例方法集合，供 invokespecial → invoke-virtual 转换使用。
    """
    access = {}
    for c in objs:
        for f in c.fields:
            access[(c.name, f.name, f.descriptor, "f")] = f.access
        for m in c.methods:
            access[(c.name, m.name, m.descriptor, "m")] = m.access
    need = set()
    for c in objs:
        cp = c.cp
        for e in cp.entries:
            if not e or e[0] not in (9, 10, 11):
                continue
            owner = cp.class_name(e[1])
            name, desc = cp.nat(e[2])
            kind = "f" if e[0] == 9 else "m"
            key = (owner, name, desc, kind)
            acc = access.get(key)
            if acc is not None and (acc & 0x0002) and owner != c.name:
                need.add(key)
    relaxed_instance = set()
    for c in objs:
        for f in c.fields:
            if (c.name, f.name, f.descriptor, "f") in need:
                f.access = (f.access & ~0x0002) | 0x0001
        for m in c.methods:
            if (c.name, m.name, m.descriptor, "m") not in need:
                continue
            m.access = (m.access & ~0x0002) | 0x0001
            if not (m.access & 0x0008) and m.name != "<init>":
                relaxed_instance.add((c.name, m.name, m.descriptor))
    return relaxed_instance


def build(classes_dirs, out_path, *, verbose=False, debug_info=False,
          only_classes=None, parsed=None, class_budget=20_000, class_list=None,
          reuse_r2=True):
    """only_classes 传入 class 内部名集合时，只把这些类写进 dex。

    典型用法：先做一次「整类可翻译」筛选，把能查清的类交给自研链路，
    其余的留给官方 d8。即便只编子集，仍需把全部 class 登记进池，
    否则跨类的引用（字段/方法/类型）无法正确布号。

    parsed 传入 classify_translatable 已解析好的 class 对象，
    避免重复解析。

    class_budget 按「方法体字节总数」预先剔除超大 class（默认 120000 字节）。
    Activity / Compose 生成类单类方法体可达几十万字节，映射要 10~20s，
    且 R2/R2.5/R3 要各跑一遍。这类类整类剔出交给调用方用 d8 补。
    用字节数是可靠预测量：映射耗时基本正比于方法体大小。
    """
    if parsed is not None:
        all_objs = list(parsed)
    else:
        paths = sorted(class_list) if class_list is not None \
            else sorted(_iter_class_files(classes_dirs))
        if not paths:
            raise AsmError("没有找到 .class 文件")
        all_objs = [cf.parse_file(p) for p in paths]
    from .record_lowering import lower_records
    lower_records(all_objs)
    if only_classes is None:
        class_objs = all_objs
    else:
        class_objs = [c for c in all_objs if c.name in only_classes]
    if not class_objs:
        raise AsmError("only_classes 筛选后没有任何 class")
    if verbose:
        print(f"  解析 {len(all_objs)} 个 class（参与出包 {len(class_objs)} 个）")

    pool = F.Pool()
    db = DA.DexBuilder(pool)
    # 因体积过大被剔出本 dex 的类，调用方要转给官方 d8，否则那批类会丢失。
    excluded = set()
    for c in all_objs:
        db.add_class(c)
    # 不参与出包的 class 只用来布号，不能在 dex 里生成 class_def
    db.classes = list(class_objs)

    # nestmate 私有访问：先放宽，后续 invokespecial 转换要用这个集合。
    nest_relaxed = _relax_nest_access(all_objs)
    pool._relaxed_private_instance = nest_relaxed

    # ── 按 indy 站点数剔巨大类（真正的耗时主因）──
    # 实测：LoginWebActivity 4497 字节/32 方法/18 indy 每轮 13s；
    #      Gateway 1528 字节/35 方法/9 indy 每轮 21s。
    # 体积和方法数都不相关，只有 indy 数量能拦住它们。
    if class_budget is not None:
        drop = set()
        for c in class_objs:
            if _would_drop(c, class_budget):
                drop.add(c.name)
        if drop:
            if verbose:
                print(f"  [pre] 剔除 {len(drop)} 个巨大类：{sorted(drop)[:6]}")
            all_objs = [c for c in all_objs if c.name not in drop]
            class_objs = [c for c in class_objs if c.name not in drop]
            db.classes = [c for c in db.classes if c.name not in drop]
            excluded.update(drop)
            if not class_objs:
                raise AsmError("剔除后没有任何可出包 class")

    # ── R2：收集轮（池未冻结，可新增引用）──
    # 必须跑**全部** class 登记引用；成功方法保存模板，冻结后只回填能证明不变的索引。
    lam_sites = {}
    r2_templates = {} if reuse_r2 else None
    ok2, fail2, _, r2_retry_classes = _run_pass(
        all_objs, pool, "R2", verbose, collect=r2_templates, collect_stubs=False,
        lambdas=lam_sites)

    # 合成 lambda 类：必须在 freeze 前加入，声明层引用才会被登记
    synthesized_classes = set()
    relaxed_instance = set()

    def synthesize_lambdas(internal_names):
        if not internal_names:
            return
        from . import lambda_synth as LS
        for internal in sorted(internal_names):
            spec, _ = lam_sites[internal]
            for c in all_objs:
                if c.name != spec.impl_owner:
                    continue
                for m in c.methods:
                    if (m.name == spec.impl_name and m.descriptor == spec.impl_desc and
                            m.access & 0x0002):
                        m.access = (m.access & ~0x0002) | 0x0001
                        if spec.ref_kind != 6:
                            relaxed_instance.add((spec.impl_owner, spec.impl_name, spec.impl_desc))
                break
        pool._relaxed_private_instance = set(nest_relaxed) | relaxed_instance
        for internal in sorted(internal_names):
            spec, _ = lam_sites[internal]
            blob = LS.build_synthetic_class(spec, spec.captures, internal)
            synth = cf.parse(blob)
            class_objs.append(synth)
            synthesized_classes.add(synth.name)
            db.add_class(synth)
        if verbose:
            print(f"  合成 {len(internal_names)} 个 lambda 类")

    synthesize_lambdas(set(lam_sites))

    # ── R2.5：预热映射（补齐引用登记，结果丢弃）──
    db._finalize_pool()
    pool._frozen = False

    def retry_classes(names):
        objects = [c for c in class_objs if c.name in names]
        if objects:
            _run_pass(objects, pool, "R2.5", verbose, lambdas=lam_sites)

    known_sites = set(lam_sites)
    retry_classes(r2_retry_classes | synthesized_classes)
    new_sites = set(lam_sites) - known_sites
    if new_sites:
        synthesize_lambdas(new_sites)
        known_sites = set(lam_sites)
        retry_classes(new_sites)
        if set(lam_sites) - known_sites:
            raise AsmError("R2.5 持续发现新的 lambda 站点，无法完成合成")

    # 合成类必须真的写进 dex（它们被出包类直接引用），其余非出包类仍排除
    emit_names = {c.name for c in class_objs}
    db.classes = [c for c in db.classes if c.name in emit_names]

    # ── 冻结：此后池不再增长，索引才是最终值 ──
    # 这一步是必须的。bmdex 生成的字节码里直接编码 type_idx/method_idx，
    # 而 freeze() 会按字典序重排整张表。若在池还会增长时就编码，
    # 后续重排会让已编码的索引全部失效 —— 实测 new-array 里 [B 编码成 13，
    # 而最终重排后 13 指向 Landroid/...PressFeedbackType;，ART 报
    # `can't new-array class 'L...;'` 并拒掉整个 App 类，装机即闪退。
    db._finalize_pool()
    if pool._dirty:
        db._finalize_pool()

    # ── R3：索引重绑定 / 完整映射（池已定型，索引全程稳定）──
    index_maps = None
    rebind_classes = frozenset()
    rebound = []
    if reuse_r2:
        from .rebind import index_maps as pool_index_maps
        index_maps = pool_index_maps(pool)
        rebind_classes = {spec.impl_owner.split("$", 1)[0] for spec, _ in lam_sites.values()}
    def pool_signature():
        return (len(pool.strings), len(pool.types), len(pool.protos),
                len(pool.fields), len(pool.methods))

    signature = pool_signature()
    db.mapped = {}
    ok, fail, missing, stub_classes = _run_pass(
        class_objs, pool, "R3", verbose, collect=db.mapped,
        templates=r2_templates, index_maps=index_maps,
        rebind_classes=rebind_classes, reused=rebound)
    if signature != pool_signature():
        db._finalize_pool()
        if reuse_r2:
            index_maps = pool_index_maps(pool)
            rebound.clear()
        signature = pool_signature()
        db.mapped = {}
        ok, fail, missing, stub_classes = _run_pass(
            class_objs, pool, "R3", verbose, collect=db.mapped,
            templates=r2_templates, index_maps=index_maps,
            rebind_classes=rebind_classes, reused=rebound)
        if signature != pool_signature():
            raise AsmError("R3 仍在新增引用，索引无法稳定")

    # 含桩方法的类必须整类剔出交给 d8：把真实字节码与返回默认值的桩混写在
    # 同一个 dex 里，d8 读回会报 IndexOutOfBoundsException，而且真实逻辑被桩
    # 替换后装机即失效（实测 Gateway/LogBus/PromptInject 等核心类）。
    if stub_classes:
        dropped = {DA.normalize_class_name(n) for n in stub_classes}
        class_objs = [c for c in class_objs if DA.normalize_class_name(c.name) not in dropped]
        db.classes = [c for c in db.classes
                      if DA.normalize_class_name(c.name) not in dropped]
        db.mapped = {k: v for k, v in db.mapped.items() if k[0] not in dropped}
        # emit_names 在剔除之前算的，这里必须按剔除后的实际集合重建，
        # 否则这些类仍会被 emit 写进本 dex，同时又交给了 d8 → 重复类定义。
        emit_names = {c.name for c in class_objs}
        for n in stub_classes:
            excluded.add(n)
        ok = len(db.mapped)
        fail = 0
        if verbose:
            print(f"  [R3] 剔出 {len(stub_classes)} 个含桩类，交 d8")

    # 出包前先做字节码自检：拦“读未赋值寄存器”这类只有 ART verifier 才会发现、
    # 表现为装机即闪退的错误。以前只能靠装机 → 看 logcat → 改 → 再装机，
    # 一轮只能暴露一个方法，才导致反复磨很多轮。
    from . import bytecode_check as BC
    rep = BC.check_dex(db)
    import os as _os
    _strict = _os.environ.get("BMDEX_STRICT", "1") != "0"
    # 「读越界寄存器」是确定的编码错误（寄存器号 ≥ registers_size），硬失败。
    # 「读未赋值」依赖 CFG 数据流，而本检查器对 switch payload、异常 handler
    # 合流仍不完备，会把合法产物报成未赋值（实测全量 453 类报警但 dex2oat
    # --compiler-filter=verify 零错误）。这类只记告警，最终以 ART 为准。
    hard = [e for e in rep.errors if "读越界" in e]
    soft = [e for e in rep.errors if "读越界" not in e]
    if hard and _strict:
        if verbose:
            print(f"  [自检] {rep.methods_checked} 方法 / {rep.insns_checked} 指令"
                  f" 发现 {len(hard)} 处寄存器越界")
            for e in hard[:10]:
                print(f"    ! {e}")
        raise AsmError(
            f"字节码自检失败：{len(hard)} 处寄存器越界"
            f"（首条：{hard[0]}）")
    if soft:
        print(f"  [自检] {len(soft)} 处「读未赋值」告警（CFG 不完备时可能误报，以 ART 为准）",
              flush=True)

    data = db.emit(debug_info=debug_info)

    # ── 单 dex 上限硬校验 ──
    # 全量自研不再有 d8 兜底，一个 dex 超 65535 必须由上层拆包重试，
    # 否则写出的 dex 结构非法、装机就 ClassNotFound/VerifyError。
    for _label, _n in (("type_ids", len(pool.type_list)),
                       ("proto_ids", len(pool.proto_list)),
                       ("field_ids", len(pool.field_list)),
                       ("method_ids", len(pool.method_list)),
                       ("string_ids", len(pool.str_list))):
        if _n > 65535:
            raise AsmError("单个 dex 超出 %s 上限：%d > 65535（请拆分出包）"
                           % (_label, _n))
    output = Path(out_path)
    with tempfile.TemporaryDirectory(prefix=".assemble-", dir=output.parent) as temporary:
        staged = Path(temporary) / output.name
        staged.write_bytes(data)
        os.replace(staged, output)

    return {
        "classes": len(class_objs),
        "methods_ok": ok,
        "methods_failed": fail,
        "strings": len(pool.str_list),
        "type_ids": len(pool.type_list),
        "method_ids": len(pool.method_list),
        "field_ids": len(pool.field_list),
        "proto_ids": len(pool.proto_list),
        "size": len(data),
        "missing": missing,
        "excluded": sorted(excluded),
        "r2_rebound": len(rebound),
    }
