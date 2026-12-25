import asyncio
from contextlib import contextmanager
from hashlib import sha256
import json
from types import SimpleNamespace
import unittest
from unittest.mock import patch

from fastapi import APIRouter, FastAPI
from fastapi.responses import JSONResponse
from fastapi.testclient import TestClient

from controller.agent_assets import mount_agent_assets
from service.agent_assets import (
    avatar_url,
    open_agent_avatar,
    optimize_agent_prompt,
    validate_agent_config,
)
from service.knowledge_documents import detect_image_mime
from service.local_session import SessionError


PNG_BYTES = b'\x89PNG\r\n\x1a\n' + b'\x00' * 32


class FakeEngine:
    @contextmanager
    def connect(self):
        yield object()

    @contextmanager
    def begin(self):
        yield object()


def make_actor(*, admin=False, capabilities=(), api_key_id=''):
    return {
        'userId': 'user-1',
        'displayName': '测试员',
        'platformAdmin': admin,
        'capabilities': list(capabilities),
        'orgIds': ['org-1'],
        'apiKeyId': api_key_id,
        'requestId': 'req-agent-1',
    }


class AgentAssetsContract(unittest.TestCase):
    def test_avatar_url_and_agent_config_validation(self):
        self.assertEqual(avatar_url('agent-1', {}, 0, 3), '')
        self.assertEqual(
            avatar_url('agent-1', {'avatarFileId': 'file-1'}, 0, 3),
            '/api/agents/agent-1/avatar?publishedVersion=0&revision=3',
        )
        self.assertEqual(
            avatar_url('agent-1', {'avatarFileId': 'file-1'}, 2, 5),
            '/api/agents/agent-1/avatar?publishedVersion=2',
        )
        validate_agent_config({'agentRole': 'MAIN', 'maxSteps': 6, 'timeoutSeconds': 30})
        validate_agent_config({'agentRole': 'SUB'})
        with self.assertRaises(SessionError) as ctx:
            validate_agent_config({'agentRole': 'OTHER'})
        self.assertEqual(ctx.exception.status, 400)
        with self.assertRaises(SessionError) as ctx:
            validate_agent_config({'maxSteps': 0})
        self.assertEqual(ctx.exception.status, 400)

    def test_detect_image_mime_magic_bytes(self):
        self.assertEqual(detect_image_mime(PNG_BYTES), 'image/png')
        self.assertEqual(detect_image_mime(b'\xff\xd8\xff\xe0test'), 'image/jpeg')
        self.assertEqual(detect_image_mime(b'GIF89a...'), 'image/gif')
        self.assertEqual(detect_image_mime(b'RIFF1234WEBPdata'), 'image/webp')
        self.assertIsNone(detect_image_mime(b'<script>alert(1)</script>'))

    def test_open_agent_avatar_draft_and_published_permissions(self):
        engine = FakeEngine()
        actor = make_actor()
        digest = sha256(PNG_BYTES).hexdigest()
        agent_row = {'id': 'agent-1', 'resource_type': 'AGENT', 'draft_id': 'rev-draft'}
        file_row = {
            'id': 'file-1',
            'mime_type': 'image/png',
            'storage_backend': 'database',
            'object_key': 'obj-1',
            'size_bytes': len(PNG_BYTES),
            'sha256': digest,
        }
        content_row = SimpleNamespace(content=PNG_BYTES, size_bytes=len(PNG_BYTES), sha256=digest)

        def fake_snapshots(_db, ids):
            if ids == ['rev-draft']:
                return {'rev-draft': {'config': {'avatarFileId': 'file-1'}}}
            if ids == ['agent-1:1']:
                return {'agent-1:1': {'config': {'avatarFileId': 'file-1'}}}
            if ids == ['agent-1:2']:
                return {'agent-1:2': {'config': {}}}
            return {}

        with patch('service.agent_assets.directory_row', return_value=agent_row), \
             patch('service.agent_assets.snapshots', side_effect=fake_snapshots), \
             patch('service.agent_assets.database_file', return_value=file_row), \
             patch('service.agent_assets.read_content', return_value=content_row), \
             patch('service.model_resources.current_actions', return_value=['USE']):
            # 仅有 USE 权限不能读草稿头像
            with self.assertRaises(SessionError) as ctx:
                open_agent_avatar(engine, actor, 'agent-1', 0)
            self.assertEqual(ctx.exception.status, 403)
            self.assertEqual(ctx.exception.code, 'PERMISSION_DENIED')

            # 仅有 USE 权限可以读已发布版本头像
            raw, mime = open_agent_avatar(engine, actor, 'agent-1', 1)
            self.assertEqual(raw, PNG_BYTES)
            self.assertEqual(mime, 'image/png')

            # 未设置头像的版本返回 404 NO_DATA
            with self.assertRaises(SessionError) as ctx:
                open_agent_avatar(engine, actor, 'agent-1', 2)
            self.assertEqual(ctx.exception.status, 404)
            self.assertEqual(ctx.exception.code, 'NO_DATA')

        # 非智能体资源返回 404 NO_DATA
        with patch('service.agent_assets.directory_row', return_value={'id': 'm-1', 'resource_type': 'MODEL'}):
            with self.assertRaises(SessionError) as ctx:
                open_agent_avatar(engine, actor, 'm-1', 1)
            self.assertEqual(ctx.exception.status, 404)
            self.assertEqual(ctx.exception.code, 'NO_DATA')

    def test_avatar_http_headers_and_negative_version(self):
        app = FastAPI()
        router = APIRouter(prefix='/api')
        actor = make_actor(admin=True)

        def fake_error(_request, exc, protected=False):
            return JSONResponse({'code': exc.code, 'message': exc.message}, status_code=exc.status)

        mount_agent_assets(router, FakeEngine(), lambda _req: actor, fake_error)
        app.include_router(router)
        client = TestClient(app)

        with patch('controller.agent_assets.open_agent_avatar', return_value=(PNG_BYTES, 'image/png')):
            resp = client.get('/api/agents/agent-1/avatar?publishedVersion=1')
            self.assertEqual(resp.status_code, 200)
            self.assertEqual(resp.content, PNG_BYTES)
            self.assertEqual(resp.headers['content-type'], 'image/png')
            self.assertEqual(resp.headers['cache-control'], 'private, no-store')
            self.assertEqual(resp.headers['x-content-type-options'], 'nosniff')
            self.assertEqual(resp.headers['content-security-policy'], "sandbox; default-src 'none'")

        resp_neg = client.get('/api/agents/agent-1/avatar?publishedVersion=-1')
        self.assertEqual(resp_neg.status_code, 400)
        self.assertEqual(resp_neg.json()['code'], 'VALIDATION_FAILED')

    def test_optimize_prompt_success_filters_unauthorized_bindings(self):
        engine = FakeEngine()
        actor = make_actor(capabilities=['RESOURCE_CREATE'])
        captured = {}

        async def mock_model(model_config, payload_text, history):
            captured['model_config'] = model_config
            captured['payload'] = json.loads(payload_text)
            captured['history'] = history
            yield '你是企业客服专家，'
            yield '严格基于知识库回答问题。'

        rows = {
            'model-1': {'id': 'model-1', 'resource_type': 'MODEL', 'published_revision_id': 'model-1:1', 'draft_id': 'd-m1'},
            'kb-ok': {'id': 'kb-ok', 'resource_type': 'KNOWLEDGE', 'published_revision_id': 'kb-ok:1', 'draft_id': 'd-kb1'},
            'kb-deny': {'id': 'kb-deny', 'resource_type': 'KNOWLEDGE', 'published_revision_id': 'kb-deny:1', 'draft_id': 'd-kb2'},
        }
        snaps = {
            'model-1:1': {'name': '通义千问', 'type': 'MODEL', 'config': {'model': 'qwen-plus', 'capabilities': ['CHAT']}},
            'kb-ok:1': {'name': '售后制度库', 'type': 'KNOWLEDGE', 'description': '退换货规则', 'config': {}},
            'kb-deny:1': {'name': '机密库', 'type': 'KNOWLEDGE', 'description': '不可见', 'config': {}},
        }

        def fake_actions(_db, row, _actor, resource_id):
            if resource_id in ('model-1', 'kb-ok'):
                return ['USE']
            return []

        body = {
            'agent': {
                'type': 'AGENT',
                'name': '售后助手',
                'description': '解答订单问题',
                'config': {
                    'modelId': 'model-1',
                    'systemPrompt': '帮我回答订单问题',
                    'replyStyle': '简洁专业',
                    'ignoredField': '不应进入模型输入',
                },
                'explicitBindings': ['kb-ok', 'kb-deny'],
            }
        }

        with patch('service.agent_assets.directory_row', side_effect=lambda _db, rid: rows.get(rid)), \
             patch('service.agent_assets.snapshots', side_effect=lambda _db, ids: {i: snaps[i] for i in ids if i in snaps}), \
             patch('service.model_resources.current_actions', side_effect=fake_actions):
            result = asyncio.run(optimize_agent_prompt(engine, actor, body, mock_model))

        self.assertEqual(result, {'systemPrompt': '你是企业客服专家，严格基于知识库回答问题。'})
        self.assertEqual(captured['payload']['model'], {'name': '通义千问'})
        self.assertNotIn('ignoredField', captured['payload']['config'])
        self.assertEqual(
            captured['payload']['boundResources'],
            [{'type': 'KNOWLEDGE', 'name': '售后制度库', 'description': '退换货规则'}],
        )

    def test_optimize_prompt_validation_and_secret_rejection(self):
        engine = FakeEngine()
        actor = make_actor(admin=True)

        # 非 AGENT 类型返回 422
        with self.assertRaises(SessionError) as ctx:
            asyncio.run(optimize_agent_prompt(engine, actor, {'agent': {'type': 'MODEL'}}, None))
        self.assertEqual(ctx.exception.status, 422)

        # 包含明文密钥返回 400
        with self.assertRaises(SessionError) as ctx:
            asyncio.run(optimize_agent_prompt(
                engine, actor, {'agent': {'type': 'AGENT', 'config': {'apiKey': 'sk-secret'}}}, None
            ))
        self.assertEqual(ctx.exception.status, 400)

        # 缺少 modelId 返回 422
        with self.assertRaises(SessionError) as ctx:
            asyncio.run(optimize_agent_prompt(engine, actor, {'agent': {'type': 'AGENT', 'config': {}}}, None))
        self.assertEqual(ctx.exception.status, 422)

        # 超过 48000 字符返回 422
        model_row = {'id': 'model-1', 'resource_type': 'MODEL', 'published_revision_id': 'model-1:1', 'draft_id': 'd-m1'}
        model_snap = {'model-1:1': {'name': 'M', 'type': 'MODEL', 'config': {'capabilities': ['CHAT']}}}
        with patch('service.agent_assets.directory_row', return_value=model_row), \
             patch('service.agent_assets.snapshots', return_value=model_snap), \
             patch('service.model_resources.current_actions', return_value=['USE']):
            with self.assertRaises(SessionError) as ctx:
                asyncio.run(optimize_agent_prompt(
                    engine,
                    actor,
                    {'agent': {'type': 'AGENT', 'config': {'modelId': 'model-1', 'systemPrompt': 'x' * 50000}}},
                    None,
                ))
            self.assertEqual(ctx.exception.status, 422)

            # 模型未配置返回 503
            with self.assertRaises(SessionError) as ctx:
                asyncio.run(optimize_agent_prompt(
                    engine,
                    actor,
                    {'agent': {'type': 'AGENT', 'config': {'modelId': 'model-1'}}},
                    None,
                ))
            self.assertEqual(ctx.exception.status, 503)

            # 模型返回空字符串报 502 MODEL_OUTPUT_INVALID
            async def empty_model(_cfg, _msg, _hist):
                yield '   '

            with self.assertRaises(SessionError) as ctx:
                asyncio.run(optimize_agent_prompt(
                    engine,
                    actor,
                    {'agent': {'type': 'AGENT', 'config': {'modelId': 'model-1'}}},
                    empty_model,
                ))
            self.assertEqual(ctx.exception.status, 502)
            self.assertEqual(ctx.exception.code, 'MODEL_OUTPUT_INVALID')

    def test_optimize_prompt_permission_boundaries(self):
        engine = FakeEngine()
        no_create_actor = make_actor(capabilities=[])

        with self.assertRaises(SessionError) as ctx:
            asyncio.run(optimize_agent_prompt(
                engine, no_create_actor, {'agent': {'type': 'AGENT', 'config': {'modelId': 'model-1'}}}, None
            ))
        self.assertEqual(ctx.exception.status, 403)
        self.assertEqual(ctx.exception.code, 'PERMISSION_DENIED')


if __name__ == '__main__':
    unittest.main()
