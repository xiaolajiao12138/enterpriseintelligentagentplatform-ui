#!/usr/bin/env python3
"""仅清理本轮API验收报告明确登记的资源/包；Key与审计保留，用户既有资源不触及。"""
from pathlib import Path
import json
import re
import sys
sys.dont_write_bytecode = True
from acceptance_api import Client
ROOT = Path(__file__).resolve().parents[3]
admin = Client('http://127.0.0.1:18080', 'admin')
reports = ROOT / 'evidence/open-platform/api'
bundles = {b['id']: b for b in admin.json('GET', '/resource-bundles')}
result = {'removed': [], 'skippedDeleted': [], 'checkedReports': []}
seen = set()
for file in sorted(reports.glob('*.json')):
    if not re.fullmatch(r'(?:[0-9a-f]{8}|bundle-regression-[0-9a-f]{8})\.json', file.name):
        continue
    data = json.loads(file.read_text()); tag = data.get('tag')
    if not tag or tag not in file.name:
        raise AssertionError('report-tag-mismatch')
    result['checkedReports'].append(file.name)
    rows = sorted(data.get('created', []), key=lambda r: 0 if r['kind'] == 'bundle' else 1)
    for row in rows:
        kind, identity = row['kind'], row['id']
        if kind not in {'bundle', 'resource'} or (kind, identity) in seen:
            continue
        seen.add((kind, identity))
        if kind == 'bundle':
            current = bundles.get(identity)
        else:
            current, status, _ = admin.call('GET', '/resources/' + identity, expected=(200, 404))
            if status == 404:
                current = None
        if current is None:
            result['skippedDeleted'].append({'kind': kind, 'id': identity}); continue
        if tag not in current.get('name', ''):
            raise AssertionError('fixture-name-tag-mismatch')
        admin.json('DELETE', ('/resource-bundles/' if kind == 'bundle' else '/resources/') + identity)
        result['removed'].append({'kind': kind, 'id': identity})
result['exitCode'] = 0
(reports / 'cleanup.json').write_text(json.dumps(result, indent=2))
print('API_FIXTURE_CLEANUP_PASSED', 'removed=' + str(len(result['removed'])), 'alreadyDeleted=' + str(len(result['skippedDeleted'])))
