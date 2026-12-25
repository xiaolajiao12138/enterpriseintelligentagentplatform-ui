#!/usr/bin/env python3
"""仅在本机启动本次 IAM 协议 fixture，并把 PID 与日志留在授权目录。"""
from pathlib import Path
import json
import socket
import subprocess
import sys
import time
import urllib.request

ROOT = Path(__file__).resolve().parents[3]
FIXTURE = ROOT / 'runtime/fixtures/iam'
PORT = 19120


def main():
    """探测专用端口后启动 fixture，绝不查杀或复用其他进程。"""
    with socket.socket() as probe:
        probe.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        probe.bind(('127.0.0.1', PORT))
    log = (FIXTURE / 'server.log').open('ab')
    process = subprocess.Popen([sys.executable, str(FIXTURE / 'http_fixture.py')], cwd=FIXTURE, stdout=log, stderr=subprocess.STDOUT, start_new_session=True)
    (FIXTURE / 'pids.json').write_text(json.dumps({'pid': process.pid, 'host': '127.0.0.1', 'port': PORT}, indent=2) + '\n', encoding='utf-8')
    for _ in range(50):
        if process.poll() is not None:
            raise RuntimeError('fixture exited; see runtime/fixtures/iam/server.log')
        try:
            with urllib.request.urlopen('http://127.0.0.1:19120/health', timeout=1) as response:
                if json.load(response).get('fixture') is True:
                    print('IAM_FIXTURE_READY pid=' + str(process.pid) + ' port=19120 synthetic=true')
                    return
        except Exception:
            time.sleep(.1)
    raise RuntimeError('fixture readiness timeout')


if __name__ == '__main__':
    main()
