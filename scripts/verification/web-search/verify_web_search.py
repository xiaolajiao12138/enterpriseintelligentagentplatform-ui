#!/usr/bin/env python3
"""联网搜索隔离验收：仅回环HTTP、合成凭证及内存Mapper，不访问真实数据库。"""
from pathlib import Path
import argparse
import hashlib
import json
import os
import re
import subprocess
import zipfile

ROOT = Path(__file__).resolve().parents[3]
JAVA = Path('/Users/star/Library/Java/JavaVirtualMachines/graalvm-jdk-21.0.7/Contents/Home/bin')
OUTPUT = ROOT / 'evidence/web-search-20261028/checks'
SOURCE_ROOT = ROOT / 'server/src/main/java/com/shenzhenenergy/newplatform'
SOURCE_NAMES = (
    'capabilities/WebSearchService.java', 'capabilities/CapabilityHttpClient.java',
    'capabilities/CapabilitySupport.java', 'capabilities/CapabilityService.java',
    'capabilities/ToolInputSchema.java',
    'assets/ResourceService.java', 'assets/ResourceController.java',
    'persistence/assets/ResourceCatalogFilter.java', 'persistence/assets/ResourceCatalogMapper.java',
    'persistence/assets/AssetDefinitionCodec.java', 'persistence/assets/AssetFieldCoverage.java',
    'identity/AccessService.java', 'identity/IdentityService.java',
    'identity/Actor.java', 'identity/ExecutionScope.java', 'core/SecretService.java',
)


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest() if path.is_file() else None


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--phase', choices=('red', 'green'), default='green')
    parser.add_argument('--output', type=Path, default=OUTPUT)
    args = parser.parse_args()
    output = args.output.resolve() / args.phase
    output.mkdir(parents=True, exist_ok=True)
    sources = [SOURCE_ROOT / name for name in SOURCE_NAMES]
    resource = ROOT / 'server/src/main/resources/mapper/assets/ResourceCatalogMapper.xml'
    probe = Path(__file__).with_name('verify_web_search_api_before.jsh') if args.phase == 'red' else Path(__file__).with_suffix('.jsh')
    inputs = sources + [resource, probe, Path(__file__)]
    hashes = {str(path.relative_to(ROOT)): digest(path) for path in inputs}
    record = {'phase': args.phase, 'sourceSha256': hashes}

    def finish(valid):
        record['valid'] = bool(valid)
        (output / 'result.json').write_text(json.dumps(record, ensure_ascii=False, indent=2) + '\n')
        print('WEB_SEARCH_WRAPPER ' + ('PASS' if valid else 'FAIL') + ' ' + str(output / 'result.json'))
        return 0 if valid else 1

    if args.phase != 'red' and not sources[0].is_file():
        record.update(failure='WebSearchService.java public API absent', processExit=None,
                      passed=0, failed=1, sourceStable=all(digest(path) == hashes[str(path.relative_to(ROOT))] for path in inputs))
        (output / 'probe.log').write_text('FAIL web-search-public-api: WebSearchService.java does not exist\n')
        return finish(False)

    cache = ROOT / 'evidence/artifact-publication-20261028/red'
    if not (cache / 'libraries').is_dir() or not (cache / 'support-classes').is_dir():
        cache = OUTPUT / 'dependencies'
        cache.mkdir(exist_ok=True)
        with zipfile.ZipFile(ROOT / 'server/target/newplatform-server-1.0.0.jar') as archive:
            for item in archive.infolist():
                if item.filename.startswith('BOOT-INF/classes/') and item.filename.endswith('.class'):
                    target = cache / 'support-classes' / item.filename.removeprefix('BOOT-INF/classes/')
                elif item.filename.startswith('BOOT-INF/lib/') and item.filename.endswith('.jar'):
                    target = cache / 'libraries' / Path(item.filename).name
                else:
                    continue
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(archive.read(item))
    classes = output / 'classes'
    classes.mkdir(exist_ok=True)
    cp_parts = [str(classes), str(ROOT / 'evidence/artifact-publication-20261028/green/classes'),
                str(cache / 'support-classes'), *map(str, sorted((cache / 'libraries').glob('*.jar')))]
    classpath = os.pathsep.join(cp_parts if args.phase == 'green' else cp_parts[2:])
    compile_command = [str(JAVA / 'javac'), '--release', '21', '-proc:none', '-classpath', classpath,
                       '-d', str(classes), *map(str, sources)]
    if args.phase == 'green':
        compiled = subprocess.run(compile_command, cwd=ROOT, capture_output=True, text=True)
        (output / 'compile.log').write_text(compiled.stdout + compiled.stderr)
        record.update(compileCommand=compile_command, compileExit=compiled.returncode)
        if compiled.returncode:
            return finish(False)
    else:
        baseline = cache / 'support-classes/com/shenzhenenergy/newplatform/capabilities/CapabilityService.class'
        record.update(baseline=str(baseline), baselineSha256=digest(baseline),
                      baselineContainsWebSearch=(baseline.with_name('WebSearchService.class').exists()))
    command = [str(JAVA / 'jshell'), '--class-path', classpath,
               '-R-Dwebsearch.output=' + str(output), '-R-Dwebsearch.root=' + str(ROOT), str(probe)]
    environment = dict(os.environ)
    environment['JAVA_TOOL_OPTIONS'] = '-Djava.util.prefs.userRoot=' + str(output / 'preferences')
    try:
        result = subprocess.run(command, cwd=ROOT, env=environment, capture_output=True, text=True, timeout=150)
    except subprocess.TimeoutExpired as error:
        (output / 'probe.log').write_text(str(error))
        record.update(processExit=None, failure='JShell exceeded 150 second wrapper deadline')
        return finish(False)
    combined = result.stdout + result.stderr
    (output / 'probe.log').write_text(combined)
    passed = len(re.findall(r'^PASS ', combined, re.M))
    failed = len(re.findall(r'^FAIL ', combined, re.M))
    expected = 1 if args.phase == 'red' else len(re.findall(r'^verify\(', probe.read_text(), re.M))
    marker = re.search(r'WEB_SEARCH_RESULT: passed=(\d+), failed=(\d+)', combined)
    stable = all(digest(path) == hashes[str(path.relative_to(ROOT))] for path in inputs)
    valid = (result.returncode == 0 and marker and int(marker[1]) == passed and int(marker[2]) == failed
             and passed == expected and failed == 0 and stable
             and not re.search(r'(?m)^Error:|\|  Error:|^\|\s+Exception|^错误:', combined))
    record.update(command=command, processExit=result.returncode, passed=passed, failed=failed,
                  expected=expected, sourceStable=stable)
    for line in combined.splitlines():
        if line.startswith(('PASS ', 'FAIL ', 'WEB_SEARCH_RESULT:', 'NOTE ')):
            print(line)
    return finish(valid)


if __name__ == '__main__':
    raise SystemExit(main())
