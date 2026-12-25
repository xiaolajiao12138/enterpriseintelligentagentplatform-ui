"""AG-UI 1.0 协议适配器与持久 Run 事件流服务。

对齐 Java 主后端：
- AgUiController.java（POST /api/ag-ui/sessions/{id}/runs、GET /api/ag-ui/runs/{id}/events）
- AgUiEventAdapter.java（平台持久事件 -> AG-UI 1.0 官方事件投影与 Schema 校验）
- RunService.startCreation / agUiRun / events（持久化 Run、幂等防重、游标复读与心跳）
"""

from __future__ import annotations

import asyncio
from contextlib import aclosing
from datetime import datetime, timezone
import json
import logging
from time import monotonic
from typing import Any, AsyncIterator, Callable
from uuid import uuid4

from sqlalchemy import text

from repository.bootstrap import lock
from repository.knowledge_documents import database_file
from repository.model_resources import directory_row, snapshots
from repository.text_chat import TERMINAL, append_event, instant, owned, read_events, store_message
from service.creation import (
    CREATION_MODE,
    CREATION_RESOURCE_TYPES,
    PLANNING_TOOLS,
    CreationService,
    planning_instructions,
    validate_ag_ui_event,
    validate_ag_ui_input,
)
from service.knowledge_documents import require_file_reader
from service.local_session import SessionError
from service.model_resources import require

_LOG = logging.getLogger(__name__)
HEARTBEAT_SECONDS = 15.0


def _is_api_key(actor: dict[str, Any]) -> bool:
    return bool(actor.get('apiKeyId')) or str(actor.get('userId') or '').startswith('api-key:')


def _as_dict(value: Any) -> dict[str, Any]:
    return dict(value) if isinstance(value, dict) else {}


def _as_text(mapping: Any, key: str, default: str = '') -> str:
    if not isinstance(mapping, dict):
        return default
    raw = mapping.get(key)
    if raw is None:
        return default
    text_val = str(raw)
    return text_val if text_val else default


def _as_strings(value: Any) -> list[str]:
    if not isinstance(value, list):
        return []
    return [str(item) for item in value if item is not None and str(item).strip()]


def _parse_epoch_millis(timestamp: Any) -> int | None:
    """将 ISO-8601 时间字符串或整数时间戳统一转换为 Unix 毫秒整数。"""
    if isinstance(timestamp, int) and not isinstance(timestamp, bool):
        return timestamp
    if isinstance(timestamp, str) and timestamp.strip():
        dt = datetime.fromisoformat(timestamp.strip().replace('Z', '+00:00'))
        if dt.tzinfo is None:
            dt = dt.replace(tzinfo=timezone.utc)
        return int(dt.timestamp() * 1000)
    return None


def parse_ag_ui_cursor(after: int = 0, last_event_id: str | None = None) -> int:
    """解析 AG-UI 订阅游标（优先正数 after，其次 Last-Event-ID 头，对齐 AgUiController.cursor）。"""
    if after < 0:
        raise SessionError(400, 'VALIDATION_FAILED', 'after不能为负数')
    if after > 0 or not last_event_id or not last_event_id.strip():
        return after
    try:
        return max(0, int(last_event_id.strip()))
    except ValueError:
        raise SessionError(400, 'VALIDATION_FAILED', 'Last-Event-ID无效') from None


def project_ag_ui_event(run_doc: dict[str, Any], source_event: dict[str, Any]) -> dict[str, Any]:
    """将平台持久 runtime_event 映射为严格符合 AG-UI 1.0 官方 Schema 的事件字典。"""
    event_type = _as_text(source_event, 'type')
    thread_id = _as_text(run_doc, 'sessionId') or _as_text(run_doc, 'session_id')
    request_id = _as_text(run_doc, 'clientRequestId') or _as_text(run_doc, 'client_request_id')
    business_run_id = _as_text(run_doc, 'id')
    resource_id = _as_text(run_doc, 'resourceId') or _as_text(run_doc, 'entry_resource_id')
    sequence = int(source_event.get('sequence') or 0)
    payload = _as_dict(source_event.get('payload'))

    event: dict[str, Any] = {}
    metadata: dict[str, Any] = {
        'businessRunId': business_run_id,
        'sequence': sequence,
        'sourceType': event_type,
        'sessionId': thread_id,
        'resourceId': resource_id,
    }

    if event_type == 'run.accepted':
        event['type'] = 'RUN_STARTED'
        event['protocolVersion'] = '1.0'
        event['threadId'] = thread_id
        event['runId'] = request_id
    elif event_type == 'message.started':
        event['type'] = 'TEXT_MESSAGE_START'
        event['messageId'] = _as_text(payload, 'messageId')
        event['role'] = 'assistant'
    elif event_type == 'message.delta':
        event['type'] = 'TEXT_MESSAGE_CONTENT'
        event['messageId'] = _as_text(payload, 'messageId')
        event['delta'] = _as_text(payload, 'delta')
    elif event_type == 'message.completed':
        event['type'] = 'TEXT_MESSAGE_END'
        event['messageId'] = _as_text(payload, 'messageId')
    elif event_type == 'creation.state':
        event['type'] = 'STATE_SNAPSHOT'
        event['snapshot'] = {'creation': payload}
    elif event_type in ('run.completed', 'run.cancelled'):
        event['type'] = 'RUN_FINISHED'
        event['threadId'] = thread_id
        event['runId'] = request_id
        event['outcome'] = {'type': 'cancelled' if event_type == 'run.cancelled' else 'success'}
        event['result'] = payload.get('result') if isinstance(payload.get('result'), dict) else {}
    elif event_type in ('run.failed', 'run.interrupted'):
        event['type'] = 'RUN_ERROR'
        event['code'] = _as_text(payload, 'code', 'RUN_FAILED')
        event['message'] = '运行未成功结束，请核对持久回执；可明确选择当前模型仅问答或重新预览剩余项。'
        metadata['result'] = payload.get('result') if isinstance(payload.get('result'), dict) else {}
    else:
        tool_name = _as_text(payload, 'name')
        is_planning = tool_name in PLANNING_TOOLS
        if is_planning and event_type == 'tool.started':
            event['type'] = 'TOOL_CALL_START'
            event['toolCallId'] = _as_text(payload, 'callId')
            event['toolCallName'] = tool_name
        elif is_planning and event_type == 'tool.arguments':
            event['type'] = 'TOOL_CALL_ARGS'
            event['toolCallId'] = _as_text(payload, 'callId')
            event['delta'] = json.dumps(payload.get('arguments') if isinstance(payload.get('arguments'), dict) else {}, ensure_ascii=False)
        elif is_planning and event_type == 'tool.ended':
            event['type'] = 'TOOL_CALL_END'
            event['toolCallId'] = _as_text(payload, 'callId')
        elif is_planning and event_type in ('tool.completed', 'tool.failed'):
            call_id = _as_text(payload, 'callId')
            result_obj = payload.get('result')
            if result_obj is None:
                result_obj = {'state': payload.get('state', 'FAILED')}
            event['type'] = 'TOOL_CALL_RESULT'
            event['messageId'] = f'tool-result-{call_id}'
            event['toolCallId'] = call_id
            event['content'] = json.dumps(result_obj, ensure_ascii=False)
        else:
            event['type'] = 'CUSTOM'
            if event_type == 'creation.a2ui':
                event['name'] = 'platform.a2ui.v0_8'
            elif event_type == 'interaction.required':
                event['name'] = 'platform.interaction'
            else:
                event['name'] = f'platform.{event_type}'
            event['value'] = payload

    event['metadata'] = metadata
    ts_ms = _parse_epoch_millis(source_event.get('timestamp'))
    if ts_ms is not None:
        event['timestamp'] = ts_ms

    validate_ag_ui_event(event)
    return event


def format_ag_ui_sse(sequence: int, projected_event: dict[str, Any]) -> str:
    """将 AG-UI 事件序列化为标准 SSE 帧（id 为纯业务 sequence，event 为 AG-UI type）。"""
    return (
        f"id: {int(sequence)}\n"
        f"event: {projected_event['type']}\n"
        f"data: {json.dumps(projected_event, ensure_ascii=False)}\n\n"
    )


def format_keepalive_sse() -> str:
    """心跳注释帧，不占用业务序号。"""
    return ':keepalive\n\n'


class AgUiService:
    """AG-UI 1.0 运行协调与持久 SSE 观察服务。"""

    def __init__(
        self,
        engine,
        creation: CreationService,
        *,
        text_model: Callable[..., Any] | None = None,
        planner: Callable[..., Any] | None = None,
        event_reader: Callable[..., tuple[list[dict[str, Any]], bool, int]] | None = None,
        poll_interval: float = 0.05,
        heartbeat_seconds: float = HEARTBEAT_SECONDS,
    ):
        self.engine = engine
        self.creation = creation
        self.text_model = text_model
        self.planner = planner
        self._event_reader = event_reader or read_events
        self._poll_interval = poll_interval
        self._heartbeat_seconds = heartbeat_seconds
        self.tasks: dict[str, asyncio.Task] = {}

    def accept_creation_run(self, actor: dict[str, Any], session_id: str, body: dict[str, Any]) -> tuple[dict[str, Any], bool]:
        """校验 AG-UI RunAgentInput 并幂等受理 ASSISTED_CREATION Run（对齐 AgUiController.start + RunService.startCreation）。"""
        if _is_api_key(actor):
            raise SessionError(403, 'PERMISSION_DENIED', '开放 Key 不支持资源创建')
        if not isinstance(body, dict):
            raise SessionError(422, 'PROTOCOL_INVALID', '消息不符合固定协议 Schema')
        validate_ag_ui_input(body)
        if body.get('threadId') != session_id:
            raise SessionError(422, 'PROTOCOL_INVALID', 'threadId 与本人会话不匹配')
        messages = body.get('messages')
        if not isinstance(messages, list) or not messages:
            raise SessionError(422, 'PROTOCOL_INVALID', '需要本次用户正文')
        last = _as_dict(messages[-1])
        user_text = last.get('content')
        if last.get('role') != 'user' or not isinstance(user_text, str) or not user_text.strip():
            raise SessionError(422, 'PROTOCOL_INVALID', '末条须为非空用户文本；客户端历史和系统提示不会参与执行')

        forwarded = _as_dict(body.get('forwardedProps'))
        creation_context = _as_dict(forwarded.get('creationContext'))
        if not {'resourceType'}.issuperset(creation_context.keys()) or (
            creation_context and _as_text(creation_context, 'resourceType') not in CREATION_RESOURCE_TYPES
        ):
            raise SessionError(422, 'VALIDATION_FAILED', '创建上下文无效')

        client_request_id = _as_text(body, 'runId').strip()
        if not client_request_id:
            raise SessionError(400, 'VALIDATION_FAILED', 'clientRequestId不能为空')

        requested_resource = _as_text(forwarded, 'resourceId').strip()
        raw_attachments = forwarded.get('attachmentIds')
        if raw_attachments is None:
            attachment_ids: list[str] = []
        elif isinstance(raw_attachments, list) and all(isinstance(x, str) and x.strip() for x in raw_attachments):
            attachment_ids = list(dict.fromkeys(raw_attachments))
        else:
            raise SessionError(422, 'VALIDATION_FAILED', '附件标识无效')

        with self.engine.begin() as db:
            lock(db, 'runtime:session:' + session_id)
            session = owned(db, 'chat_session', session_id, actor)
            resource_id = requested_resource or (session['entry_resource_id'] or '')
            existing = db.execute(text("""
                SELECT * FROM newplatform.runtime_run
                WHERE session_id=:session AND client_request_id=:key AND status_cd='VALID'
            """), {'session': session_id, 'key': client_request_id}).mappings().first()
            if existing is not None:
                prev_result = _as_dict(json.loads(existing['result_data'] or '{}'))
                prev_req = _as_dict(prev_result.get('creationRequest'))
                prev_ctx = _as_dict(prev_req.get('context'))
                prev_attachments = db.execute(text("""
                    SELECT file_id FROM newplatform.runtime_run_attachment
                    WHERE run_id=:run AND status_cd='VALID' ORDER BY ordinal,file_id
                """), {'run': existing['id']}).scalars().all()
                if (
                    existing['entry_resource_id'] != resource_id
                    or (existing['input_text'] or '') != user_text
                    or list(prev_attachments) != attachment_ids
                    or existing['execution_mode'] != CREATION_MODE
                    or prev_ctx != creation_context
                ):
                    raise SessionError(409, 'ACTION_CONFLICT', '请求键已用于不同内容或模式')
                return dict(existing), False

            if not resource_id:
                raise SessionError(422, 'VALIDATION_FAILED', '问答与创建必须选择已发布模型')
            chosen = directory_row(db, resource_id)
            require(db, chosen, actor, resource_id, 'USE')
            if chosen['resource_type'] != 'MODEL' or not chosen['published_revision_id'] or chosen['lifecycle_status'] != 'PUBLISHED':
                raise SessionError(422, 'VALIDATION_FAILED', '问答与创建必须选择已发布模型')

            # 校验附件读取权限并按所有者排序加锁
            files: dict[str, Any] = {}
            for file_id in attachment_ids:
                file_row = database_file(db, file_id)
                if file_row is None:
                    raise SessionError(404, 'NOT_FOUND', '记录不存在或已删除')
                files[file_id] = file_row
            for owner_id in sorted({f['owner_principal_id'] for f in files.values()}):
                lock(db, 'personal-files:' + owner_id)
            for file_id in attachment_ids:
                file_row = database_file(db, file_id)
                if file_row is None:
                    raise SessionError(404, 'NOT_FOUND', '记录不存在或已删除')
                require_file_reader(db, actor, file_row, file_id)

            run_id = str(uuid4())
            initial_result = {'creationRequest': {'context': creation_context}}
            row = db.execute(text("""
                INSERT INTO newplatform.runtime_run
                  (id,session_id,entry_resource_id,owner_principal_id,request_id,api_key_id,
                   client_request_id,execution_mode,run_status,last_sequence,cancel_requested,
                   input_text,result_data,accepted_at,business_updated_at,created_at,updated_at)
                VALUES
                  (:id,:session,:entry,:owner,:req,NULL,:key,:mode,'QUEUED',0,FALSE,
                   :input,:result,now(),now(),now(),now())
                RETURNING *
            """), {
                'id': run_id,
                'session': session_id,
                'entry': resource_id,
                'owner': actor['userId'],
                'req': actor.get('requestId', ''),
                'key': client_request_id,
                'mode': CREATION_MODE,
                'input': user_text,
                'result': json.dumps(initial_result, ensure_ascii=False),
            }).mappings().one()
            db.execute(text("""
                INSERT INTO newplatform.runtime_run_resource
                  (run_id,resource_id,revision_id,is_entry,created_at,updated_at)
                VALUES (:run,:res,:rev,TRUE,now(),now())
            """), {'run': run_id, 'res': resource_id, 'rev': chosen['published_revision_id']})
            db.execute(text('UPDATE newplatform.chat_session SET updated_at=now() WHERE id=:session'), {'session': session_id})
            if attachment_ids:
                db.execute(text("""
                    INSERT INTO newplatform.runtime_run_attachment
                      (run_id,file_id,ordinal,created_at,updated_at)
                    SELECT :run,id,ordinal-1,now(),now()
                    FROM unnest(CAST(:files AS text[])) WITH ORDINALITY AS items(id,ordinal)
                """), {'run': run_id, 'files': attachment_ids})
            store_message(db, row, 'user', user_text)
            append_event(db, row, 'run.accepted', {'status': 'QUEUED', 'resourceId': resource_id})
            fresh = db.execute(text("SELECT * FROM newplatform.runtime_run WHERE id=:id"), {'id': run_id}).mappings().one()
            return dict(fresh), True

    def require_ag_ui_run(self, actor: dict[str, Any], run_id: str) -> dict[str, Any]:
        """校验目标 Run 归属本人、非 API Key 且为 ASSISTED_CREATION（对齐 RunService.agUiRun）。"""
        if _is_api_key(actor):
            raise SessionError(403, 'PERMISSION_DENIED', '开放 Key 不支持创建协议')
        with self.engine.connect() as db:
            row = owned(db, 'runtime_run', run_id, actor)
        if row['execution_mode'] != CREATION_MODE:
            raise SessionError(409, 'TRANSPORT_MISMATCH', '该运行使用原平台事件流')
        return dict(row)

    def schedule_run(self, actor: dict[str, Any], run_row: dict[str, Any]) -> None:
        """在事件循环中异步调度创建规划任务。"""
        run_id = run_row['id']
        if run_id in self.tasks:
            return
        task = asyncio.create_task(self.execute_creation_run(actor, run_row))
        self.tasks[run_id] = task

        def _cleanup(done: asyncio.Task) -> None:
            if self.tasks.get(run_id) is done:
                self.tasks.pop(run_id, None)

        task.add_done_callback(_cleanup)

    def _emit_run_event(self, run_id: str, event_type: str, payload: dict[str, Any]) -> None:
        def _work(db):
            run = self.creation.store.get_run(db, run_id)
            self.creation.store.emit_event(db, run, event_type, payload)

        self.creation.store.run_in_lock([f'runtime:run:{run_id}'], _work)

    async def execute_creation_run(self, actor: dict[str, Any], run_row: dict[str, Any]) -> None:
        """执行 ASSISTED_CREATION 规划流程：调用注入规划器或文本模型，产出提案后进入 WAITING_INPUT 预览。"""
        run_id = run_row['id']
        try:
            def _start(db):
                run = self.creation.store.get_run(db, run_id)
                if run['run_status'] in TERMINAL or run.get('cancel_requested'):
                    return False
                run = self.creation.store.save_run_fields(db, run_id, status='RUNNING', mark_started=True)
                self.creation.store.emit_event(db, run, 'run.started', {'status': 'RUNNING'})
                return True

            started = await asyncio.to_thread(self.creation.store.run_in_lock, [f'runtime:run:{run_id}'], _start)
            if not started:
                return

            result_data = _as_dict(json.loads(run_row.get('result_data') or '{}'))
            req_meta = _as_dict(result_data.get('creationRequest'))
            context = _as_dict(req_meta.get('context'))
            user_input = _as_text(req_meta, 'pendingInput') or _as_text(run_row, 'input_text')

            if self.planner is not None:
                outcome = self.planner(actor, run_row, self.creation, lambda t, p: self._emit_run_event(run_id, t, p))
                if asyncio.iscoroutine(outcome):
                    outcome = await outcome
                outcome_dict = outcome if isinstance(outcome, dict) else {}
                with self.engine.connect() as db:
                    fresh_run = self.creation.store.get_run(db, run_id)
                    proposal = self.creation._for_run(db, fresh_run)
                if proposal is not None:
                    await asyncio.to_thread(self.creation.preview, actor, proposal.id)
                    return
                await asyncio.to_thread(self.creation.finish_run, run_id, 'COMPLETED', outcome_dict, '')
                return

            if self.text_model is None:
                raise SessionError(503, 'MODEL_UNAVAILABLE', '对话创建模型服务未配置')

            with self.engine.connect() as db:
                res = directory_row(db, run_row['entry_resource_id'])
                model_cfg = snapshots(db, [res['published_revision_id']])[res['published_revision_id']]['config']

            msg_id = f'{run_id}:reply'
            await asyncio.to_thread(self._emit_run_event, run_id, 'message.started', {'messageId': msg_id})
            chunks: list[str] = []
            history = [{'role': 'system', 'content': planning_instructions(context)}]
            async with aclosing(self.text_model(model_cfg, user_input, history)) as stream:
                async for delta in stream:
                    if isinstance(delta, str) and delta:
                        chunks.append(delta)
                        await asyncio.to_thread(self._emit_run_event, run_id, 'message.delta', {'messageId': msg_id, 'delta': delta})
            await asyncio.to_thread(self._emit_run_event, run_id, 'message.completed', {'messageId': msg_id})

            with self.engine.connect() as db:
                fresh_run = self.creation.store.get_run(db, run_id)
                proposal = self.creation._for_run(db, fresh_run)
            if proposal is not None:
                await asyncio.to_thread(self.creation.preview, actor, proposal.id)
                return
            await asyncio.to_thread(self.creation.finish_run, run_id, 'COMPLETED', {'text': ''.join(chunks)}, '')
        except asyncio.CancelledError:
            if getattr(self, '_shutting_down', False):
                await asyncio.shield(
                    asyncio.to_thread(self.creation.finish_run, run_id, 'INTERRUPTED', {}, 'SERVICE_SHUTDOWN')
                )
                return
            await asyncio.to_thread(self.creation.finish_run, run_id, 'CANCELLED', {}, 'CANCELLED')
            raise
        except Exception as exc:
            code = exc.code if isinstance(exc, SessionError) else 'RUN_FAILED'
            _LOG.warning('AG-UI 创建运行失败 runId=%s code=%s errorType=%s', run_id, code, type(exc).__name__)
            await asyncio.to_thread(self.creation.finish_run, run_id, 'FAILED', {}, code)
        finally:
            cur = asyncio.current_task()
            if cur is not None and self.tasks.get(run_id) is cur:
                self.tasks.pop(run_id, None)

    async def shutdown_drain(self, *, grace_seconds: float | None = 0.0, force_exit_check=None) -> None:
        """优雅停机排空 AG-UI 创建规划后台任务。"""
        if self.tasks and (grace_seconds is None or grace_seconds > 0):
            deadline = None if grace_seconds is None else (monotonic() + grace_seconds)
            while self.tasks:
                if force_exit_check is not None and force_exit_check():
                    break
                active = [t for t in list(self.tasks.values()) if not t.done()]
                if not active:
                    break
                if deadline is None:
                    timeout = 0.1
                else:
                    remaining = deadline - monotonic()
                    if remaining <= 0:
                        break
                    timeout = min(0.1, remaining)
                await asyncio.wait(active, timeout=timeout)

        self._shutting_down = True
        remaining_items = [(rid, t) for rid, t in list(self.tasks.items()) if not t.done()]
        if remaining_items:
            for _rid, task in remaining_items:
                task.cancel()
            await asyncio.gather(*(t for _, t in remaining_items), return_exceptions=True)
            for rid, task in remaining_items:
                if self.tasks.get(rid) is task:
                    self.tasks.pop(rid, None)

    async def stream_events(
        self,
        actor: dict[str, Any],
        run_id: str,
        after: int = 0,
    ) -> AsyncIterator[str]:
        """按游标持续回放并转换持久事件为 AG-UI 1.0 SSE 帧流（断线不取消执行）。"""
        run_doc = await asyncio.to_thread(self.require_ag_ui_run, actor, run_id)
        cursor = max(0, int(after))
        last_frame = monotonic()
        while True:
            events, ended, latest = await asyncio.to_thread(self._event_reader, self.engine, actor, run_id, cursor)
            if ended and run_doc.get('run_status') not in TERMINAL:
                run_doc = {**run_doc, 'run_status': 'COMPLETED'}
            for source_event in events:
                seq = int(source_event.get('sequence') or 0)
                cursor = max(cursor, seq)
                last_frame = monotonic()
                visible = await asyncio.to_thread(self.creation.visible_event, actor, run_doc, source_event)
                projected = project_ag_ui_event(run_doc, visible)
                yield format_ag_ui_sse(seq, projected)
            if ended and cursor >= latest:
                return
            if not events:
                if monotonic() - last_frame >= self._heartbeat_seconds:
                    last_frame = monotonic()
                    yield format_keepalive_sse()
                await asyncio.sleep(self._poll_interval)
