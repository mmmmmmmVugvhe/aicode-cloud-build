#!/usr/bin/env python3
"""装机冒烟：安装 APK → 冷启动 → 判定进程存活/退出原因 → 抓崩溃尾巴。

用法：
  python3 tools/smoke_package.py --apk x.apk --package com.wb.api.bmstartd \
      --component com.wb.api.bmstartd/com.wb.api.MainActivity [--wait 8] [--keep]
默认先卸载同名包（签名变化也能装）；--keep 保留旧数据。
"""
import argparse
import subprocess
import sys
import time

ADB = "/root/adb5555"


def sh(cmd, timeout=120):
    return subprocess.run([ADB, "shell", cmd], capture_output=True,
                          text=True, timeout=timeout)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--apk", required=True)
    ap.add_argument("--package", required=True)
    ap.add_argument("--component", required=True)
    ap.add_argument("--wait", type=float, default=8)
    ap.add_argument("--keep", action="store_true")
    a = ap.parse_args()

    remote = "/data/local/tmp/smoke.apk"
    if not a.keep:
        sh("pm uninstall %s" % a.package)
    p = subprocess.run([ADB, "push", a.apk, remote], capture_output=True, text=True)
    if p.returncode != 0:
        print("push 失败:", p.stderr)
        return 2
    p = sh('su -c "pm install -r -g %s"' % remote, timeout=300)
    if "Success" not in (p.stdout + p.stderr):
        print("install 失败:", (p.stdout + p.stderr).strip()[:400])
        return 2

    sh("logcat -b all -c")
    sh("am force-stop %s" % a.package)
    sh("am start -W -n %s" % a.component, timeout=120)
    time.sleep(a.wait)

    pid = sh("pidof %s" % a.package).stdout.strip()
    info = sh("dumpsys activity exit-info %s" % a.package).stdout
    reason = [l.strip() for l in info.splitlines() if "reason=" in l or "description=" in l]
    crash = sh("logcat -d -b crash -v brief").stdout.strip().splitlines()

    print("PID:", pid or "(空)")
    if reason:
        print("EXIT:", " | ".join(reason[:2]))
    if crash:
        print("CRASH 尾巴:")
        for l in crash[-8:]:
            print("  " + l)
    if pid:
        print("RESULT: OK（进程存活）")
        return 0
    print("RESULT: FAIL（进程未存活）")
    return 1


if __name__ == "__main__":
    sys.exit(main())
