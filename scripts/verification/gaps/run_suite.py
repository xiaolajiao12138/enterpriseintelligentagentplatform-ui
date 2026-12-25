#!/usr/bin/env python3
"""运行一组已定义的真实验收，记录退出码与源码/JAR摘要；不启动或停止应用。"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shlex
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parents[3]
PYTHON = '/usr/bin/python3'
BASE = 'http://127.0.0.1:18080'
CASES = {
    'resources': [PYTHON, 'scripts/verification/gaps/resources-api.py', '--base', BASE],
    'workbench': [PYTHON, 'scripts/verification/gaps/workbench_http.py', '--run-http', '--base-url', BASE],
    'knowledge': [PYTHON, 'scripts/verification/gaps/knowledge_http.py', '--base-url', BASE,
                  '--embedding-id', 'd9061c5f-a240-4c5f-83f0-4007235675f8',
                  '--qdrant-url', 'http://127.0.0.1:16333',
                  '--extraction-model-id', '0d082793-aa86-4284-b830-78a0f5eafcb5'],
    'governance': [PYTHON, 'scripts/verification/gaps/governance-live.py', '--base-url', BASE],
    'real-model': [PYTHON, 'scripts/verification/gaps/real_model.py'],
    'usage': [PYTHON, 'scripts/verification/runtime/verify_usage_policies.py'],
    'runtime-core': [PYTHON, 'scripts/verification/runtime/accept_runtime.py', '--phase', 'core'],
    'workflow-nodes': [PYTHON, 'scripts/verification/runtime/accept_workflow_nodes.py'],
    'capabilities': [PYTHON, 'scripts/verification/capabilities/verify_review_fixes.py'],
}


def hashes():
    """这些用例只调用后端；冻结服务源码/JAR，前端由独立浏览器报告记录摘要。"""
    paths = [*ROOT.joinpath('server/src/main').rglob('*'), ROOT / 'server/pom.xml',
             ROOT / 'runtime/app/newplatform-server-1.0.0.jar',
             ROOT / 'server/target/newplatform-server-1.0.0.jar']
    return {str(path.relative_to(ROOT)): hashlib.sha256(path.read_bytes()).hexdigest()
            for path in sorted(paths) if path.is_file()}


def main():
    """从私有配置映射数据库环境，秘密不进入命令或报告；每个用例独立保存运行证据。"""
    parser = argparse.ArgumentParser()
    parser.add_argument('case', choices=CASES)
    args = parser.parse_args()
    output = ROOT / 'evidence/gaps/suites' / (args.case + '-' + time.strftime('%Y%m%d-%H%M%S'))
    output.mkdir(parents=True)
    environment = dict(os.environ)
    secrets = []
    for line in (ROOT / 'runtime/config/local.env').read_text().splitlines():
        parts = shlex.split(line, comments=True)
        if parts and parts[0] == 'export':
            parts = parts[1:]
        if len(parts) == 1 and '=' in parts[0]:
            key, value = parts[0].split('=', 1)
            if key in ('NEWPLATFORM_DB_URL', 'NEWPLATFORM_DB_USER', 'NEWPLATFORM_DB_PASSWORD'):
                environment['GOVERNANCE_DB_' + key.removeprefix('NEWPLATFORM_DB_')] = value
            if any(word in key.upper() for word in ('PASSWORD', 'TOKEN', 'SECRET', 'KEY')) and value:
                secrets.append(value)
    environment['TMPDIR'] = str(ROOT / 'runtime/tmp')
    environment['JAVA_TOOL_OPTIONS'] = ' '.join([
        '-Djava.io.tmpdir=' + str(ROOT / 'runtime/tmp'),
        '-Djava.util.prefs.userRoot=' + str(output / 'preferences'),
        '-Djava.util.prefs.systemRoot=' + str(output / 'preferences'),
    ])
    before = hashes()
    started = time.time()
    command = CASES[args.case]
    with (output / 'command.log').open('w') as log:
        result = subprocess.run(command, cwd=ROOT, env=environment, stdout=log, stderr=subprocess.STDOUT)
    content = (output / 'command.log').read_text()
    for secret in secrets:
        content = content.replace(secret, '[REDACTED_SECRET]')
    (output / 'command.log').write_text(content)
    stable = before == hashes()
    record = {'case': args.case, 'command': command, 'cwd': str(ROOT), 'exitCode': result.returncode,
              'sourceScope': 'server/src/main, server/pom.xml, built and running JAR; frontend verified separately',
              'elapsedSeconds': round(time.time() - started, 2), 'sourcesAndJarsUnchanged': stable,
              'sourceSha256': before, 'log': str((output / 'command.log').relative_to(ROOT))}
    (output / 'result.json').write_text(json.dumps(record, ensure_ascii=False, indent=2) + '\n')
    print(json.dumps({key: record[key] for key in ('case', 'exitCode', 'elapsedSeconds', 'sourcesAndJarsUnchanged', 'log')}, ensure_ascii=False))
    print('\n'.join(content.splitlines()[-8:]))
    return result.returncode if result.returncode else 0 if stable else 2


if __name__ == '__main__':
    sys.exit(main())
