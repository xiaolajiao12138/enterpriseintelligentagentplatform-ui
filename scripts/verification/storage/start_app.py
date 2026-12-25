#!/usr/bin/env python3
"""只启停本任务19131实例，不重启18080主应用或任何既有Docker服务。"""
import argparse
import hashlib
import json
import os
import shutil
import signal
import socket
import subprocess
import time
import urllib.request
from common import ROOT, APP, EVIDENCE, BASE

# 独立平台使用JDK21，不继承当前shell可能指向Java8的JAVA_HOME。
JAVA = '/Users/star/Library/Java/JavaVirtualMachines/graalvm-jdk-21.0.7/Contents/Home/bin/java'
JAR = APP / 'newplatform-server-1.0.0.jar'
PID_FILE = APP / 'process.json'


def stop():
    """pid和命令行同时匹配本任务复制JAR后才终止；不对其他进程发送信号。"""
    if not PID_FILE.exists():
        return
    state = json.loads(PID_FILE.read_text())
    pid = state['pid']
    process = subprocess.run(['ps', '-p', str(pid), '-o', 'command='], capture_output=True, text=True)
    if process.returncode:
        return
    assert str(JAR) in process.stdout, 'PID不再属于当前任务，拒绝终止'
    os.kill(pid, signal.SIGTERM)
    for _ in range(100):
        if subprocess.run(['ps', '-p', str(pid)], stdout=subprocess.DEVNULL).returncode:
            return
        time.sleep(0.2)
    raise RuntimeError('本任务应用未正常退出，拒绝启动重叠实例')


def start(backend, bucket, restart=False, access_ref='FILE:storage.s3.access'):
    """只复制已构建JAR，密码从现有私有env读入进程内存，不存日志或命令参数。"""
    assert backend in ('local', 's3') and bucket.startswith('newplatform-storage-')
    if restart:
        stop()
    with socket.socket() as probe:
        probe.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        probe.bind(('127.0.0.1', 19131))
    APP.mkdir(parents=True, exist_ok=True)
    shutil.copy2(ROOT / 'server/target/newplatform-server-1.0.0.jar', JAR)
    environment = dict(os.environ)
    password = None
    for line in (ROOT / 'runtime/config/local.env').read_text().splitlines():
        if line.startswith('NEWPLATFORM_DB_PASSWORD='):
            password = line.split('=', 1)[1].strip().strip('"').strip("'")
    assert password is not None, '私有数据库凭证未配置'
    environment.update({'NEWPLATFORM_DB_PASSWORD': password, 'NEWPLATFORM_DB_USER': 'newplatform_app',
        'NEWPLATFORM_DB_URL': 'jdbc:postgresql://127.0.0.1:5432/newplatform_s3_acceptance?currentSchema=newplatform',
        'NEWPLATFORM_DATA_DIR': str(APP), 'NEWPLATFORM_PORT': '19131', 'NEWPLATFORM_IDENTITY_MODE': 'mock'})
    command = [JAVA, '-Xmx768m', '-jar', str(JAR), '--platform.files.backend=' + backend,
        '--platform.files.s3.endpoint=http://127.0.0.1:19130', '--platform.files.s3.region=us-east-1',
        '--platform.files.s3.bucket=' + bucket, '--platform.files.s3.prefix=acceptance/',
        '--platform.files.s3.path-style=true', '--platform.files.s3.access-key-credential-ref=' + access_ref,
        '--platform.files.s3.secret-key-credential-ref=FILE:storage.s3.secret']
    log_path = APP / ('application-' + str(int(time.time())) + '-' + backend + '.log')
    with log_path.open('ab') as log:
        process = subprocess.Popen(command, cwd=ROOT / 'server', env=environment,
            stdout=log, stderr=subprocess.STDOUT, start_new_session=True)
    state = {'pid': process.pid, 'command': command, 'cwd': str(ROOT / 'server'), 'backend': backend,
        'bucket': bucket, 'jarSha256': hashlib.sha256(JAR.read_bytes()).hexdigest(), 'log': str(log_path)}
    PID_FILE.write_text(json.dumps(state, indent=2) + '\n')
    for _ in range(120):
        if process.poll() is not None:
            raise RuntimeError('独立应用退出，见' + str(log_path.relative_to(ROOT)))
        try:
            with urllib.request.urlopen(BASE + '/api/health', timeout=2) as response:
                health = json.load(response)
                if health.get('schema') == 'newplatform' and health.get('identityMode') == 'mock':
                    state['ready'] = True
                    EVIDENCE.mkdir(parents=True, exist_ok=True)
                    (EVIDENCE / ('app-' + str(int(time.time())) + '-' + backend + '.json')).write_text(json.dumps(state, indent=2) + '\n')
                    print('STORAGE_APP_READY backend=' + backend + ' port=19131 pid=' + str(process.pid))
                    return state
        except Exception:
            pass
        time.sleep(1)
    raise RuntimeError('独立应用启动超时，见' + str(log_path.relative_to(ROOT)))


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--backend', choices=('local', 's3'), required=True)
    parser.add_argument('--bucket', required=True)
    parser.add_argument('--restart', action='store_true')
    arguments = parser.parse_args()
    start(arguments.backend, arguments.bucket, arguments.restart)
