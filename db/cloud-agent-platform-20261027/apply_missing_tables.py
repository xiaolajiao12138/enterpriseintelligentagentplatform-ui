"""仅补本次云端缺失的表结构；默认离线检查，--apply 才执行。"""
import argparse
import hashlib
import json
import re

from psycopg2 import sql
from schema_catalog import DIRECTORY, SCHEMA, SOURCE, TARGET, catalog, connect, write_json


def require(condition, message):
    if not condition:
        raise ValueError(message)


def canonical(expression):
    if expression is None:
        return None
    # 9.2 与 16 的表达式反解析会保留不同的无长度 varchar -> text 转换。
    expression = re.sub(r"'(?:''|[^'])*'::character varying(?!\s*\()",
                        lambda match: match.group(0).replace('::character varying', '::text'), expression)
    expression = re.sub(r"('(?:''|[^'])*'::text)(?:::text)+", r'\1', expression)
    expression = re.sub(r"\(('(?:''|[^'])*'::text)\)::text", r'\1', expression)
    expression = re.sub(r'\((ARRAY\[[^\]\n]+\])\)::text\[\]', r'\1', expression)
    return re.sub(r'(ARRAY\[[^\]\n]+\])::text\[\]', r'\1', expression)


def verify(before, after, source, plan):
    tables, sequences = set(plan['missingTables']), set(plan['missingSequences'])
    old_names = {row[0] for row in before['relations']}
    require([row for row in after['relations'] if row[0] in old_names] == before['relations'], '既有关系对象定义变化')
    for key in ['columns', 'constraints', 'indexes', 'triggers']:
        require([row for row in after[key] if row[0] not in tables] == before[key], '既有对象变化：' + key)
    for key in ['sequenceOwners', 'sequenceOptions']:
        require([row for row in after[key] if row[0] not in sequences] == before[key], '既有序列变化：' + key)
    for key in ['types', 'functions']:
        require(after[key] == before[key], '既有对象变化：' + key)
    for kind, expected in [('r', tables), ('S', sequences)]:
        actual_names = {row[0] for row in after['relations'] if row[1] == kind}
        old = {row[0] for row in before['relations'] if row[1] == kind}
        require(actual_names == old | expected, '新增表或序列集合不一致：' + kind)

    for key in ['columns', 'constraints', 'indexes']:
        expected = [row[:] for row in source[key] if row[0] in tables]
        actual = [row[:] for row in after[key] if row[0] in tables]
        expression_index = {'columns': 5, 'constraints': 4, 'indexes': 2}[key]
        for row in expected + actual:
            row[expression_index] = canonical(row[expression_index])
        require(expected == actual, '新增对象结构不一致：' + key)
    for key in ['sequenceOwners', 'sequenceOptions']:
        require([row for row in source[key] if row[0] in sequences] == [row for row in after[key] if row[0] in sequences], '新增序列定义不一致：' + key)
    expected_comments = {row[0]: row[3] for row in source['relations'] if row[0] in tables | sequences}
    require(expected_comments == {row[0]: row[3] for row in after['relations'] if row[0] in tables | sequences}, '新增表或序列注释不一致')
    require(not [row for row in after['triggers'] if row[0] in tables], '出现未预期的新触发器')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apply', action='store_true')
    arguments = parser.parse_args()
    plan = json.loads((DIRECTORY / 'migration-plan.json').read_text())
    ddl = (DIRECTORY / plan['ddlFile']).read_bytes()
    require(hashlib.sha256(ddl).hexdigest() == plan['ddlSha256'], 'DDL 摘要与计划不符')
    require(plan['source'] == '127.0.0.1:5432/agent_platform' and plan['target'] == '146.235.216.231:5432/agent_platform', '迁移端点不符')
    require(len(plan['missingTables']) == 10 and len(plan['missingSequences']) == 9, '迁移范围不符')
    require(not re.search(rb'^\s*(DROP\s|TRUNCATE\s|DELETE\s|UPDATE\s|INSERT\s|COPY\s|GRANT\s|REVOKE\s|CREATE\s+SCHEMA)', ddl, re.M | re.I), '出现非本次结构迁移语句')
    source = json.loads((DIRECTORY / 'local-preflight.json').read_text())
    before = json.loads((DIRECTORY / 'cloud-preflight.json').read_text())
    require(source['serverVersionNum'] == 90223 and before['serverVersionNum'] == 160003, '版本与已核对状态不同')
    if not arguments.apply:
        print('CLOUD_SCHEMA_MIGRATION_OFFLINE_CHECK_OK')
        return

    connection = connect(TARGET)
    committed = False
    try:
        with connection.cursor() as cursor:
            cursor.execute("SET LOCAL statement_timeout = '30s'")
        current = catalog(connection, TARGET)
        require(current == before, '云端结构已变化，尚未执行 DDL')
        with connection.cursor() as cursor:
            cursor.execute(ddl.decode('utf-8'))
        after = catalog(connection, TARGET)
        verify(before, after, source, plan)
        row_counts = {}
        with connection.cursor() as cursor:
            for table in plan['missingTables']:
                cursor.execute(sql.SQL('SELECT count(*) FROM {}.{}').format(sql.Identifier(SCHEMA), sql.Identifier(table)))
                row_counts[table] = cursor.fetchone()[0]
        require(all(count == 0 for count in row_counts.values()), '新表出现非预期数据')
        # COMMIT 发送后、收到确认前，结果可能未知，不能记录为已回滚。
        committed = None
        connection.commit()
        committed = True
        connection.close()
        connection = connect(TARGET)
        connection.set_session(readonly=True)
        with connection.cursor() as cursor:
            cursor.execute("SET LOCAL statement_timeout = '15s'")
        final = catalog(connection, TARGET)
        verify(before, final, source, plan)
        connection.rollback()
        report = {'marker': 'CLOUD_AGENT_PLATFORM_MISSING_TABLES_MIGRATED', 'committed': True,
                  'target': plan['target'], 'schema': SCHEMA, 'ddlSha256': plan['ddlSha256'],
                  'addedTables': plan['missingTables'], 'addedSequences': plan['missingSequences'],
                  'tableCount': sum(row[1] == 'r' for row in final['relations']),
                  'sequenceCount': sum(row[1] == 'S' for row in final['relations']),
                  'existingDefinitionsUnchanged': True, 'newTableRowCounts': row_counts}
        write_json('cloud-after.json', final)
        write_json('execution-result.json', report)
        print(json.dumps(report, ensure_ascii=False, indent=2))
    except Exception as error:
        recovery = {}
        if committed is not True:
            try:
                connection.rollback()
            except Exception as rollback_error:
                recovery['rollbackError'] = str(rollback_error)
        if committed is None:
            probe = None
            try:
                probe = connect(TARGET)
                probe.set_session(readonly=True)
                with probe.cursor() as cursor:
                    cursor.execute("SET LOCAL statement_timeout = '15s'")
                observed = catalog(probe, TARGET)
                if observed != before:
                    verify(before, observed, source, plan)
                    committed = True
                recovery['freshConnectionVerified'] = committed is True
            except Exception as probe_error:
                recovery['verificationError'] = str(probe_error)
            finally:
                if probe is not None:
                    probe.close()
        print(json.dumps({'marker': 'MIGRATION_NEEDS_ATTENTION', 'committed': committed,
                          'errorType': type(error).__name__, 'error': str(error),
                          'recovery': recovery}, ensure_ascii=False))
        raise
    finally:
        connection.close()


if __name__ == '__main__':
    main()
