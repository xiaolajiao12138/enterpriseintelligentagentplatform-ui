#!/usr/bin/env python3
"""编译及执行真实PG9.2附件竞态；默认只准备，显式--run才新增唯一前缀合成记录。"""
from pathlib import Path
import argparse
import ast
import hashlib
import json
import os
import re
import shlex
import subprocess
import sys
import uuid
import zipfile

ROOT = Path(__file__).resolve().parents[3]
JDK = Path('/Users/star/Library/Java/JavaVirtualMachines/graalvm-jdk-21.0.7/Contents/Home')


def digest(path):
    """分块计算JAR和源码摘要，冻结执行所用实际字节。"""
    hashed = hashlib.sha256()
    with path.open('rb') as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b''):
            hashed.update(block)
    return hashed.hexdigest()


def configuration(path):
    """只解析本地env的字面量，不执行shell或回显连接凭证。"""
    values = {}
    for line in path.read_text().splitlines():
        match = re.match(r'^\s*(?:export\s+)?([A-Za-z_][A-Za-z0-9_]*)=(.*)$', line)
        if match:
            tokens = shlex.split(match[2], comments=True)
            values[match[1]] = ' '.join(tokens)
    return values


def main():
    """实际命令、退出码与断言写入独占证据目录；无任何服务启停或自动清理。"""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--run', action='store_true', help='新JAR就绪后执行真实PG合成数据验收')
    parser.add_argument('--jar', type=Path, default=ROOT / 'server/target/newplatform-server-1.0.0.jar')
    parser.add_argument('--env-file', type=Path, default=ROOT / 'runtime/config/local.env')
    args = parser.parse_args()
    output = ROOT / 'evidence/gaps/knowledge-race' / (('live-' if args.run else 'prepare-') + uuid.uuid4().hex[:10])
    output.mkdir(parents=True)
    record = {'cwd': str(ROOT), 'mode': 'live' if args.run else 'compile-only', 'commands': [], 'success': False, 'sourceSha256': {}}
    credentials = {}

    def scrub(text):
        """驱动报错也不落盘数据库URL、用户名或密码。"""
        for key in ('KNOWLEDGE_RACE_DB_URL', 'KNOWLEDGE_RACE_DB_PASSWORD', 'KNOWLEDGE_RACE_DB_USER'):
            value = credentials.get(key)
            if value:
                text = text.replace(value, '[REDACTED_CREDENTIAL]')
        return text

    def execute(label, command, environment, timeout):
        """始终落盘真实退出码；超时也保留已输出内容而不伪装成功。"""
        item = {'name': label, 'cwd': str(ROOT), 'command': command}
        try:
            result = subprocess.run(command, cwd=ROOT, env=environment, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=timeout)
            text = result.stdout
            item['exitCode'] = result.returncode
        except subprocess.TimeoutExpired as failure:
            text = failure.stdout or ''
            if isinstance(text, bytes): text = text.decode(errors='replace')
            item.update(exitCode=None, timeoutSeconds=timeout)
        clean = scrub(text)
        (output / (label + '.log')).write_text(clean)
        item['log'] = str((output / (label + '.log')).relative_to(ROOT))
        record['commands'].append(item)
        return item.get('exitCode'), clean

    try:
        ast.parse(Path(__file__).read_text())
        jar = args.jar.resolve()
        record['jar'] = str(jar)
        record['jarSha256'] = digest(jar)
        source = ROOT / 'scripts/verification/gaps/knowledge_attachment_race.jsh'
        maintained = [source, Path(__file__), *[ROOT / 'server/src/main/java/com/shenzhenenergy/newplatform' / name for name in ('knowledge/FileService.java', 'knowledge/PersonalFileCatalog.java', 'runtime/RunService.java', 'core/RecordStore.java', 'identity/AccessService.java', 'identity/IdentityService.java')], ROOT / 'server/src/main/resources/mapper/core/RecordMapper.xml']
        record['sourceSha256'] = {str(path.relative_to(ROOT)): digest(path) for path in maintained}
        classes = output / 'jar-classes'; classes.mkdir()
        cached = (ROOT / 'evidence/environment/dependencies.classpath').read_text().strip().split(os.pathsep)
        available = {Path(path).name: Path(path) for path in cached if Path(path).is_file()}
        dependencies = []
        with zipfile.ZipFile(jar) as archive:
            for item in archive.infolist():
                if item.is_dir(): continue
                if item.filename.startswith('BOOT-INF/classes/'):
                    relative = item.filename.removeprefix('BOOT-INF/classes/')
                    destination = classes / relative
                    assert destination.resolve().is_relative_to(classes.resolve()), 'JAR相对路径越界'
                    destination.parent.mkdir(parents=True, exist_ok=True)
                    destination.write_bytes(archive.read(item))
                elif item.filename.startswith('BOOT-INF/lib/') and item.filename.endswith('.jar'):
                    name = Path(item.filename).name
                    if name in available:
                        dependencies.append(available[name])
                    else:
                        destination = output / 'dependencies' / name
                        destination.parent.mkdir(exist_ok=True)
                        destination.write_bytes(archive.read(item)); dependencies.append(destination)
        assert record['jarSha256'] == digest(jar), '准备期间JAR变化，等待主代理冻结后重试'
        xml = (classes / 'mapper/core/RecordMapper.xml').read_text()
        lock = re.search(r'<select\b[^>]*\bid="lock"[^>]*>', xml)
        assert lock, '打包JAR未包含生产Mapper lock语句'
        record['productionLockSelect'] = lock[0]
        if args.run:
            assert 'flushCache="true"' in lock[0] and 'useCache="false"' in lock[0], '新JAR的lock必须包含已授权缓存修复'
            assert xml == (ROOT / 'server/src/main/resources/mapper/core/RecordMapper.xml').read_text(), 'JAR中的Mapper与当前冻结源码不同'
        (output / 'production-RecordMapper.xml').write_text(xml)
        old_lock = re.sub(r'\s+(?:flushCache|useCache)="[^"]*"', '', lock[0])
        (output / 'control-RecordMapper.xml').write_text(xml.replace(lock[0], old_lock, 1))
        java = output / 'KnowledgeAttachmentRace.java'; java.write_text(source.read_text())
        compiled = output / 'probe-classes'; compiled.mkdir()
        classpath = os.pathsep.join(map(str, [classes, *dependencies]))
        environment = dict(os.environ, TMPDIR=str(output))
        compile_command = [str(JDK / 'bin/javac'), '--release', '21', '-proc:none', '-classpath', classpath, '-d', str(compiled), str(java)]
        code, log = execute('compile', compile_command, environment, 75)
        assert code == 0 and (compiled / 'KnowledgeAttachmentRace.class').is_file(), '真实依赖编译失败，见compile.log'
        if args.run:
            local = configuration(args.env_file)
            for target, key in [('KNOWLEDGE_RACE_DB_URL','NEWPLATFORM_DB_URL'), ('KNOWLEDGE_RACE_DB_USER','NEWPLATFORM_DB_USER'), ('KNOWLEDGE_RACE_DB_PASSWORD','NEWPLATFORM_DB_PASSWORD'), ('KNOWLEDGE_RACE_SCHEMA','NEWPLATFORM_SCHEMA')]:
                credentials[target] = os.environ.get(target) or local.get(key, '')
            assert all(credentials.values()), '缺少数据库配置，未执行任何合成数据写入'
            assert credentials['KNOWLEDGE_RACE_SCHEMA'] == 'newplatform', '验收仅允许newplatform隔离schema'
            environment.update(credentials)
            java_command = [str(JDK / 'bin/java'), '-Djava.io.tmpdir=' + str(output), '-Djava.util.prefs.userRoot=' + str(output / 'preferences'), '-Dknowledge.race.output=' + str(output), '-classpath', str(compiled) + os.pathsep + classpath, 'KnowledgeAttachmentRace']
            code, log = execute('postgresql-race', java_command, environment, 150)
            marker = re.search(r'KNOWLEDGE_ATTACHMENT_RACE_PASSED checks=(\d+)', log)
            assert code == 0 and marker and len(re.findall(r'^PASS ', log, re.M)) == int(marker[1]) and int(marker[1]) >= 24 and not re.search(r'(?m)^FAIL |^Exception|AssertionError', log), '真实PG断言未全部完成，见postgresql-race.log'
            assertions = json.loads((output / 'assertions.json').read_text())
            assert assertions['passed'] == int(marker[1]), '断言摘要与实际输出计数不一致'
            record['assertions'] = assertions
        record['sourcesUnchanged'] = all(digest(ROOT / path) == sha for path, sha in record['sourceSha256'].items())
        assert record['sourcesUnchanged'], '验证期间相关生产源码或脚本发生变化，证据不验收'
        record['success'] = True
        record['notExecuted'] = [] if args.run else ['真实PG并发：等待主代理新JAR就绪通知后显式--run；本次未建立数据库连接']
    except Exception as failure:
        record['failure'] = scrub(type(failure).__name__ + ': ' + str(failure))
    finally:
        (output / 'result.json').write_text(json.dumps(record, ensure_ascii=False, indent=2) + '\n')
    print(('KNOWLEDGE_ATTACHMENT_RACE_PASSED' if record['success'] else 'KNOWLEDGE_ATTACHMENT_RACE_FAILED') + ' mode=' + record['mode'] + ' evidence=' + str(output.relative_to(ROOT)))
    if not record['success']: print(record.get('failure', 'unknown failure'))
    return 0 if record['success'] else 1


if __name__ == '__main__':
    raise SystemExit(main())
