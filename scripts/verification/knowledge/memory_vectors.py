#!/usr/bin/env python3
"""个人记忆真实向量验收；只创建accept-know资源，不改启动配置、不重启服务。"""
from pathlib import Path
import argparse
import hashlib
import http.cookiejar
import json
import math
import re
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

ROOT = Path(__file__).resolve().parents[3]
OUTPUT = ROOT / 'evidence/acceptance/knowledge/memory-vectors'
CHECKPOINT = OUTPUT / 'checkpoint.json'
REPORT = {'checks': [], 'requests': [], 'created': {}}


def save():
    """只记录合成ID、状态、分数及摘要，不落Cookie、凭证或向量。"""
    OUTPUT.mkdir(parents=True, exist_ok=True)
    REPORT['passed'] = sum(check['passed'] for check in REPORT['checks'])
    REPORT['failed'] = sum(not check['passed'] for check in REPORT['checks'])
    REPORT['updatedAt'] = time.strftime('%Y-%m-%dT%H:%M:%S%z')
    (OUTPUT / ('result-' + REPORT['phase'] + '-' + REPORT['stamp'] + '.json')).write_text(
        json.dumps(REPORT, ensure_ascii=False, indent=2) + '\n')


def check(name, passed, details=None):
    """每个实际断言立即落证据，失败停止，不以脚本退出0代替检查结果。"""
    REPORT['checks'].append({'name': name, 'passed': bool(passed), 'details': details or {}})
    save()
    print(('PASS ' if passed else 'FAIL ') + name, flush=True)
    if not passed:
        raise AssertionError(name)


class Client:
    """用户会话只保存在内存中，HTTP日志不保存请求和响应正文。"""
    def __init__(self, base, user):
        self.base, self.user = base.rstrip('/'), user
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))

    def call(self, method, path, data=None, expected=200):
        """记录状态码，错误只保留标准code与message，不打印服务端原始正文。"""
        raw = None if data is None else json.dumps(data, ensure_ascii=False).encode()
        request = urllib.request.Request(self.base + path, data=raw,
            headers={'Accept': 'application/json', 'Content-Type': 'application/json'}, method=method)
        try:
            response = self.opener.open(request, timeout=240)
        except urllib.error.HTTPError as error:
            response = error
        body = response.read()
        parsed = json.loads(body) if body else {}
        REPORT['requests'].append({'user': self.user, 'method': method, 'path': path, 'status': response.code})
        save()
        if response.code != expected:
            raise RuntimeError(f'{method} {path}: HTTP {response.code}, code={parsed.get("code", "")}')
        return parsed

    def login(self):
        """复用平台既有模拟用户，不新增组织或变更用户角色。"""
        actor = self.call('POST', '/api/auth/login', {'userId': self.user})
        check('login-' + self.user, actor.get('userId', actor.get('id')) == self.user)


def qdrant(base, method, collection, suffix='', body=None, expected=200):
    """仅访问checkpoint记录的本轮个人记忆集合和本地隔离Qdrant。"""
    endpoint = urllib.parse.urlparse(base)
    if endpoint.hostname not in ('127.0.0.1', 'localhost') or endpoint.port != 16333:
        raise ValueError('memory验收仅允许父维护的本地16333 Qdrant')
    if collection not in REPORT.get('collections', []) or not re.fullmatch(r'newplatform_memory_[a-z0-9_]+', collection):
        raise ValueError('禁止访问非本轮精确集合')
    raw = None if body is None else json.dumps(body).encode()
    request = urllib.request.Request(base.rstrip('/') + '/collections/' + collection + suffix, data=raw,
        headers={'Content-Type': 'application/json'}, method=method)
    try:
        response = urllib.request.urlopen(request, timeout=65)
    except urllib.error.HTTPError as error:
        response = error
    parsed = json.loads(response.read())
    REPORT['requests'].append({'system': 'qdrant', 'method': method, 'collection': collection, 'status': response.code})
    save()
    if response.code != expected:
        raise RuntimeError(f'Qdrant {method} HTTP {response.code}')
    return parsed


def prepare(args, admin):
    """创建独立真实Embedding模型及两个用户授权，输出由父启动注入的无秘密配置。"""
    if CHECKPOINT.exists():
        raise RuntimeError('checkpoint已存在；请复用，不覆盖或重复创建模型')
    prefix = 'accept-know-memory-' + REPORT['stamp']
    model = admin.call('POST', '/api/resources', {'type': 'MODEL', 'name': prefix + '-model',
        'description': '个人记忆真实向量验收独立模型', 'ownerOrgId': 'group', 'bindings': [],
        'config': {'baseUrl': 'https://dashscope.aliyuncs.com/compatible-mode/v1',
                   'model': 'text-embedding-v3', 'capabilities': ['EMBEDDING'],
                   'credentialRef': 'FILE:model.embedding.apiKey'}})
    REPORT['created']['modelId'] = model['id']; save()
    published = admin.call('POST', '/api/resources/' + model['id'] + '/publish')
    for user in ('alice', 'bob'):
        admin.call('POST', '/api/resource-grants', {'resourceId': model['id'], 'subjectType': 'USER',
            'subjectId': user, 'actions': ['USE'], 'orgScope': 'SELF'})
    checkpoint = {'modelId': model['id'], 'modelVersion': published['publishedVersion'],
                  'prefix': prefix, 'baseUrl': args.base_url, 'qdrantUrl': args.qdrant_url}
    CHECKPOINT.write_text(json.dumps(checkpoint, ensure_ascii=False, indent=2) + '\n')
    check('dedicated-model-published-and-granted', published['publishedVersion'] >= 1, checkpoint)
    config = {'platform': {'memory': {'embedding-model-id': model['id'], 'qdrant-url': args.qdrant_url,
                                   'qdrant-credential-ref': '', 'vector-worker-delay-ms': 1000}}}
    print('SPRING_APPLICATION_JSON=' + json.dumps(config, separators=(',', ':')), flush=True)


def wait_index(client, memory_id, timeout=240):
    """等待当前正文已索引并返回真实任务集合，失败任务立即报告而不无限等待。"""
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        memories = client.call('GET', '/api/memories')
        memory = next((item for item in memories if item['id'] == memory_id), {})
        jobs = client.call('GET', '/api/memories/jobs')
        matched = [item for item in jobs if item['memoryId'] == memory_id and item['kind'] == 'MEMORY_INDEX'
                   and item.get('contentHash') == memory.get('contentHash')
                   and item.get('contentUpdatedAt') == memory.get('updatedAt')
                   and item.get('collection') and item['status'] == 'SUCCEEDED']
        if memory.get('indexStatus') == 'INDEXED' and matched:
            # 持久任务的createdAt排序与接口列表顺序无关，选择最新创建的成功代。
            job = max(matched, key=lambda item: item.get('createdAt', ''))
            collection = job['collection']
            if collection not in REPORT.setdefault('collections', []):
                REPORT['collections'].append(collection); save()
            return memory, collection
        failed = [item for item in jobs if item['memoryId'] == memory_id and item['status'] == 'FAILED']
        if failed:
            raise RuntimeError('memory任务失败：' + str(failed[-1].get('errorCode', '')))
        if memory.get('indexStatus') == 'NOT_CONFIGURED':
            raise RuntimeError('父尚未注入记忆向量启动配置')
        time.sleep(1)
    raise TimeoutError('memory索引未在期限内完成')


def recall(client, query, expected=200):
    """通过新增HTTP入口调用与原生记忆工具相同的召回方法。"""
    return client.call('POST', '/api/memories/recall', {'query': query, 'topK': 50}, expected)


def wait_deleted(client, ids, collections, qdrant_url):
    """验证持久删除任务成功且本轮精确集合真实404，不删除其他任务产物。"""
    deadline = time.monotonic() + 180
    while time.monotonic() < deadline:
        jobs = [job for job in client.call('GET', '/api/memories/jobs') if job['memoryId'] in ids]
        if jobs and all(job['status'] == 'SUCCEEDED' for job in jobs):
            for collection in collections:
                qdrant(qdrant_url, 'GET', collection, expected=404)
            return
        time.sleep(1)
    raise TimeoutError('memory删除任务未完成')


def verify(args, admin):
    """真实验证无字面匹配召回、排序、隔离、编辑、旧hash过滤、模型版本变化与遗忘。"""
    cp = json.loads(CHECKPOINT.read_text())
    if cp['baseUrl'] != args.base_url or cp['qdrantUrl'] != args.qdrant_url:
        raise ValueError('地址须与prepare checkpoint一致')
    model = admin.call('GET', '/api/resources/' + cp['modelId'])
    if not model['name'].startswith(cp['prefix']) or model['type'] != 'MODEL':
        raise ValueError('只允许本轮prepare创建的模型')
    alice, bob = Client(args.base_url, 'alice'), Client(args.base_url, 'bob')
    alice.login(); bob.login()
    query = 'What do I prefer to drink?'
    original = cp['prefix'] + ' My favorite beverage is unsweetened Earl Grey tea.'
    decoy_text = cp['prefix'] + ' The backup generator inspection is scheduled for Tuesday afternoon.'
    bob_text = cp['prefix'] + ' My preferred beverage is sweetened iced coffee.'
    a = alice.call('POST', '/api/memories', {'content': original, 'tags': ['accept-know']})
    d = alice.call('POST', '/api/memories', {'content': decoy_text, 'tags': ['accept-know']})
    b = bob.call('POST', '/api/memories', {'content': bob_text, 'tags': ['accept-know']})
    REPORT['created'].update({'aliceMemory': a['id'], 'aliceDecoy': d['id'], 'bobMemory': b['id']}); save()
    a, old_collection = wait_index(alice, a['id'])
    d, decoy_collection = wait_index(alice, d['id'])
    b, bob_collection = wait_index(bob, b['id'])
    check('real-index-model-version-dimension', all(item.get('indexModelId') == cp['modelId']
        and item.get('indexModelVersion') == model['publishedVersion'] and item.get('indexDimensions', 0) > 0 for item in (a, d, b)),
        {'modelId': cp['modelId'], 'modelVersion': model['publishedVersion'], 'dimensions': a.get('indexDimensions')})
    result = recall(alice, query)
    items = result.get('items', [])
    check('semantic-query-without-literal-match', query.lower() not in original.lower() and result.get('mode') == 'VECTOR'
          and items and items[0]['id'] == a['id'] and isinstance(items[0].get('score'), (int, float))
          and math.isfinite(items[0]['score']), {'ids': [item['id'] for item in items], 'scores': [item.get('score') for item in items]})
    check('alice-cannot-recall-bob', all(item['ownerId'] == 'alice' and item['id'] != b['id'] for item in items))
    other = recall(bob, query)
    check('bob-cannot-recall-alice', other.get('mode') == 'VECTOR' and any(item['id'] == b['id'] for item in other['items'])
          and all(item['ownerId'] == 'bob' and item['id'] not in (a['id'], d['id']) for item in other['items']))
    jobs = alice.call('GET', '/api/memories/jobs')
    check('job-response-hides-vector-config', all('config' not in job and 'details' not in job for job in jobs))
    edited = cp['prefix'] + ' My favorite beverage is freshly squeezed orange juice.'
    old_hash = a['contentHash']
    alice.call('PUT', '/api/memories/' + a['id'], {'content': edited, 'tags': ['accept-know', 'edited']})
    a, collection = wait_index(alice, a['id'])
    result = recall(alice, query)
    current = next(item for item in result['items'] if item['id'] == a['id'])
    check('edited-content-and-hash-recalled', current['content'] == edited and current['contentHash'] != old_hash
          and current['contentHash'] == hashlib.sha256(edited.encode()).hexdigest())
    point = qdrant(args.qdrant_url, 'POST', collection, '/points/scroll',
        {'limit': 10, 'with_payload': True, 'with_vector': True})['result']['points'][0]
    check('actual-qdrant-current-hash', point['payload']['contentHash'] == current['contentHash']
          and point['payload']['ownerId'] == 'alice' and point['payload']['memoryId'] == a['id'])
    # 临时替换本轮点的payload，逐项证明三重过滤；向量只保存在进程内，finally恢复真实点。
    original_point = {'id': point['id'], 'vector': point['vector'], 'payload': dict(point['payload'])}
    try:
        for field, poison in (('contentHash', old_hash), ('ownerId', 'bob'), ('memoryId', b['id'])):
            payload = dict(original_point['payload']); payload[field] = poison
            qdrant(args.qdrant_url, 'PUT', collection, '/points?wait=true',
                {'points': [dict(original_point, payload=payload)]})
            filtered = recall(alice, query)
            check('qdrant-rejects-wrong-' + field, all(item['id'] != a['id'] for item in filtered['items']))
    finally:
        qdrant(args.qdrant_url, 'PUT', collection, '/points?wait=true', {'points': [original_point]})
    check('valid-point-restored', any(item['id'] == a['id'] for item in recall(alice, query)['items']))
    republished = admin.call('POST', '/api/resources/' + cp['modelId'] + '/publish')
    error = recall(alice, query, expected=409)
    check('published-model-version-requires-reindex', error.get('code') == 'MEMORY_REINDEX_REQUIRED'
          and republished['publishedVersion'] > model['publishedVersion'])
    for client, memory in ((alice, a), (alice, d), (bob, b)):
        client.call('DELETE', '/api/memories/' + memory['id'])
    after = recall(alice, query)
    check('forget-immediately-excludes-memories', after.get('mode') == 'VECTOR'
          and all(item['id'] not in (a['id'], d['id']) for item in after['items']))
    wait_deleted(alice, [a['id'], d['id']], [old_collection, collection, decoy_collection], args.qdrant_url)
    wait_deleted(bob, [b['id']], [bob_collection], args.qdrant_url)
    check('forget-real-collections-deleted', True, {'collections': REPORT['collections']})
    # 同一配置模型新版本下重新显式保存可恢复语义召回，不需静默查询旧向量。
    restored = alice.call('POST', '/api/memories', {'content': original, 'tags': ['accept-know', 'rebuilt']})
    REPORT['created']['rebuiltMemory'] = restored['id']; save()
    restored, restored_collection = wait_index(alice, restored['id'])
    check('new-model-version-index-and-recall', restored['indexModelVersion'] == republished['publishedVersion']
          and any(item['id'] == restored['id'] for item in recall(alice, query)['items']))
    alice.call('DELETE', '/api/memories/' + restored['id'])
    wait_deleted(alice, [restored['id']], [restored_collection], args.qdrant_url)
    check('rebuilt-memory-cleanup', True)


def static():
    """定向源码检查只覆盖本任务三个文件，不读取仍由其他负责人修改的源码。"""
    source = ROOT / 'server/src/main/java/com/shenzhenenergy/newplatform/knowledge'
    memory = (source / 'MemoryService.java').read_text()
    gateway = (source / 'QdrantGateway.java').read_text()
    knowledge = (source / 'KnowledgeService.java').read_text()
    recall_body = memory.split('private Map<String, Object> recallVectors(', 1)[1].split('private void requireCompatibleIndex(', 1)[0]
    search_body = gateway.split('public List<Map<String, Object>> searchMemory(', 1)[1].split('/** 清理', 1)[0]
    create_body = memory.split('public Map<String, Object> create(', 1)[1].split('/** 更正记忆', 1)[0]
    check('create-memory-and-index-job-in-one-transaction', create_body.index('return store.locked("memory:" + id')
          < create_body.index('store.create("memory"') < create_body.index('enqueue(')
          and 'models.' not in create_body and 'vectors.' not in create_body)
    check('query-embedding-exactly-once-in-recall', recall_body.count('models.embed(') == 1)
    check('recall-owner-before-vector', recall_body.index('actor.userId().equals(record.ownerId())') < recall_body.index('models.embed('))
    check('recall-rereads-after-all-searches', recall_body.rindex('store.find("memory"') > recall_body.index('vectors.searchMemory('))
    check('three-qdrant-payload-filters', all('"key", "' + key + '"' in search_body for key in ('ownerId', 'memoryId', 'contentHash')))
    check('model-version-and-dimension-recorded', all(memory.count('put("' + key + '"') == 2 for key in ('indexModelId', 'indexModelVersion', 'indexDimensions')))
    check('changed-model-explicit-reindex', 'MEMORY_REINDEX_REQUIRED' in memory)
    check('knowledge-no-old-path-contract', 'files.sourcePath(' not in knowledge and 'files.readablePath(' not in knowledge)
    check('knowledge-five-materialized-read-scopes', knowledge.count('try (var source = files.open') == 5)
    REPORT['sources'] = {name: hashlib.sha256((source / name).read_bytes()).hexdigest()
                         for name in ('MemoryService.java', 'QdrantGateway.java', 'KnowledgeService.java')}
    REPORT['notExecuted'] = ['Java编译由父统一执行', '真实个人向量验收需父注入prepare模型后重启']
    save()


def main():
    """prepare与verify跨父受控重启执行，static不访问外部服务。"""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--phase', choices=('static', 'prepare', 'verify'), required=True)
    parser.add_argument('--base-url', default='http://127.0.0.1:18080')
    parser.add_argument('--qdrant-url', default='http://127.0.0.1:16333')
    args = parser.parse_args()
    REPORT.update({'phase': args.phase, 'stamp': time.strftime('%Y%m%d-%H%M%S') + '-' + uuid.uuid4().hex[:6]})
    save()
    try:
        if args.phase == 'static':
            static()
        else:
            admin = Client(args.base_url, 'admin'); admin.login()
            (prepare if args.phase == 'prepare' else verify)(args, admin)
        print('MEMORY_VECTOR_' + args.phase.upper() + '_PASSED checks=' + str(REPORT['passed']), flush=True)
    except Exception as error:
        REPORT['failureType'] = type(error).__name__; save()
        raise


if __name__ == '__main__':
    main()
