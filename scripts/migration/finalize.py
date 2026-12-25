#!/usr/bin/env python3
"""切换时把旧表交给备份管理员保管，应用角色仅能只读查询；不修改任何源数据。"""
import argparse
import datetime as dt
import json
from pathlib import Path
import re
import subprocess

ROOT = Path(__file__).resolve().parents[2]


def query(database, sql):
    """只使用本任务容器内的管理员连接，不输出连接凭证或失败SQL数据。"""
    result = subprocess.run(['docker', 'exec', '-i', 'agentcode-postgres92', 'psql', '-X', '-qAt',
                             '-v', 'ON_ERROR_STOP=1', '-U', 'postgres', '-d', database],
                            input=sql, text=True, capture_output=True, timeout=60)
    if result.returncode:
        raise RuntimeError('LEGACY_READONLY_DATABASE_OPERATION_FAILED')
    return result.stdout.strip()


def main():
    """显式apply后才撤去旧表写权限；结构和字段对账必须由操作者先完成。"""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--database', default='agent_platform')
    parser.add_argument('--schema', default='newplatform')
    parser.add_argument('--apply', action='store_true')
    args = parser.parse_args()
    if not re.fullmatch(r'agent_platform|newplatform_[a-z0-9_]+', args.database):
        parser.error('只允许agent_platform或newplatform_隔离库')
    if not re.fullmatch(r'newplatform(?:_[a-z0-9_]+)?', args.schema):
        parser.error('只允许本任务schema')
    identity = query(args.database, "SELECT current_database(),current_setting('server_version_num');")
    identity_parts = identity.split('|')
    if len(identity_parts) != 2 or identity_parts[0] != args.database or identity_parts[1] not in ('90204', '90223'):
        raise RuntimeError('DATABASE_IDENTITY_MISMATCH')
    server_version_num = int(identity_parts[1])
    prefix = '"' + args.schema + '".'
    complete = query(args.database, 'SELECT count(*) FROM ' + prefix +
                     "migration_batch WHERE source_schema='" + args.schema + "' AND target_schema='" +
                     args.schema + "' AND batch_status='IMPORTED';")
    if complete != '1':
        raise RuntimeError('SAME_SCHEMA_IMPORT_MUST_COMPLETE_FIRST')
    table = prefix + 'platform_record'
    before = query(args.database, 'SELECT count(*),sum(version) FROM ' + table + ';')
    if args.apply:
        # 应用若仍持有表所有权，即使REVOKE也可重新写；转交既有postgres管理员后只授SELECT。
        query(args.database, 'BEGIN; ALTER TABLE ' + table + ' OWNER TO postgres; '
              'REVOKE ALL ON TABLE ' + table + ' FROM PUBLIC,newplatform_app; '
              'GRANT SELECT ON TABLE ' + table + ' TO newplatform_app; COMMIT;')
    access = query(args.database, "SELECT has_table_privilege('newplatform_app','" + table +
                   "','SELECT'),has_table_privilege('newplatform_app','" + table +
                   "','INSERT'),has_table_privilege('newplatform_app','" + table +
                   "','UPDATE'),has_table_privilege('newplatform_app','" + table +
                   "','DELETE'),has_table_privilege('newplatform_app','" + table + "','TRUNCATE');")
    after = query(args.database, 'SELECT count(*),sum(version) FROM ' + table + ';')
    report = {'database': args.database, 'schema': args.schema, 'serverVersionNum': server_version_num, 'applied': args.apply,
              'sourceCountAndVersionSumUnchanged': before == after,
              'selectOnly': access == 't|f|f|f|f',
              'rollbackBoundary': '只在新表尚无新写入且核对执行水位后，管理员可恢复旧表所有权和写权限；开放新写入后须前向修复。'}
    out = ROOT / 'evidence/relational'
    stamp = dt.datetime.now(dt.timezone.utc).strftime('%Y%m%d_%H%M%S')
    (out / (stamp + '_legacy-readonly.json')).write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
    if before != after or (args.apply and not report['selectOnly']):
        raise RuntimeError('LEGACY_READONLY_VERIFICATION_FAILED')
    print(json.dumps(report, ensure_ascii=False))


if __name__ == '__main__':
    main()
