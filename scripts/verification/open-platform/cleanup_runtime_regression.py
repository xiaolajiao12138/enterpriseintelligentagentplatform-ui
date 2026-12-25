#!/usr/bin/env python3
"""归档本轮运行回归证据，仅清理指定报告登记且名称匹配的验收资源和计划。"""
import json
from pathlib import Path
import shutil
import sys

sys.dont_write_bytecode = True
from acceptance_api import Client

ROOT = Path(__file__).resolve().parents[3]
OUT = ROOT / 'evidence/open-platform/runtime'
SOURCE = ROOT / 'evidence/acceptance/runtime/runtime-results.json'
PREFIX = 'accept-run-20261024T221933-cd5a46'
data = json.loads(SOURCE.read_text())
assert data['prefix'] == PREFIX and data['counts'] == {'passed': 11, 'failed': 0}
OUT.mkdir(parents=True, exist_ok=True)
shutil.copyfile(SOURCE, OUT / 'runtime-results.json')
admin = Client('http://127.0.0.1:18080', 'admin')
alice = Client('http://127.0.0.1:18080', 'alice')
result = {'prefix': PREFIX, 'resources': [], 'schedules': [], 'sessions': []}

# 删除前先核对报告 ID、当前名称与资源关联，避免触及旧验收或用户业务数据。
schedule_ids = {row['scheduleId'] for check in data['checks']
                if check['name'] == 'once-interval-cron-and-trigger-idempotency'
                for row in check['details']}
for row in alice.json('GET', '/schedules'):
    if row['id'] not in schedule_ids:
        continue
    assert row['name'].startswith(PREFIX + '-')
    assert row['resourceId'] in data['resources'].values()
    assert row.get('enabled') is False
    alice.json('DELETE', '/schedules/' + row['id'])
    result['schedules'].append(row['id'])

# 只移除标题完全匹配本轮随机前缀的会话，不枚举或保存消息正文。
for user, client in [('alice', alice), ('builder', Client('http://127.0.0.1:18080', 'builder'))]:
    for row in client.json('GET', '/sessions'):
        if row.get('title') != PREFIX:
            continue
        assert row.get('agentId') in data['resources'].values()
        client.json('DELETE', '/sessions/' + row['id'])
        result['sessions'].append({'id': row['id'], 'user': user})
for identity in data['resources'].values():
    row, status, _ = admin.call('GET', '/resources/' + identity, expected=(200, 404))
    if status == 404:
        continue
    assert row['name'].startswith(PREFIX + '-')
    admin.json('DELETE', '/resources/' + identity)
    result['resources'].append(identity)
result['exitCode'] = 0
(OUT / 'cleanup.json').write_text(json.dumps(result, indent=2) + '\n')
print('RUNTIME_FIXTURE_CLEANUP_PASSED', 'resources=' + str(len(result['resources'])),
      'schedules=' + str(len(result['schedules'])), 'sessions=' + str(len(result['sessions'])))
