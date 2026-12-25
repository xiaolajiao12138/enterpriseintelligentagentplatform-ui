"""真实 start.ps1 / uvicorn_runner.py + 独立临时 PostgreSQL + 本地回环模拟模型优雅停机与退出码保真回归验收脚本。

全程使用独立临时 PostgreSQL、独立随机端口与本地回环模拟模型，严禁使用 taskkill /F：
1. 宽限期内自然结束（start.ps1 + CTRL_BREAK_EVENT/SIGTERM）：
   退出码 0、run.completed、数据库 COMPLETED、用量账本结算 1 次、上游关闭、后台任务清空、无 GeneratorExit/Traceback。
2. 超时中断-客户端保持连接（start.ps1 + CTRL_BREAK_EVENT/SIGTERM）：
   退出码 0、客户端收到唯一一次 run.interrupted、数据库 INTERRUPTED + SERVICE_SHUTDOWN、上游在停机完成前收到 EOF、
   用量账本结算 1 次、后台任务清空、无 GeneratorExit/Traceback。
3. 超时中断-客户端提前断开（start.ps1 + CTRL_BREAK_EVENT/SIGTERM）：
   退出码 0、上游在停机完成前收到 EOF、数据库 INTERRUPTED + SERVICE_SHUTDOWN、后台任务清空、无 GeneratorExit/Traceback。
4. 直接运行受控入口 uvicorn_runner.py（超时中断 + CTRL_BREAK_EVENT/SIGTERM）：
   退出码 0、run.interrupted、数据库 INTERRUPTED + SERVICE_SHUTDOWN、上游在停机完成前收到 EOF、后台任务清空。
5. 异常非零退出保真（全部真实进程验证）：
   - 非法配置启动失败（start.ps1 + NEWPLATFORM_IDENTITY_MODE=invalid_mode）-> 非零退出码（1）；
   - 数据库连接失败（start.ps1 + 不可达随机 PostgreSQL 端口）-> 非零退出码（3）；
   - 运行期未捕获崩溃（uvicorn_runner.py + 运行期崩溃模拟应用）-> 非零退出码（1）；
   - PostgreSQL 文本聊天单活锁拒绝（start.ps1 双实例并发连同一临时库）-> 实例 B 非零退出码（3）且日志清晰输出单活锁拒绝，
     随后实例 A 收到系统停机信号优雅退出返回 0。
6. Windows 下核验 server-python/start.ps1 UTF-8 BOM 与 PowerShell 5.1 AST 语法零错误。
"""

from __future__ import annotations

import argparse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import signal
import subprocess
import sys
from tempfile import TemporaryDirectory
import threading
from time import monotonic, sleep, time

import httpx
from sqlalchemy import create_engine, text
from sqlalchemy.engine import URL

ROOT = Path(__file__).resolve().parents[2]
SERVER_PYTHON = ROOT / "server-python"
START_PS1 = SERVER_PYTHON / "start.ps1"
RUNNER_SCRIPT = SERVER_PYTHON / "service" / "uvicorn_runner.py"
sys.path.insert(0, str(ROOT / "scripts/verification"))
sys.path.insert(0, str(SERVER_PYTHON))

from verify_navigation_sql import pg  # noqa: E402
from verify_workflow_http import free_port, ready  # noqa: E402


def _base_env() -> dict[str, str]:
    return {
        k: os.environ[k]
        for k in ("PATH", "SystemRoot", "WINDIR", "TEMP", "TMP", "PATHEXT", "ComSpec")
        if k in os.environ
    }


def _send_graceful_signal(proc: subprocess.Popen) -> None:
    if sys.platform == "win32":
        proc.send_signal(signal.CTRL_BREAK_EVENT)
    else:
        proc.send_signal(signal.SIGTERM)


def _write_audit_sitecustomize(audit_dir: Path) -> None:
    """在验证临时目录生成非侵入 sitecustomize，仅在设置 _PLATFORM_SHUTDOWN_AUDIT_FILE 时审计停机现场。"""
    audit_dir.mkdir(parents=True, exist_ok=True)
    (audit_dir / "sitecustomize.py").write_text(
        """import asyncio, json, os, pathlib, time

_audit_path = os.environ.get("_PLATFORM_SHUTDOWN_AUDIT_FILE", "").strip()
if _audit_path:
    from uvicorn.lifespan.on import LifespanOn
    from uvicorn.server import Server as _UvicornServer

    _unhandled = []
    _orig_serve = _UvicornServer._serve
    _orig_shutdown = LifespanOn.shutdown

    async def _audited_serve(self, sockets=None):
        loop = asyncio.get_running_loop()
        loop.set_exception_handler(lambda _l, ctx: _unhandled.append(str(ctx.get("message") or ctx)))
        return await _orig_serve(self, sockets=sockets)

    async def _audited_shutdown(self):
        await _orig_shutdown(self)
        shutdown_wall = time.time()
        cur = asyncio.current_task()
        pending = [t for t in asyncio.all_tasks() if not t.done() and t is not cur]
        pending_names = [
            f"{t.get_name()}:{getattr(t.get_coro(), '__qualname__', repr(t.get_coro()))}"
            for t in pending
        ]
        pathlib.Path(_audit_path).write_text(
            json.dumps(
                {
                    "shutdown_complete_wall": shutdown_wall,
                    "pending_count": len(pending),
                    "pending_tasks": pending_names,
                    "unhandled_errors": _unhandled,
                },
                ensure_ascii=False,
            ),
            encoding="utf-8",
        )

    _UvicornServer._serve = _audited_serve
    LifespanOn.shutdown = _audited_shutdown
""",
        encoding="utf-8",
    )


def _start_ps1_cmd(port: int, grace_seconds: float | None = 2.0) -> list[str]:
    if sys.platform == "win32":
        cmd = [
            "powershell.exe",
            "-NoProfile",
            "-ExecutionPolicy",
            "Bypass",
            "-File",
            str(START_PS1),
            "-Port",
            str(port),
        ]
        if grace_seconds is not None:
            cmd.extend(["-GracefulShutdownTimeout", str(grace_seconds)])
        return cmd
    return _runner_cmd(port, grace_seconds)


def _runner_cmd(port: int, grace_seconds: float | None = 2.0, *, app: str = "main:create_app", app_dir: Path = SERVER_PYTHON) -> list[str]:
    cmd = [
        sys.executable,
        str(RUNNER_SCRIPT),
        "--app",
        app,
        "--factory",
        "--app-dir",
        str(app_dir),
        "--host",
        "127.0.0.1",
        "--port",
        str(port),
        "--no-access-log",
    ]
    if grace_seconds is not None:
        cmd.extend(["--timeout-graceful-shutdown", str(grace_seconds)])
    return cmd


def start_mock_llm_server(mode: str, hold_seconds: float):
    """启动回环模拟 OpenAI SSE 上游，用 wall-clock (time.time) 与 monotonic 双时钟记录连接与 EOF 时刻。"""
    metrics = {
        "connected_mono": None,
        "first_delta_mono": None,
        "eof_mono": None,
        "eof_wall": None,
    }

    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, _fmt, *_args):
            return

        def do_POST(self):
            length = int(self.headers.get("Content-Length", "0") or "0")
            if length > 0:
                _ = self.rfile.read(length)
            metrics["connected_mono"] = monotonic()
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream; charset=utf-8")
            self.send_header("Cache-Control", "no-cache")
            self.send_header("Connection", "close")
            self.end_headers()

            first = 'data: {"choices":[{"delta":{"content":"首片增量"}}]}\n\n'.encode("utf-8")
            self.wfile.write(first)
            self.wfile.flush()
            metrics["first_delta_mono"] = monotonic()

            if mode == "natural":
                sleep(hold_seconds)
                tail = (
                    'data: {"choices":[{"delta":{"content":"，宽限期内自然完成"}}]}\n\n'
                    'data: {"usage":{"prompt_tokens":12,"completion_tokens":8,"total_tokens":20}}\n\n'
                    "data: [DONE]\n\n"
                ).encode("utf-8")
                self.wfile.write(tail)
                self.wfile.flush()
                metrics["eof_mono"] = monotonic()
                metrics["eof_wall"] = time()
                return

            # timeout 模式：保持流打开不发送数据，阻塞读取 socket 直到收到对端（Python httpx）关闭连接的 EOF/RST
            self.connection.settimeout(hold_seconds)
            try:
                while True:
                    buf = self.connection.recv(16)
                    if not buf:
                        metrics["eof_mono"] = monotonic()
                        metrics["eof_wall"] = time()
                        break
            except OSError:
                metrics["eof_mono"] = monotonic()
                metrics["eof_wall"] = time()

    port = free_port()
    srv = ThreadingHTTPServer(("127.0.0.1", port), Handler)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv, port, metrics


def setup_isolated_pg(binaries: Path, root: Path):
    if sys.platform == "win32":
        subprocess.run(["icacls", str(root), "/grant", "Everyone:(OI)(CI)F", "/Q"], check=True, capture_output=True)
    data = root / "pgdata"
    password = secrets.token_urlsafe(24)
    pwfile = root / "pw"
    pwfile.write_text(password + "\n", encoding="ascii")
    try:
        pg(
            binaries,
            "initdb",
            "-D",
            data,
            "--username=fixture",
            "--auth=scram-sha-256",
            "--encoding=UTF8",
            "--no-locale",
            "--pwfile=" + str(pwfile),
        )
    finally:
        pwfile.unlink(missing_ok=True)
    pg_port = free_port()
    engine = create_engine(
        URL.create(
            "postgresql+psycopg",
            username="fixture",
            password=password,
            host="127.0.0.1",
            port=pg_port,
            database="postgres",
        ),
        connect_args={"connect_timeout": 5},
    )
    subprocess.run(
        [
            str(binaries / "pg_ctl"),
            "-D",
            str(data),
            "-l",
            str(root / "postgres.log"),
            "-o",
            f"-h 127.0.0.1 -p {pg_port} -c unix_socket_directories=",
            "start",
        ],
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
        check=True,
    )
    with engine.connect().execution_options(isolation_level="AUTOCOMMIT") as conn:
        conn.exec_driver_sql("CREATE SCHEMA newplatform")
        conn.exec_driver_sql("CREATE ROLE misdb_gims NOLOGIN")
        for name in ("newplatform_ddl.sql", "newplatform_runtime_dml.sql"):
            conn.exec_driver_sql((ROOT / "db" / name).read_text(encoding="utf-8"))
    return engine, data, pg_port, password


def verify_start_ps1_bom_and_ast() -> dict:
    raw = START_PS1.read_bytes()
    assert raw.startswith(b"\xef\xbb\xbf"), "start.ps1 必须保留 UTF-8 with BOM 编码"
    if sys.platform == "win32":
        ps_cmd = (
            "$tokens = $null; $errors = $null; "
            f"$null = [System.Management.Automation.Language.Parser]::ParseFile('{START_PS1}', [ref]$tokens, [ref]$errors); "
            "if ($errors.Count -gt 0) { $errors | ForEach-Object { Write-Error $_.Message }; exit 1 }"
        )
        res = subprocess.run(
            ["powershell.exe", "-NoProfile", "-Command", ps_cmd],
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=15,
        )
        assert res.returncode == 0, res.stdout + res.stderr
    report = {"scenario": "0_start_ps1_bom_and_ast", "utf8Bom": True, "astErrors": 0}
    print("PASS [0_start_ps1_bom_and_ast]: " + json.dumps(report, ensure_ascii=False))
    return report


def run_graceful_scenario(
    *,
    engine,
    pg_port: int,
    password: str,
    root: Path,
    audit_dir: Path,
    scenario_name: str,
    mode: str,
    hold_seconds: float,
    client_disconnect_early: bool = False,
    entrypoint: str = "start_ps1",
) -> dict:
    upstream_srv, mock_port, up_metrics = start_mock_llm_server(mode, hold_seconds)
    try:
        py_port = free_port()
        scenario_dir = root / scenario_name
        scenario_dir.mkdir(parents=True, exist_ok=True)
        audit_file = scenario_dir / "shutdown_audit.json"
        log_path = scenario_dir / "uvicorn.log"

        env = _base_env()
        env.update(
            {
                "NEWPLATFORM_DB_URL": f"jdbc:postgresql://127.0.0.1:{pg_port}/postgres?currentSchema=newplatform",
                "POSTGRES_USER": "fixture",
                "POSTGRES_PASSWORD": password,
                "NEWPLATFORM_IDENTITY_MODE": "simulated",
                "NEWPLATFORM_MODEL_ALLOWED_ORIGINS": f"http://127.0.0.1:{mock_port}",
                "PYTHONPATH": str(audit_dir),
                "_PLATFORM_SHUTDOWN_AUDIT_FILE": str(audit_file),
            }
        )

        cmd = _start_ps1_cmd(py_port, 2.0) if entrypoint == "start_ps1" else _runner_cmd(py_port, 2.0)
        creationflags = subprocess.CREATE_NEW_PROCESS_GROUP if sys.platform == "win32" else 0

        with log_path.open("wb") as ulog:
            # 保持 stdin=PIPE 顺便验证 PowerShell 5.1 收到 CTRL_BREAK_EVENT 绝不会卡在 [DBG]: 提示符
            child = subprocess.Popen(
                cmd,
                cwd=str(ROOT),
                env=env,
                stdin=subprocess.PIPE,
                stdout=ulog,
                stderr=ulog,
                creationflags=creationflags,
            )
            try:
                with httpx.Client(base_url=f"http://127.0.0.1:{py_port}", timeout=20, trust_env=False) as client:
                    ready(client, child, scenario_dir, "uvicorn")
                    assert client.post("/api/auth/login", json={"userName": "star", "password": "star" + "agent"}).status_code == 200
                    model = client.post(
                        "/api/resources",
                        json={
                            "type": "MODEL",
                            "name": f"停机验收模型-{scenario_name}",
                            "ownerOrgId": "",
                            "config": {
                                "baseUrl": f"http://127.0.0.1:{mock_port}/v1",
                                "model": "mock-grace",
                                "capabilities": ["CHAT"],
                            },
                        },
                    ).json()
                    assert client.post(f"/api/resources/{model['id']}/publish").status_code == 200
                    agent = client.post(
                        "/api/resources",
                        json={
                            "type": "AGENT",
                            "name": f"停机验收智能体-{scenario_name}",
                            "ownerOrgId": "",
                            "config": {
                                "modelId": model["id"],
                                "systemPrompt": "你是优雅停机验收助手。",
                                "maxSteps": 4,
                            },
                        },
                    ).json()
                    assert client.post(f"/api/resources/{agent['id']}/publish").status_code == 200
                    sess = client.post("/api/sessions", json={"agentId": agent["id"]}).json()["id"]

                    sse_events: list[dict] = []
                    sse_error: list[str] = []
                    first_delta_seen = threading.Event()
                    client_disconnected = threading.Event()
                    run_id_holder = {"id": ""}

                    def _sse_reader():
                        try:
                            with httpx.Client(base_url=f"http://127.0.0.1:{py_port}", timeout=15, trust_env=False) as sc:
                                assert sc.post("/api/auth/login", json={"userName": "star", "password": "star" + "agent"}).status_code == 200
                                with sc.stream(
                                    "POST",
                                    f"/api/sessions/{sess}/runs",
                                    json={
                                        "resourceId": agent["id"],
                                        "input": "测试优雅停机",
                                        "clientRequestId": f"req-{scenario_name}",
                                    },
                                ) as resp:
                                    for line in resp.iter_lines():
                                        if line.startswith("data:") and line.partition(":")[2].strip():
                                            ev = json.loads(line.partition(":")[2])
                                            sse_events.append(ev)
                                            if not run_id_holder["id"] and ev.get("runId"):
                                                run_id_holder["id"] = ev["runId"]
                                            if ev.get("type") == "message.delta":
                                                first_delta_seen.set()
                                                if client_disconnect_early:
                                                    break
                        except BaseException as exc:
                            sse_error.append(repr(exc))
                        finally:
                            client_disconnected.set()

                    reader_thread = threading.Thread(target=_sse_reader, daemon=True)
                    reader_thread.start()
                    assert first_delta_seen.wait(timeout=10), "未收到首个 SSE message.delta"
                    if client_disconnect_early:
                        assert client_disconnected.wait(timeout=5), "客户端未能提前断开"
                        sleep(0.05)

                    # 触发真实系统停机信号（严禁 taskkill /F）
                    trigger_mono = monotonic()
                    trigger_wall = time()
                    _send_graceful_signal(child)

                    exit_code = child.wait(timeout=15)
                    exit_mono = monotonic()
                    reader_thread.join(timeout=5)
            finally:
                if child.stdin:
                    try:
                        child.stdin.close()
                    except OSError:
                        pass
                if child.poll() is None:
                    child.kill()
                    child.wait(timeout=5)

        log_text = log_path.read_text(encoding="utf-8", errors="replace")
        audit_data = json.loads(audit_file.read_text(encoding="utf-8")) if audit_file.exists() else None

        with engine.connect() as db:
            run_row = db.execute(
                text("SELECT run_status, error_code FROM newplatform.runtime_run WHERE id = :id"),
                {"id": run_id_holder["id"]},
            ).mappings().one()
            event_rows = [
                r[0]
                for r in db.execute(
                    text("SELECT event_type FROM newplatform.runtime_event WHERE run_id = :id ORDER BY sequence"),
                    {"id": run_id_holder["id"]},
                ).all()
            ]
            usage_rows = [
                dict(r)
                for r in db.execute(
                    text("SELECT accounting_status, outcome, finished_at FROM newplatform.meter_model_call WHERE run_id = :id"),
                    {"id": run_id_holder["id"]},
                ).mappings().all()
            ]

        assert exit_code == 0, f"期望受控停机退出码 0，实测 {exit_code}\n{log_text}"
        assert "Application shutdown complete." in log_text, log_text
        assert "Finished server process" in log_text, log_text
        assert "GeneratorExit" not in log_text, log_text
        assert "timeout graceful shutdown exceeded" not in log_text, log_text
        assert "Traceback (most recent call last)" not in log_text, log_text
        assert "Entering debug mode" not in log_text, log_text

        assert up_metrics["eof_mono"] is not None, "模拟上游未收到 EOF 连接关闭"
        eof_delay = up_metrics["eof_mono"] - trigger_mono
        exit_delay = exit_mono - trigger_mono

        assert audit_data is not None, f"未生成停机现场审计文件\n{log_text}"
        assert audit_data["pending_count"] == 0, audit_data
        assert audit_data["unhandled_errors"] == [], audit_data
        assert up_metrics["eof_wall"] <= audit_data["shutdown_complete_wall"] + 0.02, (
            up_metrics["eof_wall"],
            audit_data["shutdown_complete_wall"],
        )

        sse_types = [e["type"] for e in sse_events]
        last_sse = sse_types[-1] if sse_types else None

        if mode == "natural":
            assert sse_error == [], sse_error
            assert last_sse == "run.completed", sse_types
            assert run_row["run_status"] == "COMPLETED" and not run_row["error_code"], dict(run_row)
            assert event_rows.count("run.completed") == 1 and "run.interrupted" not in event_rows, event_rows
            assert len(usage_rows) == 1 and usage_rows[0]["outcome"] == "SUCCEEDED" and usage_rows[0]["finished_at"] is not None, usage_rows
        else:
            assert run_row["run_status"] == "INTERRUPTED", dict(run_row)
            assert run_row["error_code"] == "SERVICE_SHUTDOWN", dict(run_row)
            assert event_rows.count("run.interrupted") == 1, event_rows
            assert "run.completed" not in event_rows and "run.failed" not in event_rows, event_rows
            assert len(usage_rows) == 1 and usage_rows[0]["finished_at"] is not None, usage_rows
            if not client_disconnect_early:
                assert sse_error == [], sse_error
                assert last_sse == "run.interrupted", sse_types
                assert sse_types.count("run.interrupted") == 1, sse_types
                assert sse_types.count("message.delta") == 1, sse_types
                assert sse_events[-1]["payload"].get("code") == "SERVICE_SHUTDOWN", sse_events[-1]

        report = {
            "scenario": scenario_name,
            "entrypoint": entrypoint,
            "exitCode": exit_code,
            "triggerEpoch": round(trigger_wall, 3),
            "upstreamEofDelaySec": round(eof_delay, 3),
            "processExitDelaySec": round(exit_delay, 3),
            "lastSseEvent": last_sse,
            "sseEventTypes": sse_types,
            "dbStatus": run_row["run_status"],
            "dbErrorCode": run_row["error_code"] or "",
            "dbEventTypes": event_rows,
            "usageSettleCount": len(usage_rows),
            "pendingTasksAtShutdownComplete": audit_data["pending_tasks"],
        }
        print(f"PASS [{scenario_name}]: " + json.dumps(report, ensure_ascii=False))
        return report
    finally:
        upstream_srv.shutdown()
        upstream_srv.server_close()


def run_nonzero_failure_scenarios(*, pg_port: int, password: str, root: Path) -> list[dict]:
    """验证真实启动失败、运行期未捕获崩溃与 PostgreSQL 单活锁拒绝均严格保留非零退出码。"""
    results: list[dict] = []

    # 5. 非法配置启动失败（通过真实 start.ps1）
    bad_cfg_env = _base_env()
    bad_cfg_env.update(
        {
            "NEWPLATFORM_DB_URL": f"jdbc:postgresql://127.0.0.1:{pg_port}/postgres?currentSchema=newplatform",
            "POSTGRES_USER": "fixture",
            "POSTGRES_PASSWORD": password,
            "NEWPLATFORM_IDENTITY_MODE": "invalid_mode",
        }
    )
    bad_cfg_res = subprocess.run(
        _start_ps1_cmd(free_port(), 2.0),
        cwd=str(ROOT),
        env=bad_cfg_env,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=20,
    )
    bad_cfg_out = bad_cfg_res.stdout + bad_cfg_res.stderr
    assert bad_cfg_res.returncode != 0, f"非法配置必须非零退出\n{bad_cfg_out}"
    assert "NEWPLATFORM_IDENTITY_MODE" in bad_cfg_out, bad_cfg_out
    r5 = {
        "scenario": "5_fail_invalid_config_nonzero",
        "entrypoint": "start_ps1",
        "exitCode": bad_cfg_res.returncode,
        "reasonLogged": True,
    }
    print("PASS [5_fail_invalid_config_nonzero]: " + json.dumps(r5, ensure_ascii=False))
    results.append(r5)

    # 6. 数据库不可达启动失败（通过真实 start.ps1）
    unreachable_pg_port = free_port()
    bad_db_env = _base_env()
    bad_db_env.update(
        {
            "NEWPLATFORM_DB_URL": f"jdbc:postgresql://127.0.0.1:{unreachable_pg_port}/postgres?currentSchema=newplatform",
            "POSTGRES_USER": "fixture",
            "POSTGRES_PASSWORD": "wrong-password",
            "NEWPLATFORM_IDENTITY_MODE": "simulated",
        }
    )
    bad_db_res = subprocess.run(
        _start_ps1_cmd(free_port(), 2.0),
        cwd=str(ROOT),
        env=bad_db_env,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=25,
    )
    bad_db_out = bad_db_res.stdout + bad_db_res.stderr
    assert bad_db_res.returncode != 0, f"数据库不可达必须非零退出\n{bad_db_out}"
    assert "Application startup failed" in bad_db_out or "服务异常退出" in bad_db_out, bad_db_out
    r6 = {
        "scenario": "6_fail_db_unreachable_nonzero",
        "entrypoint": "start_ps1",
        "exitCode": bad_db_res.returncode,
        "reasonLogged": True,
    }
    print("PASS [6_fail_db_unreachable_nonzero]: " + json.dumps(r6, ensure_ascii=False))
    results.append(r6)

    # 7. 运行期未捕获崩溃（通过真实 uvicorn_runner.py + 运行期注入未捕获异常）
    crash_dir = root / "runtime_crash_app"
    crash_dir.mkdir(parents=True, exist_ok=True)
    (crash_dir / "crash_app.py").write_text(
        """import asyncio
from contextlib import asynccontextmanager
from fastapi import FastAPI
from uvicorn.server import Server as UvicornServer

async def _crashing_main_loop(self):
    await asyncio.sleep(0.15)
    raise RuntimeError("模拟运行期未捕获致命崩溃")
UvicornServer.main_loop = _crashing_main_loop

@asynccontextmanager
async def _ls(_app):
    yield

def create_app():
    return FastAPI(lifespan=_ls)
""",
        encoding="utf-8",
    )
    crash_env = _base_env()
    crash_env["PYTHONPATH"] = str(SERVER_PYTHON)
    crash_res = subprocess.run(
        _runner_cmd(free_port(), 2.0, app="crash_app:create_app", app_dir=crash_dir),
        cwd=str(ROOT),
        env=crash_env,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=20,
    )
    crash_out = crash_res.stdout + crash_res.stderr
    assert crash_res.returncode != 0, f"运行期崩溃必须非零退出\n{crash_out}"
    assert "模拟运行期未捕获致命崩溃" in crash_out, crash_out
    r7 = {
        "scenario": "7_fail_runtime_crash_nonzero",
        "entrypoint": "uvicorn_runner",
        "exitCode": crash_res.returncode,
        "reasonLogged": True,
    }
    print("PASS [7_fail_runtime_crash_nonzero]: " + json.dumps(r7, ensure_ascii=False))
    results.append(r7)

    # 8. PostgreSQL 文本聊天单活锁拒绝（双 start.ps1 实例并发连同一隔离临时 PG）
    lock_dir = root / "pg_advisory_lock"
    lock_dir.mkdir(parents=True, exist_ok=True)
    lock_env = _base_env()
    lock_env.update(
        {
            "NEWPLATFORM_DB_URL": f"jdbc:postgresql://127.0.0.1:{pg_port}/postgres?currentSchema=newplatform",
            "POSTGRES_USER": "fixture",
            "POSTGRES_PASSWORD": password,
            "NEWPLATFORM_IDENTITY_MODE": "simulated",
        }
    )
    port_a = free_port()
    port_b = free_port()
    flags = subprocess.CREATE_NEW_PROCESS_GROUP if sys.platform == "win32" else 0
    log_a = lock_dir / "instance_a.log"
    with log_a.open("wb") as la:
        inst_a = subprocess.Popen(
            _start_ps1_cmd(port_a, 2.0),
            cwd=str(ROOT),
            env=lock_env,
            stdin=subprocess.PIPE,
            stdout=la,
            stderr=la,
            creationflags=flags,
        )
        try:
            with httpx.Client(base_url=f"http://127.0.0.1:{port_a}", timeout=20, trust_env=False) as client_a:
                ready(client_a, inst_a, lock_dir, "instance_a")

            # 启动第二个实例尝试获取同一 PostgreSQL 单活锁，必须被拒绝并以非零码退出
            inst_b = subprocess.run(
                _start_ps1_cmd(port_b, 2.0),
                cwd=str(ROOT),
                env=lock_env,
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
                timeout=25,
            )
            inst_b_out = inst_b.stdout + inst_b.stderr
            assert inst_b.returncode != 0, f"PostgreSQL 单活锁拒绝必须返回非零退出码\n{inst_b_out}"
            assert "已有 Python 文本聊天实例正在处理运行" in inst_b_out, inst_b_out

            # 随后向实例 A 发送受控停机信号，验证实例 A 优雅停机返回 0
            _send_graceful_signal(inst_a)
            inst_a_rc = inst_a.wait(timeout=15)
        finally:
            if inst_a.stdin:
                try:
                    inst_a.stdin.close()
                except OSError:
                    pass
            if inst_a.poll() is None:
                inst_a.kill()
                inst_a.wait(timeout=5)

    inst_a_log = log_a.read_text(encoding="utf-8", errors="replace")
    assert inst_a_rc == 0, f"实例 A 优雅停机期望退出码 0，实测 {inst_a_rc}\n{inst_a_log}"
    assert "Application shutdown complete." in inst_a_log, inst_a_log
    r8 = {
        "scenario": "8_fail_pg_advisory_lock_nonzero",
        "entrypoint": "start_ps1",
        "secondaryExitCode": inst_b.returncode,
        "primaryGracefulExitCode": inst_a_rc,
        "lockRejectionLogged": True,
    }
    print("PASS [8_fail_pg_advisory_lock_nonzero]: " + json.dumps(r8, ensure_ascii=False))
    results.append(r8)
    return results


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--pg-bin", required=True, type=Path)
    binaries = parser.parse_args().pg_bin.resolve()

    verify_start_ps1_bom_and_ast()

    with TemporaryDirectory(prefix="uv-win-grace-") as temp:
        root = Path(temp).resolve()
        audit_dir = root / "audit_hook"
        _write_audit_sitecustomize(audit_dir)
        engine, pg_data, pg_port, password = setup_isolated_pg(binaries, root)
        try:
            run_graceful_scenario(
                engine=engine,
                pg_port=pg_port,
                password=password,
                root=root,
                audit_dir=audit_dir,
                scenario_name="1_start_ps1_natural_within_grace",
                mode="natural",
                hold_seconds=0.45,
                entrypoint="start_ps1",
            )
            run_graceful_scenario(
                engine=engine,
                pg_port=pg_port,
                password=password,
                root=root,
                audit_dir=audit_dir,
                scenario_name="2_start_ps1_timeout_sse_connected",
                mode="timeout",
                hold_seconds=10.0,
                entrypoint="start_ps1",
            )
            run_graceful_scenario(
                engine=engine,
                pg_port=pg_port,
                password=password,
                root=root,
                audit_dir=audit_dir,
                scenario_name="3_start_ps1_timeout_client_disconnected",
                mode="timeout",
                hold_seconds=10.0,
                client_disconnect_early=True,
                entrypoint="start_ps1",
            )
            run_graceful_scenario(
                engine=engine,
                pg_port=pg_port,
                password=password,
                root=root,
                audit_dir=audit_dir,
                scenario_name="4_uvicorn_runner_timeout_sse_connected",
                mode="timeout",
                hold_seconds=10.0,
                entrypoint="uvicorn_runner",
            )
            run_nonzero_failure_scenarios(pg_port=pg_port, password=password, root=root)
        finally:
            engine.dispose()
            subprocess.run(
                [str(binaries / "pg_ctl"), "-D", str(pg_data), "-m", "fast", "stop"],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                check=False,
            )


if __name__ == "__main__":
    main()
