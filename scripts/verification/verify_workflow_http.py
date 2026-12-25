"""Loopback HTTP/SSE probe called only inside the verification script's disposable cluster."""
from contextlib import contextmanager
import json
import csv
from io import StringIO
from hashlib import sha256
import os
from pathlib import Path
import socket
import secrets
import subprocess
import sys
from time import monotonic, sleep

import httpx
from sqlalchemy import text


ROOT = Path(__file__).resolve().parents[2]


def free_port():
    with socket.socket() as sock:
        sock.bind(('127.0.0.1', 0))
        return sock.getsockname()[1]


@contextmanager
def process(command, root, name, environment):
    with (root / (name + '.log')).open('wb') as log:
        with subprocess.Popen(command, cwd=root, env=environment, stdout=log, stderr=log) as child:
            try:
                yield child
            finally:
                if child.poll() is None:
                    child.terminate()
                    try:
                        child.wait(timeout=10)
                    except subprocess.TimeoutExpired:
                        child.kill()


def ready(client, child, root, name):
    deadline = monotonic() + 45
    while monotonic() < deadline:
        if child.poll() is not None:
            break
        try:
            resp = client.get('/api/health')
            if resp.status_code == 200:
                return resp
            sleep(.2)
        except httpx.TransportError:
            sleep(.2)
    log = (root / (name + '.log')).read_text(encoding='utf-8', errors='replace')
    # Only report exception class and configuration key, never child configuration values.
    lines = [line.strip() for line in log.splitlines() if 'Could not resolve placeholder' in line or
             line.lstrip().startswith('Caused by:')]
    raise RuntimeError(name + ' startup failed: ' + ('; '.join(line.split(':', 2)[0] + ': ' +
                       line.split(':', 2)[1].strip() for line in lines[-4:]) or 'no startup diagnostic'))


def parse_frames(response):
    return [json.loads(line.partition(':')[2]) for line in response.text.splitlines()
            if line.startswith('data:') and line.partition(':')[2].strip()]


def human_fixture(client):
    reports = {}
    for case in ('parallel', 'timeout', 'cancel'):
        peers = ['alpha', 'beta'] if case == 'parallel' else ['alpha']
        timeout = {'timeoutSeconds': 2} if case == 'timeout' else {}
        definition = {'maxParallel': 2, 'nodes': [{'id': 'start', 'type': 'START'}, *[
            {'id': key, 'type': 'HUMAN', 'config': {'prompt': '合成审批', **timeout}} for key in peers],
            {'id': 'end', 'type': 'END', 'inputMap': {key: '${nodes.' + key + '.output}' for key in peers}}],
            'edges': [{'source': 'start', 'target': key} for key in peers] +
                     [{'source': key, 'target': 'end'} for key in peers]}
        resource = client.post('/api/resources', json={'type': 'WORKFLOW', 'name': '合成审批 ' + case,
                               'ownerOrgId': '', 'config': definition}).json()['id']
        assert client.post(f'/api/resources/{resource}/publish').status_code == 200
        session = client.post('/api/sessions', json={'agentId': resource}).json()['id']
        with client.stream('POST', f'/api/sessions/{session}/runs', json={
            'resourceId': resource, 'input': '{}', 'clientRequestId': case,
        }) as response:
            assert response.status_code == 200
            run = next(json.loads(line.partition(':')[2])['runId'] for line in response.iter_lines()
                       if line.startswith('data:'))
        route = f'/api/runs/{run}'
        deadline = monotonic() + 10
        while monotonic() < deadline:
            active = client.get(route).json()
            if active['status'] == 'WAITING_INPUT':
                break
            sleep(.05)
        assert active['status'] == 'WAITING_INPUT', (case, active['status'])
        pending = active['waitingInteractions']
        assert len(pending) == len(peers), (case, 'unexpected pending count', len(pending))
        last = active['sequence']
        if case == 'parallel':
            for identifier in pending:
                url = f'/api/interactions/{identifier}/responses'
                answer = {'clientRequestId': 'decision', 'response': {'approved': True}}
                assert client.post(url, json=answer).json()['status'] == 'ACCEPTED'
                assert client.post(url, json=answer).json()['status'] == 'ALREADY_ACCEPTED'
        elif case == 'cancel':
            assert client.post(route + '/cancel').status_code == 200
        frames = parse_frames(client.get(route + '/events', params={'after': last}))
        final = client.get(route).json()
        assert frames[-1]['type'] == {'parallel': 'run.completed', 'cancel': 'run.cancelled',
                                    'timeout': 'run.failed'}[case]
        if case == 'timeout':
            assert final['errorCode'] == 'INTERACTION_TIMEOUT'
        reports[case] = {'status': final['status'], 'result': final['result'], 'terminal': frames[-1]['type'],
                         'responses': sum(item['type'] == 'interaction.responded' for item in frames),
                         'nodes': {key: value['status'] for key, value in final['nodes'].items()}}
    return reports


def fixture(client):
    response = client.post('/api/auth/login', json={'userName': 'star', 'password': 'star' + 'agent'})
    assert response.status_code == 200, ('login', response.status_code)
    graph = {'maxParallel': 2, 'nodes': [
        {'id': 'start', 'type': 'START'}, {'id': 'gate', 'type': 'CONDITION',
         'config': {'expression': {'left': '${input.amount}', 'right': 5, 'operator': 'GTE'}}},
        {'id': 'left', 'type': 'PARALLEL', 'inputMap': {'value': '${input.amount}'}},
        {'id': 'right', 'type': 'PARALLEL', 'inputMap': {'label': 'large'}},
        {'id': 'join', 'type': 'JOIN', 'inputMap': {'value': '${nodes.left.output.value}', 'label': '${nodes.right.output.label}'}},
        {'id': 'yes', 'type': 'END', 'inputMap': {'input': '${nodes.join.output}'}},
        {'id': 'no', 'type': 'END', 'inputMap': {'label': 'small'}},
    ], 'edges': [{'source': source, 'target': target, **({'condition': condition} if condition else {})}
                 for source, target, condition in (
        ('start', 'gate', None), ('gate', 'left', 'true'), ('gate', 'right', 'true'), ('left', 'join', None),
        ('right', 'join', None), ('join', 'yes', None), ('gate', 'no', 'false'))]}
    created = client.post('/api/resources', json={'type': 'WORKFLOW', 'name': '隔离对照', 'ownerOrgId': '', 'config': graph})
    assert created.status_code == 200, ('create', created.status_code, created.json().get('code'))
    resource = created.json()['id']
    route = '/api/resources/' + resource
    invalid = {**graph, 'edges': [*graph['edges'], {'source': 'yes', 'target': 'gate'}]}
    edited = client.put(route, json={'recordVersion': created.json()['recordVersion'], 'config': invalid})
    assert edited.status_code == 200
    rejected = client.post(route + '/publish')
    assert rejected.status_code == 400
    repaired = client.put(route, json={'recordVersion': edited.json()['recordVersion'], 'config': graph})
    assert repaired.status_code == 200
    published = client.post(route + '/publish', json={'recordVersion': repaired.json()['recordVersion']})
    assert published.status_code == 200, ('publish', published.status_code, published.json().get('code'))
    assert client.get(route + '/versions').json()[0]['publishedVersion'] == 1
    session = client.post('/api/sessions', json={'agentId': resource}).json()['id']
    results = []
    for amount in (2, 7):
        run = client.post(f'/api/sessions/{session}/runs', json={'resourceId': resource,
            'input': json.dumps({'amount': amount}), 'clientRequestId': 'fixture-' + str(amount)})
        assert run.status_code == 200, ('run', run.status_code)
        frames = [json.loads(line.partition(':')[2]) for line in run.text.splitlines() if line.startswith('data:') and line.partition(':')[2].strip()]
        assert frames[-1]['type'] == 'run.completed', frames[-1]['payload'].get('code')
        details = client.get('/api/runs/' + frames[0]['runId']).json()
        results.append({'result': frames[-1]['payload']['result'], 'status': details['status'],
                        'frames': sorted((item['type'], item['payload'].get('nodeId', '')) for item in frames),
                        'nodes': {key: value['status'] for key, value in details['nodes'].items()}})
    return results


def key_fixture(client):
    route = '/api/api-keys'
    assert client.get(route + '/scopes').json() == []
    created = client.post(route, json={'name': '合成对照 Key', 'ownerOrgId': 'fixture-http-key-org',
                                      'apiScopes': ['LEGACY']})
    assert created.status_code == 200
    raw = created.json()
    identifier = raw['id']
    assert raw['secretPrefix'] == raw['secret'][:raw['secret'].index('.') + 7] + '…'
    assert created.headers['cache-control'] == 'no-store'
    path = route + '/' + identifier
    conflict = client.put(path, json={'recordVersion': 0, 'name': '旧版本'})
    changed = client.put(path, json={'recordVersion': raw['recordVersion'], 'expiresAt': '2000-01-01T00:00:00Z'})
    rotated = client.post(path + '/rotate')
    assert rotated.json()['secret'] != raw['secret'] and rotated.headers['cache-control'] == 'no-store'
    listed = client.get(route, params={'name': '合成对照 Key', 'pageSize': 1, 'status': 'EXPIRED'}).json()
    item = next(entry for entry in listed['items'] if entry['id'] == identifier)
    assert 'secret' not in item and 'secretDigest' not in item
    revoked = client.post(path + '/revoke')
    blocked = client.post(path + '/rotate')
    removed = client.delete(path)
    assert removed.json().get('deleted')
    return {'statusCodes': [conflict.status_code, changed.status_code, rotated.status_code,
                            revoked.status_code, blocked.status_code, removed.status_code],
            'state': [changed.json()['status'], rotated.json()['status'], revoked.json()['status']],
            'recordVersions': [raw['recordVersion'], changed.json()['recordVersion'], rotated.json()['recordVersion'],
                               revoked.json()['recordVersion']],
            'scopes': item['apiScopes'], 'bundles': item['bundleIds'],
            'conflict': conflict.json().get('code'), 'blocked': blocked.json().get('code')}


def key_runtime_fixture(client):
    config = {'nodes': [{'id': 'start', 'type': 'START'},
                        {'id': 'end', 'type': 'END', 'inputMap': {'amount': '${input.amount}'}}],
              'edges': [{'source': 'start', 'target': 'end'}]}
    resource = client.post('/api/resources', json={'type': 'WORKFLOW', 'name': '密钥合成执行',
                          'ownerOrgId': '', 'config': config}).json()['id']
    assert client.post(f'/api/resources/{resource}/publish').status_code == 200
    bundle = client.post('/api/resource-bundles', json={'name': '密钥执行对照包',
                         'resourceIds': [resource]}).json()['id']
    key = client.post('/api/api-keys', json={'name': '密钥执行对照',
                      'ownerOrgId': 'fixture-http-key-org', 'bundleIds': [bundle]}).json()
    headers = {'Authorization': 'Bearer ' + key['secret']}
    session = client.post('/api/sessions', json={'agentId': resource}, headers=headers)
    assert session.status_code == 200, session.json().get('code')
    route = f"/api/sessions/{session.json()['id']}/runs"
    body = {'resourceId': resource, 'input': '{"amount":7}', 'clientRequestId': 'key-flow'}
    submitted = client.post(route, json=body, headers=headers)
    assert submitted.status_code == 200
    frames = parse_frames(submitted)
    run_route = '/api/runs/' + frames[-1]['runId']
    run = client.get(run_route, headers=headers).json()
    deadline = monotonic() + 5
    while True:
        audit = client.get('/api/api-key-audits', params={'requestId': submitted.headers['x-request-id']}).json()
        if audit['items'] or monotonic() >= deadline:
            break
        sleep(.05)
    assert len(audit['items']) == 1
    assert audit['items'][0]['runs'][0]['id'] == run['id']
    assert client.post(f"/api/api-keys/{key['id']}/revoke").status_code == 200
    denied = client.get(run_route, headers=headers)
    return {'result': run['result'], 'state': run['status'], 'event': frames[-1]['type'],
            'revoked': (denied.status_code, denied.json().get('code'))}


def seed_audits(engine):
    with engine.begin() as db:
        db.execute(text("""INSERT INTO newplatform.ops_audit_event
            (id,actor_ref,resource_ref,module,action_code,occurred_at,details,body_field_mask,created_at,updated_at)
            SELECT id,actor,'=fixture','ROLE','FIXTURE_AUDIT_SUCCEEDED',CAST(stamp AS timestamptz),
                '{"resourceType":"ROLE","privateNote":"fixture-should-stay-hidden"}',2047,now(),now()
            FROM (VALUES ('audit-fixture-a','star','2026-01-01T00:00:00Z'),
                         ('audit-fixture-b','star','2026-01-01T00:00:00Z'),
                         ('audit-fixture-other','fixture-audit-employee','2026-01-01T00:00:00Z'),
                         ('audit-fixture-outside','star','2026-01-02T00:00:00Z')) input(id,actor,stamp)"""))
        db.execute(text("""INSERT INTO newplatform.ops_audit_event
            (id,actor_ref,module,action_code,occurred_at,details,body_field_mask,created_at,updated_at)
            VALUES ('audit-fixture-mcp','star','MCP','CAPABILITY_CALL_SUCCEEDED',
                TIMESTAMPTZ '2026-01-01 00:00:00+00','{}',2047,now(),now()),
                   ('audit-fixture-mcp-other','star','MCP','FIXTURE_UNRELATED',
                TIMESTAMPTZ '2026-01-01 00:00:00+00','{}',2047,now(),now())"""))


def audit_fixture(client):
    path = '/api/operations/audit-records'
    filters = {'action': 'FIXTURE_AUDIT_SUCCEEDED', 'module': 'ROLE', 'from': '2026-01-01',
               'to': '2026-01-02', 'status': 'SUCCEEDED', 'q': ' AUDIT-FIXTURE '}
    response = client.get(path, params={**filters, 'pageSize': 2})
    assert response.status_code == 200
    page = response.json()
    assert page['total'] == 3 and [row['id'] for row in page['items']] == ['audit-fixture-other', 'audit-fixture-b']
    assert client.get(path, params={**filters, 'userId': 'absent'}).json() == []
    invalid = client.get(path, params={'from': '2026-01-02', 'to': '2026-01-02'})
    assert invalid.status_code == 400
    detail = client.get(path + '/audit-fixture-b')
    assert detail.status_code == 200 and 'fixture-should-stay-hidden' not in detail.text
    assert client.get(path + '/absent').status_code == 404
    output = client.get(path + '.csv', params={**filters, 'includeDetails': 'true', 'pageSize': 1})
    assert output.status_code == 200 and output.content.startswith(b'\xef\xbb\xbf')
    assert output.headers['content-disposition'] == 'attachment; filename=platform-audits.csv'
    assert 'fixture-should-stay-hidden' not in output.text
    records = list(csv.DictReader(StringIO(output.content.decode('utf-8-sig'))))
    assert [row['id'] for row in records] == ['audit-fixture-other', 'audit-fixture-b', 'audit-fixture-a']
    assert all(row['resourceId'] == "'=fixture" for row in records)
    mcp = client.get('/api/operations/mcp-calls', params={'q': 'audit-fixture-mcp', 'pageSize': 10})
    assert mcp.status_code == 200 and [row['id'] for row in mcp.json()['items']] == ['audit-fixture-mcp']
    assert client.get('/api/operations/audit-integrity').json()['status'] == 'CONSISTENT'
    return page, detail.json(), records


def employee_audit_fixture(client, token):
    path = '/api/operations/audit-records'
    headers = {'Authorization': 'Bearer ' + token}
    filters = {'action': 'FIXTURE_AUDIT_SUCCEEDED', 'includeDetails': 'true'}
    response = client.get(path, params=filters, headers=headers)
    assert response.status_code == 200, (response.status_code, response.json().get('code'))
    assert [row['id'] for row in response.json()] == ['audit-fixture-other']
    denied = client.get(path + '/audit-fixture-b', headers=headers)
    assert denied.status_code == 404
    export = client.get(path + '.csv', params=filters, headers=headers)
    assert export.status_code == 200 and 'affectedAudiences' not in export.text
    assert 'audit-fixture-other' in export.text and 'audit-fixture-b' not in export.text
    return response.json(), denied.json()['code'], export.content


def seed_usage(engine, model, employee):
    with engine.begin() as db:
        db.execute(text("""INSERT INTO newplatform.meter_model_call
            (id,call_id,principal_id,model_resource_id,model_name,provider_model,capability,accounting_status,
             outcome,started_at,input_tokens,output_tokens,total_tokens,reserved_tokens,token_bound_verified,
             token_enforcement,created_at,updated_at)
            SELECT id,id,owner,:model,'用量合成模型','fixture','CHAT',state,outcome,CAST(stamp AS timestamptz),
              tokens,CASE WHEN tokens IS NOT NULL THEN 0 END,tokens,reserved,FALSE,'ESTIMATED',now(),now()
            FROM (VALUES ('usage-a','star','SETTLED','SUCCEEDED','2026-01-01T00:00:00Z',9007199254740993,0),
                         ('usage-b',:employee,'UNKNOWN','FAILED','2026-01-02T15:00:00Z',NULL,8),
                         ('usage-end','star','RESERVED',NULL,'2026-01-04T00:00:00Z',NULL,3))
                         fixture(id,owner,state,outcome,stamp,tokens,reserved)"""),
                   {'model': model, 'employee': employee})


def usage_fixture(client, employee, headers=None):
    filters = {'from': '2026-01-01', 'to': '2026-01-04', 'range': 'CUSTOM', 'q': ' usage- '}
    ledger = client.get('/api/operations/usage-records', params={**filters, 'pageSize': 2}, headers=headers)
    overview = client.get('/api/operations/overview', params=filters, headers=headers)
    assert ledger.status_code == overview.status_code == 200
    page, result = ledger.json(), overview.json()
    assert [item['id'] for item in page['items']] == (['usage-b'] if employee else ['usage-b', 'usage-a'])
    assert page['total'] == result['summary']['calls'] == (1 if employee else 2)
    assert page['items'][0]['totalTokens'] == -1
    assert result['summary']['knownTokens'] == (0 if employee else 9007199254740993)
    assert result['summary']['reservedTokens'] == 8 and result['summary']['unknownCalls'] == 1
    assert [item['calls'] for item in result['trend']] == ([0, 1, 0] if employee else [1, 1, 0])
    assert sum(item['calls'] for item in result['modelRanking']) == page['total']
    empty = client.get('/api/operations/overview', params={**filters, 'status': 'RESERVED'}, headers=headers).json()
    assert empty['summary']['calls'] == 0 and empty['summary']['successRate'] is None
    assert client.get('/api/operations/overview', params={'range': 'CUSTOM'}, headers=headers).status_code == 400
    return page, result, empty


def trace_fixture(client, employee, headers=None):
    path = '/api/operations/traces'
    paged = client.get(path, params={'pageSize': 2}, headers=headers)
    assert paged.status_code == 200
    page = paged.json()
    assert page['total'] >= (0 if employee else 1)
    if employee:
        assert page['total'] == 0 and page['items'] == []
    else:
        assert len(page['items']) >= 1
        first = page['items'][0]
        assert first['id'] == first['runId'] and first['orgIdsSource'] in ('CALL_SNAPSHOT', 'CURRENT_MEMBERSHIP')
        assert first['acceptedAt'] == first['createdAt']
    assert client.get(path, params={'action': 'ANY'}, headers=headers).json() == []
    assert client.get(path, params={'from': '2026-01-02', 'to': '2026-01-02'}, headers=headers).status_code == 400
    return {'hasItems': page['total'] > 0, 'items': [{k: item[k] for k in ('status', 'userId', 'orgIdsSource', 'orgIds')
                                                     if k in item} for item in page['items']]}


def retention_fixture(client, employee_headers):
    path = '/api/operations/retention'
    denied = [client.get(path, headers=employee_headers).status_code,
              client.put(path, json={'sessionDays': 0, 'fileDays': 0, 'knowledgeDays': 0, 'usageDays': 0, 'auditDays': 0}, headers=employee_headers).status_code,
              client.post(path + '/archive', headers=employee_headers).status_code,
              client.get(path + '/archives', headers=employee_headers).status_code]
    assert denied == [403, 403, 403, 403], denied
    initial = client.get(path)
    assert initial.status_code == 200
    bad = [client.put(path, json={'sessionDays': -1, 'fileDays': 0, 'knowledgeDays': 0, 'usageDays': 0, 'auditDays': 0}).status_code,
           client.put(path, json={'sessionDays': 36501, 'fileDays': 0, 'knowledgeDays': 0, 'usageDays': 0, 'auditDays': 0}).status_code]
    assert bad == [400, 400], bad
    zero = {'sessionDays': 0, 'fileDays': 0, 'knowledgeDays': 0, 'usageDays': 0, 'auditDays': 0}
    assert client.put(path, json=zero).status_code == 200
    empty_run = client.post(path + '/archive')
    assert empty_run.status_code == 200
    empty_body = empty_run.json()
    assert empty_body['status'] == 'DISABLED_OR_EMPTY' and empty_body['originalDataRetained'] is True
    active = {'sessionDays': 0, 'fileDays': 0, 'knowledgeDays': 0, 'usageDays': 0, 'auditDays': 30}
    saved = client.put(path, json=active)
    assert saved.status_code == 200 and saved.json() == active
    assert client.get(path).json() == active
    run = client.post(path + '/archive')
    assert run.status_code == 200
    run_body = run.json()
    assert run_body['status'] == 'COMPLETED' and run_body['originalDataRetained'] is True and run_body['failed'] == 0
    assert run_body['archived'] + run_body['existing'] >= 1
    archives = client.get(path + '/archives', params={'page': 1, 'pageSize': 2})
    assert archives.status_code == 200
    page = archives.json()
    assert page['total'] >= 1 and len(page['items']) >= 1
    first = page['items'][0]
    assert first['domain'] == 'audit' and first['status'] == 'ARCHIVED' and len(first['sha256']) == 64
    assert client.put(path, json=zero).status_code == 200
    att_denied = client.post('/api/knowledge-attachment-migrations', json={}, headers=employee_headers)
    assert att_denied.status_code == 403 and att_denied.json().get('code') == 'PERMISSION_DENIED'
    sched_denied = client.post('/internal/automation/attachment-migrations/global-docs',
                               headers={'X-Schedule-Trigger': 'trig-1', 'X-Schedule-Ticket': 'invalid'})
    assert sched_denied.status_code == 403 and sched_denied.json().get('code') == 'SCHEDULE_TICKET_INVALID'
    return {'denied': denied, 'bad': bad, 'emptyStatus': empty_body['status'],
            'runStatus': run_body['status'], 'retained': run_body['originalDataRetained'],
            'archiveDomain': first['domain'], 'archiveStatus': first['status'],
            'attachmentDenied': att_denied.status_code, 'scheduleDenied': sched_denied.status_code}


def resource_mgmt_fixture(client):
    res = client.post('/api/resources', json={
        'type': 'MODEL', 'name': '对照合成模型', 'ownerOrgId': '',
        'config': {'model': 'fixture', 'baseUrl': 'https://fixture.invalid', 'capabilities': ['CHAT']},
    })
    assert res.status_code == 200, res.text
    tid = res.json()['id']
    assert client.post(f'/api/resources/{tid}/publish').status_code == 200
    listed = client.get('/api/resources', params={'type': 'MODEL', 'q': '对照合成模型'})
    assert listed.status_code == 200 and any(r['id'] == tid for r in listed.json())
    facets = client.get('/api/resources/facets', params={'type': 'MODEL'})
    assert facets.status_code == 200 and set(facets.json().keys()) == {'categories', 'tags', 'providers', 'protocols'}
    fav_on = client.post(f'/api/resources/{tid}/favorite', json={'favorite': True})
    assert fav_on.status_code == 200 and fav_on.json() == {'resourceId': tid, 'favorite': True}
    fav_off = client.post(f'/api/resources/{tid}/favorite', json={'favorite': False})
    assert fav_off.status_code == 200 and fav_off.json() == {'resourceId': tid, 'favorite': False}
    disabled = client.post(f'/api/resources/{tid}/disable')
    assert disabled.status_code == 200 and disabled.json()['status'] == 'DISABLED'
    deleted = client.delete(f'/api/resources/{tid}')
    assert deleted.status_code == 200 and deleted.json() == {'deleted': True}
    after = client.get(f'/api/resources/{tid}')
    return {'facetsKeys': sorted(facets.json().keys()), 'favOn': fav_on.json()['favorite'],
            'favOff': fav_off.json()['favorite'], 'disabled': disabled.json()['status'],
            'deleted': deleted.json()['deleted'], 'afterStatus': after.status_code}


def navigation_fixture(client, employee_headers):
    admin_nav = client.get('/api/navigation')
    emp_nav = client.get('/api/navigation', headers=employee_headers)
    assert admin_nav.status_code == emp_nav.status_code == 200
    def keys(body):
        return sorted(item.get('key', item.get('id', '')) for item in body.get('menus', body.get('items', []))) if isinstance(body, dict) else sorted(body)
    return {'admin': keys(admin_nav.json()), 'employee': keys(emp_nav.json())}


def compare_workflow_http(engine, root, java):
    url = engine.url
    assert url.host == '127.0.0.1' and url.database == 'postgres'
    seed_audits(engine)
    employee_token = secrets.token_urlsafe(32)
    with engine.begin() as db:
        db.execute(text("""INSERT INTO newplatform.iam_org
            (id,name,org_type,directory_source,enabled,directory_present,synced_at,created_at,updated_at)
            VALUES ('fixture-http-key-org','合成密钥对照组织','DEPARTMENT','USERHUB',TRUE,TRUE,now(),now(),now())"""))
        db.execute(text("""INSERT INTO newplatform.iam_principal (id,principal_type,created_at,updated_at)
            VALUES ('fixture-audit-employee','USER',now(),now())"""))
        db.execute(text("""INSERT INTO newplatform.iam_user
            (id,display_name,enabled,profile_synced_at,created_at,updated_at)
            VALUES ('fixture-audit-employee','合成审计员工',TRUE,now(),now(),now())"""))
        db.execute(text("""INSERT INTO newplatform.iam_login_session
            (id,user_id,session_kind,expires_at,created_at,updated_at)
            VALUES (:digest,'fixture-audit-employee','BROWSER',now()+interval '1 hour',now(),now())"""),
                   {'digest': sha256(employee_token.encode()).hexdigest()})
    # Config points exclusively to the disposable cluster created by the parent verifier.
    config = root / 'java-workflow.yml'
    config.write_text(json.dumps({'spring': {'datasource': {
        'url': f'jdbc:postgresql://127.0.0.1:{url.port}/postgres?currentSchema=newplatform',
        'username': url.username, 'password': url.password}},
        'platform': {'runtime-directory': str(root / 'java-runtime'), 'identity-mode': 'simulated',
                     'files': {'backend': 'database'}}}), encoding='utf-8')
    env = {key: os.environ[key] for key in ('PATH', 'SystemRoot', 'WINDIR', 'TEMP', 'TMP', 'PYTHONPATH') if key in os.environ}
    port = free_port()
    args = [java, '-jar', str(ROOT / 'server/target/newplatform-server-1.0.0.jar'),
            '--spring.config.location=' + config.as_uri(), '--server.address=127.0.0.1', '--server.port=' + str(port)]
    with process(args, root, 'java-workflow', env) as child, httpx.Client(
            base_url=f'http://127.0.0.1:{port}', timeout=20, trust_env=False) as client:
        ready(client, child, root, 'java-workflow')
        original = fixture(client)
        original_audit = audit_fixture(client)
        original_employee = employee_audit_fixture(client, employee_token)
        model = client.post('/api/resources', json={'type': 'MODEL', 'name': '用量合成模型', 'ownerOrgId': '',
            'config': {'model': 'fixture', 'baseUrl': 'https://fixture.invalid', 'capabilities': ['CHAT']}}).json()['id']
        seed_usage(engine, model, 'fixture-audit-employee')
        employee_headers = {'Authorization': 'Bearer ' + employee_token}
        original_usage = usage_fixture(client, False), usage_fixture(client, True, employee_headers)
        original_traces = trace_fixture(client, False), trace_fixture(client, True, employee_headers)
        original_retention = retention_fixture(client, employee_headers)
        original_res_mgmt = resource_mgmt_fixture(client)
        original_nav = navigation_fixture(client, employee_headers)
        original_human = human_fixture(client)
        original_keys = key_fixture(client)
        original_key_run = key_runtime_fixture(client)

    port = free_port()
    env['FIXTURE_DB'] = url.render_as_string(hide_password=False)
    env['FIXTURE_PYTHON'] = str(ROOT / 'server-python')
    code = """import os,sys
sys.path.insert(0,os.environ['FIXTURE_PYTHON'])
import main,uvicorn
from sqlalchemy import create_engine
main.local_database=lambda: (create_engine(os.environ['FIXTURE_DB']),'newplatform','simulated')
uvicorn.run(main.create_app(),host='127.0.0.1',port=int(sys.argv[1]),log_level='error')
"""
    with process([sys.executable, '-c', code, str(port)], root, 'python-workflow', env) as child, httpx.Client(
            base_url=f'http://127.0.0.1:{port}', timeout=20, trust_env=False) as client:
        ready(client, child, root, 'python-workflow')
        migrated = fixture(client)
        migrated_audit = audit_fixture(client)
        migrated_employee = employee_audit_fixture(client, employee_token)
        migrated_usage = usage_fixture(client, False), usage_fixture(client, True, employee_headers)
        migrated_traces = trace_fixture(client, False), trace_fixture(client, True, employee_headers)
        migrated_retention = retention_fixture(client, employee_headers)
        migrated_res_mgmt = resource_mgmt_fixture(client)
        migrated_nav = navigation_fixture(client, employee_headers)
        migrated_human = human_fixture(client)
        migrated_keys = key_fixture(client)
        migrated_key_run = key_runtime_fixture(client)
    assert original == migrated, (original, migrated)
    for section, (expected, actual) in enumerate(zip(original_audit, migrated_audit)):
        assert expected == actual, f'audit response section {section} differs'
    assert original_employee == migrated_employee
    assert original_usage == migrated_usage, (original_usage, migrated_usage)
    assert original_traces == migrated_traces, (original_traces, migrated_traces)
    assert original_retention == migrated_retention, (original_retention, migrated_retention)
    assert original_res_mgmt == migrated_res_mgmt, (original_res_mgmt, migrated_res_mgmt)
    assert original_nav == migrated_nav, (original_nav, migrated_nav)
    print('PASS: isolated Java/Python resource management (list, facets, favorite, disable, delete)')
    print('PASS: isolated Java/Python navigation menus, admin and employee')
    print('PASS: isolated Java/Python retention policy and read-only archive, admin and employee')
    print('PASS: isolated Java/Python operations traces, admin and employee')
    print('PASS: isolated Java/Python operations usage ledger and overview, admin and employee')
    print('PASS: isolated Java/Python operations audit list, detail, permissions and CSV')
    assert original_human == migrated_human, (original_human, migrated_human)
    assert original_keys == migrated_keys, (original_keys, migrated_keys)
    assert original_key_run == migrated_key_run, (original_key_run, migrated_key_run)
    print('PASS: isolated Java/Python API key workflow HTTP/SSE and run audit')
    print('PASS: isolated Java/Python API key management lifecycle HTTP')
    print('PASS: isolated Java/Python actual HTTP/SSE workflow create, validation, publication, condition, parallel join, concurrent human waits, response, timeout and cancellation')




