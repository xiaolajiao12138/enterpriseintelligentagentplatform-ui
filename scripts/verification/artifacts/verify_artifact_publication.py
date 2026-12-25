#!/usr/bin/env python3
"""隔离编译生产源码并核验成果发布；不写共享 target、数据库或运行服务。"""
from pathlib import Path
import argparse
import hashlib
import json
import os
import re
import subprocess
import zipfile


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--phase', choices=('red', 'green'), default='green')
    parser.add_argument('--output-directory', help='单独保存后续回归证据，不覆盖原始红绿灯记录')
    args = parser.parse_args()
    root = Path(__file__).resolve().parents[3]
    output = Path(args.output_directory).resolve() if args.output_directory else root / 'evidence/artifact-publication-20261028' / args.phase
    output.mkdir(parents=True, exist_ok=True)
    java = Path('/Users/star/Library/Java/JavaVirtualMachines/graalvm-jdk-21.0.7/Contents/Home/bin')
    sources = [root / 'server/src/main/java/com/shenzhenenergy/newplatform' / item for item in (
        'runtime/PersonalCapabilityTools.java', 'knowledge/FileService.java', 'knowledge/RunArtifactReader.java',
        'capabilities/ScriptService.java', 'capabilities/CapabilityService.java',
        'runtime/AgentExecution.java', 'runtime/WorkflowEngine.java', 'runtime/RuntimeSchema.java')]
    # 联网搜索接入后，能力入口依赖新适配器；隔离编译同时覆盖其当前源码。
    search = root / 'server/src/main/java/com/shenzhenenergy/newplatform/capabilities/WebSearchService.java'
    if search.exists():
        sources.extend([search, search.with_name('CapabilityHttpClient.java')])
    resource = root / 'server/src/main/resources/scripts/read_run_artifact.py'
    inputs = sources + [resource]
    hashes = {str(p.relative_to(root)): hashlib.sha256(p.read_bytes()).hexdigest() for p in inputs}
    cache = root / 'evidence/artifact-publication-20261028/red'
    if not (cache / 'support-classes').is_dir() or not (cache / 'libraries').is_dir():
        cache = output
        support = cache / 'support-classes'
        support.mkdir(exist_ok=True)
        libraries = cache / 'libraries'
        libraries.mkdir(exist_ok=True)
        with zipfile.ZipFile(root / 'server/target/newplatform-server-1.0.0.jar') as archive:
            for item in archive.infolist():
                if item.filename.startswith('BOOT-INF/classes/') and item.filename.endswith('.class'):
                    target = support / item.filename.removeprefix('BOOT-INF/classes/')
                    assert support in target.parents
                    target.parent.mkdir(parents=True, exist_ok=True)
                    target.write_bytes(archive.read(item))
                elif item.filename.startswith('BOOT-INF/lib/') and item.filename.endswith('.jar'):
                    target = libraries / Path(item.filename).name
                    target.write_bytes(archive.read(item))
    support = cache / 'support-classes'
    jar_paths = sorted(str(p) for p in (cache / 'libraries').glob('*.jar'))
    classes = output / 'classes'
    classes.mkdir(exist_ok=True)
    resource_target = classes / 'scripts/read_run_artifact.py'
    resource_target.parent.mkdir(exist_ok=True)
    resource_target.write_bytes(resource.read_bytes())
    # 历史 classpath 可能仍指向 sibling checkout；使用同一已构建 jar 自带依赖，不安装依赖。
    dependencies = os.pathsep.join(jar_paths)
    classpath = str(support) + os.pathsep + dependencies
    compile_command = [str(java / 'javac'), '--release', '21', '-proc:none', '-classpath', classpath,
                       '-d', str(classes), *map(str, sources)]
    compiled = subprocess.run(compile_command, cwd=root, capture_output=True, text=True)
    (output / 'compile.log').write_text(compiled.stdout + compiled.stderr)
    record = {'phase': args.phase, 'compileCommand': compile_command, 'compileExit': compiled.returncode,
              'sourceSha256': hashes}
    if compiled.returncode:
        record['valid'] = False
        (output / 'result.json').write_text(json.dumps(record, indent=2) + '\n')
        print('ARTIFACT_PUBLICATION_COMPILE_FAILED: ' + str(output / 'compile.log'))
        return 1
    command = [str(java / 'jshell'), '--class-path', str(classes) + os.pathsep + classpath,
               '-R-Dartifact.output=' + str(output), str(root / 'scripts/verification/artifacts/verify_artifact_publication.jsh')]
    environment = dict(os.environ)
    environment['PATH'] = '/usr/bin:/bin:' + environment.get('PATH', '')
    result = subprocess.run(command, cwd=root, env=environment, capture_output=True, text=True, timeout=150)
    combined = result.stdout + result.stderr
    (output / 'probe.log').write_text(combined)
    matched = re.search(r'ARTIFACT_PUBLICATION_RESULT: passed=(\d+), failed=(\d+)', combined)
    passed = len(re.findall(r'^PASS ', combined, re.M))
    failed = len(re.findall(r'^FAIL ', combined, re.M))
    stable = all(hashlib.sha256(p.read_bytes()).hexdigest() == hashes[str(p.relative_to(root))] for p in inputs)
    valid = (result.returncode == 0 and matched and int(matched[1]) == passed and int(matched[2]) == failed
             and passed + failed == 40 and failed == 0 and stable
             and not re.search(r'(?m)^Error:|\|  Error:|^错误:', combined))
    record.update(command=command, processExit=result.returncode, passed=passed, failed=failed,
                  sourceStable=stable, valid=bool(valid))
    (output / 'result.json').write_text(json.dumps(record, indent=2) + '\n')
    for line in combined.splitlines():
        if line.startswith(('PASS ', 'FAIL ', 'ARTIFACT_PUBLICATION_RESULT:')):
            print(line)
    print('ARTIFACT_PUBLICATION_WRAPPER_' + ('PASSED' if valid else 'FAILED'))
    return 0 if valid else 1


if __name__ == '__main__':
    raise SystemExit(main())
