"""Recover only runs created by the opt-in Python text adapter, and coordinate Uvicorn graceful shutdown."""

import asyncio
from contextlib import AsyncExitStack, asynccontextmanager
import logging
from typing import Any, Callable

from repository.text_chat import expire_workflow_interactions, run_change
from sqlalchemy import text
from sqlalchemy.exc import SQLAlchemyError


class ChatShutdownRegistry:
    """管理聊天/AG-UI 后台运行实例，支持在 Uvicorn 强制关闭 SSE 连接前按宽限期排空与中断收尾。"""

    def __init__(self) -> None:
        self._targets: list[Any] = []
        self._drain_lock: asyncio.Lock | None = None

    def register(self, target: Any) -> None:
        if target is not None and target not in self._targets:
            self._targets.append(target)

    async def drain(
        self,
        *,
        grace_seconds: float | None = 0.0,
        force_exit_check: Callable[[], bool] | None = None,
    ) -> None:
        if self._drain_lock is None:
            self._drain_lock = asyncio.Lock()
        async with self._drain_lock:
            targets = [t for t in self._targets if hasattr(t, "shutdown_drain")]
            if not targets:
                return
            await asyncio.gather(
                *(
                    t.shutdown_drain(grace_seconds=grace_seconds, force_exit_check=force_exit_check)
                    for t in targets
                )
            )


def _find_running_uvicorn_server() -> Any | None:
    """从当前调用栈及运行事件循环的任务协程帧中定位宿主 uvicorn.Server 实例（非 Uvicorn 环境返回 None）。"""
    import inspect

    try:
        from uvicorn.server import Server as UvicornServer
    except ImportError:
        return None
    cur_frame = inspect.currentframe()
    try:
        f = cur_frame
        while f is not None:
            candidate = f.f_locals.get("self")
            if isinstance(candidate, UvicornServer):
                return candidate
            f = f.f_back
    finally:
        del cur_frame
    try:
        tasks = list(asyncio.all_tasks())
    except RuntimeError:
        return None
    for task in tasks:
        coro: Any = task.get_coro()
        depth = 0
        while coro is not None and depth < 12:
            frame = getattr(coro, "cr_frame", None)
            if frame is not None:
                candidate = frame.f_locals.get("self")
                if isinstance(candidate, UvicornServer):
                    return candidate
            coro = getattr(coro, "cr_await", None)
            depth += 1
    return None


def _install_uvicorn_pre_shutdown_hook(registry: ChatShutdownRegistry) -> Callable[[], None]:
    """将后台聊天排空挂载到 Uvicorn 宽限期入口（早于 Uvicorn 超时强杀 SSE 请求协程）。"""
    server = _find_running_uvicorn_server()
    if server is None or getattr(server, "_platform_chat_drain_installed", False):
        return lambda: None

    orig_wait = server._wait_tasks_to_complete
    setattr(server, "_platform_chat_drain_installed", True)

    async def _managed_wait_tasks_to_complete() -> None:
        grace = getattr(getattr(server, "config", None), "timeout_graceful_shutdown", None)
        if grace is None:
            natural_grace: float | None = None
        else:
            grace_val = max(0.0, float(grace))
            # 预留收尾窗口用于：取消上游模型/工具流、持久化一次 INTERRUPTED/SERVICE_SHUTDOWN，
            # 以及让仍连接的 SSE 响应写出 run.interrupted 并自然关闭 HTTP 连接。
            reserve = min(0.6, max(0.25, grace_val * 0.25))
            natural_grace = max(0.05, grace_val - reserve) if grace_val > reserve else 0.0

        await registry.drain(
            grace_seconds=natural_grace,
            force_exit_check=lambda: bool(getattr(server, "force_exit", False)),
        )
        await orig_wait()

    server._wait_tasks_to_complete = _managed_wait_tasks_to_complete

    def _uninstall() -> None:
        if getattr(server, "_wait_tasks_to_complete", None) is _managed_wait_tasks_to_complete:
            server._wait_tasks_to_complete = orig_wait
        setattr(server, "_platform_chat_drain_installed", False)

    return _uninstall


def recover_text_runs(engine, code="SERVICE_RESTART"):
    with engine.connect() as db:
        runs = db.execute(
            text("""SELECT id,owner_principal_id FROM newplatform.runtime_run
            WHERE status_cd='VALID' AND run_status IN ('QUEUED','RUNNING')
              AND CAST(result_data AS json)->>'_pythonTextChat'='true'
            ORDER BY accepted_at,id""")
        ).all()
    for run in runs:
        run_change(
            engine,
            {"userId": run.owner_principal_id},
            run.id,
            "run.interrupted",
            {"status": "INTERRUPTED", "code": code},
        )


def text_chat_lifespan(engine, other=None, *, shutdown_registry: ChatShutdownRegistry | None = None):
    @asynccontextmanager
    async def lifespan(app):
        with engine.connect() as db:
            # The lock prevents a second configured Python instance from interrupting live runs.
            acquired = db.execute(
                text("""SELECT pg_try_advisory_lock(
                hashtextextended('runtime:python:text-chat',0))""")
            ).scalar_one()
            db.commit()
            if not acquired:
                logging.getLogger(__name__).error(
                    "获取 PostgreSQL 文本聊天单活锁失败，拒绝重复启动：已有 Python 文本聊天实例正在处理运行"
                )
                raise RuntimeError("已有 Python 文本聊天实例正在处理运行")
            uninstall_hook = (
                _install_uvicorn_pre_shutdown_hook(shutdown_registry)
                if shutdown_registry is not None
                else (lambda: None)
            )
            try:
                recover_text_runs(engine)
                async with AsyncExitStack() as stack:
                    if other is not None:
                        await stack.enter_async_context(other(app))
                    yield
            finally:
                try:
                    uninstall_hook()
                    if shutdown_registry is not None:
                        await shutdown_registry.drain(grace_seconds=0.0)
                    await asyncio.to_thread(recover_text_runs, engine, "SERVICE_SHUTDOWN")
                finally:
                    db.execute(
                        text("""SELECT pg_advisory_unlock(
                        hashtextextended('runtime:python:text-chat',0))""")
                    )
                    db.commit()

    return lifespan


def interaction_timeout_lifespan(engine, other=None, *, poll_seconds=1):
    @asynccontextmanager
    async def lifespan(app):
        stopped = asyncio.Event()

        async def scan():
            while not stopped.is_set():
                try:
                    await asyncio.to_thread(expire_workflow_interactions, engine)
                except SQLAlchemyError as exc:
                    logging.getLogger(__name__).warning(
                        "人工交互超时扫描失败 errorType=%s", type(exc).__name__
                    )
                try:
                    await asyncio.wait_for(stopped.wait(), timeout=poll_seconds)
                except TimeoutError:
                    pass

        async with AsyncExitStack() as stack:
            if other is not None:
                await stack.enter_async_context(other(app))
            task = asyncio.create_task(scan())
            try:
                yield
            finally:
                stopped.set()
                await task

    return lifespan
