#!/usr/bin/env python3
"""按校验摘要串行执行87表的增量DDL；默认仅检查，绝不连接旧业务容器。"""
import argparse
import datetime as dt
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess

ROOT = Path(__file__).resolve().parents[2]
CONTAINER = 'agentcode-postgres92'
BANNED = re.compile(r'\bJSONB\b|\bON\s+CONFLICT\b|\bSKIP\s+LOCKED\b|\bLATERAL\b|'
    r'\bFILTER\s*\(\s*WHERE|\bGENERATED\b|\bCREATE\s+(?:UNIQUE\s+)?INDEX\s+IF\s+NOT\s+EXISTS|'
    r'\bADD\s+COLUMN\s+IF\s+NOT\s+EXISTS', re.I)


def stripped(sql):
    """移除DDL注释后扫描版本不支持的语法，保留原文件用于执行。"""
    return re.sub(r'/\*.*?\*/|--[^\n]*', '', sql, flags=re.S)


def run(database, sql):
    """在授权容器内参数固定的psql提交DDL；日志不包含连接凭证。"""
    return subprocess.run(['docker', 'exec', '-i', CONTAINER, 'psql', '-X', '-qAt',
        '-v', 'ON_ERROR_STOP=1', '-U', 'postgres', '-d', database], input=sql, text=True,
        capture_output=True, timeout=180)


def main():
    """验证目标身份、语法和版本账本后原子执行一阶段DDL，重复运行只跳过相同摘要。"""
    parser = argparse.ArgumentParser()
    parser.add_argument('--database', default='agent_platform')
    parser.add_argument('--schema', default='newplatform')
    parser.add_argument('--phase', choices=['create', 'constraints'], default='create')
    parser.add_argument('--apply', action='store_true')
    args = parser.parse_args()
    if not re.fullmatch(r'agent_platform|newplatform_[a-z0-9_]+', args.database):
        raise ValueError('数据库必须是agent_platform或newplatform_开头的隔离库')
    if not re.fullmatch(r'newplatform(?:_[a-z0-9_]+)?', args.schema):
        raise ValueError('目标schema必须是newplatform或其隔离演练模式')
    directory = ROOT / 'db' / '002_relational' / args.phase
    files = sorted(directory.glob('*.sql'))
    if not files:
        raise ValueError('没有当前阶段DDL文件')
    definitions = []
    tables = []
    for path in files:
        sql = path.read_text()
        check = stripped(sql)
        if BANNED.search(check):
            raise ValueError('DDL使用PostgreSQL9.2不支持的语法：' + path.name)
        if re.search(r'\b(?:DROP|TRUNCATE|SET\s+search_path|COMMIT|ROLLBACK)\b', check, re.I):
            raise ValueError('片段包含超出增量范围的命令：' + path.name)
        checksum = hashlib.sha256(sql.encode()).hexdigest()
        # create与constraints首字母相同；分别记录建表(c)和外键(f)，防止误判摘要漂移。
        phase_code = 'c' if args.phase == 'create' else 'f'
        prefix = '002_' + phase_code + '_' + path.stem.replace('-', '_')
        version = prefix + '_' + checksum[:10]
        if len(version) > 40:
            raise ValueError('迁移版本标识超过原账本40字符')
        definitions.append((path, sql, prefix, version, checksum))
        tables.extend(re.findall(r'\bCREATE\s+TABLE\s+([a-z0-9_]+)', check, re.I))
    if len(tables) != len(set(tables)):
        raise ValueError('DDL文件重复声明同名表')
    identity = run(args.database, 'SELECT current_database(),current_setting(\'server_version_num\');')
    identity_value = identity.stdout.strip().split('|') if not identity.returncode else []
    if len(identity_value) != 2 or identity_value[0] != args.database or identity_value[1] not in ('90204', '90223'):
        raise RuntimeError('数据库身份或PostgreSQL9.2版本核验失败')
    server_version_num = int(identity_value[1])
    schema_exists = run(args.database, "SELECT count(*) FROM pg_namespace WHERE nspname='" + args.schema + "';")
    if schema_exists.returncode:
        raise RuntimeError('无法读取schema目录')
    exists = schema_exists.stdout.strip() == '1'
    ledger_exists = run(args.database, "SELECT count(*) FROM information_schema.tables WHERE table_schema='" +
                        args.schema + "' AND table_name='schema_migration';")
    versions = set()
    if ledger_exists.stdout.strip() == '1':
        state = run(args.database, 'SELECT version FROM "' + args.schema + '".schema_migration;')
        if state.returncode:
            raise RuntimeError('无法读取版本账本')
        versions = set(state.stdout.splitlines())
    selected = []
    for entry in definitions:
        path, sql, prefix, version, checksum = entry
        previous = [x for x in versions if x.startswith(prefix + '_')]
        if previous and previous != [version]:
            raise RuntimeError('已执行的DDL摘要发生改变，请在新演练schema重试：' + path.name)
        if not previous:
            selected.append(entry)
    report = {'database': args.database, 'schema': args.schema, 'phase': args.phase,
        'serverVersionNum': server_version_num, 'apply': args.apply, 'tables': tables,
        'files': [{'path': str(p.relative_to(ROOT)), 'sha256': h, 'version': v,
                   'alreadyApplied': v in versions} for p, _, _, v, h in definitions]}
    if args.apply:
        commands = ['BEGIN;', 'SELECT pg_advisory_xact_lock(73190204);']
        if not exists:
            commands.append('CREATE SCHEMA "' + args.schema + '" AUTHORIZATION newplatform_app;')
        commands.extend(['SET LOCAL ROLE newplatform_app;', 'SET LOCAL search_path TO "' + args.schema + '";'])
        if ledger_exists.stdout.strip() != '1':
            commands.append('CREATE TABLE schema_migration (version VARCHAR(40) PRIMARY KEY, applied_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP);')
        for _, sql, _, version, _ in selected:
            commands.extend([sql, "INSERT INTO schema_migration(version) VALUES ('" + version + "');"])
        commands.append('COMMIT;')
        result = run(args.database, '\n'.join(commands))
        os.umask(0o077)
        evidence = ROOT / 'evidence' / 'relational' / 'ddl'
        evidence.mkdir(parents=True, exist_ok=True)
        stem = dt.datetime.now(dt.timezone.utc).strftime('%Y%m%d_%H%M%S') + '_' + args.database + '_' + args.phase
        (evidence / (stem + '.log')).write_text(result.stdout + '\n' + result.stderr)
        report.update({'exit': result.returncode, 'appliedFiles': len(selected), 'log': str(evidence / (stem + '.log'))})
        (evidence / (stem + '.json')).write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
        if result.returncode:
            raise RuntimeError('DDL事务失败且已回滚，详见本任务受限DDL日志：' + str(evidence / (stem + '.log')))
    print(json.dumps({'marker': 'RELATIONAL_DDL_APPLIED' if args.apply else 'RELATIONAL_DDL_PREFLIGHT_OK',
                      'database': args.database, 'schema': args.schema, 'phase': args.phase,
                      'files': len(files), 'pendingFiles': len(selected), 'tableCount': len(tables)}, ensure_ascii=False))


if __name__ == '__main__':
    main()
