"""受控 ASGI 停机与退出码管理入口。

用于替代 Windows 上直接运行裸 `python -m uvicorn`：
1. 捕获受控停机信号（Windows SIGBREAK/SIGINT/SIGTERM；Unix SIGINT/SIGTERM），通过
   `uvicorn.Server.should_exit = True` 触发既有 `ChatShutdownRegistry` 宽限期排空与
   Uvicorn 优雅停机；
2. 正常完成优雅停机后不再重放捕获的信号，避免 Windows CRT 默认信号处理把受控停机变成
   退出码 3，最终稳定返回退出码 0；
3. 严禁掩盖真实故障：配置错误、数据库连接失败、PostgreSQL 文本聊天单活锁拒绝、端口
   占用以及运行期未捕获崩溃均清晰记录日志并保留非零退出码。
"""

from __future__ import annotations

import argparse
import contextlib
import logging
import os
from pathlib import Path
import signal
import sys
from collections.abc import Generator, Sequence
from types import FrameType
from typing import Any

import uvicorn
from uvicorn.server import HANDLED_SIGNALS, STARTUP_FAILURE


DEFAULT_GRACEFUL_SHUTDOWN_SECONDS = 15
_LOGGER = logging.getLogger("uvicorn.error")


def _signal_label(sig: int) -> str:
    try:
        return signal.Signals(sig).name
    except ValueError:
        return str(sig)


def _parse_graceful_timeout(raw: str | None) -> int | float | None:
    if raw is None:
        return DEFAULT_GRACEFUL_SHUTDOWN_SECONDS
    cleaned = raw.strip()
    if not cleaned:
        return DEFAULT_GRACEFUL_SHUTDOWN_SECONDS
    if cleaned.lower() in ("none", "null", "off"):
        return None
    value = float(cleaned)
    if value < 0:
        raise ValueError("宽限停机超时不能为负数")
    return int(value) if value.is_integer() else value


class ManagedUvicornServer(uvicorn.Server):
    """继承自 uvicorn.Server 的受控停机服务器，兼容既有宽限期前置钩子并消除信号重放退出码 3。"""

    def __init__(self, config: uvicorn.Config) -> None:
        super().__init__(config)
        self.graceful_signal_received: int | None = None

    def handle_exit(self, sig: int, frame: FrameType | None) -> None:
        if self.graceful_signal_received is None:
            self.graceful_signal_received = sig
            _LOGGER.info("收到受控停机信号 signal=%s(%d)，开始优雅排空", _signal_label(sig), sig)
        super().handle_exit(sig, frame)

    @contextlib.contextmanager
    def capture_signals(self) -> Generator[None, None, None]:
        """仅负责安装与恢复信号处理器；正常受控停机结束后不调用 signal.raise_signal。"""
        import threading

        if threading.current_thread() is not threading.main_thread():
            yield
            return
        original_handlers = {sig: signal.signal(sig, self.handle_exit) for sig in HANDLED_SIGNALS}
        try:
            yield
        finally:
            for sig, handler in original_handlers.items():
                signal.signal(sig, handler)


def run_server(config: uvicorn.Config) -> int:
    """运行受控 Uvicorn 服务并返回准确进程退出码（正常受控停机返回 0，故障一律非零）。"""
    server = ManagedUvicornServer(config)
    try:
        server.run()
    except SystemExit as exc:
        code = exc.code
        if code is None or code == 0:
            if not server.started:
                _LOGGER.error("服务未完成启动即提前退出，强制返回非零退出码 exitCode=%d", STARTUP_FAILURE)
                return STARTUP_FAILURE
            return 0
        exit_code = code if isinstance(code, int) else 1
        _LOGGER.error("服务异常退出（启动失败、端口占用或生命周期中断）exitCode=%s detail=%s", exit_code, code)
        return exit_code
    except BaseException as exc:
        _LOGGER.exception(
            "服务启动或运行发生未捕获异常 errorType=%s: %s",
            type(exc).__name__,
            exc,
        )
        return 1

    lifespan = getattr(server, "lifespan", None)
    if getattr(lifespan, "shutdown_failed", False) or getattr(lifespan, "error_occurred", False):
        _LOGGER.error("应用生命周期退出阶段发生错误，返回非零退出码")
        return 1
    if server.force_exit:
        _LOGGER.warning("服务因重复强制中断退出（未完成完整优雅停机）exitCode=130")
        return 130
    if not server.started:
        _LOGGER.error("服务未完成启动即退出 exitCode=%d", STARTUP_FAILURE)
        return STARTUP_FAILURE
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="企业智能体平台 Python 后端受控停机启动入口")
    parser.add_argument("--app", default="main:create_app", help="ASGI 应用或工厂导入路径")
    parser.add_argument("--factory", action=argparse.BooleanOptionalAction, default=True, help="是否以应用工厂模式加载")
    parser.add_argument(
        "--app-dir",
        default=str(Path(__file__).resolve().parents[1]),
        help="加入 sys.path 头部的应用目录（默认 server-python）",
    )
    parser.add_argument("--host", default=(os.getenv("NEWPLATFORM_HOST", "").strip() or "127.0.0.1"), help="监听地址")
    parser.add_argument("--port", type=int, default=int(os.getenv("NEWPLATFORM_PORT", "").strip() or "18082"), help="监听端口")
    parser.add_argument(
        "--timeout-graceful-shutdown",
        default=None,
        help="优雅停机宽限秒数（未传时读取 NEWPLATFORM_SHUTDOWN_GRACE_SECONDS，默认 15）",
    )
    parser.add_argument("--access-log", action=argparse.BooleanOptionalAction, default=False, help="是否启用访问日志")
    parser.add_argument("--log-level", default="info", help="Uvicorn 日志级别")
    return parser


def build_config(args: argparse.Namespace) -> uvicorn.Config:
    raw_timeout = (
        args.timeout_graceful_shutdown
        if args.timeout_graceful_shutdown is not None
        else os.getenv("NEWPLATFORM_SHUTDOWN_GRACE_SECONDS")
    )
    graceful_timeout = _parse_graceful_timeout(raw_timeout)
    if args.app_dir:
        resolved_dir = str(Path(args.app_dir).resolve())
        if resolved_dir not in sys.path:
            sys.path.insert(0, resolved_dir)
    return uvicorn.Config(
        args.app,
        host=args.host,
        port=args.port,
        factory=args.factory,
        access_log=args.access_log,
        log_level=args.log_level,
        timeout_graceful_shutdown=graceful_timeout,
    )


def main(argv: Sequence[str] | None = None) -> int:
    if sys.platform == "win32" and not os.getenv("PYTHONIOENCODING"):
        for stream in (sys.stdout, sys.stderr):
            if hasattr(stream, "reconfigure"):
                stream.reconfigure(encoding="utf-8", errors="replace")
    try:
        args = build_parser().parse_args(argv)
        config = build_config(args)
    except SystemExit as exc:
        code = exc.code
        return code if isinstance(code, int) else 1
    except Exception as exc:
        logging.basicConfig(level=logging.INFO, format="%(levelname)s: %(message)s")
        _LOGGER.error("启动参数或配置非法 errorType=%s: %s", type(exc).__name__, exc)
        return 1
    return run_server(config)


if __name__ == "__main__":
    raise SystemExit(main())
