"""对照现有 Java 与 Python 的本地开发登录，结束时注销验证会话。"""
from uuid import UUID

import httpx
from fastapi.testclient import TestClient

from main import create_app


def error_contract(response):
    body = response.json()
    assert UUID(body.pop('traceId')) == UUID(response.headers['X-Trace-Id'])
    if 'requestId' in body:
        assert UUID(body.pop('requestId')) == UUID(response.headers['X-Request-Id'])
    return response.status_code, body


def actor_contract(response):
    assert response.status_code == 200, (response.status_code, response.json().get('code'))
    body = response.json()
    body.pop('requestId')
    body['roles'].sort()
    body['capabilities'].sort()
    return body


def exercise(client):
    account = 'star'
    result = [error_contract(client.get('/api/auth/me'))]
    result.append(error_contract(client.post('/api/auth/login', json={'userName': account})))
    result.append(error_contract(client.post('/api/auth/login', json={'userName': account, 'password': 'invalid'})))
    login = client.post('/api/auth/login', json={'userName': account, 'password': account + 'agent'})
    try:
        result.append(actor_contract(login))
        cookie_header = login.headers['set-cookie'].lower()
        assert all(item in cookie_header for item in ('np_session=', 'httponly', 'samesite=lax', 'path=/', 'max-age=28800'))
        original_cookie = client.cookies.get('NP_SESSION')
        result.append(actor_contract(client.get('/api/auth/me')))
        menu = client.get('/api/navigation')
        assert menu.status_code == 200
        result.append(menu.json())
        roles = client.get('/api/roles')
        assert roles.status_code == 200
        result.append(roles.json())
        for filters in ({}, {'roleId': 'platform-admin', 'subjectType': 'USER', 'subjectId': account}):
            assignments = client.get('/api/role-assignments', params=filters)
            assert assignments.status_code == 200
            result.append(assignments.json())
    finally:
        logout = client.post('/api/auth/logout')
    assert logout.status_code == 200 and logout.json() == {'loggedOut': True}
    assert 'max-age=0' in logout.headers['set-cookie'].lower()
    result.append(error_contract(client.get('/api/auth/me', headers={'Authorization': 'Bearer ' + original_cookie})))
    return result


if __name__ == '__main__':
    with httpx.Client(base_url='http://127.0.0.1:18081', timeout=8) as java, TestClient(create_app()) as python:
        baseline, candidate = exercise(java), exercise(python)
        assert baseline == candidate, [index for index, (a, b) in enumerate(zip(baseline, candidate), 1) if a != b]
    print('LOCAL_SESSION_PARITY_PASS')
