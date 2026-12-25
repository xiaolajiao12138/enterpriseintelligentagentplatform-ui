#!/usr/bin/env python3
"""仅停止本任务PID文件记录且命令行匹配的18081应用和19120 fixture。"""
from pathlib import Path
import json
import os
import signal
import subprocess
import time

ROOT = Path(__file__).resolve().parents[3]
RUNTIME = ROOT / 'runtime/fixtures/iam'


def stop(pid_file, expected):
    """PID与命令行双重匹配后发TERM，避免影响同机其他服务。"""
    if not pid_file.is_file():
        return 'absent'
    pid = json.loads(pid_file.read_text(encoding='utf-8'))['pid']
    result = subprocess.run(['ps', '-p', str(pid), '-o', 'command='], capture_output=True, text=True)
    command = result.stdout.strip()
    if not command:
        return 'already_stopped'
    if expected not in command:
        raise SystemExit('BLOCKED: PID command does not match this IAM task; refusing to stop it')
    os.kill(pid, signal.SIGTERM)
    for _ in range(100):
        try:
            os.kill(pid, 0)
        except ProcessLookupError:
            return 'stopped'
        time.sleep(.1)
    raise SystemExit('BLOCKED: process did not exit after SIGTERM')


def main():
    """按记录PID检查并停止专用端口的两个验收进程。"""
    app = stop(RUNTIME / 'app/pids.json', 'newplatform-server-1.0.0.jar')
    fixture = stop(RUNTIME / 'pids.json', 'http_fixture.py')
    print('IAM_OWNED_INSTANCES_STOPPED app=' + app + ' fixture=' + fixture)


if __name__ == '__main__':
    main()
