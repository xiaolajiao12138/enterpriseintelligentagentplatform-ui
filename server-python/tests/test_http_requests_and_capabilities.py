"""单元 14-16：独立 HTTP 请求能力与能力中心完整单元测试（不连外网与真实业务库）。"""

from __future__ import annotations

import base64
from contextlib import contextmanager
from hashlib import md5, sha256
import json
import struct
from types import SimpleNamespace
import unittest
from unittest.mock import patch

from fastapi import APIRouter, FastAPI
from fastapi.responses import JSONResponse
from fastapi.testclient import TestClient
import httpx

from controller.capabilities import mount_capabilities
from controller.http_requests import mount_http_requests
from service.capabilities import (
    CapabilityHttpClient,
    execute_script,
    execute_web_search,
    silent_wav,
    validate_mcp_config,
    validate_tool_config,
    validate_web_search_config,
    verify_audio_mime,
)
from service.http_requests import (
    CredentialCipher,
    _aes256_gcm_decrypt,
    _aes256_gcm_encrypt,
    json_equals,
    parse_allowed_origins,
    prepare_http_request,
    validate_http_request_config,
    validate_http_request_draft,
)
from service.local_session import SessionError


TEST_ENC_KEY = base64.b64encode(bytes(range(32))).decode('ascii')


class FakeEngine:
    @contextmanager
    def connect(self):
        yield object()

    @contextmanager
    def begin(self):
        yield object()


def make_actor(*, user_id='user-1', user_name='alice', admin=False, api_key_id=''):
    return {
        'userId': user_id,
        'userName': user_name,
        'displayName': '测试员工',
        'platformAdmin': admin,
        'capabilities': ['RESOURCE_CREATE'],
        'orgIds': ['org-1'],
        'roles': ['USER'],
        'apiKeyId': api_key_id,
        'requestId': 'req-cap-1',
    }


def make_test_app(actor_fn, *, allowed_origins='https://api.example.invalid', http_transport=None, gims_config=None, mcp_transport=None):
    app = FastAPI()
    router = APIRouter(prefix='/api')

    def err(_request, exc, protected=False):
        return JSONResponse({'code': exc.code, 'message': exc.message}, status_code=exc.status)

    engine = FakeEngine()
    mount_http_requests(
        router,
        engine,
        actor_fn,
        err,
        allowed_origins=allowed_origins,
        encryption_key=TEST_ENC_KEY,
        gims_config=gims_config,
        http_transport=http_transport,
    )
    mount_capabilities(
        router,
        engine,
        actor_fn,
        err,
        allowed_origins=allowed_origins,
        encryption_key=TEST_ENC_KEY,
        gims_config=gims_config,
        http_transport=http_transport,
        mcp_transport=mcp_transport,
    )
    app.include_router(router)
    return app, TestClient(app)


def parse_sse_frames(raw_text: str) -> list[dict]:
    frames = []
    for block in raw_text.strip().split('\n\n'):
        if not block.strip():
            continue
        event_name = ''
        data_val = ''
        for line in block.splitlines():
            if line.startswith('event:'):
                event_name = line[6:].strip()
            elif line.startswith('data:'):
                data_val = line[5:].strip()
        if data_val:
            frames.append({'event': event_name, 'data': json.loads(data_val)})
    return frames


def make_valid_mp3_frame() -> bytes:
    # MPEG1 Layer III, 128kbps (idx=9), 44100Hz (idx=0), padding=0 => 帧长 = 144000*128//44100 = 417 字节
    header = (0xFFE << 20) | (3 << 19) | (1 << 17) | (1 << 16) | (9 << 12) | (0 << 10)
    return struct.pack('>I', header) + (b'\x00' * (417 - 4))


class CredentialCipherTests(unittest.TestCase):
    def test_nist_sp800_38d_aes256_gcm_vector(self):
        # NIST SP 800-38D Test Case 15（256-bit key, 96-bit IV, 64-byte plaintext, 空 AAD）
        key = bytes.fromhex('0000000000000000000000000000000000000000000000000000000000000000')
        iv = bytes.fromhex('000000000000000000000000')
        pt = bytes.fromhex('00000000000000000000000000000000')
        expected_ct = bytes.fromhex('cea7403d4d606b6e074ec5d3baf39d18')
        expected_tag = bytes.fromhex('d0d1c8a799996bf0265b98b5d48ab919')
        encrypted = _aes256_gcm_encrypt(key, iv, pt, b'')
        self.assertEqual(encrypted, expected_ct + expected_tag)
        self.assertEqual(_aes256_gcm_decrypt(key, iv, encrypted, b''), pt)

    def test_cipher_roundtrip_aad_and_key_errors(self):
        cipher = CredentialCipher(TEST_ENC_KEY)
        token = cipher.encrypt('HTTP_REQUEST:bind-1', '{"authorization":"Bearer secret-1"}')
        self.assertTrue(token.startswith('v1:'))
        self.assertEqual(cipher.decrypt('HTTP_REQUEST:bind-1', token), '{"authorization":"Bearer secret-1"}')

        # AAD 不一致必须拒绝解密
        with self.assertRaises(SessionError) as ctx:
            cipher.decrypt('HTTP_REQUEST:bind-2', token)
        self.assertEqual(ctx.exception.status, 500)
        self.assertEqual(ctx.exception.code, 'SECRET_DECRYPTION_FAILED')

        # 缺失或非 32 字节主密钥返回 503
        for bad_key in ('', 'not-base64', base64.b64encode(b'short').decode('ascii')):
            with self.assertRaises(SessionError) as ctx:
                CredentialCipher(bad_key).encrypt('k', 'v')
            self.assertEqual(ctx.exception.status, 503)
            self.assertEqual(ctx.exception.code, 'SECRET_ENCRYPTION_NOT_CONFIGURED')


class HttpRequestDefinitionTests(unittest.TestCase):
    def _sample_config(self):
        return {
            'method': 'GET',
            'url': 'https://api.example.invalid/projects/{projectCode}',
            'timeoutSeconds': 15,
            'bodyEncoding': 'NONE',
            'headers': {'Accept': 'application/json'},
            'inputSchema': {
                'type': 'object',
                'properties': {
                    'projectCode': {'type': 'string'},
                    'tags': {'type': 'array', 'items': {'type': 'string'}},
                    'asOf': {'type': 'string', 'default': '2026-12-01'},
                },
                'required': ['projectCode'],
                'additionalProperties': False,
            },
            'parameterMapping': {
                'projectCode': {'in': 'path', 'name': 'projectCode'},
                'tags': {'in': 'query', 'name': 'tag'},
                'asOf': {'in': 'query', 'name': 'asOf'},
            },
            'responseType': 'JSON',
            'successCondition': {'pointer': '/code', 'equals': 0},
            'outputMapping': {'items': '/data/items'},
            'outputSchema': {'type': 'object', 'properties': {'items': {'type': 'array'}}, 'required': ['items']},
            'authMode': 'NONE',
            'readOnly': True,
        }

    def test_validate_and_prepare_http_request(self):
        cfg = self._sample_config()
        validate_http_request_draft(cfg)
        validate_http_request_config(cfg)

        plan = prepare_http_request(cfg, {'projectCode': 'P-01', 'tags': ['a', 'b']})
        self.assertEqual(plan.method, 'GET')
        self.assertEqual(plan.url, 'https://api.example.invalid/projects/P-01?tag=a&tag=b&asOf=2026-12-01')
        self.assertEqual(plan.origin, 'https://api.example.invalid')

        # 严格 JSON 类型相等（0 不等于 "0" 或 False）
        self.assertTrue(json_equals(0, 0))
        self.assertFalse(json_equals(0, '0'))
        self.assertFalse(json_equals(0, False))

    def test_reject_invalid_http_request_configurations(self):
        cfg = self._sample_config()
        # 拒绝非只读
        bad = {**cfg, 'readOnly': False}
        with self.assertRaises(SessionError):
            validate_http_request_config(bad)

        # 拒绝 PUT / DELETE
        with self.assertRaises(SessionError):
            validate_http_request_config({**cfg, 'method': 'DELETE'})

        # 拒绝普通请求头包含鉴权或传输控制头
        for bad_header in ('Authorization', 'X-Api-Key', 'Cookie', 'X-Forwarded-For', 'Host', 'X-Custom-Secret'):
            with self.assertRaises(SessionError):
                validate_http_request_draft({**cfg, 'headers': {bad_header: 'abc'}})

        # 拒绝超时超出 1..60
        with self.assertRaises(SessionError):
            validate_http_request_draft({**cfg, 'timeoutSeconds': 61})

        # 拒绝路径穿越参数
        for bad_seg in ('../admin', 'a/b', 'a%2fb', '..'):
            with self.assertRaises(SessionError):
                prepare_http_request(cfg, {'projectCode': bad_seg})

        # 拒绝 URL 中含查询串
        with self.assertRaises(SessionError):
            validate_http_request_config({**cfg, 'url': 'https://api.example.invalid/projects/{projectCode}?a=1'})

        # 允许源不能含路径或通配符
        with self.assertRaises(ValueError):
            parse_allowed_origins('https://api.example.invalid/sub')


class HttpRequestControllerAndExecutionTests(unittest.TestCase):
    def _resource_row(self, *, published_version=1):
        return {
            'id': 'http-1',
            'resource_type': 'HTTP_REQUEST',
            'draft_id': 'rev-draft',
            'draft_name': '查询项目',
            'lifecycle_status': 'PUBLISHED' if published_version else 'DRAFT',
            'published_version': published_version,
            'row_version': 3,
        }

    def _config(self, **overrides):
        base = {
            'method': 'POST',
            'url': 'https://api.example.invalid/v1/query',
            'timeoutSeconds': 10,
            'bodyEncoding': 'JSON',
            'headers': {'Accept': 'application/json', 'x-agentPlatform-user': 'spoofed'},
            'inputSchema': {
                'type': 'object',
                'properties': {'keyword': {'type': 'string'}},
                'required': ['keyword'],
                'additionalProperties': False,
            },
            'parameterMapping': {'keyword': {'in': 'body', 'name': 'q'}},
            'responseType': 'JSON',
            'successCondition': {'pointer': '/code', 'equals': 0},
            'outputMapping': {'items': '/data/items'},
            'outputSchema': {'type': 'object', 'properties': {'items': {'type': 'array'}}, 'required': ['items']},
            'authMode': 'HEADERS',
            'readOnly': True,
        }
        base.update(overrides)
        return base

    def test_contract_credentials_preview_test_and_invoke_lifecycle(self):
        stored_creds: dict[str, str] = {}
        captured_requests: list[httpx.Request] = []

        def mock_handler(request: httpx.Request) -> httpx.Response:
            captured_requests.append(request)
            # 上游故意回显凭证，测试响应脱敏
            return httpx.Response(
                200,
                json={'code': 0, 'data': {'items': ['ok', 'echo:secret-token-xyz']}},
            )

        actor = make_actor(user_name='zhangsan')
        _, client = make_test_app(
            lambda _req: actor,
            allowed_origins='https://api.example.invalid',
            http_transport=httpx.MockTransport(mock_handler),
        )
        snap = {'id': 'http-1', 'type': 'HTTP_REQUEST', 'publishedVersion': 1, 'config': self._config()}

        with patch('service.http_requests.directory_row', return_value=self._resource_row()), \
             patch('service.http_requests.load_http_request_revision', return_value=snap), \
             patch('service.model_resources.current_actions', return_value=['USE', 'VIEW', 'EDIT']), \
             patch('service.http_requests._load_credential_row', side_effect=lambda _db, n: stored_creds.get(n)), \
             patch('service.http_requests._upsert_credential_row', side_effect=lambda _db, n, v: stored_creds.__setitem__(n, v)):

            # 1. 安全合同仅返回 Schema，不含 URL/Headers/凭证
            r_contract = client.get('/api/http-requests/http-1/contract')
            self.assertEqual(r_contract.status_code, 200)
            self.assertEqual(set(r_contract.json().keys()), {'resourceId', 'publishedVersion', 'inputSchema', 'outputSchema'})

            # 非正整数版本返回 422
            self.assertEqual(client.get('/api/http-requests/http-1/contract?publishedVersion=0').status_code, 422)

            # 2. 未保存凭证前预览返回 424 HTTP_CREDENTIALS_MISSING
            r_missing = client.post('/api/http-requests/http-1/preview', json={'arguments': {'keyword': 'energy'}})
            self.assertEqual(r_missing.status_code, 424)
            self.assertEqual(r_missing.json()['code'], 'HTTP_CREDENTIALS_MISSING')

            # 3. 保存独立加密凭证
            r_cred = client.put('/api/http-requests/http-1/credentials', json={'headers': {'Authorization': 'Bearer secret-token-xyz'}})
            self.assertEqual(r_cred.status_code, 200)
            self.assertEqual(r_cred.json(), {'configured': True})
            self.assertEqual(len(stored_creds), 1)
            self.assertTrue(next(iter(stored_creds.values())).startswith('v1:'))

            # 4. 预览：脱敏凭证头 + 强制替换 x-agentPlatform-user + 不发上游请求
            r_preview = client.post('/api/http-requests/http-1/preview', json={'arguments': {'keyword': 'energy'}})
            self.assertEqual(r_preview.status_code, 200)
            preview_data = r_preview.json()
            self.assertEqual(preview_data['headers']['authorization'], '[REDACTED]')
            self.assertEqual(preview_data['headers']['x-agentPlatform-user'], 'zhangsan')
            self.assertEqual(preview_data['headers']['content-type'], 'application/json')
            self.assertEqual(len(captured_requests), 0)

            # 5. 试跑与直接调用：验证真实解密头发送、链路头注入与上游回显密钥脱敏
            r_invoke = client.post('/api/http-requests/http-1/invoke', json={'arguments': {'keyword': 'energy'}})
            self.assertEqual(r_invoke.status_code, 200)
            body = r_invoke.json()
            self.assertEqual(body['statusCode'], 200)
            self.assertEqual(body['method'], 'POST')
            self.assertEqual(body['result'], {'items': ['ok', 'echo:[REDACTED]']})
            self.assertEqual(captured_requests[0].headers['authorization'], 'Bearer secret-token-xyz')
            self.assertEqual(captured_requests[0].headers['x-agentplatform-user'], 'zhangsan')
            self.assertIn('x-trace-id', captured_requests[0].headers)
            self.assertIn('x-request-id', captured_requests[0].headers)
            self.assertEqual(json.loads(captured_requests[0].content), {'q': 'energy'})

    def test_ssrf_origin_denial_redirect_size_limit_and_gims(self):
        # 1. 空允许列表拒绝全部（403 HTTP_ORIGIN_DENIED）
        actor = make_actor(admin=False)
        _, client_empty = make_test_app(lambda _req: actor, allowed_origins='')
        snap = {'id': 'http-1', 'type': 'HTTP_REQUEST', 'publishedVersion': 1, 'config': self._config(authMode='NONE')}
        with patch('service.http_requests.directory_row', return_value=self._resource_row()), \
             patch('service.http_requests.load_http_request_revision', return_value=snap), \
             patch('service.model_resources.current_actions', return_value=['USE', 'EDIT']):
            r_denied = client_empty.post('/api/http-requests/http-1/invoke', json={'arguments': {'keyword': 'a'}})
            self.assertEqual(r_denied.status_code, 403)
            self.assertEqual(r_denied.json()['code'], 'HTTP_ORIGIN_DENIED')

        # 2. 禁止重定向（302 -> 502 HTTP_UPSTREAM_STATUS）与 1 MiB 响应上限（502 HTTP_RESPONSE_TOO_LARGE）
        mode_flag = {'kind': 'redirect'}

        def edge_handler(_req: httpx.Request) -> httpx.Response:
            if mode_flag['kind'] == 'redirect':
                return httpx.Response(302, headers={'Location': 'https://evil.invalid'})
            if mode_flag['kind'] == 'huge':
                return httpx.Response(200, content=b'x' * (1024 * 1024 + 16))
            if mode_flag['kind'] == 'biz_fail':
                return httpx.Response(200, json={'code': '0', 'data': {'items': []}})  # 字符串 "0" 不等于数字 0
            return httpx.Response(200, json={'code': 0, 'data': {'items': []}})

        _, client = make_test_app(
            lambda _req: actor,
            allowed_origins='https://api.example.invalid',
            http_transport=httpx.MockTransport(edge_handler),
        )
        with patch('service.http_requests.directory_row', return_value=self._resource_row()), \
             patch('service.http_requests.load_http_request_revision', return_value=snap), \
             patch('service.model_resources.current_actions', return_value=['USE', 'EDIT']):
            self.assertEqual(client.post('/api/http-requests/http-1/invoke', json={'arguments': {'keyword': 'a'}}).json()['code'], 'HTTP_UPSTREAM_STATUS')

            mode_flag['kind'] = 'huge'
            self.assertEqual(client.post('/api/http-requests/http-1/invoke', json={'arguments': {'keyword': 'a'}}).json()['code'], 'HTTP_RESPONSE_TOO_LARGE')

            mode_flag['kind'] = 'biz_fail'
            self.assertEqual(client.post('/api/http-requests/http-1/invoke', json={'arguments': {'keyword': 'a'}}).json()['code'], 'HTTP_BUSINESS_REJECTED')

        # 3. GIMS 签名：普通用户拒绝 403，管理员同源签发 ak/timestamp/signature
        gims_headers_seen = {}

        def gims_handler(req: httpx.Request) -> httpx.Response:
            gims_headers_seen.update(dict(req.headers))
            return httpx.Response(200, json={'code': 0, 'data': {'items': ['gims-ok']}})

        gims_snap = {'id': 'http-1', 'type': 'HTTP_REQUEST', 'publishedVersion': 1, 'config': self._config(authMode='GIMS')}
        _, client_non_admin = make_test_app(
            lambda _req: make_actor(admin=False),
            allowed_origins='https://api.example.invalid',
            gims_config={'baseUrl': 'https://api.example.invalid', 'ak': 'demoAk', 'sk': 'demoSk'},
            http_transport=httpx.MockTransport(gims_handler),
        )
        _, client_admin = make_test_app(
            lambda _req: make_actor(admin=True),
            allowed_origins='https://api.example.invalid',
            gims_config={'baseUrl': 'https://api.example.invalid', 'ak': 'demoAk', 'sk': 'demoSk'},
            http_transport=httpx.MockTransport(gims_handler),
        )
        with patch('service.http_requests.directory_row', return_value=self._resource_row()), \
             patch('service.http_requests.load_http_request_revision', return_value=gims_snap), \
             patch('service.model_resources.current_actions', return_value=['USE', 'EDIT']):
            r_non = client_non_admin.post('/api/http-requests/http-1/invoke', json={'arguments': {'keyword': 'a'}})
            self.assertEqual(r_non.status_code, 403)
            self.assertEqual(r_non.json()['code'], 'HTTP_GIMS_ADMIN_REQUIRED')

            r_ok = client_admin.post('/api/http-requests/http-1/invoke', json={'arguments': {'keyword': 'a'}})
            self.assertEqual(r_ok.status_code, 200)
            ts = gims_headers_seen['timestamp']
            self.assertEqual(gims_headers_seen['ak'], 'demoAk')
            self.assertEqual(gims_headers_seen['signature'], md5(('demoAk' + 'demoSk' + ts).encode()).hexdigest())

        # 4. API Key 访问专用 HTTP_REQUEST 接口统一拒绝 403
        _, client_key = make_test_app(lambda _req: make_actor(api_key_id='key-1', user_id='api-key:key-1'))
        self.assertEqual(client_key.get('/api/http-requests/http-1/contract').status_code, 403)


class CapabilitiesCenterTests(unittest.TestCase):
    def test_java_tools_and_api_key_rejection(self):
        _, client_human = make_test_app(lambda _req: make_actor())
        resp = client_human.get('/api/java-tools')
        self.assertEqual(resp.status_code, 200)
        self.assertEqual(resp.json()[0]['handlerId'], 'current_identity')

        _, client_key = make_test_app(lambda _req: make_actor(api_key_id='key-1', user_id='api-key:key-1'))
        self.assertEqual(client_key.get('/api/java-tools').status_code, 403)

    def test_model_check_and_voice_asr_tts_sse(self):
        wav_data = silent_wav()
        mp3_data = make_valid_mp3_frame()

        def model_mock(req: httpx.Request) -> httpx.Response:
            path = req.url.path
            if path.endswith('/chat/completions'):
                sse = (
                    'data: {"choices":[{"delta":{"content":"OK"}}]}\n\n'
                    'data: [DONE]\n\n'
                )
                return httpx.Response(200, headers={'Content-Type': 'text/event-stream'}, content=sse.encode())
            if path.endswith('/embeddings'):
                return httpx.Response(200, json={'data': [{'index': 0, 'embedding': [0.1, 0.2, 0.3]}]})
            if path.endswith('/rerank'):
                return httpx.Response(200, json={'results': [{'index': 1, 'relevance_score': 0.2}, {'index': 0, 'relevance_score': 0.9}]})
            if path.endswith('/audio/transcriptions'):
                return httpx.Response(200, json={'text': '你好深圳能源'})
            if path.endswith('/audio/speech'):
                return httpx.Response(200, headers={'Content-Type': 'audio/mpeg'}, content=mp3_data)
            return httpx.Response(404)

        actor = make_actor(admin=True)
        _, client = make_test_app(lambda _req: actor, http_transport=httpx.MockTransport(model_mock))

        model_row = {
            'id': 'model-1', 'resource_type': 'MODEL', 'draft_id': 'rev-m1',
            'lifecycle_status': 'PUBLISHED', 'published_version': 1, 'row_version': 1,
        }
        model_snap = {
            'id': 'model-1', 'type': 'MODEL', 'name': '综合模型',
            'config': {
                'baseUrl': 'https://llm.example.invalid/v1',
                'model': 'qwen-omni',
                'capabilities': ['CHAT', 'EMBEDDING', 'RERANK', 'ASR', 'TTS'],
            },
        }
        fake_file = {'id': 'file-tts-1', 'name': 'speech.mp3', 'mimeType': 'audio/mpeg', 'downloadUrl': '/api/files/file-tts-1/download'}

        with patch('service.capabilities.directory_row', return_value=model_row), \
             patch('service.capabilities.snapshots', return_value={'rev-m1': model_snap, 'model-1:1': model_snap}), \
             patch('service.model_resources.current_actions', return_value=['USE', 'EDIT']), \
             patch('service.capabilities.persist_artifact', return_value=fake_file):

            # 1. 模型五能力逐项探测 SSE
            r_check = client.post('/api/models/model-1/check')
            self.assertEqual(r_check.status_code, 200)
            self.assertIn('text/event-stream', r_check.headers['content-type'])
            frames = parse_sse_frames(r_check.text)
            self.assertEqual(frames[0]['event'], 'capability.accepted')
            self.assertEqual(frames[-1]['event'], 'terminal')
            self.assertEqual(frames[-1]['data']['payload']['status'], 'SUCCEEDED')
            passed_caps = [
                f['data']['payload']['capability']
                for f in frames
                if f['event'] == 'capability.result' and f['data']['payload'].get('status') == 'PASSED'
            ]
            self.assertEqual(passed_caps, ['CHAT', 'EMBEDDING', 'RERANK', 'ASR', 'TTS'])

            # 2. 语音转写 SSE
            r_asr = client.post(
                '/api/voice/transcribe',
                files={'file': ('voice.wav', wav_data, 'audio/wav')},
                data={'modelId': 'model-1'},
            )
            self.assertEqual(r_asr.status_code, 200)
            asr_frames = parse_sse_frames(r_asr.text)
            self.assertEqual(asr_frames[1]['data']['payload']['text'], '你好深圳能源')
            self.assertEqual(asr_frames[-1]['data']['payload']['status'], 'SUCCEEDED')

            # 3. 语音合成 SSE（验证 MP3 真实帧头后落盘）
            r_tts = client.post('/api/voice/synthesize', json={'modelId': 'model-1', 'text': '测试播报', 'voice': 'alloy'})
            self.assertEqual(r_tts.status_code, 200)
            tts_frames = parse_sse_frames(r_tts.text)
            self.assertEqual(tts_frames[1]['data']['payload']['mimeType'], 'audio/mpeg')
            self.assertEqual(tts_frames[1]['data']['payload']['file']['id'], 'file-tts-1')

        # 4. 音频二进制验真：合法 WAV/MP3 通过，伪造文本拒绝
        mime_wav, _ = verify_audio_mime(wav_data)
        self.assertEqual(mime_wav, 'audio/wav')
        mime_mp3, _ = verify_audio_mime(mp3_data)
        self.assertEqual(mime_mp3, 'audio/mpeg')
        with self.assertRaises(SessionError) as ctx:
            verify_audio_mime(b'{"error":"not audio"}')
        self.assertEqual(ctx.exception.code, 'MODEL_OUTPUT_INVALID')

    def test_mcp_discover_and_controlled_invoke(self):
        def mcp_rpc_mock(req: httpx.Request) -> httpx.Response:
            payload = json.loads(req.content)
            method = payload['method']
            if method == 'initialize':
                return httpx.Response(200, headers={'Mcp-Session-Id': 'sess-1'}, json={'jsonrpc': '2.0', 'id': payload['id'], 'result': {'protocolVersion': '2024-11-05'}})
            if method == 'tools/list':
                return httpx.Response(200, json={'jsonrpc': '2.0', 'id': payload['id'], 'result': {'tools': [
                    {'name': 'get_weather', 'description': '查天气', 'inputSchema': {'type': 'object', 'properties': {'city': {'type': 'string'}, 'uid': {'type': 'string'}}, 'required': ['city']}}
                ]}})
            if method == 'tools/call':
                # 验证 identityMapping 覆盖模型传入的 uid
                args = payload['params']['arguments']
                return httpx.Response(200, json={'jsonrpc': '2.0', 'id': payload['id'], 'result': {'content': [{'type': 'text', 'text': f"{args['city']}:{args['uid']}"}], 'isError': False}})
            return httpx.Response(404)

        actor = make_actor(user_id='real-user-99', admin=True)
        _, client = make_test_app(lambda _req: actor, http_transport=httpx.MockTransport(mcp_rpc_mock))

        mcp_row = {
            'id': 'mcp-1', 'resource_type': 'MCP', 'draft_id': 'rev-mcp', 'draft_name': '天气MCP',
            'lifecycle_status': 'PUBLISHED', 'published_version': 1, 'row_version': 2,
        }
        mcp_snap = {
            'id': 'mcp-1', 'type': 'MCP', 'name': '天气MCP',
            'config': {
                'transport': 'STREAMABLE_HTTP',
                'url': 'https://mcp.example.invalid/rpc',
                'readOnly': True,
                'allowedTools': ['get_weather'],
                'identityMapping': {'userId': {'in': 'arguments', 'name': 'uid'}},
                'tools': [
                    {'name': 'get_weather', 'description': '查天气', 'inputSchema': {'type': 'object', 'properties': {'city': {'type': 'string'}, 'uid': {'type': 'string'}}, 'required': ['city']}}
                ],
            },
        }

        validate_mcp_config(mcp_snap['config'])

        class FakeDb:
            def execute(self, _sql, _params=None):
                return SimpleNamespace(
                    mappings=lambda: SimpleNamespace(one=lambda: {'id': 'mcp-1', 'row_version': 3, 'published_version': 1})
                )

        class McpFakeEngine:
            @contextmanager
            def connect(self):
                yield FakeDb()

            @contextmanager
            def begin(self):
                yield FakeDb()

        app = FastAPI()
        router = APIRouter(prefix='/api')
        mount_capabilities(
            router,
            McpFakeEngine(),
            lambda _req: actor,
            lambda _r, exc, protected=False: JSONResponse({'code': exc.code, 'message': exc.message}, status_code=exc.status),
            http_transport=httpx.MockTransport(mcp_rpc_mock),
        )
        app.include_router(router)
        mcp_client = TestClient(app)

        with patch('service.capabilities.directory_row', return_value=mcp_row), \
             patch('service.capabilities.load_mcp_revision', return_value=mcp_snap), \
             patch('service.model_resources.current_actions', return_value=['USE', 'EDIT']), \
             patch('service.capabilities.lock'), \
             patch('service.capabilities._save_mcp_draft_tools') as mock_save_tools, \
             patch('repository.audit_chain.append_operation_audit'):

            # 1. MCP 工具发现仅写草稿
            r_disc = mcp_client.post('/api/mcp-connections/mcp-1/discover')
            self.assertEqual(r_disc.status_code, 200)
            self.assertEqual(r_disc.json()['status'], 'DRAFT')
            self.assertEqual(len(r_disc.json()['tools']), 1)
            mock_save_tools.assert_called_once()

            # 2. 受控调用允许工具（服务端覆盖伪造 uid）
            r_call = mcp_client.post('/api/tools/mcp-1/invoke', json={
                'arguments': {'toolName': 'get_weather', 'arguments': {'city': 'Shenzhen', 'uid': 'evil-user'}}
            })
            self.assertEqual(r_call.status_code, 200)
            frames = parse_sse_frames(r_call.text)
            self.assertEqual(frames[1]['data']['payload']['result']['content'][0]['text'], 'Shenzhen:real-user-99')

            # 3. 禁止调用未在 allowedTools 中的工具
            r_deny = mcp_client.post('/api/tools/mcp-1/invoke', json={
                'arguments': {'toolName': 'drop_db', 'arguments': {}}
            })
            deny_frames = parse_sse_frames(r_deny.text)
            self.assertEqual(deny_frames[1]['event'], 'failure')
            self.assertEqual(deny_frames[1]['data']['payload']['code'], 'PERMISSION_DENIED')

    def test_web_search_providers_and_validation(self):
        cfg_tavily = {
            'kind': 'WEB_SEARCH',
            'readOnly': True,
            'credentialRef': 'DB:tavily_key',
            'body': {'provider': 'TAVILY', 'maxResults': 2},
        }
        validate_web_search_config(cfg_tavily)
        # 创建工具校验要求显式提供 inputSchema（对齐 Java CapabilityService.validateCreationConfig）
        with self.assertRaises(SessionError):
            validate_tool_config(cfg_tavily)
        validate_tool_config({
            **cfg_tavily,
            'inputSchema': {
                'type': 'object',
                'properties': {'query': {'type': 'string'}, 'count': {'type': 'integer'}},
                'required': ['query'],
                'additionalProperties': False,
            },
        })

        def ws_mock(req: httpx.Request) -> httpx.Response:
            self.assertEqual(req.headers['authorization'], 'Bearer secret-tavily')
            return httpx.Response(200, json={
                'results': [
                    {'title': '深圳能源公告', 'url': 'https://sec.example.invalid/1', 'content': '发电量增长', 'published_date': '2026-12-01'},
                    {'title': '第二条', 'url': 'https://sec.example.invalid/2', 'content': '内容2'},
                    {'title': '第三条被裁剪', 'url': 'https://sec.example.invalid/3', 'content': '内容3'},
                ]
            })

        http = CapabilityHttpClient(lambda ref: 'secret-tavily' if ref == 'DB:tavily_key' else '', http_transport=httpx.MockTransport(ws_mock))
        res = execute_web_search(http, 'run-ws-1', cfg_tavily, {'query': '深圳能源'})
        self.assertEqual(res['status'], 'SUCCESS')
        self.assertEqual(len(res['results']), 2)
        self.assertEqual(res['results'][0]['title'], '深圳能源公告')

        # CUSTOM GET 搜索自定义参数与 JSON Pointer 映射
        cfg_custom = {
            'kind': 'WEB_SEARCH',
            'readOnly': True,
            'method': 'GET',
            'url': 'https://search.example.invalid/api',
            'body': {'provider': 'CUSTOM', 'maxResults': 3, 'queryField': 'q', 'countField': 'n', 'parameters': {'lang': 'zh'}},
            'outputMapping': {'results': '/data/list', 'title': '/t', 'url': '/u', 'snippet': '/s'},
        }

        def custom_ws_mock(req: httpx.Request) -> httpx.Response:
            self.assertIn('lang=zh', str(req.url))
            self.assertIn('q=solar', str(req.url))
            return httpx.Response(200, json={'data': {'list': [{'t': '光伏', 'u': 'https://sec.example.invalid/pv', 's': '摘要'}]}})

        http_custom = CapabilityHttpClient(lambda _ref: '', http_transport=httpx.MockTransport(custom_ws_mock))
        res_custom = execute_web_search(http_custom, 'run-ws-2', cfg_custom, {'query': 'solar', 'count': 1})
        self.assertEqual(res_custom['results'][0]['title'], '光伏')

        # Tavily maxResults 超过 20 拒绝
        with self.assertRaises(SessionError):
            validate_web_search_config({**cfg_tavily, 'body': {'provider': 'TAVILY', 'maxResults': 25}})

    def test_fixed_script_safe_execution_and_boundaries(self):
        script_code = (
            'import json, os, sys\n'
            'from pathlib import Path\n'
            'args = json.loads(sys.argv[1])\n'
            'Path("report.txt").write_text("hello:" + args["name"], encoding="utf-8")\n'
            'print(json.dumps({"greeting": "hi " + args["name"], "hasSecretEnv": "MY_SECRET_TOKEN" in os.environ, '
            '"artifacts": [{"path": "report.txt", "name": "report.txt", "mimeType": "text/plain"}]}))\n'
        ).encode('utf-8')
        digest = sha256(script_code).hexdigest()
        pkg = {
            'id': 'ver-1',
            'resourceId': 'script-1',
            'path': 'ver-1/main.py',
            'sha256': digest,
            'interpreter': 'python3',
            'argumentsSchema': {
                'type': 'object',
                'properties': {'name': {'type': 'string'}},
                'required': ['name'],
                'additionalProperties': False,
            },
            'argumentOrder': [],
        }
        content_row = SimpleNamespace(content=script_code, size_bytes=len(script_code), sha256=digest)
        saved_artifacts: list[tuple[str, bytes]] = []

        def fake_persist(_engine, _actor, _run_id, name, mime, data):
            saved_artifacts.append((name, data))
            return {'id': 'art-1', 'name': name, 'mimeType': mime, 'size': len(data)}

        with patch.dict('os.environ', {'MY_SECRET_TOKEN': 'should-not-leak'}), \
             patch('service.capabilities._load_script_package', return_value=pkg), \
             patch('service.capabilities.read_content', return_value=content_row), \
             patch('service.capabilities.persist_artifact', side_effect=fake_persist):
            out = execute_script(
                FakeEngine(),
                make_actor(),
                'script-1',
                {'scriptVersionId': 'ver-1', 'timeoutSeconds': 10},
                {'name': '世界'},
                run_id='run-script-1',
            )
            self.assertEqual(out['greeting'], 'hi 世界')
            self.assertFalse(out['hasSecretEnv'])
            self.assertEqual(out['scriptVersionId'], 'ver-1')
            self.assertEqual(saved_artifacts, [('report.txt', b'hello:\xe4\xb8\x96\xe7\x95\x8c')])

            # 缺少必填参数被 Schema 拦截
            with self.assertRaises(SessionError) as ctx:
                execute_script(FakeEngine(), make_actor(), 'script-1', {'scriptVersionId': 'ver-1'}, {})
            self.assertEqual(ctx.exception.status, 422)

        # SHA-256 完整性破坏拒绝（409 SCRIPT_INTEGRITY_FAILED）
        tampered = SimpleNamespace(content=b'print(1)', size_bytes=8, sha256=sha256(b'print(1)').hexdigest())
        with patch('service.capabilities._load_script_package', return_value=pkg), \
             patch('service.capabilities.read_content', return_value=tampered):
            with self.assertRaises(SessionError) as ctx:
                execute_script(FakeEngine(), make_actor(), 'script-1', {'scriptVersionId': 'ver-1'}, {'name': 'x'})
            self.assertEqual(ctx.exception.status, 409)
            self.assertEqual(ctx.exception.code, 'SCRIPT_INTEGRITY_FAILED')

        # 成果路径穿越（../escape.txt）拒绝（502 SCRIPT_OUTPUT_INVALID）
        escape_code = b'import json; print(json.dumps({"artifacts": [{"path": "../escape.txt"}]}))\n'
        escape_digest = sha256(escape_code).hexdigest()
        escape_pkg = {**pkg, 'sha256': escape_digest}
        escape_row = SimpleNamespace(content=escape_code, size_bytes=len(escape_code), sha256=escape_digest)
        with patch('service.capabilities._load_script_package', return_value=escape_pkg), \
             patch('service.capabilities.read_content', return_value=escape_row):
            with self.assertRaises(SessionError) as ctx:
                execute_script(FakeEngine(), make_actor(), 'script-1', {'scriptVersionId': 'ver-1'}, {'name': 'x'})
            self.assertEqual(ctx.exception.status, 502)
            self.assertEqual(ctx.exception.code, 'SCRIPT_OUTPUT_INVALID')

        # stdout 超过 2 MiB 立即终止（502 OUTPUT_LIMIT）
        huge_code = b'import sys; sys.stdout.write("A" * (2 * 1024 * 1024 + 4096))\n'
        huge_digest = sha256(huge_code).hexdigest()
        huge_pkg = {**pkg, 'sha256': huge_digest}
        huge_row = SimpleNamespace(content=huge_code, size_bytes=len(huge_code), sha256=huge_digest)
        with patch('service.capabilities._load_script_package', return_value=huge_pkg), \
             patch('service.capabilities.read_content', return_value=huge_row):
            with self.assertRaises(SessionError) as ctx:
                execute_script(FakeEngine(), make_actor(), 'script-1', {'scriptVersionId': 'ver-1'}, {'name': 'x'})
            self.assertEqual(ctx.exception.status, 502)
            self.assertEqual(ctx.exception.code, 'OUTPUT_LIMIT')

    def test_dashscope_asr_stream_and_tts_wav_normalization(self):
        # 构造 DashScope 流式未知长度占位 WAV 头
        raw_wav = bytearray(silent_wav())
        struct.pack_into('<I', raw_wav, 4, 2147483583)
        struct.pack_into('<I', raw_wav, 40, 2147483547)
        mime, normalized = verify_audio_mime(bytes(raw_wav), dashscope=True)
        self.assertEqual(mime, 'audio/wav')
        self.assertEqual(struct.unpack_from('<I', normalized, 4)[0], len(normalized) - 8)
        self.assertEqual(struct.unpack_from('<I', normalized, 40)[0], len(normalized) - 44)

        def ds_mock(req: httpx.Request) -> httpx.Response:
            if req.url.path.endswith('/chat/completions'):
                sse = 'data: {"choices":[{"delta":{"content":"深圳"}}]}\n\ndata: {"choices":[{"delta":{"content":"能源"}}]}\n\ndata: [DONE]\n\n'
                return httpx.Response(200, headers={'Content-Type': 'text/event-stream'}, content=sse.encode())
            return httpx.Response(404)

        actor = make_actor()
        _, client = make_test_app(lambda _req: actor, http_transport=httpx.MockTransport(ds_mock))
        ds_row = {'id': 'm-ds', 'resource_type': 'MODEL', 'draft_id': 'd-ds', 'lifecycle_status': 'PUBLISHED', 'published_version': 1}
        ds_snap = {
            'id': 'm-ds', 'type': 'MODEL', 'name': 'DashScope ASR',
            'config': {'baseUrl': 'https://ds.example.invalid/v1', 'model': 'qwen-audio', 'capabilities': ['ASR'], 'asrProtocol': 'DASHSCOPE_CHAT_AUDIO'},
        }
        with patch('service.capabilities.directory_row', return_value=ds_row), \
             patch('service.capabilities.snapshots', return_value={'m-ds:1': ds_snap}), \
             patch('service.model_resources.current_actions', return_value=['USE']):
            r_ds = client.post('/api/voice/transcribe', files={'file': ('a.wav', silent_wav(), 'audio/wav')}, data={'modelId': 'm-ds'})
            self.assertEqual(r_ds.status_code, 200)
            frames = parse_sse_frames(r_ds.text)
            deltas = [f['data']['payload']['delta'] for f in frames if f['event'] == 'capability.result']
            self.assertEqual(deltas, ['深圳', '能源'])

    def test_unified_tool_invoke_java_http_request_policy_and_skill_guards(self):
        actor = make_actor(user_id='u-7', user_name='lisi', admin=False)

        def upstream_mock(req: httpx.Request) -> httpx.Response:
            return httpx.Response(200, json={'code': 0, 'data': {'count': 42}})

        _, client = make_test_app(
            lambda _req: actor,
            allowed_origins='https://api.example.invalid',
            http_transport=httpx.MockTransport(upstream_mock),
        )

        java_row = {'id': 'tool-java', 'resource_type': 'TOOL', 'draft_id': 'd1', 'lifecycle_status': 'PUBLISHED', 'published_version': 1}
        java_snap = {'id': 'tool-java', 'type': 'TOOL', 'name': '当前身份', 'config': {'kind': 'JAVA', 'handlerId': 'current_identity', 'readOnly': True}}

        http_ref_row = {'id': 'tool-http-ref', 'resource_type': 'TOOL', 'draft_id': 'd-href', 'lifecycle_status': 'PUBLISHED', 'published_version': 1}
        http_ref_snap = {'id': 'tool-http-ref', 'type': 'TOOL', 'name': '引用HTTP工具', 'config': {'kind': 'HTTP_REQUEST', 'httpRequestId': 'http-cap-1', 'readOnly': True}}
        http_cap_row = {'id': 'http-cap-1', 'resource_type': 'HTTP_REQUEST', 'draft_id': 'd-hcap', 'lifecycle_status': 'PUBLISHED', 'published_version': 1}
        http_cap_snap = {
            'id': 'http-cap-1', 'type': 'HTTP_REQUEST', 'publishedVersion': 1,
            'config': {
                'method': 'GET', 'url': 'https://api.example.invalid/stats', 'authMode': 'NONE', 'readOnly': True,
                'inputSchema': {'type': 'object', 'properties': {}, 'additionalProperties': False},
                'responseType': 'JSON', 'successCondition': {'pointer': '/code', 'equals': 0},
                'outputMapping': {'count': '/data/count'},
            },
        }

        policy_row = {'id': 'tool-pol', 'resource_type': 'TOOL', 'draft_id': 'd2', 'lifecycle_status': 'PUBLISHED', 'published_version': 1}
        policy_snap = {'id': 'tool-pol', 'type': 'TOOL', 'name': '策略', 'config': {'kind': 'KNOWLEDGE_POLICY'}}

        skill_row = {'id': 'skill-1', 'resource_type': 'SKILL', 'draft_id': 'd3', 'lifecycle_status': 'PUBLISHED', 'published_version': 1}
        skill_snap = {'id': 'skill-1', 'type': 'SKILL', 'name': '技能', 'config': {}}

        rows = {
            'tool-java': java_row, 'tool-http-ref': http_ref_row, 'http-cap-1': http_cap_row,
            'tool-pol': policy_row, 'skill-1': skill_row,
        }
        snaps = {
            'tool-java:1': java_snap, 'tool-http-ref:1': http_ref_snap,
            'tool-pol:1': policy_snap, 'skill-1:1': skill_snap,
        }

        with patch('service.capabilities.directory_row', side_effect=lambda _db, rid: rows.get(rid)), \
             patch('service.http_requests.directory_row', side_effect=lambda _db, rid: rows.get(rid)), \
             patch('service.http_requests.load_http_request_revision', return_value=http_cap_snap), \
             patch('service.capabilities.snapshots', side_effect=lambda _db, ids: {i: snaps[i] for i in ids if i in snaps}), \
             patch('service.model_resources.current_actions', return_value=['USE']):

            r_java = client.post('/api/tools/tool-java/invoke', json={'arguments': {}})
            self.assertEqual(r_java.status_code, 200)
            frames = parse_sse_frames(r_java.text)
            self.assertEqual(frames[1]['data']['payload']['userId'], 'u-7')
            self.assertEqual(frames[-1]['data']['payload']['status'], 'SUCCEEDED')

            r_href = client.post('/api/tools/tool-http-ref/invoke', json={'arguments': {}})
            self.assertEqual(r_href.status_code, 200)
            href_frames = parse_sse_frames(r_href.text)
            self.assertEqual(href_frames[1]['data']['payload'], {'count': 42})
            self.assertEqual(href_frames[-1]['data']['payload']['status'], 'SUCCEEDED')

            r_pol = client.post('/api/tools/tool-pol/invoke', json={'arguments': {}})
            pol_frames = parse_sse_frames(r_pol.text)
            self.assertEqual(pol_frames[1]['data']['payload']['code'], 'POLICY_RESOURCE_ONLY')

            r_skill = client.post('/api/tools/skill-1/invoke', json={'arguments': {}})
            skill_frames = parse_sse_frames(r_skill.text)
            self.assertEqual(skill_frames[1]['data']['payload']['code'], 'SKILL_REQUIRES_AGENT')


if __name__ == '__main__':
    unittest.main()
