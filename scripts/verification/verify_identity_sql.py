"""Verify identity migration using a private PostgreSQL cluster and synthetic rows."""

import argparse
from io import BytesIO
from zipfile import ZipFile
import json
import re
from html import unescape
from hashlib import sha256
from hashlib import md5
from datetime import datetime, timedelta, timezone
from pathlib import Path
import secrets
import socket
from subprocess import Popen, TimeoutExpired
import sys
from tempfile import TemporaryDirectory
from time import monotonic, sleep
from uuid import uuid4

from fastapi import FastAPI
from fastapi.testclient import TestClient
from sqlalchemy import URL, create_engine, text
from sqlalchemy.exc import OperationalError
from sqlalchemy.orm import Session

from verify_navigation_sql import pg, sql_block


ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'server-python'))
sys.path.insert(0, str(ROOT / 'server-python/tests'))
from repository.identity import IdentityRepository  # noqa: E402
from repository.investment_binding import CANDIDATES  # noqa: E402
from repository.external_tickets import claim_ticket  # noqa: E402
from service.local_session import SessionError  # noqa: E402
from controller.local_session import session_routes  # noqa: E402
from controller.maintenance_login import maintenance_routes  # noqa: E402
from controller.external_login import external_routes  # noqa: E402
from controller.request_ids import request_ids  # noqa: E402
from service.local_session import LocalSessionService  # noqa: E402
from service.directory import DirectoryService  # noqa: E402
from service.maintenance_login import MaintenanceLogin  # noqa: E402
from service.external_login import ExternalLogin  # noqa: E402
from repository.userhub_http import UserHubHttp  # noqa: E402
from repository.investment_auth import InvestmentAuth  # noqa: E402
from test_userhub_http import http_fixture  # noqa: E402


def bootstrap(engine):
    person = {'userId': 'fixture-employee', 'userName': 'employee', 'displayName': '合成人员', 'departmentIds': 'fixture-child-department'}
    stopped = {'userId': 'fixture-stopped-employee', 'userName': 'stopped', 'departmentIds': 'fixture-stopped-department'}
    orphan = {'userId': 'fixture-orphan-employee', 'userName': 'orphan', 'departmentIds': 'fixture-missing-department'}
    requested = []
    full_directory = iter([[], [{'id': 'fixture-orphan', 'name': '孤立部门', 'parentId': 'missing'}],
                           [{'id': 'fixture-parent-department', 'name': '更新后的上级'}]])
    full_people = iter([
        (101, [{'userId': f'full-{i}', 'userName': f'user{i}'} for i in range(100)]),
        (101, [{'userId': 'full-0', 'userName': 'duplicate'}]),
        (3, [{'userId': 'sync-ok', 'userName': 'sync-ok'}, {'displayName': '缺少标识'},
             {'userId': 'sync-orphan', 'departmentIds': 'fixture-missing-department'}]),
    ])

    def lookup(path, query, _headers):
        if path.endswith('/queryDepartment'):
            if not query:
                return 200, next(full_directory)
            identifier = query['id']
            requested.append(identifier)
            departments = {
                'fixture-child-department': {'id': identifier, 'name': '合成部门', 'parentId': 'fixture-parent-department'},
                'fixture-parent-department': {'id': identifier, 'name': '合成上级'},
                'fixture-stopped-department': {'id': identifier, 'name': '停用部门', 'state': '0'},
            }
            return 200, [departments[identifier]] if identifier in departments else []
        assert path.endswith('/selectPageQuery')
        if query['size'] == 100:
            total, rows = next(full_people)
        elif 'displayName' in query:
            assert query['departmentIds'] == 'fixture-child-department'
            rows = [orphan] if query['displayName'] == 'out-of-scope' else [person, person] if query['displayName'] == 'duplicate' else [person]
            total = len(rows)
        else:
            assert (query['page'], query['size']) == (1, 2)
            field = 'userId' if 'userId' in query else 'userName'
            rows = [item for item in (person, stopped, orphan) if item[field] == query[field]]
            total = len(rows)
        return 200, {'success': True, 'code': 200, 'total': total, 'data': rows}

    with http_fixture(lookup) as url:
        bootstrap_http(engine, DirectoryService(engine, UserHubHttp(url)))
    assert requested == ['fixture-child-department', 'fixture-parent-department', 'fixture-missing-department',
                         'fixture-stopped-department', 'fixture-missing-department']


def bootstrap_http(engine, directory):

    app = FastAPI()
    app.middleware('http')(request_ids)
    sessions = LocalSessionService(engine, 'simulated', directory)
    adapters = {'fixture-config': object()}
    async def fixture_model(config, message, history):
        yield '合成回答'

    app.include_router(session_routes(sessions, adapters, text_model=fixture_model))
    app.include_router(external_routes(ExternalLogin(sessions, adapters)))
    fixture_password = secrets.token_hex(32)
    app.include_router(maintenance_routes(MaintenanceLogin(sessions, {'star': ('star', sha256(fixture_password.encode()).hexdigest())})))
    body = {'userName': 'star', 'password': 'star' + 'agent'}
    with TestClient(app) as client:
        login = client.post('/api/auth/login', json=body)
        assert login.status_code == 200
        assert login.json()['platformAdmin'] and login.json()['userId'] == 'star'
        token = client.cookies['NP_SESSION']
        assert client.get('/api/auth/me').json()['platformAdmin']
        role_write(client, engine)
        directory_identity(app, client, engine)
        resource_release_http(client, engine)
        api_keys_http(client, engine)
        operations_audit_http(client, engine)
        tool_release_http(client, engine)
        packaged_resource_http(client, engine)
        package_files_http(client, engine)
        knowledge_resources_http(client, engine)
        knowledge_document_write_http(client, engine)
        full_people_sync(client, engine)
        organization_sync(client, engine)
        auth_configuration_http(client, engine)
        maintenance_identity(app, fixture_password)
        assert client.post('/api/auth/logout').json() == {'loggedOut': True}
        assert client.get('/api/auth/me', headers={'Authorization': 'Bearer ' + token}).status_code == 401
        with engine.begin() as connection:
            assert connection.execute(text('''
                SELECT user_id FROM newplatform.iam_login_session WHERE id=:id AND status_cd='DELETED'
            '''), {'id': sha256(token.encode()).hexdigest()}).scalar_one() == 'star'
            assert connection.exec_driver_sql('''
                SELECT count(*) FROM newplatform.auth_role_assignment WHERE subject_user_id='star' AND status_cd='VALID'
            ''').scalar_one() == 2
            connection.exec_driver_sql('''
                UPDATE newplatform.auth_role_assignment SET status_cd='DELETED'
                WHERE subject_user_id='star' AND role_id='platform-admin'
            ''')
        login = client.post('/api/auth/login', json=body)
        assert login.status_code == 200 and not login.json()['platformAdmin']
        assert client.get('/api/admin/auth/metadata').status_code == 403
        denied = client.get('/api/roles')
        assert denied.status_code == 403 and denied.json()['code'] == 'PERMISSION_DENIED'
        with TestClient(app, base_url='https://localhost') as emergency:
            denied = emergency.post('/api/auth/maintenance-login', json={'password': fixture_password})
            assert denied.status_code == 403 and denied.json()['code'] == 'PERMISSION_DENIED'
        assert client.post('/api/auth/logout').json() == {'loggedOut': True}
        with engine.connect() as connection:
            assert connection.exec_driver_sql('''
                SELECT count(*) FROM newplatform.auth_role_assignment
                WHERE subject_user_id='star' AND role_id='platform-admin' AND status_cd='DELETED'
            ''').scalar_one() == 1
    print('PASS: first login, logout and administrator revocation history')


def api_keys_http(admin, engine):
    endpoint = '/api/api-keys'
    model_body = {'type': 'MODEL', 'name': 'Key 合成模型', 'ownerOrgId': '',
                  'config': {'model': 'fixture', 'baseUrl': 'https://fixture.invalid', 'capabilities': ['CHAT']}}
    model = admin.post('/api/resources', json=model_body).json()['id']
    path = '/api/resources/' + model
    assert admin.post(path + '/publish').status_code == 200
    other = admin.post('/api/resources', json=model_body).json()['id']
    assert admin.post(f'/api/resources/{other}/publish').status_code == 200
    bundle = admin.post('/api/resource-bundles', json={'name': 'Key 合成包', 'resourceIds': [model]}).json()['id']
    body = {'name': '合成 Key', 'ownerOrgId': 'fixture-parent-department', 'bundleIds': [bundle],
            'apiScopes': ['LEGACY_SCOPE']}
    assert admin.get(endpoint + '/scopes').json() == []
    assert admin.post(endpoint, json={**body, 'bundleIds': ['missing-bundle']}).status_code == 404
    with TestClient(admin.app, cookies=admin.cookies, raise_server_exceptions=False) as failing:
        outcome = failing.post(endpoint, json={**body, 'apiScopes': ['X' * 81]})
        assert outcome.status_code == 500
    with engine.connect() as db:
        assert db.exec_driver_sql("SELECT count(*) FROM newplatform.iam_principal WHERE principal_type='API_KEY'").scalar_one() == 0
    created = admin.post(endpoint, json=body)
    assert created.status_code == 200, created.json().get('code')
    assert created.headers['cache-control'] == 'no-store'
    info = created.json()
    identifier = info['id']
    route = endpoint + '/' + identifier
    original = info['secret']
    assert info['secretPrefix'] == original[:original.index('.')+7] + '…'
    assert admin.put(route, json={'recordVersion': 0, 'description': 'stale'}).status_code == 409
    assert admin.put(route, json={'recordVersion': info['recordVersion'], 'description': 'updated'}).status_code == 200
    listing = admin.get(endpoint, params={'q': '合成 Key', 'page': 1, 'pageSize': 1}).json()
    assert listing['total'] == 1 and listing['items'][0]['id'] == identifier
    assert 'secret' not in listing['items'][0] and 'secretDigest' not in listing['items'][0]

    def call(token, url=path):
        return admin.get(url, headers={'Authorization': 'Bearer ' + token})

    allowed = call(original)
    assert allowed.status_code == 200, allowed.json().get('code')
    assert allowed.json()['actions'] == ['USE'] and 'config' not in allowed.json()
    assert call(original, '/api/resources/' + other).status_code == 403
    assert call(original, endpoint).status_code == 403
    headers = {'Authorization': 'Bearer ' + original}
    session = admin.post('/api/sessions', headers=headers, json={'agentId': model})
    assert session.status_code == 200, session.json().get('code')
    run_url = f"/api/sessions/{session.json()['id']}/runs"
    denied = admin.post(run_url, headers=headers, json={'clientRequestId': 'denied', 'resourceId': other})
    assert denied.status_code == 403
    submitted = admin.post(run_url, headers=headers, json={'clientRequestId': 'allowed', 'input': '合成问题'})
    assert submitted.status_code == 200 and 'event: run.completed' in submitted.text
    assert '合成回答' in submitted.text
    run_request = submitted.headers['x-request-id']
    ledger = admin.get('/api/operations/usage-records', params={'q': 'Key 合成模型', 'status': 'UNKNOWN'}).json()
    assert len(ledger) == 1 and ledger[0]['requestId'] == run_request and ledger[0]['totalTokens'] == -1
    usage_overview = admin.get('/api/operations/overview', params={'resourceId': model, 'range': 'DAY'}).json()
    assert usage_overview['summary']['unknownCalls'] == 1 and usage_overview['summary']['knownTokens'] == 0
    replay = admin.post(run_url, headers=headers, json={'clientRequestId': 'allowed', 'input': '合成问题'})
    assert 'event: run.completed' in replay.text
    assert admin.get(session.url.path + '/' + session.json()['id']).status_code == 403
    workflow = admin.post('/api/resources', json={'type': 'WORKFLOW', 'name': 'Key 合成工作流', 'ownerOrgId': '', 'config': {
        'nodes': [{'id': 'start', 'type': 'START'}, {'id': 'end', 'type': 'END', 'inputMap': {'result': 'ok'}}],
        'edges': [{'source': 'start', 'target': 'end'}],
    }}).json()['id']
    assert admin.post(f'/api/resources/{workflow}/publish').status_code == 200
    denied_flow = admin.post(run_url, headers=headers, json={'clientRequestId': 'flow', 'resourceId': workflow, 'input': '{}'})
    assert denied_flow.status_code == 403
    flow_bundle = admin.post('/api/resource-bundles', json={'name': 'Key 流程包', 'resourceIds': [workflow]}).json()['id']
    assert admin.put(route, json={'bundleIds': [bundle, flow_bundle]}).status_code == 200
    flow = admin.post(run_url, headers=headers, json={'clientRequestId': 'flow', 'resourceId': workflow, 'input': '{}'})
    assert 'event: run.completed' in flow.text and '"result": "ok"' in flow.text
    rotated = admin.post(route + '/rotate')
    assert rotated.status_code == 200 and rotated.headers['cache-control'] == 'no-store'
    replacement = rotated.json()['secret']
    assert replacement != original and call(original).json()['code'] == 'API_KEY_INVALID'
    assert call(replacement).status_code == 200
    assert admin.put(route, json={'expiresAt': '2000-01-01T00:00:00Z'}).json()['status'] == 'EXPIRED'
    assert call(replacement).json()['code'] == 'API_KEY_EXPIRED'
    assert admin.post(route + '/revoke').json()['status'] == 'REVOKED'
    assert call(replacement).json()['code'] == 'API_KEY_REVOKED'
    assert admin.post(route + '/rotate').status_code == 409
    with TestClient(admin.app) as employee:
        assert employee.post('/api/auth/login', json={'userName': 'employee', 'password': 'employee' + 'agent'}).status_code == 200
        assert employee.get(endpoint).status_code == 403
        assert employee.get('/api/api-key-audits').status_code == 403
    audit = admin.get('/api/api-key-audits', params={'keyId': identifier, 'page': 1, 'pageSize': 1})
    assert audit.status_code == 200, audit.json().get('code')
    payload = audit.json()
    assert payload['total'] > 1 and len(payload['items']) == 1
    assert payload['summary']['modelCalls'] == 1 and payload['summary']['unknownModelCalls'] == 1
    usage = admin.get('/api/api-key-audits', params={'requestId': run_request}).json()['items'][0]
    assert usage['modelUsage'][0]['totalTokens'] is None
    assert usage['modelUsage'][0]['runId'] == usage['runs'][0]['id']
    assert original not in audit.text and replacement not in audit.text
    assert admin.delete(route).json() == {'id': identifier, 'deleted': True}
    assert admin.get(endpoint, params={'q': '合成 Key'}).json() == []
    assert admin.get('/api/api-key-audits', params={'keyId': identifier}).json()['summary']['requests'] == payload['total']
    with engine.connect() as db:
        approved = db.execute(text("""SELECT secret_digest FROM newplatform.open_api_key WHERE id=:id"""),
                              {'id': identifier}).scalar_one()
        assert approved == sha256(replacement.encode()).hexdigest()
        assert db.exec_driver_sql("SELECT count(*) FROM newplatform.open_api_key").scalar_one() == 1
    print('PASS: API key lifecycle, masked listing, chat/workflow SSE, resource authorization, expiry, revocation and usage audit')


def operations_audit_http(admin, engine):
    from verify_workflow_http import audit_fixture, seed_audits

    seed_audits(engine)
    audit_fixture(admin)
    path = '/api/operations/audit-records'
    with TestClient(admin.app) as employee:
        logged_in = employee.post('/api/auth/login', json={'userName': 'employee', 'password': 'employee' + 'agent'})
        assert logged_in.status_code == 200
        principal = logged_in.json()['userId']
        synthetic = 'npk_' + str(uuid4()) + '.' + secrets.token_urlsafe(32)
        operation = {'schemaVersion': 1, 'outcome': 'SUCCEEDED', 'actorName': synthetic,
                     'affectedAudiences': [{'source': 'DIRECT', 'subject': {'id': 'hidden-audience'}}],
                     'changes': [{'field': 'password', 'after': 'fixture-password-value'}]}
        with engine.begin() as db:
            db.execute(text("""UPDATE newplatform.ops_audit_event SET actor_ref=:principal,details=:details
                               WHERE id='audit-fixture-other'"""),
                       {'principal': principal, 'details': json.dumps({'operation': operation})})
        assert [row['id'] for row in employee.get(path, params={'action': 'FIXTURE_AUDIT_SUCCEEDED'}).json()] == ['audit-fixture-other']
        assert employee.get(path + '/audit-fixture-b').status_code == 404
        assert employee.get('/api/operations/audit-integrity').status_code == 403
        assert employee.get(path, params={'orgId': 'absent'}).status_code == 403
        for client in (employee, admin):
            record = client.get(path + '/audit-fixture-other')
            assert record.status_code == 200
            assert synthetic not in record.text and 'fixture-password-value' not in record.text
            assert ('affectedAudiences' in record.json()['operation']) == (client is admin)
            export = client.get(path + '.csv', params={'userId': principal, 'includeDetails': 'true'})
            assert export.status_code == 200 and 'audit-fixture-other' in export.text
            assert synthetic not in export.text and 'fixture-password-value' not in export.text
            assert ('affectedAudiences' in export.text) == (client is admin)
    print('PASS: operations audit dates, ordering, principal scope, details, CSV redaction and integrity')


def resource_release_http(client, engine):
    seed = {'type': 'MODEL', 'name': '合成模型', 'ownerOrgId': '',
            'config': {'baseUrl': 'https://model.fixture.invalid', 'model': 'synthetic', 'capabilities': ['CHAT']}}
    def create(body):
        response = client.post('/api/resources', json=body)
        assert response.status_code == 200, response.text
        return response.json()

    def publish(resource):
        return client.post(f"/api/resources/{resource['id']}/publish", json={'recordVersion': resource['recordVersion']})

    dependency = create(seed)
    first_dependency = publish(dependency)
    assert first_dependency.status_code == 200, first_dependency.text
    entry = create({**seed, 'name': '合成入口', 'explicitBindings': [dependency['id']]})
    first = publish(entry)
    assert first.status_code == 200, first.text
    first = first.json()
    assert first['publishedVersion'] == 1 and first['bindingVersions'] == {dependency['id']: 1}
    assert first['hasUnpublishedChanges'] is False
    assert publish(entry).status_code == 409
    entry_url = f"/api/resources/{entry['id']}"
    updated = client.put(entry_url, json={'name': '已编辑草稿', 'recordVersion': first['recordVersion']})
    assert updated.status_code == 200, updated.text
    assert updated.json()['hasUnpublishedChanges'] is True
    second_dependency = publish(first_dependency.json())
    assert second_dependency.status_code == 200 and second_dependency.json()['publishedVersion'] == 2
    history = client.get(entry_url + '/versions').json()
    assert [item['name'] for item in history] == ['合成入口']
    assert history[0]['bindingVersions'] == {dependency['id']: 1}
    second = publish(updated.json())
    assert second.status_code == 200 and second.json()['bindingVersions'] == {dependency['id']: 2}
    page = client.get(entry_url + '/versions', params={'page': 1, 'pageSize': 1}).json()
    assert page['total'] == 2 and page['items'][0]['name'] == '已编辑草稿'
    with engine.connect() as db:
        assert db.execute(text("""SELECT target_revision_id FROM newplatform.asset_dependency
            WHERE revision_id=:id AND status_cd='VALID'"""),
            {'id': entry['id'] + ':1'}).scalar_one() == dependency['id'] + ':1'
        assert db.execute(text("""SELECT count(*) FROM newplatform.ops_audit_event
            WHERE resource_ref=:id AND action_code='RESOURCE_PUBLISHED'"""),
            {'id': entry['id']}).scalar_one() == 2
    rollback_resource = create({**seed, 'name': '审计回滚模型'})
    with engine.begin() as db:
        db.exec_driver_sql("""ALTER TABLE newplatform.ops_audit_event ADD CONSTRAINT fixture_publish_audit_failure
            CHECK (action_code<>'RESOURCE_PUBLISHED') NOT VALID""")
    try:
        failed = publish(rollback_resource)
        assert failed.status_code == 503 and failed.json()['code'] == 'OPERATION_AUDIT_WRITE_FAILED'
        identifier = rollback_resource['id']
        assert client.get(f'/api/resources/{identifier}/versions').json() == []
        with engine.connect() as db:
            row = db.execute(text("""SELECT lifecycle_status,published_revision_id,row_version
                FROM newplatform.asset_resource WHERE id=:id"""), {'id': identifier}).one()
            assert tuple(row) == ('DRAFT', None, rollback_resource['recordVersion'])
    finally:
        with engine.begin() as db:
            db.exec_driver_sql('ALTER TABLE newplatform.ops_audit_event DROP CONSTRAINT fixture_publish_audit_failure')

    with TestClient(client.app) as employee:
        logged = employee.post('/api/auth/login', json={'userName': 'employee', 'password': 'employee' + 'agent'})
        assert logged.status_code == 200 and not logged.json()['platformAdmin']
        resource_bundle_http(client, employee, entry_url, entry['id'], engine)
        assert employee.post('/api/resources', json=seed).status_code == 403
        assert employee.get(entry_url + '/versions').status_code == 403
        assert employee.post(entry_url + '/publish').status_code == 403
        with engine.begin() as db:
            db.exec_driver_sql("""INSERT INTO newplatform.auth_resource_bundle
                (id,name,description,created_by,created_at,updated_at)
                VALUES ('fixture-model-shared','合成协作包','','star',now(),now())""")
            db.execute(text("""INSERT INTO newplatform.auth_bundle_item
                (bundle_id,resource_id,ordinal,snapshot_member,created_at,updated_at)
                VALUES ('fixture-model-shared',:resource,0,TRUE,now(),now())"""), {'resource': rollback_resource['id']})
            db.exec_driver_sql("""INSERT INTO newplatform.auth_bundle_grant
                (id,bundle_id,subject_type,subject_user_id,org_scope,granted_by,created_at,updated_at)
                VALUES ('fixture-model-collaboration','fixture-model-shared','USER','fixture-employee','SELF','star',now(),now())""")
            db.exec_driver_sql("""INSERT INTO newplatform.auth_bundle_grant_action
                (grant_id,action_code,ordinal,snapshot_member,created_at,updated_at)
                VALUES ('fixture-model-collaboration','PUBLISH',0,TRUE,now(),now()),
                       ('fixture-model-collaboration','USE',1,TRUE,now(),now())""")
        target = f"/api/resources/{rollback_resource['id']}"
        shared_draft = client.put(target, json={'explicitBindings': [dependency['id']]}).json()
        denied = employee.post(target + '/publish', json={'recordVersion': shared_draft['recordVersion']})
        assert denied.status_code == 403 and 'AUTHORIZATION_ASSIGN' in denied.json()['message']
        assert client.get(target + '/versions').json() == []
        allowed = publish(shared_draft)
        assert allowed.status_code == 200, allowed.text
    print('PASS: model draft, edit, publication, frozen dependencies, version conflict, shared transfer, audit rollback and paged history')


def tool_release_http(client, engine):
    config = {'kind': 'HTTP', 'url': 'https://tool.fixture.invalid/items', 'method': 'GET', 'readOnly': True,
              'timeoutSeconds': 5, 'parameterMapping': {'query': {'in': 'query', 'name': 'q'}},
              'inputSchema': {'type': 'object', 'properties': {'query': {'$ref': '#/$defs/query'}},
                              '$defs': {'query': {'type': 'string', 'default': 'sample'}}},
              'outputSchema': {'type': 'object', 'properties': {'total': {'type': 'integer'}}}}
    model_response = client.post('/api/resources', json={
        'type': 'MODEL', 'name': '工具依赖合成模型', 'ownerOrgId': '',
        'config': {'baseUrl': 'https://model.fixture.invalid', 'model': 'fixture', 'capabilities': ['CHAT']},
    })
    assert model_response.status_code == 200, model_response.text
    model = model_response.json()
    assert client.post(f"/api/resources/{model['id']}/publish").status_code == 200
    body = {'type': 'TOOL', 'name': '普通只读工具', 'ownerOrgId': '', 'config': config,
            'explicitBindings': [model['id']]}
    denied = client.post('/api/resources', json={**body, 'config': {**config,
        'inputSchema': {'type': 'object', '$ref': 'https://schema.fixture.invalid/schema'}}})
    assert denied.status_code == 422 and '文档内引用' in denied.json()['message']
    denied = client.post('/api/resources', json={**body, 'config': {**config,
        'inputSchema': {'type': 'object', 'properties': {'q': {'type': 'integer', 'default': 'wrong'}}}}})
    assert denied.status_code == 422 and '默认值' in denied.json()['message']
    draft = client.post('/api/resources', json=body)
    assert draft.status_code == 200, draft.text
    draft = draft.json()
    assert draft['toolKind'] == 'HTTP' and draft['config'] == config
    route = '/api/resources/' + draft['id']
    released = client.post(route + '/publish', json={'recordVersion': draft['recordVersion']})
    assert released.status_code == 200, released.text
    released = released.json()
    assert released['bindingVersions'] == {model['id']: 1}
    assert released['publishedVersion'] == 1 and not released['hasUnpublishedChanges']
    changed = client.put(route, json={'recordVersion': released['recordVersion'],
                                     'config': {**config, 'outputSchema': {'type': 'invalid-type'}}})
    assert changed.status_code == 200, changed.text
    assert client.post(route + '/publish').status_code == 422
    history = client.get(route + '/versions').json()
    assert len(history) == 1 and history[0]['config'] == config
    assert client.get(route).json()['config']['outputSchema']['type'] == 'invalid-type'
    saved = client.put(route, json={'config': {**config, 'readOnly': False}})
    assert saved.status_code == 200
    denied = client.post(route + '/publish')
    assert denied.status_code == 400 and '只读' in denied.json()['message']
    with engine.connect() as db:
        frozen = db.execute(text("""SELECT t.http_method,t.read_only,a.target_revision_id
          FROM newplatform.tool_definition t JOIN newplatform.asset_dependency a ON a.revision_id=t.revision_id
          WHERE t.revision_id=:id AND a.status_cd='VALID'"""), {'id': draft['id'] + ':1'}).one()
        assert tuple(frozen) == ('GET', True, model['id'] + ':1')
        assert db.execute(text("""SELECT module FROM newplatform.ops_audit_event
          WHERE resource_ref=:id AND action_code='RESOURCE_PUBLISHED'"""),
          {'id': draft['id']}).scalar_one() == 'TOOL'
    valid_again = client.put(route, json={'config': config}).json()
    with engine.begin() as db:
        db.exec_driver_sql("""ALTER TABLE newplatform.ops_audit_event ADD CONSTRAINT fixture_tool_audit_failure
          CHECK (module<>'TOOL' OR action_code<>'RESOURCE_PUBLISHED') NOT VALID""")
    try:
        failed = client.post(route + '/publish', json={'recordVersion': valid_again['recordVersion']})
        assert failed.status_code == 503 and failed.json()['code'] == 'OPERATION_AUDIT_WRITE_FAILED'
        assert client.get(route + '/versions').json() == history
    finally:
        with engine.begin() as db:
            db.exec_driver_sql('ALTER TABLE newplatform.ops_audit_event DROP CONSTRAINT fixture_tool_audit_failure')
    print('PASS: ordinary HTTP tool drafts, schema checks, immutable config, dependency pin and audit')


def packaged_resource_http(client, engine):
    package_seeds = {
        'SCRIPT': """INSERT INTO newplatform.script_package
            (id,resource_id,relative_path,sha256,interpreter,arguments_schema,created_at,updated_at)
            VALUES (:id,:resource,'fixtures/sample.py',repeat('0',64),'python','{}',now(),now())""",
        'SKILL': """INSERT INTO newplatform.skill_package
            (id,resource_id,skill_name,description,relative_root,created_at,updated_at)
            VALUES (:id,:resource,'fixture-skill','','fixtures/sample-skill',now(),now())""",
    }
    for kind, key in (('SCRIPT', 'scriptVersionId'), ('SKILL', 'skillVersionId')):
        body = {'type': kind, 'name': '合成' + kind, 'ownerOrgId': '', 'config': {}}
        draft = client.post('/api/resources', json=body)
        assert draft.status_code == 200, draft.text
        identifier = draft.json()['id']
        route = '/api/resources/' + identifier
        assert client.post(route + '/publish').json()['message'] == '请先上传固定版本：' + key
        other = client.post('/api/resources', json=body).json()['id']
        package_id = 'fixture-' + kind.lower()
        own_package = package_id + '-own'
        with engine.begin() as db:
            db.execute(text(package_seeds[kind]), [{'id': package_id, 'resource': other},
                                                   {'id': own_package, 'resource': identifier}])
        assert client.put(route, json={'config': {key: package_id}}).status_code == 200
        denied = client.post(route + '/publish')
        assert denied.status_code == 400 and denied.json()['message'] == '版本不属于当前资源'
        assert client.get(route + '/versions').json() == []
        assert client.put(route, json={'config': {key: own_package}}).status_code == 200
        released = client.post(route + '/publish')
        assert released.status_code == 200, released.text
        assert client.get(route + '/versions').json()[0]['config'][key] == own_package
    print('PASS: script and skill resource metadata, owned fixed package and immutable publication')


def package_files_http(client, engine):
    def create(kind):
        result = client.post('/api/resources', json={'type': kind, 'name': '文件测试 ' + kind, 'ownerOrgId': ''})
        assert result.status_code == 200, result.text
        return result.json()['id']

    def upload(path, name, content, metadata):
        return client.post(path, files={'file': (name, content), 'metadata': (None, json.dumps(metadata), 'application/json')})

    def archive(text, *, extra=None):
        with BytesIO() as stream:
            with ZipFile(stream, 'w') as package:
                package.writestr('fixture/SKILL.md', '---\nname: fixture-skill\ndescription: 合成包\n---\n示例说明\n')
                package.writestr('fixture/readme.txt', text)
                package.writestr('fixture/binary.bin', b'\x00\xff')
                if extra:
                    package.writestr(extra, 'fixture')
            return stream.getvalue()

    script_id = create('SCRIPT')
    script_api = f'/api/scripts/{script_id}/versions'
    source = b'# Documentation-only fixture\n'
    schema = {'type': 'object', 'properties': {'label': {'type': 'string'}}}
    assert upload(script_api, 'fixture.txt', source, {'interpreter': 'invalid', 'argumentsSchema': schema}).status_code == 422
    assert upload(script_api, 'fixture.txt', b'', {'argumentsSchema': schema}).status_code == 422
    uploaded = upload(script_api, 'fixture.txt', source, {'argumentsSchema': schema, 'argumentOrder': ['label']})
    assert uploaded.status_code == 200, uploaded.text
    version = uploaded.json()['version']
    assert version['sha256'] == sha256(source).hexdigest() and version['interpreter'] == 'python3'
    assert client.post(f'/api/resources/{script_id}/publish').status_code == 200
    history = client.get(f'/api/resources/{script_id}/versions').json()
    assert history[0]['config']['scriptVersionId'] == version['id']
    with engine.connect() as db:
        data = db.execute(text("""SELECT content FROM newplatform.platform_binary_content
            WHERE category='script' AND content_key=:path"""), {'path': version['path']}).scalar_one()
        assert bytes(data) == source
        assert db.execute(text("""SELECT argument_name FROM newplatform.script_argument
            WHERE package_id=:id"""), {'id': version['id']}).scalar_one() == 'label'

    skill_id = create('SKILL')
    skill_api = f'/api/skills/{skill_id}'
    original = archive('文本资料')
    bad = upload('/api/skills/import', 'bad.zip', archive('坏包', extra='../outside.txt'), {'resourceId': skill_id})
    assert bad.status_code == 422 and bad.json()['code'] == 'VALIDATION_FAILED'
    imported = upload('/api/skills/import', 'fixture.zip', original, {'resourceId': skill_id})
    assert imported.status_code == 200, imported.text
    skill = imported.json()['version']
    assert skill['skillId'] == f"fixture-skill_platform_{skill['id']}"
    listed = client.get(skill_api + '/files').json()
    assert listed['skillPath'] == 'SKILL.md' and len(listed['files']) == 3
    assert client.get(skill_api + '/file', params={'path': 'readme.txt'}).json()['content'] == '文本资料'
    assert client.get(skill_api + '/file', params={'path': 'binary.bin'}).json()['previewable'] is False
    download = client.get(skill_api + '/package')
    assert download.content == original and download.headers['content-type'] == 'application/zip'
    assert download.headers['content-disposition'] == 'attachment; filename=skill.zip'
    assert client.post(f'/api/resources/{skill_id}/publish').status_code == 200
    replacement = upload('/api/skills/import', 'new.zip', archive('新内容'), {'resourceId': skill_id})
    assert replacement.status_code == 200, replacement.text
    assert client.get(skill_api + '/file', params={'path': 'readme.txt'}).json()['content'] == '新内容'
    assert client.get(skill_api + '/package', params={'versionId': skill['id']}).content == original
    assert client.get(f'/api/resources/{skill_id}/versions').json()[0]['config']['skillVersionId'] == skill['id']
    other = create('SKILL')
    assert client.get(f'/api/skills/{other}/package', params={'versionId': skill['id']}).status_code == 403

    with TestClient(client.app) as employee:
        logged = employee.post('/api/auth/login', json={'userName': 'employee', 'password': 'employee' + 'agent'})
        assert logged.status_code == 200
        assert employee.get(skill_api + '/package').status_code == 403
        bundle = client.post('/api/resource-bundles', json={'name': 'Skill 使用权限', 'resourceIds': [skill_id]}).json()
        grant = client.post('/api/resource-bundle-grants', json={
            'bundleId': bundle['id'], 'subjectType': 'USER', 'subjectId': 'fixture-employee', 'actions': ['USE'],
        })
        assert grant.status_code == 200, grant.text
        assert employee.get(f'/api/resources/{skill_id}').json()['actions'] == ['USE']
        assert employee.get(skill_api + '/files').status_code == 403
        assert employee.get(skill_api + '/file', params={'path': 'readme.txt'}).status_code == 403
        assert employee.get(skill_api + '/package').status_code == 403
        assert client.delete('/api/resource-bundle-grants/' + grant.json()['id']).status_code == 200

    with engine.begin() as db:
        db.execute(text("""UPDATE newplatform.skill_package_file SET sha256=repeat('0',64)
            WHERE package_id=:id AND relative_path='readme.txt'"""), {'id': skill['id']})
        db.exec_driver_sql("""ALTER TABLE newplatform.ops_audit_event ADD CONSTRAINT fixture_package_audit_failure
          CHECK (action_code<>'SKILL_PACKAGE_IMPORTED') NOT VALID""")
    try:
        tampered = client.get(skill_api + '/file', params={'path': 'readme.txt', 'versionId': skill['id']})
        assert tampered.status_code == 409 and tampered.json()['code'] == 'SKILL_INTEGRITY_FAILED'
        failed = upload('/api/skills/import', 'failed.zip', archive('应回滚'), {'resourceId': skill_id})
        assert failed.status_code == 503 and failed.json()['code'] == 'OPERATION_AUDIT_WRITE_FAILED'
        assert client.get(skill_api + '/files').json()['versionId'] == replacement.json()['version']['id']
        with engine.connect() as db:
            assert db.execute(text("""SELECT count(*) FROM newplatform.skill_package
                WHERE resource_id=:id"""), {'id': skill_id}).scalar_one() == 2
            assert db.exec_driver_sql("""SELECT count(*) FROM newplatform.platform_binary_content
                WHERE category='skill'""").scalar_one() == 8
    finally:
        with engine.begin() as db:
            db.exec_driver_sql('ALTER TABLE newplatform.ops_audit_event DROP CONSTRAINT fixture_package_audit_failure')
    print('PASS: script multipart, skill import, SHA-256, previews, download, fixed bindings, permissions and rollback')


def knowledge_resources_http(admin, engine):
    model = admin.post('/api/resources', json={'type': 'MODEL', 'name': '合成向量模型', 'ownerOrgId': '',
                  'config': {'baseUrl': 'https://embedding.fixture.invalid', 'model': 'fixture',
                             'capabilities': ['EMBEDDING']}}).json()
    assert admin.post(f"/api/resources/{model['id']}/publish").status_code == 200
    config = {'embeddingModelId': model['id'], 'chunkSize': 200, 'chunkOverlap': 20, 'vectorMode': 'DEFAULT',
              'vectorType': 'QDRANT', 'chunkStrategy': 'PARENT_CHILD', 'parentChunkSize': 400}
    draft = {'type': 'KNOWLEDGE', 'name': '合成知识库', 'ownerOrgId': '', 'config': config}
    assert admin.post('/api/resources', json={**draft, 'config': {**config, 'chunkOverlap': 200}}).status_code == 400
    created = admin.post('/api/resources', json=draft)
    assert created.status_code == 200, created.text
    space = created.json()['id']
    route = '/api/resources/' + space
    published = admin.post(route + '/publish')
    assert published.status_code == 200, published.text
    assert published.json()['bindingVersions'] == {model['id']: 1}
    assert published.json()['explicitBindings'] == []
    updated = admin.put(route, json={'config': {**config, 'chunkSize': 250}})
    assert updated.status_code == 200 and updated.json()['hasUnpublishedChanges']
    assert admin.get(route + '/versions').json()[0]['config']['chunkSize'] == 200

    payload = '已绑定的合成文档'.encode()
    with engine.begin() as db:
        for file_id in ('fixture-knowledge-source', 'fixture-private-source'):
            db.execute(text("""
                INSERT INTO newplatform.file_object
                  (id,owner_principal_id,name,size_bytes,mime_type,sha256,category,storage_backend,
                   object_key,created_at,updated_at)
                VALUES (:id,'fixture-employee','fixture.txt',:size,'text/plain',:sha,'UPLOAD','database',CAST(:id AS varchar),now(),now())
            """), {'id': file_id, 'size': len(payload), 'sha': sha256(payload).hexdigest()})
            db.execute(text("""INSERT INTO newplatform.platform_binary_content
                (category,content_key,content,size_bytes,sha256) VALUES ('file',:id,:body,:size,:sha)"""),
                {'id': file_id, 'body': payload, 'size': len(payload), 'sha': sha256(payload).hexdigest()})
        db.execute(text("""INSERT INTO newplatform.kb_document
            (id,knowledge_resource_id,owner_principal_id,name,source_version,document_status,created_at,updated_at)
            VALUES ('fixture-knowledge-doc',:space,'star','合成文档',1,'QUEUED',now(),now())"""), {'space': space})
        db.execute(text("""INSERT INTO newplatform.kb_document_version
            (id,document_id,knowledge_resource_id,file_id,name,source_version,source_status,created_at,updated_at)
            VALUES ('fixture-knowledge-doc:1','fixture-knowledge-doc',:space,'fixture-knowledge-source',
                    '合成文档',1,'QUEUED',now(),now())"""), {'space': space})
    documents = f'/api/knowledge-spaces/{space}/documents'
    result = admin.get(documents, params={'page': 1, 'keyword': '合成', 'status': 'QUEUED'})
    assert result.status_code == 200, result.text
    assert result.json()['total'] == 1 and result.json()['items'][0]['sourceVersion'] == 1
    version = admin.get(documents + '/fixture-knowledge-doc/versions').json()[0]
    assert version['fileId'] == 'fixture-knowledge-source'
    assert admin.get(version['downloadUrl']).content == payload
    assert admin.get('/api/files/fixture-private-source/download').status_code == 403
    with TestClient(admin.app) as employee:
        login = employee.post('/api/auth/login', json={'userName': 'employee', 'password': 'employee' + 'agent'})
        assert login.status_code == 200 and not login.json()['platformAdmin']
        assert employee.get(documents).status_code == 403
        assert employee.get('/api/files/fixture-private-source/download').content == payload
        uploaded = employee.post('/api/files', params={'relativePath': '资料/说明.txt'},
                                 files={'file': ('说明.txt', payload, 'text/plain')})
        assert uploaded.status_code == 200, uploaded.text
        assert uploaded.json()['relativePath'] == '资料/说明.txt'
        assert employee.get(uploaded.json()['downloadUrl']).content == payload
        assert employee.get(uploaded.json()['previewUrl']).text == payload.decode()
        assert admin.get(uploaded.json()['downloadUrl']).status_code == 403
        assert employee.post('/api/files', params={'relativePath': '../说明.txt'},
                             files={'file': ('说明.txt', payload)}).status_code == 400
        assert employee.post('/api/files', files={'file': ('invalid.txt', b'\xff')}).status_code == 422
        personal = employee.post('/api/resources', json={**draft, 'config': {}})
        assert personal.status_code == 200, personal.text
        other = personal.json()['id']
        assert employee.get(f'/api/knowledge-spaces/{other}/documents/fixture-knowledge-doc/versions').status_code == 404
    with engine.begin() as db:
        db.exec_driver_sql("""ALTER TABLE newplatform.file_personal_entry ADD CONSTRAINT fixture_file_rollback
            CHECK (display_name<>'故障.txt') NOT VALID""")
    try:
        with TestClient(admin.app, cookies=admin.cookies, raise_server_exceptions=False) as failing:
            result = failing.post('/api/files', params={'relativePath': '回滚目录/故障.txt'},
                                  files={'file': ('故障.txt', payload)})
            assert result.status_code == 500
        with engine.connect() as db:
            assert db.exec_driver_sql("SELECT count(*) FROM newplatform.file_object WHERE name='故障.txt'").scalar_one() == 0
            assert db.exec_driver_sql("SELECT count(*) FROM newplatform.file_folder WHERE name='回滚目录'").scalar_one() == 0
            assert db.exec_driver_sql("""SELECT count(*) FROM newplatform.platform_binary_content c
                WHERE c.category='file' AND NOT EXISTS (
                  SELECT 1 FROM newplatform.file_object f WHERE f.object_key=c.content_key)
            """).scalar_one() == 0
    finally:
        with engine.begin() as db:
            db.exec_driver_sql('ALTER TABLE newplatform.file_personal_entry DROP CONSTRAINT fixture_file_rollback')
    print('PASS: ordinary knowledge draft/publish, pinned model, document and version reads, authorized database download and upload rollback')


def knowledge_document_write_http(admin, engine):
    from service.local_knowledge_index import process_local_job, search_local_index

    def space(name):
        response = admin.post('/api/resources', json={'type': 'KNOWLEDGE', 'name': name, 'ownerOrgId': '',
            'config': {'chunkStrategy': 'GENERAL', 'chunkSize': 128, 'chunkOverlap': 16}})
        assert response.status_code == 200, response.text
        identifier = response.json()['id']
        assert admin.post(f'/api/resources/{identifier}/publish').status_code == 200
        return identifier

    def upload(name, content, client=admin):
        result = client.post('/api/files', files={'file': (name, content.encode(), 'text/plain')})
        assert result.status_code == 200, result.text
        return result.json()

    identifier = space('离线验证知识库')
    other = space('隔离验证知识库')
    route = f'/api/knowledge-spaces/{identifier}/documents'
    other_route = f'/api/knowledge-spaces/{other}/documents'
    first_source = upload('one.txt', 'orchard apricot first version')
    second_source = upload('two.txt', 'orchard pear second version')
    created = admin.post(route, json={'fileId': first_source['id']})
    assert created.status_code == 200, created.text
    created = created.json()
    document = created['id']
    version_route = f'{route}/{document}/versions'
    assert created['status'] == 'QUEUED' and created['sourceVersion'] == 1
    assert admin.get(created['downloadUrl']).content == b'orchard apricot first version'
    assert admin.post(version_route, json={'fileId': second_source['id']}).status_code == 409
    assert admin.post(f'{other_route}/{document}/versions', json={'fileId': second_source['id']}).status_code == 400
    assert process_local_job(engine, created['jobId']) == 'SUCCEEDED'
    assert process_local_job(engine, created['jobId']) == 'SUCCEEDED'
    actor = admin.get('/api/auth/me').json()
    hits = search_local_index(engine, actor, identifier, 'apricot')
    assert len(hits) == 1 and hits[0]['document_version'] == 1 and hits[0]['file_id'] == first_source['id']

    with TestClient(admin.app) as employee:
        assert employee.post('/api/auth/login', json={
            'userName': 'employee', 'password': 'employee' + 'agent',
        }).status_code == 200
        private = upload('private.txt', 'unshared fixture', employee)
        assert admin.post(route, json={'fileId': private['id']}).status_code == 403
        assert employee.post(version_route, json={'fileId': private['id']}).status_code == 403
        assert employee.delete(f'{route}/{document}').status_code == 403

    with engine.begin() as db:
        db.exec_driver_sql("""ALTER TABLE newplatform.kb_job ADD CONSTRAINT fixture_index_failure
            CHECK (operation<>'INDEX') NOT VALID""")
    try:
        with TestClient(admin.app, cookies=admin.cookies, raise_server_exceptions=False) as failing:
            rejected = failing.post(version_route, json={'fileId': second_source['id']})
            assert rejected.status_code == 500
        assert [item['sourceVersion'] for item in admin.get(version_route).json()] == [1]
        assert search_local_index(engine, actor, identifier, 'apricot')
    finally:
        with engine.begin() as db:
            db.exec_driver_sql('ALTER TABLE newplatform.kb_job DROP CONSTRAINT fixture_index_failure')

    replaced = admin.post(version_route, json={'fileId': second_source['id']})
    assert replaced.status_code == 200, replaced.text
    assert replaced.json()['sourceVersion'] == 2
    assert not search_local_index(engine, actor, identifier, 'apricot')
    assert process_local_job(engine, replaced.json()['jobId']) == 'SUCCEEDED'
    assert search_local_index(engine, actor, identifier, 'pear')[0]['document_version'] == 2
    versions = admin.get(version_route).json()
    assert [item['fileId'] for item in versions] == [first_source['id'], second_source['id']]
    assert admin.delete(f'{other_route}/{document}').status_code == 404
    assert admin.delete(f'{route}/{document}').json() == {'deleted': True}
    assert not search_local_index(engine, actor, identifier, 'pear')
    assert admin.get(route).json() == []
    assert admin.get(version_route).status_code == 404
    assert admin.get(second_source['downloadUrl']).content == b'orchard pear second version'
    with engine.connect() as db:
        cleanup = db.execute(text("""SELECT id FROM newplatform.kb_job
            WHERE document_id=:id AND operation='DELETE_INDEX'"""), {'id': document}).scalar_one()
        event_count = db.execute(text("""SELECT count(*) FROM newplatform.ops_audit_event
            WHERE resource_ref=:id AND action_code IN
              ('KNOWLEDGE_DOCUMENT_ADDED','KNOWLEDGE_DOCUMENT_VERSION_ADDED','KNOWLEDGE_DOCUMENT_DELETED')"""),
            {'id': document}).scalar_one()
        assert event_count == 3
    assert process_local_job(engine, cleanup) == 'SUCCEEDED'
    print('PASS: document upload/bind/replace/history/delete, private source, job rollback and offline lexical index')


def resource_bundle_http(admin, employee, resource_url, resource_id, engine):
    bundles = '/api/resource-bundles'
    grants = '/api/resource-bundle-grants'
    initial = employee.get('/api/navigation').json()
    menu = next(item['id'] for item in initial['catalog'] if item['id'] not in initial['menuIds'])

    def visible():
        return menu in employee.get('/api/navigation').json()['menuIds']

    assert not visible() and employee.get(resource_url).status_code == 403
    body = {'name': '合成分发包', 'resourceIds': [resource_id], 'menuIds': [menu]}
    created = admin.post(bundles, json=body)
    assert created.status_code == 200, created.text
    bundle = created.json()
    route = bundles + '/' + bundle['id']
    assert employee.post(bundles, json=body).status_code == 403
    updated = admin.put(route, json={'name': '合成分发包改名', 'resourceIds': [resource_id], 'recordVersion': 1})
    assert updated.status_code == 200 and updated.json()['menuIds'] == [menu]
    assert admin.put(route, json={**body, 'recordVersion': 1}).status_code == 409
    listing = admin.get(bundles, params={'q': '合成分发包', 'page': 1, 'pageSize': 1}).json()
    assert listing['total'] == 1 and listing['items'][0]['id'] == bundle['id']
    grant = {'bundleId': bundle['id'], 'subjectType': 'USER', 'subjectId': 'fixture-employee',
             'actions': ['USE'], 'orgScope': 'SUBTREE'}
    personal = admin.post(grants, json=grant)
    assert personal.status_code == 200, personal.text
    personal = personal.json()
    assert personal['orgScope'] == 'SELF' and visible()
    detail = employee.get(resource_url)
    assert detail.status_code == 200 and detail.json()['actions'] == ['USE'] and 'config' not in detail.json()
    assert employee.get(resource_url + '/versions').status_code == 403
    batch = {'bundleId': bundle['id'], 'subjectType': 'ORG', 'orgScope': 'SUBTREE', 'actions': ['USE']}
    failed = admin.post(grants + '/batch', json={**batch, 'subjectIds': ['fixture-parent-department', 'missing-fixture']})
    assert failed.status_code == 404
    assert len(admin.get(grants, params={'bundleId': bundle['id']}).json()) == 1
    with engine.begin() as db:
        db.exec_driver_sql("""ALTER TABLE newplatform.ops_audit_event ADD CONSTRAINT fixture_bundle_audit_failure
          CHECK (action_code<>'RESOURCE_BUNDLE_GRANTED') NOT VALID""")
    try:
        fault = admin.post(grants + '/batch', json={**batch, 'subjectIds': ['fixture-parent-department']})
        assert fault.status_code == 503 and fault.json()['code'] == 'OPERATION_AUDIT_WRITE_FAILED'
        assert len(admin.get(grants, params={'bundleId': bundle['id']}).json()) == 1
    finally:
        with engine.begin() as db:
            db.exec_driver_sql('ALTER TABLE newplatform.ops_audit_event DROP CONSTRAINT fixture_bundle_audit_failure')
    added = admin.post(grants + '/batch', json={**batch, 'subjectIds': ['fixture-parent-department', 'fixture-child-department']})
    assert added.status_code == 200, added.text
    org_grants = added.json()['items']
    assert len(org_grants) == 2
    assert admin.delete(grants + '/' + personal['id']).json() == {'revoked': True}
    assert admin.delete(grants + '/' + org_grants[1]['id']).json() == {'revoked': True}
    assert visible() and employee.get(resource_url).status_code == 200
    assert admin.delete(grants + '/' + org_grants[0]['id']).json() == {'revoked': True}
    assert not visible() and employee.get(resource_url).status_code == 403
    recreated = admin.post(grants, json=grant)
    assert recreated.status_code == 200 and visible()
    assert admin.delete(route).json() == {'deleted': True}
    assert not visible() and employee.get(resource_url).status_code == 403
    with engine.connect() as db:
        assert db.execute(text("""SELECT count(*) FROM newplatform.auth_bundle_grant
            WHERE bundle_id=:id AND status_cd='VALID'"""), {'id': bundle['id']}).scalar_one() == 0
        assert db.execute(text("""SELECT count(*) FROM newplatform.ops_audit_event
            WHERE resource_ref=:id AND action_code LIKE 'RESOURCE_BUNDLE_%'"""), {'id': bundle['id']}).scalar_one() == 10
    print('PASS: bundle CRUD, personal and inherited organization USE, menus, batch rollback, revocation and audit')


def auth_configuration_http(client, engine):
    prefix = '/api/admin/auth'
    with engine.begin() as db:
        db.exec_driver_sql("INSERT INTO newplatform.auth_business_system (id,name,created_at,updated_at) VALUES ('fixture-config','合成业务',now(),now()),('fixture-unavailable','未接入合成业务',now(),now())")
    connector_route = prefix + '/connectors/fixture-config'
    config = {'name': '合成管理业务', 'enabled': False, 'verifyUrl': 'https://fixture.invalid'}
    assert client.put(connector_route, json={**config, 'credentialRef': 'fixture'}).status_code == 400
    assert client.put(prefix + '/connectors/fixture-unavailable', json={**config, 'enabled': True}).status_code == 503
    assert client.put(connector_route, json={**config, 'verifyUrl': 'http://fixture.invalid'}).status_code == 400
    rejected = client.put(connector_route, json={**config, 'organizationBindingMode': 'EXISTING_ORG',
                                                 'rootOrgId': 'missing-fixture'})
    assert rejected.status_code == 409
    created_connector = client.put(connector_route, json=config)
    assert created_connector.status_code == 200, created_connector.text
    root = created_connector.json()['rootOrgId']
    assert root.startswith('ext-org:') and created_connector.json()['version'] == 1
    changed_connector = client.put(connector_route, json={**config, 'name': '合成更新', 'enabled': True, 'version': 1})
    assert changed_connector.json()['rootOrgId'] == root and changed_connector.json()['version'] == 2
    assert client.put(connector_route, json={**config, 'version': 1}).status_code == 409
    with engine.connect() as db:
        assert db.execute(text('SELECT directory_source FROM newplatform.iam_org WHERE id=:id'),
                          {'id': root}).scalar_one() == 'AUTH_CONNECTOR'
    assert client.get(prefix + '/metadata').json()['protocol'] == 'TICKET_VERIFY'
    roots = client.get(prefix + '/root-organizations')
    assert roots.status_code == 200 and roots.json()['pageSize'] == 13
    for kind in ('connectors', 'entries', 'login-events', 'config-events'):
        listing = client.get(f'{prefix}/{kind}')
        assert listing.status_code == 200 and listing.json()['pageSize'] == 20
    assert client.get(prefix + '/login-events', params={'outcome': 'unknown'}).status_code == 400
    assert client.get(prefix + '/connectors', params={'pageSize': 101}).status_code == 400
    route = prefix + '/entries/fixture-entry'
    body = {'connectorId': 'fixture-config', 'enabled': True, 'credentialLocation': 'QUERY',
            'credentialName': 'ticket', 'defaultTarget': '/workbench', 'targetAllowlist': ['/workbench']}
    assert client.put(route, json={**body, 'credentialName': 'NP_SESSION'}).status_code == 400
    created = client.put(route, json=body)
    assert created.status_code == 200, created.text
    assert created.json()['version'] == 1
    assert client.get('/auth/ticket/fixture-entry').status_code != 403
    updated = client.put(route, json={**body, 'enabled': False, 'version': 1})
    assert updated.status_code == 200 and updated.json()['version'] == 2
    assert client.get('/auth/ticket/fixture-entry').status_code == 403
    assert client.put(route, json={**body, 'version': 1}).status_code == 409
    entries = client.get(prefix + '/entries', params={'connectorId': 'fixture-config'}).json()['items']
    assert len(entries) == 1 and entries[0]['enabled'] is False
    events = client.get(prefix + '/config-events').json()['items']
    changes = [row for row in events if row['entityId'] == 'fixture-entry']
    assert len(changes) == 2
    assert len([row for row in events if row['entityId'] == 'fixture-config']) == 2
    assert next(row for row in changes if row['after']['version'] == 1)['before'] == {}
    assert next(row for row in changes if row['after']['version'] == 2)['before']['enabled'] is True
    with engine.begin() as db:
        db.exec_driver_sql("""
            ALTER TABLE newplatform.auth_config_event ADD CONSTRAINT fixture_audit_failure
            CHECK (entity_id NOT IN ('fixture-rollback','fixture-entry')) NOT VALID
        """)
    try:
        with TestClient(client.app, raise_server_exceptions=False, cookies=client.cookies) as failing:
            rejected = failing.put(prefix + '/entries/fixture-rollback', json=body)
            assert rejected.status_code == 500
            rejected = failing.put(route, json={**body, 'version': 2})
            assert rejected.status_code == 500
        with engine.connect() as db:
            assert db.exec_driver_sql("""
                SELECT count(*) FROM newplatform.auth_entry WHERE id='fixture-rollback'
            """).scalar_one() == 0
            assert db.exec_driver_sql("""
                SELECT row_version FROM newplatform.auth_entry WHERE id='fixture-entry' AND NOT enabled
            """).scalar_one() == 2
    finally:
        with engine.begin() as db:
            db.exec_driver_sql('ALTER TABLE newplatform.auth_config_event DROP CONSTRAINT fixture_audit_failure')
    print('PASS: auth configuration reads, connector and entry writes, invalid fields, version conflict, audit and fault rollback')


def maintenance_identity(app, password):
    url = '/api/auth/maintenance-login'
    with TestClient(app, base_url='http://localhost') as client:
        denied = client.post(url, json={'password': password})
        assert denied.status_code == 403 and denied.json()['code'] == 'HTTPS_REQUIRED'
    with TestClient(app, base_url='https://localhost') as client:
        invalid = client.post(url, json={'password': '0' * 64})
        assert invalid.status_code == 401 and invalid.json()['code'] == 'INVALID_CREDENTIALS'
        accepted = client.post(url, json={'password': password})
        assert accepted.status_code == 200 and accepted.json()['platformAdmin']
        cookie = accepted.headers['set-cookie'].lower()
        assert accepted.headers['cache-control'] == 'no-store' and all(item in cookie for item in ('secure', 'httponly', 'max-age=3600', 'samesite=lax'))
        assert client.get('/api/auth/me').status_code == 200
        assert client.post('/api/auth/logout').status_code == 200
    print('PASS: maintenance HTTPS, invalid password, one-hour cookie and logout')


def organization_sync(client, engine):
    route = '/api/identity/organizations/sync'
    with engine.begin() as db:
        db.exec_driver_sql('''INSERT INTO newplatform.iam_org
            (id,name,org_type,directory_source,enabled,directory_present,synced_at,created_at,updated_at)
            VALUES ('fixture-external-org','外部系统组织','DEPARTMENT','AUTH_CONNECTOR',TRUE,TRUE,now(),now(),now())''')
    for _ in range(2):
        failed = client.post(route)
        assert failed.status_code == 502, failed.json()
        with engine.connect() as db:
            assert db.exec_driver_sql("SELECT directory_present FROM newplatform.iam_org WHERE id='fixture-child-department'").scalar_one()
    synced = client.post(route)
    assert synced.status_code == 200 and synced.json()['count'] == 1, synced.json()
    with engine.connect() as db:
        assert not db.exec_driver_sql("SELECT directory_present FROM newplatform.iam_org WHERE id='fixture-child-department'").scalar_one()
        assert db.exec_driver_sql("SELECT directory_present FROM newplatform.iam_org WHERE id='fixture-external-org'").scalar_one()
        events = db.exec_driver_sql("SELECT CAST(details AS json)->'operation'->>'outcome' FROM newplatform.ops_audit_event WHERE action_code='ORGANIZATION_SYNC' ORDER BY chain_sequence").scalars().all()
        assert events == ['DENIED', 'FAILED', 'FAILED', 'SUCCEEDED']
    print('PASS: organization full sync, denied caller, empty and broken snapshots, absent marking and audit')


def full_people_sync(client, engine):
    route = '/api/identity/users/sync'
    invalid = client.post(route)
    assert invalid.status_code == 502 and invalid.json()['code'] == 'USERHUB_INVALID_RESPONSE', invalid.json()
    with engine.connect() as db:
        assert db.execute(text("SELECT count(*) FROM newplatform.iam_user WHERE id LIKE :pattern"), {'pattern': 'full-%'}).scalar_one() == 100
        assert db.exec_driver_sql("SELECT user_name FROM newplatform.iam_user WHERE id='full-0'").scalar_one() == 'user0'
    completed = client.post(route)
    assert completed.status_code == 200, completed.json()
    assert {key: completed.json()[key] for key in ('total','count','pages','skippedCount','skippedUnavailableDepartmentUserCount')} == {
        'total': 3, 'count': 1, 'pages': 1, 'skippedCount': 2, 'skippedUnavailableDepartmentUserCount': 1,
    }
    with engine.connect() as db:
        assert db.exec_driver_sql("SELECT enabled FROM newplatform.iam_user WHERE id='full-0'").scalar_one()
        assert not db.exec_driver_sql("SELECT EXISTS(SELECT 1 FROM newplatform.iam_user WHERE id='sync-orphan')").scalar_one()
        outcomes = db.exec_driver_sql("SELECT CAST(details AS json)->'operation'->>'outcome' FROM newplatform.ops_audit_event WHERE action_code='USER_DIRECTORY_FULL_SYNC' ORDER BY chain_sequence").scalars().all()
        assert outcomes == ['DENIED', 'FAILED', 'SUCCEEDED']
    print('PASS: user full sync, page commit boundary, duplicate, safe skips and audit')


def directory_identity(app, admin, engine):
    role = admin.post('/api/roles', json={'code': 'directory_role', 'name': '目录角色', 'enabled': True,
                                         'bundles': [], 'capabilities': ['RESOURCE_CREATE']}).json()
    with TestClient(app) as employee:
        bad = employee.post('/api/auth/login', json={'userName': 'employee', 'password': 'invalid'})
        assert bad.status_code == 401 and bad.json()['code'] == 'INVALID_CREDENTIALS', bad.json()
        missing = employee.post('/api/auth/login', json={'userName': 'missing', 'password': 'invalid'})
        assert missing.status_code == 404 and missing.json()['code'] == 'USERHUB_USER_UNAVAILABLE'
        logged_in = employee.post('/api/auth/login', json={'userName': 'employee', 'password': 'employee' + 'agent'})
        assert logged_in.status_code == 200, logged_in.json()
        assert employee.post('/api/identity/organizations/sync').status_code == 403
        assert employee.post('/api/identity/users/sync').status_code == 403
        assert logged_in.json()['orgIds'] == ['fixture-child-department'] and not logged_in.json()['platformAdmin']
        for query in ('duplicate', 'out-of-scope'):
            rejected = employee.get('/api/identity/users', params={'source': 'userhub', 'q': query})
            assert rejected.status_code == 502, rejected.json()
        remote = employee.get('/api/identity/users', params={'source': 'userhub', 'q': '合成', 'pageSize': 1})
        assert remote.status_code == 200 and remote.json()['total'] == 1, remote.json()
        assert remote.json()['items'][0]['id'] == 'fixture-employee'
        refreshed = employee.post('/api/identity/users/fixture-employee/refresh')
        assert refreshed.status_code == 200 and refreshed.json()['profileSource'] == 'USERHUB', refreshed.json()
        assert employee.post('/api/identity/users/missing/refresh').status_code == 404
        directory = employee.get('/api/identity/organizations', params={'pageSize': 1})
        assert directory.status_code == 200, directory.json()
        page = directory.json()
        assert (page['total'], page['totalPages']) == (1, 1)
        assert [item['id'] for item in page['items'][0]['path']] == ['fixture-parent-department', 'fixture-child-department']
        denied_lookup = employee.get('/api/identity/organizations/lookup', params={'ids': 'fixture-parent-department'})
        assert denied_lookup.status_code == 403 and denied_lookup.json()['code'] == 'PERMISSION_DENIED'
        found = admin.get('/api/identity/organizations/lookup', params={'ids': 'fixture-child-department,fixture-parent-department'})
        assert found.status_code == 200 and {row['id'] for row in found.json()} == {'fixture-child-department','fixture-parent-department'}
        assert admin.get('/api/identity/organizations', params={'pageSize': 0}).status_code == 400
        people = employee.get('/api/identity/users/lookup', params={'ids': 'fixture-employee,missing,star,fixture-employee'})
        assert people.status_code == 200, people.json()
        assert [row['id'] for row in people.json()] == ['fixture-employee', 'star']
        assert people.json()[0]['orgIds'] == ['fixture-child-department'] and people.json()[1]['platformAdmin']
        scoped_people = employee.get('/api/identity/users', params={'page': 1, 'pageSize': 1, 'enabled': True})
        assert scoped_people.status_code == 200 and scoped_people.json()['total'] == 1, scoped_people.json()
        assert [row['id'] for row in scoped_people.json()['items']] == ['fixture-employee']
        assert employee.get('/api/identity/users', params={'orgId': 'fixture-parent-department'}).status_code == 403
        assert admin.get('/api/identity/users', params={'q': 'fixture-employee'}).json()[0]['id'] == 'fixture-employee'
        denied = employee.post('/api/role-assignments', json={'roleId': role['id'], 'subjectType': 'USER', 'subjectId': 'fixture-employee'})
        assert denied.status_code == 403
        assigned = admin.post('/api/role-assignments', json={'roleId': role['id'], 'subjectType': 'USER', 'subjectId': 'fixture-employee'})
        assert assigned.status_code == 200, assigned.json()
        filtered_people = admin.get('/api/identity/users', params={'role': 'directory_role', 'pageSize': 1})
        assert filtered_people.status_code == 200 and filtered_people.json()['total'] == 1
        assert filtered_people.json()['items'][0]['id'] == 'fixture-employee'
        assert 'RESOURCE_CREATE' in employee.get('/api/auth/me').json()['capabilities']
        assert admin.delete('/api/role-assignments/' + assigned.json()['id']).status_code == 200
        assert 'RESOURCE_CREATE' not in employee.get('/api/auth/me').json()['capabilities']
        assert employee.post('/api/auth/logout').status_code == 200
        orphan = employee.post('/api/auth/login', json={'userName': 'orphan', 'password': 'orphan' + 'agent'})
        assert orphan.status_code == 502 and orphan.json()['code'] == 'USERHUB_DEPARTMENT_UNAVAILABLE'
        stopped = employee.post('/api/auth/login', json={'userName': 'stopped', 'password': 'stopped' + 'agent'})
        assert stopped.status_code == 200 and stopped.json()['orgIds'] == []
        assert employee.post('/api/auth/logout').status_code == 200
    with engine.connect() as db:
        assert db.exec_driver_sql("SELECT count(*) FROM newplatform.ops_audit_event WHERE action_code='USER_REFRESH'").scalar_one() == 2
        assert db.execute(text("SELECT count(*) FROM newplatform.ops_audit_event WHERE CAST(details AS json)->>'subjectId'=:subject AND action_code IN ('ROLE_ASSIGNED','ROLE_ASSIGNMENT_REVOKED')"), {'subject': 'fixture-employee'}).scalar_one() == 2
    print('PASS: directory login, errors, administrator assignment, live revocation and audit')


def role_write(client, engine):
    draft = {'code': 'fixture_role', 'name': '初始角色', 'enabled': True,
             'capabilities': ['RESOURCE_CREATE'], 'bundles': []}
    created = client.post('/api/roles', json=draft)
    assert created.status_code == 200, created.json()
    role = created.json()
    assert role['recordVersion'] == 1 and role['capabilities'] == draft['capabilities']
    target = '/api/roles/' + role['id']
    update = {**draft, 'name': '更新角色', 'enabled': False, 'recordVersion': 1, 'capabilities': []}
    changed = client.put(target, json=update)
    assert changed.status_code == 200 and changed.json()['recordVersion'] == 2
    assert changed.json()['name'] == update['name'] and changed.json()['capabilities'] == []
    conflict = client.put(target, json=update)
    assert conflict.status_code == 409 and conflict.json()['code'] == 'VERSION_CONFLICT'
    duplicate = client.post('/api/roles', json=draft)
    assert duplicate.status_code == 409 and duplicate.json()['code'] == 'ROLE_CODE_EXISTS'
    with engine.connect() as connection:
        audits = connection.exec_driver_sql('''SELECT chain_sequence,previous_hash,event_hash
            FROM newplatform.ops_audit_event WHERE action_code='ROLE_SAVED' ORDER BY chain_sequence''').all()
        assert len(audits) == 2 and audits[1].previous_hash == audits[0].event_hash
        assert connection.exec_driver_sql("SELECT sequence FROM newplatform.ops_audit_chain_head WHERE id='global'").scalar_one() == 2
    with engine.begin() as connection:
        connection.exec_driver_sql("UPDATE newplatform.ops_audit_chain_head SET status_cd='DELETED' WHERE id='global'")
    failed = client.post('/api/roles', json={**draft, 'code': 'audit_must_rollback'})
    assert failed.status_code == 503 and failed.json()['code'] == 'OPERATION_AUDIT_WRITE_FAILED'
    with engine.begin() as connection:
        assert not connection.exec_driver_sql("SELECT EXISTS(SELECT 1 FROM newplatform.auth_role WHERE code='audit_must_rollback')").scalar_one()
        connection.exec_driver_sql("UPDATE newplatform.ops_audit_chain_head SET status_cd='VALID' WHERE id='global'")
    print('PASS: role create/update, version conflict, duplicate, audit chain append and rollback')
    member = next(item for item in client.get('/api/roles').json() if item['id'] == 'platform-member')
    updated = client.put('/api/roles/platform-member', json={
        **{key: member[key] for key in ('code', 'enabled', 'recordVersion', 'capabilities')},
        'name': '隔离成员角色', 'bundles': [*member['bundles'], {'bundleId': 'platform-builder-menus', 'actions': ['USE']}],
    })
    assert updated.status_code == 200, updated.json()
    assert 'platform-builder-menus' in [item['bundleId'] for item in updated.json()['bundles']]
    with engine.connect() as connection:
        operation = connection.exec_driver_sql('''SELECT CAST(details AS json)->'operation'
            FROM newplatform.ops_audit_event WHERE action_code='ROLE_SAVED' ORDER BY chain_sequence DESC LIMIT 1''').scalar_one()
        assert any(item['bundleId'] == 'platform-builder-menus' and item['subject']['id'] == 'star'
                   for item in operation['affectedAudiences'])
        assert any(item['id'] == 'resources' for item in operation['bundles']['addedMenus'])
    print('PASS: assigned role menu bundle update and audience snapshot')
    role_assignment(client, engine, role['id'])


def role_assignment(client, engine, role_id):
    with engine.begin() as connection:
        connection.exec_driver_sql('''INSERT INTO newplatform.iam_org
            (id,name,org_type,enabled,directory_present,synced_at,created_at,updated_at)
            VALUES ('fixture-org','合成组织','DEPARTMENT',TRUE,TRUE,now(),now(),now()),
                   ('fixture-other','第二组织','DEPARTMENT',TRUE,TRUE,now(),now(),now())''')
    role = next(item for item in client.get('/api/roles').json() if item['id'] == role_id)
    assert client.put('/api/roles/' + role_id, json={
        **{key: role[key] for key in ('code','name','recordVersion','capabilities','bundles')}, 'enabled': True,
    }).status_code == 200
    user = {'roleId': role_id, 'subjectType': 'USER', 'subjectId': 'star'}
    assigned = client.post('/api/role-assignments', json=user)
    assert assigned.status_code == 200, assigned.json()
    assert client.post('/api/role-assignments', json=user).status_code == 409
    batch = {'roleId': role_id, 'subjectType': 'ORG', 'orgScope': 'SUBTREE'}
    invalid = client.post('/api/role-assignments/batch', json={**batch, 'subjectIds': ['fixture-org', 'missing']})
    assert invalid.status_code == 404
    assert client.get('/api/role-assignments', params={'roleId': role_id, 'subjectType': 'ORG'}).json() == []
    inserted = client.post('/api/role-assignments/batch', json={**batch, 'subjectIds': ['fixture-org', 'fixture-other']})
    assert inserted.status_code == 200 and inserted.json()['count'] == 2, inserted.json()
    revoke = '/api/role-assignments/' + assigned.json()['id']
    assert client.delete(revoke).json() == {'revoked': True}
    assert client.delete(revoke).status_code == 404
    with engine.connect() as connection:
        assert connection.exec_driver_sql("SELECT count(*) FROM newplatform.ops_audit_event WHERE action_code='ROLE_ASSIGNED'").scalar_one() == 3
        assert connection.exec_driver_sql("SELECT count(*) FROM newplatform.ops_audit_event WHERE action_code='ROLE_ASSIGNMENT_REVOKED'").scalar_one() == 1
    print('PASS: single assignment, duplicate, batch rollback, batch assignment and revoke audits')
    resource_transfer(client, engine, role_id)


def resource_transfer(client, engine, role_id):
    with engine.begin() as db:
        db.exec_driver_sql('''INSERT INTO newplatform.asset_resource
            (id,resource_type,owner_principal_id,lifecycle_status,published_version,created_at,updated_at)
            VALUES ('fixture-root','AGENT','star','PUBLISHED',1,now(),now()),
                   ('fixture-child','MODEL','star','PUBLISHED',2,now(),now())''')
        db.exec_driver_sql('''INSERT INTO newplatform.asset_revision
            (id,resource_id,resource_type,owner_principal_id,revision_kind,published_version,source_status,
             name,description,category,emoji,version_notes,definition_hash,owner_org_field_state,created_at,updated_at)
            VALUES ('fixture-root:1','fixture-root','AGENT','star','PUBLISHED',1,'PUBLISHED','根资源','','','','',repeat('a',64),'ABSENT',now(),now()),
                   ('fixture-child:1','fixture-child','MODEL','star','PUBLISHED',1,'PUBLISHED','依赖旧版','','','','',repeat('b',64),'ABSENT',now(),now()),
                   ('fixture-child:2','fixture-child','MODEL','star','PUBLISHED',2,'PUBLISHED','依赖当前版','','','','',repeat('c',64),'ABSENT',now(),now())''')
        db.exec_driver_sql("UPDATE newplatform.asset_resource SET published_revision_id=id||':'||published_version")
        db.exec_driver_sql('''INSERT INTO newplatform.asset_dependency
            (id,revision_id,target_resource_id,target_revision_id,target_published_version,binding_role,binding_key,binding_source,ordinal,created_at,updated_at)
            VALUES ('fixture-link','fixture-root:1','fixture-child','fixture-child:1',1,'MODEL','fixture','EXPLICIT',0,now(),now())''')
        db.exec_driver_sql('''INSERT INTO newplatform.auth_bundle_item
            (bundle_id,resource_id,ordinal,snapshot_member,created_at,updated_at)
            VALUES ('platform-builder-menus','fixture-root',0,TRUE,now(),now())''')
    role = next(item for item in client.get('/api/roles').json() if item['id'] == role_id)
    payload = {**{key: role[key] for key in ('code','name','recordVersion','capabilities','enabled')},
               'bundles': [{'bundleId': 'platform-builder-menus', 'actions': ['USE']}]}
    target = '/api/roles/' + role_id
    with engine.begin() as db:
        db.exec_driver_sql("UPDATE newplatform.asset_resource SET lifecycle_status='DISABLED' WHERE id='fixture-child'")
        sequence = db.exec_driver_sql("SELECT sequence FROM newplatform.ops_audit_chain_head WHERE id='global'").scalar_one()
    rejected = client.put(target, json=payload)
    assert rejected.status_code == 409 and rejected.json()['code'] == 'RESOURCE_DISABLED', rejected.json()
    with engine.begin() as db:
        assert db.exec_driver_sql("SELECT sequence FROM newplatform.ops_audit_chain_head WHERE id='global'").scalar_one() == sequence
        assert db.execute(text('SELECT row_version FROM newplatform.auth_role WHERE id=:id'), {'id': role_id}).scalar_one() == role['recordVersion']
        db.exec_driver_sql("UPDATE newplatform.asset_resource SET lifecycle_status='PUBLISHED' WHERE id='fixture-child'")
    updated = client.put(target, json=payload)
    assert updated.status_code == 200, updated.json()
    with engine.connect() as db:
        operation = db.exec_driver_sql("SELECT CAST(details AS json)->'operation' FROM newplatform.ops_audit_event ORDER BY chain_sequence DESC LIMIT 1").scalar_one()
        assert operation['bundles']['addedResources'][0]['id'] == 'fixture-root'
        assert len(operation['affectedAudiences']) == 2
    print('PASS: dependency transfer with frozen version, disabled dependency rejection, rollback and audit')


def source_parity(engine):
    mapper = (ROOT / 'server/src/main/resources/mapper/identity/IdentityMapper.xml').read_text(encoding='utf-8')
    projection = sql_block(mapper, 'LoginSessionColumns').split('AS authSourceEnabled')[0].split(',\n', 1)[1].strip()
    baseline = text(f'SELECT {projection} FROM newplatform.iam_login_session WHERE id=:id')
    # 回滚后保留干净库。外部来源关联使用与真实表同名的临时投影，避免引入凭证。
    with Session(engine) as db, db.begin():
        for table in ('auth_connector', 'auth_entry', 'auth_external_identity'):
            db.execute(text(f'ALTER TABLE newplatform.{table} RENAME TO original_{table}'))
            db.execute(text(f'''CREATE TABLE newplatform.{table} (
                id text PRIMARY KEY, connector_id text, enabled boolean, status_cd text)'''))
            db.execute(text(f'GRANT SELECT ON TABLE newplatform.{table} TO misdb_gims'))
        # 新会话表只保留 SQL 投影。原表的外键仍引用改名后的结构。
        db.execute(text('ALTER TABLE newplatform.iam_login_session RENAME TO original_iam_login_session'))
        db.execute(text('''CREATE TABLE newplatform.iam_login_session
            (id text PRIMARY KEY, auth_connector_id text, auth_entry_id text, external_identity_id text)'''))
        db.execute(text('GRANT SELECT ON TABLE newplatform.iam_login_session TO misdb_gims'))
        for table, item in (('auth_connector', 'c'), ('auth_entry', 'e'), ('auth_external_identity', 'i')):
            db.execute(text(f"INSERT INTO newplatform.{table} VALUES (:item,'c',TRUE,'VALID')"), {'item': item})
        db.execute(text("INSERT INTO newplatform.iam_login_session VALUES ('fixture','c','e','i')"))
        record = db.execute(text('SELECT * FROM newplatform.iam_login_session')).one()
        repository = IdentityRepository(db)
        assert repository.session_source_enabled(record) is db.execute(baseline, {'id': record.id}).scalar_one() is True
        for table in ('auth_connector', 'auth_entry', 'auth_external_identity'):
            db.execute(text(f'UPDATE newplatform.{table} SET enabled=FALSE'))
            assert repository.session_source_enabled(record) is db.execute(baseline, {'id': record.id}).scalar_one() is False
            db.execute(text(f'UPDATE newplatform.{table} SET enabled=TRUE'))
        db.rollback()
    print('PASS: Java MyBatis and Python external session source checks, 4 cases')


def ticket_claim(engine):
    with engine.begin() as db:
        db.exec_driver_sql('''INSERT INTO newplatform.auth_connector
            (id,code,name,enabled,verify_url,timeout_seconds,organization_binding_mode,root_org_id,created_at,updated_at)
            VALUES ('investment','investment','合成业务',TRUE,'https://fixture.invalid',5,'EXISTING_ORG',
                    'fixture-parent-department',now(),now())''')
    ticket = secrets.token_urlsafe(24)
    until = datetime.now(timezone.utc) + timedelta(minutes=1)
    with engine.connect() as db:
        with db.begin() as test_transaction:
            claim_ticket(db, 'investment', ticket, until)
            test_transaction.rollback()
    with engine.begin() as db:
        claim_ticket(db, 'investment', ticket, until)
    for candidate, expiry, code in ((ticket, until, 'AUTH_TICKET_REPLAYED'),
                                    ('expired-fixture', datetime.now(timezone.utc) - timedelta(seconds=1), 'AUTH_TICKET_INVALID')):
        try:
            with engine.begin() as db:
                claim_ticket(db, 'investment', candidate, expiry)
        except SessionError as exc:
            assert (exc.status, exc.code) == (401, code)
        else:
            raise AssertionError(code)
    with engine.connect() as db:
        assert db.exec_driver_sql("SELECT ticket_digest FROM newplatform.auth_ticket_use WHERE connector_id='investment'").scalar_one() == sha256(ticket.encode()).hexdigest()
    print('PASS: one-time ticket digest, expiry, replay rejection and rollback')


def external_ticket_http(engine):
    with engine.begin() as db:
        db.exec_driver_sql('''INSERT INTO newplatform.auth_entry
            (id,connector_id,enabled,credential_location,credential_name,default_target,target_allowlist_json,created_at,updated_at)
            VALUES ('fixture-ticket','investment',TRUE,'QUERY','ticket','/workbench','["/workbench"]',now(),now())''')

    def verifier(config, request_id, ticket):
        assert config['code'] == 'investment' and request_id
        now = datetime.now(timezone.utc)
        end = now + timedelta(minutes=1 if ticket != 'expired-ticket' else -1)
        return {'schemaVersion': '1', 'valid': True, 'verifiedAt': now.isoformat(), 'expiresAt': end.isoformat(),
                'subject': {'id': 'fixture-external', 'loginName': 'employee', 'displayName': '合成外部身份', 'enabled': True},
                'organizationPaths': [{'primary': True, 'currentOrgId': 'fixture-child', 'path': [
                    {'id': 'fixture-root', 'parentId': '0', 'name': '外部根', 'enabled': True},
                    {'id': 'fixture-child', 'parentId': 'fixture-root', 'name': '外部下级', 'enabled': True},
                ]}]}

    app = FastAPI()
    app.middleware('http')(request_ids)
    sessions = LocalSessionService(engine, 'disabled')
    app.include_router(session_routes(sessions))
    app.include_router(external_routes(ExternalLogin(sessions, {'investment': verifier})))
    route = '/auth/ticket/fixture-ticket'
    with TestClient(app, base_url='https://localhost', follow_redirects=False) as client:
        result = client.get(route, params={'ticket': 'successful-ticket'})
        assert result.status_code == 303, result.json() if result.status_code != 303 else None
        assert result.headers['location'] == '/workbench' and result.headers['cache-control'] == 'no-store'
        assert all(item in result.headers['set-cookie'].lower() for item in ('secure', 'httponly', 'max-age=28800'))
        assert client.get(route).status_code == 303  # 已有会话沿用，无需新票据。
        actor = client.get('/api/auth/me').json()
        assert actor['userId'].startswith('ext-user:') and actor['userId'] != 'fixture-employee'
        assert len(actor['orgIds']) == 1 and not actor['platformAdmin']
        with engine.connect() as db:
            assert db.exec_driver_sql("SELECT count(*) FROM newplatform.iam_login_session WHERE auth_entry_id='fixture-ticket' AND expires_at-created_at BETWEEN interval '7 hours 59 minutes' AND interval '8 hours 1 minute'").scalar_one() == 1
        with engine.begin() as db:
            db.exec_driver_sql("UPDATE newplatform.auth_external_identity SET enabled=FALSE WHERE external_subject_id='fixture-external'")
        assert client.get('/api/auth/me').status_code == 401
    with TestClient(app, base_url='https://localhost', follow_redirects=False) as client:
        for value, status, code in (('successful-ticket', 401, 'AUTH_TICKET_REPLAYED'),
                                    ('expired-ticket', 401, 'AUTH_TICKET_INVALID'),
                                    ('rollback-ticket', 403, 'AUTH_IDENTITY_DISABLED')):
            result = client.get(route, params={'ticket': value})
            assert result.status_code == status and result.json()['code'] == code, result.json()
    with engine.connect() as db:
        assert not db.execute(text('SELECT EXISTS(SELECT 1 FROM newplatform.auth_ticket_use WHERE ticket_digest=:digest)'),
                              {'digest': sha256(b'rollback-ticket').hexdigest()}).scalar_one()
        events = db.exec_driver_sql("SELECT outcome,error_code FROM newplatform.auth_login_event WHERE entry_code='fixture-ticket' ORDER BY created_at,id").all()
        assert [tuple(event) for event in events] == [('SUCCESS',''), ('REUSED',''), ('FAILED','AUTH_TICKET_REPLAYED'),
                                                     ('FAILED','AUTH_TICKET_INVALID'), ('FAILED','AUTH_IDENTITY_DISABLED')]
    print('PASS: external ticket HTTP, independent session, reuse, replay, expiry, revocation, rollback and audit')


def investment_sql_parity(engine):
    mapper = (ROOT / 'server/src/main/resources/mapper/externalauth/ExternalAuthMapper.xml').read_text(encoding='utf-8')
    query = re.search(r'<select id="investmentBindingCandidates"[^>]*>(.*?)</select>', mapper, re.S).group(1)
    requested = [{'login_name': 'user0', 'userhub_user_id': None},
                 {'login_name': 'user1', 'userhub_user_id': 'full-1'},
                 {'login_name': 'no-such-fixture', 'userhub_user_id': None}]
    params = {'connector': 'investment'}
    values = []
    for index, row in enumerate(requested):
        params[f'name{index}'] = row['login_name']
        params[f'user{index}'] = row['userhub_user_id']
        values.append(f'(CAST(:name{index} AS varchar), CAST(:user{index} AS varchar))')
    original = re.sub(r'<foreach\b.*?</foreach>', ','.join(values), query, flags=re.S)
    original = text(unescape(original).replace('#{connectorId}', ':connector'))
    with engine.connect() as db:
        assert db.execute(original, params).all() == db.execute(
            CANDIDATES, {'requested': json.dumps(requested)}).all()


def investment_exchange(engine):
    calls = []

    def verifier(path, body, headers):
        cookie = headers['Cookie']
        calls.append(cookie)
        assert path == '/rest/getTokenCode' and body is None and 'NP_SESSION' not in cookie
        assert headers['signature'] == md5(('test-aktest-sk' + headers['timestamp']).encode()).hexdigest()
        name = cookie.partition('=')[2]
        return 200, {'code': 200, 'data': {'subject': {'loginName': name, 'displayName': '合成投资人员'},
                     'organizationPaths': [{'path': [{'id': 'fixture-child', 'parentId': 'fixture-root', 'name': '外部下级'},
                                                     {'id': 'fixture-root', 'parentId': '0', 'name': '外部根'}]}]}}

    with http_fixture(verifier) as base:
        with engine.begin() as db:
            db.execute(text("UPDATE newplatform.auth_connector SET verify_url=:url WHERE id='investment'"), {'url': base + '/rest/getTokenCode'})
            db.exec_driver_sql('''INSERT INTO newplatform.auth_entry
                (id,connector_id,enabled,credential_location,credential_name,default_target,target_allowlist_json,created_at,updated_at)
                VALUES ('investment','investment',TRUE,'HEADER','Cookie','/workbench','["/workbench"]',now(),now())''')
            db.exec_driver_sql('''INSERT INTO newplatform.auth_role_assignment
                (id,role_id,subject_type,subject_user_id,org_scope,granted_by,status_cd,created_at,updated_at)
                VALUES ('prior-member','platform-member','USER','full-1','SELF','system:platform','DELETED',now(),now())''')
        app = FastAPI()
        app.middleware('http')(request_ids)
        sessions = LocalSessionService(engine, 'disabled')
        app.include_router(session_routes(sessions))
        app.include_router(external_routes(ExternalLogin(sessions, {'investment': InvestmentAuth(base, lambda: ('test-ak', 'test-sk'))})))
        with engine.begin() as db:
            db.exec_driver_sql("""
                UPDATE newplatform.auth_role_assignment SET status_cd='VALID'
                WHERE subject_user_id='star' AND role_id='platform-admin'
            """)
        admin = FastAPI()
        admin.middleware('http')(request_ids)
        admin.include_router(session_routes(LocalSessionService(engine, 'simulated')))
        investment_sql_parity(engine)
        route = '/api/admin/auth/investment/identities/bind'
        with TestClient(admin) as client:
            assert client.post(route, json={}).status_code == 401
            logged = client.post('/api/auth/login', json={'userName': 'star', 'password': 'star' + 'agent'})
            assert logged.status_code == 200 and logged.json()['platformAdmin']
            bindings = [{'investmentLoginName': 'user1', 'userHubUserId': 'full-1'},
                        {'investmentLoginName': 'user0'}, {'investmentLoginName': 'no-such-fixture'}]
            assert client.post(route, json={'bindings': bindings + [bindings[0]]}).status_code == 400
            actual = client.post(route, json={'bindings': bindings})
            assert actual.status_code == 200, actual.text
            assert actual.json() == {
                'boundCount': 2, 'alreadyBoundCount': 0, 'skippedCount': 1,
                'items': [{'investmentLoginName': 'no-such-fixture', 'platformUserId': None, 'outcome': 'USER_NOT_FOUND'},
                          {'investmentLoginName': 'user0', 'platformUserId': 'full-0', 'outcome': 'BOUND'},
                          {'investmentLoginName': 'user1', 'platformUserId': 'full-1', 'outcome': 'BOUND'}],
            }
            assert client.post(route, json={'bindings': bindings}).json()['alreadyBoundCount'] == 2
            conflict = client.post(route, json={'bindings': [{'investmentLoginName': 'user0', 'userHubUserId': 'full-1'}]})
            assert conflict.json()['items'][0]['outcome'] == 'OWNER_CONFLICT'
            assert client.post('/api/auth/logout').status_code == 200
        with engine.connect() as db:
            assert db.exec_driver_sql("""
                SELECT count(*) FROM newplatform.auth_external_identity
                WHERE external_subject_id IN ('user0','user1') AND last_login_at=TIMESTAMPTZ '-infinity'
            """).scalar_one() == 2
            assert db.exec_driver_sql("""
                SELECT count(*) FROM newplatform.ops_audit_event WHERE action_code='INVESTMENT_IDENTITY_BIND'
            """).scalar_one() == 4
        investment_sql_parity(engine)
        print('PASS: Java MyBatis and Python investment candidate SQL before and after binding')
        print('PASS: investment bulk prebinding HTTP, idempotency, conflict and management audit')
        for name, user, expected_member in (('user0', 'full-0', True), ('user1', 'full-1', False)):
            with TestClient(app, base_url='https://localhost', follow_redirects=False) as client:
                response = client.post('/auth/ticket/investment/exchange', headers={'Cookie': f'NP_SESSION=omit; upstream={name}'})
                assert response.status_code == 204 and not response.content, response.text
                assert 'secure' in response.headers['set-cookie'].lower()
                actor = client.get('/api/auth/me').json()
                assert actor['userId'] == user and bool(actor['roles']) is expected_member
                assert client.post('/api/auth/logout').status_code == 200
        assert calls == ['upstream=user0', 'upstream=user1']
        with engine.connect() as db:
            assert db.exec_driver_sql("SELECT count(*) FROM newplatform.auth_external_identity WHERE external_subject_id IN ('user0','user1') AND last_login_at > TIMESTAMPTZ '-infinity'").scalar_one() == 2
            assert db.exec_driver_sql("SELECT count(*) FROM newplatform.auth_role_assignment WHERE subject_user_id='full-1'").scalar_one() == 1
            assert db.exec_driver_sql("SELECT count(*) FROM newplatform.auth_login_event WHERE entry_code='investment' AND outcome='SUCCESS'").scalar_one() == 2
    print('PASS: signed investment cookie exchange, prebound first login and preserved revocation history')


def async_knowledge_http(engine):
    from service.knowledge_worker import worker_lifespan
    from service.local_knowledge_index import process_local_job, vector_search_response

    class SyntheticVectorStore:
        def __init__(self):
            self.generations = {}

        @staticmethod
        def embed(content):
            return tuple(float(term in content.lower()) for term in ('apple', 'pear'))

        def index(self, generation, records):
            self.generations[generation] = {key: self.embed(value) for key, value in records.items()}

        def delete(self, generation):
            self.generations.pop(generation, None)

        def search(self, query):
            terms = self.embed(query)
            return [(key, score) for records in tuple(self.generations.values()) for key, vector in records.items()
                    if (score := sum(a * b for a, b in zip(vector, terms))) > 0]

    vectors = SyntheticVectorStore()

    def search(db_engine, actor, resource, query, limit):
        return vector_search_response(db_engine, actor, resource, query, limit, vectors)

    fixture = {'space': None, 'failed': False}

    def adapter(db_engine, job):
        with db_engine.connect() as db:
            scope = db.execute(text('SELECT knowledge_resource_id FROM newplatform.kb_job WHERE id=:id'),
                               {'id': job}).scalar_one()
        if scope == fixture['space']:
            with db_engine.connect() as db:
                status = db.execute(text('SELECT job_status FROM newplatform.kb_job WHERE id=:id'),
                                    {'id': job}).scalar_one()
                assert status == 'RUNNING'
                locked = db.execute(text('SELECT pg_try_advisory_lock(hashtextextended(:key,0))'),
                                    {'key': 'knowledge-worker:' + job}).scalar_one()
                assert not locked
        if scope == fixture['space'] and not fixture['failed']:
            fixture['failed'] = True
            raise SessionError(502, 'FIXTURE_INDEX_FAILURE', '合成故障')
        return process_local_job(db_engine, job, vectors=vectors)

    app = FastAPI(lifespan=worker_lifespan(engine, adapter))
    app.middleware('http')(request_ids)
    app.include_router(session_routes(LocalSessionService(engine, 'simulated'), search_index=search))
    with TestClient(app) as client:
        login = client.post('/api/auth/login', json={'userName': 'star', 'password': 'star' + 'agent'})
        assert login.status_code == 200 and login.json()['platformAdmin']
        resource = client.post('/api/resources', json={'type': 'KNOWLEDGE', 'name': '异步合成空间', 'ownerOrgId': ''}).json()
        identifier = fixture['space'] = resource['id']
        assert client.post(f'/api/resources/{identifier}/publish').status_code == 200
        route = f'/api/knowledge-spaces/{identifier}'
        source = client.post('/api/files', files={'file': ('async.txt', b'apple async fixture')}).json()
        document = client.post(route + '/documents', json={'fileId': source['id']}).json()

        def wait_job(job_id, status):
            deadline = monotonic() + 8
            while monotonic() < deadline:
                page = client.get('/api/jobs', params={'resourceId': identifier, 'page': 1, 'q': job_id})
                assert page.status_code == 200, page.text
                items = page.json()['items']
                if items and items[0]['status'] == status:
                    return items[0]
                sleep(0.05)
            raise AssertionError((job_id, status, items))

        failed = wait_job(document['jobId'], 'FAILED')
        assert failed['errorCode'] == 'FIXTURE_INDEX_FAILURE' and failed['attempts'] == 1
        assert client.post(route + '/search', json={'query': 'apple'}).json()['items'] == []
        retried = client.post(f"/api/jobs/{failed['id']}/retry")
        assert retried.status_code == 200, retried.text
        retry_id = retried.json()['id']
        assert retry_id != failed['id']
        wait_job(retry_id, 'SUCCEEDED')
        result = client.post(route + '/search', json={'query': 'apple', 'topK': 1}).json()
        assert result['mode'] == 'VECTOR' and result['items'][0]['fileId'] == source['id']
        assert result['items'][0]['sourceVersion'] == 1
        replacement = client.post('/api/files', files={'file': ('async-new.txt', b'pear async fixture')}).json()
        switched = client.post(f"{route}/documents/{document['id']}/versions", json={'fileId': replacement['id']}).json()
        wait_job(switched['jobId'], 'SUCCEEDED')
        assert vectors.search('apple')  # Stale candidate still exists in the simulated service.
        assert client.post(route + '/search', json={'query': 'apple'}).json()['items'] == []
        assert client.post(route + '/search', json={'query': 'pear'}).json()['items'][0]['sourceVersion'] == 2
        assert client.delete(f"{route}/documents/{document['id']}").status_code == 200
        assert client.post(route + '/search', json={'query': 'apple'}).json()['items'] == []
        with engine.begin() as db:
            db.execute(text("""UPDATE newplatform.kb_job SET job_status='RUNNING',updated_at=now()-interval '2 minutes'
                WHERE id=:id"""), {'id': retry_id})
        recovered = wait_job(retry_id, 'INTERRUPTED')
        assert recovered['attempts'] == 2
        with TestClient(app) as guest:
            assert guest.post(route + '/search', json={'query': 'apple'}).status_code == 401
    print('PASS: async worker, persisted failure and retry, paginated jobs, lease recovery, vector HTTP, version and delete visibility')


def text_chat_http(engine):
    import asyncio
    from concurrent.futures import ThreadPoolExecutor
    from threading import Event

    slow = Event()

    async def model(config, message, history):
        assert config['model'] == 'fixture-chat'
        expected = [] if message == 'hello' else [
            {'role': 'user', 'content': 'hello'}, {'role': 'assistant', 'content': '合成回答'}]
        assert history == expected
        yield '合成'
        if message == 'fail':
            raise SessionError(502, 'FIXTURE_MODEL_FAILURE', '合成故障')
        if message == 'cancel':
            slow.set()
            await asyncio.sleep(10)
        yield '回答'

    app = FastAPI()
    app.middleware('http')(request_ids)
    app.include_router(session_routes(LocalSessionService(engine, 'simulated'), text_model=model))
    with TestClient(app) as client:
        login = client.post('/api/auth/login', json={'userName': 'star', 'password': 'star' + 'agent'})
        assert login.status_code == 200
        model_id = client.post('/api/resources', json={'type': 'MODEL', 'name': '聊天模拟模型', 'ownerOrgId': '',
             'config': {'model': 'fixture-chat', 'baseUrl': 'https://fixture.invalid', 'capabilities': ['CHAT']}}).json()['id']
        assert client.post(f'/api/resources/{model_id}/publish').status_code == 200
        created = client.post('/api/sessions', json={'title': '测试会话', 'agentId': model_id})
        assert created.status_code == 200, created.text
        session = created.json()['id']
        path = '/api/sessions/' + session

        upload = client.post('/api/files', files={'file': ('chat.txt', b'document only fixture')})
        assert upload.status_code == 200, upload.text
        attachment = upload.json()['id']
        updated = client.put(path, json={'title': '测试会话改名', 'pinned': True})
        assert updated.status_code == 200 and updated.json()['pinned'] is True
        assert updated.json()['createdAt'] == created.json()['createdAt']
        assert client.put(path, json={'title': None}).status_code == 400
        assert client.post('/api/sessions', json={'title': '较新会话'}).status_code == 200
        assert client.get('/api/sessions').json()[0]['id'] == session

        def submit(key, message):
            return client.post(path + '/runs', json={'resourceId': model_id, 'input': message, 'clientRequestId': key, 'attachmentIds': [attachment] if key == 'success' else []})

        def events(response):
            assert response.status_code == 200, response.text
            assert response.headers['content-type'].startswith('text/event-stream')
            return [json.loads(line[6:]) for line in response.text.splitlines() if line.startswith('data: ')]

        done = events(submit('success', 'hello'))
        assert [item['type'] for item in done] == [
            'run.accepted', 'run.started', 'message.started', 'message.delta', 'message.delta', 'message.completed', 'run.completed']
        run = done[0]['runId']
        assert [item['sequence'] for item in done] == list(range(1, 8))
        assert 'id: ' + done[0]['eventId'] in submit('success', 'hello').text
        assert done[-1]['payload']['result'] == {'text': '合成回答'}
        assert events(submit('success', 'hello')) == done
        assert client.get(path + '/requests/success').json()['businessRunId'] == run
        assert events(client.get(f'/api/runs/{run}/events', headers={'Last-Event-ID': run + ':5'})) == done[5:]
        assert client.get('/api/runs', params={'sessionId': session, 'page': 1}).json()['total'] == 1
        assert client.get('/api/sessions', params={'q': '测试', 'page': 1}).json()['items'][0]['id'] == session
        failure = events(submit('failure', 'fail'))[-1]
        assert failure['type'] == 'run.failed' and failure['payload']['code'] == 'FIXTURE_MODEL_FAILURE'
        with ThreadPoolExecutor() as pool:
            pending = pool.submit(submit, 'cancellation', 'cancel')
            assert slow.wait(5)
            running = client.get(path + '/requests/cancellation').json()
            cancelled = client.post(f"/api/runs/{running['businessRunId']}/cancel")
            assert cancelled.status_code == 200 and cancelled.json()['status'] == 'CANCELLED'
            end = events(pending.result(timeout=5))[-1]
            assert end['type'] == 'run.cancelled' and end['payload']['result']['text'] == '合成'
        messages = client.get(path + '/messages').json()
        assert [item['content'] for item in messages] == ['hello', '合成回答', 'fail', '合成', 'cancel', '合成']
        assert messages[0]['attachments'][0]['id'] == attachment
        assert client.get(f'/api/runs/{run}').json()['attachmentIds'] == [attachment]
        with TestClient(app) as guest:
            assert guest.get(path + '/messages').status_code == 401
        with Session(engine) as db, db.begin():
            other_token = LocalSessionService.create_session(db, 'full-0', 60)
        with TestClient(app) as other:
            other.cookies.set('NP_SESSION', other_token)
            assert other.get('/api/auth/me').json()['userId'] == 'full-0'
            assert other.get(path + '/messages').status_code == 403
            assert other.get(f'/api/runs/{run}/events').status_code == 403
            assert other.post(f'/api/runs/{run}/cancel').status_code == 403
            assert other.put(path, json={'pinned': False}).status_code == 403
            assert other.delete(path).status_code == 403
            private = other.post('/api/files', files={'file': ('private.txt', b'private fixture')}).json()['id']
            rejected = client.post(path + '/runs', json={'resourceId': model_id, 'input': 'private',
                                    'clientRequestId': 'denied', 'attachmentIds': [private]})
            assert rejected.status_code == 403
        with engine.begin() as db:
            db.execute(text("UPDATE newplatform.file_object SET status_cd='DELETED' WHERE id=:id"), {'id': attachment})
        assert client.get(path + '/messages').json()[0]['attachments'] == []
        from service.text_chat import TextChat
        from service.text_chat_recovery import text_chat_lifespan
        from repository.text_chat import run_change
        actor = client.get('/api/auth/me').json()
        orphan, _ = TextChat(engine, model).accept(actor, session, {
            'resourceId': model_id, 'input': 'interrupted', 'clientRequestId': 'restart',
        })
        run_change(engine, actor, orphan, 'run.started', {'status': 'RUNNING'})
        run_change(engine, actor, orphan, 'message.delta', {'delta': 'partial'})
        restart = FastAPI(lifespan=text_chat_lifespan(engine))
        restart.middleware('http')(request_ids)
        restart.include_router(session_routes(LocalSessionService(engine, 'simulated'), text_model=model))
        with TestClient(restart, cookies=client.cookies) as recovered:
            replay = events(recovered.get(f'/api/runs/{orphan}/events', headers={'Last-Event-ID': orphan + ':3'}))
            assert len(replay) == 1 and replay[0]['type'] == 'run.interrupted'
            assert replay[0]['payload'] == {'status': 'INTERRUPTED', 'code': 'SERVICE_RESTART', 'result': {'text': 'partial'}}
            assert recovered.get(path + '/messages').json()[-1]['content'] == 'partial'
            assert recovered.delete(path).json() == {'id': session, 'deleted': True}
            assert recovered.get(path).status_code == 404
    print('PASS: text chat SSE, idempotent replay, history, failure, cancellation, attachments, session metadata and restart recovery')


def pure_workflow_http(engine):
    app = FastAPI()
    app.middleware('http')(request_ids)
    app.include_router(session_routes(LocalSessionService(engine, 'simulated')))
    with TestClient(app) as client:
        assert client.post('/api/auth/login', json={'userName': 'star', 'password': 'star' + 'agent'}).status_code == 200
        config = {
            'contextVariables': {'label': 'first'},
            'nodes': [{'id': 'start', 'type': 'START'}, {'id': 'choose', 'type': 'CONDITION',
                        'config': {'expression': {'left': '${input.amount}', 'right': 5, 'operator': 'GTE'}}},
                      {'id': 'yes', 'type': 'END', 'inputMap': {'label': '${context.label}', 'value': '${nodes.start.output.amount}'}},
                      {'id': 'no', 'type': 'END', 'inputMap': {'label': 'low', 'value': '${input.amount}'}}],
            'edges': [{'source': 'start', 'target': 'choose'}, {'source': 'choose', 'target': 'yes', 'condition': 'true'},
                      {'source': 'choose', 'target': 'no', 'condition': 'false'}],
        }
        created = client.post('/api/resources', json={'type': 'WORKFLOW', 'name': '条件路由', 'ownerOrgId': '', 'config': config})
        assert created.status_code == 200, created.text
        resource = created.json()['id']
        route = f'/api/resources/{resource}'
        cyclic = {**config, 'edges': [*config['edges'], {'source': 'yes', 'target': 'choose'}]}
        saved = client.put(route, json={'recordVersion': created.json()['recordVersion'], 'config': cyclic})
        assert saved.status_code == 200, saved.text
        assert client.post(route + '/publish').status_code == 400
        assert client.put(route, json={'recordVersion': created.json()['recordVersion'], 'config': config}).status_code == 409
        repaired = client.put(route, json={'recordVersion': saved.json()['recordVersion'], 'config': config})
        assert repaired.status_code == 200
        with engine.begin() as db:
            db.exec_driver_sql("""ALTER TABLE newplatform.ops_audit_event ADD CONSTRAINT fixture_workflow_audit
                CHECK (module<>'WORKFLOW' OR action_code<>'RESOURCE_PUBLISHED') NOT VALID""")
        try:
            failed = client.post(route + '/publish')
            assert failed.status_code == 503 and client.get(route + '/versions').json() == []
        finally:
            with engine.begin() as db:
                db.exec_driver_sql('ALTER TABLE newplatform.ops_audit_event DROP CONSTRAINT fixture_workflow_audit')
        released = client.post(route + '/publish', json={'recordVersion': repaired.json()['recordVersion']})
        assert released.status_code == 200, released.text
        assert released.json()['publishedVersion'] == 1
        assert client.get(route + '/versions').json()[0]['config'] == config
        changed = {**config, 'contextVariables': {'label': 'draft-only'}}
        assert client.put(route, json={'config': changed}).status_code == 200
        session = client.post('/api/sessions', json={'agentId': resource}).json()['id']

        def execute(amount):
            response = client.post(f'/api/sessions/{session}/runs', json={'resourceId': resource,
                'input': json.dumps({'amount': amount}), 'clientRequestId': 'workflow-' + str(amount)})
            assert response.status_code == 200, response.text
            events = [json.loads(line[6:]) for line in response.text.splitlines() if line.startswith('data: ')]
            assert events[-1]['type'] == 'run.completed', events
            return events

        high, low = execute(7), execute(2)
        assert high[-1]['payload']['result'] == {'label': 'first', 'value': 7}
        assert low[-1]['payload']['result'] == {'label': 'low', 'value': 2}
        assert any(event['type'] == 'node.skipped' and event['payload']['nodeId'] == 'no' for event in high)
        with engine.connect() as db:
            nodes = db.execute(text("""SELECT node_id,node_status,workflow_revision_id FROM newplatform.runtime_node_run
                WHERE run_id=:run ORDER BY node_id"""), {'run': high[0]['runId']}).all()
            assert [(row.node_id, row.node_status) for row in nodes] == [
                ('choose', 'COMPLETED'), ('no', 'SKIPPED'), ('start', 'COMPLETED'), ('yes', 'COMPLETED')]
            assert {row.workflow_revision_id for row in nodes} == {resource + ':1'}
            assert db.execute(text("""SELECT count(*) FROM newplatform.ops_audit_event
               WHERE resource_ref=:id AND action_code='RESOURCE_PUBLISHED'"""), {'id': resource}).scalar_one() == 1
        with Session(engine) as db, db.begin():
            token = LocalSessionService.create_session(db, 'full-0', 60)
        with TestClient(app, cookies={'NP_SESSION': token}) as employee:
            assert employee.get(route + '/versions').status_code == 403
            assert employee.post(route + '/publish').status_code == 403
            assert employee.get(f"/api/runs/{high[0]['runId']}/events").status_code == 403
    print('PASS: pure workflow draft, validation, immutable publish, mapped branches, node state and permission audit')


def parallel_workflow_http(engine):
    from concurrent.futures import ThreadPoolExecutor
    from threading import Barrier, Event
    from unittest.mock import patch

    from repository.text_chat import run_change

    app = FastAPI()
    app.middleware('http')(request_ids)
    app.include_router(session_routes(LocalSessionService(engine, 'simulated')))
    with TestClient(app) as client:
        assert client.post('/api/auth/login', json={'userName': 'star', 'password': 'star' + 'agent'}).status_code == 200
        config = {
            'maxParallel': 2,
            'nodes': [
                {'id': 'start', 'type': 'START'},
                {'id': 'left', 'type': 'PARALLEL', 'inputMap': {'amount': '${input.amount}'}},
                {'id': 'right', 'type': 'PARALLEL', 'inputMap': {'label': '${input.label}'},
                 'config': {'resultSchema': {'properties': {'label': {'type': 'string'}}}}},
                {'id': 'join', 'type': 'JOIN', 'inputMap': {'amount': '${nodes.left.output.amount}',
                                                         'label': '${nodes.right.output.label}'}},
                {'id': 'end', 'type': 'END', 'inputMap': {'input': '${nodes.join.output}'}},
            ],
            'edges': [{'source': source, 'target': target} for source, target in (
              ('start', 'left'), ('start', 'right'), ('left', 'join'), ('right', 'join'), ('join', 'end'))],
        }
        model = client.post('/api/resources', json={'type': 'WORKFLOW', 'name': '合成分支汇合',
                           'ownerOrgId': '', 'config': config})
        assert model.status_code == 200, model.text
        resource = model.json()['id']
        assert client.post(f'/api/resources/{resource}/publish').status_code == 200
        session = client.post('/api/sessions', json={'agentId': resource}).json()['id']

        def submit(key, label):
            return client.post(f'/api/sessions/{session}/runs', json={'resourceId': resource,
                'input': json.dumps({'amount': 7, 'label': label}), 'clientRequestId': key})

        def events(response):
            assert response.status_code == 200, response.text
            return [json.loads(line[6:]) for line in response.text.splitlines() if line.startswith('data: ')]

        readiness = Barrier(2)

        def wait_for_both(db_engine, actor, run, kind, payload, **kwargs):
            view = run_change(db_engine, actor, run, kind, payload, **kwargs)
            if kind == 'node.started' and payload['nodeId'] in ('left', 'right'):
                readiness.wait(timeout=4)
            return view

        with patch('service.text_chat.run_change', side_effect=wait_for_both):
            frames = events(submit('parallel', 'ok'))
        assert frames[-1]['payload']['result'] == {'amount': 7, 'label': 'ok'}, frames
        run = frames[0]['runId']
        node_events = {(event['type'], event['payload'].get('nodeId')): event['sequence'] for event in frames}
        assert max(node_events['node.started', key] for key in ('left', 'right')) < min(
            node_events['node.completed', key] for key in ('left', 'right'))
        assert min(node_events['node.started', 'join'], node_events['node.started', 'end']) > max(
            node_events['node.completed', key] for key in ('left', 'right'))
        nodes = client.get(f'/api/runs/{run}').json()['nodes']
        assert nodes['join']['input'] == nodes['join']['output'] == {'amount': 7, 'label': 'ok'}
        assert nodes['left']['status'] == 'COMPLETED' and {'startedAt', 'finishedAt'} <= nodes['left'].keys()
        page = client.get('/api/runs', params={'sessionId': session, 'page': 1, 'pageSize': 1}).json()
        assert page['total'] == 1 and page['items'][0]['nodes'] == nodes

        failed = events(submit('invalid-result', 123))
        assert failed[-1]['type'] == 'run.failed'
        fail_nodes = client.get(f"/api/runs/{failed[0]['runId']}").json()['nodes']
        assert fail_nodes['right']['status'] == 'FAILED' and fail_nodes['right']['errorType'] == 'ApiException'
        assert fail_nodes['right']['errorCode'] == 'VALIDATION_FAILED' and 'finishedAt' in fail_nodes['right']
        assert 'join' not in fail_nodes and 'end' not in fail_nodes

        started, release = Event(), Event()

        def wait_for_cancel(db_engine, actor, run, kind, payload, **kwargs):
            view = run_change(db_engine, actor, run, kind, payload, **kwargs)
            if kind == 'node.started' and payload['nodeId'] in ('left', 'right'):
                started.set()
                release.wait(timeout=5)
            return view

        with patch('service.text_chat.run_change', side_effect=wait_for_cancel), ThreadPoolExecutor() as pool:
            task = pool.submit(submit, 'cancel-parallel', 'ok')
            try:
                assert started.wait(4)
                handle = client.get(f'/api/sessions/{session}/requests/cancel-parallel').json()['businessRunId']
                cancelled = client.post(f'/api/runs/{handle}/cancel').json()
                assert cancelled['status'] == 'CANCELLED'
                assert any(node['status'] == 'CANCELLED' and 'finishedAt' in node for node in cancelled['nodes'].values())
            finally:
                release.set()
            assert events(task.result(timeout=5))[-1]['type'] == 'run.cancelled'
        assert 'join' not in client.get(f'/api/runs/{handle}').json()['nodes']
    print('PASS: parallel branch overlap, join, node detail/pagination, branch failure and cancellation')


def human_workflow_http(engine):
    from concurrent.futures import ThreadPoolExecutor
    from repository.text_chat import expire_workflow_interactions
    from service.text_chat_recovery import interaction_timeout_lifespan, text_chat_lifespan

    def application(lifespan=None):
        app = FastAPI(lifespan=lifespan)
        app.middleware('http')(request_ids)
        app.include_router(session_routes(LocalSessionService(engine, 'simulated')))
        return app

    with TestClient(application()) as origin, ThreadPoolExecutor(max_workers=5) as pool:
        assert origin.post('/api/auth/login', json={'userName': 'star', 'password': 'star' + 'agent'}).status_code == 200
        config = {
            'nodes': [
                {'id': 'start', 'type': 'START'},
                {'id': 'review', 'type': 'HUMAN',
                 'config': {'prompt': '审批合成订单', 'timeoutSeconds': 120, 'fields': [{'name': 'approved', 'type': 'boolean'}],
                            'resultSchema': {'type': 'object', 'required': ['approved'],
                                             'properties': {'approved': {'type': 'boolean'}}}}},
                {'id': 'yes', 'type': 'END', 'inputMap': {'decision': 'approved'}},
                {'id': 'no', 'type': 'END', 'inputMap': {'decision': 'rejected'}},
            ],
            'edges': [{'source': 'start', 'target': 'review'},
                      {'source': 'review', 'target': 'yes', 'condition': {'left': '${nodes.review.output.approved}',
                                                                        'operator': 'EQ', 'right': True}},
                      {'source': 'review', 'target': 'no', 'condition': {'left': '${nodes.review.output.approved}',
                                                                       'operator': 'EQ', 'right': False}}],
        }
        draft = origin.post('/api/resources', json={'type': 'WORKFLOW', 'name': '合成审批',
                            'ownerOrgId': '', 'config': config})
        assert draft.status_code == 200, draft.text
        resource = draft.json()['id']
        released = origin.post(f'/api/resources/{resource}/publish')
        assert released.status_code == 200, released.text
        session = origin.post('/api/sessions', json={'agentId': resource}).json()['id']
        session_api = f'/api/sessions/{session}'

        def begin(key):
            stream = pool.submit(origin.post, session_api + '/runs',
                                 json={'resourceId': resource, 'input': '{"order":"fixture"}', 'clientRequestId': key})
            deadline = monotonic() + 7
            while monotonic() < deadline:
                request = origin.get(session_api + '/requests/' + key).json()
                if request.get('status') == 'WAITING_INPUT':
                    run = origin.get('/api/runs/' + request['businessRunId']).json()
                    assert run['nodes']['review']['status'] == 'WAITING_INPUT'
                    assert len(run['waitingInteractions']) == 1
                    return stream, run['id'], run['waitingInteractions'][0], run['sequence']
                if request.get('status') == 'FAILED':
                    raise AssertionError(stream.result(timeout=2).text)
                sleep(0.05)
            raise AssertionError('workflow did not pause')

        def frames(response):
            assert response.status_code == 200, response.text
            return [json.loads(line[6:]) for line in response.text.splitlines() if line.startswith('data: ')]

        stream, run, interaction, cursor = begin('approval')
        with TestClient(application(text_chat_lifespan(engine)), cookies=origin.cookies) as rebuilt:
            assert rebuilt.get('/api/runs/' + run).json()['status'] == 'WAITING_INPUT'
            response_api = f'/api/interactions/{interaction}/responses'
            with Session(engine) as db, db.begin():
                other_token = LocalSessionService.create_session(db, 'full-0', 60)
            with TestClient(application(), cookies={'NP_SESSION': other_token}) as outsider:
                forbidden = outsider.post(response_api, json={'clientRequestId': 'bad', 'response': {'approved': True}})
                assert forbidden.status_code == 403
            body = {'clientRequestId': 'decision-1', 'response': {'approved': True}}
            with engine.begin() as db:
                db.execute(text("UPDATE newplatform.asset_resource SET lifecycle_status='DISABLED' WHERE id=:id"),
                           {'id': resource})
            assert rebuilt.post(response_api, json=body).status_code == 403
            assert rebuilt.get('/api/runs/' + run).json()['status'] == 'WAITING_INPUT'
            with engine.begin() as db:
                db.execute(text("UPDATE newplatform.asset_resource SET lifecycle_status='PUBLISHED' WHERE id=:id"),
                           {'id': resource})
            requests = [pool.submit(rebuilt.post, response_api, json=body) for _ in range(2)]
            statuses = sorted(item.result(timeout=5).json()['status'] for item in requests)
            assert statuses == ['ACCEPTED', 'ALREADY_ACCEPTED']
            replay = frames(rebuilt.get(f'/api/runs/{run}/events', headers={'Last-Event-ID': f'{run}:{cursor}'}))
            assert replay[0]['type'] == 'interaction.responded'
            assert replay[-1]['payload']['result'] == {'decision': 'approved'}
            original = frames(stream.result(timeout=6))
            required = next(event for event in original if event['type'] == 'interaction.required')
            assert required['payload']['prompt'] == '审批合成订单'
            assert required['payload']['interactionId'] == interaction
            assert sum(event['type'] == 'interaction.responded' for event in original) == 1
            assert sum(event['type'] == 'node.completed' and event['payload']['nodeId'] == 'start' for event in original) == 1
            assert rebuilt.post(response_api, json=body).json()['status'] == 'ALREADY_ACCEPTED'

            rejected, _, second, _ = begin('refuse')
            response = rebuilt.post(f'/api/interactions/{second}/responses',
                                    json={'clientRequestId': 'decision-2', 'response': {'approved': False}})
            assert response.status_code == 200, response.text
            assert frames(rejected.result(timeout=6))[-1]['payload']['result'] == {'decision': 'rejected'}

            waiting, cancelled, third, _ = begin('cancelled-while-waiting')
            assert rebuilt.post(f'/api/runs/{cancelled}/cancel').json()['status'] == 'CANCELLED'
            denied = rebuilt.post(f'/api/interactions/{third}/responses',
                                  json={'clientRequestId': 'too-late', 'response': {'approved': True}})
            assert denied.status_code == 409 and denied.json()['code'] == 'RUN_TERMINATED'
            assert frames(waiting.result(timeout=6))[-1]['type'] == 'run.cancelled'
            assert expire_workflow_interactions(engine) == 0
            expiring, expired_run, expired_id, expired_cursor = begin('expires-after-restart')
            assert expire_workflow_interactions(engine) == 0
            with engine.begin() as db:
                db.execute(text("UPDATE newplatform.runtime_interaction SET expires_at=now()-interval '1 second' WHERE id=:id"),
                           {'id': expired_id})
                # Persist a second due task for the same run, as a parallel Java-style wait fixture.
                db.execute(text("""INSERT INTO newplatform.runtime_interaction
                    (id,run_id,owner_principal_id,node_id,interaction_status,expires_at,created_at,updated_at)
                    VALUES ('fixture-second-due',:run,'star','start','WAITING',now()-interval '1 second',now(),now())
                """), {'run': expired_run})
        # The new application starts its timeout scheduler against persisted waiting state.
        with TestClient(application(interaction_timeout_lifespan(engine, text_chat_lifespan(engine), poll_seconds=0.05)),
                        cookies=origin.cookies) as restarted:
            expired = frames(restarted.get(f'/api/runs/{expired_run}/events',
                                          headers={'Last-Event-ID': f'{expired_run}:{expired_cursor}'}))
            assert len(expired) == 1 and expired[0]['type'] == 'run.failed'
            assert expired[0]['payload']['code'] == 'INTERACTION_TIMEOUT'
            assert frames(expiring.result(timeout=5))[-1]['eventId'] == expired[0]['eventId']
            assert expire_workflow_interactions(engine) == 0
            with engine.connect() as db:
                assert db.execute(text("SELECT interaction_status FROM newplatform.runtime_interaction WHERE id=:id"),
                                  {'id': expired_id}).scalar_one() == 'TIMEOUT'
                assert db.exec_driver_sql("""SELECT interaction_status FROM newplatform.runtime_interaction
                    WHERE id='fixture-second-due'""").scalar_one() == 'TIMEOUT'
            late = restarted.post(f'/api/interactions/{expired_id}/responses',
                                  json={'clientRequestId': 'late', 'response': {'approved': True}})
            assert late.status_code == 409

            interleaved, race_run, race_id, _ = begin('timeout-race')
            with engine.begin() as db:
                db.execute(text("UPDATE newplatform.runtime_interaction SET expires_at=now()-interval '1 second' WHERE id=:id"),
                           {'id': race_id})
            approval = pool.submit(restarted.post, f'/api/interactions/{race_id}/responses',
                                   json={'clientRequestId': 'race', 'response': {'approved': True}})
            stop = pool.submit(restarted.post, f'/api/runs/{race_run}/cancel')
            assert approval.result(timeout=5).status_code == 409
            assert stop.result(timeout=5).status_code == 200
            terminal = [item for item in frames(interleaved.result(timeout=5))
                        if item['type'] in ('run.failed', 'run.cancelled')]
            assert len(terminal) == 1
            assert terminal[0]['type'] == 'run.cancelled' or terminal[0]['payload']['code'] == 'INTERACTION_TIMEOUT'
        with engine.connect() as db:
            assert db.execute(text("""SELECT count(*) FROM newplatform.ops_audit_event
                WHERE action_code='WORKFLOW_INTERACTION_RESPONDED' AND resource_ref=:id"""),
                {'id': interaction}).scalar_one() == 1
    print('PASS: human workflow pause, rebuilt service, owner authorization, concurrent retry, approval, rejection, cancel and background timeout')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--pg-bin', required=True, type=Path)
    parser.add_argument('--workflow-java', help='Java 21 executable for isolated HTTP comparison')
    arguments = parser.parse_args()
    binaries = arguments.pg_bin.resolve()
    with TemporaryDirectory(prefix='newplatform-identity-') as temp:
        root = Path(temp).resolve()
        if sys.platform == 'win32':
            __import__('subprocess').run(['icacls', str(root), '/grant', 'Everyone:(OI)(CI)F', '/Q'], check=True, capture_output=True)
        data = root / 'data'
        password = secrets.token_urlsafe(32)
        pwfile = root / 'password'
        pwfile.write_text(password + '\n', encoding='ascii')
        try:
            pg(binaries, 'initdb', '-D', data, '--username=fixture', '--auth=scram-sha-256',
               '--encoding=UTF8', '--no-locale', '--pwfile=' + str(pwfile))
        finally:
            pwfile.unlink(missing_ok=True)
        with socket.socket() as sock:
            sock.bind(('127.0.0.1', 0))
            port = sock.getsockname()[1]
        engine = create_engine(URL.create('postgresql+psycopg', username='fixture', password=password,
                                          host='127.0.0.1', port=port, database='postgres'),
                               connect_args={'connect_timeout': 3})
        if sys.platform == 'win32':
            sub = __import__('subprocess')
            sub.run([str(binaries / 'pg_ctl'), '-D', str(data), '-l', str(root / 'postgres.log'),
                     '-o', f'-h 127.0.0.1 -p {port} -c unix_socket_directories=', 'start'],
                    stdout=sub.DEVNULL, stderr=sub.DEVNULL, check=True)
            try:
                with engine.connect().execution_options(isolation_level='AUTOCOMMIT') as connection:
                    assert Path(connection.exec_driver_sql('SHOW data_directory').scalar_one()).resolve() == data
                    connection.exec_driver_sql('CREATE SCHEMA newplatform')
                    connection.exec_driver_sql('CREATE ROLE misdb_gims NOLOGIN')
                    for name in ('newplatform_ddl.sql', 'newplatform_runtime_dml.sql'):
                        connection.exec_driver_sql((ROOT / 'db' / name).read_text(encoding='utf-8'))
                if arguments.workflow_java:
                    from verify_workflow_http import compare_workflow_http
                    compare_workflow_http(engine, root, arguments.workflow_java)
                    return
                bootstrap(engine)
                source_parity(engine)
                ticket_claim(engine)
                external_ticket_http(engine)
                investment_exchange(engine)
                async_knowledge_http(engine)
                text_chat_http(engine)
                pure_workflow_http(engine)
                parallel_workflow_http(engine)
                human_workflow_http(engine)
            finally:
                engine.dispose()
                try:
                    pg(binaries, 'pg_ctl', '-D', data, '-w', '-m', 'fast', 'stop')
                except (RuntimeError, TimeoutExpired) as exc:
                    print(f'Isolated PostgreSQL shutdown failed: {type(exc).__name__}', file=sys.stderr)
            return
        with (root / 'postgres.log').open('wb') as log, Popen(
            [str(binaries / 'postgres'), '-D', str(data), '-h', '127.0.0.1', '-p', str(port),
             '-c', 'unix_socket_directories='], stdout=log, stderr=log,
        ) as process:
            try:
                deadline = monotonic() + 15
                while True:
                    if process.poll() is not None:
                        raise RuntimeError((root / 'postgres.log').read_text(errors='replace'))
                    try:
                        with engine.connect():
                            break
                    except OperationalError:
                        if monotonic() >= deadline:
                            raise
                        sleep(0.2)
                with engine.connect().execution_options(isolation_level='AUTOCOMMIT') as connection:
                    assert Path(connection.exec_driver_sql('SHOW data_directory').scalar_one()).resolve() == data
                    connection.exec_driver_sql('CREATE SCHEMA newplatform')
                    connection.exec_driver_sql('CREATE ROLE misdb_gims NOLOGIN')
                    for name in ('newplatform_ddl.sql', 'newplatform_runtime_dml.sql'):
                        connection.exec_driver_sql((ROOT / 'db' / name).read_text(encoding='utf-8'))
                if arguments.workflow_java:
                    from verify_workflow_http import compare_workflow_http
                    compare_workflow_http(engine, root, arguments.workflow_java)
                    return
                bootstrap(engine)
                source_parity(engine)
                ticket_claim(engine)
                external_ticket_http(engine)
                investment_exchange(engine)
                async_knowledge_http(engine)
                text_chat_http(engine)
                pure_workflow_http(engine)
                parallel_workflow_http(engine)
                human_workflow_http(engine)
            finally:
                engine.dispose()
                if process.poll() is None:
                    try:
                        pg(binaries, 'pg_ctl', '-D', data, '-w', '-m', 'fast', 'stop')
                    except (RuntimeError, TimeoutExpired) as exc:
                        print(f'Isolated PostgreSQL shutdown failed: {type(exc).__name__}', file=sys.stderr)
                        process.terminate()


if __name__ == '__main__':
    main()







































