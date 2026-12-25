#!/usr/bin/env python3
"""隔离 PostgreSQL schema 的真实领域服务验收；不启动服务器，不写业务 schema。"""
from pathlib import Path
import hashlib
import json
import os
import re
import shlex
import subprocess
import sys
import uuid
import zipfile
from urllib.parse import urlsplit

import psycopg2
from psycopg2 import sql

ROOT = Path(__file__).resolve().parents[3]
SOURCE = Path(__file__).resolve().parent
JAVA = Path('/Users/star/Library/Java/JavaVirtualMachines/graalvm-jdk-21.0.7/Contents/Home/bin')


def settings():
    """只解析 DB 标量，不执行 local.env，也不将值写入日志。"""
    values = {}
    if os.getenv('RUNTIME_DATABASE_TEST_URL'):
        values = {'NEWPLATFORM_DB_' + name: os.environ['RUNTIME_DATABASE_TEST_' + name]
                  for name in ('URL', 'USER', 'PASSWORD')}
    else:
        for line in (ROOT / 'runtime/config/local.env').read_text().splitlines():
            match = re.fullmatch(r'\s*(?:export\s+)?(NEWPLATFORM_DB_(?:URL|USER|PASSWORD))=(.*)', line)
            if match:
                parts = shlex.split(match[2], comments=True, posix=True)
                if len(parts) != 1:
                    raise ValueError('DB setting must be one scalar')
                values[match[1]] = parts[0]
    parsed = urlsplit(values['NEWPLATFORM_DB_URL'].removeprefix('jdbc:'))
    if parsed.hostname not in ('127.0.0.1', 'localhost') or parsed.port not in (5432, 19429) or parsed.path != '/agent_platform':
        raise ValueError('Refusing a database outside the authorized loopback target')
    return values


def main():
    run_id = uuid.uuid4().hex[:12]
    output = ROOT / 'evidence/runtime-database' / ('acceptance-' + run_id)
    output.mkdir(parents=True)
    schema = 'newplatform_content_test_' + run_id
    report = {'cwd': str(ROOT), 'wrapperCommand': [sys.executable, str(SOURCE / 'run_acceptance.py')],
              'schema': schema, 'output': str(output), 'commands': [],
              'schemaCreated': False, 'schemaDropped': False, 'authenticationTested': False, 'valid': False}
    connection = None
    values = {}
    def command(arguments, env=None):
        result = subprocess.run(list(map(str, arguments)), cwd=ROOT, env=env, capture_output=True,
                                text=True, timeout=180)
        index = len(report['commands'])
        # 子进程只接收合成凭证或通过环境读取 DB 登录；不输出环境和真实秘密。
        (output / ('command-%02d.log' % index)).write_text(result.stdout + result.stderr)
        report['commands'].append({'cwd': str(ROOT), 'command': list(map(str, arguments)),
                                   'exitCode': result.returncode, 'log': 'command-%02d.log' % index})
        return result
    try:
        report['stage'] = 'read_db_settings'
        values = settings()
        parsed = urlsplit(values['NEWPLATFORM_DB_URL'].removeprefix('jdbc:'))
        report['stage'] = 'connect_loopback_database'
        connection = psycopg2.connect(host=parsed.hostname, port=parsed.port, dbname=parsed.path[1:],
                                     user=values['NEWPLATFORM_DB_USER'], password=values['NEWPLATFORM_DB_PASSWORD'])
        connection.autocommit = True
        with connection.cursor() as cursor:
            report['stage'] = 'create_isolated_schema'
            cursor.execute(sql.SQL('CREATE SCHEMA {}').format(sql.Identifier(schema)))
            report['schemaCreated'] = True
            cursor.execute(sql.SQL('SET search_path TO {}').format(sql.Identifier(schema)))
            report['ddlFiles'] = []
            for directory in ('create', 'constraints'):
                for path in sorted((ROOT / 'db/002_relational' / directory).glob('*.sql')):
                    report['stage'] = str(path.relative_to(ROOT))
                    cursor.execute(path.read_text())
                    report['ddlFiles'].append(str(path.relative_to(ROOT)))
        support = output / 'application'
        report['stage'] = 'extract_built_jar'
        libs = output / 'lib'
        support.mkdir()
        libs.mkdir()
        jar = ROOT / 'evidence/runtime-database/build/target/newplatform-server-1.0.0.jar'
        report['jarSha256'] = hashlib.sha256(jar.read_bytes()).hexdigest()
        report['sourceSha256'] = {str(p.relative_to(ROOT)): hashlib.sha256(p.read_bytes()).hexdigest()
            for p in (ROOT / 'server/src/main').rglob('*') if p.is_file() and p.suffix in ('.java', '.xml')}
        with zipfile.ZipFile(jar) as archive:
            for item in archive.infolist():
                if item.is_dir():
                    continue
                if item.filename.startswith('BOOT-INF/classes/'):
                    path = support / item.filename.removeprefix('BOOT-INF/classes/')
                elif item.filename.startswith('BOOT-INF/lib/') and item.filename.endswith('.jar'):
                    path = libs / Path(item.filename).name
                else:
                    continue
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(archive.read(item))
        classpath = os.pathsep.join([str(support), *map(str, sorted(libs.glob('*.jar')))])
        classes = output / 'classes'
        classes.mkdir()
        report['stage'] = 'compile_acceptance'
        compile_result = command([JAVA / 'javac', '--release', '21', '-proc:none', '-cp', classpath,
                                  '-d', classes, SOURCE / 'RuntimeDatabaseAcceptance.java'])
        if compile_result.returncode:
            raise RuntimeError('acceptance compilation failed')
        temporary = output / 'temporary'
        temporary.mkdir()
        environment = dict(os.environ)
        # 合成脚本使用已确认的系统Python，排除开发机Homebrew/用户启动器影响。
        environment['PATH'] = '/usr/bin:/bin:/usr/sbin:/sbin'
        report['testProcessPath'] = environment['PATH']
        environment.update({'RUNTIME_TEST_DB_URL': 'jdbc:postgresql://' + parsed.netloc + parsed.path + '?currentSchema=' + schema,
                            'RUNTIME_TEST_DB_USER': values['NEWPLATFORM_DB_USER'],
                            'RUNTIME_TEST_DB_PASSWORD': values['NEWPLATFORM_DB_PASSWORD'],
                            'RUNTIME_TEST_SCHEMA': schema, 'RUNTIME_TEST_OUTPUT': str(output),
                            'RUNTIME_DATABASE_ACCEPTANCE_ENV': 'synthetic-environment-secret'})
        report['stage'] = 'run_database_acceptance'
        result = command([JAVA / 'java', '-Djava.io.tmpdir=' + str(temporary), '-cp',
                          str(classes) + os.pathsep + classpath, 'RuntimeDatabaseAcceptance'], environment)
        if (output / 'checks.json').exists():
            report['checks'] = json.loads((output / 'checks.json').read_text())
        baseline = ROOT / 'evidence/runtime-database/baseline/SecretService.java'
        red_classes = output / 'baseline-classes'
        red_classes.mkdir()
        report['stage'] = 'compile_original_failure_probe'
        red_compile = command([JAVA / 'javac', '--release', '21', '-proc:none', '-cp', classpath,
                               '-d', red_classes, baseline, SOURCE / 'BaselineSecretProbe.java'])
        if red_compile.returncode:
            raise RuntimeError('baseline compilation failed')
        report['stage'] = 'run_original_failure_probe'
        red = command([JAVA / 'java', '-cp', str(red_classes) + os.pathsep + classpath,
                       'BaselineSecretProbe', str(output / 'runtime-b')])
        report['redObserved424'] = red.returncode == 3 and 'BASELINE_EMPTY_RUNTIME_424' in red.stdout
        report['sourceUnchangedDuringRun'] = all(hashlib.sha256((ROOT / p).read_bytes()).hexdigest() == h
                                                for p, h in report['sourceSha256'].items())
        checks = report.get('checks', {})
        report['valid'] = bool(result.returncode == 0 and checks.get('failed') == 0
                               and checks.get('passed', 0) >= 35 and report['redObserved424']
                               and report['sourceUnchangedDuringRun'])
    except Exception as error:
        # 数据库异常可能带连接信息；仅记录类型，不写异常原文。
        report['failureType'] = type(error).__name__
        if isinstance(error, psycopg2.Error):
            report['failureSqlState'] = error.pgcode
            primary = error.diag.message_primary or ''
            for value in values.values():
                if value:
                    primary = primary.replace(value, '[redacted]')
            report['failureMessage'] = primary
    finally:
        if connection is not None:
            try:
                with connection.cursor() as cursor:
                    if report['schemaCreated']:
                        cursor.execute(sql.SQL('DROP SCHEMA {} CASCADE').format(sql.Identifier(schema)))
                    cursor.execute('SELECT count(*) FROM pg_namespace WHERE nspname=%s', (schema,))
                    report['schemaDropped'] = cursor.fetchone()[0] == 0
            except Exception as error:
                report['cleanupFailureType'] = type(error).__name__
                report['valid'] = False
            connection.close()
        report['valid'] = report['valid'] and report['schemaDropped']
        report['wrapperExit'] = 0 if report['valid'] else 1
        (output / 'result.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
        print(json.dumps({k: report[k] for k in ('output', 'schema', 'schemaDropped', 'valid', 'wrapperExit')}, ensure_ascii=False))
    return report['wrapperExit']


if __name__ == '__main__':
    sys.exit(main())
