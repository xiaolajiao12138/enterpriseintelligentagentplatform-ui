#!/usr/bin/env python3
"""新服务启动后验收资源契约；仅保留状态、ID和布尔断言，不保存提示词、响应正文或秘密。"""
import argparse
from contextlib import contextmanager
import hashlib
import http.cookiejar
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import sys
import threading
import urllib.error
import urllib.request
import uuid

ROOT = Path(__file__).resolve().parents[3]
OUT = ROOT / 'evidence/gaps/resources-api.json'
RESULTS = []
CREATED = []


class Client:
    """不同身份各自维护Cookie，验收不改变已有用户或组织状态。"""
    def __init__(self, base, user):
        self.base = base.rstrip('/') + '/api'
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))
        self.call('POST', '/auth/login', {'userId': user})

    def call(self, method, path, body=None, expected=200, content_type='application/json'):
        """调用实际API，错误仅显示HTTP状态和稳定业务码。"""
        data = body if isinstance(body, bytes) else None if body is None else json.dumps(body).encode()
        request = urllib.request.Request(self.base + path, data=data, method=method, headers={'Content-Type': content_type})
        try:
            response = self.opener.open(request, timeout=60)
        except urllib.error.HTTPError as error:
            response = error
        status, raw = response.code, response.read().decode()
        if status != expected:
            try:
                code = json.loads(raw).get('code', 'UNKNOWN')
            except Exception:
                code = 'NON_JSON'
            raise AssertionError(f'{method} {path}: expected {expected}, HTTP {status}, code={code}')
        if response.headers.get('Content-Type', '').startswith('text/event-stream'):
            return [json.loads(line[5:].strip()) for line in raw.splitlines() if line.startswith('data:')]
        return json.loads(raw) if raw else None


def check(name, condition):
    """只记录断言名与通过状态，失败不展开对象正文。"""
    assert condition, name
    RESULTS.append({'name': name, 'status': 'PASS'})
    print('PASS', name, flush=True)


def create(client, kind, config, **metadata):
    """创建带唯一验收前缀的草稿，保留ID用于主代理抽查。"""
    resource = client.call('POST', '/resources', {'type': kind, 'name': '资源补齐验收-' + kind + '-' + uuid.uuid4().hex[:8], 'ownerOrgId': 'group', 'config': config, 'bindings': [], **metadata})
    CREATED.append({'id': resource['id'], 'type': kind})
    return resource


def publish(client, resource):
    """显式调用发布接口，不将创建草稿当成发布。"""
    return client.call('POST', '/resources/' + resource['id'] + '/publish', {})


def grant(client, resource, user):
    """仅给本次新建资源授予指定人的USE权限。"""
    client.call('POST', '/resource-grants', {'resourceId': resource['id'], 'subjectType': 'USER', 'subjectId': user, 'actions': ['USE']})


def invoke(client, resource):
    """通过流式入口真实调用本次创建的工具，不请求外网服务。"""
    return client.call('POST', '/tools/' + resource['id'] + '/invoke', {'arguments': {}})


def succeeded(events):
    return any(event.get('type') == 'terminal' and event.get('payload', {}).get('status') == 'SUCCEEDED' for event in events)


@contextmanager
def counted_provider():
    """仅在主代理执行API验收时占用随机本机端口，记录请求次数并在结束时关闭本任务服务。"""
    requests = []

    class Handler(BaseHTTPRequestHandler):
        """返回固定JSON和最小Streamable HTTP MCP，不记录请求头或业务正文。"""
        def do_GET(self):
            if self.path == '/mcp':
                self.send_error(405)
                return
            requests.append(True)
            data = b'{"value":"ok"}'
            self.send_response(200)
            self.send_header('Content-Type', 'application/json')
            self.send_header('Content-Length', str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def do_POST(self):
            """实现初始化、发现和只读echo调用，供统一服务启动后的真实SDK验收。"""
            message = json.loads(self.rfile.read(int(self.headers.get('Content-Length', '0'))))
            method = message.get('method')
            requests.append(method)
            if 'id' not in message:
                self.send_response(202)
                self.send_header('Content-Length', '0')
                self.end_headers()
                return
            if method == 'initialize':
                result = {'protocolVersion': message.get('params', {}).get('protocolVersion', '2024-11-05'), 'capabilities': {'tools': {}}, 'serverInfo': {'name': 'resource-gap-mcp', 'version': '1.0.0'}}
            elif method == 'tools/list':
                result = {'tools': [{'name': 'resource_gap_echo', 'description': '本机验收只读echo', 'inputSchema': {'type': 'object', 'properties': {'value': {'type': 'string'}}, 'required': ['value']}, 'annotations': {'readOnlyHint': True}}]}
            elif method == 'tools/call':
                result = {'content': [{'type': 'text', 'text': json.dumps({'echo': message.get('params', {}).get('arguments', {}).get('value'), 'fixture': True})}], 'isError': False}
            else:
                result = {}
            data = json.dumps({'jsonrpc': '2.0', 'id': message['id'], 'result': result}).encode()
            self.send_response(200)
            self.send_header('Content-Type', 'application/json')
            self.send_header('Content-Length', str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def log_message(self, *_args):
            pass

    server = ThreadingHTTPServer(('127.0.0.1', 0), Handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        yield f'http://127.0.0.1:{server.server_port}/query', requests
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=5)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--base', default='http://127.0.0.1:18080')
    parser.add_argument('--admin', default='admin')
    parser.add_argument('--reader', default='carol')
    args = parser.parse_args()
    if not args.base.startswith(('http://127.0.0.1:', 'http://localhost:')):
        raise ValueError('验收脚本仅允许主代理授权的本机测试服务')
    admin, reader = Client(args.base, args.admin), Client(args.base, args.reader)
    rejected = admin.call('POST', '/resources', {'type': 'TOOL', 'name': '标签限制验收', 'config': {}, 'tags': ['1', '2', '3', '4', '5', '6']}, expected=400)
    check('server-rejects-more-than-five-tags', rejected.get('code') == 'VALIDATION_FAILED')
    model = publish(admin, create(admin, 'MODEL', {'provider': '验收兼容厂商', 'protocol': 'OPENAI_COMPATIBLE', 'baseUrl': 'http://127.0.0.1:9/v1', 'model': 'synthetic-not-invoked', 'capabilities': ['CHAT'], 'contextWindow': 32768, 'supportedReasoningEfforts': ['low']}))
    schema_one = {'type': 'object', 'properties': {'region': {'type': 'string', 'default': '总部'}}}
    agent = publish(admin, create(admin, 'AGENT', {'modelId': model['id'], 'systemPrompt': 'synthetic-published-template', 'inputSchema': schema_one, 'outputSchema': {}, 'promptVariables': {'region': '总部'}, 'replyStyle': '简洁', 'reasoningEffort': 'low'}, category='经营', tags=['能源', '查询'], emoji='⚡', versionNotes='首版'))
    check('metadata-saved-and-clean-after-publish', agent.get('category') == '经营' and agent.get('tags') == ['能源', '查询'] and agent.get('emoji') == '⚡' and agent.get('versionNotes') == '首版' and not agent['hasUnpublishedChanges'])
    check('author-is-server-resolved', bool(agent.get('authorName')) and agent.get('ownerId') == args.admin)
    grant(admin, agent, args.reader)
    limited = reader.call('GET', '/resources/' + agent['id'])
    check('use-detail-exposes-only-published-invocation', limited.get('invocation') == {'inputSchema': schema_one, 'publishedVersion': 1} and not any(key in limited for key in ['config', 'bindings', 'explicitBindings', 'bindingVersions']))
    schema_two = {'type': 'object', 'properties': {'year': {'type': 'integer'}}}
    config_two = {**agent['config'], 'inputSchema': schema_two, 'systemPrompt': 'synthetic-unpublished-template'}
    draft = admin.call('PUT', '/resources/' + agent['id'], {'recordVersion': agent['recordVersion'], 'category': '财务', 'tags': ['预算'], 'emoji': '📊', 'versionNotes': '下一版', 'config': config_two})
    check('metadata-and-schema-change-mark-draft-dirty', draft['hasUnpublishedChanges'] and draft['config']['inputSchema'] == schema_two)
    snapshots = admin.call('GET', '/resources/' + agent['id'] + '/versions')
    check('published-snapshot-retains-metadata-and-schema', snapshots[0]['category'] == '经营' and snapshots[0]['tags'] == ['能源', '查询'] and snapshots[0]['versionNotes'] == '首版' and snapshots[0]['config']['inputSchema'] == schema_one and snapshots[0]['explicitBindings'] == [])
    old_use = reader.call('GET', '/resources/' + agent['id'])
    check('unpublished-input-schema-does-not-change-use-form', old_use['invocation']['inputSchema'] == schema_one and old_use['category'] == '经营')
    use_list = admin.call('GET', '/resources?action=USE')
    entry = next(item for item in use_list if item['id'] == agent['id'])
    check('use-list-is-sanitized-even-for-maintainer', not any(key in entry for key in ['config', 'bindings', 'explicitBindings', 'bindingVersions']) and entry['invocation']['inputSchema'] == schema_one)
    model_entry = next(item for item in use_list if item['id'] == model['id'])
    check('model-directory-exposes-safe-filter-metadata', model_entry['provider'] == '验收兼容厂商' and model_entry['protocol'] == 'OPENAI_COMPATIBLE' and model_entry['contextWindow'] == 32768 and model_entry['capabilities'] == ['CHAT'] and 'config' not in model_entry)
    admin.call('PUT', '/resources/' + agent['id'], {'recordVersion': agent['recordVersion'], 'description': 'stale'}, expected=409)
    check('stale-save-conflict-preserved', True)
    agent = publish(admin, draft)
    check('republish-updates-input-form-and-clears-dirty', not agent['hasUnpublishedChanges'] and reader.call('GET', '/resources/' + agent['id'])['invocation'] == {'inputSchema': schema_two, 'publishedVersion': 2})
    model_two = publish(admin, create(admin, 'MODEL', {**model['config'], 'model': 'synthetic-model-two'}))
    binding_agent = publish(admin, create(admin, 'AGENT', {'modelId': model['id']}))
    binding_agent = admin.call('PUT', '/resources/' + binding_agent['id'], {'config': {'modelId': model_two['id']}})
    check('agent-omitted-bindings-recomputes-model-dependency', binding_agent['bindings'] == [model_two['id']] and binding_agent['explicitBindings'] == [])
    binding_agent = publish(admin, binding_agent)
    check('agent-publish-freezes-only-current-automatic-model', set(binding_agent['bindingVersions']) == {model_two['id']})
    binding_agent = admin.call('PUT', '/resources/' + binding_agent['id'], {'explicitBindings': [model['id']]})
    binding_agent = admin.call('PUT', '/resources/' + binding_agent['id'], {'config': {'modelId': model['id']}})
    binding_agent = admin.call('PUT', '/resources/' + binding_agent['id'], {'config': {'modelId': model_two['id']}})
    check('explicit-binding-overlapping-old-model-is-preserved', binding_agent['explicitBindings'] == [model['id']] and set(binding_agent['bindings']) == {model['id'], model_two['id']})
    binding_agent = admin.call('PUT', '/resources/' + binding_agent['id'], {'explicitBindings': [], 'config': {'modelId': model_two['id']}})
    binding_agent = admin.call('PUT', '/resources/' + binding_agent['id'], {'bindings': [model['id']]})
    check('legacy-api-explicit-bindings-still-preserved', binding_agent['explicitBindings'] == [model['id']] and set(binding_agent['bindings']) == {model['id'], model_two['id']})
    workflow = publish(admin, create(admin, 'WORKFLOW', {'inputSchema': schema_one, 'nodes': [{'id': 'start', 'type': 'START', 'config': {}}, {'id': 'end', 'type': 'END', 'config': {}}], 'edges': [{'source': 'start', 'target': 'end'}]}))
    grant(admin, workflow, args.reader)
    workflow_use = reader.call('GET', '/resources/' + workflow['id'])
    check('workflow-use-has-published-form-without-config', workflow_use.get('invocation') == {'inputSchema': schema_one, 'publishedVersion': 1} and not any(key in workflow_use for key in ['config', 'bindings', 'explicitBindings', 'bindingVersions']))
    tool = publish(admin, create(admin, 'TOOL', {'kind': 'JAVA', 'handlerId': 'current_identity', 'readOnly': True}))
    node_config = {'nodes': [{'id': 'start', 'type': 'START', 'config': {}}, {'id': 'tool', 'type': 'TOOL', 'config': {'resourceId': tool['id']}}, {'id': 'end', 'type': 'END', 'config': {}}], 'edges': [{'source': 'start', 'target': 'tool'}, {'source': 'tool', 'target': 'end'}]}
    empty_flow = {'nodes': [{'id': 'start', 'type': 'START', 'config': {}}, {'id': 'end', 'type': 'END', 'config': {}}], 'edges': [{'source': 'start', 'target': 'end'}]}
    binding_flow = publish(admin, create(admin, 'WORKFLOW', node_config))
    binding_flow = admin.call('PUT', '/resources/' + binding_flow['id'], {'config': empty_flow})
    check('removed-workflow-node-removes-automatic-dependency', binding_flow['bindings'] == [] and binding_flow['explicitBindings'] == [])
    binding_flow = publish(admin, binding_flow)
    check('workflow-publish-removes-obsolete-binding-version', binding_flow['bindingVersions'] == {})
    binding_flow = admin.call('PUT', '/resources/' + binding_flow['id'], {'config': node_config, 'explicitBindings': [tool['id']]})
    binding_flow = admin.call('PUT', '/resources/' + binding_flow['id'], {'config': empty_flow})
    check('removed-workflow-node-preserves-explicit-dependency', binding_flow['bindings'] == [tool['id']] and binding_flow['explicitBindings'] == [tool['id']])
    check('tool-without-output-schema-keeps-success-behavior', succeeded(invoke(admin, tool)))
    for output_schema, name, expect_success in [({}, 'empty-schema-is-optional', True), ({'type': 'object', 'properties': {'userId': {'type': 'string'}}, 'required': ['userId']}, 'configured-output-schema-accepts-result', True), ({'type': 'object', 'properties': {'userId': {'type': 'number'}}, 'required': ['userId']}, 'configured-output-schema-rejects-invalid-result', False)]:
        tool = admin.call('PUT', '/resources/' + tool['id'], {'config': {**tool['config'], 'outputSchema': output_schema}})
        tool = publish(admin, tool)
        events = invoke(admin, tool)
        check(name, succeeded(events) if expect_success else any(event.get('type') == 'failure' and event.get('payload', {}).get('code') == 'DOWNSTREAM_RESPONSE_INVALID' for event in events) and not succeeded(events))
    audits = admin.call('GET', '/operations/audit-records?resourceId=' + tool['id'])
    succeeded_audits = [row for row in audits if row.get('action') == 'CAPABILITY_SUCCEEDED']
    failed_audits = [row for row in audits if row.get('action') == 'CAPABILITY_FAILED']
    check('capability-audit-has-resource-tool-and-error-fields', bool(succeeded_audits) and bool(failed_audits) and all(row.get('module') == 'TOOL' and row.get('toolName') == 'current_identity' for row in succeeded_audits + failed_audits) and any(row.get('errorCode') == 'DOWNSTREAM_RESPONSE_INVALID' for row in failed_audits))
    with counted_provider() as (url, requests):
        # HTTP调用既有契约要求非空参数Schema；本用例只验证输出Schema，显式提供允许空参数的输入定义。
        valid_config = {'kind': 'HTTP', 'method': 'GET', 'url': url, 'readOnly': True, 'inputSchema': {'type': 'object', 'properties': {}, 'additionalProperties': False}, 'outputMapping': {'value': '/value'}, 'outputSchema': {'type': 'object', 'required': ['value'], 'properties': {'value': {'$ref': '#/$defs/text'}}, '$defs': {'text': {'type': 'string'}}}}
        http_tool = publish(admin, create(admin, 'TOOL', valid_config))
        check('valid-local-schema-reference-calls-real-provider', succeeded(invoke(admin, http_tool)) and len(requests) == 1)
        invalid_schemas = [('type', {'type': 'invalid-type'}), ('required', {'required': 'value'}), ('regex', {'type': 'object', 'patternProperties': {'[': {'type': 'string'}}}), ('remote-ref', {'$ref': 'http://127.0.0.1:9/remote-schema'}), ('nested-remote-ref', {'properties': {'value': {'$ref': 'https://example.test/schema'}}}), ('unresolved-local-ref', {'$ref': '#/$defs/missing'})]
        for name, output_schema in invalid_schemas:
            admin.call('PUT', '/resources/' + http_tool['id'], {'config': {**valid_config, 'outputSchema': output_schema}})
            count = len(requests)
            rejected = admin.call('POST', '/resources/' + http_tool['id'] + '/publish', {}, expected=422)
            check('invalid-output-schema-' + name + '-fails-before-provider', rejected.get('code') == 'VALIDATION_FAILED' and len(requests) == count)
            current = admin.call('GET', '/resources/' + http_tool['id'])
            check('invalid-output-schema-' + name + '-keeps-old-published-version', current['publishedVersion'] == 1 and succeeded(invoke(admin, http_tool)) and len(requests) == count + 1)
        literal_config = {**valid_config, 'outputSchema': {'type': 'object', 'properties': {'value': {'type': 'string', 'default': {'$ref': 'literal-not-a-reference'}}, '$ref': {'type': 'string'}}}}
        http_tool = publish(admin, admin.call('PUT', '/resources/' + http_tool['id'], {'config': literal_config}))
        check('schema-property-name-and-default-do-not-become-references', succeeded(invoke(admin, http_tool)))
    mcp = create(admin, 'MCP', {'transport': 'STREAMABLE_HTTP', 'url': 'http://127.0.0.1:9/mcp', 'readOnly': True, 'allowedTools': [], 'timeoutSeconds': 30})
    check('mcp-import-contract-creates-draft-only', mcp['status'] == 'DRAFT' and mcp['publishedVersion'] == 0)
    with counted_provider() as (url, requests):
        mcp = create(admin, 'MCP', {'transport': 'STREAMABLE_HTTP', 'url': url.rsplit('/', 1)[0] + '/mcp', 'readOnly': True, 'allowedTools': [], 'timeoutSeconds': 10})
        check('mcp-first-draft-starts-without-discovered-tools', not mcp['config'].get('tools'))
        discovery = admin.call('POST', '/mcp-connections/' + mcp['id'] + '/discover', {})
        latest = admin.call('GET', '/resources/' + mcp['id'])
        check('mcp-first-discovery-saves-tools-and-advances-record-version', latest['recordVersion'] > mcp['recordVersion'] and [tool['name'] for tool in latest['config']['tools']] == ['resource_gap_echo'])
        saved = admin.call('PUT', '/resources/' + mcp['id'], {'config': {**latest['config'], 'allowedTools': [tool['name'] for tool in discovery['tools']]}, 'recordVersion': latest['recordVersion']})
        check('mcp-allowlist-save-preserves-discovered-tools', saved['config']['tools'] == latest['config']['tools'] and saved['config']['allowedTools'] == ['resource_gap_echo'])
        rejected = admin.call('PUT', '/resources/' + mcp['id'], {'config': {**latest['config'], 'allowedTools': []}, 'recordVersion': latest['recordVersion']}, expected=409)
        current = admin.call('GET', '/resources/' + mcp['id'])
        check('mcp-stale-allowlist-save-conflicts-without-overwriting-tools', rejected.get('code') == 'VERSION_CONFLICT' and current['config'] == saved['config'])
        mcp = publish(admin, saved)
        snapshots = admin.call('GET', '/resources/' + mcp['id'] + '/versions')
        check('mcp-first-publish-retains-discovery-and-allowlist', snapshots[0]['config']['tools'] == saved['config']['tools'] and snapshots[0]['config']['allowedTools'] == ['resource_gap_echo'])
        events = admin.call('POST', '/tools/' + mcp['id'] + '/invoke', {'arguments': {'toolName': 'resource_gap_echo', 'arguments': {'value': 'first-discovery'}}})
        answer = next((event['payload'] for event in events if event.get('type') == 'capability.result'), {})
        content = answer.get('result', {}).get('content', [])
        echo = json.loads(content[0]['text']) if content else {}
        check('mcp-first-discovery-save-publish-real-call-succeeds', succeeded(events) and requests.count('tools/call') == 1 and answer.get('toolName') == 'resource_gap_echo' and echo == {'echo': 'first-discovery', 'fixture': True})
    script = create(admin, 'SCRIPT', {})
    boundary = 'resource-gap-' + uuid.uuid4().hex
    body = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="fixed.py"\r\nContent-Type: text/plain\r\n\r\nprint("fixed-only")\n\r\n--{boundary}\r\nContent-Disposition: form-data; name="metadata"\r\n\r\n' + json.dumps({'interpreter': 'python3', 'argumentsSchema': {'type': 'object'}}) + f'\r\n--{boundary}--\r\n').encode()
    uploaded = admin.call('POST', '/scripts/' + script['id'] + '/versions', body, content_type='multipart/form-data; boundary=' + boundary)
    script = publish(admin, script)
    stdio = create(admin, 'MCP', {'transport': 'STDIO', 'scriptVersionId': uploaded['version']['id'], 'arguments': [], 'readOnly': True, 'allowedTools': []})
    check('mcp-stdio-draft-retains-published-fixed-version', stdio['config']['scriptVersionId'] == script['config']['scriptVersionId'] and script['id'] in stdio['bindings'] and stdio['publishedVersion'] == 0)
    script_tool = create(admin, 'TOOL', {'kind': 'SCRIPT', 'scriptId': script['id']})
    script_tool = admin.call('PUT', '/resources/' + script_tool['id'], {'config': {**script_tool['config'], 'kind': 'JAVA', 'handlerId': 'current_identity'}})
    check('changing-tool-kind-removes-inactive-script-dependency', script_tool['bindings'] == [] and script_tool['explicitBindings'] == [])


if __name__ == '__main__':
    failure = None
    completed = False
    try:
        main()
        completed = True
    except Exception as error:
        failure = type(error).__name__
        print('RESOURCES_API_FAILED', failure, str(error) if isinstance(error, AssertionError) else '', file=sys.stderr)
    finally:
        OUT.parent.mkdir(parents=True, exist_ok=True)
        sources = ['server/src/main/java/com/shenzhenenergy/newplatform/assets/ResourceService.java', 'server/src/main/java/com/shenzhenenergy/newplatform/capabilities/CapabilityService.java', 'server/src/main/java/com/shenzhenenergy/newplatform/capabilities/McpService.java', 'web/src/views/ResourcesView.vue']
        OUT.write_text(json.dumps({'status': 'FAILED' if failure else 'PASS' if completed else 'NOT_COMPLETED', 'failureType': failure, 'sourceHashes': {file: hashlib.sha256((ROOT / file).read_bytes()).hexdigest() for file in sources}, 'createdResources': CREATED, 'results': RESULTS}, ensure_ascii=False, indent=2))
    if failure:
        sys.exit(1)
    print('RESOURCES_API_PASS', len(RESULTS))
