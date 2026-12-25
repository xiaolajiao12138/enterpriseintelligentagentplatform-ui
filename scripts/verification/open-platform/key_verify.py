#!/usr/bin/env python3
"""隔离编译API Key源码并执行无数据库JShell探针，禁止记录任何secret。"""
from pathlib import Path
import hashlib
import json
import os
import re
import subprocess


def main():
    """核对当前源码hash、命令退出码和命名断言标记，不依赖JShell的退出码判断成功。"""
    root = Path(__file__).resolve().parents[3]
    output = root / 'evidence/open-platform/key-backend'
    output.mkdir(parents=True, exist_ok=True)
    classes = output / 'classes'
    classes.mkdir(exist_ok=True)
    java = Path('/Users/star/Library/Java/JavaVirtualMachines/graalvm-jdk-21.0.7/Contents/Home/bin')
    base = root / 'server/src/main/java/com/shenzhenenergy/newplatform'
    sources = [base / 'identity' / name for name in ('Actor.java', 'IdentityService.java', 'AccessService.java', 'AuthenticationFilter.java')]
    sources += [base / 'runtime' / name for name in ('RunService.java', 'UsageService.java')]
    sources += sorted((base / 'openapi').glob('*.java'))
    dependencies = (root / 'evidence/environment/dependencies.classpath').read_text().strip()
    classpath = str(root / 'server/target/classes') + os.pathsep + dependencies
    environment = dict(os.environ, TMPDIR=str(output))
    record = {'cwd': str(root), 'sourceSha256': {str(p.relative_to(root)): hashlib.sha256(p.read_bytes()).hexdigest() for p in sources}, 'checks': []}
    commands = [('compile', [str(java / 'javac'), '--release', '21', '-proc:none', '-cp', classpath, '-d', str(classes), *map(str, sources)])]
    commands += [('probe', [str(java / 'jshell'), '-J-Djava.io.tmpdir=' + str(output), '-R-Djava.io.tmpdir=' + str(output), '-J-Djava.util.prefs.userRoot=' + str(output / 'prefs'), '--feedback', 'concise', '--class-path', str(classes) + os.pathsep + classpath, str(root / 'scripts/verification/open-platform/key_probe.jsh')])]
    valid = True
    for name, command in commands:
        result = subprocess.run(command, cwd=root, env=environment, capture_output=True, text=True, timeout=100)
        text = result.stdout + result.stderr
        (output / (name + '.log')).write_text(text)
        passed = result.returncode == 0
        if name == 'compile':
            passed = passed and all((classes / 'com/shenzhenenergy/newplatform' / p.parent.name / (p.stem + '.class')).is_file() for p in sources)
        else:
            marker = re.search(r'KEY_BACKEND_RESULT passed=(\d+) failed=(\d+)', text)
            passed = passed and bool(marker) and int(marker[1]) >= 35 and int(marker[2]) == 0 and len(re.findall(r'^PASS ', text, re.M)) == int(marker[1]) and not re.search(r'(?m)^FAIL |\|\s+Error:|^Error:|\|\s+Exception', text)
        record['checks'].append({'name': name, 'command': command, 'cwd': str(root), 'exitCode': result.returncode, 'passed': bool(passed)})
        print(('PASS ' if passed else 'FAIL ') + name)
        valid = valid and passed
        if not passed:
            break
    record['sourcesUnchanged'] = all(hashlib.sha256((root / name).read_bytes()).hexdigest() == digest for name, digest in record['sourceSha256'].items())
    valid = valid and record['sourcesUnchanged']
    record['exitCode'] = 0 if valid else 1
    (output / 'verification-result.json').write_text(json.dumps(record, indent=2) + '\n')
    print('KEY_BACKEND_VERIFICATION_' + ('PASSED' if valid else 'FAILED'))
    return record['exitCode']


if __name__ == '__main__':
    raise SystemExit(main())
