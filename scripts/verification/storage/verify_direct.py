#!/usr/bin/env python3
"""定向编译真实生产源码并以JShell运行隔离探针；不创建测试类或修改共享target。"""
from pathlib import Path
import json
import os
import re
import subprocess
import sys
import uuid
import zipfile
from common import ROOT, APP, EVIDENCE, s3, source_hashes


def main():
    """同时检查退出码、命名成功标记、PASS数量及JShell诊断，拒绝空跑。"""
    output = ROOT / 'runtime/storage-direct' / uuid.uuid4().hex
    output.mkdir(parents=True)
    support = ROOT / '.cache/storage-compile/support'
    classes = ROOT / '.cache/storage-compile/classes'
    support.mkdir(parents=True, exist_ok=True)
    classes.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(ROOT / 'server/target/newplatform-server-1.0.0.jar') as archive:
        for item in archive.infolist():
            if item.filename.startswith('BOOT-INF/classes/') and item.filename.endswith('.class'):
                path = support / item.filename[len('BOOT-INF/classes/'):]
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(archive.read(item))
    java = Path('/Users/star/Library/Java/JavaVirtualMachines/graalvm-jdk-21.0.7/Contents/Home/bin')
    dependencies = (ROOT / 'evidence/environment/dependencies.classpath').read_text().strip()
    classpath = str(support) + os.pathsep + dependencies
    sources = sorted((ROOT / 'server/src/main/java/com/shenzhenenergy/newplatform/knowledge/storage').glob('*.java'))
    sources.extend(ROOT / 'server/src/main/java/com/shenzhenenergy/newplatform/knowledge' / name
                   for name in ('FileService.java', 'KnowledgeTypes.java'))
    compile_command = [str(java / 'javac'), '--release', '21', '-proc:none', '-classpath', classpath,
                       '-d', str(classes), *map(str, sources)]
    compiled = subprocess.run(compile_command, cwd=ROOT, capture_output=True, text=True)
    EVIDENCE.mkdir(parents=True, exist_ok=True)
    (EVIDENCE / 'direct-compile.log').write_text(compiled.stdout + compiled.stderr)
    assert compiled.returncode == 0, '定向编译失败'
    bucket = 'newplatform-storage-direct-' + uuid.uuid4().hex
    assert s3('PUT', bucket)[0] in (200, 204)
    command = [str(java / 'jshell'), '-J-Duser.language=en', '-J-Duser.country=US', '--class-path', str(classes) + os.pathsep + classpath,
        '-R-Dstorage.app=' + str(APP), '-R-Dstorage.output=' + str(output), '-R-Dstorage.bucket=' + bucket,
        str(ROOT / 'scripts/verification/storage/direct.jsh')]
    result = subprocess.run(command, cwd=ROOT, capture_output=True, text=True, timeout=90)
    combined = result.stdout + result.stderr
    (EVIDENCE / 'direct-probe.log').write_text(combined)
    matched = re.search(r'STORAGE_DIRECT_RESULT passed=(\d+) failed=(\d+)', combined)
    passed = len(re.findall('^PASS ', combined, re.M))
    failed = len(re.findall('^FAIL ', combined, re.M))
    valid = result.returncode == 0 and matched and int(matched[1]) == passed == 9 and int(matched[2]) == failed == 0
    valid = valid and not re.search(r'(?m)^Error:|\|\s+Error:|\|\s+Exception|^错误:', combined)
    report = {'cwd': str(ROOT), 'compileCommand': compile_command, 'compileExit': compiled.returncode,
        'command': command, 'processExit': result.returncode, 'wrapperExit': 0 if valid else 1, 'passed': passed,
        'failed': failed, 'sourceSha256': source_hashes(), 'output': str(output), 'valid': bool(valid)}
    (EVIDENCE / 'direct-result.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
    for line in combined.splitlines():
        if line.startswith(('PASS ', 'FAIL ', 'STORAGE_DIRECT_RESULT')):
            print(line)
    print('STORAGE_DIRECT_WRAPPER_' + ('PASSED' if valid else 'FAILED'))
    return 0 if valid else 1


if __name__ == '__main__':
    sys.exit(main())
