"""Forward the existing result to the UI; never start or restart a build."""
import json
from pathlib import Path
import time

root = Path(__file__).resolve().parents[1] / '.gradle/phone-build'
last = None
for _ in range(1440):
    path = root / 'verification-1343-fast.json'
    if path.exists():
        report = json.loads(path.read_text())
        state = report.get('state')
        if state != last:
            print(json.dumps(report, ensure_ascii=False), flush=True)
            last = state
        if state in ('verified', 'not_verified'):
            raise SystemExit(0 if state == 'verified' else 2)
    time.sleep(5)
print('Observation timed out; no build or installation retried.', flush=True)
raise SystemExit(3)
