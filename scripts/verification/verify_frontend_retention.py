import argparse
import os
from pathlib import Path
import secrets
import socket
import subprocess
import sys
from tempfile import TemporaryDirectory
from time import monotonic, sleep

import httpx
from sqlalchemy import create_engine
from sqlalchemy.engine import URL

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'scripts/verification'))
from verify_navigation_sql import pg  # noqa: E402
from verify_workflow_http import free_port, process, ready  # noqa: E402


def wait_http(url, child, root, name):
    deadline = monotonic() + 30
    with httpx.Client(timeout=5) as client:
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
    with TemporaryDirectory(prefix='newplatform-fe-retention-') as temp:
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
            code = """import os,sys
sys.path.insert(0,os.environ['FIXTURE_PYTHON'])
import main,uvicorn
from sqlalchemy import create_engine
main.local_database=lambda: (create_engine(os.environ['FIXTURE_DB']),'newplatform','simulated')
uvicorn.run(main.create_app(),host='127.0.0.1',port=int(sys.argv[1]),log_level='error')
"""
            vite_env = {**env, 'NEWPLATFORM_PORT': str(py_port), 'NEWPLATFORM_BIND_ADDRESS': '127.0.0.1'}
            vite_bin = ROOT / 'web/node_modules/vite/bin/vite.js'
            vite_args = ['node', str(vite_bin), '--host', '127.0.0.1', '--port', str(vite_port), '--strictPort']
            with process([sys.executable, '-c', code, str(py_port)], root, 'py-backend', env) as py_child, \
                 httpx.Client(base_url=f'http://127.0.0.1:{py_port}', timeout=20) as py_client:
                ready(py_client, py_child, root, 'py-backend')
                with (root / 'vite-frontend.log').open('wb') as vlog, \
                     subprocess.Popen(vite_args, cwd=str(ROOT / 'web'), env=vite_env, stdout=vlog, stderr=vlog) as vite_child:
                    try:
                        wait_http(f'http://127.0.0.1:{vite_port}/login', vite_child, root, 'vite-frontend')
                        with httpx.Client(base_url=f'http://127.0.0.1:{vite_port}', timeout=20) as client:
                            assert '<!doctype html>' in client.get('/login').text.lower()
                            assert '<!doctype html>' in client.get('/operations').text.lower()
                            mode = client.get('/api/auth/mode')
                            assert mode.status_code == 200 and mode.json()['mode'] == 'simulated'
                            login = client.post('/api/auth/login', json={'userName': 'star', 'password': 'star' + 'agent'})
                            assert login.status_code == 200 and login.cookies, (login.status_code, login.text)
                            me = client.get('/api/auth/me')
                            assert me.status_code == 200 and me.json()['userId'] == 'star'
                            nav = client.get('/api/navigation')
                            assert nav.status_code == 200 and 'operations' in nav.text, (nav.status_code, nav.text)
                            pol = client.get('/api/operations/retention')
                            assert pol.status_code == 200 and pol.json() == {'sessionDays': 0, 'fileDays': 0, 'knowledgeDays': 0, 'usageDays': 0, 'auditDays': 0}
                            saved = client.put('/api/operations/retention', json={'sessionDays': 0, 'fileDays': 0, 'knowledgeDays': 0, 'usageDays': 0, 'auditDays': 30})
                            assert saved.status_code == 200 and saved.json()['auditDays'] == 30
                            arc = client.post('/api/operations/retention/archive')
                            assert arc.status_code == 200 and arc.json()['originalDataRetained'] is True
                            lst = client.get('/api/operations/retention/archives', params={'page': 1, 'pageSize': 10})
                            assert lst.status_code == 200 and 'items' in lst.json()
                            assert client.post('/api/auth/logout').status_code == 200
                            assert client.get('/api/operations/retention').status_code == 401
                    finally:
                        vite_child.terminate()
                        vite_child.wait(timeout=10)
            print(f'PASS: isolated Vite frontend (port {vite_port}) -> Python backend (port {py_port}) login, navigation, retention policy/archive/archives and logout')
        finally:
            engine.dispose()
            subprocess.run([str(binaries / 'pg_ctl'), '-D', str(data), '-w', '-m', 'fast', 'stop'],
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


if __name__ == '__main__':
    main()
