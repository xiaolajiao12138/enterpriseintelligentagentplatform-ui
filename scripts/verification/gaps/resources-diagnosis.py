#!/usr/bin/env python3
"""用独立资源和随机端口fixture核实HTTP工具参数Schema缺失，不修改生产源码或他人资源。"""
import hashlib
import json
from pathlib import Path
import runpy

ROOT = Path(__file__).resolve().parents[3]
helpers = runpy.run_path(str(Path(__file__).with_name('resources-api.py')))
client = helpers['Client']('http://127.0.0.1:18080', 'admin')
with helpers['counted_provider']() as (url, requests):
    # 先隔离参数Schema问题，避免输出元Schema的独立classloader故障遮蔽调用前置行为。
    config = {'kind': 'HTTP', 'method': 'GET', 'url': url, 'readOnly': True, 'outputMapping': {'value': '/value'}}
    resource = helpers['publish'](client, helpers['create'](client, 'TOOL', config))
    before = helpers['invoke'](client, resource)
    failure = next(event['payload'] for event in before if event.get('type') == 'failure')
    rejected_before_provider = not helpers['succeeded'](before) and len(requests) == 0 and failure.get('code') == 'VALIDATION_FAILED' and failure.get('message') == '能力缺少参数Schema'
    assert rejected_before_provider, 'unexpected original failure'
    fixed = client.call('PUT', '/resources/' + resource['id'], {'recordVersion': resource['recordVersion'], 'config': {**config, 'inputSchema': {'type': 'object', 'properties': {}, 'additionalProperties': False}}})
    fixed = helpers['publish'](client, fixed)
    after = helpers['invoke'](client, fixed)
    answer = next((event['payload'] for event in after if event.get('type') == 'capability.result'), None)
    succeeded_after_only_input_schema_change = helpers['succeeded'](after) and len(requests) == 1 and answer == {'value': 'ok'}
    assert succeeded_after_only_input_schema_change, 'input schema change did not resolve failure'
    files = ['server/src/main/java/com/shenzhenenergy/newplatform/capabilities/CapabilityService.java', 'server/src/main/java/com/shenzhenenergy/newplatform/capabilities/CapabilitySupport.java', 'scripts/verification/gaps/resources-api.py']
    evidence = {'status': 'PASS', 'resourceId': resource['id'], 'originalFailure': {'code': failure.get('code'), 'message': failure.get('message'), 'providerRequests': 0}, 'afterAddingInputSchema': {'status': 'SUCCEEDED', 'providerRequests': len(requests), 'resultMatchedFixture': True}, 'productionSourceChanged': False, 'sourceHashes': {file: hashlib.sha256((ROOT / file).read_bytes()).hexdigest() for file in files}}
    (ROOT / 'evidence/gaps/resources-diagnosis.json').write_text(json.dumps(evidence, ensure_ascii=False, indent=2))
    print('RESOURCES_DIAGNOSIS_PASS', json.dumps(evidence, ensure_ascii=False))
