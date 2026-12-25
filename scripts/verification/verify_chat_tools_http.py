import argparse
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys
from tempfile import TemporaryDirectory
from threading import Thread
from time import monotonic, sleep

import httpx
from sqlalchemy import create_engine
from sqlalchemy.engine import URL

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'scripts/verification'))
from verify_navigation_sql import pg  # noqa: E402
from verify_workflow_http import free_port, parse_frames, ready  # noqa: E402


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--pg-bin', required=True, type=Path)
    binaries = parser.parse_args().pg_bin.resolve()
    with TemporaryDirectory(prefix='newplatform-chat-tools-') as temp:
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
            env = {k: os.environ[k] for k in ('PATH', 'SystemRoot', 'WINDIR', 'TEMP', 'TMP', 'PYTHONPATH') if k in os.environ}
            env['FIXTURE_DB'] = engine.url.render_as_string(hide_password=False)
            env['FIXTURE_PYTHON'] = str(ROOT / 'server-python')
            code = """import asyncio,json,os,sys
sys.path.insert(0,os.environ['FIXTURE_PYTHON'])
import main,uvicorn
from sqlalchemy import create_engine
from service.local_knowledge_index import local_search_response, process_local_job
from service.text_chat import fixed_calculation_tool, knowledge_search_tool

eng = create_engine(os.environ['FIXTURE_DB'])
main.local_database = lambda: (eng, 'newplatform', 'simulated')

async def mock_text_model(config, message, history):
    tool_steps = [item for item in history if item.get('role') == 'tool']
    if message.startswith('TWO_STEP:'):
        kb_id = message.split(':', 1)[1].strip()
        if len(tool_steps) == 0:
            yield {'type': 'tool_call', 'name': 'power_output_calc',
                   'arguments': {'capacityMw': 50, 'hours': 4, 'efficiency': 0.8}}
            return
        if len(tool_steps) == 1:
            yield {'type': 'tool_call', 'name': 'knowledge_search',
                   'arguments': {'knowledgeSpaceId': kb_id, 'query': '光伏巡检规范', 'topK': 3}}
            return
        calc = tool_steps[0]['result']['outputMwh']
        hits = tool_steps[1]['result'].get('items') or []
        snippet = hits[0]['content'] if hits else ''
        yield f'两步工具计算：{calc}MWh；'
        await asyncio.sleep(0.02)
        yield f'检索依据：{snippet}'
        return
    if message.startswith('CANCEL_TOOLS:'):
        if len(tool_steps) == 0:
            yield {'type': 'tool_call', 'name': 'power_output_calc',
                   'arguments': {'capacityMw': 20, 'hours': 5, 'efficiency': 0.9}}
            return
        yield '第一段待取消内容，'
        await asyncio.sleep(1.5)
        yield '不应到达的第二段'
        return
    prior_turns = sum(1 for item in history if item.get('role') == 'assistant')
    yield f'普通文本回复(历史轮数={prior_turns})：'
    await asyncio.sleep(0.01)
    yield message

tools = {
    'power_output_calc': fixed_calculation_tool(),
    'knowledge_search': knowledge_search_tool(local_search_response),
}
app = main.create_app(
    index_worker=process_local_job,
    search_index=local_search_response,
    text_model=mock_text_model,
    local_tools=tools,
    max_tool_rounds=4,
)
uvicorn.run(app, host='127.0.0.1', port=int(sys.argv[1]), log_level='error')
"""
            with (root / 'py-backend.log').open('wb') as plog, \
                 subprocess.Popen([sys.executable, '-c', code, str(py_port)], env=env, stdout=plog, stderr=plog) as py_child:
                try:
                    with httpx.Client(base_url=f'http://127.0.0.1:{py_port}', timeout=20) as client:
                        ready(client, py_child, root, 'py-backend')
                        assert client.post('/api/auth/login', json={'userName': 'star', 'password': 'star' + 'agent'}).status_code == 200

                        # 1. 创建并发布聊天模型与知识库，上传并索引合成文档
                        model = client.post('/api/resources', json={
                            'type': 'MODEL', 'name': '两步工具验收模型', 'ownerOrgId': '',
                            'config': {'model': 'mock-chat', 'baseUrl': 'https://mock.invalid', 'capabilities': ['CHAT', 'EMBEDDING']},
                        }).json()
                        assert client.post(f"/api/resources/{model['id']}/publish").status_code == 200

                        kb = client.post('/api/resources', json={
                            'type': 'KNOWLEDGE', 'name': '合成光伏规范库', 'ownerOrgId': '',
                            'config': {'embeddingModelId': model['id'], 'chunkSize': 500, 'chunkOverlap': 50},
                        }).json()
                        assert client.post(f"/api/resources/{kb['id']}/publish").status_code == 200

                        draft_kb = client.post('/api/resources', json={
                            'type': 'KNOWLEDGE', 'name': '未发布草稿知识库', 'ownerOrgId': '',
                            'config': {'embeddingModelId': model['id'], 'chunkSize': 500, 'chunkOverlap': 50},
                        }).json()

                        uploaded = client.post('/api/files', files={
                            'file': ('pv-guide.txt', '深圳能源光伏巡检规范：单日发电量超过100MWh须复核逆变器温度。'.encode('utf-8'), 'text/plain'),
                        })
                        assert uploaded.status_code == 200, uploaded.text
                        file_id = uploaded.json()['id']
                        bound = client.post(f"/api/knowledge-spaces/{kb['id']}/documents", json={'fileId': file_id})
                        assert bound.status_code == 200, bound.text

                        # 等待离线索引任务 SUCCEEDED
                        deadline = monotonic() + 15
                        while True:
                            jobs = client.get('/api/jobs').json()
                            items = jobs['items'] if isinstance(jobs, dict) else jobs
                            if any(j['status'] == 'SUCCEEDED' for j in items):
                                break
                            assert monotonic() < deadline, f'索引任务超时: {items}'
                            sleep(0.1)

                        # 2. 创建会话并执行两步只读工具调用
                        session = client.post('/api/sessions', json={'title': '两步工具验收会话', 'agentId': model['id']}).json()
                        sse_resp = client.post(f"/api/sessions/{session['id']}/runs", json={
                            'clientRequestId': 'req-two-step-1',
                            'resourceId': model['id'],
                            'input': f"TWO_STEP:{kb['id']}",
                        })
                        assert sse_resp.status_code == 200, sse_resp.text
                        frames = parse_frames(sse_resp.text)
                        event_types = [f['event'] for f in frames]
                        assert event_types == [
                            'run.accepted',
                            'run.started',
                            'tool.started',
                            'tool.completed',
                            'tool.started',
                            'tool.completed',
                            'message.started',
                            'message.delta',
                            'message.delta',
                            'message.completed',
                            'run.completed',
                        ], f'事件顺序不符: {event_types}'
                        seqs = [f['data']['sequence'] for f in frames]
                        assert seqs == list(range(1, len(frames) + 1)), f'事件序号不连续: {seqs}'
                        assert frames[2]['data']['payload']['toolName'] == 'power_output_calc'
                        assert frames[3]['data']['payload']['result']['outputMwh'] == 160.0
                        assert frames[4]['data']['payload']['toolName'] == 'knowledge_search'
                        assert '光伏巡检规范' in frames[5]['data']['payload']['result']['items'][0]['content']
                        run1_id = frames[0]['data']['runId']
                        expected_text = (
                            '两步工具计算：160.0MWh；检索依据：深圳能源光伏巡检规范：单日发电量超过100MWh须复核逆变器温度。'
                        )
                        assert frames[-1]['data']['payload']['result']['text'] == expected_text

                        # 重新从 PostgreSQL 读取运行详情与历史消息
                        run1 = client.get(f'/api/runs/{run1_id}').json()
                        assert run1['status'] == 'COMPLETED'
                        assert run1['result']['text'] == expected_text
                        msgs = client.get(f"/api/sessions/{session['id']}/messages").json()
                        assert len(msgs) == 2
                        assert msgs[0]['role'] == 'user' and msgs[0]['content'] == f"TWO_STEP:{kb['id']}"
                        assert msgs[1]['role'] == 'assistant' and msgs[1]['content'] == expected_text

                        # 3. 验证普通纯文本聊天不回归（复用同一会话，检查历史传递）
                        plain_resp = client.post(f"/api/sessions/{session['id']}/runs", json={
                            'clientRequestId': 'req-plain-2',
                            'resourceId': model['id'],
                            'input': '请确认普通聊天正常',
                        })
                        assert plain_resp.status_code == 200, plain_resp.text
                        plain_frames = parse_frames(plain_resp.text)
                        assert [f['event'] for f in plain_frames] == [
                            'run.accepted',
                            'run.started',
                            'message.started',
                            'message.delta',
                            'message.delta',
                            'message.completed',
                            'run.completed',
                        ]
                        expected_plain = '普通文本回复(历史轮数=1)：请确认普通聊天正常'
                        assert plain_frames[-1]['data']['payload']['result']['text'] == expected_plain
                        msgs2 = client.get(f"/api/sessions/{session['id']}/messages").json()
                        assert len(msgs2) == 4
                        assert msgs2[3]['content'] == expected_plain

                        # 4. 验证未发布知识库调用被拒绝（权限/发布状态校验）
                        denied_resp = client.post(f"/api/sessions/{session['id']}/runs", json={
                            'clientRequestId': 'req-draft-kb-3',
                            'resourceId': model['id'],
                            'input': f"TWO_STEP:{draft_kb['id']}",
                        })
                        assert denied_resp.status_code == 200
                        denied_frames = parse_frames(denied_resp.text)
                        assert denied_frames[-1]['event'] == 'run.failed'
                        assert denied_frames[-1]['data']['payload']['code'] == 'RESOURCE_NOT_PUBLISHED'

                        # 5. 验证工具运行期间取消
                        cancel_run_id = []
                        cancel_events = []
                        with client.stream('POST', f"/api/sessions/{session['id']}/runs", json={
                            'clientRequestId': 'req-cancel-4',
                            'resourceId': model['id'],
                            'input': 'CANCEL_TOOLS:1',
                        }) as stream:
                            assert stream.status_code == 200
                            cancelled_sent = False
                            for line in stream.iter_lines():
                                if line.startswith('event: '):
                                    cancel_events.append(line.removeprefix('event: ').strip())
                                elif line.startswith('data: ') and not cancel_run_id:
                                    cancel_run_id.append(json.loads(line.removeprefix('data: '))['runId'])
                                if not cancelled_sent and 'message.delta' in cancel_events and cancel_run_id:
                                    cancelled_sent = True
                                    def _do_cancel():
                                        with httpx.Client(base_url=f'http://127.0.0.1:{py_port}', cookies=client.cookies, timeout=10) as c2:
                                            r = c2.post(f'/api/runs/{cancel_run_id[0]}/cancel')
                                            assert r.status_code == 200 and r.json()['status'] == 'CANCELLED'
                                    t = Thread(target=_do_cancel)
                                    t.start()
                                    t.join()
                        assert 'tool.completed' in cancel_events
                        assert 'run.cancelled' in cancel_events
                        assert 'run.completed' not in cancel_events
                        cancelled_run = client.get(f'/api/runs/{cancel_run_id[0]}').json()
                        assert cancelled_run['status'] == 'CANCELLED'

                    print('CHAT_TOOLS_HTTP_SSE_OK')
                finally:
                    py_child.terminate()
                    try:
                        py_child.wait(timeout=10)
                    except subprocess.TimeoutExpired:
                        py_child.kill()
        finally:
            engine.dispose()
            subprocess.run([str(binaries / 'pg_ctl'), '-D', str(data), '-m', 'fast', 'stop'],
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


if __name__ == '__main__':
    main()
