"""身份令牌、用户权限诊断、凭证管理与资源访问来源 5 条接口单元测试。"""

from __future__ import annotations

import base64
from contextlib import contextmanager
from hashlib import sha256
from types import SimpleNamespace
import unittest
from unittest.mock import patch

from fastapi import APIRouter, FastAPI
from fastapi.responses import JSONResponse
from fastapi.testclient import TestClient

from controller.identity_resource_extras import mount_identity_resource_extras
from service.http_requests import CredentialCipher
from service.local_session import SessionError


TEST_ENC_KEY = base64.b64encode(bytes(range(32))).decode('ascii')


class RecordingDb:
    def __init__(self, *, scalar_list=()):
        self.executed: list[tuple[str, dict]] = []
        self._scalar_list = list(scalar_list)

    def execute(self, sql, params=None):
        self.executed.append((str(sql), dict(params or {})))
        return SimpleNamespace(
            scalars=lambda: SimpleNamespace(all=lambda: list(self._scalar_list)),
        )


class FakeEngine:
    def __init__(self, db=None):
        self.db = db if db is not None else RecordingDb()

    @contextmanager
    def connect(self):
        yield self.db

    @contextmanager
    def begin(self):
        yield self.db


def make_actor(*, user_id='user-1', admin=False, capabilities=(), org_ids=('org-1',), api_key_id=''):
    return {
        'userId': user_id,
        'displayName': '测试用户',
        'platformAdmin': admin,
        'capabilities': list(capabilities),
        'orgIds': list(org_ids),
        'roles': ['ADMIN'] if admin else ['USER'],
        'apiKeyId': api_key_id,
        'requestId': 'req-extra-1',
    }


def make_client(engine, actor_fn, *, encryption_key=TEST_ENC_KEY):
    app = FastAPI()
    router = APIRouter(prefix='/api')

    def err(_req, exc, protected=False):
        return JSONResponse({'code': exc.code, 'message': exc.message}, status_code=exc.status)

    mount_identity_resource_extras(router, engine, actor_fn, err, encryption_key=encryption_key)
    app.include_router(router)
    return TestClient(app)


class IdentityResourceExtrasTests(unittest.TestCase):
    def test_post_auth_tokens_human_and_api_key_denied(self):
        db = RecordingDb()
        engine = FakeEngine(db)
        client = make_client(engine, lambda _r: make_actor(user_id='u-10'))

        resp = client.post('/api/auth/tokens', json={'name': 'CI调用'})
        self.assertEqual(resp.status_code, 200)
        self.assertEqual(resp.headers.get('cache-control'), 'no-store')
        data = resp.json()
        self.assertEqual(data['expiresInDays'], 30)
        self.assertEqual(data['id'], sha256(data['token'].encode('utf-8')).hexdigest())
        self.assertEqual(len(db.executed), 1)
        sql, params = db.executed[0]
        self.assertIn('iam_login_session', sql)
        self.assertEqual(params['user_id'], 'u-10')
        self.assertEqual(params['name'], 'CI调用')
        self.assertEqual(params['id'], data['id'])

        # 省略请求体时默认名称为「应用调用」
        resp_default = client.post('/api/auth/tokens')
        self.assertEqual(resp_default.status_code, 200)
        self.assertEqual(db.executed[1][1]['name'], '应用调用')

        # 非字符串 name 返回 400
        self.assertEqual(client.post('/api/auth/tokens', json={'name': 123}).status_code, 400)

        # API Key 禁止签发登录令牌（403 PERMISSION_DENIED）
        key_client = make_client(engine, lambda _r: make_actor(user_id='api-key:k1', api_key_id='k1'))
        r_deny = key_client.post('/api/auth/tokens', json={'name': 'bad'})
        self.assertEqual(r_deny.status_code, 403)
        self.assertEqual(r_deny.json()['code'], 'PERMISSION_DENIED')

    def test_credentials_list_and_save_admin_only_and_encrypted(self):
        saved_store: dict[str, str] = {}
        db = RecordingDb(scalar_list=['dashscope_key', 'tavily_key'])
        engine = FakeEngine(db)
        admin_client = make_client(engine, lambda _r: make_actor(admin=True))
        user_client = make_client(engine, lambda _r: make_actor(admin=False))
        key_client = make_client(engine, lambda _r: make_actor(admin=True, user_id='api-key:k1', api_key_id='k1'))

        # GET /api/credentials 只返回名称列表，非管理员与 API Key 均拒绝 403
        r_list = admin_client.get('/api/credentials')
        self.assertEqual(r_list.status_code, 200)
        self.assertEqual(r_list.json(), ['dashscope_key', 'tavily_key'])
        self.assertEqual(user_client.get('/api/credentials').status_code, 403)
        self.assertEqual(key_client.get('/api/credentials').status_code, 403)

        # POST /api/credentials 加密存储（AAD 为凭证名），响应不回显值，审计不记明文
        audit_calls: list[tuple] = []

        def fake_audit(_eng, _actor, action, target, exc):
            audit_calls.append((action, target, exc))

        with patch('service.identity_resource_extras._upsert_credential_row', side_effect=lambda _d, k, v: saved_store.__setitem__(k, v)), \
             patch('service.identity_resource_extras.audit', side_effect=fake_audit):
            r_save = admin_client.post('/api/credentials', json={'name': 'my.api_key-1', 'value': 'sk-live-secret-999'})
            self.assertEqual(r_save.status_code, 200)
            self.assertEqual(r_save.headers.get('cache-control'), 'no-store')
            self.assertEqual(r_save.json(), {'credentialRef': 'DB:my.api_key-1', 'saved': True})
            self.assertNotIn('sk-live-secret-999', r_save.text)
            ciphertext = saved_store['my.api_key-1']
            self.assertTrue(ciphertext.startswith('v1:'))
            self.assertNotIn('sk-live-secret-999', ciphertext)
            # 确认可用 CredentialCipher + AAD 正常解回原值
            self.assertEqual(CredentialCipher(TEST_ENC_KEY).decrypt('my.api_key-1', ciphertext), 'sk-live-secret-999')
            self.assertEqual(audit_calls[-1][0], 'CREDENTIAL_SAVED')
            self.assertEqual(audit_calls[-1][1], ('CREDENTIAL', 'my.api_key-1', None))
            self.assertIsNone(audit_calls[-1][2])

            # 非法名称或空值返回 400
            for bad_body in ({'name': 'bad/name', 'value': 'v'}, {'name': 'ok', 'value': '   '}, {'name': '', 'value': 'v'}):
                self.assertEqual(admin_client.post('/api/credentials', json=bad_body).status_code, 400)

            # 普通用户与 API Key 拒绝 403
            self.assertEqual(user_client.post('/api/credentials', json={'name': 'ok', 'value': 'v'}).status_code, 403)
            self.assertEqual(key_client.post('/api/credentials', json={'name': 'ok', 'value': 'v'}).status_code, 403)

    def test_get_resource_access_sources_union_disabled_and_api_key(self):
        engine = FakeEngine()
        admin_actor = make_actor(user_id='u-owner', admin=True)
        client = make_client(engine, lambda _r: admin_actor)

        row_disabled = {
            'id': 'res-1',
            'owner_principal_id': 'u-owner',
            'lifecycle_status': 'DISABLED',
            'draft_name': '停用模型',
        }
        bundle_sources = [{
            'id': 'g-1', 'bundleId': 'b-1', 'type': 'DIRECT_BUNDLE', 'roleId': '', 'roleName': '',
            'bundleName': '默认包', 'subjectType': 'USER', 'subjectId': 'u-owner', 'orgScope': 'SELF',
            'grantedBy': 'star', 'actions': ['USE', 'VIEW'],
        }]

        with patch('service.identity_resource_extras.directory_row', return_value=row_disabled), \
             patch('service.model_resources.current_actions', return_value=['VIEW', 'EDIT', 'PUBLISH', 'ASSIGN']), \
             patch('service.identity_resource_extras._matching_bundle_sources', return_value=bundle_sources):
            resp = client.get('/api/resources/res-1/access')
            self.assertEqual(resp.status_code, 200)
            body = resp.json()
            self.assertEqual(body['resourceId'], 'res-1')
            self.assertNotIn('USE', body['actions'])
            types = [s['type'] for s in body['sources']]
            self.assertEqual(types, ['PLATFORM_ROLE', 'CREATOR', 'DIRECT_BUNDLE'])
            # 停用资源的全部来源均过滤掉 USE
            for src in body['sources']:
                self.assertNotIn('USE', src['actions'])

        # 无任何权限返回 403，资源不存在返回 404
        with patch('service.identity_resource_extras.directory_row', return_value=row_disabled), \
             patch('service.model_resources.current_actions', return_value=[]):
            self.assertEqual(client.get('/api/resources/res-1/access').status_code, 403)
        with patch('service.identity_resource_extras.directory_row', return_value=None):
            self.assertEqual(client.get('/api/resources/missing/access').status_code, 404)

        # API Key 仅返回绑定的 API_KEY_BUNDLE 来源且仅含 USE
        key_client = make_client(engine, lambda _r: make_actor(user_id='api-key:k1', api_key_id='k1'))
        row_pub = {'id': 'res-2', 'owner_principal_id': 'star', 'lifecycle_status': 'PUBLISHED', 'draft_name': '公开模型'}
        with patch('service.identity_resource_extras.directory_row', return_value=row_pub), \
             patch('service.model_resources.current_actions', return_value=['USE']), \
             patch('service.identity_resource_extras._key_bundle_ids_for_resource', return_value=['bundle-a', 'bundle-b']):
            r_key = key_client.get('/api/resources/res-2/access')
            self.assertEqual(r_key.status_code, 200)
            self.assertEqual(r_key.json()['sources'], [
                {'type': 'API_KEY_BUNDLE', 'bundleId': 'bundle-a', 'actions': ['USE']},
                {'type': 'API_KEY_BUNDLE', 'bundleId': 'bundle-b', 'actions': ['USE']},
            ])

    def test_get_identity_user_access_scope_and_assign_intersection(self):
        engine = FakeEngine()
        # 1. API Key 与缺少 AUTHORIZATION_ASSIGN 均拒绝 403
        key_client = make_client(engine, lambda _r: make_actor(user_id='api-key:k1', api_key_id='k1'))
        self.assertEqual(key_client.get('/api/identity/users/u-target/access').status_code, 403)

        no_cap_client = make_client(engine, lambda _r: make_actor(capabilities=[]))
        self.assertEqual(no_cap_client.get('/api/identity/users/u-target/access').status_code, 403)

        # 2. 组织管理者：不在其管理组织范围内拒绝 403
        mgr_actor = make_actor(user_id='u-mgr', admin=False, capabilities=['AUTHORIZATION_ASSIGN'], org_ids=['org-1'])
        mgr_client = make_client(engine, lambda _r: mgr_actor)
        with patch('service.identity_resource_extras.manages', return_value=False):
            r_out = mgr_client.get('/api/identity/users/u-other/access')
            self.assertEqual(r_out.status_code, 403)

        # 3. 组织管理者：仅返回自己拥有 ASSIGN 权限的资源交集，limitedToManageableResources=True
        target_actor = make_actor(user_id='u-target', admin=False, org_ids=['org-1'])
        rows_map = {
            'r-managed': {'id': 'r-managed', 'owner_principal_id': 'star', 'lifecycle_status': 'PUBLISHED', 'draft_name': '可管理资源'},
            'r-unmanaged': {'id': 'r-unmanaged', 'owner_principal_id': 'star', 'lifecycle_status': 'PUBLISHED', 'draft_name': '他人资源'},
        }

        def fake_accessible(_db, who, action):
            if who['userId'] == 'u-target' and action == 'USE':
                return ['r-managed', 'r-unmanaged']
            if who['userId'] == 'u-mgr' and action == 'ASSIGN':
                return ['r-managed']
            return []

        with patch('service.identity_resource_extras.manages', return_value=True), \
             patch('service.identity_resource_extras._load_target_actor', return_value=target_actor), \
             patch('service.identity_resource_extras._accessible_resource_ids', side_effect=fake_accessible), \
             patch('service.identity_resource_extras.directory_row', side_effect=lambda _db, rid: rows_map.get(rid)), \
             patch('service.model_resources.current_actions', return_value=['USE']), \
             patch('service.identity_resource_extras._matching_bundle_sources', return_value=[]):
            r_mgr = mgr_client.get('/api/identity/users/u-target/access')
            self.assertEqual(r_mgr.status_code, 200)
            payload = r_mgr.json()
            self.assertEqual(payload['userId'], 'u-target')
            self.assertTrue(payload['limitedToManageableResources'])
            self.assertEqual([item['id'] for item in payload['resources']], ['r-managed'])
            self.assertEqual(payload['resources'][0]['name'], '可管理资源')

        # 4. 平台管理员不受 ASSIGN 限制，limitedToManageableResources=False
        admin_client = make_client(engine, lambda _r: make_actor(user_id='star', admin=True))
        with patch('service.identity_resource_extras.manages', return_value=True), \
             patch('service.identity_resource_extras._load_target_actor', return_value=target_actor), \
             patch('service.identity_resource_extras._accessible_resource_ids', side_effect=fake_accessible), \
             patch('service.identity_resource_extras.directory_row', side_effect=lambda _db, rid: rows_map.get(rid)), \
             patch('service.model_resources.current_actions', return_value=['USE']), \
             patch('service.identity_resource_extras._matching_bundle_sources', return_value=[]):
            r_admin = admin_client.get('/api/identity/users/u-target/access')
            self.assertEqual(r_admin.status_code, 200)
            self.assertFalse(r_admin.json()['limitedToManageableResources'])
            self.assertEqual([item['id'] for item in r_admin.json()['resources']], ['r-managed', 'r-unmanaged'])


if __name__ == '__main__':
    unittest.main()
