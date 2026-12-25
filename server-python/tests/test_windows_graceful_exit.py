"""Windows 优雅停机与受控退出码管理单元测试。

覆盖：
1. ManagedUvicornServer 收到受控停机信号（SIGBREAK/SIGINT/SIGTERM）后恢复信号处理器且不重放信号，
   正常走完优雅停机后返回退出码 0；
2. 兼容 text_chat_recovery._install_uvicorn_pre_shutdown_hook 自动识别；
3. 异常非零退出保真：配置非法、lifespan 启动失败/单活锁拒绝（SystemExit(3)）、端口占用（SystemExit(3)）、
   运行期未捕获崩溃、lifespan 退出阶段失败、强制二次中断（force_exit）；
4. 真实子进程验证：直接启动 uvicorn_runner.py 处理真实停机信号返回 0、端口占用与配置错误返回非零；
5. Windows 下 server-python/start.ps1 UTF-8 BOM 与 PowerShell 5.1 AST 语法校验。
"""

from __future__ import annotations

import asyncio
from pathlib import Path
import signal
import socket
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from unittest.mock import patch

import uvicorn
from uvicorn.server import STARTUP_FAILURE

from service.text_chat_recovery import (
    ChatShutdownRegistry,
    _install_uvicorn_pre_shutdown_hook,
)
from service.uvicorn_runner import (
    ManagedUvicornServer,
    _parse_graceful_timeout,
    build_config,
    build_parser,
    main as runner_main,
    run_server,
)


SERVER_PYTHON_DIR = Path(__file__).resolve().parents[1]
RUNNER_SCRIPT = SERVER_PYTHON_DIR / "service" / "uvicorn_runner.py"
START_PS1 = SERVER_PYTHON_DIR / "start.ps1"


def _free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return int(s.getsockname()[1])


def _wait_tcp_open(port: int, proc: subprocess.Popen, timeout: float = 10.0) -> None:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if proc.poll() is not None:
            raise AssertionError(f"子进程提前退出 exitCode={proc.returncode}")
        try:
            with socket.create_connection(("127.0.0.1", port), timeout=0.3):
                return
        except OSError:
            time.sleep(0.05)
    raise AssertionError(f"端口 127.0.0.1:{port} 在 {timeout}s 内未就绪")


class ManagedUvicornServerUnitTests(unittest.TestCase):
    def test_capture_signals_restores_handlers_without_re_raising_signal(self):
        """受控停机完成后恢复原信号处理器，绝不调用 signal.raise_signal（根除 Windows 退出码 3）。"""
        cfg = uvicorn.Config(app=lambda s, r, snd: None, access_log=False)
        srv = ManagedUvicornServer(cfg)
        target_sig = getattr(signal, "SIGBREAK", signal.SIGTERM)
        prev_handler = signal.getsignal(target_sig)

        with patch("signal.raise_signal", side_effect=AssertionError("受控停机后不应重放信号")):
            with srv.capture_signals():
                self.assertEqual(signal.getsignal(target_sig), srv.handle_exit)
                srv.handle_exit(target_sig, None)
                self.assertTrue(srv.should_exit)
                self.assertFalse(srv.force_exit)
                self.assertEqual(srv.graceful_signal_received, target_sig)

        self.assertEqual(signal.getsignal(target_sig), prev_handler)

    def test_managed_server_is_recognized_by_chat_shutdown_hook(self):
        """ManagedUvicornServer 继承自 uvicorn.Server，能被既有宽限期钩子直接发现并挂载。"""
        order: list[str] = []

        class _Target:
            async def shutdown_drain(self, *, grace_seconds=0.0, force_exit_check=None):
                order.append(f"drain:{grace_seconds}")

        registry = ChatShutdownRegistry()
        registry.register(_Target())
        cfg = uvicorn.Config(app=lambda s, r, snd: None, timeout_graceful_shutdown=2, access_log=False)
        srv = ManagedUvicornServer(cfg)

        async def orig_wait():
            order.append("orig_wait")

        srv._wait_tasks_to_complete = orig_wait

        async def _drive(self):
            uninstall = _install_uvicorn_pre_shutdown_hook(registry)
            await self._wait_tasks_to_complete()
            uninstall()

        asyncio.run(_drive(srv))
        self.assertEqual(order, ["drain:1.5", "orig_wait"])
        self.assertIs(srv._wait_tasks_to_complete, orig_wait)

    def test_run_server_returns_zero_after_clean_graceful_shutdown(self):
        """正常启动并受控优雅停机完成时返回退出码 0。"""
        cfg = uvicorn.Config(app=lambda s, r, snd: None, access_log=False)

        def fake_run(self):
            self.started = True
            self.should_exit = True
            self.lifespan = type("_LS", (), {"shutdown_failed": False, "error_occurred": False})()

        with patch.object(ManagedUvicornServer, "run", fake_run):
            self.assertEqual(run_server(cfg), 0)

    def test_run_server_preserves_startup_failure_exit_code(self):
        """lifespan 启动失败（含数据库连接失败/单活锁拒绝）或端口占用触发 SystemExit(3) 时原样保留 3。"""
        cfg = uvicorn.Config(app=lambda s, r, snd: None, access_log=False)

        def fake_startup_fail(self):
            raise SystemExit(STARTUP_FAILURE)

        with patch.object(ManagedUvicornServer, "run", fake_startup_fail):
            self.assertEqual(run_server(cfg), STARTUP_FAILURE)

    def test_run_server_returns_nonzero_on_runtime_crash(self):
        """运行期未捕获崩溃必须返回非零退出码 1。"""
        cfg = uvicorn.Config(app=lambda s, r, snd: None, access_log=False)

        def fake_crash(self):
            self.started = True
            raise RuntimeError("模拟运行期未捕获崩溃")

        with patch.object(ManagedUvicornServer, "run", fake_crash):
            self.assertEqual(run_server(cfg), 1)

    def test_run_server_returns_nonzero_on_lifespan_shutdown_failure(self):
        """应用生命周期退出阶段失败时必须返回非零退出码 1。"""
        cfg = uvicorn.Config(app=lambda s, r, snd: None, access_log=False)

        def fake_shutdown_err(self):
            self.started = True
            self.lifespan = type("_LS", (), {"shutdown_failed": True, "error_occurred": True})()

        with patch.object(ManagedUvicornServer, "run", fake_shutdown_err):
            self.assertEqual(run_server(cfg), 1)

    def test_run_server_returns_nonzero_on_force_exit(self):
        """连续两次 SIGINT 触发 force_exit 时返回非零退出码 130。"""
        cfg = uvicorn.Config(app=lambda s, r, snd: None, access_log=False)

        def fake_force_exit(self):
            self.started = True
            self.force_exit = True

        with patch.object(ManagedUvicornServer, "run", fake_force_exit):
            self.assertEqual(run_server(cfg), 130)

    def test_run_server_returns_nonzero_if_never_started(self):
        """既未抛异常也未进入 started 状态时，返回 STARTUP_FAILURE 绝不误报 0。"""
        cfg = uvicorn.Config(app=lambda s, r, snd: None, access_log=False)

        with patch.object(ManagedUvicornServer, "run", lambda self: None):
            self.assertEqual(run_server(cfg), STARTUP_FAILURE)

    def test_invalid_timeout_argument_returns_nonzero(self):
        """非法宽限期配置返回非零退出码 1。"""
        self.assertEqual(runner_main(["--timeout-graceful-shutdown", "-5"]), 1)
        self.assertEqual(runner_main(["--timeout-graceful-shutdown", "not-a-number"]), 1)
        self.assertIsNone(_parse_graceful_timeout("none"))
        self.assertEqual(_parse_graceful_timeout("2"), 2)
        self.assertEqual(_parse_graceful_timeout("2.5"), 2.5)

    def test_build_config_defaults_disable_access_log(self):
        """默认装配保持关闭访问日志与 factory 模式契约。"""
        args = build_parser().parse_args([])
        cfg = build_config(args)
        self.assertFalse(cfg.access_log)
        self.assertTrue(cfg.factory)
        self.assertEqual(cfg.host, "127.0.0.1")


class ManagedUvicornSubprocessTests(unittest.TestCase):
    def test_real_subprocess_graceful_signal_exits_zero(self):
        """真实子进程运行 uvicorn_runner.py，收到系统停机信号后优雅退出且退出码为 0。"""
        with tempfile.TemporaryDirectory(prefix="uv-runner-ok-") as td:
            app_file = Path(td) / "mini_app.py"
            app_file.write_text(
                "from contextlib import asynccontextmanager\n"
                "from fastapi import FastAPI\n"
                "@asynccontextmanager\n"
                "async def _ls(_app):\n"
                "    yield\n"
                "def create_app():\n"
                "    app = FastAPI(lifespan=_ls)\n"
                "    @app.get('/ping')\n"
                "    def ping():\n"
                "        return {'ok': True}\n"
                "    return app\n",
                encoding="utf-8",
            )
            port = _free_port()
            flags = subprocess.CREATE_NEW_PROCESS_GROUP if sys.platform == "win32" else 0
            proc = subprocess.Popen(
                [
                    sys.executable,
                    str(RUNNER_SCRIPT),
                    "--app", "mini_app:create_app",
                    "--factory",
                    "--app-dir", td,
                    "--host", "127.0.0.1",
                    "--port", str(port),
                    "--timeout-graceful-shutdown", "2",
                    "--no-access-log",
                ],
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                text=True,
                encoding="utf-8",
                errors="replace",
                creationflags=flags,
            )
            try:
                _wait_tcp_open(port, proc)
                if sys.platform == "win32":
                    proc.send_signal(signal.CTRL_BREAK_EVENT)
                else:
                    proc.send_signal(signal.SIGTERM)
                rc = proc.wait(timeout=10)
                output = proc.stdout.read() if proc.stdout else ""
            finally:
                if proc.poll() is None:
                    proc.kill()
                    proc.wait(timeout=5)
                if proc.stdout:
                    proc.stdout.close()

            self.assertEqual(rc, 0, output)
            self.assertIn("Application shutdown complete.", output)
            self.assertIn("Finished server process", output)
            self.assertNotIn("Traceback (most recent call last)", output)

    def test_real_subprocess_port_in_use_exits_nonzero(self):
        """监听端口已被占用时，真实子进程返回非零退出码（STARTUP_FAILURE=3）。"""
        with tempfile.TemporaryDirectory(prefix="uv-runner-port-") as td:
            app_file = Path(td) / "mini_app.py"
            app_file.write_text(
                "from fastapi import FastAPI\n"
                "def create_app():\n"
                "    return FastAPI()\n",
                encoding="utf-8",
            )
            with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as occupied:
                occupied.bind(("127.0.0.1", 0))
                occupied.listen(1)
                port = int(occupied.getsockname()[1])
                res = subprocess.run(
                    [
                        sys.executable,
                        str(RUNNER_SCRIPT),
                        "--app", "mini_app:create_app",
                        "--factory",
                        "--app-dir", td,
                        "--host", "127.0.0.1",
                        "--port", str(port),
                    ],
                    capture_output=True,
                    text=True,
                    encoding="utf-8",
                    errors="replace",
                    timeout=15,
                )
            self.assertEqual(res.returncode, STARTUP_FAILURE, res.stdout + res.stderr)

    def test_real_subprocess_factory_error_exits_nonzero(self):
        """应用工厂配置校验失败时，真实子进程返回非零退出码 1 并记录原因。"""
        with tempfile.TemporaryDirectory(prefix="uv-runner-badcfg-") as td:
            app_file = Path(td) / "bad_app.py"
            app_file.write_text(
                "def create_app():\n"
                "    raise ValueError('配置非法测试错误')\n",
                encoding="utf-8",
            )
            res = subprocess.run(
                [
                    sys.executable,
                    str(RUNNER_SCRIPT),
                    "--app", "bad_app:create_app",
                    "--factory",
                    "--app-dir", td,
                    "--host", "127.0.0.1",
                    "--port", str(_free_port()),
                ],
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
                timeout=15,
            )
            self.assertEqual(res.returncode, 1, res.stdout + res.stderr)
            self.assertIn("配置非法测试错误", res.stdout + res.stderr)

    @unittest.skipUnless(sys.platform == "win32", "仅在 Windows 校验 start.ps1 BOM 与 PowerShell 5.1 AST")
    def test_start_ps1_utf8_bom_and_powershell51_ast(self):
        """start.ps1 必须保留 UTF-8 with BOM 且通过 Windows PowerShell 5.1 AST 语法解析。"""
        raw = START_PS1.read_bytes()
        self.assertTrue(raw.startswith(b"\xef\xbb\xbf"), "start.ps1 缺少 UTF-8 BOM")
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
        self.assertEqual(res.returncode, 0, res.stdout + res.stderr)


if __name__ == "__main__":
    unittest.main()
