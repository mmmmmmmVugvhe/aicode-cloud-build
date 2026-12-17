#!/usr/bin/env python3
"""整包重建后的真机验收：把一批 DEX 推到设备，逐类跑 ART verifier，输出 OK/FAIL。

本地结构校验（bmdex/veridex.py）只能抓结构错；寄存器类型、指令语义类的问题只有
ART 的 verifier 能抓。历史上用 dalvikvm 逐类跑（开发日记 551/598 行），Android 15
上更稳的是 app_process + DexClassLoader，本工具即如此：
  1. 本地解析每个 dex 的 class_defs，取出类名；
  2. 现场用 javac 编译内嵌的 Java 辅助类 ArtVerify，bmdex 转成 dex；
  3. 把 dex / 类名清单 / 辅助 dex 推到 /data/local/tmp/<任务名>/；
  4. 设备上 `app_process / ArtVerify <清单> <dex...>`，逐类先
     Class.forName(name, false, loader)（不初始化）抓结构/链接错，再
     Class.forName(name, true, loader) 逼出 ART 推迟到初始化阶段的方法体校验
     （实测：forName(false) 不会报 VerifyError，return-object 写错也过）；
     捕获 VerifyError 及其它 Throwable；
  5. 打印每类 OK/FAIL/BLOCKED 与原因，初始化异常记为 BLOCKED，结束时清理设备临时目录。

不装任何 App，不动任何已装包。

用法：
  python3 tools/verify_classes_art.py --dex a.dex [--dex b.dex ...] [--out /tmp/x/report.txt]
  python3 tools/verify_classes_art.py doctor      # 自检：工具链 + 设备通路
"""
import argparse
import copy
import os
import shutil
import struct
import shlex
import subprocess
import sys
import tempfile
import time
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

ADB = "/root/adb5555"
ANDROID_JAR_CANDIDATES = [
    "/root/workspace/aicode-src-tmp/android-sdk/platforms/android-36/android.jar",
    "/opt/wbsdk/platforms/android-37/android.jar",
    "/opt/wbsdk/platforms/android-35/android.jar",
    "/tmp/asdk/sdk/platforms/android-35/android.jar",
    "/usr/lib/android-sdk/platforms/android-35/android.jar",
]
HELPER_JAVA = r'''
import dalvik.system.DexClassLoader;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.ArrayList;
import java.util.List;

public final class ArtVerify {
    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("ARTVERIFY FATAL usage: ArtVerify <classlist> <dex...>");
            System.exit(2);
        }
        if (android.os.Looper.getMainLooper() == null) {
            android.os.Looper.prepareMainLooper();
        }
        List<String> names = new ArrayList<String>();
        BufferedReader br = new BufferedReader(new FileReader(args[0]));
        try {
            String line;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (line.length() > 0) {
                    names.add(line);
                }
            }
        } finally {
            br.close();
        }
        List<String> dexArgs = new ArrayList<String>();
        List<String> resourceArgs = new ArrayList<String>();
        List<String> libraryDirs = new ArrayList<String>();
        boolean noInit = false;
        boolean initFonts = false;
        for (int i = 1; i < args.length; i++) {
            if ("--no-init".equals(args[i])) {
                noInit = true;
            } else if ("--fonts".equals(args[i])) {
                initFonts = true;
            } else if ("--resources".equals(args[i]) || "--native-dir".equals(args[i])) {
                String option = args[i];
                if (i + 1 >= args.length) {
                    System.out.println("ARTVERIFY FATAL missing path: " + option);
                    System.exit(2);
                    return;
                }
                String value = args[++i];
                if ("--resources".equals(option)) {
                    resourceArgs.add(value);
                } else {
                    libraryDirs.add(value);
                }
            } else {
                dexArgs.add(args[i]);
            }
        }
        if (initFonts) {
            try {
                android.graphics.Typeface.class.getDeclaredMethod("loadPreinstalledSystemFontMap").invoke(null);
                if (android.graphics.Typeface.DEFAULT == null) {
                    throw new IllegalStateException("Default typeface not initialized");
                }
                float width = new android.graphics.Paint().measureText("M");
                if (!(width > 0) || Float.isInfinite(width) || Float.isNaN(width)) {
                    throw new IllegalStateException("Invalid default font metrics");
                }
                System.out.println("ARTVERIFY FONTS width=" + width);
            } catch (Throwable t) {
                System.out.println("ARTVERIFY FATAL font environment: " + t);
                System.exit(1);
                return;
            }
        }
        StringBuilder path = new StringBuilder();
        for (int i = 0; i < dexArgs.size(); i++) {
            if (path.length() > 0) {
                path.append(File.pathSeparatorChar);
            }
            path.append(dexArgs.get(i));
        }
        for (int i = 0; i < resourceArgs.size(); i++) {
            if (path.length() > 0) {
                path.append(File.pathSeparatorChar);
            }
            path.append(resourceArgs.get(i));
        }
        StringBuilder libraries = new StringBuilder();
        for (int i = 0; i < libraryDirs.size(); i++) {
            if (libraries.length() > 0) {
                libraries.append(File.pathSeparatorChar);
            }
            libraries.append(libraryDirs.get(i));
        }
        String libraryPath = null;
        if (libraries.length() > 0) {
            libraryPath = libraries.toString();
        }
        ClassLoader loader;
        try {
            loader = new DexClassLoader(path.toString(), null, libraryPath,
                    ArtVerify.class.getClassLoader());
        } catch (Throwable t) {
            System.out.println("ARTVERIFY FATAL dex 加载失败: " + t);
            System.exit(1);
            return;
        }
        int ok = 0, fail = 0, blocked = 0;
        for (int i = 0; i < names.size(); i++) {
            String n = names.get(i);
            // 第一步：不初始化加载。结构/链接错在这里暴露。
            try {
                Class.forName(n, false, loader);
            } catch (Throwable t) {
                fail++;
                System.out.println("ARTVERIFY FAIL " + n + " :: " + describe(t));
                continue;
            }
            if (noInit) {
                ok++;
                System.out.println("ARTVERIFY OK " + n);
                continue;
            }
            // 第二步：ART 把方法体校验推迟到类初始化，forName(false) 不会触发
            // VerifyError（实测：return-object 写错时 false 通过、true 才报
            // Verifier rejected class）。所以再跑一次 initialize=true。
            try {
                Class.forName(n, true, loader);
                ok++;
                System.out.println("ARTVERIFY OK " + n);
            } catch (Throwable t) {
                if (hasVerifyError(t)) {
                    fail++;
                    System.out.println("ARTVERIFY FAIL " + n + " :: " + describe(t));
                } else {
                    blocked++;
                    System.out.println("ARTVERIFY BLOCKED " + n + " :: " + describe(t));
                }
            }
        }
        System.out.println("ARTVERIFY SUMMARY total=" + names.size()
                + " ok=" + ok + " fail=" + fail + " blocked=" + blocked);
    }

    private static String describe(Throwable t) {
        StringBuilder sb = new StringBuilder();
        Throwable c = t;
        int depth = 0;
        while (c != null && depth < 5) {
            if (sb.length() > 0) {
                sb.append(" <- ");
            }
            String msg = c.getMessage();
            if (msg == null) {
                msg = "";
            }
            sb.append(c.getClass().getName()).append(": ")
              .append(msg.replace('\n', ' ').replace('\r', ' '));
            c = c.getCause();
            depth++;
        }
        return sb.toString();
    }

    private static boolean hasVerifyError(Throwable t) {
        Throwable c = t;
        int depth = 0;
        while (c != null && depth < 8) {
            if (c instanceof VerifyError) {
                return true;
            }
            c = c.getCause();
            depth++;
        }
        return false;
    }
}
'''

PREFIX = "ARTVERIFY "


class ArtVerificationError(RuntimeError):
    def __init__(self, message, summary, lines):
        super().__init__(message)
        self.summary = summary
        self.lines = list(lines)


# ---------------------------------------------------------------- dex 类名解析
def _uleb(d, p):
    r = s = 0
    while True:
        b = d[p]
        p += 1
        r |= (b & 0x7F) << s
        s += 7
        if not b & 0x80:
            return r, p


def _mutf8(d, p):
    """读 MUTF-8 字符串（string_data_item），返回 (str, next_off)。"""
    n, p = _uleb(d, p)
    out = bytearray()
    for _ in range(n):
        b = d[p]
        p += 1
        if 0 < b < 0x80:
            unit = b
        elif b & 0xE0 == 0xC0 and p < len(d) and d[p] & 0xC0 == 0x80:
            unit = ((b & 0x1F) << 6) | (d[p] & 0x3F)
            p += 1
            if unit < 0x80 and (b, d[p - 1]) != (0xC0, 0x80):
                raise ValueError("非法 MUTF-8 双字节码元")
        elif b & 0xF0 == 0xE0 and p + 1 < len(d) and \
                d[p] & 0xC0 == 0x80 and d[p + 1] & 0xC0 == 0x80:
            unit = ((b & 0x0F) << 12) | ((d[p] & 0x3F) << 6) | (d[p + 1] & 0x3F)
            p += 2
            if unit < 0x800:
                raise ValueError("非法 MUTF-8 三字节码元")
        else:
            raise ValueError("非法 MUTF-8 码元或长度")
        out.extend(struct.pack("<H", unit))
    if p >= len(d) or d[p] != 0:
        raise ValueError("MUTF-8 字符串缺少结束字节")
    return out.decode("utf-16-le", "surrogatepass"), p + 1


def class_names(path):
    """从 dex 头解析 class_defs 的类名（'Lcom/foo/Bar;' -> 'com.foo.Bar'）。"""
    with open(path, "rb") as f:
        d = f.read()
    if len(d) < 112 or d[:4] != b"dex\n":
        raise ValueError("%s 不是完整的 DEX（magic=%r）" % (path, d[:8]))
    string_ids_size, string_ids_off = struct.unpack_from("<II", d, 0x38)
    type_ids_size, type_ids_off = struct.unpack_from("<II", d, 0x40)
    class_defs_size, class_defs_off = struct.unpack_from("<II", d, 0x60)
    names = []
    for i in range(class_defs_size):
        class_idx = struct.unpack_from("<I", d, class_defs_off + i * 32)[0]
        if class_idx >= type_ids_size:
            raise ValueError(f"class_def[{i}] 类型索引越界：{class_idx}")
        desc_idx = struct.unpack_from("<I", d, type_ids_off + class_idx * 4)[0]
        if desc_idx >= string_ids_size:
            raise ValueError(f"class_def[{i}] 描述符索引越界：{desc_idx}")
        data_off = struct.unpack_from("<I", d, string_ids_off + desc_idx * 4)[0]
        desc, _ = _mutf8(d, data_off)
        if desc.startswith("L") and desc.endswith(";"):
            names.append(desc[1:-1].replace("/", "."))
        else:
            names.append(desc)
    return names


# ---------------------------------------------------------------- 工具链与设备
def run(cmd, timeout=600):
    return subprocess.run(cmd, capture_output=True, text=True,
                          encoding="utf-8", errors="replace", timeout=timeout)


def find_tool(cands, what):
    for c in cands:
        if os.path.isfile(c):
            return c
    env = os.environ.get(what.upper())
    if env and os.path.isfile(env):
        return env
    return None


def find_android_jar():
    return find_tool(ANDROID_JAR_CANDIDATES, "android_jar")


def device_ok(adb):
    if not (os.path.isfile(adb) and os.access(adb, os.X_OK)):
        return False, "adb 入口不存在或不可执行: %s" % adb
    p = run([adb, "get-state"], timeout=30)
    state = (p.stdout or "").strip()
    if p.returncode != 0 or state != "device":
        return False, "设备不可用 (get-state=%r, rc=%d): %s" % (
            state, p.returncode, (p.stderr or "").strip())
    p = run([adb, "shell", "getprop ro.build.version.release"], timeout=30)
    return True, "Android %s" % (p.stdout or "").strip()


def build_helper(workdir, android_jar):
    """编译辅助类并用 bmdex 生成经过结构校验的 DEX。"""
    javac = shutil.which("javac")
    if not javac:
        raise RuntimeError("容器内没有 javac，无法编译设备侧辅助类")
    src = os.path.join(workdir, "ArtVerify.java")
    with open(src, "w", encoding="utf-8") as f:
        f.write(HELPER_JAVA)
    classes = os.path.join(workdir, "classes")
    os.makedirs(classes, exist_ok=True)
    cmd = [javac, "-J-Xmx128m", "-J-XX:ActiveProcessorCount=2", "-nowarn", "-classpath", android_jar,
           "-source", "8", "-target", "8", "-d", classes, src]
    p = run(cmd, timeout=300)
    if p.returncode != 0:
        raise RuntimeError("javac 失败:\n" + (p.stdout or "") + (p.stderr or ""))
    from bmdex.assemble import build
    from bmdex.veridex import verify as verify_dex
    dex = os.path.join(workdir, "helper.dex")
    stats = build([classes], dex, class_budget=None)
    if stats["missing"] or stats["excluded"] or stats["methods_failed"]:
        raise RuntimeError(f"辅助类翻译不完整：{stats}")
    _, errors = verify_dex(Path(dex).read_bytes())
    if errors:
        raise RuntimeError("辅助类 DEX 校验失败：" + "; ".join(errors))
    return dex


def _resource_archive(source, target):
    seen = set()
    with zipfile.ZipFile(source) as archive, zipfile.ZipFile(target, "w") as resources:
        for info in archive.infolist():
            if info.filename.lower().endswith((".dex", ".class")):
                continue
            if info.filename in seen:
                raise ValueError(f"重复资源条目：{info.filename}（{source}）")
            seen.add(info.filename)
            with archive.open(info) as incoming, resources.open(copy.copy(info), "w") as outgoing:
                shutil.copyfileobj(incoming, outgoing, length=1024 * 1024)
    return str(target)


def _native_libraries(directory):
    directory = Path(directory)
    if not directory.is_dir():
        raise ValueError(f"native 目录不存在：{directory}")
    libraries = sorted(path for path in directory.iterdir()
                       if path.is_file() and path.name.endswith(".so"))
    if not libraries:
        raise ValueError(f"native 目录没有 .so 文件（请指定设备 ABI 子目录）：{directory}")
    return libraries


# ---------------------------------------------------------------- 主流程
def verify(dex_paths, adb=ADB, timeout=900, out=None, quiet=False, init=True,
           root=False, fonts=False, resource_paths=(), library_dirs=()):
    """返回 (汇总 dict, 明细行列表)。汇总含 total/ok/fail/blocked。

    resource_paths 为本地 Java 资源 jar/APK，仅资源会加入 DexClassLoader；
    library_dirs 为本地设备 ABI 的 .so 目录，会复制到独立设备临时目录。
    两者均不补充待验收类，未提供参数时保持原验收环境。
    """
    lines = []

    def emit(s):
        lines.append(s)
        if not quiet:
            print(s, flush=True)
        if out:
            with open(out, "a", encoding="utf-8") as f:
                f.write(s + "\n")

    resource_paths = [Path(path) for path in resource_paths]
    for path in resource_paths:
        if not path.is_file():
            raise ValueError(f"资源归档不存在：{path}")
    native_inputs = [(Path(path), _native_libraries(path)) for path in library_dirs]

    ok_dev, why = device_ok(adb)
    if not ok_dev:
        raise SystemExit("ERROR: 无可用设备，无法做 ART 验收：%s" % why)

    android_jar = find_android_jar()
    if not android_jar:
        raise SystemExit("ERROR: 找不到 android.jar（候选 %s）；"
                         "可用环境变量 ANDROID_JAR 指定"
                         % ", ".join(ANDROID_JAR_CANDIDATES))
    for p in dex_paths:
        if not os.path.isfile(p):
            raise SystemExit("ERROR: dex 不存在: %s" % p)

    per_dex = []
    seen = set()
    for p in dex_paths:
        names = class_names(p)
        for name in names:
            if name in seen:
                raise ValueError(f"重复类定义：{name}（{p}）")
            seen.add(name)
        per_dex.append((p, names))

    fixtures = Path(__file__).resolve().parents[1] / "测试"
    fixtures.mkdir(exist_ok=True)
    workdir = tempfile.mkdtemp(prefix="verify_classes_art_", dir=fixtures)
    remote = "/data/local/tmp/%s_%d" % (os.path.basename(workdir), os.getpid())
    try:
        resource_files = [_resource_archive(path, Path(workdir) / f"resources{i}.jar")
                          for i, path in enumerate(resource_paths)]
        helper = build_helper(workdir, android_jar)
        listfile = os.path.join(workdir, "classes.txt")
        with open(listfile, "w", encoding="utf-8") as f:
            for _, names in per_dex:
                for n in names:
                    f.write(n + "\n")

        native_remotes = [f"{remote}/native{i}" for i in range(len(native_inputs))]
        p = run([adb, "shell", "mkdir -p " + " ".join(
            shlex.quote(path) for path in [remote, *native_remotes])], timeout=60)
        if p.returncode != 0:
            raise SystemExit("ERROR: 设备建目录失败 %s: %s"
                             % (remote, (p.stderr or "").strip()))
        pushes = [(helper, remote + "/helper.dex"), (listfile, remote + "/classes.txt")]
        for i, (p_, _) in enumerate(per_dex):
            pushes.append((p_, "%s/d%d.dex" % (remote, i)))
        for i, path in enumerate(resource_files):
            pushes.append((path, f"{remote}/resources{i}.jar"))
        for remote_dir, (_, libraries) in zip(native_remotes, native_inputs):
            pushes.extend((str(path), remote_dir + "/" + path.name) for path in libraries)
        for src, dst in pushes:
            p = run([adb, "push", src, dst], timeout=300)
            if p.returncode != 0:
                raise SystemExit("ERROR: push 失败 %s -> %s: %s"
                                 % (src, dst, (p.stderr or "").strip()))

        emit("== ART 逐类 verifier ==")
        emit("设备: %s | android.jar=%s | dex=bmdex" % (why, android_jar))
        for i, (p_, names) in enumerate(per_dex):
            emit("dex[%d] %s 类数=%d" % (i, p_, len(names)))

        shell_cmd = ("CLASSPATH=%s/helper.dex app_process -Xmx192m / ArtVerify "
                     "%s/classes.txt %s%s"
                     % (remote, remote,
                        " ".join("%s/d%d.dex" % (remote, i)
                                 for i in range(len(per_dex))),
                        "" if init else " --no-init"))
        for i in range(len(resource_files)):
            shell_cmd += " --resources " + shlex.quote(f"{remote}/resources{i}.jar")
        for directory in native_remotes:
            shell_cmd += " --native-dir " + shlex.quote(directory)
        if fonts:
            shell_cmd += " --fonts"
        if root:
            shell_cmd = "su -c " + shlex.quote(shell_cmd)
        emit("验收环境: root=%s fonts=%s" % (root, fonts))
        for i, path in enumerate(resource_paths):
            emit(f"resources[{i}] {path}（仅资源）")
        for i, (path, libraries) in enumerate(native_inputs):
            emit(f"native[{i}] {path} 文件数={len(libraries)}")
        t0 = time.time()
        p = run([adb, "shell", shell_cmd], timeout=timeout)
        raw = ((p.stdout or "") + "\n" + (p.stderr or ""))
        ok = fail = blocked = 0
        fatal = None
        summary_line = None
        for line in raw.splitlines():
            if not line.startswith(PREFIX):
                continue
            body = line[len(PREFIX):]
            if body.startswith("OK "):
                ok += 1
                emit("OK   " + body[3:])
            elif body.startswith("FAIL "):
                fail += 1
                emit("FAIL " + body[5:])
            elif body.startswith("BLOCKED "):
                blocked += 1
                emit("BLOCKED " + body[8:])
            elif body.startswith("SUMMARY "):
                summary_line = body
                emit(body)
            elif body.startswith("FONTS "):
                emit(body)
            elif body.startswith("FATAL"):
                fatal = body
                emit(body)
        total = ok + fail + blocked
        expect = sum(len(n) for _, n in per_dex)
        if p.returncode != 0 or fatal or summary_line is None:
            tail = "\n".join(l for l in raw.splitlines()
                             if not l.startswith(PREFIX))[-2000:]
            ordered = [name for _, names in per_dex for name in names]
            partial = dict(total=expect, checked=total, ok=ok, fail=fail,
                           blocked=blocked, pending=max(0, expect - total),
                           complete=False, exit_code=p.returncode,
                           interrupted_class=ordered[total] if total < expect else None)
            emit("中止: 已检查=%d/%d OK=%d FAIL=%d BLOCKED=%d" %
                 (total, expect, ok, fail, blocked))
            raise ArtVerificationError("ERROR: 设备侧执行失败（%s）\n%s"
                                       % (fatal or "无 SUMMARY 输出", tail), partial, lines)
        emit("汇总: 总类数=%d OK=%d FAIL=%d BLOCKED=%d（耗时 %.1fs）" %
             (total, ok, fail, blocked, time.time() - t0))
        if total != expect:
            raise RuntimeError("汇总类数 %d 与清单 %d 不一致" % (total, expect))
        return dict(total=total, ok=ok, fail=fail, blocked=blocked, summary=summary_line), lines
    finally:
        cleanup = "rm -rf %s" % remote
        run([adb, "shell", "su -c " + shlex.quote(cleanup) if root else cleanup], timeout=120)
        shutil.rmtree(workdir, ignore_errors=True)


def doctor(adb=ADB):
    """自检：OK/WARN/FAIL 分项，FAIL 时给出下一步。"""
    rc = 0

    def item(state, msg, nxt=None):
        print("%-4s %s" % (state, msg))
        if nxt and state != "OK":
            print("     -> %s" % nxt)

    item("OK" if shutil.which("javac") else "FAIL",
         "javac: %s" % (shutil.which("javac") or "缺失"),
         "安装 JDK（容器内 javac 是编译设备侧辅助类所必需）")
    jar = find_android_jar()
    item("OK" if jar else "FAIL", "android.jar: %s" % (jar or "缺失"),
         "装 Android SDK platform，或设 ANDROID_JAR=/path/android.jar")
    item("OK", "dex: bmdex")
    ok_dev, why = device_ok(adb)
    item("OK" if ok_dev else "FAIL", "设备通路: %s" % why,
         "确认手机在线且 /root/adb5555 可用（不要用裸 adb），再重试")
    if ok_dev:
        p = run([adb, "shell", "ls /data/local/tmp >/dev/null 2>&1 && echo ok"],
                timeout=60)
        item("OK" if "ok" in (p.stdout or "") else "FAIL",
             "设备 /data/local/tmp 可写",
             "清理 /data/local/tmp 空间后重试")
        p = run([adb, "shell", "command -v app_process || echo missing"], timeout=60)
        item("OK" if "missing" not in (p.stdout or "") else "FAIL",
             "设备 app_process: %s" % (p.stdout or "").strip(),
             "该 ROM 无 app_process，无法跑 ART verifier")
    if not (jar and ok_dev and shutil.which("javac")):
        rc = 1
    print("doctor: %s" % ("全部通过" if rc == 0 else "存在 FAIL，见上方 -> 提示"))
    return rc


def main():
    ap = argparse.ArgumentParser(
        description="把一批 DEX 推到真机，逐类跑 ART verifier，输出 OK/FAIL 清单")
    ap.add_argument("--dex", action="append", default=[],
                    help="待验收的 dex，可重复指定")
    ap.add_argument("--resources", action="append", default=[],
                    help="现有 Java 资源 jar/APK，可重复指定；其中 DEX/class 不参与加载")
    ap.add_argument("--native-dir", action="append", default=[],
                    help="设备 ABI 的本地 .so 目录，可重复指定；复制到独立设备临时目录")
    ap.add_argument("--out", help="明细写入该文件（追加）")
    ap.add_argument("--adb", default=ADB, help="adb 入口（默认 /root/adb5555）")
    ap.add_argument("--timeout", type=int, default=900, help="设备侧超时秒数")
    ap.add_argument("--no-init", action="store_true",
                    help="只用 forName(name,false) 加载，不触发类初始化；"
                         "快且无副作用，但会漏掉 ART 推迟到初始化时的 VerifyError")
    ap.add_argument("--root", action="store_true", help="以 root 身份运行独立校验进程")
    ap.add_argument("--fonts", action="store_true", help="初始化默认字体并检查测量结果")
    ap.add_argument("--quiet", action="store_true", help="只写 --out，不回显")
    ap.add_argument("doctor", nargs="?", help="传入 doctor 只做自检")
    a = ap.parse_args()

    if a.doctor == "doctor":
        return doctor(a.adb)
    if not a.dex:
        ap.error("至少要一个 --dex（或用 doctor 自检）")
    if a.out:
        os.makedirs(os.path.dirname(os.path.abspath(a.out)) or ".", exist_ok=True)
        open(a.out, "w").close()
    summary, _ = verify(a.dex, adb=a.adb, timeout=a.timeout,
                        out=a.out, quiet=a.quiet, init=not a.no_init,
                        root=a.root, fonts=a.fonts,
                        resource_paths=a.resources, library_dirs=a.native_dir)
    return 0 if summary["fail"] == 0 and summary["blocked"] == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
