import argparse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import math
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
sys.path.insert(0, str(ROOT / 'server-python'))
sys.path.insert(0, str(ROOT / 'scripts/verification'))
from service.local_session import SessionError  # noqa: E402
from service.provider_adapters import HttpVectorBackend, openai_sse_text_model  # noqa: E402
from verify_navigation_sql import pg  # noqa: E402
from verify_workflow_http import free_port, parse_frames, ready  # noqa: E402


def _embed_vec(text_value: str) -> list[float]:
    return [float(text_value.count('光伏') + 1), float(text_value.count('风机') + 1)]


def _cosine(a: list[float], b: list[float]) -> float:
    dot = sum(x * y for x, y in zip(a, b))
    na = math.sqrt(sum(x * x for x in a)) or 1.0
    nb = math.sqrt(sum(y * y for y in b)) or 1.0
    return dot / (na * nb)


def start_mock_upstream():
    points = {}

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *_args):
            return

        def do_POST(self):
            length = int(self.headers.get('Content-Length', '0'))
            body = json.loads(self.rfile.read(length).decode('utf-8')) if length else {}
            if self.path == '/chat/completions':
                prompt = (body.get('messages') or [{}])[-1].get('content', '')
                slow = 'SLOW_CANCEL' in prompt
                self.send_response(200)
                self.send_header('Content-Type', 'text/event-stream; charset=utf-8')
                self.end_headers()
                chunks = ['第一段，', '第二段，', '第三段'] if slow else ['来自模拟OpenAI-SSE：', prompt]
                for chunk in chunks:
                    frame = f"data: {json.dumps({'choices': [{'delta': {'content': chunk}}]}, ensure_ascii=False)}\n\n"
                    try:
                        self.wfile.write(frame.encode('utf-8'))
                        self.wfile.flush()
                    except OSError:
                        return
                    if slow:
                        sleep(0.5)
                try:
                    self.wfile.write(b'data: [DONE]\n\n')
                    self.wfile.flush()
                except OSError:
                    pass
                return
            if self.path == '/v1/embeddings':
                vec = _embed_vec(body.get('input', ''))
                resp = json.dumps({'data': [{'embedding': vec}]}).encode('utf-8')
                self.send_response(200)
                self.send_header('Content-Type', 'application/json')
                self.end_headers()
                self.wfile.write(resp)
                return
            if self.path.endswith('/points/search'):
                qvec = body.get('vector', [1.0, 1.0])
                limit = int(body.get('limit', 5))
                scored = [
                    {'id': pid, 'score': _cosine(qvec, item['vector']), 'payload': item['payload']}
                    for pid, item in points.items()
                ]
                scored.sort(key=lambda x: x['score'], reverse=True)
                resp = json.dumps({'result': scored[:limit]}).encode('utf-8')
                self.send_response(200)
                self.send_header('Content-Type', 'application/json')
                self.end_headers()
                self.wfile.write(resp)
                return
            self.send_response(404)
            self.end_headers()

        def do_PUT(self):
            length = int(self.headers.get('Content-Length', '0'))
            body = json.loads(self.rfile.read(length).decode('utf-8')) if length else {}
            if self.path.endswith('/points'):
                for pt in body.get('points', []):
                    points[pt['id']] = {'vector': pt['vector'], 'payload': pt.get('payload', {})}
                self.send_response(200)
                self.send_header('Content-Type', 'application/json')
                self.end_headers()
                self.wfile.write(b'{"status":"ok"}')
                return
            self.send_response(404)
            self.end_headers()

    server = ThreadingHTTPServer(('127.0.0.1', 0), Handler)
    port = server.server_address[1]
    thread = Thread(target=server.serve_forever, daemon=True)
    thread.start()
    return server, port


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--pg-bin', required=True, type=Path)
    binaries = parser.parse_args().pg_bin.resolve()
    upstream, up_port = start_mock_upstream()
    origin = f'http://127.0.0.1:{up_port}'
    try:
        # 1. 验证白名单拒绝任意外部地址 & 向量 HTTP 协议写入/检索
        try:
            HttpVectorBackend('https://blocked.example.invalid', origin, 'demo', {origin})
            raise AssertionError('expected UPSTREAM_ORIGIN_DENIED')
        except SessionError as exc:
            assert exc.code == 'UPSTREAM_ORIGIN_DENIED'

        vec_backend = HttpVectorBackend(origin, origin, 'demo-kb', {origin})
        v1 = vec_backend.embed('光伏电站运维手册')
        v2 = vec_backend.embed('风机叶片巡检规范')
        vec_backend.upsert('p-1', v1, {'text': '光伏电站运维手册'})
        vec_backend.upsert('p-2', v2, {'text': '风机叶片巡检规范'})
        hits = vec_backend.search(vec_backend.embed('光伏'), limit=1)
        assert len(hits) == 1 and hits[0]['id'] == 'p-1' and '光伏' in hits[0]['payload']['text'], hits

        # 2. 在隔离 PostgreSQL + Python 后端验证真实 HTTP OpenAI-SSE 流式回复、历史持久化与并发取消
        with TemporaryDirectory(prefix='newplatform-provider-') as temp:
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
                env['FIXTURE_ORIGIN'] = origin
                code = """import os,sys
sys.path.insert(0,os.environ['FIXTURE_PYTHON'])
import main,uvicorn
from sqlalchemy import create_engine
from service.provider_adapters import openai_sse_text_model

main.local_database = lambda: (create_engine(os.environ['FIXTURE_DB']), 'newplatform', 'simulated')
app = main.create_app(text_model=openai_sse_text_model({os.environ['FIXTURE_ORIGIN']}))
uvicorn.run(app, host='127.0.0.1', port=int(sys.argv[1]), log_level='error')
"""
                with (root / 'py-provider.log').open('wb') as plog, \
                     subprocess.Popen([sys.executable, '-c', code, str(py_port)], env=env, stdout=plog, stderr=plog) as py_child:
                    try:
                        with httpx.Client(base_url=f'http://127.0.0.1:{py_port}', timeout=20, trust_env=False) as client:
                            ready(client, py_child, root, 'py-provider')
                            assert client.post('/api/auth/login', json={'userName': 'star', 'password': 'star' + 'agent'}).status_code == 200
                            model = client.post('/api/resources', json={
                                'type': 'MODEL', 'name': '回环SSE模型', 'ownerOrgId': '',
                                'config': {'model': 'loopback-gpt', 'baseUrl': origin, 'capabilities': ['CHAT']},
                            }).json()
                            assert client.post(f"/api/resources/{model['id']}/publish").status_code == 200
                            sess = client.post('/api/sessions', json={'agentId': model['id'], 'title': '协议适配会话'}).json()
                            sid = sess['id']
                            # 流式回复 + 历史持久化
                            resp = client.post(f'/api/sessions/{sid}/runs', json={
                                'resourceId': model['id'], 'input': '核对回环SSE协议', 'clientRequestId': 'sse-1',
                            })
                            assert resp.status_code == 200
                            frames = parse_frames(resp)
                            assert any(f['type'] == 'run.completed' for f in frames), frames
                            msgs = client.get(f'/api/sessions/{sid}/messages').json()
                            assert any('来自模拟OpenAI-SSE：核对回环SSE协议' in m.get('content', '') for m in msgs), msgs
                            # 并发取消
                            run_id_holder = {}
                            with client.stream('POST', f'/api/sessions/{sid}/runs', json={
                                'resourceId': model['id'], 'input': 'SLOW_CANCEL', 'clientRequestId': 'sse-cancel-1',
                            }) as stream:
                                for line in stream.iter_lines():
                                    if line.startswith('data:'):
                                        payload = json.loads(line[5:].strip())
                                        if payload.get('runId') and 'id' not in run_id_holder:
                                            run_id_holder['id'] = payload['runId']
                                            cancel = client.post(f"/api/runs/{run_id_holder['id']}/cancel")
                                            assert cancel.status_code == 200
                                            break
                            deadline = monotonic() + 5
                            while True:
                                status = client.get(f"/api/runs/{run_id_holder['id']}").json()['status']
                                if status == 'CANCELLED':
                                    break
                                if monotonic() >= deadline:
                                    raise AssertionError(f'expected CANCELLED, got {status}')
                                sleep(0.1)
                    finally:
                        py_child.terminate()
                        py_child.wait(timeout=10)
            finally:
                engine.dispose()
                subprocess.run([str(binaries / 'pg_ctl'), '-D', str(data), '-w', '-m', 'fast', 'stop'],
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        print(f'PASS: loopback OpenAI-SSE model streaming/cancel/persistence and HTTP embeddings/Qdrant vector search (upstream port {up_port})')
    finally:
        upstream.shutdown()


if __name__ == '__main__':
    main()
