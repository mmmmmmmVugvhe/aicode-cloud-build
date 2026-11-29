"""Observe this exact attempt, then verify/copy its APK; never build or install."""
import json
from pathlib import Path
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parents[1]
RESULT = ROOT / '.gradle/phone-build/result-1343-fast.json'
STATUS = ROOT / '.gradle/phone-build/verification-1343-fast.json'
OUTPUT = ROOT / '.gradle/phone-build/delivery-1343'


def parent_alive(pid):
    try:
        args = (Path('/proc') / str(pid) / 'cmdline').read_bytes().split(b'\0')
        return b'scripts/resume_beta_fast.py' in args
    except OSError:
        return False


def main():
    pid = int(sys.argv[1])
    deadline = time.monotonic() + 7200
    STATUS.write_text(json.dumps(dict(state='waiting_for_build', pid=pid)))
    while time.monotonic() < deadline:
        result = json.loads(RESULT.read_text()) if RESULT.exists() else {}
        if result.get('state') == 'finished':
            if result.get('exitCode') != 0:
                raise RuntimeError('Build failed: ' + json.dumps(result))
            break
        if not parent_alive(pid):
            raise RuntimeError('Build parent exited without a successful final result')
        time.sleep(5)
    else:
        raise RuntimeError('Timed out waiting; no build or installation retried')
    args = [sys.executable, str(ROOT / 'scripts/verify_beta_apk.py'),
            '--code', '1343', '--name', '1.3.43',
            '--baseline', str(ROOT / '.gradle/phone-build/trusted-baseline-1342.apk'),
            '--result-file', str(RESULT), '--output', str(OUTPUT)]
    verify = subprocess.run(args, cwd=ROOT, text=True, capture_output=True)
    if verify.returncode:
        raise RuntimeError('APK validation failed: ' + verify.stdout[-1200:] + verify.stderr[-1200:])
    report = json.loads((OUTPUT / 'verification.json').read_text())
    STATUS.write_text(json.dumps(dict(state='verified', **report), indent=2))
    print(STATUS.read_text(), flush=True)


if __name__ == '__main__':
    try:
        main()
    except Exception as error:
        STATUS.write_text(json.dumps(dict(state='not_verified', reason=str(error))))
        print(str(error), file=sys.stderr, flush=True)
        raise SystemExit(2)
