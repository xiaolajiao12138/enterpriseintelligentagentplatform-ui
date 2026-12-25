"""隔离 PostgreSQL + 标准启动（start.ps1）+ 原 Vue 代理 + 回环模拟模型/嵌入端到端验收脚本。

覆盖《Python 后端迁移修复清单》全部三项修复：
1. 标准启动（server-python/start.ps1）自动装配默认文本模型适配器，通过原 Vue 代理调用已发布 MODEL/AGENT，
   验证加密凭证解析、SSE 增量、终态、历史持久化及未配置/上游故障终态。
2. 对齐聊天参数 debug 与 projectId：普通聊天、有权/无权调试、有权/无权选项目、同 clientRequestId 重放与冲突。
3. AgentScope 2.0 驱动已发布 AGENT 多步对话 + 已授权只读工具调用 + 取消 + 上游失败；
   LangChain OpenAIEmbeddings 驱动知识库文档入库、索引、检索与换版可见性。
"""
import argparse
import base64
from hashlib import sha256
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys
from tempfile import TemporaryDirectory
import threading
from time import monotonic, sleep

import httpx
from sqlalchemy import create_engine, text
from sqlalchemy.engine import URL

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'scripts/verification'))
sys.path.insert(0, str(ROOT / 'server-python'))

from verify_navigation_sql import pg  # noqa: E402
from verify_workflow_http import free_port, parse_frames, ready  # noqa: E402
from service.http_requests import CredentialCipher  # noqa: E402
from service.knowledge_documents import mutate_document, upload_plain_file  # noqa: E402
from service.langchain_embeddings import LangChainVectorIndexAdapter, create_langchain_embeddings  # noqa: E402
from service.local_knowledge_index import process_local_job, vector_search_response  # noqa: E402


def kill_tree(proc: subprocess.Popen) -> None:
    if proc.poll() is not None:
        return
    if sys.platform == 'win32':
        subprocess.run(['taskkill', '/F', '/T', '/PID', str(proc.pid)],
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=False)
    else:
        proc.terminate()
    try:
        proc.wait(timeout=10)
    except subprocess.TimeoutExpired:
        proc.kill()
        proc.wait(timeout=5)


def wait_http(url: str, child: subprocess.Popen, root: Path, name: str, timeout: float = 45.0) -> None:
    deadline = monotonic() + timeout
    with httpx.Client(timeout=5, trust_env=False) as client:
        while monotonic() < deadline:
            if child.poll() is not None:
                log = (root / f'{name}.log').read_text(encoding='utf-8', errors='replace')
                raise RuntimeError(f'{name} exited early:\n{log}')
            try:
                if client.get(url).status_code == 200:
                    return
            except httpx.HTTPError:
                pass
            sleep(0.2)
    log = (root / f'{name}.log').read_text(encoding='utf-8', errors='replace')
    raise RuntimeError(f'{name} startup timeout:\n{log}')


class MockUpstreamState:
    """记录回环模拟上游收到的请求，便于断言凭证、提示词、工具回传与嵌入调用。"""

    def __init__(self, expected_token: str) -> None:
        self.expected_token = expected_token
        self.chat_requests: list[dict] = []
        self.tool_requests: list[str] = []
        self.embedding_requests: list[dict] = []


def start_mock_upstream(expected_token: str) -> tuple[ThreadingHTTPServer, int, MockUpstreamState]:
    state = MockUpstreamState(expected_token)

    def deterministic_vector(text_val: str) -> list[float]:
        # 确定性 4 维向量：按关键词映射到正交方向，用于验证检索与换版可见性
        lower = text_val.lower()
        v0 = 1.0 if ('光伏' in text_val or 'solar' in lower) else 0.05
        v1 = 1.0 if ('风电' in text_val or 'wind' in lower) else 0.05
        v2 = 1.0 if ('储能' in text_val or 'battery' in lower) else 0.05
        v3 = 1.0 if ('核电' in text_val or 'nuclear' in lower) else 0.05
        return [v0, v1, v2, v3]

    class Handler(BaseHTTPRequestHandler):
        protocol_version = 'HTTP/1.1'

        def log_message(self, _format, *_args):
            return

        def _send_json(self, code: int, payload: dict) -> None:
            raw = json.dumps(payload, ensure_ascii=False).encode('utf-8')
            self.send_response(code)
            self.send_header('Content-Type', 'application/json; charset=utf-8')
            self.send_header('Content-Length', str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def do_GET(self):
            if self.path.startswith('/tools/power-status'):
                state.tool_requests.append(self.path)
                self._send_json(200, {'site': '深圳合成光伏站', 'outputMwh': 256.8, 'status': 'NORMAL'})
                return
            self._send_json(404, {'error': 'not_found'})

        def do_POST(self):
            length = int(self.headers.get('Content-Length', '0') or '0')
            body = json.loads(self.rfile.read(length).decode('utf-8')) if length > 0 else {}

            if self.path == '/v1/embeddings':
                state.embedding_requests.append({
                    'model': body.get('model'),
                    'input': body.get('input'),
                    'auth': self.headers.get('Authorization', ''),
                })
                if body.get('model') == 'embed-fail':
                    self._send_json(500, {'error': {'message': 'synthetic embedding failure'}})
                    return
                inputs = body.get('input', [])
                if isinstance(inputs, str):
                    inputs = [inputs]
                data = []
                for idx, item in enumerate(inputs):
                    vec = deterministic_vector(str(item))
                    if body.get('model') == 'embed-wrong-dim':
                        vec = vec[:2]
                    data.append({'object': 'embedding', 'index': idx, 'embedding': vec})
                self._send_json(200, {'object': 'list', 'model': body.get('model'), 'data': data})
                return

            if self.path == '/v1/chat/completions':
                auth = self.headers.get('Authorization', '')
                state.chat_requests.append({
                    'model': body.get('model'),
                    'auth': auth,
                    'messages': body.get('messages', []),
                    'tools': body.get('tools', []),
                })
                model = str(body.get('model') or '')
                if model == 'mock-fail-502':
                    self._send_json(502, {'error': {'message': 'synthetic upstream 502'}})
                    return
                if auth and auth != f'Bearer {state.expected_token}':
                    self._send_json(401, {'error': {'message': 'invalid token'}})
                    return

                messages = body.get('messages') or []
                tools = body.get('tools') or []
                last_user = ''
                system_prompt = ''
                has_tool_result = False
                tool_result_text = ''
                for m in messages:
                    role = m.get('role')
                    if role == 'system':
                        system_prompt = str(m.get('content') or '')
                    elif role == 'user':
                        last_user = str(m.get('content') or '')
                    elif role == 'tool':
                        has_tool_result = True
                        tool_result_text = str(m.get('content') or '')

                # 取消测试：慢速流式输出，等待外部取消
                if '触发慢速取消' in last_user:
                    self.send_response(200)
                    self.send_header('Content-Type', 'text/event-stream; charset=utf-8')
                    self.send_header('Cache-Control', 'no-cache')
                    self.send_header('Connection', 'close')
                    self.end_headers()
                    try:
                        first = 'data: ' + json.dumps({'choices': [{'delta': {'content': '开始处理中...'}}]}, ensure_ascii=False) + '\n\n'
                        self.wfile.write(first.encode('utf-8'))
                        self.wfile.flush()
                        for idx in range(25):
                            sleep(0.15)
                            chunk = 'data: ' + json.dumps({'choices': [{'delta': {'content': f'分片{idx}'}}]}, ensure_ascii=False) + '\n\n'
                            self.wfile.write(chunk.encode('utf-8'))
                            self.wfile.flush()
                        self.wfile.write(b'data: [DONE]\n\n')
                        self.wfile.flush()
                    except OSError:
                        pass
                    return

                # 失败测试：按输入触发上游 502
                if '触发上游故障' in last_user:
                    self._send_json(502, {'error': {'message': 'upstream runtime error'}})
                    return

                # AgentScope 多步工具调用：第 1 轮返回 tool_calls，第 2 轮根据 tool 结果回复
                if tools and not has_tool_result and '查询发电量' in last_user:
                    tool_name = tools[0]['function']['name']
                    frames = [
                        {'choices': [{'delta': {'reasoning_content': '需要调用只读发电量工具核查数据。'}}]},
                        {'choices': [{'delta': {'tool_calls': [{
                            'index': 0,
                            'id': 'call_power_01',
                            'type': 'function',
                            'function': {'name': tool_name, 'arguments': '{}'},
                        }]}}]},
                        {'usage': {'prompt_tokens': 18, 'completion_tokens': 10, 'total_tokens': 28}},
                    ]
                elif has_tool_result:
                    reply = f'已通过工具核验：256.8MWh（工具结果长度={len(tool_result_text)}）'
                    frames = [
                        {'choices': [{'delta': {'content': reply[:10]}}]},
                        {'choices': [{'delta': {'content': reply[10:]}}]},
                        {'usage': {'prompt_tokens': 30, 'completion_tokens': 16, 'total_tokens': 46}},
                    ]
                else:
                    tag = '[草稿模式]' if '草稿提示词标记' in system_prompt else '[正式模式]'
                    reply = f'{tag}模型={model}：收到「{last_user}」'
                    frames = [
                        {'choices': [{'delta': {'reasoning_content': '正在组织回复'}}]},
                        {'choices': [{'delta': {'content': reply[:12]}}]},
                        {'choices': [{'delta': {'content': reply[12:]}}]},
                        {'usage': {'prompt_tokens': 15, 'completion_tokens': 12, 'total_tokens': 27}},
                    ]

                payload_lines = [f'data: {json.dumps(f, ensure_ascii=False)}\n\n' for f in frames]
                payload_lines.append('data: [DONE]\n\n')
                raw = ''.join(payload_lines).encode('utf-8')
                self.send_response(200)
                self.send_header('Content-Type', 'text/event-stream; charset=utf-8')
                self.send_header('Content-Length', str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)
                return

            self._send_json(404, {'error': 'unknown_path'})

    port = free_port()
    server = ThreadingHTTPServer(('127.0.0.1', port), Handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    return server, port, state


def seed_employee_and_bundle(engine, resource_ids: list[str]) -> str:
    """创建普通员工账号和浏览器会话，并授予指定资源的 USE 权限（无 EDIT 权限）。"""
    token = secrets.token_urlsafe(32)
    with engine.begin() as db:
        db.execute(text("""
            INSERT INTO newplatform.iam_principal (id, principal_type, created_at, updated_at)
            VALUES ('e2e-employee', 'USER', now(), now())
            ON CONFLICT (id) DO NOTHING
        """))
        db.execute(text("""
            INSERT INTO newplatform.iam_user (id, display_name, enabled, profile_synced_at, created_at, updated_at)
            VALUES ('e2e-employee', '合成员工', TRUE, now(), now(), now())
            ON CONFLICT (id) DO NOTHING
        """))
        db.execute(text("""
            INSERT INTO newplatform.iam_login_session (id, user_id, session_kind, expires_at, created_at, updated_at)
            VALUES (:digest, 'e2e-employee', 'BROWSER', now() + interval '1 hour', now(), now())
        """), {'digest': sha256(token.encode()).hexdigest()})
        db.execute(text("""
            INSERT INTO newplatform.auth_resource_bundle
              (id, name, description, created_by, business_updated_at, created_at, updated_at)
            VALUES ('e2e-use-bundle', '合成员工使用包', '仅授予 USE 权限', 'star', now(), now(), now())
        """))
        for idx, rid in enumerate(resource_ids):
            db.execute(text("""
                INSERT INTO newplatform.auth_bundle_item
                  (bundle_id, resource_id, ordinal, snapshot_member, created_at, updated_at)
                VALUES ('e2e-use-bundle', :rid, :ord, TRUE, now(), now())
            """), {'rid': rid, 'ord': idx})
        db.execute(text("""
            INSERT INTO newplatform.auth_bundle_grant
              (id, bundle_id, subject_type, subject_user_id, org_scope, granted_by, granted_at, created_at, updated_at)
            VALUES ('e2e-use-grant', 'e2e-use-bundle', 'USER', 'e2e-employee', 'SELF', 'star', now(), now(), now())
        """))
        db.execute(text("""
            INSERT INTO newplatform.auth_bundle_grant_action
              (grant_id, action_code, ordinal, snapshot_member, created_at, updated_at)
            VALUES ('e2e-use-grant', 'USE', 0, TRUE, now(), now())
        """))
    return token


def verify_langchain_embeddings_and_reversion(engine, mock_port: int, mock_state: MockUpstreamState) -> None:
    """验收任务 3b：通过 LangChain OpenAIEmbeddings 完成文档入库、索引、检索与换版可见性。"""
    actor = {
        'userId': 'star',
        'displayName': 'Star',
        'platformAdmin': True,
        'orgIds': [],
        'apiKeyId': '',
        'requestId': 'lc-e2e',
    }
    # 1. 创建并发布一个嵌入模型与知识库（指向回环模拟 /v1/embeddings）
    from service.model_resources import resource_write

    embed_model = resource_write(engine, actor, 'create', {
        'type': 'MODEL',
        'name': 'LangChain 合成嵌入模型',
        'ownerOrgId': '',
        'config': {
            'baseUrl': f'http://127.0.0.1:{mock_port}/v1',
            'model': 'embed-synthetic-v1',
            'capabilities': ['EMBEDDING'],
            'dimension': 4,
        },
    })
    embed_pub = resource_write(engine, actor, 'publish', {}, embed_model['id'])
    assert embed_pub['publishedVersion'] == 1

    kb = resource_write(engine, actor, 'create', {
        'type': 'KNOWLEDGE',
        'name': 'LangChain 合成知识库',
        'ownerOrgId': '',
        'config': {
            'embeddingModelId': embed_model['id'],
            'chunkSize': 400,
            'chunkOverlap': 40,
            'vectorDimension': 4,
        },
    })
    resource_write(engine, actor, 'publish', {}, kb['id'])

    # 2. 使用 LangChainVectorIndexAdapter（内部调用 langchain_openai.OpenAIEmbeddings）
    adapter = LangChainVectorIndexAdapter(
        engine=engine,
        allowed_origins={f'http://127.0.0.1:{mock_port}'},
        batch_size=2,
    )

    # 3. 上传文档 v1（光伏规范）并执行真实后台索引任务
    file_v1 = upload_plain_file(
        engine, actor, 'solar-guide.txt',
        '深圳能源光伏电站巡检操作规范 v1：巡检人员需每日核查逆变器状态与光伏组件清洁度。'.encode('utf-8'),
        '',
    )
    doc = mutate_document(engine, actor, kb['id'], file_id=file_v1['id'])
    job_v1 = process_local_job(engine, doc['jobId'], vectors=adapter)
    assert job_v1 == 'SUCCEEDED', job_v1

    with engine.connect() as db:
        gen_v1 = db.execute(text("""
            SELECT embedding_model_id, embedding_model_version, chunk_count
            FROM newplatform.kb_index_generation
            WHERE document_id = :doc AND generation_status = 'ACTIVE'
            ORDER BY created_at DESC LIMIT 1
        """), {'doc': doc['id']}).mappings().first()
    assert gen_v1 is not None
    assert gen_v1['embedding_model_id'] == embed_model['id']
    assert gen_v1['embedding_model_version'] == 1
    assert gen_v1['chunk_count'] >= 1
    assert any(r['model'] == 'embed-synthetic-v1' for r in mock_state.embedding_requests)

    # 4. 向量检索应召回 v1
    res_v1 = vector_search_response(engine, actor, kb['id'], '光伏逆变器巡检', 3, adapter)
    assert res_v1['mode'] == 'VECTOR' and res_v1['items'], res_v1
    assert '光伏电站巡检操作规范 v1' in res_v1['items'][0]['text']

    # 5. 文档换版为 v2（储能电池安全规范），再次经 LangChain 索引，验证 v1 不可见且 v2 命中
    file_v2 = upload_plain_file(
        engine, actor, 'battery-guide-v2.txt',
        '深圳能源储能电池舱安全运维手册 v2：重点监控电芯温升与消防联动告警。'.encode('utf-8'),
        '',
    )
    doc_v2 = mutate_document(engine, actor, kb['id'], file_id=file_v2['id'], document=doc['id'])
    job_v2 = process_local_job(engine, doc_v2['jobId'], vectors=adapter)
    assert job_v2 == 'SUCCEEDED', job_v2

    res_v2 = vector_search_response(engine, actor, kb['id'], '储能电芯温升告警', 5, adapter)
    assert res_v2['mode'] == 'VECTOR' and res_v2['items'], res_v2
    joined = '\n'.join(item['text'] for item in res_v2['items'])
    assert '储能电池舱安全运维手册 v2' in joined
    assert '光伏电站巡检操作规范 v1' not in joined

    # 6. 校验 LangChain 维度不匹配与上游 500 明确报错
    from service.local_session import SessionError
    try:
        wrong_dim_emb = create_langchain_embeddings(
            {
                'baseUrl': f'http://127.0.0.1:{mock_port}/v1',
                'model': 'embed-wrong-dim',
                'dimension': 4,
            },
            engine=engine,
            allowed_origins={f'http://127.0.0.1:{mock_port}'},
        )
        wrong_dim_emb.embed_documents(['维度不匹配文本'])
        raise AssertionError('expected EMBEDDING_DIMENSION_MISMATCH')
    except SessionError as exc:
        assert exc.code == 'EMBEDDING_DIMENSION_MISMATCH', exc

    try:
        fail_emb = create_langchain_embeddings(
            {
                'baseUrl': f'http://127.0.0.1:{mock_port}/v1',
                'model': 'embed-fail',
                'dimension': 4,
            },
            engine=engine,
            allowed_origins={f'http://127.0.0.1:{mock_port}'},
        )
        fail_emb.embed_documents(['上游异常文本'])
        raise AssertionError('expected EMBEDDING_UPSTREAM_FAILED')
    except SessionError as exc:
        assert exc.code == 'EMBEDDING_UPSTREAM_FAILED', exc

    print('PASS: LangChain OpenAIEmbeddings document ingestion, indexing, vector search, version replacement visibility, and failure handling')


def verify_project_id_contract(engine, root: Path, mock_port: int, enc_key: str, model_id: str, employee_token: str) -> None:
    """验收任务 2b：在带投资项目权限策略适配器的隔离 HTTP/SSE 入口验证 projectId 授权、拒绝与重放冲突。"""
    actor = {
        'userId': 'star',
        'displayName': 'Star',
        'platformAdmin': True,
        'orgIds': [],
        'apiKeyId': '',
        'requestId': 'proj-e2e',
    }
    from service.model_resources import resource_write

    # 创建一个按投资项目策略配置的知识库，并绑定到一个已发布 AGENT
    embed_model = resource_write(engine, actor, 'create', {
        'type': 'MODEL',
        'name': '项目策略合成嵌入模型',
        'ownerOrgId': '',
        'config': {
            'baseUrl': f'http://127.0.0.1:{mock_port}/v1',
            'model': 'embed-synthetic-v1',
            'capabilities': ['EMBEDDING'],
        },
    })
    resource_write(engine, actor, 'publish', {}, embed_model['id'])

    proj_kb = resource_write(engine, actor, 'create', {
        'type': 'KNOWLEDGE',
        'name': '光伏A项目专属知识库',
        'ownerOrgId': '',
        'config': {
            'embeddingModelId': embed_model['id'],
            'chunkSize': 500,
            'chunkOverlap': 50,
        },
    })
    resource_write(engine, actor, 'publish', {}, proj_kb['id'])
    # 在隔离测试库中直接为该已发布知识库打上 INVESTMENT_PROJECT_V1 策略与 projectId（模拟业务库已有项目知识库）
    with engine.begin() as db:
        rows = db.execute(text("""
            SELECT k.revision_id, k.configured_fields
            FROM newplatform.knowledge_base_definition k
            JOIN newplatform.asset_revision r ON r.id = k.revision_id
            WHERE r.resource_id = :rid
        """), {'rid': proj_kb['id']}).all()
        for rev_id, raw_fields in rows:
            fields_list = json.loads(raw_fields or '[]')
            for extra in ('policyType', 'policyResourceId', 'projectId'):
                if extra not in fields_list:
                    fields_list.append(extra)
            db.execute(text("""
                UPDATE newplatform.knowledge_base_definition
                SET policy_type = 'INVESTMENT_PROJECT_V1',
                    policy_resource_id = 'synthetic-policy-resource',
                    project_id = 'PROJ-SOLAR-001',
                    configured_fields = :fields,
                    updated_at = now()
                WHERE revision_id = :rev
            """), {'fields': json.dumps(fields_list), 'rev': rev_id})

    proj_agent = resource_write(engine, actor, 'create', {
        'type': 'AGENT',
        'name': '项目知识库合成智能体',
        'ownerOrgId': '',
        'bindings': [proj_kb['id']],
        'config': {
            'modelId': model_id,
            'systemPrompt': '你是项目问答助手。',
            'maxSteps': 4,
            'timeoutSeconds': 30,
        },
    })
    resource_write(engine, actor, 'publish', {}, proj_agent['id'])

    # 授予普通员工对 proj_agent 与 proj_kb 的 USE 权限，但其 project_authorizer 仅允许 star 访问 PROJ-SOLAR-001
    with engine.begin() as db:
        for idx, rid in enumerate((proj_agent['id'], proj_kb['id']), start=10):
            db.execute(text("""
                INSERT INTO newplatform.auth_bundle_item
                  (bundle_id, resource_id, ordinal, snapshot_member, created_at, updated_at)
                VALUES ('e2e-use-bundle', :rid, :ord, TRUE, now(), now())
                ON CONFLICT DO NOTHING
            """), {'rid': rid, 'ord': idx})

    port = free_port()
    env = {k: os.environ[k] for k in ('PATH', 'SystemRoot', 'WINDIR', 'TEMP', 'TMP', 'PYTHONPATH') if k in os.environ}
    env['FIXTURE_DB'] = engine.url.render_as_string(hide_password=False)
    env['FIXTURE_PYTHON'] = str(ROOT / 'server-python')
    env['NEWPLATFORM_CREDENTIAL_ENCRYPTION_KEY'] = enc_key
    env['NEWPLATFORM_MODEL_ALLOWED_ORIGINS'] = f'http://127.0.0.1:{mock_port}'
    code = """import os, sys
sys.path.insert(0, os.environ['FIXTURE_PYTHON'])
import main, uvicorn
from sqlalchemy import create_engine

eng = create_engine(os.environ['FIXTURE_DB'])
main.local_database = lambda: (eng, 'newplatform', 'simulated')

def project_auth(actor, _resources):
    if actor.get('userId') == 'star':
        return {'investmentProjectPolicy': True, 'allowedProjectIds': ['PROJ-SOLAR-001']}
    return {'investmentProjectPolicy': True, 'allowedProjectIds': []}

app = main.create_app(project_authorizer=project_auth)
uvicorn.run(app, host='127.0.0.1', port=int(sys.argv[1]), log_level='error')
"""
    with (root / 'project-auth-backend.log').open('wb') as plog, \
         subprocess.Popen([sys.executable, '-c', code, str(port)], env=env, stdout=plog, stderr=plog) as child:
        try:
            with httpx.Client(base_url=f'http://127.0.0.1:{port}', timeout=30, trust_env=False) as client:
                ready(client, child, root, 'project-auth-backend')
                assert client.post('/api/auth/login', json={'userName': 'star', 'password': 'star' + 'agent'}).status_code == 200
                sess = client.post('/api/sessions', json={'agentId': proj_agent['id']}).json()['id']

                # 1. 有权选择项目
                resp = client.post(f'/api/sessions/{sess}/runs', json={
                    'resourceId': proj_agent['id'],
                    'input': '查询项目要点',
                    'clientRequestId': 'proj-ok-1',
                    'projectId': 'PROJ-SOLAR-001',
                })
                assert resp.status_code == 200, (resp.status_code, resp.text)
                frames = parse_frames(resp)
                accepted = next(f for f in frames if f['type'] == 'run.accepted')
                assert accepted['payload']['projectId'] == 'PROJ-SOLAR-001'
                assert accepted['payload']['projectKnowledgeResourceId'] == proj_kb['id']
                assert any(f['type'] == 'run.completed' for f in frames)
                run_id = accepted['runId']

                run_detail = client.get(f'/api/runs/{run_id}').json()
                assert run_detail['projectId'] == 'PROJ-SOLAR-001'
                assert run_detail['projectKnowledgeResourceId'] == proj_kb['id']
                assert '_knowledgeContext' not in run_detail['result']

                # 2. 同 clientRequestId 相同 projectId 重放复用同一 runId
                replay = client.post(f'/api/sessions/{sess}/runs', json={
                    'resourceId': proj_agent['id'],
                    'input': '查询项目要点',
                    'clientRequestId': 'proj-ok-1',
                    'projectId': 'PROJ-SOLAR-001',
                })
                assert replay.status_code == 200
                assert parse_frames(replay)[0]['runId'] == run_id

                # 3. 同 clientRequestId 改写 projectId 返回 409 ACTION_CONFLICT
                conflict = client.post(f'/api/sessions/{sess}/runs', json={
                    'resourceId': proj_agent['id'],
                    'input': '查询项目要点',
                    'clientRequestId': 'proj-ok-1',
                    'projectId': 'PROJ-OTHER-999',
                })
                assert conflict.status_code == 409 and conflict.json()['code'] == 'ACTION_CONFLICT', conflict.text

                # 4. 管理员传未授权 projectId 返回 403 PROJECT_PERMISSION_DENIED
                denied_admin = client.post(f'/api/sessions/{sess}/runs', json={
                    'resourceId': proj_agent['id'],
                    'input': '查无权项目',
                    'clientRequestId': 'proj-denied-admin',
                    'projectId': 'PROJ-FORBIDDEN',
                })
                assert denied_admin.status_code == 403 and denied_admin.json()['code'] == 'PROJECT_PERMISSION_DENIED', denied_admin.text

                # 5. 普通员工无权选择 PROJ-SOLAR-001 返回 403 PROJECT_PERMISSION_DENIED
                emp_headers = {'Authorization': f'Bearer {employee_token}'}
                emp_sess = client.post('/api/sessions', headers=emp_headers, json={'agentId': proj_agent['id']}).json()['id']
                denied_emp = client.post(f'/api/sessions/{emp_sess}/runs', headers=emp_headers, json={
                    'resourceId': proj_agent['id'],
                    'input': '员工越权查项目',
                    'clientRequestId': 'proj-denied-emp',
                    'projectId': 'PROJ-SOLAR-001',
                })
                assert denied_emp.status_code == 403 and denied_emp.json()['code'] == 'PROJECT_PERMISSION_DENIED', denied_emp.text

            print('PASS: HTTP/SSE projectId authorization, denial (403 PROJECT_PERMISSION_DENIED), publicRun projection, and replay conflict (409 ACTION_CONFLICT)')
        finally:
            kill_tree(child)


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument('--pg-bin', required=True, type=Path)
    binaries = parser.parse_args().pg_bin.resolve()

    mock_token = 'sk-e2e-synthetic-' + secrets.token_hex(8)
    enc_key = base64.b64encode(secrets.token_bytes(32)).decode('ascii')
    mock_server, mock_port, mock_state = start_mock_upstream(mock_token)

    try:
        with TemporaryDirectory(prefix='newplatform-fixes-e2e-') as temp:
            root = Path(temp).resolve()
            if sys.platform == 'win32':
                subprocess.run(['icacls', str(root), '/grant', 'Everyone:(OI)(CI)F', '/Q'], check=True, capture_output=True)
            data = root / 'data'
            password = secrets.token_urlsafe(24)
            pwfile = root / 'password'
            pwfile.write_text(password + '\n', encoding='ascii')
            try:
                pg(binaries, 'initdb', '-D', data, '--username=fixture', '--auth=scram-sha-256',
                   '--encoding=UTF8', '--no-locale', '--pwfile=' + str(pwfile))
            finally:
                pwfile.unlink(missing_ok=True)

            pg_port = free_port()
            engine = create_engine(
                URL.create('postgresql+psycopg', username='fixture', password=password,
                           host='127.0.0.1', port=pg_port, database='postgres'),
                connect_args={'connect_timeout': 5},
            )
            subprocess.run([
                str(binaries / 'pg_ctl'), '-D', str(data), '-l', str(root / 'postgres.log'),
                '-o', f'-h 127.0.0.1 -p {pg_port} -c unix_socket_directories=', 'start',
            ], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=True)

            try:
                with engine.connect().execution_options(isolation_level='AUTOCOMMIT') as conn:
                    conn.exec_driver_sql('CREATE SCHEMA newplatform')
                    conn.exec_driver_sql('CREATE ROLE misdb_gims NOLOGIN')
                    for name in ('newplatform_ddl.sql', 'newplatform_runtime_dml.sql'):
                        conn.exec_driver_sql((ROOT / 'db' / name).read_text(encoding='utf-8'))

                # 写入加密模型凭证（AES-256-GCM，AAD 绑定凭证名）
                encrypted = CredentialCipher(enc_key).encrypt('e2e-llm-key', mock_token)
                with engine.begin() as db:
                    db.execute(text("""
                        INSERT INTO newplatform.platform_credential (name, encrypted_value, created_at, updated_at)
                        VALUES ('e2e-llm-key', :val, now(), now())
                    """), {'val': encrypted})

                py_port = free_port()
                vite_port = free_port()

                # 使用项目标准启动脚本 server-python/start.ps1（Uvicorn --factory main:create_app），绝不注入假代码
                start_env = {
                    k: os.environ[k]
                    for k in ('PATH', 'SystemRoot', 'WINDIR', 'TEMP', 'TMP', 'PATHEXT', 'ComSpec')
                    if k in os.environ
                }
                start_env.update({
                    'NEWPLATFORM_DB_URL': f'jdbc:postgresql://127.0.0.1:{pg_port}/postgres?currentSchema=newplatform',
                    'POSTGRES_USER': 'fixture',
                    'POSTGRES_PASSWORD': password,
                    'NEWPLATFORM_IDENTITY_MODE': 'simulated',
                    'NEWPLATFORM_CREDENTIAL_ENCRYPTION_KEY': enc_key,
                    'NEWPLATFORM_MODEL_ALLOWED_ORIGINS': f'http://127.0.0.1:{mock_port}',
                    'NEWPLATFORM_HTTP_ALLOWED_ORIGINS': f'http://127.0.0.1:{mock_port}',
                })
                start_cmd = [
                    'powershell.exe', '-NoProfile', '-ExecutionPolicy', 'Bypass',
                    '-File', str(ROOT / 'server-python/start.ps1'),
                    '-Port', str(py_port),
                ]
                vite_env = {**start_env, 'NEWPLATFORM_PORT': str(py_port), 'NEWPLATFORM_BIND_ADDRESS': '127.0.0.1'}
                vite_bin = ROOT / 'web/node_modules/vite/bin/vite.js'
                vite_cmd = ['node', str(vite_bin), '--host', '127.0.0.1', '--port', str(vite_port), '--strictPort']

                with (root / 'start-ps1.log').open('wb') as plog, \
                     subprocess.Popen(start_cmd, cwd=str(ROOT), env=start_env, stdout=plog, stderr=plog) as py_child:
                    try:
                        with httpx.Client(base_url=f'http://127.0.0.1:{py_port}', timeout=20, trust_env=False) as py_client:
                            ready(py_client, py_child, root, 'start-ps1')
                        with (root / 'vite-proxy.log').open('wb') as vlog, \
                             subprocess.Popen(vite_cmd, cwd=str(ROOT / 'web'), env=vite_env, stdout=vlog, stderr=vlog) as vite_child:
                            try:
                                wait_http(f'http://127.0.0.1:{vite_port}/login', vite_child, root, 'vite-proxy')
                                with httpx.Client(base_url=f'http://127.0.0.1:{vite_port}', timeout=30, trust_env=False) as client:
                                    # 0. 通过原 Vue 代理模拟登录
                                    assert client.post('/api/auth/login', json={'userName': 'star', 'password': 'star' + 'agent'}).status_code == 200
                                    assert client.get('/api/auth/me').json()['userId'] == 'star'

                                    # 1a. 创建并发布带加密凭证引用的 MODEL
                                    model = client.post('/api/resources', json={
                                        'type': 'MODEL',
                                        'name': '标准启动合成模型',
                                        'ownerOrgId': '',
                                        'config': {
                                            'baseUrl': f'http://127.0.0.1:{mock_port}/v1',
                                            'model': 'mock-chat-v1',
                                            'credentialRef': 'DB:e2e-llm-key',
                                            'capabilities': ['CHAT'],
                                            'timeoutSeconds': 30,
                                        },
                                    }).json()
                                    assert client.post(f"/api/resources/{model['id']}/publish").status_code == 200

                                    # 1b. 通过原 Vue 代理调用已发布 MODEL，验证 SSE 增量、终态、解密凭证与历史持久化
                                    m_sess = client.post('/api/sessions', json={'agentId': model['id']}).json()['id']
                                    m_resp = client.post(f'/api/sessions/{m_sess}/runs', json={
                                        'resourceId': model['id'],
                                        'input': '请汇报机组状态',
                                        'clientRequestId': 'std-model-1',
                                    })
                                    assert m_resp.status_code == 200, (m_resp.status_code, m_resp.text)
                                    m_frames = parse_frames(m_resp)
                                    m_types = [f['type'] for f in m_frames]
                                    assert 'run.accepted' in m_types and 'message.delta' in m_types and 'run.completed' in m_types, m_frames
                                    assert any(r['auth'] == f'Bearer {mock_token}' for r in mock_state.chat_requests)
                                    m_msgs = client.get(f'/api/sessions/{m_sess}/messages').json()
                                    assert [m['role'] for m in m_msgs] == ['user', 'assistant']
                                    assert 'mock-chat-v1' in m_msgs[1]['content']

                                    # 1c. 创建并发布只读 HTTP 工具 + AGENT（通过 AgentScope 2.0 驱动）
                                    tool = client.post('/api/resources', json={
                                        'type': 'TOOL',
                                        'name': '发电量只读查询工具',
                                        'ownerOrgId': '',
                                        'config': {
                                            'kind': 'HTTP',
                                            'method': 'GET',
                                            'url': f'http://127.0.0.1:{mock_port}/tools/power-status',
                                            'readOnly': True,
                                            'inputSchema': {'type': 'object', 'properties': {}},
                                        },
                                    }).json()
                                    assert client.post(f"/api/resources/{tool['id']}/publish").status_code == 200

                                    agent = client.post('/api/resources', json={
                                        'type': 'AGENT',
                                        'name': 'AgentScope 合成值班智能体',
                                        'ownerOrgId': '',
                                        'bindings': [tool['id']],
                                        'config': {
                                            'modelId': model['id'],
                                            'systemPrompt': '你是正式版发电值班助手。',
                                            'maxSteps': 4,
                                            'timeoutSeconds': 30,
                                        },
                                    }).json()
                                    assert client.post(f"/api/resources/{agent['id']}/publish").status_code == 200

                                    # 1d + 3a. 通过原 Vue 代理调用已发布 AGENT：多步对话 + 已授权只读工具调用 + 历史持久化
                                    a_sess = client.post('/api/sessions', json={'agentId': agent['id']}).json()['id']
                                    a_resp = client.post(f'/api/sessions/{a_sess}/runs', json={
                                        'resourceId': agent['id'],
                                        'input': '请帮我查询发电量数据',
                                        'clientRequestId': 'as-agent-tool-1',
                                    })
                                    assert a_resp.status_code == 200, (a_resp.status_code, a_resp.text)
                                    a_frames = parse_frames(a_resp)
                                    a_types = [f['type'] for f in a_frames]
                                    assert 'run.completed' in a_types and 'message.delta' in a_types, a_types
                                    assert mock_state.tool_requests, 'expected AgentScope toolkit to invoke published HTTP tool'
                                    a_msgs = client.get(f'/api/sessions/{a_sess}/messages').json()
                                    assert any(m['role'] == 'assistant' and '256.8MWh' in m['content'] for m in a_msgs), a_msgs

                                    # 1e + 3b. 验证模型未配置（缺 baseUrl / 非白名单）与上游故障（502）的错误与 run.failed 终态
                                    bad_origin_model = client.post('/api/resources', json={
                                        'type': 'MODEL',
                                        'name': '未放行白名单模型',
                                        'ownerOrgId': '',
                                        'config': {
                                            'baseUrl': 'https://unconfigured.example.invalid/v1',
                                            'model': 'bad-origin',
                                            'capabilities': ['CHAT'],
                                        },
                                    }).json()
                                    assert client.post(f"/api/resources/{bad_origin_model['id']}/publish").status_code == 200
                                    err_sess = client.post('/api/sessions', json={'agentId': bad_origin_model['id']}).json()['id']
                                    err_resp = client.post(f'/api/sessions/{err_sess}/runs', json={
                                        'resourceId': bad_origin_model['id'],
                                        'input': '测试未放行上游',
                                        'clientRequestId': 'err-origin-1',
                                    })
                                    assert err_resp.status_code == 200
                                    err_frames = parse_frames(err_resp)
                                    failed_ev = next(f for f in err_frames if f['type'] == 'run.failed')
                                    err_code = failed_ev['payload'].get('code') or failed_ev['payload'].get('errorCode')
                                    assert err_code == 'UPSTREAM_ORIGIN_DENIED', failed_ev
                                    assert client.get(f"/api/runs/{failed_ev['runId']}").json()['status'] == 'FAILED'

                                    # 上游 502 故障（AgentScope 路径）
                                    fail_resp = client.post(f'/api/sessions/{a_sess}/runs', json={
                                        'resourceId': agent['id'],
                                        'input': '触发上游故障',
                                        'clientRequestId': 'as-agent-fail-502',
                                    })
                                    assert fail_resp.status_code == 200
                                    fail_frames = parse_frames(fail_resp)
                                    as_failed = next(f for f in fail_frames if f['type'] == 'run.failed')
                                    as_err_code = as_failed['payload'].get('code') or as_failed['payload'].get('errorCode')
                                    assert as_err_code == 'MODEL_UPSTREAM_FAILED', as_failed
                                    assert client.get(f"/api/runs/{as_failed['runId']}").json()['status'] == 'FAILED'

                                    # 3c. 验证 AgentScope 收到首个增量后显式取消（CANCELLED / run.cancelled）、不再产出增量且后续请求仍正常
                                    cancel_run_id = {'id': ''}
                                    first_delta_seen = threading.Event()
                                    cancel_events: list[dict] = []

                                    def _stream_and_collect():
                                        with httpx.Client(base_url=f'http://127.0.0.1:{vite_port}', timeout=30, trust_env=False) as c2:
                                            assert c2.post('/api/auth/login', json={'userName': 'star', 'password': 'star' + 'agent'}).status_code == 200
                                            with c2.stream('POST', f'/api/sessions/{a_sess}/runs', json={
                                                'resourceId': agent['id'],
                                                'input': '触发慢速取消测试',
                                                'clientRequestId': 'as-agent-cancel-1',
                                            }) as sresp:
                                                for line in sresp.iter_lines():
                                                    if line.startswith('data:') and line.partition(':')[2].strip():
                                                        ev = json.loads(line.partition(':')[2])
                                                        cancel_events.append(ev)
                                                        if not cancel_run_id['id'] and ev.get('runId'):
                                                            cancel_run_id['id'] = ev['runId']
                                                        if ev.get('type') == 'message.delta':
                                                            first_delta_seen.set()

                                    t = threading.Thread(target=_stream_and_collect, daemon=True)
                                    t.start()
                                    assert first_delta_seen.wait(timeout=10), 'first delta not received before cancel'
                                    assert cancel_run_id['id'], 'cancel runId not received'
                                    c_res = client.post(f"/api/runs/{cancel_run_id['id']}/cancel")
                                    assert c_res.status_code == 200
                                    t.join(timeout=15)
                                    # 等待短暂窗口确认后台已彻底停止，不再覆盖终态或追加增量
                                    sleep(0.3)
                                    final_cancel_run = client.get(f"/api/runs/{cancel_run_id['id']}").json()
                                    assert final_cancel_run['status'] == 'CANCELLED', final_cancel_run
                                    ev_types_cancel = [e['type'] for e in cancel_events]
                                    assert 'run.cancelled' in ev_types_cancel, ev_types_cancel
                                    assert 'run.completed' not in ev_types_cancel and 'run.failed' not in ev_types_cancel, ev_types_cancel
                                    cancelled_idx = ev_types_cancel.index('run.cancelled')
                                    assert 'message.delta' not in ev_types_cancel[cancelled_idx + 1:], ev_types_cancel

                                    # 取消后同一会话发起后续正常请求仍正常完成
                                    after_cancel = client.post(f'/api/sessions/{a_sess}/runs', json={
                                        'resourceId': agent['id'],
                                        'input': '取消后的后续正常对话',
                                        'clientRequestId': 'as-agent-after-cancel-1',
                                    })
                                    assert after_cancel.status_code == 200, (after_cancel.status_code, after_cancel.text)
                                    assert any(f['type'] == 'run.completed' for f in parse_frames(after_cancel))

                                    # 3c-2. 验证客户端提前断开 SSE 连接后不影响后端稳定性与事件循环
                                    with httpx.Client(base_url=f'http://127.0.0.1:{vite_port}', timeout=30, trust_env=False) as c_disc:
                                        assert c_disc.post('/api/auth/login', json={'userName': 'star', 'password': 'star' + 'agent'}).status_code == 200
                                        disc_run_id = ''
                                        with c_disc.stream('POST', f'/api/sessions/{a_sess}/runs', json={
                                            'resourceId': agent['id'],
                                            'input': '触发慢速取消测试-客户端断开',
                                            'clientRequestId': 'as-agent-disconnect-1',
                                        }) as dresp:
                                            for line in dresp.iter_lines():
                                                if line.startswith('data:') and line.partition(':')[2].strip():
                                                    ev = json.loads(line.partition(':')[2])
                                                    if not disc_run_id and ev.get('runId'):
                                                        disc_run_id = ev['runId']
                                                    if ev.get('type') == 'message.delta':
                                                        break  # 收到首个增量后模拟客户端直接断开连接
                                    assert disc_run_id
                                    assert client.post(f'/api/runs/{disc_run_id}/cancel').status_code == 200
                                    sleep(0.25)
                                    assert client.get(f'/api/runs/{disc_run_id}').json()['status'] == 'CANCELLED'

                                    # 2a. 验证 debug=True（有权调试草稿 FROZEN vs 无权调试 403）与请求重放
                                    # 修改 AGENT 草稿提示词但不发布
                                    latest_agent = client.get(f"/api/resources/{agent['id']}").json()
                                    updated_agent = client.put(f"/api/resources/{agent['id']}", json={
                                        'name': agent['name'],
                                        'description': '草稿调试版',
                                        'recordVersion': latest_agent['recordVersion'],
                                        'bindings': [tool['id']],
                                        'config': {
                                            'modelId': model['id'],
                                            'systemPrompt': '草稿提示词标记：你是未发布草稿调试助手。',
                                            'maxSteps': 4,
                                            'timeoutSeconds': 30,
                                        },
                                    })
                                    assert updated_agent.status_code == 200, updated_agent.text

                                    # 管理员有权 debug=True -> executionMode=FROZEN 且命中草稿提示词
                                    dbg_resp = client.post(f'/api/sessions/{a_sess}/runs', json={
                                        'resourceId': agent['id'],
                                        'input': '验证草稿提示词生效',
                                        'clientRequestId': 'dbg-ok-1',
                                        'debug': True,
                                    })
                                    assert dbg_resp.status_code == 200, (dbg_resp.status_code, dbg_resp.text)
                                    dbg_frames = parse_frames(dbg_resp)
                                    dbg_run_id = dbg_frames[0]['runId']
                                    dbg_detail = client.get(f'/api/runs/{dbg_run_id}').json()
                                    assert dbg_detail['executionMode'] == 'FROZEN', dbg_detail
                                    dbg_msgs = client.get(f'/api/sessions/{a_sess}/messages').json()
                                    assert any(m.get('runId') == dbg_run_id and m['role'] == 'assistant' and '[草稿模式]' in m['content'] for m in dbg_msgs), dbg_msgs

                                    # 同 clientRequestId 相同 debug=True 重放复用同一 runId
                                    dbg_replay = client.post(f'/api/sessions/{a_sess}/runs', json={
                                        'resourceId': agent['id'],
                                        'input': '验证草稿提示词生效',
                                        'clientRequestId': 'dbg-ok-1',
                                        'debug': True,
                                    })
                                    assert dbg_replay.status_code == 200
                                    assert parse_frames(dbg_replay)[0]['runId'] == dbg_run_id

                                    # 同 clientRequestId 改写 debug=False 返回 409 ACTION_CONFLICT
                                    dbg_conflict = client.post(f'/api/sessions/{a_sess}/runs', json={
                                        'resourceId': agent['id'],
                                        'input': '验证草稿提示词生效',
                                        'clientRequestId': 'dbg-ok-1',
                                        'debug': False,
                                    })
                                    assert dbg_conflict.status_code == 409 and dbg_conflict.json()['code'] == 'ACTION_CONFLICT', dbg_conflict.text

                                    # 授予普通员工 USE（无 EDIT），验证普通聊天允许但 debug=True 被拒绝 403
                                    emp_token = seed_employee_and_bundle(engine, [model['id'], agent['id'], tool['id']])
                                    emp_headers = {'Authorization': f'Bearer {emp_token}'}
                                    emp_sess = client.post('/api/sessions', headers=emp_headers, json={'agentId': agent['id']}).json()['id']
                                    emp_normal = client.post(f'/api/sessions/{emp_sess}/runs', headers=emp_headers, json={
                                        'resourceId': agent['id'],
                                        'input': '员工普通聊天',
                                        'clientRequestId': 'emp-std-1',
                                        'debug': False,
                                    })
                                    assert emp_normal.status_code == 200
                                    assert any(f['type'] == 'run.completed' for f in parse_frames(emp_normal))

                                    emp_dbg_denied = client.post(f'/api/sessions/{emp_sess}/runs', headers=emp_headers, json={
                                        'resourceId': agent['id'],
                                        'input': '员工越权调试',
                                        'clientRequestId': 'emp-dbg-denied-1',
                                        'debug': True,
                                    })
                                    assert emp_dbg_denied.status_code == 403 and emp_dbg_denied.json()['code'] == 'PERMISSION_DENIED', emp_dbg_denied.text

                                print('PASS: standard start.ps1 + original Vue proxy MODEL & AGENT SSE, encrypted credential, AgentScope multi-step tool call/cancel/failure, debug/replay alignment')
                            finally:
                                kill_tree(vite_child)
                    finally:
                        kill_tree(py_child)

                start_log = (root / 'start-ps1.log').read_text(encoding='utf-8', errors='replace')
                assert 'GeneratorExit' not in start_log and 'unhandled exception' not in start_log, start_log

                # 2b. projectId 授权、拒绝与重放冲突（独立隔离 HTTP/SSE）
                verify_project_id_contract(engine, root, mock_port, enc_key, model['id'], emp_token)

                # 3d. LangChain OpenAIEmbeddings 入库、索引、检索与换版可见性
                verify_langchain_embeddings_and_reversion(engine, mock_port, mock_state)

            finally:
                engine.dispose()
                subprocess.run([str(binaries / 'pg_ctl'), '-D', str(data), '-m', 'fast', 'stop'],
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=False)
    finally:
        mock_server.shutdown()
        mock_server.server_close()


if __name__ == '__main__':
    main()
