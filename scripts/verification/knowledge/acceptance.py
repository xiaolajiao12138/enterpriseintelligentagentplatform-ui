#!/usr/bin/env python3
"""通过真实新平台API验收知识/文件/图谱/记忆；仅使用accept-know合成资源。"""
from pathlib import Path
import argparse
import base64
import hashlib
import http.cookiejar
import io
import json
import mimetypes
import os
import subprocess
import sys
import time
import urllib.error
import urllib.request
import uuid
import zipfile
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[3]
FIXTURES = ROOT / 'runtime/fixtures/knowledge'
EVIDENCE = ROOT / 'evidence/acceptance/knowledge'
CHECKS = []
REQUESTS = []
CREATED = {}
STAMP = time.strftime('%Y%m%d-%H%M%S') + '-' + uuid.uuid4().hex[:6]
PREFIX = 'accept-know-' + STAMP
QDRANT_URL = os.environ.get('QDRANT_URL', 'http://146.235.216.231:6333')
QDRANT_CREDENTIAL_REF = os.environ.get('QDRANT_CREDENTIAL_REF',
    'FILE:qdrant.apiKey' if QDRANT_URL == 'http://146.235.216.231:6333' else '')


def save_report():
    """只落合成资源ID和结果摘要，不保存cookie、凭证或完整模型输出。"""
    EVIDENCE.mkdir(parents=True, exist_ok=True)
    report = {'prefix': PREFIX, 'created': CREATED, 'checks': CHECKS, 'requests': REQUESTS,
              'passed': sum(c['status'] == 'PASSED' for c in CHECKS),
              'failed': sum(c['status'] == 'FAILED' for c in CHECKS),
              'updatedAt': time.strftime('%Y-%m-%dT%H:%M:%S%z'),
              'notExecuted': ['真实rerank与VISION OCR由supplement.py独立验收，本脚本不重复执行', '个人记忆真实向量索引与召回由memory_vectors.py独立验收，本脚本不改配置/不重启服务']}
    (EVIDENCE / ('result-' + STAMP + '.json')).write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')


def check(name, condition, details=None):
    """将实际断言逐项保存，失败不冒充成功。"""
    status = 'PASSED' if condition else 'FAILED'
    CHECKS.append({'name': name, 'status': status, 'details': details or {}})
    save_report()
    print(status + ' ' + name, flush=True)
    if not condition:
        raise AssertionError(name)


class Client:
    """每个模拟用户使用独立内存cookie容器。"""
    def __init__(self, base, user):
        self.base = base.rstrip('/')
        self.user = user
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))

    def request(self, method, path, data=None, content_type='application/json', expected=(200,), timeout=240, binary=False):
        """记录状态摘要，禁止持久化鉴权头和返回正文。"""
        raw = data if isinstance(data, bytes) else None if data is None else json.dumps(data, ensure_ascii=False).encode()
        headers = {'Accept': '*/*'}
        if raw is not None:
            headers['Content-Type'] = content_type
        request = urllib.request.Request(self.base + path, data=raw, headers=headers, method=method)
        try:
            response = self.opener.open(request, timeout=timeout)
        except urllib.error.HTTPError as error:
            response = error
        body = response.read()
        code = response.code
        mime = response.headers.get('Content-Type', '')
        parsed = body
        if not binary and 'json' in mime:
            parsed = json.loads(body)
        REQUESTS.append({'user': self.user, 'method': method, 'path': path, 'httpStatus': code,
                         'responseBytes': len(body), 'contentType': mime})
        save_report()
        if code not in expected:
            message = {k: parsed.get(k) for k in ('code', 'message', 'traceId')} if isinstance(parsed, dict) else {'bytes': len(body)}
            raise RuntimeError(f'{method} {path}: HTTP {code}, {message}')
        return parsed, response.headers

    def login(self):
        """模拟登录的cookie只保存在当前Client实例中。"""
        result, _ = self.request('POST', '/api/auth/login', {'userId': self.user})
        check('login-' + self.user, result.get('userId', result.get('id')) == self.user)

    def upload(self, path, endpoint='/api/files', metadata=None):
        """使用真正multipart上传合成文件和维护人员固定脚本。"""
        boundary = 'accept-know-' + uuid.uuid4().hex
        body = bytearray()
        if metadata is not None:
            body.extend((f'--{boundary}\r\nContent-Disposition: form-data; name="metadata"\r\n\r\n' + json.dumps(metadata) + '\r\n').encode())
        mime = mimetypes.guess_type(path.name)[0] or 'application/octet-stream'
        body.extend((f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{path.name}"\r\nContent-Type: {mime}\r\n\r\n').encode())
        body.extend(path.read_bytes())
        body.extend(f'\r\n--{boundary}--\r\n'.encode())
        return self.request('POST', endpoint, bytes(body), 'multipart/form-data; boundary=' + boundary)[0]

    def sse(self, path, body, on_event=None):
        """逐事件读取真实SSE；允许在受理后并发操作，禁止落完整模型增量。"""
        request = urllib.request.Request(self.base + path, data=json.dumps(body, ensure_ascii=False).encode(),
            headers={'Accept': 'text/event-stream', 'Content-Type': 'application/json'}, method='POST')
        events = []
        event = 'message'
        data = []
        with self.opener.open(request, timeout=360) as response:
            received = 0
            for raw_line in response:
                received += len(raw_line)
                line = raw_line.decode('utf-8').rstrip('\r\n')
                if not line:
                    if data:
                        payload = json.loads('\n'.join(data))
                        events.append((event, payload))
                        if on_event:
                            on_event(event, payload)
                    event, data = 'message', []
                elif line.startswith('event:'):
                    event = line[6:].strip()
                elif line.startswith('data:'):
                    data.append(line[5:].lstrip())
            REQUESTS.append({'user': self.user, 'method': 'POST', 'path': path, 'httpStatus': response.code,
                             'responseBytes': received, 'contentType': response.headers.get('Content-Type', '')})
            save_report()
        return events


def create_resource(admin, kind, suffix, config=None, bindings=None):
    """仅创建当前验收前缀资源，所有外部凭证使用服务器已保存的引用。"""
    resource, _ = admin.request('POST', '/api/resources', {'type': kind, 'name': PREFIX + '-' + suffix,
        'description': '纯合成知识与文件验收资源', 'ownerOrgId': 'group', 'config': config or {}, 'bindings': bindings or []})
    CREATED[suffix] = resource['id']
    return resource


def publish(admin, resource):
    """显式发布供运行和模型调用使用的不可变资源版本。"""
    return admin.request('POST', '/api/resources/' + resource['id'] + '/publish')[0]


def grant(admin, resource_id, user, actions):
    """创建本轮指定个人授权，不修改现有组织或业务资源。"""
    return admin.request('POST', '/api/resource-grants', {'resourceId': resource_id, 'subjectType': 'USER',
        'subjectId': user, 'actions': actions, 'orgScope': 'SELF'})[0]


def wait_documents(admin, knowledge_id, timeout=240):
    """等待后台真实终态；页面等待不会重新提交或重复执行任务。"""
    deadline = time.monotonic() + timeout
    docs = []
    while time.monotonic() < deadline:
        docs, _ = admin.request('GET', '/api/knowledge-spaces/' + knowledge_id + '/documents')
        if docs and all(doc['status'] not in ('QUEUED', 'RUNNING') for doc in docs):
            return docs
        time.sleep(2)
    raise TimeoutError('document jobs did not reach terminal state')


def validate_openable(name, content):
    """从下载字节检查PDF/OOXML结构；实际解析还通过服务器切片验证。"""
    extension = name.rsplit('.', 1)[-1]
    if extension in ('docx', 'xlsx', 'pptx'):
        with zipfile.ZipFile(io.BytesIO(content)) as archive:
            assert archive.testzip() is None
            required = {'docx': 'word/document.xml', 'xlsx': 'xl/workbook.xml', 'pptx': 'ppt/presentation.xml'}[extension]
            ET.fromstring(archive.read(required))
            ET.fromstring(archive.read('[Content_Types].xml'))
    elif extension == 'pdf':
        assert content.startswith(b'%PDF-') and b'%%EOF' in content[-1024:]
    elif extension == 'png':
        assert content.startswith(b'\x89PNG\r\n\x1a\n')
    else:
        assert content.decode('utf-8').strip()


def verify_files(admin, alice):
    """逐格式核对真实文件下载摘要、预览和跨用户私有附件隔离。"""
    uploaded = {}
    for extension in ('txt', 'md', 'csv', 'pdf', 'docx', 'xlsx', 'pptx', 'png', 'html'):
        fixture = FIXTURES / ('accept-know.' + extension)
        file = admin.upload(fixture)
        uploaded[extension] = file
        data, _ = admin.request('GET', '/api/files/' + file['id'] + '/download', binary=True)
        validate_openable(fixture.name, data)
        check('file-roundtrip-' + extension, hashlib.sha256(data).hexdigest() == hashlib.sha256(fixture.read_bytes()).hexdigest(), {'fileId': file['id']})
        preview, headers = admin.request('GET', '/api/files/' + file['id'] + '/preview', binary=True)
        check('file-preview-' + extension, bool(preview) and headers.get('X-Content-Type-Options') == 'nosniff')
    alice.request('GET', '/api/files/' + uploaded['txt']['id'] + '/download', expected=(403, 404), binary=True)
    check('private-upload-cross-user-denied', True)
    CREATED['uploaded'] = {kind: data['id'] for kind, data in uploaded.items()}
    return uploaded


def verify_knowledge(admin, alice, uploaded, embedding, existing=None):
    """真实向量入库、来源引用、独立原文授权、失败重试和删除重建。"""
    knowledge = existing
    if knowledge is None:
        knowledge = create_resource(admin, 'KNOWLEDGE', 'knowledge', {'embeddingModelId': embedding['id'],
        'chunkSize': 256, 'chunkOverlap': 40, 'qdrantUrl': QDRANT_URL,
        'qdrantCredentialRef': QDRANT_CREDENTIAL_REF, 'keywordFallback': False}, [embedding['id']])
        knowledge = publish(admin, knowledge)
        for extension in ('txt', 'md', 'csv', 'pdf', 'docx', 'xlsx', 'pptx'):
            admin.request('POST', '/api/knowledge-spaces/' + knowledge['id'] + '/documents', {'fileId': uploaded[extension]['id']})
    else:
        # 只对本轮首批入库的失败文档显式重试一次，成功与失败均保留真实证据。
        previous, _ = admin.request('GET', '/api/knowledge-spaces/' + knowledge['id'] + '/documents')
        for document in previous:
            if document['status'] in ('FAILED', 'INTERRUPTED'):
                admin.request('POST', '/api/knowledge-spaces/' + knowledge['id'] + '/documents/' + document['id'] + '/retry')
    docs = wait_documents(admin, knowledge['id'])
    check('knowledge-all-formats-indexed', all(doc['status'] == 'INDEXED' and doc['chunkCount'] > 0 for doc in docs),
          {'documents': [{key: doc.get(key) for key in ('id','name','status','chunkCount','errorCode','error')} for doc in docs]})
    result, _ = admin.request('POST', '/api/knowledge-spaces/' + knowledge['id'] + '/search', {'query': '深圳能源集团', 'topK': 5})
    check('knowledge-real-vector-retrieval', result.get('mode') == 'VECTOR' and bool(result.get('items')),
          {'mode': result.get('mode'), 'count': len(result.get('items', []))})
    for item in result['items']:
        chunks, _ = admin.request('GET', '/api/knowledge-spaces/' + knowledge['id'] + '/documents/' + item['documentId'] + '/chunks')
        check('citation-chunk-exists-' + item['id'], any(chunk['id'] == item['id'] and chunk['text'] == item['text'] for chunk in chunks))
    pdf_doc = next(doc for doc in docs if doc['fileId'] == uploaded['pdf']['id'])
    pdf_chunks, _ = admin.request('GET', '/api/knowledge-spaces/' + knowledge['id'] + '/documents/' + pdf_doc['id'] + '/chunks')
    check('pdf-page-citations', {chunk.get('page') for chunk in pdf_chunks} == {1, 2})
    grant(admin, knowledge['id'], 'alice', ['USE'])
    retrieved, _ = alice.request('POST', '/api/knowledge-spaces/' + knowledge['id'] + '/search', {'query': '深圳能源集团', 'topK': 3})
    check('knowledge-use-can-search', bool(retrieved.get('items')))
    alice.request('GET', '/api/files/' + uploaded['txt']['id'] + '/download', expected=(403, 404), binary=True)
    check('knowledge-use-cannot-download-original', True)
    grant(admin, knowledge['id'], 'alice', ['VIEW'])
    original, _ = alice.request('GET', '/api/files/' + uploaded['txt']['id'] + '/download', binary=True)
    check('knowledge-view-can-download-original', original == (FIXTURES / 'accept-know.txt').read_bytes())
    txt_doc = next(doc for doc in docs if doc['fileId'] == uploaded['txt']['id'])
    admin.request('POST', '/api/knowledge-spaces/' + knowledge['id'] + '/documents/' + txt_doc['id'] + '/versions', {'fileId': uploaded['txt']['id']})
    after = wait_documents(admin, knowledge['id'])
    versions, _ = admin.request('GET', '/api/knowledge-spaces/' + knowledge['id'] + '/documents/' + txt_doc['id'] + '/versions')
    check('knowledge-source-version-fixed', any(version['sourceVersion'] == 1 for version in versions) and any(version['sourceVersion'] == 2 for version in versions))
    admin.request('POST', '/api/knowledge-spaces/' + knowledge['id'] + '/rebuild')
    rebuilt = wait_documents(admin, knowledge['id'])
    check('knowledge-rebuild-indexed', all(doc['status'] == 'INDEXED' for doc in rebuilt))
    removed = next(doc for doc in rebuilt if doc['fileId'] == uploaded['csv']['id'])
    admin.request('DELETE', '/api/knowledge-spaces/' + knowledge['id'] + '/documents/' + removed['id'])
    found, _ = admin.request('POST', '/api/knowledge-spaces/' + knowledge['id'] + '/search', {'query': 'Shenzhen', 'topK': 50})
    check('knowledge-delete-immediately-excluded', all(item['documentId'] != removed['id'] for item in found.get('items', [])))
    failed = create_resource(admin, 'KNOWLEDGE', 'unconfigured', {'chunkSize': 256, 'chunkOverlap': 40})
    publish(admin, failed)
    admin.request('POST', '/api/knowledge-spaces/' + failed['id'] + '/documents', {'fileId': uploaded['txt']['id']})
    missing = wait_documents(admin, failed['id'])
    check('missing-model-not-fake-success', missing[0]['status'] == 'FAILED' and missing[0]['errorCode'] == 'DEPENDENCY_NOT_CONFIGURED')
    fallback, _ = admin.request('POST', '/api/knowledge-spaces/' + failed['id'] + '/search', {'query': '深圳能源集团', 'topK': 3})
    check('keyword-fallback-explicit', fallback.get('mode') == 'KEYWORD' and bool(fallback.get('warnings')) and bool(fallback.get('items')))
    admin.request('POST', '/api/knowledge-spaces/' + failed['id'] + '/documents/' + missing[0]['id'] + '/retry')
    retry = wait_documents(admin, failed['id'])
    check('unconfigured-retry-remains-real-failure', retry[0]['status'] == 'FAILED')
    admin.request('POST', '/api/knowledge-spaces/' + failed['id'] + '/documents', {'fileId': uploaded['png']['id']})
    missing_ocr = wait_documents(admin, failed['id'])
    image_doc = next(document for document in missing_ocr if document['fileId'] == uploaded['png']['id'])
    check('missing-ocr-explicit-failure', image_doc['status'] == 'FAILED' and image_doc['errorCode'] == 'DEPENDENCY_NOT_CONFIGURED' and '视觉' in image_doc.get('error', ''))
    deadline = time.monotonic() + 120
    cleanup_jobs = []
    while time.monotonic() < deadline:
        jobs, _ = admin.request('GET', '/api/jobs?resourceId=' + knowledge['id'])
        cleanup_jobs = [job for job in jobs if job.get('documentId') == removed['id'] and job.get('kind') == 'DELETE_INDEX']
        if cleanup_jobs and all(job.get('status') not in ('QUEUED', 'RUNNING') for job in cleanup_jobs):
            break
        time.sleep(2)
    check('knowledge-vector-delete-task-real-success', bool(cleanup_jobs) and all(job.get('status') == 'SUCCEEDED' for job in cleanup_jobs),
          {'jobs': [{key: job.get(key) for key in ('id','kind','status','stage','errorCode')} for job in cleanup_jobs]})
    return knowledge, txt_doc


def verify_graph(admin, carol, bob, knowledge, doc, chat):
    """验证真实模型SSE抽取、手工校正合并、有界探索和独立来源过滤。"""
    graph = create_resource(admin, 'GRAPH', 'graph', {'modelId': chat['id'], 'knowledgeId': knowledge['id']}, [chat['id'], knowledge['id']])
    publish(admin, graph)
    chunks, _ = admin.request('GET', '/api/knowledge-spaces/' + knowledge['id'] + '/documents/' + doc['id'] + '/chunks')
    frozen = {key: chunks[0][key] for key in ('sourceVersion', 'fileId', 'generation')}
    upgraded = []

    def upgrade_after_accept(kind, payload):
        """受理事件说明来源已读取；另一个HTTP请求立即提交新的来源版本。"""
        if kind == 'graph.accepted' and not upgraded:
            version, _ = admin.request('POST', '/api/knowledge-spaces/' + knowledge['id'] + '/documents/' + doc['id'] + '/versions', {'fileId': doc['fileId']})
            upgraded.append(version)

    events = admin.sse('/api/graphs/' + graph['id'] + '/extract', {'documentId': doc['id']}, upgrade_after_accept)
    names = [kind for kind, _ in events]
    check('graph-real-stream-events', 'graph.delta' in names and 'graph.completed' in names and 'graph.failed' not in names,
          {'eventTypes': sorted(set(names)), 'eventCount': len(names),
           'failures': [{key: data.get(key) for key in ('code', 'message', 'extractionId')}
                        for kind, data in events if kind == 'graph.failed']})
    completed = next(data for kind, data in events if kind == 'graph.completed')
    citations = [entry.get('sourceVersions', {}).get(doc['id'], {})
                 for entry in completed.get('entities', []) + completed.get('relations', [])]
    check('graph-source-snapshot-after-concurrent-version-request', bool(upgraded) and bool(citations)
          and upgraded[0]['sourceVersion'] > frozen['sourceVersion']
          and all(citation.get('version') == frozen['sourceVersion'] and citation.get('fileId') == frozen['fileId']
                  and citation.get('generation') == frozen['generation'] for citation in citations),
          {'inputVersion': frozen['sourceVersion'], 'newVersion': upgraded[0]['sourceVersion'] if upgraded else None,
           'citationCount': len(citations), 'raceBoundary': '版本提交请求在收到graph.accepted后发起；未直接读取服务端模型运行状态'})
    wait_documents(admin, knowledge['id'])
    check('graph-extracted-real-entities-relations', len(completed.get('entities', [])) >= 2 and len(completed.get('relations', [])) >= 1,
          {'entityCount': len(completed.get('entities', [])), 'relationCount': len(completed.get('relations', []))})
    first = completed['entities'][0]
    duplicate, _ = admin.request('POST', '/api/graphs/' + graph['id'] + '/entities', {'name': first['name'], 'type': first['type'], 'properties': {'manual': True}, 'sourceIds': [doc['id']]})
    relation, _ = admin.request('POST', '/api/graphs/' + graph['id'] + '/relations', {'fromId': first['id'], 'toId': duplicate['id'], 'type': 'duplicate-check', 'properties': {}, 'sourceIds': [doc['id']]})
    admin.request('POST', '/api/graphs/' + graph['id'] + '/entities/' + first['id'] + '/merge', {'sourceId': duplicate['id']})
    graph_data, _ = admin.request('GET', '/api/graphs/' + graph['id'] + '/data')
    check('graph-manual-merge-redirected', all(entity['id'] != duplicate['id'] for entity in graph_data['entities'])
          and all(edge['fromId'] != duplicate['id'] and edge['toId'] != duplicate['id'] for edge in graph_data['relations']))
    explored, _ = admin.request('POST', '/api/graphs/' + graph['id'] + '/query', {'startId': first['id'], 'maxDepth': 100, 'limit': 20})
    check('graph-query-bounded', explored['maxDepth'] == 8 and len(explored['entities']) <= 20)
    grant(admin, graph['id'], 'carol', ['USE', 'VIEW'])
    hidden, _ = carol.request('GET', '/api/graphs/' + graph['id'] + '/data')
    check('graph-unauthorized-source-filtered', not hidden['entities'] and not hidden['relations'])
    carol_source_grant = grant(admin, knowledge['id'], 'carol', ['USE'])
    visible, _ = carol.request('GET', '/api/graphs/' + graph['id'] + '/data')
    check('graph-authorized-source-visible', bool(visible['entities']))
    carol.request('GET', '/api/graphs/' + graph['id'] + '/sources/' + doc['id'], expected=(403,))
    check('graph-source-original-needs-view', True)
    admin.request('DELETE', '/api/resource-grants/' + carol_source_grant['id'])
    revoked, _ = carol.request('GET', '/api/graphs/' + graph['id'] + '/data')
    check('graph-source-revocation-applies', not revoked['entities'] and not revoked['relations'])
    bob.request('GET', '/api/graphs/' + graph['id'] + '/data', expected=(403,))
    check('graph-unassigned-user-denied', True)
    versions, _ = admin.request('GET', '/api/graphs/' + graph['id'] + '/versions')
    check('graph-edit-versions-persisted', bool(versions))
    manual, _ = admin.request('POST', '/api/graphs/' + graph['id'] + '/entities', {'name': 'accept-know-manual-preserved', 'type': 'MANUAL', 'properties': {}, 'sourceIds': []})
    rebuilt = admin.sse('/api/graphs/' + graph['id'] + '/rebuild', {'documentId': doc['id']})
    check('graph-rebuild-real-stream', any(name == 'graph.completed' for name,_ in rebuilt) and not any(name == 'graph.failed' for name,_ in rebuilt))
    after_rebuild, _ = admin.request('GET', '/api/graphs/' + graph['id'] + '/data')
    check('graph-rebuild-preserves-manual-entity', any(entity['id'] == manual['id'] for entity in after_rebuild['entities']))
    unconfigured = create_resource(admin, 'GRAPH', 'graph-no-model', {})
    publish(admin, unconfigured)
    failed_events = admin.sse('/api/graphs/' + unconfigured['id'] + '/extract', {'text': 'accept-know synthetic graph'})
    check('graph-unconfigured-not-fake-success', any(name == 'graph.failed' and data.get('code') == 'DEPENDENCY_NOT_CONFIGURED' for name,data in failed_events))
    return graph


def verify_memories(alice, bob):
    """用户隔离、明确编辑与遗忘不依赖向量或模型配置。"""
    memory, _ = alice.request('POST', '/api/memories', {'content': PREFIX + ' synthetic personal memory', 'tags': ['accept-know']})
    memories, _ = alice.request('GET', '/api/memories')
    check('memory-explicit-save-visible', any(item['id'] == memory['id'] for item in memories))
    other, _ = bob.request('GET', '/api/memories')
    check('memory-user-isolation', all(item['id'] != memory['id'] for item in other))
    bob.request('PUT', '/api/memories/' + memory['id'], {'content': 'denied', 'tags': []}, expected=(403, 404))
    updated, _ = alice.request('PUT', '/api/memories/' + memory['id'], {'content': PREFIX + ' corrected personal memory', 'tags': ['corrected']})
    check('memory-edit-visible', updated['content'].endswith('corrected personal memory'))
    alice.request('DELETE', '/api/memories/' + memory['id'])
    after, _ = alice.request('GET', '/api/memories')
    check('memory-forgotten-not-returned', all(item['id'] != memory['id'] for item in after))
    jobs, _ = alice.request('GET', '/api/memories/jobs')
    check('memory-vector-delete-task-persisted', any(item.get('memoryId') == memory['id'] and item.get('kind') == 'MEMORY_DELETE' for item in jobs))
    CREATED['memory'] = memory['id']


def verify_artifacts(admin):
    """发布维护人员固定脚本，经实际执行将真实模板字节生成为持久成果。"""
    selected = [FIXTURES / ('accept-know.' + extension) for extension in ('docx','xlsx','pdf','md','csv','html')]
    encoded = {path.name: base64.b64encode(path.read_bytes()).decode('ascii') for path in selected}
    code = '#!/bin/bash\nexec /usr/bin/python3 - "$@" <<\'PYARTIFACT\'\n'
    code += 'import base64,json,pathlib\nfiles=' + repr(encoded) + '\nartifacts=[]\n'
    code += "mimes={'docx':'application/vnd.openxmlformats-officedocument.wordprocessingml.document','xlsx':'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet','pdf':'application/pdf','md':'text/markdown','csv':'text/csv','html':'text/html'}\nfor name,data in files.items():\n pathlib.Path(name).write_bytes(base64.b64decode(data)); artifacts.append({'path':name,'name':name,'mimeType':mimes[name.rsplit('.',1)[-1]]})\n"
    code += "print(json.dumps({'artifacts':artifacts,'synthetic':True}))\nPYARTIFACT\n"
    script_path = FIXTURES / 'accept-know-artifacts.sh'
    script_path.write_text(code)
    script = create_resource(admin, 'SCRIPT', 'artifacts', {'timeoutSeconds': 60, 'readOnly': True})
    admin.upload(script_path, '/api/scripts/' + script['id'] + '/versions', {'interpreter': 'bash', 'argumentsSchema': {'type': 'object', 'additionalProperties': False, 'properties': {}}, 'argumentOrder': []})
    publish(admin, script)
    events = admin.sse('/api/tools/' + script['id'] + '/invoke', {'arguments': {}})
    terminal = [event.get('payload', {}) for name,event in events if name == 'terminal']
    check('fixed-artifact-script-real-success', bool(terminal) and terminal[-1].get('status') == 'SUCCEEDED', {'eventTypes': [name for name,_ in events]})
    outputs = [event.get('payload', {}) for name,event in events if name == 'capability.result']
    artifacts = outputs[-1].get('artifacts', [])
    check('real-artifact-count', len(artifacts) == len(selected))
    for artifact in artifacts:
        data, _ = admin.request('GET', artifact['downloadUrl'], binary=True)
        validate_openable(artifact['name'], data)
        original = (FIXTURES / artifact['name']).read_bytes()
        check('artifact-download-opens-' + artifact['name'], data == original and artifact.get('category') == 'ARTIFACT', {'fileId': artifact['id']})
        preview, headers = admin.request('GET', artifact['previewUrl'], binary=True)
        check('artifact-preview-' + artifact['name'], bool(preview) and ('text/plain' in headers.get('Content-Type','') if artifact['name'].endswith('.html') else True))
        (EVIDENCE / (STAMP + '-' + artifact['name'])).write_bytes(data)


def main():
    """只有父代理通知服务可用后才运行；本脚本不会部署或启动服务。"""
    parser = argparse.ArgumentParser()
    parser.add_argument('--base-url', default='http://127.0.0.1:18080')
    parser.add_argument('--resume-indexing-report', type=Path, help='仅恢复首批入库失败的合成报告；不重复上传，失败文档各重试一次')
    args = parser.parse_args()
    if not (FIXTURES / 'manifest.json').exists():
        subprocess.run(['/usr/bin/python3', str(Path(__file__).with_name('prepare_fixtures.py'))], check=True)
    admin, alice, bob, carol = [Client(args.base_url, user) for user in ('admin','alice','bob','carol')]
    health, _ = admin.request('GET', '/api/health')
    check('platform-real-health', health.get('status') == 'UP' and health.get('application') == 'newplatform')
    for client in (admin, alice, bob, carol):
        client.login()
    existing = None
    if args.resume_indexing_report:
        report = json.loads(args.resume_indexing_report.read_text())
        assert report['prefix'].startswith('accept-know-')
        assert any(check['name'] == 'knowledge-all-formats-indexed' and check['status'] == 'FAILED' for check in report['checks'])
        CREATED.update(report['created'])
        CREATED['resumedFrom'] = str(args.resume_indexing_report)
        embedding, _ = admin.request('GET', '/api/resources/' + CREATED['embedding'])
        chat, _ = admin.request('GET', '/api/resources/' + CREATED['chat'])
        existing, _ = admin.request('GET', '/api/resources/' + CREATED['knowledge'])
        assert all(resource['name'].startswith(report['prefix']) for resource in (embedding, chat, existing))
        uploaded = {extension: {'id': file_id} for extension, file_id in CREATED['uploaded'].items()}
    else:
        embedding = create_resource(admin, 'MODEL', 'embedding', {'baseUrl': 'https://dashscope.aliyuncs.com/compatible-mode/v1', 'model': 'text-embedding-v3',
            'credentialRef': 'FILE:model.embedding.apiKey', 'capabilities': ['EMBEDDING'], 'timeoutSeconds': 90})
        embedding = publish(admin, embedding)
        chat = create_resource(admin, 'MODEL', 'chat', {'baseUrl': 'https://aiapi.sec.com.cn/ms-p56hcv4q', 'model': 'DeepSeek-V4-FLASH',
            'chatPath': '/v1/chat/completions', 'credentialRef': 'FILE:model.chat.apiKey', 'capabilities': ['CHAT'], 'maxTokens': 2048, 'timeoutSeconds': 120, 'temperature': 0})
        chat = publish(admin, chat)
        uploaded = verify_files(admin, alice)
    knowledge, document = verify_knowledge(admin, alice, uploaded, embedding, existing)
    verify_graph(admin, carol, bob, knowledge, document, chat)
    verify_memories(alice, bob)
    verify_artifacts(admin)
    save_report()
    print('KNOWLEDGE_ACCEPTANCE_PASSED checks=' + str(len(CHECKS)), flush=True)


if __name__ == '__main__':
    try:
        main()
    except Exception as error:
        CHECKS.append({'name': 'fatal', 'status': 'FAILED', 'details': {'type': type(error).__name__, 'message': str(error)}})
        save_report()
        print('KNOWLEDGE_ACCEPTANCE_FAILED ' + type(error).__name__ + ': ' + str(error), file=sys.stderr, flush=True)
        raise SystemExit(1)
