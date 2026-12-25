#!/usr/bin/env python3
"""通过真实HTTP验收资源包、API Key及提供商用量；不保存任何凭证或会话正文。"""
import argparse
import datetime as dt
import hashlib
import http.cookiejar
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

ROOT = Path(__file__).resolve().parents[3]
CHECKS, CREATED, RUNS = [], [], []
TAG = uuid.uuid4().hex[:8]


class Client:
    """登录Cookie与Key仅保留内存，异常不输出响应正文或请求头。"""
    def __init__(self, base, user=None, secret=None):
        self.base, self.secret = base.rstrip('/') + '/api', secret
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))
        if user:
            self.call('POST', '/auth/login', {'userId': user})

    def call(self, method, path, body=None, expected=200, content_type='application/json'):
        headers = {'Content-Type': content_type}
        if self.secret:
            headers['Authorization'] = 'Bearer ' + self.secret
        data = body if isinstance(body, bytes) else None if body is None else json.dumps(body).encode()
        req = urllib.request.Request(self.base + path, data=data, headers=headers, method=method)
        try:
            response = self.opener.open(req, timeout=180)
        except urllib.error.HTTPError as error:
            response = error
        raw = response.read().decode()
        result = [json.loads(line[5:].strip()) for line in raw.splitlines() if line.startswith('data:')] if 'text/event-stream' in response.headers.get('Content-Type', '') else json.loads(raw) if raw else None
        allowed = expected if isinstance(expected, tuple) else (expected,)
        if response.code not in allowed:
            code = result.get('code', 'UNKNOWN') if isinstance(result, dict) else 'SSE'
            raise AssertionError(f'{method} {path}: expected={allowed}, status={response.code}, code={code}')
        return result, response.code, response.headers.get('X-Trace-Id')

    def upload(self, name):
        """显式上传本轮无敏感内容的小文本，用于验证Key文件归属隔离。"""
        boundary = 'open-' + uuid.uuid4().hex
        payload = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{name}"\r\nContent-Type: text/plain\r\n\r\nfixture-data\r\n--{boundary}--\r\n').encode()
        return self.call('POST', '/files', payload, content_type='multipart/form-data; boundary=' + boundary)[0]

    def json(self, method, path, body=None, expected=200):
        return self.call(method, path, body, expected)[0]


def check(name, result):
    """证据只记录固定断言名与结果，不展开输入或模型正文。"""
    if not result:
        raise AssertionError(name)
    CHECKS.append({'name': name, 'status': 'PASS'})
    print('PASS', name, flush=True)


class Provider(BaseHTTPRequestHandler):
    """本机真实HTTP SSE提供商，用已知usage验证完整AgentScope与账本链。"""
    def log_message(self, *args):
        pass

    def do_POST(self):
        payload = json.loads(self.rfile.read(int(self.headers.get('Content-Length', '0'))))
        model = payload.get('model')
        self.server.calls.append({'stream': payload.get('stream') is True, 'model': model})
        self.send_response(200)
        self.send_header('Content-Type', 'text/event-stream')
        self.end_headers()
        chunk = {'id': 'open-' + TAG, 'object': 'chat.completion.chunk', 'created': int(time.time()), 'model': model,
                 'choices': [{'index': 0, 'delta': {'role': 'assistant', 'content': '验收响应'}, 'finish_reason': None}]}
        self.wfile.write(('data: ' + json.dumps(chunk) + '\n\n').encode())
        finish = {**chunk, 'choices': [{'index': 0, 'delta': {}, 'finish_reason': 'stop'}]}
        if model != 'open-unknown':
            finish['usage'] = {'prompt_tokens': 20, 'completion_tokens': 5, 'total_tokens': 25}
        self.wfile.write(('data: ' + json.dumps(finish) + '\n\ndata: [DONE]\n\n').encode())
        self.wfile.flush()


def resource(admin, kind, config, publish=True):
    """仅新增本轮验收资源，不修改既有用户或资源。"""
    row = admin.json('POST', '/resources', {'type': kind, 'name': f'开放平台验收-{TAG}-{kind}', 'ownerOrgId': 'group', 'config': config, 'bindings': []})
    CREATED.append({'kind': 'resource', 'id': row['id'], 'type': kind})
    return admin.json('POST', '/resources/' + row['id'] + '/publish', {}) if publish else row


def create_bundle(admin, ids, suffix='项目资源'):
    row = admin.json('POST', '/resource-bundles', {'name': f'开放平台验收-{TAG}-{suffix}', 'description': '独立验收资源集合', 'resourceIds': ids})
    CREATED.append({'kind': 'bundle', 'id': row['id']})
    return row


def new_key(admin, bundles, **extra):
    row = admin.json('POST', '/api-keys', {'name': f'开放平台验收-{TAG}', 'ownerOrgId': 'company-a', 'description': '仅本轮验收', 'bundleIds': bundles, 'enabled': True, **extra})
    CREATED.append({'kind': 'key', 'id': row['id']})
    return row


def run(client, resource_id, label):
    """真实SSE直到终态，仅保存运行标识和事件类型。"""
    session = client.json('POST', '/sessions', {'title': f'开放验收-{TAG}-{label}', 'agentId': resource_id})
    events, status, trace = client.call('POST', '/sessions/' + session['id'] + '/runs', {'resourceId': resource_id, 'input': '请用一句话回复测试正常。', 'clientRequestId': str(uuid.uuid4()), 'attachmentIds': []})
    accepted = next((e for e in events if e.get('type') == 'run.accepted'), {})
    run_id = accepted.get('runId')
    check(label + '-sse-accepted-and-completed', status == 200 and bool(run_id) and any(e.get('type') == 'run.completed' for e in events))
    check(label + '-streamed-message', any(e.get('type') == 'message.delta' for e in events))
    row = client.json('GET', '/runs/' + run_id)
    RUNS.append({'label': label, 'id': run_id, 'sessionId': session['id'], 'traceId': trace, 'status': row['status'], 'resourceId': resource_id})
    return RUNS[-1]


def wait_audit(admin, key_id, predicate, seconds=20):
    """允许HTTP响应完成后的旁路审计落盘，等待有界且不写业务状态。"""
    deadline = time.monotonic() + seconds
    while True:
        data = admin.json('GET', '/api-key-audits?keyId=' + key_id)
        if predicate(data):
            return data
        if time.monotonic() > deadline:
            raise AssertionError('audit-did-not-reach-expected-state')
        time.sleep(0.2)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--base', default='http://127.0.0.1:18080')
    parser.add_argument('--real-model-id', default='0d082793-aa86-4284-b830-78a0f5eafcb5')
    args = parser.parse_args()
    assert args.base.startswith('http://127.0.0.1:')
    admin, alice, bob = Client(args.base, 'admin'), Client(args.base, 'alice'), Client(args.base, 'bob')
    server = ThreadingHTTPServer(('127.0.0.1', 0), Provider)
    server.calls = []
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    report = {'tag': TAG, 'command': ' '.join(sys.argv), 'cwd': str(ROOT), 'startedAt': dt.datetime.now(dt.timezone.utc).isoformat()}
    key_ids = []
    try:
        health = Client(args.base).json('GET', '/health')
        check('isolated-newplatform-schema', health['schema'] == 'newplatform')
        model_cfg = {'provider': '验收提供商', 'protocol': 'OPENAI_COMPATIBLE', 'baseUrl': f'http://127.0.0.1:{server.server_port}/v1', 'model': 'open-known', 'capabilities': ['CHAT'], 'maxTokens': 128}
        model = resource(admin, 'MODEL', model_cfg)
        unknown = resource(admin, 'MODEL', {**model_cfg, 'model': 'open-unknown'})
        agent = resource(admin, 'AGENT', {'modelId': model['id'], 'systemPrompt': '请简短回答。', 'inputSchema': {}, 'outputSchema': {}})
        skill = resource(admin, 'SKILL', {}, publish=False)
        bundle = create_bundle(admin, [agent['id'], skill['id']])
        check('bundle-multi-type-named', len(bundle['resourceIds']) == 2 and bundle['name'].endswith('项目资源'))
        check('bundle-members-include-agent-and-skill', set(bundle['resourceIds']) == {agent['id'], skill['id']})
        self_grant = admin.json('POST', '/resource-bundle-grants', {'bundleId': bundle['id'], 'subjectType': 'ORG', 'subjectId': 'company-a', 'actions': ['USE']})
        check('org-default-self', self_grant['orgScope'] == 'SELF')
        alice_visible = {r['id'] for r in alice.json('GET', '/resources?action=USE')}
        check('self-excludes-descendant-department', agent['id'] not in alice_visible)
        tree_grant = admin.json('POST', '/resource-bundle-grants', {'bundleId': bundle['id'], 'subjectType': 'ORG', 'subjectId': 'company-a', 'orgScope': 'SUBTREE', 'actions': ['USE']})
        check('subtree-includes-descendant-department', agent['id'] in {r['id'] for r in alice.json('GET', '/resources?action=USE')})
        check('subtree-excludes-other-company', agent['id'] not in {r['id'] for r in bob.json('GET', '/resources?action=USE')})
        check('use-does-not-reveal-config', 'config' not in alice.json('GET', '/resources/' + agent['id']))
        alice_run = run(alice, agent['id'], 'bundle-member-agent')
        check('bound-model-remains-hidden-from-independent-list', model['id'] not in {r['id'] for r in alice.json('GET', '/resources?action=USE')})
        direct = admin.json('POST', '/resource-grants', {'resourceId': agent['id'], 'subjectType': 'USER', 'subjectId': 'alice', 'actions': ['USE']})
        admin.json('DELETE', '/resource-bundle-grants/' + tree_grant['id'])
        check('revoke-one-source-preserves-direct-grant', agent['id'] in {r['id'] for r in alice.json('GET', '/resources?action=USE')})
        admin.json('DELETE', '/resource-grants/' + direct['id'])
        check('all-applicable-sources-revoked', agent['id'] not in {r['id'] for r in alice.json('GET', '/resources?action=USE')})
        person_grant = admin.json('POST', '/resource-bundle-grants', {'bundleId': bundle['id'], 'subjectType': 'USER', 'subjectId': 'bob', 'actions': ['USE']})
        check('named-user-allocation', agent['id'] in {r['id'] for r in bob.json('GET', '/resources?action=USE')})
        old_version = bundle['recordVersion']
        bundle = admin.json('PUT', '/resource-bundles/' + bundle['id'], {**bundle, 'name': bundle['name'] + '已编辑', 'resourceIds': [skill['id']]})
        check('membership-removal-revokes-existing-grant', agent['id'] not in {r['id'] for r in bob.json('GET', '/resources?action=USE')})
        conflict = admin.json('PUT', '/resource-bundles/' + bundle['id'], {**bundle, 'recordVersion': old_version}, expected=409)
        check('bundle-stale-edit-conflict', conflict.get('code') == 'VERSION_CONFLICT')
        bundle = admin.json('PUT', '/resource-bundles/' + bundle['id'], {**bundle, 'resourceIds': [agent['id'], skill['id']]})
        check('membership-addition-updates-existing-grant', agent['id'] in {r['id'] for r in bob.json('GET', '/resources?action=USE')})
        alice.json('POST', '/resource-bundles', {'name': '不可创建', 'resourceIds': [agent['id']]}, expected=403)
        check('ordinary-user-cannot-manage-bundles', True)
        scopes = admin.json('GET', '/api-keys/scopes')
        check('api-key-scope-catalog-empty', scopes == [])
        key = new_key(admin, [bundle['id']])
        key_ids.append(key['id'])
        Client(args.base).json('POST', '/auth/login', {'userId': 'api-key:' + key['id']}, expected=(401, 403))
        check('mock-login-cannot-impersonate-service-key', True)
        key_client = Client(args.base, secret=key.pop('secret'))
        check('key-id-and-prefix-returned', bool(key['id']) and bool(key.get('secretPrefix')))
        listed = next(k for k in admin.json('GET', '/api-keys') if k['id'] == key['id'])
        check('key-list-never-returns-secret-or-hash', not any('secret' in k.lower() and k != 'secretPrefix' or 'hash' in k.lower() or 'digest' in k.lower() for k in listed))
        key_resources = key_client.json('GET', '/resources')
        check('key-resource-scope-exact', {r['id'] for r in key_resources} == {agent['id']})
        check('key-use-projection-hides-all-config', all('config' not in r and 'bindings' not in r for r in key_resources))
        key_client.json('GET', '/api-keys', expected=403)
        check('key-cannot-manage-api-keys', True)
        key_client.json('GET', '/resources/' + model['id'], expected=403)
        check('key-denies-unassigned-resource', True)
        key_session = key_client.json('POST', '/sessions', {'title': 'Key隔离测试-' + TAG, 'agentId': agent['id']})
        key_client.json('POST', '/sessions/' + key_session['id'] + '/runs', {'resourceId': agent['id'], 'input': '测试', 'clientRequestId': str(uuid.uuid4()), 'debug': True}, expected=403)
        check('key-cannot-debug-draft', True)
        executed = run(key_client, agent['id'], 'key-agent-with-bound-model')
        audit = wait_audit(admin, key['id'], lambda d: d['summary'].get('settledModelCalls', 0) >= 1)
        check('request-run-model-token-aggregation', audit['summary']['totalTokens'] == 25 and audit['summary']['inputTokens'] == 20 and audit['summary']['outputTokens'] == 5)
        check('failed-and-denied-http-audit', audit['summary'].get('denied', 0) >= 3)
        matched = [i for i in audit['items'] if i.get('requestId') == executed['traceId'] or i.get('traceId') == executed['traceId']]
        check('original-request-trace-linked-to-model-usage', bool(matched) and any(i.get('modelUsage') for i in matched))
        check('audits-exclude-secret-and-prompt', not any(k in json.dumps(audit, ensure_ascii=False).lower() for k in ['authorization', 'systemprompt', 'secrethash', 'secretdigest']))
        second = new_key(admin, [bundle['id']])
        key_ids.append(second['id'])
        second_client = Client(args.base, secret=second.pop('secret'))
        check('another-key-cannot-list-first-key-sessions', executed['sessionId'] not in {s['id'] for s in second_client.json('GET', '/sessions')})
        second_client.json('GET', '/runs/' + executed['id'], expected=403)
        check('another-key-cannot-read-first-key-run', True)
        second_resources = second_client.json('GET', '/resources')
        check('second-key-can-use-all-business-interfaces', {r['id'] for r in second_resources} == {agent['id']})
        key_client.json('GET', '/sessions/' + alice_run['sessionId'] + '/messages', expected=403)
        check('key-cannot-read-human-session', True)
        key_file = key_client.upload('key-isolation-' + TAG + '.txt')
        human_file = alice.upload('human-isolation-' + TAG + '.txt')
        key_file_id, human_file_id = key_file.get('id', key_file.get('fileId')), human_file.get('id', human_file.get('fileId'))
        check('key-upload-produces-owned-file', bool(key_file_id) and bool(human_file_id))
        second_client.json('GET', '/files/' + key_file_id + '/preview', expected=403)
        key_client.json('GET', '/files/' + human_file_id + '/preview', expected=403)
        check('keys-and-humans-cannot-read-each-others-files', True)
        check('second-key-file-list-isolated', key_file_id not in {f['id'] for f in second_client.json('GET', '/files')})
        key_client.json('DELETE', '/files/' + key_file_id)
        alice.json('DELETE', '/files/' + human_file_id)
        admin.json('PUT', '/api-keys/' + key['id'], {'enabled': False})
        key_client.json('GET', '/resources', expected=(401, 403))
        check('disabled-key-immediately-rejected', True)
        admin.json('PUT', '/api-keys/' + key['id'], {'enabled': True})
        check('reenabled-key-works', isinstance(key_client.json('GET', '/resources'), list))
        rotated = admin.json('POST', '/api-keys/' + key['id'] + '/rotate', {})
        key_client.json('GET', '/resources', expected=(401, 403))
        check('rotated-old-secret-invalid', True)
        key_client = Client(args.base, secret=rotated.pop('secret'))
        check('rotated-new-secret-valid', isinstance(key_client.json('GET', '/resources'), list))
        admin.json('PUT', '/api-keys/' + key['id'], {'expiresAt': '2000-01-01T00:00:00Z'})
        key_client.json('GET', '/resources', expected=(401, 403))
        check('expired-key-rejected', True)
        admin.json('PUT', '/api-keys/' + key['id'], {'expiresAt': ''})
        bundle = admin.json('PUT', '/resource-bundles/' + bundle['id'], {**bundle, 'resourceIds': [skill['id']]})
        key_client.json('GET', '/resources/' + agent['id'], expected=403)
        check('bundle-removal-revokes-key-resource', True)
        unknown_bundle = create_bundle(admin, [unknown['id']], '未知用量')
        unknown_key = new_key(admin, [unknown_bundle['id']])
        key_ids.append(unknown_key['id'])
        unknown_client = Client(args.base, secret=unknown_key.pop('secret'))
        run(unknown_client, unknown['id'], 'key-provider-unknown-usage')
        unknown_audit = wait_audit(admin, unknown_key['id'], lambda d: d['summary'].get('unknownModelCalls', 0) >= 1)
        check('unknown-usage-not-counted-as-settled-zero', unknown_audit['summary']['unknownModelCalls'] >= 1 and unknown_audit['summary']['settledModelCalls'] == 0)
        if args.real_model_id:
            real_bundle = create_bundle(admin, [args.real_model_id], '真实模型')
            real_key = new_key(admin, [real_bundle['id']])
            key_ids.append(real_key['id'])
            real_client = Client(args.base, secret=real_key.pop('secret'))
            real_run = run(real_client, args.real_model_id, 'key-real-model')
            real_audit = wait_audit(admin, real_key['id'], lambda d: d['summary'].get('modelCalls', 0) >= 1 and d['summary'].get('reservedModelCalls', 1) == 0, seconds=30)
            check('real-provider-reports-positive-actual-tokens', real_audit['summary']['settledModelCalls'] >= 1 and real_audit['summary']['totalTokens'] > 0)
            report['realProvider'] = {'modelId': args.real_model_id, 'runId': real_run['id'], 'apiKeyId': real_key['id'], 'summary': real_audit['summary'], 'models': real_audit['models']}
        admin.json('DELETE', '/api-keys/' + key['id'])
        key_client.json('GET', '/resources', expected=(401, 403))
        check('deleted-key-rejected', True)
        final_audit = wait_audit(admin, key['id'], lambda d: d['summary'].get('denied', 0) >= 5)
        check('deletion-preserves-historical-audit', final_audit['summary']['totalTokens'] == 25)
        admin.json('DELETE', '/resource-bundles/' + bundle['id'])
        check('deleted-bundle-disappears', bundle['id'] not in {b['id'] for b in admin.json('GET', '/resource-bundles')})
        bob.json('GET', '/api-key-audits', expected=403)
        check('non-admin-cannot-read-platform-key-audit', True)
        failed_tool = resource(admin, 'TOOL', {'kind': 'JAVA', 'handlerId': 'unregistered-open-' + TAG, 'readOnly': True, 'inputSchema': {}})
        failed_bundle = create_bundle(admin, [failed_tool['id']], '失败审计')
        failed_key = new_key(admin, [failed_bundle['id']])
        key_ids.append(failed_key['id'])
        failed_client = Client(args.base, secret=failed_key.pop('secret'))
        failed_events = failed_client.json('POST', '/tools/' + failed_tool['id'] + '/invoke', {'arguments': {}})
        specific_code = next(e['payload']['code'] for e in failed_events if e.get('type') == 'failure')
        check('tool-sse-failure-contains-specific-code', specific_code == 'TOOL_NOT_FOUND')
        failed_audit = wait_audit(admin, failed_key['id'], lambda d: d['summary'].get('failed', 0) == 1)
        check('HTTP200-SSE-failure-keeps-original-error', any(i['status'] == 200 and i['outcome'] == 'FAILED' and i['errorCode'] == specific_code for i in failed_audit['items']))
        failed_client.json('POST', '/tools/' + failed_tool['id'] + '/invoke', {}, expected=400)
        validation_audit = wait_audit(admin, failed_key['id'], lambda d: any(i['status'] == 400 for i in d['items']))
        check('validation-error-audit-has-real-HTTP400', any(i['status'] == 400 for i in validation_audit['items']))
        admin.json('DELETE', '/resource-bundles/' + failed_bundle['id'])
        admin.json('PUT', '/api-keys/' + failed_key['id'], {'enabled': False})
        check('key-disable-works-after-bound-bundle-deleted', True)
        repaired = admin.json('PUT', '/api-keys/' + failed_key['id'], {'bundleIds': []})
        check('key-can-remove-deleted-bundle-binding', repaired['bundleIds'] == [])
        check('fixture-requests-all-streaming', all(c['stream'] for c in server.calls))
        report['fixtureRequests'] = len(server.calls)
        report['keyAuditSummary'] = final_audit['summary']
        report['exitCode'] = 0
    except Exception as error:
        report['exitCode'] = 1
        report['failure'] = {'type': type(error).__name__, 'message': str(error)[:350]}
        print('API_ACCEPTANCE_FAILED', type(error).__name__, str(error)[:350], flush=True)
    finally:
        # 删除本轮生成的Key，不留下可用的测试凭证；审计仍保留。
        for key_id in key_ids:
            try:
                admin.json('DELETE', '/api-keys/' + key_id, expected=(200, 404))
            except Exception:
                report.setdefault('cleanupErrors', []).append({'keyId': key_id, 'action': 'delete'})
        server.shutdown(); server.server_close(); thread.join(timeout=5)
        report.update({'checks': CHECKS, 'created': CREATED, 'runs': RUNS, 'passed': len(CHECKS), 'finishedAt': dt.datetime.now(dt.timezone.utc).isoformat()})
        jar = ROOT / 'runtime/app/newplatform-server-1.0.0.jar'
        if jar.exists():
            report['runtimeJarSha256'] = hashlib.sha256(jar.read_bytes()).hexdigest()
        out = ROOT / 'evidence/open-platform/api'
        out.mkdir(parents=True, exist_ok=True)
        (out / f'{TAG}.json').write_text(json.dumps(report, ensure_ascii=False, indent=2))
        (out / 'latest.json').write_text(json.dumps(report, ensure_ascii=False, indent=2))
        print('OPEN_PLATFORM_API_' + ('PASSED' if report['exitCode'] == 0 else 'FAILED'), 'checks=' + str(len(CHECKS)), flush=True)
    return report['exitCode']


if __name__ == '__main__':
    sys.exit(main())
