#!/usr/bin/env python3
"""验收真实 IAM 模式的身份投影；只连接本机合成协议 fixture。"""
from pathlib import Path
import http.cookiejar
from concurrent.futures import ThreadPoolExecutor
import json
import sys
import time
import urllib.error
import urllib.request

ROOT = Path(__file__).resolve().parents[3]
OUT = ROOT / 'evidence/acceptance/iam'
APP = 'http://127.0.0.1:18081/api'
FIXTURE = 'http://127.0.0.1:19120'
CHECKS = []
OBSERVATIONS = {}


class Client:
    """每个浏览器身份维护独立 cookie，避免验收请求共享登录态。"""
    def __init__(self):
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))

    def call(self, method, url, body=None, expected=200, headers=None):
        request = urllib.request.Request(url, data=None if body is None else json.dumps(body).encode(), method=method,
                                         headers={'Content-Type': 'application/json', **(headers or {})})
        try:
            response = self.opener.open(request, timeout=8)
            status, raw = response.status, response.read().decode()
        except urllib.error.HTTPError as error:
            status, raw = error.code, error.read().decode()
        assert status == expected, method + ' ' + url + ': expected ' + str(expected) + ', got ' + str(status)
        return json.loads(raw) if raw else None


def check(name, passed, detail=''):
    assert passed, name
    CHECKS.append({'name': name, 'status': 'PASS', 'detail': detail})
    print('PASS ' + name, flush=True)


def control(body):
    return Client().call('POST', FIXTURE + '/control/state', body)


def eventually(label, predicate, timeout=14):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            if predicate():
                return
        except Exception:
            pass
        time.sleep(.4)
    raise AssertionError('timed out waiting for ' + label)


def main():
    OUT.mkdir(parents=True, exist_ok=True)
    control({'userId': 'iam-alice', 'displayName': '合成 IAM 用户', 'enabled': True, 'orgIds': ['org-a'],
             'roles': ['USER'], 'organizations': [{'id': 'org-a', 'name': '合成甲组织', 'parentId': 'org-root', 'type': 'DEPARTMENT'}],
             'statusDown': False, 'statusMismatch': {'userId': 'iam-alice', 'enabled': False},
             'statusDelaySeconds': {'iam-alice': 0}, 'resetStatusMetrics': True})
    anonymous = Client()
    health = anonymous.call('GET', APP + '/health')
    check('iam_mode_and_isolated_schema', health.get('identityMode') == 'iam' and health.get('schema') == 'newplatform')

    # IAM真实模式不能接受mock userId作为登录凭据。
    anonymous.call('POST', APP + '/auth/login', {'userId': 'iam-admin'}, expected=400)
    check('real_mode_rejects_userid_login', True)

    admin = Client()
    admin_login = admin.call('POST', APP + '/auth/login', {'accessToken': 'fixture-admin-bearer'})
    check('iam_bearer_login_projects_verified_identity', admin_login.get('userId') == 'iam-admin' and admin_login.get('orgIds') == ['org-root'])
    alice = Client()
    alice_login = alice.call('POST', APP + '/auth/login', {'accessToken': 'fixture-user-bearer'})
    check('iam_user_login_projects_verified_identity', alice_login.get('userId') == 'iam-alice' and alice_login.get('orgIds') == ['org-a'])

    control({'userId': 'iam-alice', 'orgIds': ['org-b'], 'organizations': [
        {'id': 'org-b', 'name': '合成乙组织', 'parentId': 'org-root', 'type': 'DEPARTMENT'}]})
    moved = {}
    eventually('IAM organization transfer', lambda: moved.update(alice.call('GET', APP + '/auth/me')) or moved.get('orgIds') == ['org-b'])
    check('organization_transfer_updates_existing_session', moved.get('userId') == 'iam-alice' and moved.get('orgIds') == ['org-b'])

    control({'statusMismatch': {'userId': 'iam-alice', 'enabled': True}})
    time.sleep(6)
    mismatch_status = _status_code(alice)
    check('mismatched_status_identity_is_rejected', mismatch_status == 503, 'http=' + str(mismatch_status))
    control({'statusMismatch': {'userId': 'iam-alice', 'enabled': False}})
    eventually('valid identity refresh', lambda: alice.call('GET', APP + '/auth/me').get('orgIds') == ['org-b'])

    control({'userId': 'iam-alice', 'enabled': False})
    eventually('IAM deactivation projection', lambda: _status(alice, 403), timeout=12)
    check('iam_deactivation_rejects_existing_session', True)
    control({'userId': 'iam-alice', 'enabled': True})
    eventually('IAM reactivation projection', lambda: alice.call('GET', APP + '/auth/me').get('userId') == 'iam-alice')

    browser_actor = alice.call('GET', APP + '/auth/me')
    app_token = alice.call('POST', APP + '/auth/tokens', {'name': '合成 IAM 投影验收'})['token']
    bearer_actor = Client().call('GET', APP + '/auth/me', headers={'Authorization': 'Bearer ' + app_token})
    check('application_token_uses_same_iam_projection', bearer_actor == browser_actor)

    control({'resetStatusMetrics': True, 'statusDelaySeconds': {'iam-alice': 8}})
    time.sleep(5.5)
    batch_started = time.monotonic()
    with ThreadPoolExecutor(max_workers=9) as workers:
        requests = [workers.submit(_timed_status, alice) for _ in range(8)]
        eventually('single slow IAM lookup', lambda: _fixture_metrics()['active'].get('iam-alice', 0) == 1, timeout=4)
        other_started = time.monotonic()
        other_status = _status_code(admin)
        other_seconds = time.monotonic() - other_started
        concurrent = [future.result(timeout=8) for future in requests]
    batch_seconds = time.monotonic() - batch_started
    metrics = _fixture_metrics()
    control({'statusDelaySeconds': {'iam-alice': 0}})
    OBSERVATIONS['sameUserSingleFlight'] = {
        'upstreamCalls': metrics['counts'].get('iam-alice'),
        'parallelRequests': len(concurrent),
        'responseStatuses': [item['status'] for item in concurrent],
        'responseLatencySeconds': [item['seconds'] for item in concurrent],
        'tailLatencySeconds': max((item['seconds'] for item in concurrent), default=0),
        'batchWallSeconds': round(batch_seconds, 3),
    }
    OBSERVATIONS['differentUserDuringSlowRefresh'] = {
        'httpStatus': other_status,
        'responseSeconds': round(other_seconds, 3),
    }
    check('same_user_parallel_timeouts_share_one_upstream_call',
          metrics['counts'].get('iam-alice') == 1 and len(concurrent) == 8 and all(item['status'] == 503 for item in concurrent)
          and batch_seconds <= 6.5,
          'upstream=' + str(metrics['counts'].get('iam-alice')) + ' requests=8 elapsed=' + str(round(batch_seconds, 2)))
    check('different_user_refresh_is_not_blocked', other_status == 200 and other_seconds < 3,
          'http=' + str(other_status) + ' elapsed=' + str(round(other_seconds, 2)))

    control({'statusDown': True})
    time.sleep(17)
    # 已登录主体在IAM状态超过十五秒未同步后必须拒绝使用旧身份。
    _status(alice, 503)
    check('iam_outage_rejects_stale_identity', True)
    control({'statusDown': False})
    eventually('IAM recovery', lambda: _status(alice, 200), timeout=14)
    check('iam_recovers_after_status_service_returns', True)


def _status(client, expected):
    return _status_code(client) == expected


def _status_code(client):
    request = urllib.request.Request(APP + '/auth/me')
    try:
        response = client.opener.open(request, timeout=8)
        return response.status
    except urllib.error.HTTPError as error:
        return error.code


def _timed_status(client):
    started = time.monotonic()
    return {'status': _status_code(client), 'seconds': round(time.monotonic() - started, 3)}


def _fixture_metrics():
    request = urllib.request.Request(FIXTURE + '/control/metrics')
    with urllib.request.urlopen(request, timeout=2) as response:
        return json.load(response)


if __name__ == '__main__':
    code = 0
    try:
        main()
    except Exception as error:
        code = 1
        CHECKS.append({'name': 'execution', 'status': 'FAIL', 'detail': str(error)})
        print('IAM_ACCEPTANCE_FAILED ' + str(error), flush=True)
    OUT.mkdir(parents=True, exist_ok=True)
    report = {'fixture': 'synthetic local HTTP protocol fixture; does not validate enterprise IAM integration',
              'application': APP, 'checks': CHECKS, 'observations': OBSERVATIONS,
              'status': 'PASS' if code == 0 else 'FAIL'}
    (OUT / 'report.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    if not code:
        print('IAM_ACCEPTANCE_PASSED checks=' + str(len(CHECKS)))
    sys.exit(code)
