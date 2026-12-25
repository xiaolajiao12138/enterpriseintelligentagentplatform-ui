#!/usr/bin/env python3
"""仅在独立演练副本验证迁移幂等及源/目标变化拒绝，不操作正式数据库。"""
import argparse
import datetime as dt
import json
import os
from pathlib import Path
import re
import subprocess

ROOT = Path(__file__).resolve().parents[3]


def sql(database, statement):
    """通过本任务容器执行固定SQL，错误不回显业务数据或凭证。"""
    result = subprocess.run(['docker', 'exec', '-i', 'agentcode-postgres92', 'psql', '-X', '-qAt',
        '-v', 'ON_ERROR_STOP=1', '-U', 'postgres', '-d', database], input=statement,
        text=True, capture_output=True, timeout=60)
    if result.returncode:
        raise RuntimeError('GUARD_SQL_FAILED')
    return result.stdout.strip()


def main():
    """对已经完成迁移的专用副本注入可恢复的版本变化，再检查拒绝及恢复后续跑。"""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--database', required=True)
    args = parser.parse_args()
    if not re.fullmatch(r'newplatform_restore_[0-9]{8}_[0-9]{6}', args.database):
        parser.error('只允许单独分配的时间戳演练副本，禁止postgres')
    identity = sql(args.database, "SELECT current_database(),current_setting('server_version_num');")
    identity_parts = identity.split('|')
    assert len(identity_parts) == 2 and identity_parts[0] == args.database and identity_parts[1] in ('90204', '90223')
    server_version_num = int(identity_parts[1])
    assert sql(args.database, "SELECT count(*) FROM newplatform.migration_batch WHERE batch_status='IMPORTED';") == '1'
    out = ROOT / 'evidence/relational/migration-live' / dt.datetime.now(dt.timezone.utc).strftime('%Y%m%d_%H%M%S')
    out.mkdir(parents=True)
    environment = dict(os.environ)
    environment['NEWPLATFORM_DB_URL'] = 'jdbc:postgresql://127.0.0.1:5432/' + args.database + '?currentSchema=newplatform'
    command = ['bash', 'scripts/migration/migrate.sh', '--source-schema', 'newplatform', '--target-schema',
               'newplatform', '--phase', 'import', '--retained-fixtures', 'scripts/migration/retained-fixtures.json']
    results = []

    def invoke(name, code=None):
        result = subprocess.run(command, cwd=ROOT, env=environment, text=True, capture_output=True, timeout=240)
        output = result.stdout + result.stderr
        for key in ('NEWPLATFORM_DB_USER', 'NEWPLATFORM_DB_PASSWORD'):
            if environment.get(key):
                output = output.replace(environment[key], '[REDACTED_SECRET]')
        (out / (name + '.log')).write_text(output)
        records = []
        for line in result.stdout.splitlines():
            try:
                records.append(json.loads(line))
            except ValueError:
                pass
        # 预检拒绝以issues返回；导入中的事务失败以顶层errorCode返回，两者都须非零退出。
        rejected = any(x.get('errorCode') == code or (x.get('ok') is False and
            any(issue.get('errorCode') == code for issue in x.get('issues', []))) for x in records)
        passed = (result.returncode == 0 and any(x.get('ok') is True for x in records)) if code is None else (
            result.returncode != 0 and rejected)
        if code is None:
            committed = [x for x in records if x.get('event') == 'kind_committed']
            passed = passed and len(committed) == 51 and all(x.get('skipped') is True for x in committed)
        results.append({'case': name, 'expectedError': code, 'exit': result.returncode, 'passed': passed})
        (out / 'result.json').write_text(json.dumps({'database': args.database, 'serverVersionNum': server_version_num,
            'cases': results}, indent=2) + '\n')
        assert passed, name
        print('PASS MIGRATION_GUARD_' + name, flush=True)

    invoke('idempotent')
    # 修改的只有专用副本一行版本，finally恢复原值；不改payload、时间或删除状态。
    source_filter = "kind='organization' AND id=(SELECT id FROM newplatform.platform_record WHERE kind='organization' ORDER BY id LIMIT 1)"
    sql(args.database, 'UPDATE newplatform.platform_record SET version=version+1 WHERE ' + source_filter + ';')
    try:
        invoke('source_changed', 'SOURCE_CHANGED')
    finally:
        sql(args.database, 'UPDATE newplatform.platform_record SET version=version-1 WHERE ' + source_filter + ';')
    target_filter = 'id=(SELECT id FROM newplatform.runtime_run ORDER BY id LIMIT 1)'
    sql(args.database, 'UPDATE newplatform.runtime_run SET row_version=row_version+1 WHERE ' + target_filter + ';')
    try:
        invoke('target_changed', 'TARGET_CHANGED')
    finally:
        sql(args.database, 'UPDATE newplatform.runtime_run SET row_version=row_version-1 WHERE ' + target_filter + ';')
    invoke('restored_idempotent')
    print('MIGRATION_GUARDS_PASSED checks=' + str(len(results)))


if __name__ == '__main__':
    main()
