"""能力中心 HTTP/SSE 路由（对齐 Java CapabilityController）。

说明：脚本版本上传（POST /api/scripts/{id}/versions）与 Skill 包导入/预览/下载
已在 controller/local_session.py 中挂载，本模块挂载其余能力探测、工具调用、MCP 发现与语音路由。
"""

from __future__ import annotations

from datetime import datetime, timezone
import json
from typing import Any, Iterator
from uuid import uuid4

from fastapi import Body, File, Form, Request, UploadFile
from fastapi.responses import StreamingResponse

from service.capabilities import (
    MAX_AUDIO_UPLOAD_BYTES,
    discover_mcp_tools,
    invoke_capability,
    list_java_tools,
    prepare_model_check,
    prepare_tool_invoke,
    prepare_voice_model,
    run_voice_synthesize,
    stream_model_check,
    stream_voice_transcribe,
)
from service.local_session import SessionError


def _format_sse_event(run_id: str, sequence: int, event_type: str, payload: dict[str, Any]) -> str:
    """按 Java CapabilityController.event 契约编码单个 SSE 帧。"""
    envelope = {
        'eventId': f'{run_id}:{sequence}',
        'runId': run_id,
        'sequence': sequence,
        'type': event_type,
        'timestamp': datetime.now(timezone.utc).isoformat().replace('+00:00', 'Z'),
        'payload': payload,
    }
    return f'id:{sequence}\nevent:{event_type}\ndata:{json.dumps(envelope, ensure_ascii=False)}\n\n'


def _capability_sse_stream(run_id: str, resource_id: str, producer) -> Iterator[str]:
    """统一能力执行 SSE 生命周期：capability.accepted → capability.result* → terminal / failure。"""
    seq = 1
    yield _format_sse_event(run_id, seq, 'capability.accepted', {'resourceId': resource_id})
    try:
        for item in producer():
            seq += 1
            yield _format_sse_event(run_id, seq, 'capability.result', item)
        seq += 1
        yield _format_sse_event(run_id, seq, 'terminal', {'status': 'SUCCEEDED'})
    except Exception as exc:
        if isinstance(exc, SessionError):
            code, message = exc.code, exc.message
        else:
            code, message = 'CAPABILITY_FAILED', f'能力执行失败（{type(exc).__name__}）'
        seq += 1
        yield _format_sse_event(run_id, seq, 'failure', {'code': code, 'message': message, 'traceId': run_id})
        seq += 1
        yield _format_sse_event(run_id, seq, 'terminal', {'status': 'FAILED'})


def mount_capabilities(
    router,
    engine,
    access,
    error,
    *,
    allowed_origins=None,
    encryption_key=None,
    gims_config=None,
    http_transport=None,
    mcp_transport=None,
    java_tools=None,
):
    """向 /api 路由器挂载能力中心路由：java-tools、工具调用、模型探测、MCP 发现与语音转写/合成。"""

    @router.get('/java-tools')
    def capability_java_tools(request: Request):
        try:
            actor = access(request)
            return list_java_tools(actor, java_tools=java_tools)
        except SessionError as exc:
            return error(request, exc, protected=True)

    @router.post('/tools/{identifier}/invoke')
    def capability_tool_invoke(identifier: str, request: Request, body: dict = Body(...)):
        try:
            actor = access(request)
            if not isinstance(body, dict) or not isinstance(body.get('arguments'), dict):
                raise SessionError(422, 'VALIDATION_FAILED', 'arguments 必须为对象')
            snapshot = prepare_tool_invoke(engine, actor, identifier)
        except SessionError as exc:
            return error(request, exc, protected=True)

        run_id = str(uuid4())
        arguments = body['arguments']

        def produce():
            yield invoke_capability(
                engine,
                actor,
                identifier,
                arguments,
                resource_snapshot=snapshot,
                run_id=run_id,
                allowed_origins=allowed_origins,
                encryption_key=encryption_key,
                gims_config=gims_config,
                http_transport=http_transport,
                mcp_transport=mcp_transport,
                java_tools=java_tools,
            )

        return StreamingResponse(
            _capability_sse_stream(run_id, identifier, produce),
            media_type='text/event-stream',
        )

    @router.post('/models/{identifier}/check')
    def capability_model_check(identifier: str, request: Request):
        try:
            actor = access(request)
            resource = prepare_model_check(engine, actor, identifier)
        except SessionError as exc:
            return error(request, exc, protected=True)

        run_id = str(uuid4())

        def produce():
            yield from stream_model_check(
                engine,
                actor,
                resource,
                run_id,
                encryption_key=encryption_key,
                http_transport=http_transport,
            )

        return StreamingResponse(
            _capability_sse_stream(run_id, identifier, produce),
            media_type='text/event-stream',
        )

    @router.post('/mcp-connections/{identifier}/discover')
    def capability_mcp_discover(identifier: str, request: Request):
        try:
            actor = access(request)
            return discover_mcp_tools(
                engine,
                actor,
                identifier,
                encryption_key=encryption_key,
                http_transport=http_transport,
                mcp_transport=mcp_transport,
            )
        except SessionError as exc:
            return error(request, exc, protected=True)

    @router.post('/voice/transcribe')
    def capability_voice_transcribe(
        request: Request,
        file: UploadFile = File(...),
        modelId: str = Form(...),
    ):
        try:
            actor = access(request)
            if not isinstance(modelId, str) or not modelId.strip():
                raise SessionError(422, 'VALIDATION_FAILED', 'modelId 不能为空')
            resource = prepare_voice_model(engine, actor, modelId)
            audio_bytes = file.file.read(MAX_AUDIO_UPLOAD_BYTES + 1)
            if len(audio_bytes) > MAX_AUDIO_UPLOAD_BYTES:
                raise SessionError(422, 'VALIDATION_FAILED', '音频文件超过 32 MiB 上限')
        except SessionError as exc:
            return error(request, exc, protected=True)

        run_id = str(uuid4())
        filename = file.filename or 'audio.wav'
        mime = file.content_type or 'application/octet-stream'

        def produce():
            yield from stream_voice_transcribe(
                engine,
                resource,
                run_id,
                filename,
                mime,
                audio_bytes,
                encryption_key=encryption_key,
                http_transport=http_transport,
            )

        return StreamingResponse(
            _capability_sse_stream(run_id, modelId, produce),
            media_type='text/event-stream',
        )

    @router.post('/voice/synthesize')
    def capability_voice_synthesize(request: Request, body: dict = Body(...)):
        try:
            actor = access(request)
            if not isinstance(body, dict):
                raise SessionError(422, 'VALIDATION_FAILED', '请求体必须为对象')
            model_id = body.get('modelId')
            text_content = body.get('text')
            voice = body.get('voice') or ''
            if not isinstance(model_id, str) or not model_id.strip():
                raise SessionError(422, 'VALIDATION_FAILED', 'modelId 不能为空')
            if not isinstance(text_content, str) or not text_content.strip() or len(text_content) > 20000:
                raise SessionError(422, 'VALIDATION_FAILED', 'text 须为 1 至 20000 字')
            if not isinstance(voice, str):
                raise SessionError(422, 'VALIDATION_FAILED', 'voice 必须为字符串')
            resource = prepare_voice_model(engine, actor, model_id)
        except SessionError as exc:
            return error(request, exc, protected=True)

        run_id = str(uuid4())

        def produce():
            yield run_voice_synthesize(
                engine,
                actor,
                resource,
                run_id,
                text_content,
                voice,
                encryption_key=encryption_key,
                http_transport=http_transport,
            )

        return StreamingResponse(
            _capability_sse_stream(run_id, model_id, produce),
            media_type='text/event-stream',
        )
