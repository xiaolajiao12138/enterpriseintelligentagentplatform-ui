import argparse
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys
from tempfile import TemporaryDirectory
from time import monotonic, sleep

import httpx
from sqlalchemy import create_engine, text
from sqlalchemy.engine import URL

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'scripts/verification'))
from verify_navigation_sql import pg  # noqa: E402
from verify_workflow_http import free_port, parse_frames, ready  # noqa: E402


def wait_http(url, child, root, name):
    deadline = monotonic() + 30
    with httpx.Client(timeout=5, trust_env=False) as client:
        while True:
            if child.poll() is not None:
                raise RuntimeError(f'{name} exited early: ' + (root / f'{name}.log').read_text(errors='replace'))
            try:
                if client.get(url).status_code == 200:
                    return
            except httpx.HTTPError:
                pass
            if monotonic() >= deadline:
                raise RuntimeError(f'{name} startup timeout')
            sleep(0.2)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--pg-bin', required=True, type=Path)
    binaries = parser.parse_args().pg_bin.resolve()
    with TemporaryDirectory(prefix='newplatform-fe-e2e-') as temp:
        root = Path(temp).resolve()
        if sys.platform == 'win32':
            subprocess.run(['icacls', str(root), '/grant', 'Everyone:(OI)(CI)F', '/Q'], check=True, capture_output=True)
        data = root / 'data'
        password = secrets.token_urlsafe(32)
        pwfile = root / 'password'
        pwfile.write_text(password + '\n', encoding='ascii')
        try:
            pg(binaries, 'initdb', '-D', data, '--username=fixture', '--auth=scram-sha-256',
               '--encoding=UTF8', '--no-locale', '--pwfile=' + str(pwfile))
        finally:
            pwfile.unlink(missing_ok=True)
        pg_port = free_port()
        engine = create_engine(URL.create('postgresql+psycopg', username='fixture', password=password,
                                          host='127.0.0.1', port=pg_port, database='postgres'),
                               connect_args={'connect_timeout': 3})
        subprocess.run([str(binaries / 'pg_ctl'), '-D', str(data), '-l', str(root / 'postgres.log'),
                        '-o', f'-h 127.0.0.1 -p {pg_port} -c unix_socket_directories=', 'start'],
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=True)
        try:
            with engine.connect().execution_options(isolation_level='AUTOCOMMIT') as conn:
                conn.exec_driver_sql('CREATE SCHEMA newplatform')
                conn.exec_driver_sql('CREATE ROLE misdb_gims NOLOGIN')
                for name in ('newplatform_ddl.sql', 'newplatform_runtime_dml.sql'):
                    conn.exec_driver_sql((ROOT / 'db' / name).read_text(encoding='utf-8'))
            py_port = free_port()
            vite_port = free_port()
            env = {k: os.environ[k] for k in ('PATH', 'SystemRoot', 'WINDIR', 'TEMP', 'TMP', 'PYTHONPATH') if k in os.environ}
            env['FIXTURE_DB'] = engine.url.render_as_string(hide_password=False)
            env['FIXTURE_PYTHON'] = str(ROOT / 'server-python')
            code = """import asyncio,os,sys
sys.path.insert(0,os.environ['FIXTURE_PYTHON'])
import main,uvicorn
from sqlalchemy import create_engine
from service.local_knowledge_index import local_search_response, process_local_job
from service.knowledge_documents import mutate_document, upload_plain_file

eng = create_engine(os.environ['FIXTURE_DB'])
main.local_database = lambda: (eng, 'newplatform', 'simulated')

FIXED_DEMO_TOOLS = {
    'demo_power_summary': lambda site: {'site': site, 'outputMwh': 128.5, 'status': 'NORMAL'},
}

async def mock_text_model(config, message, history):
    yield '你好，'
    await asyncio.sleep(0.01)
    if '光伏发电量' in message:
        tool_result = FIXED_DEMO_TOOLS['demo_power_summary']('合成光伏电站A')
        yield f"调用固定演示工具返回：site={tool_result['site']} outputMwh={tool_result['outputMwh']}；"
    yield '这是来自Python后端的流式回复：' + message

def mock_collector(kind, req):
    space_id = req.get('spaceId')
    actor = {'userId': 'star', 'displayName': 'Star', 'platformAdmin': True, 'orgIds': [], 'apiKeyId': '', 'requestId': 'att-1'}
    uploaded = upload_plain_file(eng, actor, 'synthetic-attachment.txt', '合成附件正文：深圳能源光伏巡检规范'.encode('utf-8'), '')
    doc = mutate_document(eng, actor, space_id, file_id=uploaded['id'])
    return [{'kind': kind, 'sourceId': 'att-src-1', 'fileId': uploaded['id'], 'documentId': doc['id'], 'jobId': doc['jobId'], 'unchanged': False}]

app = main.create_app(index_worker=process_local_job, search_index=local_search_response, text_model=mock_text_model, attachment_collector=mock_collector)
uvicorn.run(app, host='127.0.0.1', port=int(sys.argv[1]), log_level='error')
"""
            vite_env = {**env, 'NEWPLATFORM_PORT': str(py_port), 'NEWPLATFORM_BIND_ADDRESS': '127.0.0.1'}
            vite_bin = ROOT / 'web/node_modules/vite/bin/vite.js'
            vite_args = ['node', str(vite_bin), '--host', '127.0.0.1', '--port', str(vite_port), '--strictPort']
            with (root / 'py-backend.log').open('wb') as plog, \
                 subprocess.Popen([sys.executable, '-c', code, str(py_port)], env=env, stdout=plog, stderr=plog) as py_child:
                try:
                    with httpx.Client(base_url=f'http://127.0.0.1:{py_port}', timeout=20, trust_env=False) as py_client:
                        ready(py_client, py_child, root, 'py-backend')
                    with (root / 'vite-frontend.log').open('wb') as vlog, \
                         subprocess.Popen(vite_args, cwd=str(ROOT / 'web'), env=vite_env, stdout=vlog, stderr=vlog) as vite_child:
                        try:
                            wait_http(f'http://127.0.0.1:{vite_port}/login', vite_child, root, 'vite-frontend')
                            with httpx.Client(base_url=f'http://127.0.0.1:{vite_port}', timeout=20, trust_env=False) as client:
                                # 1. 登录与导航
                                assert client.post('/api/auth/login', json={'userName': 'star', 'password': 'star' + 'agent'}).status_code == 200
                                assert client.get('/api/auth/me').json()['userId'] == 'star'

                                # 2. 创建并发布模型、知识库、工具，并验证 GET /api/resources 成功路径
                                model = client.post('/api/resources', json={
                                    'type': 'MODEL', 'name': '前端联调模型', 'ownerOrgId': '',
                                    'config': {'model': 'mock-chat', 'baseUrl': 'https://mock.invalid', 'capabilities': ['CHAT', 'EMBEDDING']},
                                }).json()
                                assert client.post(f"/api/resources/{model['id']}/publish").status_code == 200

                                kb = client.post('/api/resources', json={
                                    'type': 'KNOWLEDGE', 'name': '前端联调知识库', 'ownerOrgId': '',
                                    'config': {'embeddingModelId': model['id'], 'chunkSize': 500, 'chunkOverlap': 50},
                                }).json()
                                assert client.post(f"/api/resources/{kb['id']}/publish").status_code == 200

                                tool = client.post('/api/resources', json={
                                    'type': 'TOOL', 'name': '前端联调只读工具', 'ownerOrgId': '',
                                    'config': {'kind': 'HTTP', 'method': 'GET', 'url': 'https://mock.invalid/ping', 'readOnly': True},
                                }).json()
                                assert client.post(f"/api/resources/{tool['id']}/publish").status_code == 200

                                listed_models = client.get('/api/resources', params={'type': 'MODEL'})
                                assert listed_models.status_code == 200 and any(r['id'] == model['id'] for r in listed_models.json())
                                listed_tools = client.get('/api/resources', params={'type': 'TOOL', 'page': 1, 'pageSize': 10})
                                assert listed_tools.status_code == 200 and listed_tools.json()['total'] >= 1

                                # 2b. 验证 facets、收藏/取消收藏、停用与删除（操作合成工具记录并重新读取验证）
                                facets = client.get('/api/resources/facets', params={'type': 'TOOL'})
                                assert facets.status_code == 200 and set(facets.json().keys()) == {'categories', 'tags', 'providers', 'protocols'}
                                fav_on = client.post(f"/api/resources/{tool['id']}/favorite", json={'favorite': True})
                                assert fav_on.status_code == 200 and fav_on.json() == {'resourceId': tool['id'], 'favorite': True}
                                fav_list = client.get('/api/resources', params={'type': 'TOOL', 'onlyFavorites': 'true'})
                                assert fav_list.status_code == 200 and [r['id'] for r in fav_list.json()] == [tool['id']]
                                fav_off = client.post(f"/api/resources/{tool['id']}/favorite", json={'favorite': False})
                                assert fav_off.status_code == 200 and fav_off.json() == {'resourceId': tool['id'], 'favorite': False}
                                assert client.get('/api/resources', params={'type': 'TOOL', 'onlyFavorites': 'true'}).json() == []
                                disabled = client.post(f"/api/resources/{tool['id']}/disable")
                                assert disabled.status_code == 200 and disabled.json()['status'] == 'DISABLED'
                                assert client.get(f"/api/resources/{tool['id']}").json()['status'] == 'DISABLED'
                                deleted = client.delete(f"/api/resources/{tool['id']}")
                                assert deleted.status_code == 200 and deleted.json() == {'deleted': True}
                                assert client.get(f"/api/resources/{tool['id']}").status_code == 404

                                # 3. 聊天会话 -> SSE 流式运行 -> 历史消息持久化
                                sess = client.post('/api/sessions', json={'agentId': model['id'], 'title': '端到端联调会话'})
                                assert sess.status_code == 200, sess.text
                                sid = sess.json()['id']
                                run_resp = client.post(f'/api/sessions/{sid}/runs', json={
                                    'resourceId': model['id'], 'input': '查询光伏发电量', 'clientRequestId': 'fe-e2e-1',
                                })
                                assert run_resp.status_code == 200, run_resp.text
                                frames = parse_frames(run_resp)
                                assert any(f['type'] == 'run.completed' for f in frames), frames
                                msgs = client.get(f'/api/sessions/{sid}/messages')
                                assert msgs.status_code == 200 and any('outputMwh=128.5' in m.get('content', '') and '这是来自Python后端的流式回复：查询光伏发电量' in m.get('content', '') for m in msgs.json())

                                # 4. 附件采集实际写入 -> 后台索引完成 -> 知识库检索成功召回
                                att = client.post('/api/knowledge-attachment-migrations', json={'kinds': ['GLOBAL'], 'spaceId': kb['id']})
                                assert att.status_code == 200, att.text
                                att_body = att.json()
                                assert att_body['counts'] == {'GLOBAL': 1} and att_body['failures'] == []
                                job_id = att_body['items'][0]['jobId']
                                deadline = monotonic() + 15
                                while True:
                                    jobs = client.get('/api/jobs', params={'page': 1, 'pageSize': 20}).json()['items']
                                    hit = next((j for j in jobs if j['id'] == job_id), None)
                                    if hit and hit['status'] == 'SUCCEEDED':
                                        break
                                    if monotonic() >= deadline:
                                        raise AssertionError(f'knowledge job not succeeded: {hit}')
                                    sleep(0.2)
                                search = client.post(f"/api/knowledge-spaces/{kb['id']}/search", json={'query': '光伏巡检规范', 'topK': 3})
                                assert search.status_code == 200, search.text
                                hits = search.json().get('items', search.json() if isinstance(search.json(), list) else [])
                                assert any('光伏巡检规范' in json.dumps(h, ensure_ascii=False) for h in hits), hits

                                # 5. 核验文件预览可读与数据库真实持久化
                                preview = client.get(f"/api/files/{att_body['items'][0]['fileId']}/preview")
                                assert preview.status_code == 200 and '光伏巡检规范' in preview.text
                                with engine.connect() as db:
                                    assert db.execute(text("SELECT count(*) FROM newplatform.runtime_run WHERE session_id=:s AND run_status='COMPLETED'"), {'s': sid}).scalar_one() >= 1
                                    assert db.execute(text("SELECT count(*) FROM newplatform.ops_audit_event WHERE action_code='ATTACHMENT_MIGRATION_JOB_LINKED'")).scalar_one() >= 1
                        finally:
                            vite_child.terminate()
                            vite_child.wait(timeout=10)
                finally:
                    py_child.terminate()
                    py_child.wait(timeout=10)
            print(f'PASS: isolated Vite frontend (port {vite_port}) -> Python backend (port {py_port}) resources catalog, streaming chat persistence, attachment ingestion, background indexing and knowledge search')
        finally:
            engine.dispose()
            subprocess.run([str(binaries / 'pg_ctl'), '-D', str(data), '-w', '-m', 'fast', 'stop'],
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


if __name__ == '__main__':
    main()
