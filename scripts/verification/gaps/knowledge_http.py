#!/usr/bin/env python3
"""待主代理启动新服务后运行的真实HTTP验收；仅创建gap-knowledge合成资源，不直接访问数据库或启停服务。"""
from pathlib import Path
import argparse
import hashlib
import http.cookiejar
import json
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

ROOT = Path(__file__).resolve().parents[3]
EVIDENCE = ROOT / 'evidence/gaps/knowledge'
CHECKS, REQUESTS, CREATED = [], [], {}
PREFIX = 'gap-knowledge-' + time.strftime('%Y%m%d-%H%M%S') + '-' + uuid.uuid4().hex[:6]


def check(name, passed):
    """只保存断言结果，不保存文件原文、模型响应或鉴权材料。"""
    CHECKS.append({'name': name, 'passed': bool(passed)})
    if not passed:
        raise AssertionError(name)
    print('PASS ' + name, flush=True)


class Client:
    """每个用户的登录cookie仅存内存，跨用户请求使用独立会话。"""
    def __init__(self, base, user):
        self.base, self.user = base, user
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))

    def request(self, method, path, body=None, expected=(200,), mime=None, binary=False):
        """记录真实状态、字节长度，禁止记录Authorization、Cookie及响应正文。"""
        raw = body if isinstance(body, bytes) else None if body is None else json.dumps(body).encode()
        headers = {} if raw is None else {'Content-Type': mime or 'application/json'}
        request = urllib.request.Request(self.base + path, data=raw, headers=headers, method=method)
        try:
            response = self.opener.open(request, timeout=120)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            content = response.read()
            REQUESTS.append({'user': self.user, 'method': method, 'path': path, 'status': response.code, 'responseBytes': len(content)})
            if response.code not in expected:
                raise AssertionError(method + ' ' + path + ' HTTP ' + str(response.code))
            if binary: return content
            return json.loads(content) if content else {}

    def login(self):
        """使用隔离新平台已有模拟账号，不创建或更改身份角色。"""
        result = self.request('POST', '/api/auth/login', {'userId': self.user})
        check('login-' + self.user, result.get('userId') == self.user)

    def upload(self, name, relative=None, expected=(200,)):
        """真实multipart上传合成内容，目录只通过query相对路径元数据传递。"""
        boundary = PREFIX
        body = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{name}"\r\nContent-Type: text/plain\r\n\r\n').encode() + b'Alpha company owns Beta project. Synthetic knowledge lifecycle fixture.\n' + f'\r\n--{boundary}--\r\n'.encode()
        path = '/api/files' + ('?' + urllib.parse.urlencode({'relativePath': relative}) if relative is not None else '')
        return self.request('POST', path, body, expected, 'multipart/form-data; boundary=' + boundary)

    def extract(self, graph_id, body):
        """逐行消费SSE，仅返回事件名称与终态元数据，模型增量不保留。"""
        request = urllib.request.Request(self.base + '/api/graphs/' + graph_id + '/extract', data=json.dumps(body).encode(), headers={'Content-Type': 'application/json', 'Accept': 'text/event-stream'}, method='POST')
        events, event, data = [], '', []
        with self.opener.open(request, timeout=360) as response:
            for raw in response:
                line = raw.decode().rstrip('\r\n')
                if line.startswith('event:'): event = line[6:].strip()
                elif line.startswith('data:'): data.append(line[5:].strip())
                elif not line and data:
                    payload = json.loads('\n'.join(data))
                    events.append({'event': event, 'status': payload.get('status'), 'code': payload.get('code')})
                    data = []
        return events


def resource(admin, kind, suffix, config=None, bindings=None):
    """所有可写资源使用本次唯一gap-knowledge前缀。"""
    result = admin.request('POST', '/api/resources', {'type': kind, 'name': PREFIX + '-' + suffix, 'description': 'synthetic gap verification', 'ownerOrgId': 'group', 'config': config or {}, 'bindings': bindings or []})
    CREATED[suffix] = result['id']
    return result


def grant(admin, resource_id, user, actions):
    """只授权本次创建的资源，现有业务资源与角色保持不变。"""
    return admin.request('POST', '/api/resource-grants', {'resourceId': resource_id, 'subjectType': 'USER', 'subjectId': user, 'actions': actions, 'orgScope': 'SELF'})


def wait_document(admin, knowledge_id, document_id):
    """等待本次合成文档到真实终态，不重复提交处理任务。"""
    deadline = time.monotonic() + 240
    while time.monotonic() < deadline:
        records = admin.request('GET', '/api/knowledge-spaces/' + knowledge_id + '/documents')
        found = next((row for row in records if row['id'] == document_id), None)
        if found and found['status'] not in ('QUEUED', 'RUNNING'): return found
        time.sleep(1)
    raise TimeoutError('synthetic knowledge document timeout')


def main():
    """先检查独立应用与目录API，再创建资源；真实向量服务/model仅使用显式参数和受控凭证引用。"""
    parser = argparse.ArgumentParser()
    parser.add_argument('--base-url', required=True)
    parser.add_argument('--embedding-id', required=True)
    parser.add_argument('--qdrant-url', required=True)
    parser.add_argument('--qdrant-credential-ref', default='')
    parser.add_argument('--extraction-model-id')
    args = parser.parse_args()
    base = args.base_url.rstrip('/')
    assert urllib.parse.urlparse(base).hostname in ('127.0.0.1', 'localhost'), '只运行主代理指定的本机新平台隔离服务'
    admin, alice, bob = (Client(base, user) for user in ('admin', 'alice', 'bob'))
    not_executed = ['运行附件与成果生命周期由offline脚本覆盖；本脚本不创建模型Run或执行脚本']
    try:
        health = admin.request('GET', '/api/health')
        check('isolated-newplatform-health', health.get('application') == 'newplatform' and health.get('schema') == 'newplatform')
        for client in (admin, alice, bob): client.login()
        check('new-directory-api-present', isinstance(admin.request('GET', '/api/file-folders'), list))
        # 文件CRUD/目录与路径边界。
        name = PREFIX + '.txt'; relative = PREFIX + '/nested/' + name
        uploaded = admin.upload(name, relative); file_id = uploaded['id']; CREATED['personal-file'] = file_id
        check('folder-upload-preserves-relative-path', uploaded['relativePath'] == relative)
        before = admin.request('GET', '/api/files/' + file_id + '/download', binary=True)
        admin.request('PUT', '/api/files/' + file_id, {'name': 'renamed.txt', 'directoryPath': PREFIX + '/moved'})
        after = admin.request('GET', '/api/files/' + file_id + '/download', binary=True)
        check('rename-move-preserves-blob-bytes-id', hashlib.sha256(before).digest() == hashlib.sha256(after).digest())
        bob.request('PUT', '/api/files/' + file_id, {'name': 'stolen.txt', 'directoryPath': ''}, expected=(403,404))
        bob.request('DELETE', '/api/files/' + file_id, expected=(403,404))
        bob.request('GET', '/api/files/' + file_id + '/download', expected=(403,404), binary=True)
        check('cross-user-file-crud-denied', True)
        for invalid in ('../outside', '/tmp/outside', 'C:/outside', 'nested/../outside'):
            admin.request('POST', '/api/file-folders', {'path': invalid}, expected=(400,))
        admin.upload(name, '../' + name, expected=(400,))
        check('absolute-traversal-paths-denied', True)
        folders = admin.request('GET', '/api/file-folders'); parent = next(row for row in folders if row['path'] == PREFIX)
        admin.request('PUT', '/api/file-folders/' + parent['id'], {'path': PREFIX + '-renamed'})
        current = next(row for row in admin.request('GET', '/api/files') if row['id'] == file_id)
        check('recursive-folder-move-metadata', current['relativePath'] == PREFIX + '-renamed/moved/renamed.txt')
        bob.request('DELETE', '/api/file-folders/' + parent['id'], expected=(403,404)); check('cross-user-directory-delete-denied', True)
        result = admin.request('DELETE', '/api/files/' + file_id)
        check('unreferenced-file-logically-deleted', result['deleted'] and not result['retainedForReferences'])
        for operation in ('preview', 'download'): admin.request('GET', '/api/files/' + file_id + '/' + operation, expected=(404,), binary=True)
        check('deleted-file-preview-download-unreachable', True)
        # 真向量索引、统计、配置漂移及独立USE/VIEW授权。
        config = {'embeddingModelId': args.embedding_id, 'qdrantUrl': args.qdrant_url, 'qdrantCredentialRef': args.qdrant_credential_ref, 'chunkSize': 256, 'chunkOverlap': 40, 'keywordFallback': True}
        knowledge = resource(admin, 'KNOWLEDGE', 'indexed', config, [args.embedding_id]); kid = knowledge['id']
        admin.request('POST', '/api/resources/' + kid + '/publish')
        source = admin.upload(PREFIX + '-source.txt', PREFIX + '-sources/nested/' + PREFIX + '-source.txt')
        CREATED['knowledge-file'] = source['id']
        document = admin.request('POST', '/api/knowledge-spaces/' + kid + '/documents', {'fileId': source['id']}); CREATED['document'] = document['id']
        terminal = wait_document(admin, kid, document['id']); check('real-vector-index-committed', terminal['status'] == 'INDEXED')
        stats = admin.request('GET', '/api/knowledge-spaces/' + kid + '/statistics')
        check('stats-document-chunk-vector-coverage', stats['documentCount'] == 1 and stats['chunkCount'] > 0 and stats['vectorCount'] == stats['chunkCount'] and stats['vectorCoverage'] == 100 and stats['indexMismatchCount'] == 0)
        grant(admin, kid, 'alice', ['USE'])
        alice.request('GET', '/api/knowledge-spaces/' + kid + '/statistics'); alice.request('GET', '/api/knowledge-spaces/' + kid + '/documents', expected=(403,))
        alice.request('GET', '/api/files/' + source['id'] + '/download', expected=(403,), binary=True)
        bob.request('GET', '/api/knowledge-spaces/' + kid + '/statistics', expected=(403,404))
        check('statistics-use-does-not-grant-original-view', True)
        grant(admin, kid, 'alice', ['VIEW'])
        removed = admin.request('DELETE', '/api/files/' + source['id'])
        check('knowledge-original-retained-after-personal-hide', removed['retainedForReferences'] and 'KNOWLEDGE_SOURCE' in removed['referenceKinds'])
        check('hidden-personal-entry-not-listed', all(row['id'] != source['id'] for row in admin.request('GET', '/api/files')))
        check('existing-authorized-shared-download-preserved', alice.request('GET', '/api/files/' + source['id'] + '/download', binary=True) == before)
        search = admin.request('POST', '/api/knowledge-spaces/' + kid + '/search', {'query': 'Alpha company', 'topK': 5})
        check('search-vector-mode-visible', search['mode'] == 'VECTOR' and isinstance(search['warnings'], list))
        changed = dict(config); changed['chunkSize'] = 512
        current_resource = admin.request('GET', '/api/resources/' + kid)
        admin.request('PUT', '/api/resources/' + kid, {**current_resource, 'config': changed})
        mismatch = admin.request('GET', '/api/knowledge-spaces/' + kid + '/statistics')
        check('real-index-settings-mismatch-rebuild-hint', mismatch['indexMismatchCount'] == 1 and mismatch['rebuildRequired'] and mismatch['warnings'])
        # 配置缺失的真实失败保留片段，关键词检索明确返回mode/warnings。
        fallback = resource(admin, 'KNOWLEDGE', 'fallback', {'keywordFallback': True, 'chunkSize': 256, 'chunkOverlap': 40}); fid = fallback['id']
        admin.request('POST', '/api/resources/' + fid + '/publish')
        fd = admin.request('POST', '/api/knowledge-spaces/' + fid + '/documents', {'fileId': source['id']}); wait_document(admin, fid, fd['id'])
        failed_stats = admin.request('GET', '/api/knowledge-spaces/' + fid + '/statistics')
        keyword = admin.request('POST', '/api/knowledge-spaces/' + fid + '/search', {'query': 'Alpha', 'topK': 5})
        check('failed-index-count-and-keyword-warning', failed_stats['failedDocumentCount'] == 1 and failed_stats['vectorCoverage'] == 0 and keyword['mode'] == 'KEYWORD' and keyword['warnings'])
        # 关系编辑、名称/类型筛选与来源版本。
        graph_config = {'extractionModelId': args.extraction_model_id} if args.extraction_model_id else {}
        graph = resource(admin, 'GRAPH', 'graph', graph_config, [kid] + ([args.extraction_model_id] if args.extraction_model_id else [])); gid = graph['id']
        admin.request('POST', '/api/resources/' + gid + '/publish')
        e1 = admin.request('POST', '/api/graphs/' + gid + '/entities', {'name': 'Alpha', 'type': 'Organization', 'sourceIds': [document['id']]})
        e2 = admin.request('POST', '/api/graphs/' + gid + '/entities', {'name': 'Beta', 'type': 'Project', 'sourceIds': [document['id']]})
        relation = admin.request('POST', '/api/graphs/' + gid + '/relations', {'name': 'owns', 'type': 'OWNERSHIP', 'fromId': e1['id'], 'toId': e2['id'], 'sourceIds': [document['id']]})
        updated = admin.request('PUT', '/api/graphs/' + gid + '/relations/' + relation['id'], {**relation, 'name': 'operates', 'type': 'OPERATION'})
        check('relation-put-archives-and-preserves-source', updated['version'] == relation['version'] + 1 and updated['sourceIds'] == relation['sourceIds'] and updated['sourceVersions'] == relation['sourceVersions'])
        versions = admin.request('GET', '/api/graphs/' + gid + '/versions'); check('relation-prior-version-readable', any(row['id'] == relation['id'] and row['version'] == relation['version'] for row in versions))
        selected = admin.request('GET', '/api/graphs/' + gid + '/data?' + urllib.parse.urlencode({'relationName': 'OPER', 'relationType': 'OPERATION'})); check('relation-name-and-type-filter', len(selected['relations']) == 1)
        selected = admin.request('GET', '/api/graphs/' + gid + '/data?' + urllib.parse.urlencode({'entityName': 'Alp', 'entityType': 'Organization'})); check('entity-name-type-no-dangling-relation', len(selected['entities']) == 1 and not selected['relations'])
        bob.request('PUT', '/api/graphs/' + gid + '/relations/' + relation['id'], updated, expected=(403,404)); check('unauthorized-relation-put-denied', True)
        initial = admin.request('GET', '/api/graphs/' + gid + '/statistics'); check('graph-real-eligible-document-denominator', initial['sourceCount'] == 1 and initial['extractionCoverage'] == 0)
        if args.extraction_model_id:
            events = admin.extract(gid, {'documentId': document['id']})
            check('real-extraction-completed', any(event['event'] == 'graph.completed' for event in events))
            covered = admin.request('GET', '/api/graphs/' + gid + '/statistics'); check('graph-source-version-coverage', covered['extractedSourceCount'] == 1 and covered['extractionCoverage'] == 100)
        else: not_executed.append('未提供--extraction-model-id，未运行模型成功抽取覆盖率；offline已验证来源版本计数')
        unconfigured = resource(admin, 'GRAPH', 'failed-graph', {}, [kid]); ugid = unconfigured['id']
        events = admin.extract(ugid, {'text': 'Synthetic failure fixture.'})
        failures = admin.request('GET', '/api/graphs/' + ugid + '/statistics'); check('graph-failed-extraction-count-real-record', any(event['event'] == 'graph.failed' for event in events) and failures['failedExtractionCount'] == 1)
        source_folder = next(row for row in admin.request('GET', '/api/file-folders') if row['path'] == PREFIX + '-sources')
        admin.request('DELETE', '/api/file-folders/' + source_folder['id'])
        check('recursive-folder-delete-preserves-knowledge-reference', alice.request('GET', '/api/files/' + source['id'] + '/download', binary=True) == before)
        print('KNOWLEDGE_HTTP_PASSED checks=' + str(len(CHECKS)), flush=True)
    except Exception as failure:
        CHECKS.append({'name': 'fatal', 'passed': False, 'type': type(failure).__name__, 'message': str(failure)})
        raise
    finally:
        EVIDENCE.mkdir(parents=True, exist_ok=True)
        sources = [ROOT / 'server/src/main/java/com/shenzhenenergy/newplatform/knowledge' / name for name in ('FileService.java', 'PersonalFileCatalog.java', 'PersonalFileController.java', 'KnowledgeStatistics.java', 'KnowledgeController.java', 'KnowledgeService.java', 'GraphService.java', 'GraphController.java', 'GraphFilters.java')]
        report = {'prefix': PREFIX, 'created': CREATED, 'checks': CHECKS, 'requests': REQUESTS, 'passed': sum(item['passed'] for item in CHECKS), 'failed': sum(not item['passed'] for item in CHECKS), 'notExecuted': not_executed, 'sourceSha256': {str(path.relative_to(ROOT)): hashlib.sha256(path.read_bytes()).hexdigest() for path in sources}}
        (EVIDENCE / ('http-' + PREFIX + '.json')).write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')

if __name__ == '__main__': main()
