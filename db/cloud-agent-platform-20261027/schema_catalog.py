"""本次缺表迁移使用的只读结构查询与连接配置。"""
import json
import os
import re
from pathlib import Path

import psycopg2
from psycopg2 import sql
import yaml

DIRECTORY = Path(__file__).resolve().parent
SCHEMA = 'agent_platform'
SOURCE = '127.0.0.1'
TARGET = '146.235.216.231'


def connect(host):
    if host not in {SOURCE, TARGET}:
        raise ValueError('非本次迁移的数据库地址')
    config_path = DIRECTORY.parents[2] / 'agent-service/src/main/resources/application-local.yml'
    config = yaml.safe_load(config_path.read_text())['spring']['datasource']

    def resolve(value):
        value = str(value)
        for _ in range(6):
            updated = re.sub(r'\$\{([^:{}]+)(?::([^{}]*))?\}',
                             lambda m: os.environ.get(m.group(1), m.group(2) if m.group(2) is not None else m.group(0)), value)
            if updated == value:
                return value
            value = updated
        return value

    user, password = resolve(config['username']), resolve(config['password'])
    if not user or not password or '${' in user + password:
        raise ValueError('数据库凭证未配置完整')
    return psycopg2.connect(host=host, port=5432, dbname='agent_platform', user=user,
                            password=password, connect_timeout=8,
                            application_name='codex_agent_platform_missing_tables')


QUERIES = {
    'relations': "SELECT c.relname,c.relkind,pg_get_userbyid(c.relowner),obj_description(c.oid,'pg_class') FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname=%s ORDER BY c.relkind,c.relname",
    'columns': "SELECT c.relname,a.attnum,a.attname,format_type(a.atttypid,a.atttypmod),a.attnotnull,pg_get_expr(d.adbin,d.adrelid),col_description(c.oid,a.attnum) FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace JOIN pg_attribute a ON a.attrelid=c.oid LEFT JOIN pg_attrdef d ON d.adrelid=a.attrelid AND d.adnum=a.attnum WHERE n.nspname=%s AND c.relkind IN ('r','f','v','m') AND a.attnum>0 AND NOT a.attisdropped ORDER BY c.relname,a.attnum",
    'constraints': "SELECT c.relname,k.conname,k.contype,k.convalidated,pg_get_constraintdef(k.oid,true),nr.nspname,cr.relname,k.conkey::text,k.confkey::text FROM pg_constraint k JOIN pg_class c ON c.oid=k.conrelid JOIN pg_namespace n ON n.oid=c.relnamespace LEFT JOIN pg_class cr ON cr.oid=k.confrelid LEFT JOIN pg_namespace nr ON nr.oid=cr.relnamespace WHERE n.nspname=%s ORDER BY c.relname,k.conname",
    'indexes': "SELECT c.relname,i.relname,pg_get_indexdef(i.oid),x.indisvalid,x.indisready FROM pg_index x JOIN pg_class c ON c.oid=x.indrelid JOIN pg_namespace n ON n.oid=c.relnamespace JOIN pg_class i ON i.oid=x.indexrelid WHERE n.nspname=%s ORDER BY c.relname,i.relname",
    'sequenceOwners': "SELECT s.relname,nt.nspname,t.relname,a.attname,d.deptype FROM pg_class s JOIN pg_namespace ns ON ns.oid=s.relnamespace LEFT JOIN pg_depend d ON d.classid='pg_class'::regclass AND d.objid=s.oid AND d.refclassid='pg_class'::regclass AND d.deptype IN ('a','i') LEFT JOIN pg_class t ON t.oid=d.refobjid LEFT JOIN pg_namespace nt ON nt.oid=t.relnamespace LEFT JOIN pg_attribute a ON a.attrelid=t.oid AND a.attnum=d.refobjsubid WHERE ns.nspname=%s AND s.relkind='S' ORDER BY s.relname",
    'types': "SELECT t.typname,t.typtype FROM pg_type t JOIN pg_namespace n ON n.oid=t.typnamespace WHERE n.nspname=%s AND t.typtype NOT IN ('c') AND t.typelem=0 ORDER BY t.typname",
    'functions': "SELECT p.proname,pg_get_function_identity_arguments(p.oid) FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace WHERE n.nspname=%s ORDER BY p.proname",
    'triggers': "SELECT c.relname,t.tgname,pg_get_triggerdef(t.oid,true) FROM pg_trigger t JOIN pg_class c ON c.oid=t.tgrelid JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname=%s AND NOT t.tgisinternal ORDER BY c.relname,t.tgname",
}


def catalog(connection, host):
    result = {'host': host, 'port': 5432, 'database': 'agent_platform', 'schema': SCHEMA}
    with connection.cursor() as cursor:
        cursor.execute('SET LOCAL search_path = pg_catalog')
        cursor.execute("SELECT current_database(),current_setting('server_version'),current_setting('server_version_num'),current_user")
        database, version, version_num, user = cursor.fetchone()
        if database != 'agent_platform':
            raise ValueError('目标数据库不符')
        result.update(serverVersion=version, serverVersionNum=int(version_num), user=user)
        for key, query in QUERIES.items():
            cursor.execute(query, (SCHEMA,))
            result[key] = cursor.fetchall()
        if int(version_num) >= 100000:
            cursor.execute("SELECT c.relname,format_type(s.seqtypid,NULL),s.seqstart,s.seqincrement,s.seqmax,s.seqmin,s.seqcache,s.seqcycle FROM pg_sequence s JOIN pg_class c ON c.oid=s.seqrelid JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname=%s ORDER BY c.relname", (SCHEMA,))
            result['sequenceOptions'] = cursor.fetchall()
        else:
            result['sequenceOptions'] = []
            for name, kind, *_ in result['relations']:
                if kind == 'S':
                    cursor.execute(sql.SQL("SELECT 'bigint',start_value,increment_by,max_value,min_value,cache_value,is_cycled FROM {}.{}").format(sql.Identifier(SCHEMA), sql.Identifier(name)))
                    result['sequenceOptions'].append((name, *cursor.fetchone()))
    return json.loads(json.dumps(result))


def write_json(name, value):
    path = DIRECTORY / name
    with path.open('x', encoding='utf-8') as output:
        json.dump(value, output, ensure_ascii=False, indent=2)
        output.write('\n')
    path.chmod(0o600)
