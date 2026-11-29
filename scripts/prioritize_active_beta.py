"""User-requested normal priority for one existing, marked build only."""
import json
import os
from pathlib import Path
import sys
import time
from phone_build_fast_runner import thermal, pressure
from phone_build_limits import available_memory_mib
from phone_build_runner import owned_daemon


def main(pid, marker):
    root = Path(__file__).resolve().parents[1] / '.gradle/phone-build'
    record = root / 'priority-1343.json'
    try:
        while owned_daemon(pid, marker):
            memory, temperature, stall = available_memory_mib(), thermal(), pressure()
            fast = memory >= 1024 and temperature < 400 and stall < 4
            if fast:
                for task in (Path('/proc') / str(pid) / 'task').iterdir():
                    try:
                        if os.getpriority(os.PRIO_PROCESS, int(task.name)) != 0:
                            os.setpriority(os.PRIO_PROCESS, int(task.name), 0)
                    except ProcessLookupError:
                        continue
            record.write_text(json.dumps(dict(sampleEpoch=time.time(), pid=pid,
                state='normal_priority' if fast else 'yield_to_safety_monitor',
                availableMiB=memory, batteryDeciC=temperature, memoryPressure=stall)))
            time.sleep(0.5)
    finally:
        if owned_daemon(pid, marker):
            for task in (Path('/proc') / str(pid) / 'task').iterdir():
                try:
                    os.setpriority(os.PRIO_PROCESS, int(task.name), 19)
                except ProcessLookupError:
                    continue


if __name__ == '__main__':
    raise SystemExit(main(int(sys.argv[1]), sys.argv[2]))
