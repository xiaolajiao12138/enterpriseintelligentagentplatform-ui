#!/usr/bin/env python3
"""通过真实提供商验证当前JAR的Agent流式调用，仅记录元数据，不保存提示或回答。"""
import hashlib
import json
from pathlib import Path
import time
import urllib.parse
import uuid
from workbench_http import Client

ROOT = Path(__file__).resolve().parents[3]


def main():
    """新建独立验收会话，复用已配置真实体验Agent，不改模型资源或用户会话。"""
    client = Client('http://127.0.0.1:18080', 'admin')
    agent_id = '5484ff86-679f-4b0a-9dcf-14fee331bc2a'
    output = ROOT / 'evidence/gaps/real-model.json'
    checks = []
    record = {'startedAt': time.time(), 'agentId': agent_id, 'checks': checks,
              'runtimeJarSha256': hashlib.sha256((ROOT / 'runtime/app/newplatform-server-1.0.0.jar').read_bytes()).hexdigest()}

    def check(name, condition):
        """断言名与布尔结果可持久化；完整响应只保留在内存。"""
        checks.append({'name': name, 'passed': bool(condition)})
        if not condition:
            raise AssertionError(name)

    try:
        agent = client.call('GET', '/resources/' + agent_id)
        model_id = agent['config']['modelId']
        model = client.call('GET', '/resources/' + model_id)
        host = urllib.parse.urlparse(model['config']['baseUrl']).hostname
        check('provider-is-configured-external-host', bool(host) and host not in ('localhost', '127.0.0.1', '::1'))
        record.update({'modelId': model_id, 'providerHost': host, 'model': model['config'].get('model')})
        session = client.call('POST', '/sessions', {'title': 'gap-real-provider-' + uuid.uuid4().hex[:8], 'agentId': agent_id})
        record['sessionId'] = session['id']
        events = client.call('POST', '/sessions/' + session['id'] + '/runs', {
            'resourceId': agent_id, 'input': '请根据平台使用说明，用两句话解释：组织授权默认覆盖谁，是否可以选择覆盖下级组织。',
            'clientRequestId': str(uuid.uuid4()), 'attachmentIds': []})
        run_id = events[0]['runId']
        record['runId'] = run_id
        check('real-agent-delivers-streamed-deltas', any(event.get('type') == 'message.delta' for event in events))
        run = client.call('GET', '/runs/' + run_id)
        record.update({'status': run['status'], 'errorCode': run.get('errorCode'), 'eventCount': len(events)})
        check('real-agent-completes', run['status'] == 'COMPLETED')
        check('real-agent-produces-answer', bool(run.get('result', {}).get('text')))
        usage = [row for row in client.call('GET', '/operations/usage') if row.get('runId') == run_id]
        check('real-model-usage-recorded', bool(usage))
        record['usage'] = [{key: row.get(key) for key in ('resourceId', 'status', 'totalTokens', 'inputTokens', 'outputTokens')} for row in usage]
        record['exitCode'] = 0
    except Exception as error:
        record['exitCode'] = 1
        record['error'] = type(error).__name__ + ': ' + str(error)
    record['elapsedSeconds'] = round(time.time() - record['startedAt'], 2)
    output.write_text(json.dumps(record, ensure_ascii=False, indent=2) + '\n')
    print(json.dumps(record, ensure_ascii=False))
    return record['exitCode']


if __name__ == '__main__':
    raise SystemExit(main())
