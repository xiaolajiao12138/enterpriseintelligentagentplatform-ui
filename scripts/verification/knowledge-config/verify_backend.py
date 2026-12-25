#!/usr/bin/env python3
"""知识库服务端Qdrant配置验收：只使用回环HTTP和内存数据，不访问真实数据库。"""
from pathlib import Path
import argparse
import hashlib
import json
import os
import re
import subprocess

ROOT = Path(__file__).resolve().parents[3]
JAVA = Path('/Users/star/Library/Java/JavaVirtualMachines/graalvm-jdk-21.0.7/Contents/Home/bin')
BASE = ROOT / 'server/src/main/java/com/shenzhenenergy/newplatform'
SOURCES = [BASE / 'knowledge' / name for name in ('KnowledgeService.java', 'KnowledgeStatistics.java', 'QdrantGateway.java')]


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--phase', choices=['red', 'red-uri', 'green'], default='green')
    args = parser.parse_args()
    output = ROOT / 'evidence/knowledge-qdrant-config-20261028/backend' / args.phase
    output.mkdir(parents=True, exist_ok=True)
    probe = Path(__file__).with_suffix('.jsh')
    inputs = SOURCES + [probe, Path(__file__), ROOT / 'server/src/main/resources/application.yml']
    hashes = {str(path.relative_to(ROOT)): digest(path) for path in inputs}
    classes = output / 'classes'
    classes.mkdir(exist_ok=True)
    support = ROOT / 'evidence/tool-parameters-20261028/backend-build/target/classes'
    libraries = ROOT / 'evidence/artifact-publication-20261028/red/libraries'
    assert support.is_dir() and libraries.is_dir(), 'isolated dependency cache is unavailable'
    classpath = os.pathsep.join([str(classes), str(support), *map(str, sorted(libraries.glob('*.jar')))])
    compile_command = [str(JAVA / 'javac'), '--release', '21', '-proc:none', '-classpath', classpath,
                       '-d', str(classes), *map(str, SOURCES)]
    compiled = subprocess.run(compile_command, cwd=ROOT, capture_output=True, text=True)
    (output / 'compile.log').write_text(compiled.stdout + compiled.stderr)
    assert compiled.returncode == 0, 'compile failed; see compile.log'
    command = [str(JAVA / 'jshell'), '--class-path', classpath, '-R-Dknowledge.output=' + str(output),
               '-R-Dknowledge.root=' + str(ROOT), str(probe)]
    environment = dict(os.environ)
    environment['JAVA_TOOL_OPTIONS'] = '-Djava.util.prefs.userRoot=' + str(output / 'preferences')
    process = subprocess.run(command, cwd=ROOT, env=environment, capture_output=True, text=True, timeout=120)
    combined = process.stdout + process.stderr
    (output / 'probe.log').write_text(combined)
    passed = len(re.findall(r'^PASS ', combined, re.M))
    failed = len(re.findall(r'^FAIL ', combined, re.M))
    expected = len(re.findall(r'^verify\(', probe.read_text(), re.M))
    marker = re.search(r'KNOWLEDGE_CONFIG_RESULT: passed=(\d+), failed=(\d+)', combined)
    stable = all(digest(path) == hashes[str(path.relative_to(ROOT))] for path in inputs)
    valid = bool(process.returncode == 0 and marker and int(marker[1]) == passed and int(marker[2]) == failed
                 and passed == expected and failed == 0 and stable
                 and not re.search(r'(?m)^Error:|\|  Error:|^\|\s+Exception|^错误:', combined))
    result = {'valid': valid, 'phase': args.phase, 'compileExit': compiled.returncode,
              'processExit': process.returncode, 'passed': passed, 'failed': failed, 'expected': expected,
              'sourceStable': stable, 'sourceSha256': hashes, 'compileCommand': compile_command, 'command': command,
              'boundary': 'Real production classes, in-memory authorization/data fixtures, loopback Qdrant HTTP only.'}
    (output / 'result.json').write_text(json.dumps(result, ensure_ascii=False, indent=2) + '\n')
    for line in combined.splitlines():
        if line.startswith(('PASS ', 'FAIL ', 'KNOWLEDGE_CONFIG_RESULT:')):
            print(line)
    print('KNOWLEDGE_CONFIG_WRAPPER ' + ('PASS' if valid else 'FAIL'))
    return 0 if valid else 1


if __name__ == '__main__':
    raise SystemExit(main())
