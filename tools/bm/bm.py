#!/usr/bin/env python3
"""
bm — 自研 Android 构建器（第一版）

设计要点
========
Gradle 慢的根因不是编译，而是「任务编排开销」：实测一个改单文件的 release 构建
286 秒里，真正干活的 Gradle 任务加起来只有 66 秒，剩下 220 秒花在任务图计算、
UP-TO-DATE 判定、配置阶段、各任务 JVM 初始化上。

bm 的思路是把这层编排换掉：

  * 自己维护一张「输入指纹 → 产物指纹」的依赖表（state.json），
    判定是否需要重跑只做一次哈希比对，不建任务图。
  * 只跑真正需要的步骤。改一个 .kt 文件，不需要重新 mergeResources、
    不需要重跑 Compose mapping、不需要 lint。
  * 编译/打包仍然调用官方工具（kotlinc / aapt2 / d8 / apksigner / zipalign），
    但**进程由 bm 直接起**，参数由 bm 拼，不经过 Gradle 的插件层。
    （Compose 的 @Composable 变换只有官方编译插件能做，这是硬约束。）

命令
====
  bm build        构建（自动判定增量）
  bm full         忽略缓存，全量重建
  bm install      构建 + 装机 + 启动
  bm clean        清 bm 自己的产物目录
  bm state        打印当前依赖表与增量判定依据
  bm init         在当前 Android 工程生成 bm.yaml

用法
====
  python3 bm.py build                # 在工程根目录
  python3 bm.py build -C /path/to/proj
  python3 bm.py build --zip-align / --sign
"""

import argparse
import hashlib
import json
import os
import re
import shutil
import socket
import subprocess
import sys
import tempfile
import time
from pathlib import Path

VERSION = "0.2.0"

# ─────────────────────────── 基础工具 ───────────────────────────

C_RESET = "\033[0m"
C_DIM = "\033[2m"
C_BOLD = "\033[1m"
C_GREEN = "\033[32m"
C_YELLOW = "\033[33m"
C_RED = "\033[31m"
C_CYAN = "\033[36m"


def color(c, s):
    return s if os.environ.get("NO_COLOR") else f"{c}{s}{C_RESET}"


def log(msg):
    print(msg, flush=True)


def step(msg):
    log(color(C_CYAN, "▸ ") + msg)


def ok(msg):
    log(color(C_GREEN, "✓ ") + msg)


def warn(msg):
    log(color(C_YELLOW, "! ") + msg)


def die(msg, code=1):
    log(color(C_RED, "✗ ") + msg)
    sys.exit(code)


class Timer:
    def __init__(self):
        self.t0 = time.time()
        self.marks = []

    def mark(self, label):
        now = time.time()
        self.marks.append((label, now - self.t0))
        self.t0 = now

    def report(self):
        if not self.marks:
            return
        log("")
        log(color(C_DIM, "── 耗时 ──"))
        total = 0.0
        for label, d in self.marks:
            total += d
            bar = "█" * max(1, int(d / 2)) if d >= 0.05 else ""
            log(f"  {d:6.2f}s  {label} {color(C_DIM, bar)}")
        log(f"  {color(C_BOLD, f'{total:6.2f}s')}  合计")


def run(cmd, cwd=None, env=None, quiet=False, check=True, label=None):
    """跑一条外部命令。返回 CompletedProcess。"""
    e = dict(os.environ)
    if env:
        e.update(env)
    if not quiet:
        shown = label or " ".join(str(c) for c in cmd)
        log(color(C_DIM, "    $ " + (shown if len(shown) < 200 else shown[:200] + " …")))
    p = subprocess.run(
        [str(c) for c in cmd],
        cwd=str(cwd) if cwd else None,
        env=e,
        stdout=subprocess.PIPE if quiet else None,
        stderr=subprocess.STDOUT if quiet else None,
        text=True,
    )
    if check and p.returncode != 0:
        if quiet and p.stdout:
            log(p.stdout[-3000:])
        if label:
            die(f"{label} 失败（退出码 {p.returncode}）")
        die(f"命令失败（退出码 {p.returncode}）")
    return p


# ─────────────────────────── 配置 ───────────────────────────

DEFAULT_CFG = {
    "name": "",
    "applicationId": "",
    "namespace": "",
    "source": "app/src/main/java",
    "res": "app/src/main/res",
    "assets": "app/src/main/assets",
    "manifest": "app/src/main/AndroidManifest.xml",
    "libs": "app/libs",
    "jniLibs": "app/src/main/jniLibs",
    "compileSdk": "android-37",
    "minSdk": 32,
    "targetSdk": 37,
    "versionCode": 1,
    "versionName": "1.0",
    "keystore": "",
    "storePassword": "",
    "keyAlias": "",
    "keyPassword": "",
    "compose": True,
    "minify": False,
    "dexTool": "auto",
    "selfSign": True,
    "outDir": "build/bm",
    "workers": 1,
    "heapMiB": 2048,
    "dexBuckets": 32,
}


def _parse_simple_yaml(text):
    """极简 YAML：只支持 `key: value` 与一层嵌套，够 bm.yaml 用。"""
    cfg = {}
    stack = [cfg]
    for raw in text.splitlines():
        line = raw.split("#", 1)[0].rstrip()
        if not line.strip():
            continue
        indent = len(line) - len(line.lstrip())
        key, _, val = line.strip().partition(":")
        val = val.strip().strip('"').strip("'")
        depth = indent // 2
        while len(stack) > depth + 1:
            stack.pop()
        if val == "":
            node = {}
            stack[-1][key] = node
            stack.append(node)
        else:
            if val.lower() in ("true", "false"):
                stack[-1][key] = val.lower() == "true"
            elif re.fullmatch(r"-?\d+", val):
                stack[-1][key] = int(val)
            else:
                stack[-1][key] = val
    return cfg


def load_cfg(root, override=None):
    cfg = dict(DEFAULT_CFG)
    f = Path(root) / "bm.yaml"
    if f.exists():
        loaded = _parse_simple_yaml(f.read_text(encoding="utf-8"))
        for k, v in loaded.items():
            if isinstance(v, dict) and isinstance(cfg.get(k), dict):
                cfg[k].update(v)
            else:
                cfg[k] = v
    if override:
        for k, v in override.items():
            if v is not None:
                cfg[k] = v
    return cfg


def find_local_props(root):
    """从 local.properties 或环境变量取签名凭据（与 Gradle 工程同一套键名）。"""
    out = {}
    f = Path(root) / "local.properties"
    if f.exists():
        for line in f.read_text(encoding="utf-8", errors="ignore").splitlines():
            line = line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            k, _, v = line.partition("=")
            out[k.strip()] = v.strip()
    for k in ("RELEASE_STORE_FILE", "RELEASE_STORE_PASSWORD",
              "RELEASE_KEY_ALIAS", "RELEASE_KEY_PASSWORD"):
        if k in os.environ:
            out[k] = os.environ[k]
    return out


# ─────────────────────────── 状态 / 增量 ───────────────────────────

class State:
    """
    依赖表：{步骤名: {"inputs": <哈希>, "outputs": [路径...], "stamp": 时间}}

    判定「要不要重跑」只看两件事：
      1. 本次算出的输入哈希 == 上次记的输入哈希
      2. 上次记的产物全都还在
    两条都满足就跳过。这比 Gradle 的 UP-TO-DATE 判定轻得多（不做任务图、不解析
    Provider、不跑配置阶段），一个改单文件的小工程通常在毫秒级给出结论。
    """

    def __init__(self, path):
        self.path = Path(path)
        self.data = {}
        if self.path.exists():
            try:
                self.data = json.loads(self.path.read_text(encoding="utf-8"))
            except Exception:
                self.data = {}

    def get(self, name):
        return self.data.get(name)

    def set(self, name, inputs, outputs, files=None, decls=None, java_sig=None):
        rec = {
            "inputs": inputs,
            "outputs": [str(p) for p in outputs],
            "stamp": time.time(),
        }
        if files is not None:
            rec["files"] = files
        if decls is not None:
            rec["decls"] = decls
        if java_sig is not None:
            rec["java_sig"] = java_sig
        self.data[name] = rec

    def save(self):
        self.path.parent.mkdir(parents=True, exist_ok=True)
        pending = self.path.with_suffix(".pending")
        pending.write_text(json.dumps(self.data, indent=1, ensure_ascii=False), encoding="utf-8")
        pending.replace(self.path)

    def up_to_date(self, name, inputs):
        rec = self.get(name)
        if not rec or rec.get("inputs") != inputs:
            return False
        for p in rec.get("outputs", []):
            if not Path(p).exists():
                return False
        return True


def file_digest(path):
    with open(path, "rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def hash_files(paths, extra=""):
    h = hashlib.sha256(extra.encode())
    for pp in sorted({Path(p).resolve() for p in paths}, key=str):
        h.update(str(pp).encode())
        h.update(b"\0")
        h.update(bytes.fromhex(file_digest(pp)))
    return h.hexdigest()


def walk(base, exts=None):
    out = []
    pending = [Path(base)]
    while pending:
        directory = pending.pop()
        try:
            entries = os.scandir(directory)
        except FileNotFoundError:
            continue
        with entries:
            for entry in entries:
                if entry.is_dir(follow_symlinks=False):
                    pending.append(Path(entry.path))
                elif entry.is_file() and (exts is None or Path(entry.name).suffix.lower() in exts):
                    out.append(Path(entry.path))
    return sorted(out)


# ───────────────────────── 增量编译：受影响文件集 ─────────────────────────

_KT_PKG_RE = re.compile(r"^\s*package\s+([\w.]+)", re.M)
_KT_IMPORT_RE = re.compile(r"^\s*import\s+([\w.]+)", re.M)
_KT_DECL_RE = re.compile(
    r"^[ \t]*(?:(@\w+\s+)+)?"
    r"(?P<mods>(?:(?:public|internal|private|protected|abstract|open|sealed|data|enum|annotation|value|inline|const|actual|expect|override|suspend|operator|infix|tailrec|external|lazy)\s+)*)"
    # 扩展函数的接收者（`fun Foo?.bar()` 里的 `Foo?.`）要跳过，否则会把它当成函数名
    r"(class|interface|object|fun|val|var|typealias)\s+(?:<[^>]*>\s*)?(?:[\w.<>?]+\.)?(?P<name>\w+)",
    re.M,
)


def _kt_outline(path):
    """解析一个 Kotlin 文件：包名、import、顶层符号名、声明指纹。"""
    try:
        text = Path(path).read_text(encoding="utf-8", errors="replace")
    except OSError:
        return "", [], set(), ""
    pkg = _KT_PKG_RE.search(text)
    imports = [i for i in _KT_IMPORT_RE.findall(text)]
    symbols = set()
    decl_lines = [pkg.group(0).strip() if pkg else "", *imports]
    decl_lines.extend(line.strip() for line in text.splitlines() if line.lstrip().startswith("@"))
    content_sensitive = False
    for m in _KT_DECL_RE.finditer(text):
        symbols.add(m.group("name"))
        line_end = text.find("\n", m.end())
        declaration = text[m.start():line_end if line_end > 0 else len(text)].strip()
        decl_lines.append(declaration)
        modifiers = set((m.group("mods") or "").split())
        if modifiers & {"inline", "const"} or any(
                declaration.count(left) != declaration.count(right)
                for left, right in (("(", ")"), ("[", "]"), ("<", ">"))):
            content_sensitive = True
        if m.group(3) == "fun" and "{" not in declaration:
            tail = declaration.rsplit(")", 1)[-1]
            if "=" not in tail or ":" not in tail.split("=", 1)[0]:
                content_sensitive = True
    if content_sensitive:
        decl_lines.append(hashlib.sha256(text.encode()).hexdigest())
    return (pkg.group(1) if pkg else ""), imports, symbols, "\n".join(decl_lines)


def _kt_visibility(path):
    """返回 {符号名: 修饰符集合}。只有 internal 会因「不在同一编译单元」而报错。"""
    try:
        text = Path(path).read_text(encoding="utf-8", errors="replace")
    except OSError:
        return {}
    out = {}
    for m in _KT_DECL_RE.finditer(text):
        out[m.group("name")] = set((m.group("mods") or "").split())
    return out


def _references(body, syms):
    return bool(syms) and any(re.search(r"\b" + re.escape(s) + r"\b", body) for s in syms)


def _internal_index(all_src, vis, bodies):
    """{internal 符号名: 声明它的文件}。用于「我引用了谁的 internal」这种反向依赖。"""
    idx = {}
    for p in all_src:
        for s, mods in vis[p].items():
            if "internal" in mods:
                idx.setdefault(s, p)
    return idx


def affected_sources(sources, changed, prev_decls=None):
    """由「改动的源文件」推出「必须一起重编的源文件」。

    Kotlin 的 `internal` 只在**同一编译单元**内可见。分批编译时，若 A 引用了 B 里的
    internal 声明而 B 不在本批，就会报 `cannot access 'object X': it is internal in file`。
    所以增量必须做 **双向** 闭包：

      - 正向：谁引用了我（我改了签名，调用方要重编）；
      - 反向：我引用了谁的 internal（我进了本批，它的声明方也得进来）。

    只做正向会漏：ChatHandler 引用 StreamCache.kt 的 `internal object StreamCache`，
    改 ChatHandler 时若不带 StreamCache.kt，编译直接失败。

    传抪只沿 `internal` 符号（public 分批编译不出错，沿 public 会直接滚成全量）。

    prev_decls: {绝对路径: 上次的声明指纹}，用于区「只改实现」与「改了签名」。
    返回 (要编译的源文件列表, 是否为全量)。
    """
    all_src = [Path(p) for p in sources]
    outlines = {p: _kt_outline(p) for p in all_src}
    vis = {p: _kt_visibility(p) for p in all_src}
    bodies = {}
    for p in all_src:
        try:
            bodies[p] = p.read_text(encoding="utf-8", errors="replace")
        except OSError:
            bodies[p] = ""

    changed = {Path(p) for p in changed}
    if not changed:
        return [], False

    selected = set(changed)
    int_idx = _internal_index(all_src, vis, bodies)

    def pull_internal(p):
        """把 p 正文里引用到的 internal 声明方加进来（反向依赖）。

        必须扫正文而不是只扫「自己声明的符号」：ChatHandler 并没有声明 StreamCache，
        它只是调用了它，而 `internal object StreamCache` 在另一个文件里。
        """
        added = False
        body = bodies[p]
        for sym, owner in int_idx.items():
            if owner == p or owner in selected:
                continue
            if re.search(r"\b" + re.escape(sym) + r"\b", body):
                selected.add(owner)
                added = True
        return added

    def close_internal():
        pending = list(selected)
        visited = set()
        while pending:
            p = pending.pop()
            if p in visited:
                continue
            visited.add(p)
            before = set(selected)
            pull_internal(p)
            pending.extend(selected - before)

    close_internal()

    decl_changed = set()
    for p in changed:
        sig = outlines[p][3]
        old = (prev_decls or {}).get(str(p.resolve()))
        if old is None or old != sig:
            decl_changed.add(p)

    if not decl_changed:
        return sorted(selected), False

    # 正向传播：改动文件声明的全部符号（private 的跨不出去，白扇）
    frontier = set()
    for p in decl_changed:
        frontier |= {s for s, mods in vis[p].items() if "private" not in mods}
    if not frontier:
        return sorted(selected), False

    while True:
        grew = False
        for p in all_src:
            if p in selected:
                continue
            if _references(bodies[p], frontier):
                selected.add(p)
                close_internal()
                grew = True
        if not grew:
            break
        if len(selected) > len(all_src) * 0.6:
            return all_src, True
        frontier = set()
        for p in selected:
            frontier |= {s for s, mods in vis[p].items() if "internal" in mods}
        if not frontier:
            break

    if len(selected) > len(all_src) * 0.6:
        return all_src, True
    return sorted(selected), False


def _vkey(ver):
    """把版本号串转成可比较的元组：'2.4.20' → (2,4,20)，非数字段当 0。"""
    parts = re.split(r"[.\-]", ver)
    return tuple(int(p) if p.isdigit() else 0 for p in parts)


def _elf_arch(path):
    """读 ELF 头拿类架构（"x86-64" / "aarch64" / "arm" / 未知返回 ""）。"""
    try:
        with open(path, "rb") as f:
            h = f.read(20)
    except OSError:
        return ""
    if len(h) < 20 or h[:4] != b"\x7fELF":
        return ""
    machine = h[18] | (h[19] << 8)
    return {62: "x86-64", 183: "aarch64", 40: "arm", 3: "x86"}.get(machine, "")


# ─────────────────────────── 工具链发现 ───────────────────────────

class KotlinDaemon:
    """
    Kotlin 常驻编译进程的客户端。

    首次使用时拉起 bm_daemon（一个常驻 JVM，Kotlin 编译器已加载），之后的构建都通过
    本地 socket 发指令过去。相比每次 `java ... K2JVMCompiler`：省掉 JVM 启动、编译器
    类加载、内置符号库解析的 5.3 秒固定开销。

    失败一律抛异常，调用方回落到「一次性进程」路径 —— daemon 只是加速，不是必需。
    """

    def __init__(self, compiler_jars, port=None, workdir=None):
        self.jars = compiler_jars
        self.workdir = Path(workdir) if workdir else Path(tempfile.gettempdir())
        self.port = port or self._pick_port(self.workdir)
        self.proc = None
        self.sock = None
        self.identity = None

    def _check_identity(self):
        result = self.call({"cmd": "ping"})
        if result.get("identity") != self.identity:
            raise RuntimeError("编译 daemon 的工具链或资源限额已变化")
        self.sock = self._connect()
        if self.sock is None:
            raise RuntimeError("daemon 连接中断")

    @staticmethod
    def _pick_port(workdir=None):
        """按工作目录派生固定端口。

        以前用「临时 socket 让系统分配」—— 那个端口只在那一个 python 进程内有效，
        bm.py 一退出，下次构建重新分配另一个端口，于是 daemon 永远连不上，
        每次都在默默回落到一次性进程（实测生效率为 0，编译还是 72 秒）。
        用工程路径哈希固定下来，同一个工程永远复用同一个 daemon。
        """
        if workdir:
            h = hashlib.sha1(str(Path(workdir).resolve()).encode()).digest()
            return 17600 + (int.from_bytes(h[:2], "big") % 400)
        s = socket.socket()
        s.bind(("127.0.0.1", 0))
        p = s.getsockname()[1]
        s.close()
        return p

    def _connect(self, timeout=0.4):
        s = socket.socket()
        s.settimeout(timeout)
        try:
            s.connect(("127.0.0.1", self.port))
            return s
        except OSError:
            s.close()
            return None

    def ensure(self, timeout=90):
        """确保 daemon 在跑：先试着连，连不上就拉起来。"""
        if self.sock:
            return True
        if self.identity is None:
            self.identity = hash_files(
                [Path(__file__).with_name("bm_daemon.java")] +
                [Path(p) for p in self.jars.get("classpath", [])],
                extra=json.dumps(self.jars, sort_keys=True),
            )
        s = self._connect()
        if s:
            self.sock = s
            self._check_identity()
            return True

        # 编译 daemon 源码（只需一次）
        cls_dir = self.workdir / "bm_daemon_classes"
        cls = cls_dir / "bm_daemon.class"
        src = Path(__file__).resolve().parent / "bm_daemon.java"
        source_stamp = cls_dir / "source.sha256"
        source_hash = file_digest(src)
        if not cls.exists() or not source_stamp.exists() or source_stamp.read_text() != source_hash:
            javac = Path(self.jars["java"]).parent / "javac"
            cls_dir.mkdir(parents=True, exist_ok=True)
            subprocess.run([str(javac), "-J-Xmx128m", "-J-XX:ActiveProcessorCount=2", "-encoding", "UTF-8", "-d", str(cls_dir), str(src)],
                           check=True, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
            source_stamp.write_text(source_hash)

        cmd = [self.jars["java"], *self.jars.get("jvm_args", ["-Xmx2048m", "-XX:+UseSerialGC", "-XX:ActiveProcessorCount=2"]),
               "-cp", os.pathsep.join([str(cls_dir)] + self.jars["classpath"]),
               "bm_daemon", "--port", str(self.port), "--identity", self.identity]
        # 必须脱离父进程：bm.py 每次构建跑完就退出，默认子进程会跟着收到 SIGHUP。
        # 用 start_new_session 让 daemon 进自己的会话，才能跨多次构建复用。
        with (self.workdir / "bm_daemon.err").open("ab") as errors:
            self.proc = subprocess.Popen(
                cmd,
                stdout=subprocess.DEVNULL,
                stderr=errors,
                stdin=subprocess.DEVNULL,
                start_new_session=True,
            )
        deadline = time.time() + timeout
        while time.time() < deadline:
            s = self._connect()
            if s:
                self.sock = s
                self._check_identity()
                return True
            if self.proc.poll() is not None:
                raise RuntimeError("bm_daemon 启动即退出")
            time.sleep(0.15)
        raise RuntimeError("bm_daemon 启动超时")

    def call(self, payload, timeout=900):
        if not self.ensure():
            raise RuntimeError("daemon 不可用")
        sock, self.sock = self.sock, None
        try:
            sock.settimeout(timeout)
            data = (json.dumps(payload, ensure_ascii=False) + "\n").encode("utf-8")
            sock.sendall(data)
            buf = bytearray()
            while not buf.endswith(b"\n"):
                chunk = sock.recv(65536)
                if not chunk:
                    raise RuntimeError("daemon 连接中断")
                buf.extend(chunk)
            return json.loads(buf.decode("utf-8"))
        finally:
            sock.close()

    def compile(self, args, cwd):
        r = self.call({"cwd": str(cwd), "args": args})
        return r.get("code", 1), r.get("out", "")

    def stop(self):
        try:
            if self.sock is None:
                self.sock = self._connect()
            if self.sock:
                self.call({"cmd": "stop"}, timeout=2)
        except Exception:
            pass
        try:
            if self.sock:
                self.sock.close()
        except Exception:
            pass
        if self.proc:
            try:
                self.proc.wait(timeout=3)
            except Exception:
                self.proc.kill()
        self.sock = None
        self.proc = None


class Toolchain:
    def __init__(self, cfg):
        self.sdk = self._find_sdk()
        self.bt = self._find_build_tools(cfg.get("buildToolsVersion"))
        self.btv = Path(self.bt).name
        self.java_home = self._find_java()
        self._toolv_cache = {}

    @staticmethod
    def _find_sdk():
        for k in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
            v = os.environ.get(k)
            if v and Path(v).exists():
                return Path(v)
        for p in ("/tmp/asdk/sdk", str(Path.home() / "Android/Sdk"), "/opt/android-sdk"):
            if Path(p).exists():
                return Path(p)
        die("找不到 Android SDK，请设 ANDROID_HOME")

    def _find_build_tools(self, want):
        bt = Path(self.sdk) / "build-tools"
        if not bt.exists():
            die(f"{bt} 不存在，请先装 build-tools")
        cands = sorted([d for d in bt.iterdir() if d.is_dir()], key=lambda d: d.name, reverse=True)
        if want:
            for d in cands:
                if d.name == want:
                    return d
        # 优先挑 aapt2 能跑起来的（arm64 机器上 x86 版会缺件）
        for d in cands:
            a2 = d / "aapt2"
            if a2.exists() and os.access(a2, os.X_OK):
                return d
        return cands[0] if cands else die("没有可用的 build-tools")

    @staticmethod
    def _find_java():
        j = os.environ.get("JAVA_HOME")
        if j and Path(j).exists():
            return Path(j)
        p = shutil.which("java")
        if not p:
            die("找不到 java")
        return Path(p).resolve().parent.parent

    def tool(self, name):
        p = Path(self.bt) / name
        if not p.exists():
            die(f"找不到 {p}")
        return p

    def toolv(self, name):
        """
        返回可直接执行的命令前缀 list（可能包了 qemu）。

        很多 Android 工具链只有 x86-64 发行版，而开发机是 arm64。直接 exec 会因指令
        集不符抛 SIGILL（表现为退出码 -4，看不出原因）。这里读 ELF 头判断架构，不是
        本机架构的就套一层 qemu-user。
        """
        p = self.tool(name)
        key = str(p)
        if key in self._toolv_cache:
            return self._toolv_cache[key]
        arch = _elf_arch(p)
        machine = os.uname().machine
        cmd = [str(p)]
        if arch and machine.startswith("aarch64") and arch == "x86-64":
            q = shutil.which("qemu-x86_64") or shutil.which("qemu-x86_64-static")
            if q:
                cmd = [q, str(p)]
        self._toolv_cache[key] = cmd
        return cmd

    @property
    def platform(self):
        return Path(self.sdk) / "platforms"

    def android_jar(self, compile_sdk):
        cand = self.platform / compile_sdk / "android.jar"
        if cand.exists():
            return cand
        # 回落：挑版本号最大的 platform
        ps = [d for d in self.platform.iterdir() if d.is_dir()] if self.platform.exists() else []
        ps.sort(key=lambda d: d.name, reverse=True)
        for d in ps:
            j = d / "android.jar"
            if j.exists():
                return j
        die("找不到 android.jar")


# ─────────────────────────── 构建主流程 ───────────────────────────

class Builder:
    def __init__(self, root, cfg, force=False):
        self.root = Path(root)
        self.cfg = cfg
        self.force = force
        self.tc = Toolchain(cfg)
        self.out = self.root / cfg["outDir"]
        self.state = State(self.out / "state.json")
        self._compiler_jars = []
        self.daemon = None
        self.timer = Timer()

    # ---------- 路径 ----------
    def p(self, key):
        return self.root / self.cfg[key]

    def prepare(self):
        self.out.mkdir(parents=True, exist_ok=True)
        for d in ("classes", "dex", "gen", "res", "obj"):
            (self.out / d).mkdir(exist_ok=True)

    # ---------- 1. 资源编译 ----------
    def step_resources(self):
        """
        资源编译 + 链接，产出**基础 APK**（含资源表 + manifest，不含 dex）。

        aapt2 的产物有两种：compile 出的 .flat 包、link 出的 APK。link 只能吃 .flat，
        不能再吃自己产出的 APK —— 所以流程必须是「compile 一次 → link 出 base APK」，
        后面打包步骤只往这个 APK 里追加 dex / assets，不再重复 link。
        """
        name = "resources"
        res_dir = self.p("res")
        if not res_dir.exists():
            die(f"没有 res 目录：{res_dir}")

        res_files = walk(res_dir, {".xml", ".png", ".jpg", ".jpeg", ".webp", ".gif",
                                   ".ttf", ".otf", ".9.png"})
        # 库（AAR）的资源目录：classpath.txt 里 AAR 的 classes.jar 解在 <aar>/<id>/ 下，
        # 同目录的 res/ 就是它的资源。不合并这些，运行时一碰库的主题/样式就
        # Resources$NotFoundException 闪退。
        lib_res = self._lib_res_dirs()
        lib_files = [f for d in lib_res for f in walk(d, {".xml", ".png", ".jpg", ".jpeg",
                                                          ".webp", ".gif", ".ttf", ".otf"})]
        man = self.p("manifest")
        inputs = hash_files(res_files + lib_files + ([man] if man.exists() else []),
                            extra=f"{self.cfg['applicationId']}|{self.cfg['minSdk']}|{self.cfg['versionCode']}")

        base_apk = self.out / "res" / "base.apk"
        if not self.force and self.state.up_to_date(name, inputs) and base_apk.exists():
            ok(f"资源（未变，跳过 {len(res_files)} 个文件）")
            self.timer.mark("资源")
            return base_apk

        step(f"编译资源（{len(res_files)} 个文件 + {len(lib_res)} 个库）")
        # gen 里可能有上一轮生成的旧 R.java（包名集合会随依赖变化），必须清掉重生成。
        gen_dir = self.out / "gen"
        if gen_dir.exists():
            shutil.rmtree(gen_dir)
        flat_dir = self.out / "res" / "flat"
        if flat_dir.exists():
            shutil.rmtree(flat_dir)
        flat_dir.mkdir(parents=True)
        if base_apk.exists():
            base_apk.unlink()

        # compile：App 自己的 res + 每个库的 res 各编一遍，全部 flat 一起 link。
        run([*self.tc.toolv("aapt2"), "compile",
             "-o", str(flat_dir), "--dir", str(res_dir)],
            quiet=True, label="aapt2 compile（App）")
        # 注意：--dir 编译多个文件时 aapt2 产出的是**一个 zip**（不是目录），里面才是 .flat。
        # link 直接吃这种 zip（AGP 也是这么传的）。
        #
        # 每个库的 zip 单独按内容哈希缓存：库资源是静态的（依赖不变就一直不变），
        # 没必要每次重编那 32 个库（实测约占资源阶段的 80%）。
        lib_cache = self.out / "res" / "libcache"
        lib_cache.mkdir(parents=True, exist_ok=True)
        lib_zips = []
        reused = 0
        for d in lib_res:
            files = walk(d, {".xml", ".png", ".jpg", ".jpeg", ".webp", ".gif",
                             ".ttf", ".otf", ".9"})
            h = hash_files(files) if files else hashlib.sha256(str(d).encode()).hexdigest()[:24]
            z = lib_cache / f"{d.parent.name}-{h}.zip"
            if z.exists() and not self.force:
                reused += 1
            else:
                run([*self.tc.toolv("aapt2"), "compile",
                     "-o", str(z), "--dir", str(d)],
                    quiet=True, label=f"aapt2 compile（库 {d.parent.name}）")
            lib_zips.append(z)
        if reused:
            ok(f"库资源命中缓存 {reused}/{len(lib_res)}")

        # link：.flat + manifest → base APK；顺手生成 R.java 供源码引用。
        # 库的 R 类：AAR 代码里引用的是自己包名的 R（如 androidx.customview.poolingcontainer.R$id），
        # aapt2 只按 manifest 包名生成一份 R.java。--extra-packages 让它把**同一份资源表**
        # 再按每个库的包名各生成一份 R —— 缺了这个，运行时 ClassNotFoundException。
        gen = self.out / "gen"
        gen.mkdir(parents=True, exist_ok=True)
        flats = sorted(flat_dir.glob("*.flat")) + lib_zips
        if not flats:
            die("aapt2 compile 没有产出任何 .flat（res 目录里可能没有可编译资源）")
        lib_pkgs = self._lib_packages()
        # R.java 必须生成到源码实际所在的包（namespace）。变体包改了 applicationId 时，
        # manifest 的 package 是新包名，不指定 --custom-package 就会把 R 生成到新包下，
        # 而源码里写的是 `import com.wb.api.R`，编译直接找不到符号。
        r_pkg = self.cfg.get("namespace") or self.cfg["applicationId"]
        run([
            *self.tc.toolv("aapt2"), "link",
            "-o", str(base_apk),
            "-I", str(self.tc.android_jar(self.cfg["compileSdk"])),
            "--manifest", str(self._manifest_for_link()),
            "--java", str(gen),
            "--custom-package", r_pkg,
            "--auto-add-overlay",
            "--min-sdk-version", str(self.cfg["minSdk"]),
            "--target-sdk-version", str(self.cfg["targetSdk"]),
            "--version-code", str(self.cfg["versionCode"]),
            "--version-name", str(self.cfg["versionName"]),
        ] + [str(f) for f in flats], quiet=True, label="aapt2 link（资源）")

        # aapt2 的 --extra-packages 会把多个包名拼进同一个 package 声明（非法 Java），
        # 不能用。库 R 类自己生成：把 App 的 R.java（含全部资源 ID）复制到每个库的
        # 包路径下、改掉 package 行即可 —— ID 值来自同一份资源表，运行时完全一致。
        if lib_pkgs:
            app_pkg = self.cfg.get("namespace") or self.cfg["applicationId"]
            src_r = gen / app_pkg.replace(".", "/") / "R.java"
            if src_r.exists():
                body = src_r.read_text(encoding="utf-8")
                for pkg in lib_pkgs:
                    if pkg == app_pkg:
                        continue
                    dst = gen / pkg.replace(".", "/") / "R.java"
                    dst.parent.mkdir(parents=True, exist_ok=True)
                    # R.java 的 package 行前面可能有注释，不能用行首正则；直接按串替换。
                    dst.write_text(
                        body.replace(f"package {app_pkg};", f"package {pkg};", 1),
                        encoding="utf-8",
                    )

        self.state.set(name, inputs, [base_apk])
        self.timer.mark("资源")
        ok("资源编译完成")
        return base_apk

    def _manifest_for_link(self, res_compile_only=False):
        """
        aapt2 link 要求 <manifest package="...">，而新版 AGP 把包名写进 build.gradle 的
        namespace，manifest 里反而不带 package 属性。这里生成一份补上 package 的临时
        manifest 给 aapt2 用，原文件不动。
        """
        src = self.p("manifest")
        text = src.read_text(encoding="utf-8")
        pkg = self.cfg.get("applicationId") or self.cfg.get("namespace")
        if not pkg:
            die("bm.yaml 没配 applicationId，且 manifest 里也没有 package 属性")
        # android:name=".X" 按 manifest 的 package 解析。改 applicationId 做变体包时，
        # 组件类仍在原包名下，若留着相对名会指向不存在的类（ClassNotFoundException 闪退），
        # 必须按原包名展开成全限定名。
        orig_pkg = self.cfg.get("namespace") or ""
        if orig_pkg and orig_pkg != pkg:
            text = re.sub(r'android:name="\.([^"]*)"',
                          lambda m: f'android:name="{orig_pkg}.{m.group(1)}"', text)
        if re.search(r'<manifest[^>]*\spackage\s*=', text):
            if pkg in text and orig_pkg in ("", pkg):
                return src
        else:
            # 插在 <manifest 标签后面
            text = re.sub(r"<manifest\b", f'<manifest package="{pkg}"', text, count=1)
        dst = self.out / "obj" / "AndroidManifest.xml"
        dst.parent.mkdir(parents=True, exist_ok=True)
        dst.write_text(text, encoding="utf-8")
        return dst

    def _lib_packages(self):
        """从 AAR 解包目录里的 AndroidManifest.xml 读出各库的 package 名。"""
        pkgs = []
        for j in self._aar_staging_dirs():
            mf = j / "AndroidManifest.xml"
            if not mf.exists():
                continue
            m = re.search(rb'package="([^"]+)"', mf.read_bytes()[:4096])
            if m:
                pkg = m.group(1).decode()
                if pkg and pkg not in pkgs:
                    pkgs.append(pkg)
        return pkgs

    def _aar_staging_dirs(self):
        """classpath.txt 里 AAR 解包目录（classes.jar 的父目录）列表。"""
        out = []
        cp_file = self.out / "classpath.txt"
        if not cp_file.exists():
            return out
        for line in cp_file.read_text(encoding="utf-8").splitlines():
            j = Path(line.strip())
            if j.name == "classes.jar" and j.parent not in out:
                out.append(j.parent)
        return out

    def _lib_res_dirs(self):
        """从 classpath.txt 推出各 AAR 解包目录里的 res/（存在才有）。"""
        out = []
        cp_file = self.out / "classpath.txt"
        if not cp_file.exists():
            return out
        for line in cp_file.read_text(encoding="utf-8").splitlines():
            j = Path(line.strip())
            # AAR 解包路径形如 .../aar/<group_artifact>/classes.jar
            if j.name == "classes.jar" and j.parent.name != j.parent.parent.name:
                r = j.parent / "res"
                if r.is_dir() and r not in out:
                    out.append(r)
        return out

    # ---------- 2. Kotlin / Java 编译 ----------
    def _gen_build_config(self):
        """
        生成 BuildConfig.java。

        AGP 会按 build.gradle 的配置自动生成这个类（VERSION_NAME / VERSION_CODE /
        BUILD_TYPE 等），但 bm 不走 AGP，得自己写一份。只生成源码里真正会用到的
        那几个常量。
        """
        pkg = self.cfg.get("namespace") or self.cfg.get("applicationId")
        if not pkg:
            return
        d = self.out / "gen" / pkg.replace(".", "/")
        d.mkdir(parents=True, exist_ok=True)
        dbg = "true" if self.cfg.get("debug") else "false"
        body = f"""package {pkg};

public final class BuildConfig {{
  public static final boolean DEBUG = {dbg};
  public static final String APPLICATION_ID = "{pkg}";
  public static final String BUILD_TYPE = "{'debug' if self.cfg.get('debug') else 'release'}";
  public static final String FLAVOR = "";
  public static final int VERSION_CODE = {self.cfg['versionCode']};
  public static final String VERSION_NAME = "{self.cfg['versionName']}";
}}
"""
        f = d / "BuildConfig.java"
        if not f.exists() or f.read_text(encoding="utf-8") != body:
            f.write_text(body, encoding="utf-8")

    def step_compile(self, resources_flat):
        name = "compile"
        src = self.p("source")
        kt = walk(src, {".kt"})
        java = walk(src, {".java"})
        gen_r = self.out / "gen"
        gen_java = walk(gen_r, {".java"})
        self._gen_build_config()
        gen_java = walk(gen_r, {".java"})
        srcs = kt + java + gen_java
        if not srcs:
            die(f"{src} 下没有源码")

        classpath = self._classpath()
        compiler_args = (self._compose_plugin_args() if self.cfg.get("compose") else []) + self._serialization_plugin_args()
        tool_inputs = [Path(a.split("=", 1)[1]) for a in compiler_args if a.startswith("-Xplugin=")]
        inputs = hash_files(srcs + [Path(j) for j in classpath] + tool_inputs,
                            extra=json.dumps({"jvmTarget": "17", "plugins": compiler_args}, sort_keys=True))
        classes = self.out / "classes"
        if not self.force and self.state.up_to_date(name, inputs) and any(classes.glob("**/*.class")):
            ok(f"编译（未变，跳过 {len(srcs)} 个源文件）")
            self.timer.mark("编译")
            return classes

        final_classes = classes
        previous_record = self.state.get(name) or {}
        known_sources = previous_record.get("files") or {}
        current_sources = {str(p.resolve()) for p in kt}
        dependency_sig = hash_files([Path(j) for j in classpath] + tool_inputs)
        java_sig = hash_files(java + gen_java) if java or gen_java else ""
        current_decls = {str(p.resolve()): _kt_outline(p)[3] for p in kt}
        declarations_changed = current_decls != previous_record.get("decls", {})
        full_required = (self.force or not known_sources or declarations_changed or
                         bool(set(known_sources) - current_sources) or
                         java_sig != previous_record.get("java_sig", "") or
                         dependency_sig != previous_record.get("dependencies"))
        classes = self.out / "classes-pending"
        if classes.exists():
            shutil.rmtree(classes)
        if not full_required and final_classes.exists():
            shutil.copytree(final_classes, classes)
        else:
            classes.mkdir(parents=True)
        module_metadata = {p.relative_to(classes): p.read_bytes()
                           for p in walk(classes, {".kotlin_module"})} if not full_required else {}
        step(f"编译（Kotlin {len(kt)} / Java {len(java)} / 生成 {len(gen_java)}）")

        self._gen_build_config()
        # 生成的 Java 源（R.java / BuildConfig.java）必须先编成 class：
        # kotlinc 不读 .java 文件，Kotlin 里引用 BuildConfig 就只能靠 classpath 上的 class。
        gen_java = walk(self.out / "gen", {".java"})

        kotlinc = self._find_kotlinc()
        jvm_target = "17"
        cp = os.pathsep.join(str(c) for c in classpath)

        def compile_generated():
            if gen_java:
                run([
                    str(self.tc.java_home / "bin" / "javac"),
                    "-encoding", "UTF-8",
                    "-source", jvm_target, "-target", jvm_target,
                    "-classpath", cp,
                    "-d", str(classes),
                ] + [str(p) for p in gen_java], quiet=True, label="生成源编译（R / BuildConfig）")

        compile_generated()

        if kt:
            # 源码内容相同才复用，避免文件系统时间精度掩盖同秒编辑。
            prev_rec = self.state.get(name) or {}
            prev_files = prev_rec.get("files") or {}
            prev_decls = prev_rec.get("decls") or {}
            cur_files = {}
            changed = []
            for p in kt:
                try:
                    st = p.stat()
                except OSError:
                    continue
                # 键必须是稳定的绝对路径：bm 可能被 cd 进工程后跑（相对路径），
                # 也可能 -C 传绝对路径，两种形态的键对不上会让增量永远退化成全量。
                ap = p.resolve()
                sig = file_digest(p)
                cur_files[str(ap)] = sig
                old = prev_files.get(str(ap))
                if old != sig:
                    changed.append(p)
            dropped = [p for p in prev_files if p not in cur_files]
            # 生成的 Java 源（R / BuildConfig）每次都会重写，用存在性判会永远全量；
            # 只有内容真变了才影响 Kotlin 侧的符号可见性。
            gen_sig = hash_files(java + gen_java) if (java or gen_java) else ""
            java_changed = gen_sig != (prev_rec.get("java_sig") or "")
            self._java_sig = gen_sig

            dependency_sig = hash_files([Path(j) for j in classpath] + tool_inputs)
            dependencies_changed = dependency_sig != prev_rec.get("dependencies")
            if full_required:
                compile_set, is_full = list(kt), True
            elif not changed:
                compile_set, is_full = [], False
            else:
                compile_set, is_full = affected_sources(kt, changed, prev_decls)

            if not compile_set:
                ok("编译（Kotlin 无改动，跳过）")
            else:
                mode = "全量" if is_full else f"增量 {len(compile_set)}/{len(kt)}"
                step(f"编译（{mode}）")
                if is_full and not full_required:
                    shutil.rmtree(classes)
                    classes.mkdir()
                    compile_generated()
                # 注意：args 里不带 java 可执行文件与 -cp（那些是 daemon 自己的启动参数）。
                args = [
                    "-classpath", cp + os.pathsep + str(classes),
                    "-d", str(classes),
                    "-jvm-target", jvm_target,
                    "-nowarn",
                    "-no-stdlib", "-no-reflect",
                ]
                if self.cfg.get("compose"):
                    args += self._compose_plugin_args()
                args += self._serialization_plugin_args()
                args += [str(p) for p in compile_set]
                okc = self._kotlinc_compile(args, kotlinc, die_on_error=is_full)
                if not okc:
                    # 增量漏带了依赖（典型：internal 可见性、同包隐式引用）时不能把工程卡死。
                    # 全量重编一遍，保证“增量只是加速，不影响正确性”。
                    warn("增量编译失败，回退到全量重编")
                    shutil.rmtree(classes)
                    classes.mkdir()
                    compile_generated()
                    full_args = [
                        "-classpath", cp + os.pathsep + str(classes),
                        "-d", str(classes),
                        "-jvm-target", jvm_target,
                        "-nowarn",
                        "-no-stdlib", "-no-reflect",
                    ]
                    if self.cfg.get("compose"):
                        full_args += self._compose_plugin_args()
                    full_args += self._serialization_plugin_args()
                    full_args += [str(p) for p in kt]
                    self._kotlinc_compile(full_args, kotlinc)
                    is_full = True
                if not is_full:
                    # CLI 局部编译只写本批 package parts；声明不变时保留完整模块映射。
                    for relative, data in module_metadata.items():
                        (classes / relative).write_bytes(data)
            self._kt_files = cur_files
            self._kt_decls = current_decls

        if java:
            run([
                str(self.tc.java_home / "bin" / "javac"),
                "-encoding", "UTF-8",
                "-source", jvm_target, "-target", jvm_target,
                "-classpath", cp + os.pathsep + str(classes),
                "-d", str(classes),
            ] + [str(p) for p in java + gen_java], quiet=True, label="Java 编译")

        previous = self.out / "classes-previous"
        if previous.exists():
            shutil.rmtree(previous)
        if final_classes.exists():
            final_classes.replace(previous)
        try:
            classes.replace(final_classes)
        except OSError:
            if previous.exists():
                previous.replace(final_classes)
            raise
        classes = final_classes
        if previous.exists():
            shutil.rmtree(previous)
        self.state.set(name, inputs, [classes],
                       files=getattr(self, "_kt_files", None),
                       decls=getattr(self, "_kt_decls", None),
                       java_sig=getattr(self, "_java_sig", None))
        self.state.data[name]["dependencies"] = hash_files([Path(j) for j in classpath] + tool_inputs)
        self.timer.mark("编译")
        ok("编译完成")
        return classes

    # ---------- 3. dex ----------
    def step_dex(self, classes, resources_flat):
        if self.cfg.get("dexTool") == "bmdex":
            from bmdex.incremental import build_cached
            deps = [p for p in self._classpath() if not str(p).endswith("android.jar")]
            target = self.out / "dex" / "self"
            result = build_cached([classes, *deps], self.out / "dex-cache", target,
                                  min_sdk=self.cfg["minSdk"], buckets=int(self.cfg.get("dexBuckets", 32)))
            self.state.data["dex-self"] = result
            self.timer.mark("自研 DEX")
            ok(f"自研 DEX（生成 {result['built']} / 复用 {result['reused']} 片）")
            return target
        """
        分两段 dex：依赖单独一段、长期缓存；App 自己每次重做。

        为什么这样拆：
          * 依赖 jar（androidx / compose / miuix / okhttp…共 88 个）的 class 在两次
            构建之间是**完全不变的**，每次重新 d8 一遍纯属浪费（实测 79 秒）。
          * App 自己的 class 才是每次改代码会变的部分（通常几十到几百个 class，
            d8 只要几秒）。
        产物：dex/deps*.dex + dex/app*.dex，打包时一起进 APK（d8 会把它们命名为
        classes.dex / classes2.dex …，恰好符合 APK 的 dex 命名规则）。
        """
        dex_dir = self.out / "dex"
        dex_dir.mkdir(parents=True, exist_ok=True)
        d8 = self.tc.toolv("d8")
        cp = self._classpath()
        android_jar = str(self.tc.android_jar(self.cfg["compileSdk"]))
        dep_jars = [j for j in cp if not j.endswith("android.jar")]

        def run_d8(files, outdir, label):
            if outdir.exists():
                shutil.rmtree(outdir)
            outdir.mkdir(parents=True)
            cmd = list(d8) + ["--release", "--min-api", str(self.cfg["minSdk"]),
                              "--output", str(outdir), "--lib", android_jar]
            for j in cp:
                cmd += ["--classpath", str(j)]
            cmd += [str(f) for f in files]
            run(cmd, quiet=True, label=label)

        # ---- 依赖段：只有在依赖清单（jar 集合）变了才重做 ----
        dep_dir = dex_dir / "deps"
        dep_inputs = hash_files(dep_jars, extra=str(self.cfg["minSdk"]))
        if (os.environ.get("BM_REUSE_DEPS") == "1" and list(dep_dir.glob("*.dex"))) or (not self.force and self.state.up_to_date("dex-deps", dep_inputs) and list(dep_dir.glob("*.dex"))):
            ok(f"依赖 dex（命中缓存 {len(dep_jars)} 个 jar）")
        else:
            step(f"依赖 dex（{len(dep_jars)} 个 jar，仅依赖变化时才做）")
            t = time.time()
            run_d8(dep_jars, dep_dir, f"d8 依赖（{len(dep_jars)} jar）")
            for f in dep_dir.glob("*.dex"):
                # 统一改名，避免与 App dex 的编号冲突
                pass
            self.state.set("dex-deps", dep_inputs, [dep_dir])
            ok(f"依赖 dex 完成（{time.time() - t:.1f}s，{len(list(dep_dir.glob('*.dex')))} 个）")

        # ---- App 段：每次有 class 变化就重做 ----
        class_files = list(Path(classes).rglob("*.class"))
        app_dir = dex_dir / "app"
        # bmdex 生成器源码必须参与 hash：否则改了生成器（如寄存器布局修复），
        # 缓存照样命中「未变」，产物里仍是上一次的 dex，表现为「改了代码但闪退不变」。
        bmdex_src = sorted((Path(__file__).parent / "bmdex").glob("*.py"))
        app_inputs = hash_files(class_files + bmdex_src,
                                extra=str(self.cfg.get("minify")) +
                                str(self.cfg.get("dexTool", "auto")))
        if not self.force and self.state.up_to_date("dex-app", app_inputs) and list(app_dir.glob("*.dex")):
            ok(f"App dex（未变，跳过 {len(class_files)} class）")
        else:
            step(f"App dex（{len(class_files)} 个 class）")
            if app_dir.exists():
                shutil.rmtree(app_dir)
            app_dir.mkdir(parents=True)
            used_bmdex = self._dex_app_bmdex(classes, class_files, app_dir)
            if not used_bmdex:
                run_d8(class_files, app_dir, f"d8 App（{len(class_files)} class）")
            self.state.set("dex-app", app_inputs, [app_dir])
            ok(f"App dex 完成（{len(list(app_dir.glob('*.dex')))} 个）")

        # ---- 合并成一份有序清单，打包时按顺序写进 APK ----
        merged = dex_dir / "merged"
        if merged.exists():
            shutil.rmtree(merged)
        merged.mkdir(parents=True)
        idx = 0
        def _dex_num(p):
            """classes.dex → 1，classesN.dex → N：按数字排，否则 classes10 会排在 classes2 前面。"""
            m = re.match(r"classes(\d*)\.dex$", p.name)
            return int(m.group(1)) if m and m.group(1) else 1
        for src in (dep_dir, app_dir):
            for f in sorted(Path(src).glob("*.dex"), key=_dex_num):
                dst = merged / f"classes{'' if idx == 0 else idx + 1}.dex"
                shutil.copy2(f, dst)
                idx += 1
        self.timer.mark("dex")
        ok(f"dex 合计 {idx} 个（依赖 + App）")
        return merged

    def _dex_app_bmdex(self, classes, class_files, app_dir):
        """用自研 bmdex 出 App 段 dex；不可用时返回 False 让调用方回退 d8。

    只交「整类可翻译」的类：同一 class 里真实翻译与桩混写时 d8 会报
    IndexOutOfBoundsException（根因未定位），所以按类整组划分——
    能翻译的整类给 bmdex，其余 class 文件整批交官方 d8。
    """
        # dexTool 取值：d8 = 全部走官方 d8；bmdex = 只用自研（装不上就直接失败，
        # 不默默混 d8，否则根本不知道自研那条路到底能不能跑）；auto = 能翻译的走
        # 自研、其余交 d8。
        if self.cfg.get("dexTool", "auto") == "d8":
            return False
        try:
            sys.path.insert(0, str(Path(__file__).resolve().parent))
            from bmdex import assemble as bmdex_asm
        except Exception as e:  # noqa: BLE001
            warn(f"bmdex 不可用，改用官方 d8：{e}")
            return False

        try:
            _t = time.time()
            print(f"  [bmdex] 分类中（{len(class_files)} 个 class）…", flush=True)
            good, stats = bmdex_asm.classify_translatable([str(classes)])
            print(f"  [bmdex] 分类 {time.time() - _t:.1f}s 可翻译 {len(good)} 个", flush=True)
        except Exception as e:  # noqa: BLE001
            warn(f"bmdex 分类失败，改用官方 d8：{e}")
            return False
        if not good:
            return False

        # 按类拆分 class 文件
        good_files, rest_files = [], []
        for f in class_files:
            internal = str(Path(f).relative_to(classes).with_suffix(""))
            (good_files if internal in good else rest_files).append(f)
        if not good_files:
            return False

        # 预剔除：体积/indy 过大的类不进 bmdex，直接交 d8。
        #
        # 关键：这个剔除必须在调用 build() **之前**完成，并且要真的从 good 里删掉。
        # build() 只认 only_classes，它内部的预剔除只影响自己写出的 dex，
        # 不会回头改 good。
        # 曾因此让 Gateway/LoginWebActivity 同时出现在 bmdex 的 dex 与 d8 的 dex 里，
        # 重复类定义 → ART 加载失败闪退（已解包实测确认 classes3 与 classes4 各一份）。
        try:
            from bmdex.assemble import _would_drop
        except Exception:  # noqa: BLE001
            _would_drop = None
        if _would_drop is not None:
            pre_drop = {c.name for c in stats["parsed"] if _would_drop(c)}
            if pre_drop:
                moved = []
                kept = []
                for f in good_files:
                    internal = str(Path(f).relative_to(classes).with_suffix(""))
                    if internal in pre_drop:
                        moved.append(f)
                    else:
                        kept.append(f)
                good_files = kept
                rest_files.extend(moved)
                good = {g for g in good if g not in pre_drop}
                ok(f"  预剔除 {len(moved)} 个巨大类，交 d8 处理")

        bm_dex = app_dir / "classes.dex"
        try:
            _t = time.time()
            print(f"  [bmdex] 出包中（{len(good_files)} 个文件）…", flush=True)
            r = bmdex_asm.build([str(classes)], str(bm_dex), only_classes=good,
                                parsed=stats["parsed"])
            print(f"  [bmdex] 出包 {time.time() - _t:.1f}s", flush=True)
        except Exception as e:  # noqa: BLE001
            warn(f"bmdex 出包失败，整段改用官方 d8：{e}")
            bm_dex.unlink(missing_ok=True)
            return False
        ok(f"自研 bmdex: {r['classes']} class / {r['methods_ok']} 方法 / "
           f"{r['size'] / 1024:.0f} KB（回退 d8 {stats['fallback']} 个类）")

        # bmdex 因体积/indy 过大剔出的类必须转交 d8，否则那批类凭空消失、装机一启就闪退。
        # 但同时也必须从 good_files 里移除：build() 收到的是 only_classes=good（全集），
        # 它内部的预剔除只影响它自己写出的 dex，不会回头改 good。
        # 曾因此让 Gateway/LoginWebActivity 同时出现在 bmdex 的 classes3.dex 与
        # d8 的 classes4.dex 里，重复类定义 → ART 加载失败闪退。
        if r.get("excluded"):
            big = set(r["excluded"])
            moved = []
            kept = []
            for f in good_files:
                internal = str(Path(f).relative_to(classes).with_suffix(""))
                if internal in big:
                    moved.append(f)
                else:
                    kept.append(f)
            good_files = kept
            rest_files.extend(moved)
            ok(f"  bmdex 剔出 {len(moved)} 个超大类，交 d8 处理")

        if rest_files:
            rest_dir = app_dir / "rest"
            rest_dir.mkdir(parents=True, exist_ok=True)
            self._run_d8_files(rest_files, rest_dir)
            # APK 里的 dex 必须是 classes.dex / classes2.dex / classes3.dex 连续编号，
            # 其余名字系统直接忽略（曾写成 classes_rest.dex，导致 App 类丢失、一启就闪退）。
            # d8 自己已经按 classes*.dex 编号输出，但会和 bmdex 的 classes.dex 撞名，
            # 所以整体往后顺延。
            existing = 1 if bm_dex.exists() else 0
            rest_dexes = sorted(rest_dir.glob("classes*.dex"))
            for i, f in enumerate(rest_dexes):
                n = existing + i + 1
                dst = app_dir / ("classes.dex" if n == 1 else f"classes{n}.dex")
                shutil.move(str(f), str(dst))
            shutil.rmtree(rest_dir, ignore_errors=True)
        return True

    def _run_d8_files(self, files, outdir):
        d8 = self.tc.toolv("d8")
        cp = self._classpath()
        android_jar = str(self.tc.android_jar(self.cfg["compileSdk"]))
        cmd = list(d8) + ["--release", "--min-api", str(self.cfg["minSdk"]),
                          "--output", str(outdir), "--lib", android_jar]
        for j in cp:
            cmd += ["--classpath", str(j)]
        cmd += [str(f) for f in files]
        run(cmd, quiet=True, label=f"d8 App（{len(files)} class）")

    # ---------- 4. 打包 ----------
    def step_package(self, base_apk, dex_dir, classes):
        """
        把 dex / assets / jniLibs 追加进资源步骤产出的 base APK。

        不做二次 aapt2 link：资源表已经在 base APK 里了，再 link 一遍既慢又会报
        「.ap_ 不是合法输入」。直接用 zip 追加才是标准做法（APK 就是个 zip）。
        """
        name = "package"
        unsigned = self.out / "app-unsigned.apk"
        inputs = hash_files(
            [base_apk] + sorted(Path(dex_dir).glob("*.dex")) + walk(self.p("assets")) + walk(self.p("jniLibs"), {".so"}),
            extra=str(self.cfg["applicationId"]),
        )
        if not self.force and self.state.up_to_date(name, inputs) and unsigned.exists():
            ok("打包（未变，跳过）")
            self.timer.mark("打包")
            return unsigned

        step("打包 APK")
        shutil.copy2(base_apk, unsigned)
        self._add_zip_entries(unsigned, dex_dir)
        self.state.set(name, inputs, [unsigned])
        self.timer.mark("打包")
        ok("打包完成")
        return unsigned

    def _add_zip_entries(self, apk, dex_dir=None):
        import zipfile
        assets = self.p("assets")
        jni = self.p("jniLibs")
        with zipfile.ZipFile(apk, "a", zipfile.ZIP_DEFLATED) as z:
            existing = set(z.namelist())
            # dex 必须放在根目录（classes.dex / classes2.dex …），d8 的输出名已经是这个格式
            if dex_dir:
                for f in sorted(Path(dex_dir).glob("*.dex")):
                    if f.name not in existing:
                        z.write(f, f.name)
            for f in walk(assets):
                arc = "assets/" + str(f.relative_to(assets))
                if arc not in existing:
                    z.write(f, arc)
            for f in walk(jni, {".so"}):
                arc = "lib/" + str(f.relative_to(jni))
                if arc not in existing:
                    z.write(f, arc)

    # ---------- 5. 对齐 + 签名 ----------
    def step_sign(self, unsigned):
        name = "sign"
        cfg = self.cfg
        signed = self.out / "app-release.apk"
        creds = find_local_props(self.root)
        ks = cfg.get("keystore") or creds.get("RELEASE_STORE_FILE", "")
        if not ks:
            warn("未配置签名，产出未签名包")
            shutil.copy2(unsigned, signed)
            self.timer.mark("签名")
            return signed
        ks_path = Path(ks)
        if not ks_path.is_absolute():
            ks_path = self.root / ks_path
        if not ks_path.exists():
            die(f"keystore 不存在：{ks_path}")
        sp = cfg.get("storePassword") or creds.get("RELEASE_STORE_PASSWORD", "")
        ka = cfg.get("keyAlias") or creds.get("RELEASE_KEY_ALIAS", "")
        kp = cfg.get("keyPassword") or creds.get("RELEASE_KEY_PASSWORD", sp)

        inputs = hash_files([unsigned, ks_path, Path(__file__).with_name("bmsign.py")],
                            extra=json.dumps({"alias": ka, "minSdk": self.cfg["minSdk"],
                                              "selfSign": self.cfg.get("selfSign", True)}, sort_keys=True))
        if not self.force and self.state.up_to_date(name, inputs) and signed.exists():
            ok("签名（未变，跳过）")
            self.timer.mark("签名")
            return signed

        step("对齐 + 签名")
        signed_by_self = self._sign_self(unsigned, ks_path, sp, ka, kp, signed)
        if not signed_by_self:
            aligned = self.out / "app-aligned.apk"
            run([*self.tc.toolv("zipalign"), "-p", "-f", "4", str(unsigned), str(aligned)], quiet=True)
            run([
                *self.tc.toolv("apksigner"), "sign",
                "--ks", str(ks_path),
                "--ks-pass", f"pass:{sp}",
                "--ks-key-alias", ka,
                "--key-pass", f"pass:{kp}",
                "--out", str(signed),
                str(aligned),
            ], quiet=True)
        self.state.set(name, inputs, [signed])
        self.timer.mark("签名")
        ok("签名完成")
        return signed

    def _sign_self(self, unsigned, ks_path, sp, ka, kp, signed):
        if self.cfg.get("selfSign", True) is False:
            return False
        from bmsign import sign_apk_file
        if kp != sp:
            die("自研签名暂不支持独立 keyPassword")
        tmp = self.out / "app-selfsign.apk"
        shutil.copy2(unsigned, tmp)
        try:
            sign_apk_file(str(tmp), str(ks_path), sp, min_sdk=self.cfg["minSdk"], alias=ka or None)
        except Exception:
            tmp.unlink(missing_ok=True)
            raise
        tmp.replace(signed)
        return True

    # ---------- 辅助 ----------
    def _classpath(self):
        """工程依赖的 jar：本地 libs + Gradle 已解析好的运行时 classpath。"""
        jars = []
        libs = self.p("libs")
        if libs.exists():
            jars += [str(p) for p in libs.glob("*.jar")]
        cp_file = self.out / "classpath.txt"
        if cp_file.exists():
            for line in cp_file.read_text(encoding="utf-8").splitlines():
                line = line.strip()
                if line and Path(line).exists():
                    jars.append(line)
        jars.append(str(self.tc.android_jar(self.cfg["compileSdk"])))
        return jars

    def _kotlinc_compile(self, args, kotlinc_cmd, die_on_error=True):
        """
        编译 Kotlin：优先走常驻 daemon，失败或未开时回落到一次性进程。

        daemon 的价值只在「第二次及以后」：它把 JVM 启动 + 编译器类加载 + 内置符号库
        解析（实测 5.3 秒）摊一次就再也不付。回退路径保证 daemon 挂了构建照样能出。

        die_on_error=False 时返回 bool：增量编译靠它判断“是不是漏带了依赖文件”，
        失败了能重试全量而不是直接中止构建。
        """
        # 编译器 jar 集合由 _find_kotlinc 填充；daemon 路径也要它，先确保已探测。
        if not self._compiler_jars:
            self._ensure_compiler_jars()
        diagnostic = self.out / ("kotlin-full.log" if die_on_error else "kotlin-incremental.log")
        if self.cfg.get("daemon", True) and self._compiler_jars:
            try:
                if self.daemon is None:
                    java_bin = str(self.tc.java_home / "bin" / "java")
                    # 编译器自身的 classpath 里也要有 stdlib —— 否则 -no-stdlib 后
                    # 内置声明（kotlin.Int 等）解析不到。
                    self.daemon = KotlinDaemon(
                        {"java": java_bin, "classpath": self._compiler_jars, "jvm_args": self._jvm_args()}, 
                        workdir=self.out,
                    )
                self.daemon.ensure()
                code, out = self.daemon.compile(args, self.root)
                diagnostic.write_text(out, encoding="utf-8")
                if code != 0:
                    if out:
                        log(out[-3000:])
                    if not die_on_error:
                        return False
                    die(f"Kotlin 编译 失败（daemon，退出码 {code}）")
                return True
            except SystemExit:
                raise
            except Exception as e:
                warn(f"常驻编译不可用（{e}），本次回落到一次性进程")

        p = run(kotlinc_cmd + args, quiet=True, label="Kotlin 编译", check=False)
        diagnostic.write_text(p.stdout or "", encoding="utf-8")
        if p.returncode != 0:
            log((p.stdout or "")[-3000:])
            if die_on_error:
                die(f"Kotlin 编译失败（退出码 {p.returncode}，完整日志 {diagnostic}）")
        return p.returncode == 0

    def _jvm_args(self):
        heap = int(self.cfg.get("heapMiB", 2048))
        cpus = min(2, len(os.sched_getaffinity(0)))
        available = int(next(line.split()[1] for line in Path("/proc/meminfo").read_text().splitlines()
                             if line.startswith("MemAvailable:"))) // 1024
        if available < heap + 512:
            die(f"可用内存 {available}MiB，不足以启动 {heap}MiB 编译堆及 512MiB 余量")
        return [f"-Xmx{heap}m", "-XX:+UseSerialGC", f"-XX:ActiveProcessorCount={cpus}"]

    def _find_kotlinc(self):
        """
        返回能以 `kotlinc <args>` 方式调用的命令前缀列表。

        优先用独立安装的 kotlinc；没有就从 Gradle 缓存里拿 kotlin-compiler-embeddable
        的 jar，用 java 直接跑它的主类 —— 等价于官方 kotlinc，只是少一层 shell 包装。
        返回的是 **list**，调用方要 `run(self.kotlinc_cmd + args)`。
        """
        k = shutil.which("kotlinc")
        if k:
            return [k]
        self._ensure_compiler_jars()
        if not self._compiler_jars:
            die("找不到 Kotlin 编译器（既没有 kotlinc，也没在 Gradle 缓存里找到 kotlin-compiler-embeddable）")
        cp = os.pathsep.join(self._compiler_jars)
        return [
            str(self.tc.java_home / "bin" / "java"),
            *self._jvm_args(),
            "-cp", cp,
            "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
        ]

    def _ensure_compiler_jars(self):
        """从 Gradle 依赖缓存里凑齐编译器运行时（embeddable + stdlib + reflect + script-runtime）。"""
        self._compiler_jars = []
        base = Path.home() / ".gradle/caches/modules-2/files-2.1/org.jetbrains.kotlin"
        if not base.exists():
            return

        def newest(prefix, exclude=()):
            """取 artifact 名以 prefix 开头、版本号最大的那个 jar（跨所有 group 扫）。"""
            roots = [base, Path.home() / ".gradle/caches/modules-2/files-2.1"]
            best = None
            seen = set()
            for root in roots:
                if not root.exists():
                    continue
                for group in root.iterdir():
                    if not group.is_dir() or str(group) in seen:
                        continue
                    seen.add(str(group))
                    if root != base:
                        # 第二层：group/artifact
                        arts = [d for d in group.iterdir() if d.is_dir()]
                    else:
                        arts = [group]
                    for art in arts:
                        if not art.name.startswith(prefix) or art.name in exclude:
                            continue
                        for v in art.iterdir():
                            if not v.is_dir():
                                continue
                            for f in v.rglob("*.jar"):
                                if f.name.endswith(("-sources.jar", "-javadoc.jar")):
                                    continue
                                key = _vkey(v.name)
                                if best is None or key > best[0]:
                                    best = (key, f)
            return best[1] if best else None

        # 顺序无所谓，classpath 里都在就行；compiler 必须在。
        # 协程和 trove4j 是 kotlin-compiler-embeddable 的运行时依赖（embeddable 只把
        # 编译器自己打进去，这几项要另外给，否则启动时 ClassNotFoundException）。
        # 编译器版本决定 stdlib 的可用版本：stdlib 只取编译器自身能读的 metadata。
        # Gradle 缓存里常并存 2.2/2.3/2.4 多个 stdlib，取「版本最大」会拿到 2.4 的 stdlib
        # 配 2.2 的编译器，编译时直接报 "compiled with an incompatible version of Kotlin"。
        compiler_jar = newest("kotlin-compiler-embeddable")
        compiler_ver = ""
        if compiler_jar:
            for part in Path(compiler_jar).parts:
                if _vkey(part) is not None and part[:1].isdigit():
                    compiler_ver = part
        major = ""
        if compiler_ver:
            nums = compiler_ver.split(".")
            major = ".".join(nums[:2])

        def newest_matching(prefix, allowed_major):
            """版本上限约束下的最大版本：同 major 优先，找不到再退回 newest。"""
            if not allowed_major:
                return newest(prefix)
            best = None
            roots = [base, Path.home() / ".gradle/caches/modules-2/files-2.1"]
            seen = set()
            for root in roots:
                if not root.exists():
                    continue
                for group in root.iterdir():
                    if not group.is_dir() or str(group) in seen:
                        continue
                    seen.add(str(group))
                    arts = [group] if root == base else [d for d in group.iterdir() if d.is_dir()]
                    for art in arts:
                        if not art.name.startswith(prefix) or art.name != prefix:
                            continue
                        for v in art.iterdir():
                            if not v.is_dir():
                                continue
                            if not v.name.startswith(allowed_major + ".") and v.name != allowed_major:
                                continue
                            for f in v.rglob("*.jar"):
                                if f.name.endswith(("-sources.jar", "-javadoc.jar")):
                                    continue
                                best = f
            return best or newest(prefix)

        for pat in ("kotlin-compiler-embeddable", "kotlin-stdlib", "kotlin-reflect",
                    "kotlin-script-runtime", "kotlin-daemon-embeddable",
                    "kotlinx-coroutines-core-jvm"):
            j = newest_matching(pat, major) if pat.startswith("kotlin-") else newest(pat)
            if j:
                self._compiler_jars.append(str(j))
        # trove4j 在另一个 group 下（org.jetbrains.intellij.deps）
        trove = None
        for base2 in (Path.home() / ".gradle/caches/modules-2/files-2.1/org.jetbrains.intellij.deps/trove4j",):
            if base2.exists():
                for v in base2.iterdir():
                    if v.is_dir():
                        for f in v.rglob("*.jar"):
                            if not f.name.endswith(("-sources.jar", "-javadoc.jar")):
                                trove = f
                                break
                    if trove:
                        break
        if trove:
            self._compiler_jars.append(str(trove))

        # org.jetbrains:annotations（编译器代码生成阶段要引用 @NotNull）
        ann = Path.home() / ".gradle/caches/modules-2/files-2.1/org.jetbrains/annotations"
        if ann.exists():
            best = None
            for v in ann.iterdir():
                if not v.is_dir():
                    continue
                for f in v.rglob("*.jar"):
                    if f.name.endswith(("-sources.jar", "-javadoc.jar")):
                        continue
                    key = _vkey(v.name)
                    if best is None or key > best[0]:
                        best = (key, f)
            if best:
                self._compiler_jars.append(str(best[1]))

    def _compose_plugin_args(self):
        """@Composable 的变换只能由官方编译器插件完成，所以 Compose 工程必须挂这个插件。"""
        if not self.cfg.get("compose"):
            return []
        jar = self._plugin_jar("kotlin-compose-compiler-plugin-embeddable", "compose-plugin.txt")
        if not jar:
            warn("启用了 compose 但找不到 Compose 编译器插件，@Composable 会编译失败")
            return []
        return [f"-Xplugin={jar}"]

    def _serialization_plugin_args(self):
        """kotlinx.serialization：@Serializable 的 serializer() 由这个插件生成。"""
        if not self.cfg.get("serialization", True):
            return []
        jar = self._plugin_jar("kotlin-serialization-compiler-plugin-embeddable", None)
        return [f"-Xplugin={jar}"] if jar else []

    def _plugin_jar(self, artifact, hint_file):
        """找一个编译器插件 jar：先看导出的提示文件，没有就扫 Gradle 缓存取最高版本。"""
        if hint_file:
            pj = self.out / hint_file
            if pj.exists():
                j = pj.read_text(encoding="utf-8").strip()
                if j and Path(j).exists():
                    return j
        base = Path.home() / f".gradle/caches/modules-2/files-2.1/org.jetbrains.kotlin/{artifact}"
        if not base.exists():
            return ""
        best = None
        for v in base.iterdir():
            if not v.is_dir():
                continue
            for f in v.rglob("*.jar"):
                if f.name.endswith(("-sources.jar", "-javadoc.jar")):
                    continue
                key = _vkey(v.name)
                if best is None or key > best[0]:
                    best = (key, f)
        return str(best[1]) if best else ""

    # ---------- 入口 ----------
    def build(self):
        t_start = time.time()
        log(color(C_BOLD, f"bm {VERSION} · {self.root.name}"))
        self.prepare()

        man = self.p("manifest")
        if not man.exists():
            die(f"找不到 AndroidManifest.xml：{man}")

        flat = self.step_resources()
        self.step_compile(flat)
        classes = self.out / "classes"
        dex = self.step_dex(classes, flat)
        unsigned = self.step_package(flat, dex, classes)
        signed = self.step_sign(unsigned)

        self.state.save()
        log("")
        size = signed.stat().st_size / 1024 / 1024
        ok(f"产物 {signed}  ({size:.2f} MB)")
        log(color(C_DIM, f"   总耗时 {time.time() - t_start:.1f}s"))
        self.timer.report()
        return signed


# ─────────────────────────── 命令 ───────────────────────────

def cmd_build(args):
    root = Path(args.dir).resolve()
    if args.source_config:
        from phone_limits import apply, lock
        from tools.build_aicode_source import build_aicode_source
        config_path = Path(args.source_config)
        if not config_path.is_absolute():
            config_path = root / config_path
        from tools.aicode_source_config import load_source_config
        source_config = load_source_config(config_path)
        output = root / source_config.get("out_dir", "build/bm-source")
        limits = apply()
        log(f"BM源码构建：CPU {limits['cpus']}，nice +{limits['nice']}，DEX worker={limits.get('workers', 1)}")
        with lock(output):
            return build_aicode_source(root, output, config_path=config_path, full=args.full,
                                       offline=args.offline,
                                       refresh_dependencies=args.refresh_dependencies,
                                       verify_art=not args.defer_art)
    cfg = load_cfg(root)
    from phone_limits import apply, lock
    limits = apply()
    log(f"本机构建：CPU {limits['cpus']}，nice +{limits['nice']}，顺序执行")
    with lock(root / cfg["outDir"]):
        b = Builder(root, cfg, force=args.full)
        b.build()
    return 0


def cmd_agent(args):
    from tools.build_agent import build_agent
    return build_agent(Path(args.dir).resolve(), args.variant, args.dry_run, args.classes_only)


def cmd_agent_package(args):
    from bmdex.incremental import _source_hash
    from bmsign import align_zip, load_key, sign_apk, sign_v1
    from phone_limits import apply, lock
    from tools.package_agent import package_agent
    from tools.build_agent import baseline_fingerprint

    root = Path(args.dir).resolve()
    output = root / "build/bm-agent" / args.variant
    apply()
    with lock(output):
        baseline = json.loads((output / "report.json").read_bytes())
        engine = _source_hash()
        if (baseline.get("status") != "passed" or baseline.get("classes_only") or
                baseline.get("backend_sha256") != engine):
            raise RuntimeError("先完成当前后端版本的完整 Agent DEX 独立测试")
        if baseline.get("baseline_sha256") != baseline_fingerprint(root, args.variant):
            raise RuntimeError("Agent 编译或资源基线与 DEX 报告不一致")
        dex_files = baseline["result"]["dex_files"]
        details = baseline["result"]["shard_details"]
        if len(dex_files) != len(details):
            raise RuntimeError("DEX 报告的分片清单不一致")
        expected = {Path(path).name: detail["sha256"] for path, detail in zip(dex_files, details)}
        if {path.name for path in (output / "dex").glob("*.dex")} != set(expected):
            raise RuntimeError("DEX 目录与构建报告不一致")
        for path in dex_files:
            if Path(path).resolve().parent != (output / "dex").resolve() or file_digest(Path(path)) != expected[Path(path).name]:
                raise RuntimeError("DEX 内容与构建报告不一致")
        signing = root / "app/keystore.properties"
        properties = {}
        for line in signing.read_text().splitlines():
            if line.strip() and not line.lstrip().startswith(("#", "!")) and "=" in line:
                key, value = line.split("=", 1)
                properties[key.strip()] = value.strip()
        keystore = root / "app" / properties["storeFile"]
        if properties.get("keyPassword", properties["storePassword"]) != properties["storePassword"]:
            raise RuntimeError("当前 PKCS#12 签名入口要求私钥口令与存储口令一致")
        key, certificate = load_key(keystore, properties["storePassword"], properties["keyAlias"])
        destination = output / "packages" / f"aicode-{baseline['version']}-bmdex-{engine[:12]}.apk"
        if destination.exists():
            raise RuntimeError(f"独立测试 APK 已存在：{destination}")
        destination.parent.mkdir(parents=True, exist_ok=True)
        started = time.monotonic()
        with tempfile.TemporaryDirectory(prefix=".agent-sign-", dir=destination.parent) as temporary:
            staged = Path(temporary) / "agent.apk"
            result = package_agent(root, args.variant, output / "dex", staged)
            if {entry["name"]: entry["sha256"] for entry in result["dex_info"]} != expected:
                raise RuntimeError("封装的 DEX 与构建报告不一致")
            sign_v1(staged, key, certificate)
            align_zip(staged, staged)
            sign_apk(staged, key, certificate, min_sdk=baseline["result"]["min_sdk"])
            if _source_hash() != engine:
                raise RuntimeError("DEX 后端源码在封装期间发生变化")
            if baseline_fingerprint(root, args.variant) != baseline["baseline_sha256"]:
                raise RuntimeError("Agent 编译或资源基线在封装期间发生变化")
            staged.replace(destination)
        result.pop("unsigned_apk")
        result.update(apk=str(destination), signed=True, install=False, backend_sha256=engine,
                      source_mode="compiled-baseline", source_freshness=baseline["source_freshness"],
                      baseline_sha256=baseline["baseline_sha256"],
                      certificate_sha256=hashlib.sha256(certificate).hexdigest(),
                      apk_sha256=file_digest(destination), elapsed=time.monotonic() - started)
        report = output / "package.json"
        pending = report.with_suffix(".pending")
        pending.write_text(json.dumps(result, ensure_ascii=False, indent=2))
        pending.replace(report)
        print(json.dumps({k: v for k, v in result.items() if k not in ("dex_info", "dex_files")},
                         ensure_ascii=False, indent=2), flush=True)
    return 0


def cmd_install(args):
    root = Path(args.dir).resolve()
    cfg = load_cfg(root)
    b = Builder(root, cfg, force=args.full)
    apk = b.build()
    pkg = cfg["applicationId"]
    adb = args.adb
    step(f"装机 {pkg}")
    run([adb, "push", str(apk), "/data/local/tmp/bm_new.apk"], quiet=True)
    out = run([adb, "shell", f'su -c "pm install -r /data/local/tmp/bm_new.apk"'], quiet=True).stdout or ""
    if "Success" not in out:
        die(f"安装失败：{out.strip()[-300:]}")
    ok("安装成功")
    if not args.no_launch:
        run([adb, "shell", f"am force-stop {pkg}; sleep 1; am start -n {pkg}/.MainActivity"], quiet=True)
        ok("已启动")
    return 0


def cmd_clean(args):
    root = Path(args.dir).resolve()
    cfg = load_cfg(root)
    out = root / cfg["outDir"]
    if out.exists():
        shutil.rmtree(out)
        ok(f"已清理 {out}")
    return 0


def cmd_state(args):
    root = Path(args.dir).resolve()
    cfg = load_cfg(root)
    st = State(root / cfg["outDir"] / "state.json")
    if not st.data:
        log("（还没有状态记录，先跑一次 bm build）")
        return 0
    for k, v in st.data.items():
        log(f"{color(C_BOLD, k)}")
        log(f"  inputs  {v['inputs']}")
        log(f"  outputs {len(v['outputs'])} 项")
        for o in v["outputs"][:3]:
            mark = "✓" if Path(o).exists() else "✗"
            log(f"    {mark} {o}")
    return 0


def cmd_init(args):
    root = Path(args.dir).resolve()
    f = root / "bm.yaml"
    if f.exists() and not args.force:
        die(f"{f} 已存在（加 --force 覆盖）")
    tmpl = """# bm 构建器配置
name: {name}
applicationId: {pkg}
source: app/src/main/java
res: app/src/main/res
assets: app/src/main/assets
manifest: app/src/main/AndroidManifest.xml
compileSdk: android-37
minSdk: 32
targetSdk: 37
versionCode: 1
versionName: "1.0"
compose: true
minify: false
# dexTool: auto = 能整类翻译的类走自研 bmdex，其余回退 d8；d8 = 全部走官方 d8
dexTool: auto
# selfSign: true = 用自研 bmsign 对齐+签名；false = 用官方 zipalign+apksigner
selfSign: true
outDir: build/bm
""".format(name=root.name, pkg=_guess_pkg(root))
    f.write_text(tmpl, encoding="utf-8")
    ok(f"已生成 {f}")
    return 0


def _guess_pkg(root):
    m = root / "app/src/main/AndroidManifest.xml"
    if m.exists():
        t = m.read_text(encoding="utf-8", errors="ignore")
        mm = re.search(r'package="([^"]+)"', t)
        if mm:
            return mm.group(1)
    return "com.example.app"


def main():
    ap = argparse.ArgumentParser(prog="bm", description="自研 Android 构建器")
    ap.add_argument("-C", "--dir", default=".", help="工程根目录（默认当前目录）")
    ap.add_argument("-V", "--version", action="version", version=f"bm {VERSION}")
    sub = ap.add_subparsers(dest="cmd")

    p = sub.add_parser("agent", help="从当前 Agent 编译基线构建自研 DEX")
    p.add_argument("--variant", default="armsoloBeta")
    p.add_argument("--dry-run", action="store_true")
    p.add_argument("--classes-only", action="store_true", help="仅验收 App 变换后的类")
    p.set_defaults(func=cmd_agent)

    p = sub.add_parser("agent-package", help="用通过检查的 Agent DEX 封装独立签名测试 APK")
    p.add_argument("--variant", default="armsoloBeta")
    p.set_defaults(func=cmd_agent_package)

    p = sub.add_parser("build", help="构建")
    p.add_argument("--full", action="store_true", help="忽略缓存全量重建")
    p.add_argument("--source-config", help="显式选择 BM 源码构建合同 JSON（无回退到 Gradle 基线）")
    p.add_argument("--offline", action="store_true", help="仅使用精确依赖锁与本地缓存")
    p.add_argument("--refresh-dependencies", action="store_true", help="显式刷新依赖锁（需联网或已有缓存）")
    p.add_argument("--defer-art", action="store_true", help="先完成构建与静态验收，ART 随后在有设备的环境执行")
    p.set_defaults(func=cmd_build)

    p = sub.add_parser("install", help="构建并装机")
    p.add_argument("--full", action="store_true")
    p.add_argument("--adb", default="/root/adb5555")
    p.add_argument("--no-launch", action="store_true")
    p.set_defaults(func=cmd_install)

    p = sub.add_parser("clean", help="清理产物")
    p.set_defaults(func=cmd_clean)

    p = sub.add_parser("state", help="查看增量状态")
    p.set_defaults(func=cmd_state)

    p = sub.add_parser("init", help="生成 bm.yaml")
    p.add_argument("--force", action="store_true")
    p.set_defaults(func=cmd_init)

    args = ap.parse_args()
    if not args.cmd:
        ap.print_help()
        return 1
    return args.func(args)


if __name__ == "__main__":
    sys.exit(main())
