#!/usr/bin/env python3
"""复测资源列表端到端耗时及Key动态范围；只操作本轮创建的登录态、资源包和Key。"""
import hashlib
import http.cookiejar
import json
from pathlib import Path
import time
import urllib.error
import urllib.request
import uuid

ROOT = Path(__file__).resolve().parents[2]
OUTPUT = ROOT / 'evidence/resources-performance'


class Client:
    """每个来源独立使用Cookie，Key凭证仅保留内存且不写入报告。"""
    def __init__(self, base, key=None):
        self.base, self.key = base, key
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))

    def call(self, path, method='GET', body=None, expected=200):
        """返回响应JSON、大小和实际耗时，失败仅报告HTTP状态。"""
        headers = {'Content-Type': 'application/json'}
        if self.key:
            headers['Authorization'] = 'Bearer ' + self.key
        request = urllib.request.Request(self.base + '/api' + path, method=method, headers=headers,
                                         data=None if body is None else json.dumps(body).encode())
        start = time.perf_counter()
        try:
            response = self.opener.open(request, timeout=60)
        except urllib.error.HTTPError as error:
            response = error
        raw = response.read()
        elapsed = round((time.perf_counter() - start) * 1000, 2)
        assert response.code == expected, f'HTTP status expected={expected} actual={response.code}'
        return json.loads(raw) if raw else None, len(raw), elapsed


def main():
    """先复测同源与直连，再用合成资源包验证Key收敛和停用，不调用模型。"""
    results, checks = [], []
    for base in ['http://127.0.0.1:18080', 'http://10.2.26.80:15173']:
        client = Client(base)
        try:
            client.call('/auth/login', 'POST', {'userId': 'admin'})
            for attempt in range(6):
                rows, size, elapsed = client.call('/resources?action=ASSIGN')
                canonical = json.dumps(rows, ensure_ascii=False, sort_keys=True, separators=(',', ':')).encode()
                results.append({'url': base + '/api/resources?action=ASSIGN', 'attempt': attempt,
                                'durationMs': elapsed, 'httpStatus': 200, 'resourceCount': len(rows),
                                'responseBytes': size, 'canonicalSha256': hashlib.sha256(canonical).hexdigest()})
        finally:
            client.call('/auth/logout', 'POST', {})
    report = {'measurements': results, 'checks': checks}
    OUTPUT.mkdir(parents=True, exist_ok=True)
    (OUTPUT / 'http-after.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
    assert len({row['canonicalSha256'] for row in results}) == 1, 'Repeated response changed during measurements'
    admin, bundle, key_row = Client('http://127.0.0.1:18080'), None, None
    try:
        admin.call('/auth/login', 'POST', {'userId': 'admin'})
        rows, _, _ = admin.call('/resources?action=USE')
        candidates = [row['id'] for row in rows if row.get('publishedVersion', 0) > 0][:2]
        assert len(candidates) == 2, 'Two published resources required'
        tag = uuid.uuid4().hex[:8]
        bundle, _, _ = admin.call('/resource-bundles', 'POST', {'name': '列表性能验收-' + tag, 'resourceIds': candidates})
        key_row, _, _ = admin.call('/api-keys', 'POST', {'name': '列表权限验收-' + tag, 'ownerOrgId': 'group',
                                                        'bundleIds': [bundle['id']]})
        key = Client(admin.base, key_row['secret'])
        visible, _, _ = key.call('/resources?action=USE')
        assert {row['id'] for row in visible} == set(candidates)
        assert all(row['actions'] == ['USE'] and not any(field in row for field in ['config', 'bindings', 'explicitBindings', 'bindingVersions']) for row in visible)
        checks.append('Key only sees published bundle members, USE action and redacted configuration')
        assignable, _, _ = key.call('/resources?action=ASSIGN')
        assert assignable == []
        checks.append('Key does not inherit creator or administrator ASSIGN')
        bundle, _, _ = admin.call('/resource-bundles/' + bundle['id'], 'PUT', {'name': bundle['name'],
                                    'resourceIds': candidates[1:], 'recordVersion': bundle['recordVersion']})
        visible, _, _ = key.call('/resources?action=USE')
        assert [row['id'] for row in visible] == candidates[1:]
        checks.append('Removing a bundle member takes effect on the next request')
        key_row, _, _ = admin.call('/api-keys/' + key_row['id'], 'PUT', {'enabled': False, 'recordVersion': key_row['recordVersion']})
        key.call('/resources?action=USE', expected=403)
        checks.append('Disabled Key immediately rejected')
        key_row, _, _ = admin.call('/api-keys/' + key_row['id'], 'PUT', {'enabled': True, 'recordVersion': key_row['recordVersion']})
        admin.call('/api-keys/' + key_row['id'] + '/revoke', 'POST')
        key.call('/resources?action=USE', expected=401)
        checks.append('Revoked Key immediately rejected')
    finally:
        if key_row:
            admin.call('/api-keys/' + key_row['id'], 'DELETE')
        if bundle:
            admin.call('/resource-bundles/' + bundle['id'], 'DELETE')
        admin.call('/auth/logout', 'POST', {})
    report['status'] = 'PASS'
    (OUTPUT / 'http-after.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
    print('RESOURCE_HTTP_PASSED measurements=' + str(len(results)) + ' keyChecks=' + str(len(checks)))
    for base in sorted({row['url'] for row in results}):
        times = [row['durationMs'] for row in results if row['url'] == base]
        print(base, 'firstMs=' + str(times[0]), 'warmMs=' + str(times[1:]))


if __name__ == '__main__':
    main()
