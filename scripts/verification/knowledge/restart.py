#!/usr/bin/env python3
"""为父代理统一重启窗口准备独立知识索引投影，仅显式许可prepare时写合成记录。"""
from pathlib import Path
import argparse
import datetime
import http.cookiejar
import json
import subprocess
import time
import urllib.error
import urllib.request
import uuid

ROOT = Path(__file__).resolve().parents[3]
EVIDENCE = ROOT / 'evidence/acceptance/knowledge/restart'
CHECKPOINT = EVIDENCE / 'checkpoint.json'
QDRANT = 'http://127.0.0.1:16333'


def request_json(method, url, body=None, opener=None):
    """只与本机应用及隔离Qdrant通信，不输出鉴权或完整响应正文。"""
    request = urllib.request.Request(url, data=None if body is None else json.dumps(body).encode(),
                                     headers={'Content-Type': 'application/json'}, method=method)
    try:
        response = opener.open(request, timeout=30) if opener else urllib.request.urlopen(request, timeout=30)
    except urllib.error.HTTPError as error:
        response = error
    raw = response.read()
    try:
        value = json.loads(raw)
    except ValueError:
        value = {}
    return response.code, value


def psql(args, sql, variables):
    """psql引用变量负责SQL字面量转义，仅固定newplatform表和当前checkpoint的ID。"""
    command = ['docker', 'exec', '-i', args.pg_container, 'psql', '-X', '-A', '-t', '-v', 'ON_ERROR_STOP=1',
               '-U', 'postgres', '-d', args.database]
    for key, value in variables.items():
        command.extend(['-v', key + '=' + str(value)])
    result = subprocess.run(command, input=sql, text=True, capture_output=True, timeout=30)
    if result.returncode:
        raise RuntimeError('本任务psql命令失败，退出码=' + str(result.returncode))
    return result.stdout


def client(args):
    """登录cookie仅保存在当前内存，不写checkpoint。"""
    opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))
    code, _ = request_json('POST', args.base_url + '/api/auth/login', {'userId': 'admin'}, opener)
    assert code == 200
    return opener


def prepare(args):
    """只新增三组当前任务的合成记录与空集合，不修改旧记录、不启动或停止服务。"""
    assert args.execute_prepare, 'prepare必须由父代理窗口显式指定--execute-prepare'
    assert not CHECKPOINT.exists(), '已有checkpoint，禁止重复seed'
    assert psql(args, "SELECT current_setting('server_version_num');", {}).strip() == '90204', '只允许精确PG9.2.4验收实例'
    baseline = json.loads(args.baseline_report.read_text())
    assert baseline['prefix'].startswith('accept-know-') and baseline['failed'] == 0
    now = datetime.datetime.now(datetime.timezone.utc).isoformat()
    token = uuid.uuid4().hex
    prefix = 'accept-know-restart-' + token
    opener = client(args)
    embedding = baseline['created']['embedding']
    code, resource = request_json('POST', args.base_url + '/api/resources', {'type': 'KNOWLEDGE', 'name': prefix,
        'config': {'embeddingModelId': embedding, 'qdrantUrl': QDRANT, 'qdrantCredentialRef': '',
                   'chunkSize': 256, 'chunkOverlap': 40}, 'bindings': [embedding]}, opener)
    assert code == 200
    code, _ = request_json('POST', args.base_url + '/api/resources/' + resource['id'] + '/publish', {}, opener)
    assert code == 200
    checkpoint = {'prefix': prefix, 'resourceId': resource['id'], 'createdAt': now, 'cases': {}}
    EVIDENCE.mkdir(parents=True, exist_ok=True)
    CHECKPOINT.write_text(json.dumps(checkpoint, ensure_ascii=False, indent=2) + '\n')
    rows = []
    for name in ('inactive', 'current', 'previous'):
        document_id, job_id = str(uuid.uuid4()), str(uuid.uuid4())
        collection = 'newplatform_accept_know_restart_' + token + '_' + name
        code, value = request_json('PUT', QDRANT + '/collections/' + collection, {'vectors': {'size': 2, 'distance': 'Cosine'}})
        assert code == 200 and value.get('status') == 'ok'
        config = {'qdrantUrl': QDRANT, 'qdrantCredentialRef': ''}
        document = {'id': document_id, 'resourceId': resource['id'], 'fileId': baseline['created']['uploaded']['txt'],
                    'name': prefix + '-' + name, 'sourceVersion': 1, 'status': 'RUNNING', 'jobId': job_id,
                    'collection': '', 'embeddingModelId': '', 'chunkCount': 0, 'errorCode': '', 'error': '', 'createdAt': now}
        active = {'collection': collection, 'activeGeneration': job_id, 'sourceVersion': 1,
                  'embeddingModelId': embedding, 'embeddingModelVersion': 1, 'indexConfig': config}
        if name == 'current':
            document.update(active)
        elif name == 'previous':
            document['previousIndex'] = active
        job = {'id': job_id, 'resourceId': resource['id'], 'documentId': document_id, 'ownerId': 'admin',
               'kind': 'INDEX', 'status': 'RUNNING', 'stage': 'QDRANT', 'attempts': 1, 'errorCode': '', 'error': '',
               'createdAt': now, 'updatedAt': now, 'details': {'pendingCollection': collection, 'indexConfig': config}}
        rows.extend([('knowledge-document', document_id, document), ('knowledge-job', job_id, job)])
        checkpoint['cases'][name] = {'documentId': document_id, 'jobId': job_id, 'collection': collection}
        CHECKPOINT.write_text(json.dumps(checkpoint, ensure_ascii=False, indent=2) + '\n')
    variables, statements = {}, ['BEGIN;']
    for index, (kind, record_id, payload) in enumerate(rows):
        values = {'kind': kind, 'id': record_id, 'owner': 'admin', 'resource': resource['id'], 'payload': json.dumps(payload)}
        for key, value in values.items():
            variables['r' + str(index) + '_' + key] = value
        refs = ','.join(":'r" + str(index) + '_' + key + "'" for key in ('kind', 'id', 'owner', 'resource', 'payload'))
        statements.append('INSERT INTO newplatform.platform_record(kind,id,owner_id,resource_id,payload) VALUES(' + refs + ');')
    statements.append('COMMIT;')
    psql(args, '\n'.join(statements), variables)
    checkpoint['prepared'] = True
    CHECKPOINT.write_text(json.dumps(checkpoint, ensure_ascii=False, indent=2) + '\n')
    print('KNOWLEDGE_RESTART_PREPARED cases=3 checkpoint=' + str(CHECKPOINT.relative_to(ROOT)))


def read_rows(args, checkpoint):
    """只读取checkpoint三个文档、三个原任务及三个固定清理ID，包含墓碑以检查重复。"""
    ids = [value for case in checkpoint['cases'].values() for value in (case['documentId'], case['jobId'], case['jobId'] + ':cleanup')]
    variables = {'id' + str(index): value for index, value in enumerate(ids)}
    refs = ','.join(":'" + key + "'" for key in variables)
    raw = psql(args, "SELECT id || chr(9) || CAST(payload AS text) FROM newplatform.platform_record WHERE id IN (" + refs + ') ORDER BY id;', variables)
    rows = {}
    for line in raw.splitlines():
        if not line:
            continue
        record_id, payload = line.split('\t', 1)
        assert record_id not in rows, '同一个固定清理ID不应有多行'
        rows[record_id] = json.loads(payload)
    return rows


def verify(args):
    """重启由父执行；这里只断言旧入库不重放、孤儿清理和活动代保护。"""
    checkpoint = json.loads(CHECKPOINT.read_text())
    assert checkpoint.get('prepared'), '准备未完整成功，先检查checkpoint与准备错误'
    deadline = time.monotonic() + 60
    inactive = checkpoint['cases']['inactive']
    while True:
        rows = read_rows(args, checkpoint)
        cleanup = rows.get(inactive['jobId'] + ':cleanup', {})
        if cleanup.get('status') in ('SUCCEEDED', 'FAILED') or time.monotonic() >= deadline:
            break
        time.sleep(2)
    checks = {}
    for name, case in checkpoint['cases'].items():
        job = rows[case['jobId']]
        checks[name + '-index-interrupted-not-replayed'] = job.get('status') == 'INTERRUPTED' and job.get('attempts') == 1
        code, _ = request_json('GET', QDRANT + '/collections/' + case['collection'])
        if name == 'inactive':
            checks['inactive-cleanup-succeeded-once'] = cleanup.get('status') == 'SUCCEEDED' and cleanup.get('kind') == 'DELETE_INDEX' and cleanup.get('attempts') == 1
            checks['inactive-orphan-absent'] = code == 404
        else:
            checks[name + '-active-generation-kept'] = code == 200 and case['jobId'] + ':cleanup' not in rows
    for name, passed in checks.items():
        print(('PASS ' if passed else 'FAIL ') + name)
    report = {'checkpoint': str(CHECKPOINT.relative_to(ROOT)), 'checks': checks, 'database': args.database,
              'boundary': '显式seed的合成崩溃投影；实际进程重启由父代理执行，本脚本不启停服务'}
    path = EVIDENCE / ('verify-' + time.strftime('%Y%m%d-%H%M%S') + '.json')
    path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
    assert all(checks.values())
    print('KNOWLEDGE_RESTART_VERIFIED checks=' + str(len(checks)))


def main():
    """数据库名称必须由父传入，避免猜测或误连其他实例。"""
    parser = argparse.ArgumentParser()
    parser.add_argument('--phase', choices=('prepare', 'verify'), required=True)
    parser.add_argument('--database', required=True)
    parser.add_argument('--pg-container', default='newplatform-pg924')
    parser.add_argument('--base-url', default='http://127.0.0.1:18080')
    parser.add_argument('--baseline-report', type=Path, default=ROOT / 'evidence/acceptance/knowledge/result-20261023-192729-f34e4e.json')
    parser.add_argument('--execute-prepare', action='store_true')
    args = parser.parse_args()
    assert args.base_url.rstrip('/') == 'http://127.0.0.1:18080'
    (prepare if args.phase == 'prepare' else verify)(args)


if __name__ == '__main__':
    main()
