#!/usr/bin/env python3
"""启动本任务独立fixture，限制127.0.0.1:19090—19092并记录PID，不操作其他进程。"""
from pathlib import Path
import json
import os
import socket
import subprocess
import time
import urllib.request


def main():
    """检查端口未占用后启动官方MCP SDK和HTTP协议fixture。"""
    root=Path(__file__).resolve().parents[3]
    fixture=root/'runtime/fixtures/capabilities'
    for port in (19090,19091,19092):
        with socket.socket() as probe:
            probe.bind(('127.0.0.1',port))
    log=(fixture/'server.log').open('ab')
    process=subprocess.Popen(['/opt/homebrew/bin/node',str(fixture/'http_fixture.cjs')],cwd=fixture,stdout=log,stderr=subprocess.STDOUT,start_new_session=True)
    data={'pid':process.pid,'ports':[19090,19091,19092],'host':'127.0.0.1','entry':str(fixture/'http_fixture.cjs')}
    (fixture/'pids.json').write_text(json.dumps(data,indent=2)+'\n')
    for _ in range(50):
        if process.poll() is not None:raise RuntimeError('fixture exited: '+str(process.returncode)+'; see runtime/fixtures/capabilities/server.log')
        try:
            with urllib.request.urlopen('http://127.0.0.1:19090/health',timeout=1) as response:
                assert json.load(response)['fixture'] is True
                print('CAPABILITY_FIXTURES_READY: pid='+str(process.pid)+', ports=19090,19091,19092')
                return
        except Exception:time.sleep(.1)
    raise RuntimeError('fixture readiness timeout')


if __name__=='__main__':main()
