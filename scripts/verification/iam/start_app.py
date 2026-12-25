#!/usr/bin/env python3
"""收到最新构建通知后启动 IAM 验收专用应用实例。"""
from pathlib import Path
import json
import os
import shutil
import socket
import subprocess
import time
import urllib.request
import hashlib

ROOT = Path(__file__).resolve().parents[3]
RUNTIME = ROOT / 'runtime/fixtures/iam/app'
JAR = ROOT / 'server/target/newplatform-server-1.0.0.jar'
JAVA = Path('/Users/star/Library/Java/JavaVirtualMachines/graalvm-jdk-21.0.7/Contents/Home/bin/java')
RUNTIME_JAR = RUNTIME / 'newplatform-server-1.0.0.jar'


def main():
    """读取隔离实例环境，启动明确的 jar 并验证监听实例身份。"""
    if not JAR.is_file() or not JAVA.is_file():
        raise SystemExit('BLOCKED: expected built jar or Java 21 runtime is unavailable')
    with socket.socket() as probe:
        probe.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        probe.bind(('127.0.0.1', 18081))
    RUNTIME.mkdir(parents=True, exist_ok=True)
    shutil.copy2(JAR, RUNTIME_JAR)
    env = dict(os.environ)
    for line in (RUNTIME / 'application.env').read_text(encoding='utf-8').splitlines():
        if line and not line.startswith('#'):
            key, value = line.split('=', 1)
            env[key] = value
    fixture = RUNTIME / 'config/secrets.json'
    if not fixture.is_file():
        raise SystemExit('BLOCKED: IAM fixture service credential is not prepared')
    log = (RUNTIME / 'application.log').open('ab')
    process = subprocess.Popen([str(JAVA), '-jar', str(RUNTIME_JAR)], cwd=ROOT / 'server', env=env,
                               stdout=log, stderr=subprocess.STDOUT, start_new_session=True)
    jar_sha256 = hashlib.sha256(RUNTIME_JAR.read_bytes()).hexdigest()
    (RUNTIME / 'pids.json').write_text(json.dumps({'pid': process.pid, 'port': 18081, 'jar': str(RUNTIME_JAR), 'sha256': jar_sha256}, indent=2) + '\n', encoding='utf-8')
    for _ in range(180):
        if process.poll() is not None:
            raise RuntimeError('application exited; see runtime/fixtures/iam/app/application.log')
        try:
            with urllib.request.urlopen('http://127.0.0.1:18081/api/health', timeout=2) as response:
                health = json.load(response)
                if health.get('identityMode') == 'iam' and health.get('schema') == 'newplatform':
                    print('IAM_APPLICATION_READY pid=' + str(process.pid) + ' port=18081 schema=newplatform identityMode=iam')
                    return
        except Exception:
            time.sleep(1)
    raise RuntimeError('application readiness timeout; see runtime/fixtures/iam/app/application.log')


if __name__ == '__main__':
    main()
