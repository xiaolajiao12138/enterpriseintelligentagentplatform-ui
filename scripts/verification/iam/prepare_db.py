#!/usr/bin/env python3
"""在本机 PostgreSQL 容器建立 IAM 验收专用数据库和应用配置。"""
from pathlib import Path
import os
import secrets
import subprocess

ROOT = Path(__file__).resolve().parents[3]
PG_CONTAINER = 'agentcode-postgres92'
DATABASE = 'newplatform_iam_acceptance'
ROLE = 'newplatform_iam_app'
RUNTIME = ROOT / 'runtime/fixtures/iam/app'


def psql(database, sql):
    """通过隔离容器中的本地管理员连接执行SQL，不在日志中回显密码。"""
    return subprocess.run(['docker', 'exec', '-i', PG_CONTAINER, 'psql', '-U', 'postgres', '-d', database,
                           '-v', 'ON_ERROR_STOP=1', '-Atq'], input=sql.encode(), check=True, capture_output=True, text=False)


def main():
    """仅创建尚不存在的专用资源，避免重置已有数据库或 schema。"""
    version_num = psql('postgres', 'SHOW server_version_num;').stdout.decode().strip()
    if version_num not in ('90204', '90223'):
        raise RuntimeError('IAM验收只接受PostgreSQL 9.2.4或9.2.23')
    present = psql('postgres', "SELECT (SELECT count(*) FROM pg_database WHERE datname='" + DATABASE + "') || '|' || (SELECT count(*) FROM pg_roles WHERE rolname='" + ROLE + "');").stdout.decode().strip()
    if present != '0|0':
        raise SystemExit('BLOCKED: dedicated acceptance database or role already exists; refusing to replace it')
    password = secrets.token_urlsafe(36)
    psql('postgres', "CREATE ROLE " + ROLE + " LOGIN PASSWORD '" + password + "';\nCREATE DATABASE " + DATABASE + " OWNER " + ROLE + ";\n")
    psql(DATABASE, 'CREATE SCHEMA newplatform AUTHORIZATION ' + ROLE + ';\n')
    initial = (ROOT / 'db/001_initial.sql').read_bytes()
    subprocess.run(['docker', 'exec', '-i', PG_CONTAINER, 'psql', '-U', 'postgres', '-d', DATABASE,
                    '-v', 'ON_ERROR_STOP=1'], input=initial, check=True, stdout=subprocess.DEVNULL)
    psql(DATABASE, 'GRANT ALL PRIVILEGES ON ALL TABLES IN SCHEMA newplatform TO ' + ROLE + ';\nGRANT ALL ON SCHEMA newplatform TO ' + ROLE + ';\n')
    RUNTIME.mkdir(parents=True, exist_ok=True)
    app_env = '\n'.join([
        'NEWPLATFORM_PORT=18081',
        'NEWPLATFORM_DATA_DIR=' + str(RUNTIME),
        'NEWPLATFORM_IDENTITY_MODE=iam',
        'NEWPLATFORM_IAM_VERIFY_URL=http://127.0.0.1:19120/verify',
        'NEWPLATFORM_IAM_STATUS_URL=http://127.0.0.1:19120/status/{userId}',
        'NEWPLATFORM_IAM_CREDENTIAL_REF=FILE:iam.fixture.service',
        'NEWPLATFORM_DB_URL=jdbc:postgresql://127.0.0.1:5432/' + DATABASE + '?currentSchema=newplatform',
        'NEWPLATFORM_DB_USER=' + ROLE,
        'NEWPLATFORM_DB_PASSWORD=' + password,
        '',
    ])
    env_file = RUNTIME / 'application.env'
    env_file.write_text(app_env, encoding='utf-8')
    os.chmod(env_file, 0o600)
    print('IAM_DATABASE_PREPARED database=' + DATABASE + ' schema=newplatform server=127.0.0.1:5432 version=' + version_num)


if __name__ == '__main__':
    main()
