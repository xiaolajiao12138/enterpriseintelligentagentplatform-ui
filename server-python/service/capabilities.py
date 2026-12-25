"""能力中心服务：模型探测/语音适配、MCP 发现与调用、联网搜索、固定脚本与统一工具执行。

对齐 Java CapabilityService / ModelService / McpService / WebSearchService / ScriptService /
CapabilityHttpClient / CapabilitySupport / CurrentIdentityJavaQueryTool。
"""

from __future__ import annotations

import base64
from copy import deepcopy
from datetime import datetime, timezone
from hashlib import sha256
import json
import logging
import math
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import threading
from time import perf_counter
from typing import Any, Callable, Iterator
from urllib.parse import quote, unquote_plus, urlsplit
from uuid import uuid4

import httpx
from sqlalchemy import text

from repository.bootstrap import lock
from repository.model_resources import directory_row, snapshots
from repository.package_files import read_content, store_content
from service.http_requests import (
    CredentialCipher,
    _as_dict,
    _compile_validator,
    _is_strict_int,
    _load_credential_row,
    _text,
    configured_input_schema,
    http_request_input_schema,
    inherited_schema_definition,
    invoke_http_request,
    merge_documented_schema,
    parse_http_uri,
    parse_json_pointer,
    prepare_schema_arguments,
    resolve_json_pointer,
    validate_http_request_config,
)
from service.local_session import SessionError
from service.tool_schema import validate_schema

LOG = logging.getLogger(__name__)

# 供 integrator 接入 repository/model_resources.py 的 MCP 定义映射
MCP_TABLE = 'mcp_definition'
MCP_FIELDS = {
    'transport': 'transport',
    'url': 'endpoint_url',
    'credentialRef': 'credential_ref',
    'readOnly': 'read_only',
    'timeoutSeconds': 'timeout_seconds',
    'scriptVersionId': 'script_package_id',
    'headers': 'headers',
    'identityMapping': 'identity_mapping',
    'credentialPrefix': 'credential_prefix',
    'arguments': 'arguments',
    'environmentRefs': 'environment_refs',
    'protocolVersions': 'protocol_versions',
}
MCP_JSON_FIELDS = frozenset({'headers', 'identityMapping', 'arguments', 'environmentRefs', 'protocolVersions'})

MIB = 1024 * 1024
MAX_CAPABILITY_RESPONSE_BYTES = 32 * MIB
MAX_AUDIO_UPLOAD_BYTES = 32 * MIB
MAX_SCRIPT_OUTPUT_BYTES = 2 * MIB
MAX_ARTIFACT_BYTES = 32 * MIB
MAX_SSE_EVENT_BYTES = 8 * MIB

HEADER_NAME_RE = re.compile(r"^[!#$%&'*+.^_`|~0-9A-Za-z-]+$")
CREDENTIAL_KEY_RE = re.compile(r'^[A-Za-z0-9_.-]{1,120}$')

CAPABILITY_RESERVED_HEADERS = frozenset({
    'authorization', 'cookie', 'host', 'x-user-id', 'x-tenant-id',
    'x-run-id', 'x-request-id', 'x-trace-id',
})
WEB_SEARCH_RESERVED_HEADERS = frozenset({
    'authorization', 'cookie', 'host', 'content-length', 'connection',
    'transfer-encoding', 'x-user-id', 'x-tenant-id', 'x-run-id',
    'x-request-id', 'x-trace-id',
})
SCRIPT_SAFE_ENV_KEYS = frozenset({'PATH', 'LANG', 'LC_ALL', 'TMPDIR', 'SYSTEMROOT', 'WINDIR'})

ALIYUN_SEARCH_URL = 'https://cloud-iqs.aliyuncs.com/search/unified'
TAVILY_SEARCH_URL = 'https://api.tavily.com/search'
WEB_SEARCH_PROVIDERS = frozenset({'ALIYUN', 'TAVILY', 'CUSTOM'})

# 64×64 合成 PNG 色块，满足视觉模型最小图片尺寸且不含业务图像
VISION_CHECK_PNG_B64 = (
    'iVBORw0KGgoAAAANSUhEUgAAAEAAAABACAIAAAAlC+aJAAAAeklEQVR4nO3PUQkAIBTAwBfFqEY1'
    'iiH8OITBAtxm7fN1wwUNaEEDWtCAFjSgBQ1oQQNa0IAWNKAFDWhBA1rQgBY0oAUNaEEDWtCAFjSg'
    'BQ1oQQNa0IAWNKAFDWhBA1rQgBY0oAUNaEEDWtCAFjSgBQ1oQQNa0IAWPHYBHooBaUWUf6MAAAAA'
    'SUVORK5CYII='
)


def _err(status: int, code: str, message: str) -> SessionError:
    return SessionError(status, code, message)


def _strings(mapping: dict[str, Any], key: str) -> list[str]:
    val = mapping.get(key)
    return [str(item) for item in val] if isinstance(val, list) else []


def _timeout_seconds(config: dict[str, Any]) -> int:
    val = config.get('timeoutSeconds', 60)
    if not _is_strict_int(val) or not 1 <= int(val) <= 600:
        raise _err(422, 'VALIDATION_FAILED', 'timeoutSeconds须为1至600之间的数字')
    return int(val)


def _require_human(actor: dict[str, Any]) -> None:
    if actor.get('apiKeyId') or str(actor.get('userId') or '').startswith('api-key:'):
        raise _err(403, 'PERMISSION_DENIED', '内部能力目录不向 API Key 暴露')


def _now_iso() -> str:
    return datetime.now(timezone.utc).isoformat().replace('+00:00', 'Z')


# ---------------------------------------------------------------------------
# 凭证引用解析与统一能力 HTTP 客户端（对齐 SecretService / CapabilityHttpClient）
# ---------------------------------------------------------------------------


def resolve_secret_reference(db, reference: str | None, *, encryption_key: str | None = None) -> str:
    """解析 DB:<name> 凭证引用并解密，绝不将明文写入日志或配置。"""
    if not reference or not str(reference).strip():
        return ''
    ref = str(reference)
    if not ref.startswith('DB:'):
        raise _err(400, 'INVALID_CREDENTIAL_REF', '凭证引用必须使用DB:名称')
    key = ref[3:]
    if not CREDENTIAL_KEY_RE.match(key):
        raise _err(400, 'INVALID_CREDENTIAL_REF', '凭证引用无效')
    stored = _load_credential_row(db, key)
    if stored is None:
        raise _err(424, 'DEPENDENCY_NOT_CONFIGURED', '凭证引用未配置：' + key)
    return CredentialCipher(encryption_key).decrypt(key, stored)


class CapabilityHttpClient:
    """统一外部能力 HTTP 客户端：不跟随重定向、不自动重试、响应上限 32 MiB、自动脱敏。"""

    def __init__(self, secret_resolver: Callable[[str | None], str], *, http_transport=None):
        self._resolve_secret = secret_resolver
        self._transport = http_transport

    def _build_headers(
        self,
        run_id: str,
        url: str,
        config: dict[str, Any],
        credential_header: str = 'Authorization',
        credential_prefix: str | None = None,
    ) -> tuple[dict[str, str], int]:
        parse_http_uri(url)
        timeout = _timeout_seconds(config)
        if (
            not isinstance(credential_header, str)
            or not HEADER_NAME_RE.match(credential_header)
            or credential_header.lower() in (WEB_SEARCH_RESERVED_HEADERS - {'authorization'}) | {'content-type'}
        ):
            raise _err(422, 'VALIDATION_FAILED', '凭证头无效')

        headers: dict[str, str] = {}
        for key, value in _as_dict(config, 'headers').items():
            lowered = str(key).lower()
            if lowered in CAPABILITY_RESERVED_HEADERS or lowered == credential_header.lower():
                raise _err(422, 'VALIDATION_FAILED', '身份及鉴权头必须由服务器生成')
            headers[str(key)] = str(value)

        secret = self._resolve_secret(_text(config, 'credentialRef', ''))
        if secret:
            prefix = credential_prefix if credential_prefix is not None else _text(config, 'credentialPrefix', 'Bearer ')
            headers[credential_header] = prefix + secret

        if run_id:
            headers['X-Run-Id'] = run_id
            headers['X-Trace-Id'] = run_id
            headers['X-Request-Id'] = str(uuid4())
        return headers, timeout

    def safe_text(self, config: dict[str, Any], text_value: str) -> str:
        """清除下游可能反射的当前连接凭证。"""
        secret = self._resolve_secret(_text(config, 'credentialRef', ''))
        return text_value.replace(secret, '[REDACTED_SECRET]') if secret else text_value

    def send(
        self,
        method: str,
        url: str,
        *,
        headers: dict[str, str],
        timeout: int,
        content: bytes | None = None,
    ) -> tuple[int, dict[str, str], bytes]:
        client_kwargs: dict[str, Any] = {
            'follow_redirects': False,
            'trust_env': False,
            'timeout': httpx.Timeout(float(timeout), connect=min(10.0, float(timeout))),
        }
        if self._transport is not None:
            client_kwargs['transport'] = self._transport
        try:
            with httpx.Client(**client_kwargs) as client:
                with client.stream(method, url, headers=headers, content=content) as response:
                    status = response.status_code
                    if status < 200 or status >= 300:
                        mapped_status = 504 if status in (408, 504) else 502
                        raise _err(mapped_status, 'DOWNSTREAM_UNAVAILABLE', f'外部能力返回HTTP {status}')
                    buf = bytearray()
                    for chunk in response.iter_bytes():
                        buf.extend(chunk)
                        if len(buf) > MAX_CAPABILITY_RESPONSE_BYTES:
                            raise _err(502, 'RESPONSE_TOO_LARGE', '外部能力响应超过32MiB')
                    resp_headers = {k.lower(): v for k, v in response.headers.items()}
                    return status, resp_headers, bytes(buf)
        except SessionError:
            raise
        except httpx.TimeoutException:
            raise _err(504, 'TIMEOUT', '外部能力调用超时') from None
        except Exception as exc:
            raise _err(502, 'DOWNSTREAM_UNAVAILABLE', f'外部能力连接失败（{type(exc).__name__}）') from None

    def request_bytes(
        self,
        run_id: str,
        method: str,
        url: str,
        config: dict[str, Any],
        *,
        body: bytes | None = None,
        content_type: str | None = None,
        credential_header: str = 'Authorization',
        credential_prefix: str | None = None,
        extra_headers: dict[str, str] | None = None,
    ) -> tuple[int, dict[str, str], bytes]:
        headers, timeout = self._build_headers(run_id, url, config, credential_header, credential_prefix)
        if content_type:
            headers['Content-Type'] = content_type
        if extra_headers:
            headers.update(extra_headers)
        return self.send(method, url, headers=headers, timeout=timeout, content=body)

    def post_json(self, run_id: str, url: str, config: dict[str, Any], payload: Any) -> Any:
        raw = json.dumps(payload, ensure_ascii=False).encode('utf-8')
        _, _, body = self.request_bytes(run_id, 'POST', url, config, body=raw, content_type='application/json')
        text_body = self.safe_text(config, body.decode('utf-8', errors='replace'))
        try:
            return json.loads(text_body)
        except ValueError:
            raise _err(502, 'DOWNSTREAM_RESPONSE_INVALID', '外部能力返回无效JSON') from None

    def iter_sse(self, run_id: str, url: str, config: dict[str, Any], payload: dict[str, Any]) -> Iterator[str]:
        """流式读取外部模型 SSE data 载荷，取消/退出时立即关闭连接。"""
        headers, timeout = self._build_headers(run_id, url, config)
        headers['Content-Type'] = 'application/json'
        headers['Accept'] = 'text/event-stream'
        raw = json.dumps(payload, ensure_ascii=False).encode('utf-8')
        client_kwargs: dict[str, Any] = {
            'follow_redirects': False,
            'trust_env': False,
            'timeout': httpx.Timeout(float(timeout), connect=min(10.0, float(timeout))),
        }
        if self._transport is not None:
            client_kwargs['transport'] = self._transport
        try:
            with httpx.Client(**client_kwargs) as client:
                with client.stream('POST', url, headers=headers, content=raw) as response:
                    if response.status_code < 200 or response.status_code >= 300:
                        raise _err(502, 'DOWNSTREAM_UNAVAILABLE', f'模型返回HTTP {response.status_code}')
                    ctype = response.headers.get('content-type', '')
                    if 'text/event-stream' not in ctype.lower():
                        raise _err(502, 'MODEL_OUTPUT_INVALID', '模型未返回SSE流')
                    data_lines: list[str] = []
                    total_size = 0
                    for line in response.iter_lines():
                        if line == '':
                            if data_lines:
                                yield '\n'.join(data_lines)
                                data_lines.clear()
                                total_size = 0
                            continue
                        if line.startswith('data:'):
                            piece = line[5:].lstrip(' ')
                            total_size += len(piece.encode('utf-8'))
                            if total_size > MAX_SSE_EVENT_BYTES:
                                raise _err(502, 'RESPONSE_TOO_LARGE', '模型事件过大')
                            data_lines.append(piece)
                    if data_lines:
                        yield '\n'.join(data_lines)
        except SessionError:
            raise
        except httpx.TimeoutException:
            raise _err(504, 'TIMEOUT', '模型能力调用超时') from None
        except Exception as exc:
            raise _err(502, 'DOWNSTREAM_UNAVAILABLE', f'模型能力调用失败（{type(exc).__name__}）') from None


# ---------------------------------------------------------------------------
# 成果持久化辅助（对齐 FileService.createArtifact）
# ---------------------------------------------------------------------------


def persist_artifact(
    engine,
    actor: dict[str, Any],
    run_id: str,
    name: str,
    mime_type: str,
    content: bytes,
) -> dict[str, Any]:
    """将语音合成或固定脚本生成的成果写入 file_object 与 platform_binary_content。"""
    if not content:
        raise _err(422, 'VALIDATION_FAILED', '成果内容不能为空')
    if len(content) > MAX_ARTIFACT_BYTES:
        raise _err(502, 'SCRIPT_OUTPUT_INVALID', '单个成果超过32MiB')
    safe_name = re.sub(r'[\x00-\x1f\x7f]', '_', (name or 'artifact').replace('\\', '/').rsplit('/', 1)[-1])[-240:]
    safe_name = safe_name.strip() or 'artifact'
    file_id = str(uuid4())
    digest = sha256(content).hexdigest()
    created = _now_iso()
    resolved_mime = (mime_type or 'application/octet-stream').split(';')[0].strip() or 'application/octet-stream'

    with engine.begin() as db:
        db.execute(
            text("""
                INSERT INTO newplatform.file_object
                  (id, owner_principal_id, execution_ref, name, size_bytes, mime_type, sha256,
                   category, storage_backend, object_key, file_created_at_iso, created_at, updated_at)
                VALUES (:id, :owner, :exec_ref, :name, :size, :mime, :sha256,
                        'ARTIFACT', 'database', CAST(:id AS varchar), :created, now(), now())
            """),
            {
                'id': file_id,
                'owner': actor['userId'],
                'exec_ref': run_id or None,
                'name': safe_name,
                'size': len(content),
                'mime': resolved_mime,
                'sha256': digest,
                'created': created,
            },
        )
        store_content(db, 'file', {file_id: content})

    return {
        'id': file_id,
        'name': safe_name,
        'size': len(content),
        'mimeType': resolved_mime,
        'sha256': digest,
        'category': 'ARTIFACT',
        'runId': run_id,
        'createdAt': created,
        'downloadUrl': f'/api/files/{file_id}/download',
        'previewUrl': f'/api/files/{file_id}/preview',
    }


# ---------------------------------------------------------------------------
# 音频格式二进制验真与静音测试样本（对齐 ModelService.verifiedAudioMime / silentWav）
# ---------------------------------------------------------------------------


def silent_wav() -> bytes:
    """生成 1 秒 16kHz 16-bit 单声道 PCM 静音 WAV，用于 ASR 连通性探测。"""
    pcm_len = 32000
    header = struct.pack(
        '<4sI4s4sIHHIIHH4sI',
        b'RIFF',
        pcm_len + 36,
        b'WAVE',
        b'fmt ',
        16,
        1,
        1,
        16000,
        32000,
        2,
        16,
        b'data',
        pcm_len,
    )
    return header + (b'\x00' * pcm_len)


def verify_audio_mime(audio: bytes, *, dashscope: bool = False) -> tuple[str, bytes]:
    """严格验证 WAV 容器或 MP3 完整帧结构，绝不轻信 Content-Type；返回 (mime, 规范化后字节)。"""
    def invalid_audio() -> SessionError:
        return _err(502, 'MODEL_OUTPUT_INVALID', 'TTS音频格式或长度无效')

    if len(audio) >= 12 and audio[0:4] == b'RIFF' and audio[8:12] == b'WAVE':
        buf = bytearray(audio)
        riff_size = struct.unpack_from('<I', buf, 4)[0]
        position = 12
        align = 0
        data_size = 0
        has_fmt = False
        stream_header = False
        while position + 8 <= len(buf):
            chunk_id = bytes(buf[position:position + 4])
            length = struct.unpack_from('<I', buf, position + 4)[0]
            start = position + 8
            if dashscope and chunk_id == b'data' and riff_size == 2147483583 and length == 2147483547 and start == 44:
                length = len(buf) - start
                struct.pack_into('<I', buf, position + 4, length)
                stream_header = True
            end = start + length
            if end > len(buf):
                raise invalid_audio()
            if chunk_id == b'fmt ':
                if length < 16:
                    raise invalid_audio()
                encoding, channels, rate, byte_rate, align, bits = struct.unpack_from('<HHIIHH', buf, start)
                if (
                    not (encoding in (1, 3) or (encoding == 65534 and length >= 40))
                    or channels == 0
                    or rate == 0
                    or bits == 0
                    or bits % 8 != 0
                    or align != channels * bits // 8
                    or byte_rate != rate * align
                ):
                    raise invalid_audio()
                has_fmt = True
            if chunk_id == b'data':
                data_size += length
            position = end + (length & 1)
        if (
            not has_fmt
            or data_size == 0
            or align == 0
            or data_size % align != 0
            or position != len(buf)
            or (not stream_header and riff_size != len(buf) - 8)
        ):
            raise invalid_audio()
        if stream_header:
            struct.pack_into('<I', buf, 4, len(buf) - 8)
        return 'audio/wav', bytes(buf)

    position = 0
    frames = 0
    if len(audio) >= 3 and audio[0:3] == b'ID3':
        if len(audio) < 10:
            raise invalid_audio()
        size = 0
        for byte_val in audio[6:10]:
            if byte_val >= 128:
                raise invalid_audio()
            size = (size << 7) | byte_val
        position = 10 + size + (10 if (audio[5] & 16) != 0 else 0)
        if position >= len(audio):
            raise invalid_audio()

    rate_table = (44100, 48000, 32000)
    mpeg1_bitrate = (0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)
    mpeg2_bitrate = (0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160)
    while position < len(audio):
        if len(audio) - position == 128 and audio[position:position + 3] == b'TAG':
            position = len(audio)
            break
        if position + 4 > len(audio):
            raise invalid_audio()
        header = struct.unpack_from('>I', audio, position)[0]
        version = (header >> 19) & 3
        layer = (header >> 17) & 3
        bitrate_idx = (header >> 12) & 15
        sample_idx = (header >> 10) & 3
        if (header & 0xFFE00000) != 0xFFE00000 or version == 1 or layer != 1 or bitrate_idx in (0, 15) or sample_idx == 3:
            raise invalid_audio()
        divisor = 1 if version == 3 else (2 if version == 2 else 4)
        rate = rate_table[sample_idx] // divisor
        kbps = mpeg1_bitrate[bitrate_idx] if version == 3 else mpeg2_bitrate[bitrate_idx]
        frame_len = ((144000 if version == 3 else 72000) * kbps) // rate + ((header >> 9) & 1)
        if frame_len < 4 or position + frame_len > len(audio):
            raise invalid_audio()
        position += frame_len
        frames += 1
    if frames == 0:
        raise invalid_audio()
    return 'audio/mpeg', audio


# ---------------------------------------------------------------------------
# 模型能力加载、连通性探测与语音 ASR / TTS（对齐 ModelService.java）
# ---------------------------------------------------------------------------


def _load_resource_snapshot(
    engine,
    actor: dict[str, Any],
    resource_id: str,
    *,
    diagnostic: bool,
) -> tuple[dict[str, Any], dict[str, Any]]:
    """通用资源权限与快照读取（自动兼容普通类型、HTTP_REQUEST 与 MCP）。"""
    from service.model_resources import require

    with engine.connect() as db:
        row = directory_row(db, resource_id)
        if row is None:
            raise _err(404, 'NOT_FOUND', '记录不存在或已删除')
        require(db, row, actor, resource_id, 'EDIT' if diagnostic else 'USE')
        if row.get('lifecycle_status') == 'DISABLED':
            raise _err(409, 'RESOURCE_DISABLED', '绑定资源已停用')
        if diagnostic:
            revision_id = row['draft_id']
        else:
            pub_ver = row.get('published_version') or 0
            if pub_ver < 1:
                raise _err(409, 'RESOURCE_NOT_PUBLISHED', '绑定资源尚未发布')
            revision_id = f'{resource_id}:{pub_ver}'

        rtype = row['resource_type']
        if rtype == 'MCP':
            snap = load_mcp_revision(db, revision_id)
        elif rtype == 'HTTP_REQUEST':
            from service.http_requests import load_http_request_revision
            snap = load_http_request_revision(db, revision_id)
        else:
            snap = snapshots(db, [revision_id]).get(revision_id)
        if snap is None:
            raise _err(404, 'NOT_FOUND', '记录不存在或已删除')
        return dict(row), snap


def _model_endpoint(config: dict[str, Any], path_key: str, default_suffix: str) -> str:
    path = _text(config, path_key, default_suffix)
    if path.startswith('http'):
        raise _err(422, 'VALIDATION_FAILED', '模型路径须为相对路径')
    base = _text(config, 'baseUrl', '').rstrip('/')
    return base + (path if path.startswith('/') else '/' + path)


def _require_model_capability(resource: dict[str, Any], capability: str) -> dict[str, Any]:
    if resource.get('type') != 'MODEL':
        raise _err(422, 'VALIDATION_FAILED', '资源不是模型')
    config = _as_dict(resource, 'config')
    if capability not in _strings(config, 'capabilities'):
        raise _err(422, 'CAPABILITY_NOT_SUPPORTED', '模型未配置能力 ' + capability)
    if not _text(config, 'model', '') or not _text(config, 'baseUrl', ''):
        raise _err(503, 'DEPENDENCY_NOT_CONFIGURED', '模型地址或名称未配置')
    parse_http_uri(_text(config, 'baseUrl', ''))
    return config


def _make_http_client(engine, *, encryption_key: str | None = None, http_transport=None) -> CapabilityHttpClient:
    def _resolver(ref: str | None) -> str:
        if not ref or not str(ref).strip():
            return ''
        with engine.connect() as db:
            return resolve_secret_reference(db, ref, encryption_key=encryption_key)

    return CapabilityHttpClient(_resolver, http_transport=http_transport)


def _model_text_stream(
    http: CapabilityHttpClient,
    run_id: str,
    config: dict[str, Any],
    capability: str,
    messages: list[dict[str, Any]],
    path_key: str,
    default_path: str,
) -> Iterator[str]:
    max_tokens = config.get('maxTokens')
    max_val = int(max_tokens) if _is_strict_int(max_tokens) else 1024
    body: dict[str, Any] = {
        'model': config.get('model'),
        'messages': messages,
        'stream': True,
        'stream_options': {'include_usage': True},
        'max_tokens': max_val,
    }
    if capability != 'ASR':
        body['chat_template_kwargs'] = {'thinking': False}
    if 'temperature' in config:
        body['temperature'] = config['temperature']

    finished = False
    for data in http.iter_sse(run_id, _model_endpoint(config, path_key, default_path), config, body):
        if data == '[DONE]':
            finished = True
            return
        try:
            event = json.loads(http.safe_text(config, data))
        except ValueError:
            raise _err(502, 'MODEL_OUTPUT_INVALID', '模型SSE事件不是有效JSON对象') from None
        if not isinstance(event, dict):
            raise _err(502, 'MODEL_OUTPUT_INVALID', '模型SSE事件不是有效JSON对象')
        if 'error' in event and event['error'] is not None:
            raise _err(502, 'DOWNSTREAM_UNAVAILABLE', '模型流返回错误')
        choices = event.get('choices')
        delta_parts: list[str] = []
        if isinstance(choices, list):
            for choice in choices:
                if isinstance(choice, dict) and isinstance(choice.get('delta'), dict):
                    content = choice['delta'].get('content')
                    if isinstance(content, str):
                        delta_parts.append(content)
        yield ''.join(delta_parts)

    if not finished:
        raise _err(502, 'MODEL_OUTPUT_INVALID', '模型流提前结束')


def _model_embed(http: CapabilityHttpClient, run_id: str, config: dict[str, Any], texts: list[str]) -> list[list[float]]:
    payload = {'model': config.get('model'), 'input': texts, 'encoding_format': 'float'}
    result = http.post_json(run_id, _model_endpoint(config, 'embeddingPath', '/embeddings'), config, payload)
    if not isinstance(result, dict) or not isinstance(result.get('data'), list):
        raise _err(502, 'MODEL_OUTPUT_INVALID', 'Embedding缺少data数组')
    rows = result['data']
    if len(rows) != len(texts):
        raise _err(502, 'MODEL_OUTPUT_INVALID', 'Embedding数量与输入不一致')
    vectors: list[list[float] | None] = [None] * len(texts)
    dimension = -1
    for item in rows:
        if not isinstance(item, dict) or not _is_strict_int(item.get('index')) or not isinstance(item.get('embedding'), list):
            raise _err(502, 'MODEL_OUTPUT_INVALID', 'Embedding结果格式无效')
        idx = int(item['index'])
        vec_raw = item['embedding']
        if dimension < 0:
            dimension = len(vec_raw)
        if not vec_raw or len(vec_raw) != dimension:
            raise _err(502, 'MODEL_OUTPUT_INVALID', 'Embedding维度无效')
        vec: list[float] = []
        for num in vec_raw:
            if isinstance(num, bool) or not isinstance(num, (int, float)) or not math.isfinite(float(num)):
                raise _err(502, 'MODEL_OUTPUT_INVALID', 'Embedding含无效数值')
            vec.append(float(num))
        if idx < 0 or idx >= len(texts) or vectors[idx] is not None:
            raise _err(502, 'MODEL_OUTPUT_INVALID', 'Embedding索引无效')
        vectors[idx] = vec
    return [v for v in vectors if v is not None]


def _model_rerank(
    http: CapabilityHttpClient,
    run_id: str,
    config: dict[str, Any],
    query: str,
    texts: list[str],
    top_k: int,
) -> list[dict[str, Any]]:
    protocol = _text(config, 'rerankProtocol', 'OPENAI_COMPATIBLE')
    body: dict[str, Any] = {'query': query}
    if protocol == 'TEI':
        body.update(texts=texts, truncate=True)
    elif protocol in ('OPENAI_COMPATIBLE', 'COHERE'):
        body.update(model=config.get('model'), documents=texts, top_n=min(top_k, len(texts)))
    elif protocol == 'DASHSCOPE':
        body = {
            'model': config.get('model'),
            'input': {'query': query, 'documents': texts},
            'parameters': {'top_n': min(top_k, len(texts)), 'return_documents': False},
        }
    else:
        raise _err(422, 'VALIDATION_FAILED', '不支持的rerankProtocol')

    default_path = '/services/rerank/text-rerank/text-rerank' if protocol == 'DASHSCOPE' else '/rerank'
    response = http.post_json(run_id, _model_endpoint(config, 'rerankPath', default_path), config, body)
    if protocol == 'TEI':
        rows = response
    elif protocol == 'DASHSCOPE':
        _, rows = resolve_json_pointer(response, '/output/results')
    else:
        rows = response.get('results') if isinstance(response, dict) else None
    if not isinstance(rows, list):
        raise _err(502, 'MODEL_OUTPUT_INVALID', 'Rerank结果须为数组')

    score_key = 'score' if protocol == 'TEI' else 'relevance_score'
    results: list[dict[str, Any]] = []
    seen: set[int] = set()
    for row in rows:
        if not isinstance(row, dict):
            raise _err(502, 'MODEL_OUTPUT_INVALID', 'Rerank结果格式错误')
        idx_raw = row.get('index')
        score_raw = row.get(score_key)
        if not _is_strict_int(idx_raw) or isinstance(score_raw, bool) or not isinstance(score_raw, (int, float)):
            raise _err(502, 'MODEL_OUTPUT_INVALID', 'Rerank结果格式错误')
        idx = int(idx_raw)
        score = float(score_raw)
        if idx < 0 or idx >= len(texts) or idx in seen or not math.isfinite(score):
            raise _err(502, 'MODEL_OUTPUT_INVALID', 'Rerank索引或分数无效')
        seen.add(idx)
        results.append({'index': idx, 'relevance_score': score})
    results.sort(key=lambda item: item['relevance_score'], reverse=True)
    return results[:max(0, top_k)]


def _transcribe_multipart(
    http: CapabilityHttpClient,
    run_id: str,
    config: dict[str, Any],
    filename: str,
    mime: str,
    audio: bytes,
) -> dict[str, Any]:
    boundary = 'np-' + str(uuid4())
    safe_name = re.sub(r'[^a-zA-Z0-9._-]', '_', filename or 'audio.wav')
    body = (
        f'--{boundary}\r\n'
        f'Content-Disposition: form-data; name="model"\r\n\r\n'
        f'{config.get("model")}\r\n'
        f'--{boundary}\r\n'
        f'Content-Disposition: form-data; name="file"; filename="{safe_name}"\r\n'
        f'Content-Type: {mime}\r\n\r\n'
    ).encode('utf-8') + audio + f'\r\n--{boundary}--\r\n'.encode('utf-8')

    _, _, raw_resp = http.request_bytes(
        run_id,
        'POST',
        _model_endpoint(config, 'asrPath', '/audio/transcriptions'),
        config,
        body=body,
        content_type=f'multipart/form-data; boundary={boundary}',
    )
    try:
        parsed = json.loads(http.safe_text(config, raw_resp.decode('utf-8', errors='replace')))
    except ValueError:
        raise _err(502, 'MODEL_OUTPUT_INVALID', '下游返回无效JSON对象') from None
    if not isinstance(parsed, dict) or not isinstance(parsed.get('text'), str):
        raise _err(502, 'MODEL_OUTPUT_INVALID', 'ASR缺少text')
    return parsed


def _transcribe_with_config(
    http: CapabilityHttpClient,
    run_id: str,
    config: dict[str, Any],
    filename: str,
    mime: str,
    audio: bytes,
) -> Iterator[dict[str, Any]]:
    protocol = _text(config, 'asrProtocol', 'OPENAI_MULTIPART')
    if protocol == 'OPENAI_MULTIPART':
        yield _transcribe_multipart(http, run_id, config, filename, mime, audio)
        return
    if protocol != 'DASHSCOPE_CHAT_AUDIO':
        raise _err(422, 'VALIDATION_FAILED', '不支持的asrProtocol')
    if mime.startswith('audio/'):
        fmt = mime[6:].split(';')[0].strip().lower()
    else:
        fmt = filename.rsplit('.', 1)[-1].lower() if '.' in filename else 'wav'
    if fmt == 'mpeg':
        fmt = 'mp3'
    elif fmt == 'x-wav':
        fmt = 'wav'
    audio_b64 = base64.b64encode(audio).decode('ascii')
    messages = [{
        'role': 'user',
        'content': [{
            'type': 'input_audio',
            'input_audio': {'data': f'data:{mime};base64,{audio_b64}', 'format': fmt},
        }],
    }]
    for delta in _model_text_stream(http, run_id, config, 'ASR', messages, 'asrPath', '/chat/completions'):
        yield {'text': delta, 'delta': delta, 'partial': True}


def _synthesize_with_config(
    engine,
    actor: dict[str, Any],
    http: CapabilityHttpClient,
    run_id: str,
    config: dict[str, Any],
    text_content: str,
    voice: str = '',
) -> dict[str, Any]:
    protocol = _text(config, 'ttsProtocol', 'OPENAI_AUDIO')
    if protocol == 'DASHSCOPE':
        selected_voice = voice.strip() if voice and voice.strip() else _text(config, 'voice', 'Cherry')
        payload = {
            'model': config.get('model'),
            'input': {
                'text': text_content,
                'voice': selected_voice,
                'language_type': _text(config, 'language', 'Chinese'),
            },
        }
        result = http.post_json(
            run_id,
            _model_endpoint(config, 'ttsPath', '/services/aigc/multimodal-generation/generation'),
            config,
            payload,
        )
        audio_url = _text(_as_dict(_as_dict(result if isinstance(result, dict) else {}, 'output'), 'audio'), 'url', '')
        if not audio_url:
            raise _err(502, 'MODEL_OUTPUT_INVALID', 'TTS缺少音频地址')
        # 下载签名音频 URL 时不携带模型 Authorization
        _, resp_headers, audio_bytes = http.request_bytes(
            run_id, 'GET', audio_url, {'timeoutSeconds': _timeout_seconds(config)}
        )
    elif protocol == 'OPENAI_AUDIO':
        selected_voice = voice.strip() if voice and voice.strip() else _text(config, 'voice', 'alloy')
        payload = {
            'model': config.get('model'),
            'input': text_content,
            'voice': selected_voice,
            'response_format': 'mp3',
        }
        raw_payload = json.dumps(payload, ensure_ascii=False).encode('utf-8')
        _, resp_headers, audio_bytes = http.request_bytes(
            run_id,
            'POST',
            _model_endpoint(config, 'ttsPath', '/audio/speech'),
            config,
            body=raw_payload,
            content_type='application/json',
        )
    else:
        raise _err(422, 'VALIDATION_FAILED', '不支持的ttsProtocol')

    mime = resp_headers.get('content-type', '').split(';')[0].strip().lower()
    if not (mime.startswith('audio/') or mime == 'application/octet-stream') or not audio_bytes:
        raise _err(502, 'MODEL_OUTPUT_INVALID', 'TTS未返回音频')
    file_mime, normalized_audio = verify_audio_mime(audio_bytes, dashscope=(protocol == 'DASHSCOPE'))
    file_name = 'speech.wav' if file_mime == 'audio/wav' else 'speech.mp3'
    file_meta = persist_artifact(engine, actor, run_id, file_name, file_mime, normalized_audio)
    return {'file': file_meta, 'mimeType': file_mime}


def prepare_model_check(engine, actor: dict[str, Any], model_id: str) -> dict[str, Any]:
    """前置校验模型诊断权限并加载草稿快照（建立 SSE 前调用）。"""
    _, resource = _load_resource_snapshot(engine, actor, model_id, diagnostic=True)
    if resource.get('type') != 'MODEL':
        raise _err(422, 'VALIDATION_FAILED', '资源不是模型')
    return resource


def stream_model_check(
    engine,
    actor: dict[str, Any],
    resource: dict[str, Any],
    run_id: str,
    *,
    encryption_key: str | None = None,
    http_transport=None,
) -> Iterator[dict[str, Any]]:
    """逐项真实探测模型配置的能力列表（对齐 ModelService.check）。"""
    config = _as_dict(resource, 'config')
    caps = _strings(config, 'capabilities')
    if not caps:
        raise _err(422, 'VALIDATION_FAILED', '模型尚未配置可检测能力')
    http = _make_http_client(engine, encryption_key=encryption_key, http_transport=http_transport)

    for cap in caps:
        checked_cfg = _require_model_capability(resource, cap)
        if cap in ('CHAT', 'VISION'):
            if cap == 'VISION':
                content: Any = [
                    {'type': 'text', 'text': 'Describe this image briefly'},
                    {'type': 'image_url', 'image_url': {'url': f'data:image/png;base64,{VISION_CHECK_PNG_B64}'}},
                ]
            else:
                content = 'Reply OK'
            for delta in _model_text_stream(
                http, run_id, checked_cfg, cap, [{'role': 'user', 'content': content}], 'chatPath', '/chat/completions'
            ):
                yield {'capability': cap, 'delta': delta}
            yield {'capability': cap, 'status': 'PASSED'}
        elif cap == 'ASR':
            for item in _transcribe_with_config(http, run_id, checked_cfg, 'check.wav', 'audio/wav', silent_wav()):
                yield {**item, 'capability': cap}
            yield {'capability': cap, 'status': 'PASSED'}
        elif cap == 'EMBEDDING':
            vectors = _model_embed(http, run_id, checked_cfg, ['capability check'])
            yield {'capability': cap, 'status': 'PASSED', 'result': {'dimensions': len(vectors[0])}}
        elif cap == 'RERANK':
            ranked = _model_rerank(http, run_id, checked_cfg, 'energy', ['energy', 'water'], 1)
            yield {'capability': cap, 'status': 'PASSED', 'result': {'results': ranked}}
        elif cap == 'TTS':
            synthesized = _synthesize_with_config(engine, actor, http, run_id, checked_cfg, 'Model capability check', '')
            yield {'capability': cap, 'status': 'PASSED', 'result': synthesized}
        else:
            raise _err(422, 'CAPABILITY_NOT_SUPPORTED', '未知模型能力 ' + cap)


def prepare_voice_model(engine, actor: dict[str, Any], model_id: str) -> dict[str, Any]:
    """前置校验语音模型 USE 权限并加载已发布快照（建立 SSE 前调用）。"""
    _, resource = _load_resource_snapshot(engine, actor, model_id, diagnostic=False)
    return resource


def stream_voice_transcribe(
    engine,
    resource: dict[str, Any],
    run_id: str,
    filename: str,
    mime: str,
    audio: bytes,
    *,
    encryption_key: str | None = None,
    http_transport=None,
) -> Iterator[dict[str, Any]]:
    """执行真实 ASR 转写并产出结果事件流。"""
    if not audio or len(audio) > MAX_AUDIO_UPLOAD_BYTES:
        raise _err(422, 'VALIDATION_FAILED', '音频文件大小须在 1 字节至 32 MiB 之间')
    config = _require_model_capability(resource, 'ASR')
    http = _make_http_client(engine, encryption_key=encryption_key, http_transport=http_transport)
    yield from _transcribe_with_config(http, run_id, config, filename or 'audio.wav', mime or 'application/octet-stream', audio)


def run_voice_synthesize(
    engine,
    actor: dict[str, Any],
    resource: dict[str, Any],
    run_id: str,
    text_content: str,
    voice: str = '',
    *,
    encryption_key: str | None = None,
    http_transport=None,
) -> dict[str, Any]:
    """执行真实 TTS 合成并持久化可下载音频成果。"""
    if not isinstance(text_content, str) or not text_content.strip() or len(text_content) > 20000:
        raise _err(422, 'VALIDATION_FAILED', '朗读文本须为 1 至 20000 字')
    config = _require_model_capability(resource, 'TTS')
    http = _make_http_client(engine, encryption_key=encryption_key, http_transport=http_transport)
    return _synthesize_with_config(engine, actor, http, run_id, config, text_content, voice or '')


# ---------------------------------------------------------------------------
# 联网搜索服务（对齐 WebSearchService.java）
# ---------------------------------------------------------------------------


def _ws_option(mapping: dict[str, Any], key: str, fallback: str) -> str:
    val = mapping.get(key)
    if val is None:
        return fallback
    if not isinstance(val, str):
        raise _err(422, 'VALIDATION_FAILED', f'{key}必须为字符串')
    return val if val.strip() else fallback


def _ws_int(mapping: dict[str, Any], key: str, fallback: int, minimum: int, maximum: int) -> int:
    if key not in mapping:
        return fallback
    val = mapping[key]
    if not _is_strict_int(val) or not minimum <= int(val) <= maximum:
        raise _err(422, 'VALIDATION_FAILED', f'{key}须为{minimum}至{maximum}之间的整数')
    return int(val)


def _ws_object(mapping: dict[str, Any], key: str) -> dict[str, Any]:
    val = mapping.get(key)
    if val is None:
        return {}
    if not isinstance(val, dict):
        raise _err(422, 'VALIDATION_FAILED', f'{key}必须为对象')
    return dict(val)


def _ws_url(config: dict[str, Any], provider: str) -> str:
    default_url = ALIYUN_SEARCH_URL if provider == 'ALIYUN' else (TAVILY_SEARCH_URL if provider == 'TAVILY' else '')
    return _ws_option(config, 'url', default_url)


def _ws_pointer(mapping: dict[str, Any], field: str) -> str:
    if field not in mapping:
        return '/' + field
    val = mapping[field]
    if not isinstance(val, str):
        raise _err(422, 'VALIDATION_FAILED', '联网搜索输出映射必须使用JSON Pointer')
    return val


def _ws_target_field(config: dict[str, Any], param: str) -> str:
    options = _ws_object(config, 'body')
    rules = _ws_object(config, 'parameterMapping')
    rule = _ws_object(rules, param)
    query_in = _ws_option(options, 'queryInputField', 'query')
    count_in = _ws_option(options, 'countInputField', 'count')
    if param == query_in:
        fallback = _ws_option(options, 'queryField', 'query')
    elif param == count_in:
        fallback = _ws_option(options, 'countField', 'count')
    else:
        fallback = param
    return _ws_option(rule, 'name', fallback)


def web_search_input_schema(config: dict[str, Any] | None = None) -> dict[str, Any]:
    """返回标准或经配置定制并校验后的联网搜索输入 Schema（对齐 WebSearchService.inputSchema）。"""
    base_default: dict[str, Any] = {
        'type': 'object',
        'properties': {
            'query': {'type': 'string', 'minLength': 1, 'maxLength': 500, 'description': '公开网页搜索词'},
            'count': {'type': 'integer', 'minimum': 1, 'maximum': 50, 'description': '希望返回的搜索结果条数'},
        },
        'required': ['query'],
        'additionalProperties': False,
    }
    if config is None:
        return deepcopy(base_default)

    options = _ws_object(config, 'body')
    max_results = _ws_int(options, 'maxResults', 5, 1, 50)
    query_name = _ws_option(options, 'queryInputField', 'query')
    count_name = _ws_option(options, 'countInputField', 'count')
    if query_name == count_name:
        raise _err(422, 'VALIDATION_FAILED', '搜索词与数量必须使用不同的模型参数名')

    defaults = deepcopy(base_default)
    default_count = dict(defaults['properties']['count'])
    default_count['maximum'] = max_results
    default_count['default'] = max_results
    defaults['properties'] = {query_name: dict(defaults['properties']['query']), count_name: default_count}
    defaults['required'] = [query_name]

    schema = configured_input_schema(config, defaults)
    if schema.get('type') != 'object':
        raise _err(422, 'VALIDATION_FAILED', '搜索输入Schema根类型必须为object')
    if 'additionalProperties' in schema and schema['additionalProperties'] is not False:
        raise _err(422, 'VALIDATION_FAILED', '搜索输入Schema不能开放未声明参数')
    schema['additionalProperties'] = False

    props = _ws_object(schema, 'properties')
    for k, v in props.items():
        if not isinstance(v, dict):
            raise _err(422, 'VALIDATION_FAILED', '搜索参数定义必须为对象：' + str(k))
    query_def = inherited_schema_definition(schema, _ws_object(props, query_name))
    count_def = inherited_schema_definition(schema, _ws_object(props, count_name))
    if query_def.get('type') != 'string' or count_def.get('type') != 'integer':
        raise _err(422, 'VALIDATION_FAILED', '搜索词须为string，结果数量须为integer')
    required_fields = _strings(schema, 'required')
    if query_name not in required_fields:
        raise _err(422, 'VALIDATION_FAILED', '搜索词参数必须设为必填')
    for req in required_fields:
        if req not in props:
            raise _err(422, 'VALIDATION_FAILED', '必填参数未在properties中定义：' + req)

    query_def.setdefault('minLength', 1)
    query_def.setdefault('maxLength', 500)
    qmin = _ws_int(query_def, 'minLength', 1, 1, 500)
    qmax = _ws_int(query_def, 'maxLength', 500, qmin, 500)
    query_def['minLength'] = qmin
    query_def['maxLength'] = qmax

    count_def.setdefault('minimum', 1)
    count_def.setdefault('maximum', max_results)
    cmin = _ws_int(count_def, 'minimum', 1, 1, max_results)
    cmax = _ws_int(count_def, 'maximum', max_results, cmin, max_results)
    count_def.setdefault('default', cmax)
    _ws_int(count_def, 'default', cmax, cmin, cmax)

    props[query_name] = query_def
    props[count_name] = count_def
    schema['properties'] = props
    provider = _ws_option(options, 'provider', '')
    if provider != 'CUSTOM' and set(props.keys()) != {query_name, count_name}:
        raise _err(422, 'VALIDATION_FAILED', '预置搜索服务仅支持搜索词和结果数量参数')
    validate_schema(schema, output=False)
    return schema


def validate_web_search_config(config: dict[str, Any]) -> None:
    """联网搜索发布与执行共用校验（对齐 WebSearchService.validateConfig）。"""
    if config.get('kind') != 'WEB_SEARCH':
        raise _err(422, 'VALIDATION_FAILED', '联网搜索必须配置kind=WEB_SEARCH')
    if config.get('readOnly') is not True:
        raise _err(422, 'VALIDATION_FAILED', '联网搜索须明确配置readOnly=true')
    options = _ws_object(config, 'body')
    provider = _ws_option(options, 'provider', '')
    if provider not in WEB_SEARCH_PROVIDERS:
        raise _err(422, 'VALIDATION_FAILED', '联网搜索provider须为ALIYUN、TAVILY或CUSTOM')
    target_url = _ws_url(config, provider)
    parsed_uri = parse_http_uri(target_url)
    _timeout_seconds(config)

    max_results = _ws_int(options, 'maxResults', 5, 1, 50)
    if provider == 'TAVILY' and max_results > 20:
        raise _err(422, 'VALIDATION_FAILED', 'Tavily最多返回20条结果')
    method = _ws_option(config, 'method', 'GET' if provider == 'CUSTOM' else 'POST')
    if method not in ('GET', 'POST') or (provider != 'CUSTOM' and method != 'POST'):
        raise _err(422, 'VALIDATION_FAILED', '联网搜索自定义接口仅支持GET/POST，预置接口仅支持POST')

    reference = _ws_option(config, 'credentialRef', '')
    if reference and not re.match(r'^DB:[A-Za-z0-9_.-]{1,120}$', reference):
        raise _err(422, 'VALIDATION_FAILED', '联网搜索凭证引用须使用DB:名称')
    if provider != 'CUSTOM' and not reference:
        raise _err(422, 'VALIDATION_FAILED', '预置搜索服务须配置API Key凭证引用')
    if 'credentialPrefix' in config:
        prefix = config['credentialPrefix']
        if not isinstance(prefix, str):
            raise _err(422, 'VALIDATION_FAILED', 'credentialPrefix必须为字符串')
        if '\r' in prefix or '\n' in prefix:
            raise _err(422, 'VALIDATION_FAILED', 'credentialPrefix不能包含换行')

    cred_header = _ws_option(options, 'credentialHeader', 'Authorization') if provider == 'CUSTOM' else 'Authorization'
    if (
        not HEADER_NAME_RE.match(cred_header)
        or (cred_header.lower() != 'authorization' and cred_header.lower() in WEB_SEARCH_RESERVED_HEADERS)
        or cred_header.lower() == 'content-type'
    ):
        raise _err(422, 'VALIDATION_FAILED', '联网搜索凭证头无效')

    for h_key, h_val in _ws_object(config, 'headers').items():
        if not HEADER_NAME_RE.match(h_key) or h_key.lower() in WEB_SEARCH_RESERVED_HEADERS or h_key.lower() == cred_header.lower():
            raise _err(422, 'VALIDATION_FAILED', '鉴权及身份头必须由服务器生成')
        if not isinstance(h_val, str) or '\r' in h_val or '\n' in h_val:
            raise _err(422, 'VALIDATION_FAILED', '联网搜索headers必须为有效的字符串请求头')

    if provider == 'ALIYUN':
        engine_type = _ws_option(options, 'engineType', 'CNLiteBasic')
        if engine_type not in ('CNLiteBasic', 'CNAuto', 'GlobalAdvanced'):
            raise _err(422, 'VALIDATION_FAILED', '阿里云IQS引擎无效')
        if engine_type == 'CNAuto' and max_results > 10:
            raise _err(422, 'VALIDATION_FAILED', '阿里云IQS CNAuto最多返回10条结果')

    schema = web_search_input_schema(config)
    if provider == 'CUSTOM':
        q_field = _ws_option(options, 'queryField', 'query')
        c_field = _ws_option(options, 'countField', 'count')
        if q_field == c_field:
            raise _err(422, 'VALIDATION_FAILED', 'queryField与countField不能相同')
        static_params = _ws_object(options, 'parameters')
        props = _ws_object(schema, 'properties')
        rules = _ws_object(config, 'parameterMapping')
        for key in rules:
            if key not in props:
                raise _err(422, 'VALIDATION_FAILED', '参数映射引用了未声明的参数：' + key)
        targets: set[str] = set()
        expected_loc = 'query' if method == 'GET' else 'body'
        for key in props:
            rule = _ws_object(rules, key)
            loc = _ws_option(rule, 'in', expected_loc)
            if loc != expected_loc:
                raise _err(422, 'VALIDATION_FAILED', '搜索动态参数须映射至当前HTTP方法的query或body')
            target = _ws_target_field(config, key)
            if target in targets:
                raise _err(422, 'VALIDATION_FAILED', '搜索参数不能映射至同一下游字段：' + target)
            targets.add(target)
            if target in static_params:
                raise _err(422, 'VALIDATION_FAILED', '静态参数不能覆盖动态搜索参数：' + target)
        if method == 'GET' and parsed_uri.query:
            for pair in parsed_uri.query.split('&'):
                raw_key = pair.split('=', 1)[0]
                key_decoded = unquote_plus(raw_key)
                if key_decoded in targets or key_decoded in static_params:
                    raise _err(422, 'VALIDATION_FAILED', '搜索地址不能重复配置动态或静态查询参数')
        out_map = _ws_object(config, 'outputMapping')
        for field in ('results', 'title', 'url', 'snippet', 'source', 'publishedAt'):
            if field in ('source', 'publishedAt') and field not in out_map:
                continue
            ptr = _ws_pointer(out_map, field)
            if ptr != '':
                parse_json_pointer(ptr)
    elif _ws_object(config, 'parameterMapping'):
        raise _err(422, 'VALIDATION_FAILED', '预置搜索服务使用固定下游参数协议，不支持自定义参数映射')


def execute_web_search(
    http: CapabilityHttpClient,
    run_id: str,
    config: dict[str, Any],
    arguments: Any,
) -> dict[str, Any]:
    """执行联网搜索并统一规整为 {status, query, results}。"""
    validate_web_search_config(config)
    options = _ws_object(config, 'body')
    provider = _ws_option(options, 'provider', '')
    prepared = prepare_schema_arguments(web_search_input_schema(config), arguments)
    query_name = _ws_option(options, 'queryInputField', 'query')
    count_name = _ws_option(options, 'countInputField', 'count')
    query = prepared.get(query_name)
    if not isinstance(query, str) or not query.strip() or len(query) > 500:
        raise _err(422, 'VALIDATION_FAILED', '联网搜索词须为1至500字符的非空字符串')
    max_results = _ws_int(options, 'maxResults', 5, 1, 50)
    count = _ws_int(prepared, count_name, max_results, 1, 50)
    if count > max_results:
        raise _err(422, 'VALIDATION_FAILED', '联网搜索count不得超过已配置maxResults')

    url = _ws_url(config, provider)
    method = _ws_option(config, 'method', 'GET' if provider == 'CUSTOM' else 'POST')
    body: dict[str, Any] = {}
    if provider == 'ALIYUN':
        engine_type = _ws_option(options, 'engineType', 'CNLiteBasic')
        body['query'] = query
        body['engineType'] = engine_type
        body['contents'] = (
            {'mainText': False, 'markdownText': False}
            if engine_type == 'GlobalAdvanced'
            else {'mainText': False, 'markdownText': False, 'richMainBody': False, 'summary': False}
        )
        if engine_type != 'GlobalAdvanced':
            body['advancedParams'] = {'numResults': str(count)}
    elif provider == 'TAVILY':
        body = {'query': query, 'max_results': count, 'include_answer': False, 'include_raw_content': False}
    else:
        body.update(_ws_object(options, 'parameters'))
        for k, v in prepared.items():
            body[_ws_target_field(config, k)] = v
        if method == 'GET':
            for k, v in body.items():
                encoded_val = v if isinstance(v, str) else json.dumps(v, ensure_ascii=False)
                sep = '&' if '?' in url else '?'
                url += f'{sep}{quote(str(k), safe="")}={quote(encoded_val, safe="")}'

    cred_header = _ws_option(options, 'credentialHeader', 'Authorization') if provider == 'CUSTOM' else 'Authorization'
    cred_prefix = config['credentialPrefix'] if (provider == 'CUSTOM' and 'credentialPrefix' in config) else 'Bearer '
    req_body = json.dumps(body, ensure_ascii=False).encode('utf-8') if method == 'POST' else None
    _, _, raw_resp = http.request_bytes(
        run_id,
        method,
        url,
        config,
        body=req_body,
        content_type='application/json' if method == 'POST' else None,
        credential_header=cred_header,
        credential_prefix=cred_prefix,
    )

    def response_invalid() -> SessionError:
        return _err(502, 'DOWNSTREAM_RESPONSE_INVALID', '搜索服务返回无效结果')

    try:
        root = json.loads(http.safe_text(config, raw_resp.decode('utf-8', errors='replace')))
    except ValueError:
        raise response_invalid() from None
    if root is None:
        raise response_invalid()
    if provider != 'CUSTOM':
        if not isinstance(root, dict) or any(root.get(k) is not None for k in ('code', 'Code', 'error')):
            raise response_invalid()

    if provider == 'ALIYUN':
        mapping = {
            'results': '/pageItems', 'title': '/title', 'url': '/link',
            'snippet': '/snippet', 'source': '/hostname', 'publishedAt': '/publishedTime',
        }
    elif provider == 'TAVILY':
        mapping = {
            'results': '/results', 'title': '/title', 'url': '/url',
            'snippet': '/content', 'publishedAt': '/published_date',
        }
    else:
        mapping = _ws_object(config, 'outputMapping')

    found_items, items = resolve_json_pointer(root, _ws_pointer(mapping, 'results'))
    if not found_items or not isinstance(items, list):
        raise response_invalid()

    results: list[dict[str, str]] = []
    for item in items:
        if not isinstance(item, dict):
            raise response_invalid()
        row: dict[str, str] = {}
        for field in ('title', 'url', 'snippet', 'source', 'publishedAt'):
            if field in ('source', 'publishedAt') and field not in mapping:
                continue
            found_val, val = resolve_json_pointer(item, _ws_pointer(mapping, field))
            if field in ('source', 'publishedAt') and (not found_val or val is None):
                continue
            if not found_val or not isinstance(val, str):
                raise response_invalid()
            if field == 'url':
                try:
                    parse_http_uri(val)
                except SessionError:
                    raise response_invalid() from None
            row[field] = val
        if len(results) < count:
            results.append(row)
    return {'status': 'NO_DATA' if not results else 'SUCCESS', 'query': query, 'results': results}


# ---------------------------------------------------------------------------
# 固定业务脚本安全执行（对齐 ScriptService.java）
# ---------------------------------------------------------------------------


def _load_script_package(db, version_id: str) -> dict[str, Any]:
    row = db.execute(
        text("""
            SELECT id, resource_id, relative_path, sha256, interpreter, arguments_schema
            FROM newplatform.script_package
            WHERE id = :id AND status_cd = 'VALID'
        """),
        {'id': version_id},
    ).mappings().first()
    if row is None:
        raise _err(404, 'NOT_FOUND', '记录不存在或已删除')
    order = db.execute(
        text("""
            SELECT argument_name FROM newplatform.script_argument
            WHERE package_id = :id AND status_cd = 'VALID'
            ORDER BY ordinal
        """),
        {'id': version_id},
    ).scalars().all()
    return {
        'id': row['id'],
        'resourceId': row['resource_id'],
        'path': row['relative_path'],
        'sha256': row['sha256'],
        'interpreter': row['interpreter'],
        'argumentsSchema': json.loads(row['arguments_schema']) if isinstance(row['arguments_schema'], str) else (row['arguments_schema'] or {}),
        'argumentOrder': list(order),
    }


def _resolve_within(root: Path, relative: str) -> Path:
    if not relative or Path(relative).is_absolute():
        raise _err(422, 'VALIDATION_FAILED', '路径越出能力目录')
    candidate = (root / relative).resolve()
    root_resolved = root.resolve()
    try:
        candidate.relative_to(root_resolved)
    except ValueError:
        raise _err(422, 'VALIDATION_FAILED', '路径越出能力目录') from None
    return candidate


def _materialize_script(db, version: dict[str, Any]) -> tuple[Path, Path]:
    """核验数据库脚本正文 SHA-256 后物化为一次性临时入口文件。"""
    row = read_content(db, 'script', _text(version, 'path', ''))
    if row is None:
        raise _err(404, 'CONTENT_NOT_FOUND', '数据库正文不存在')
    raw = bytes(row.content)
    digest = sha256(raw).hexdigest()
    if len(raw) != row.size_bytes or digest != row.sha256:
        raise _err(500, 'CONTENT_INTEGRITY_FAILED', '数据库正文大小或SHA-256校验失败')
    if digest != version.get('sha256'):
        raise _err(409, 'SCRIPT_INTEGRITY_FAILED', '固定脚本正文完整性校验失败')

    directory = Path(tempfile.mkdtemp(prefix='platform-script-'))
    try:
        entry = _resolve_within(directory, _text(version, 'path', ''))
        entry.parent.mkdir(parents=True, exist_ok=True)
        entry.write_bytes(raw)
        return directory, entry
    except Exception:
        shutil.rmtree(directory, ignore_errors=True)
        raise


def _resolve_interpreter_executable(interpreter: str) -> str:
    """将 python3 映射到当前可用的 Python 解释器（规避 Windows 下 WindowsApps 空壳桩返回 9009）。"""
    if interpreter == 'python3':
        if os.name == 'nt':
            return sys.executable
        found = shutil.which('python3')
        if found and 'WindowsApps' not in found:
            return found
        return sys.executable
    return interpreter


def _terminate_process(proc: subprocess.Popen) -> None:
    try:
        proc.kill()
    except Exception:
        pass


def execute_script(
    engine,
    actor: dict[str, Any],
    resource_id: str,
    config: dict[str, Any],
    args: dict[str, Any],
    *,
    run_id: str = '',
    events: Callable[[str, dict[str, Any]], None] | None = None,
) -> dict[str, Any]:
    """以固定版本、参数 Schema 与受限环境安全执行维护者上传的脚本（对齐 ScriptService.execute）。"""
    version_id = _text(config, 'scriptVersionId', '')
    if not version_id:
        raise _err(503, 'DEPENDENCY_NOT_CONFIGURED', '未发布固定脚本版本')

    with engine.connect() as db:
        version = _load_script_package(db, version_id)
        if version['resourceId'] != resource_id:
            raise _err(403, 'PERMISSION_DENIED', '脚本版本不属于当前资源')
        schema = version.get('argumentsSchema') or {}
        if not schema:
            raise _err(422, 'VALIDATION_FAILED', '能力缺少参数Schema')
        prepared_args = prepare_schema_arguments(schema, args)
        script_dir, entry_path = _materialize_script(db, version)

    working = Path(tempfile.mkdtemp(prefix='platform-script-work-'))
    proc: subprocess.Popen | None = None
    try:
        timeout = _timeout_seconds(config)
        command = [_resolve_interpreter_executable(_text(version, 'interpreter', 'python3')), str(entry_path)]
        order = _strings(version, 'argumentOrder')
        if not order:
            command.append(json.dumps(prepared_args, ensure_ascii=False))
        else:
            for key in order:
                val = prepared_args.get(key)
                command.append(val if isinstance(val, str) else json.dumps(val, ensure_ascii=False))

        safe_env = {k: v for k, v in os.environ.items() if k.upper() in SCRIPT_SAFE_ENV_KEYS}
        proc = subprocess.Popen(
            command,
            cwd=str(working),
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            env=safe_env,
            shell=False,
        )

        stdout_buf = bytearray()
        stderr_buf = bytearray()
        output_limited = threading.Event()

        def _drain(stream, dest: bytearray):
            try:
                while True:
                    chunk = stream.read(8192)
                    if not chunk:
                        break
                    if len(dest) + len(chunk) > MAX_SCRIPT_OUTPUT_BYTES:
                        output_limited.set()
                        _terminate_process(proc)
                        break
                    dest.extend(chunk)
            finally:
                try:
                    stream.close()
                except Exception:
                    pass

        t_out = threading.Thread(target=_drain, args=(proc.stdout, stdout_buf), daemon=True)
        t_err = threading.Thread(target=_drain, args=(proc.stderr, stderr_buf), daemon=True)
        t_out.start()
        t_err.start()

        try:
            proc.wait(timeout=timeout)
        except subprocess.TimeoutExpired:
            _terminate_process(proc)
            t_out.join(timeout=2)
            t_err.join(timeout=2)
            raise _err(504, 'TIMEOUT', '固定脚本执行超时') from None

        t_out.join(timeout=5)
        t_err.join(timeout=5)
        if output_limited.is_set():
            raise _err(502, 'OUTPUT_LIMIT', '脚本stdout或stderr超过2MiB，已终止执行')
        if proc.returncode != 0:
            raise _err(502, 'SCRIPT_FAILED', f'固定脚本退出码 {proc.returncode}')

        try:
            result = json.loads(stdout_buf.decode('utf-8'))
        except Exception:
            raise _err(502, 'MODEL_OUTPUT_INVALID', '下游返回无效JSON对象') from None
        if not isinstance(result, dict):
            raise _err(502, 'MODEL_OUTPUT_INVALID', '下游返回无效JSON对象')

        artifacts: list[dict[str, Any]] = []
        raw_artifacts = result.get('artifacts')
        if isinstance(raw_artifacts, list):
            for item in raw_artifacts:
                if not isinstance(item, dict):
                    raise _err(502, 'SCRIPT_OUTPUT_INVALID', '成果清单格式错误')
                rel_path = str(item.get('path') or '')
                if not rel_path or Path(rel_path).is_absolute():
                    raise _err(502, 'SCRIPT_OUTPUT_INVALID', '成果路径无效')
                raw_file = working / rel_path
                if raw_file.is_symlink():
                    raise _err(502, 'SCRIPT_OUTPUT_INVALID', '成果路径无效')
                try:
                    resolved = _resolve_within(working, rel_path)
                except SessionError:
                    raise _err(502, 'SCRIPT_OUTPUT_INVALID', '成果路径无效') from None
                if not resolved.is_file():
                    raise _err(502, 'SCRIPT_OUTPUT_INVALID', '成果路径无效')
                if resolved.stat().st_size > MAX_ARTIFACT_BYTES:
                    raise _err(502, 'SCRIPT_OUTPUT_INVALID', '单个成果超过32MiB')
                artifact = persist_artifact(
                    engine,
                    actor,
                    run_id,
                    str(item.get('name') or resolved.name),
                    str(item.get('mimeType') or 'application/octet-stream'),
                    resolved.read_bytes(),
                )
                artifacts.append(artifact)
                if events is not None:
                    events('artifact.ready', {'file': artifact})

        result['artifacts'] = artifacts
        result['scriptVersionId'] = version_id
        return result
    except SessionError:
        raise
    except Exception as exc:
        raise _err(502, 'SCRIPT_FAILED', f'脚本执行失败（{type(exc).__name__}）') from None
    finally:
        if proc is not None and proc.poll() is None:
            _terminate_process(proc)
        shutil.rmtree(script_dir, ignore_errors=True)
        shutil.rmtree(working, ignore_errors=True)


# ---------------------------------------------------------------------------
# MCP 工具发现与受控调用（对齐 McpService.java）
# ---------------------------------------------------------------------------


def validate_mcp_config(config: dict[str, Any]) -> None:
    """校验 MCP 资源配置（供 integrator 接入资源写/发布入口）。"""
    if not isinstance(config, dict):
        raise _err(422, 'VALIDATION_FAILED', 'config 必须为对象')
    transport = _text(config, 'transport', 'STREAMABLE_HTTP')
    if transport not in ('STREAMABLE_HTTP', 'HTTP', 'SSE', 'STDIO'):
        raise _err(422, 'VALIDATION_FAILED', '未知MCP传输协议')
    _timeout_seconds(config)
    if transport == 'STDIO':
        if not _text(config, 'scriptVersionId', ''):
            raise _err(503, 'DEPENDENCY_NOT_CONFIGURED', 'Stdio未配置固定脚本版本')
    else:
        parse_http_uri(_text(config, 'url', ''))
        for key in _as_dict(config, 'headers'):
            if str(key).lower() in {'authorization', 'cookie', 'x-user-id', 'x-tenant-id'}:
                raise _err(422, 'VALIDATION_FAILED', 'MCP身份凭证必须使用credentialRef')
    for field, rule in _as_dict(config, 'identityMapping').items():
        if not isinstance(rule, dict):
            raise _err(422, 'VALIDATION_FAILED', 'identityMapping规则必须为对象')
        if field not in ('userId', 'orgIds'):
            raise _err(422, 'VALIDATION_FAILED', '身份映射仅支持userId/orgIds')
        loc = _text(rule, 'in', 'arguments')
        if loc not in ('header', 'env', 'arguments') or (loc == 'header' and transport == 'STDIO') or (loc == 'env' and transport != 'STDIO'):
            raise _err(422, 'VALIDATION_FAILED', 'MCP身份映射仅支持HTTP header、Stdio env或工具arguments')


def load_mcp_revision(db, revision_id: str) -> dict[str, Any] | None:
    """独立读取 MCP 修订快照（含 mcp_definition、mcp_tool 与 mcp_allowed_tool）。"""
    row = db.execute(
        text("""
            SELECT r.id, r.resource_id, r.resource_type, r.published_version, r.source_status,
                   r.name, r.description,
                   m.transport, m.endpoint_url, m.credential_ref, m.read_only, m.timeout_seconds,
                   m.script_package_id, m.headers, m.identity_mapping, m.credential_prefix,
                   m.arguments, m.environment_refs, m.protocol_versions,
                   m.configured_fields, m.blank_references
            FROM newplatform.asset_revision r
            LEFT JOIN newplatform.mcp_definition m
              ON m.revision_id = r.id AND m.status_cd = 'VALID'
            WHERE r.id = :id AND r.status_cd = 'VALID'
        """),
        {'id': revision_id},
    ).mappings().first()
    if row is None:
        return None
    config: dict[str, Any] = dict.fromkeys(json.loads(row['configured_fields'] or '[]'))
    config.update(dict.fromkeys(json.loads(row['blank_references'] or '[]'), ''))
    for key, col in MCP_FIELDS.items():
        val = row.get(col)
        if val is not None:
            config[key] = json.loads(val) if key in MCP_JSON_FIELDS and isinstance(val, str) else val
    tools_rows = db.execute(
        text("""
            SELECT tool_name, description, title, input_schema, output_schema, annotations, metadata
            FROM newplatform.mcp_tool
            WHERE revision_id = :id AND status_cd = 'VALID'
            ORDER BY ordinal
        """),
        {'id': revision_id},
    ).mappings().all()
    tools_list = []
    for t in tools_rows:
        entry: dict[str, Any] = {'name': t['tool_name']}
        if t['description'] is not None:
            entry['description'] = t['description']
        if t['title'] is not None:
            entry['title'] = t['title']
        if t['input_schema'] is not None:
            entry['inputSchema'] = json.loads(t['input_schema']) if isinstance(t['input_schema'], str) else t['input_schema']
        if t['output_schema'] is not None:
            entry['outputSchema'] = json.loads(t['output_schema']) if isinstance(t['output_schema'], str) else t['output_schema']
        tools_list.append(entry)
    config['tools'] = tools_list
    allowed = db.execute(
        text("""
            SELECT tool_name FROM newplatform.mcp_allowed_tool
            WHERE revision_id = :id AND status_cd = 'VALID'
            ORDER BY ordinal
        """),
        {'id': revision_id},
    ).scalars().all()
    config['allowedTools'] = list(allowed)
    return {
        'id': row['resource_id'],
        'type': row['resource_type'],
        'status': row['source_status'],
        'publishedVersion': row['published_version'] or 0,
        'name': row['name'] or '',
        'description': row['description'] or '',
        'config': config,
    }


def _save_mcp_draft_tools(db, revision_id: str, tools: list[dict[str, Any]]) -> None:
    db.execute(
        text("UPDATE newplatform.mcp_tool SET status_cd='DELETED', row_version=row_version+1, updated_at=now() "
             "WHERE revision_id=:id AND status_cd='VALID'"),
        {'id': revision_id},
    )
    for ordinal, tool in enumerate(tools):
        db.execute(
            text("""
                INSERT INTO newplatform.mcp_tool
                  (revision_id, tool_name, description, title, input_schema, output_schema, ordinal, created_at, updated_at)
                VALUES (:rev, :name, :desc, :title, :in_schema, :out_schema, :ord, now(), now())
            """),
            {
                'rev': revision_id,
                'name': str(tool.get('name') or ''),
                'desc': tool.get('description'),
                'title': tool.get('title'),
                'in_schema': json.dumps(tool['inputSchema'], ensure_ascii=False) if 'inputSchema' in tool else None,
                'out_schema': json.dumps(tool['outputSchema'], ensure_ascii=False) if 'outputSchema' in tool else None,
                'ord': ordinal,
            },
        )


def _trusted_mcp_identity(config: dict[str, Any], actor: dict[str, Any], destination: str) -> dict[str, Any]:
    transport = _text(config, 'transport', 'STREAMABLE_HTTP')
    result: dict[str, Any] = {}
    for key, rule in _as_dict(config, 'identityMapping').items():
        if not isinstance(rule, dict):
            raise _err(422, 'VALIDATION_FAILED', 'identityMapping规则必须为对象')
        loc = _text(rule, 'in', 'arguments')
        if loc not in ('header', 'env', 'arguments') or (loc == 'header' and transport == 'STDIO') or (loc == 'env' and transport != 'STDIO'):
            raise _err(422, 'VALIDATION_FAILED', 'MCP身份映射仅支持HTTP header、Stdio env或工具arguments')
        if key == 'userId':
            val: Any = actor['userId']
        elif key == 'orgIds':
            val = list(actor.get('orgIds') or [])
        else:
            raise _err(422, 'VALIDATION_FAILED', '身份映射仅支持userId/orgIds')
        if loc == destination:
            result[_text(rule, 'name', key)] = val
    return result


def _mcp_http_rpc(
    url: str,
    headers: dict[str, str],
    timeout: int,
    method: str,
    params: dict[str, Any] | None = None,
    *,
    session_id: str | None = None,
    http_transport=None,
) -> tuple[Any, str | None]:
    """向 Streamable HTTP / SSE MCP 端点发送 JSON-RPC 2.0 请求。"""
    rpc_headers = {
        'Content-Type': 'application/json',
        'Accept': 'application/json, text/event-stream',
        **headers,
    }
    if session_id:
        rpc_headers['Mcp-Session-Id'] = session_id
    req_id = str(uuid4())
    payload: dict[str, Any] = {'jsonrpc': '2.0', 'id': req_id, 'method': method}
    if params is not None:
        payload['params'] = params

    client_kwargs: dict[str, Any] = {
        'follow_redirects': False,
        'trust_env': False,
        'timeout': httpx.Timeout(float(timeout), connect=min(10.0, float(timeout))),
    }
    if http_transport is not None:
        client_kwargs['transport'] = http_transport

    try:
        with httpx.Client(**client_kwargs) as client:
            resp = client.post(url, headers=rpc_headers, content=json.dumps(payload, ensure_ascii=False).encode('utf-8'))
            if resp.status_code < 200 or resp.status_code >= 300:
                raise _err(502, 'MCP_PROTOCOL_ERROR', f'MCP服务返回HTTP {resp.status_code}')
            next_session = resp.headers.get('mcp-session-id') or session_id
            ctype = resp.headers.get('content-type', '').lower()
            raw_text = resp.text
            if 'text/event-stream' in ctype:
                parsed_obj = None
                for line in raw_text.splitlines():
                    if line.startswith('data:'):
                        candidate = line[5:].strip()
                        if candidate:
                            parsed_obj = json.loads(candidate)
                if parsed_obj is None:
                    raise _err(502, 'MCP_PROTOCOL_ERROR', 'MCP SSE未返回有效JSON-RPC响应')
            else:
                parsed_obj = json.loads(raw_text)
    except SessionError:
        raise
    except httpx.TimeoutException:
        raise _err(504, 'TIMEOUT', 'MCP连接或协议调用超时') from None
    except Exception as exc:
        raise _err(502, 'MCP_PROTOCOL_ERROR', f'MCP连接或协议调用失败（{type(exc).__name__}）') from None

    if not isinstance(parsed_obj, dict):
        raise _err(502, 'MCP_PROTOCOL_ERROR', 'MCP响应格式无效')
    if 'error' in parsed_obj and parsed_obj['error'] is not None:
        raise _err(502, 'MCP_PROTOCOL_ERROR', 'MCP远端返回协议错误')
    return parsed_obj.get('result'), next_session


def _mcp_stdio_session(
    db,
    config: dict[str, Any],
    actor: dict[str, Any],
    *,
    encryption_key: str | None,
    operation: str,
    tool_name: str = '',
    arguments: dict[str, Any] | None = None,
) -> Any:
    """以固定发布脚本启动一次性 STDIO MCP 子进程并完成 JSON-RPC 2.0 交互。"""
    version_id = _text(config, 'scriptVersionId', '')
    if not version_id:
        raise _err(503, 'DEPENDENCY_NOT_CONFIGURED', 'Stdio未配置固定脚本版本')
    version = _load_script_package(db, version_id)
    script_dir, entry_path = _materialize_script(db, version)
    timeout = _timeout_seconds(config)
    proc: subprocess.Popen | None = None
    try:
        argv = [_resolve_interpreter_executable(_text(version, 'interpreter', 'python3')), str(entry_path)]
        argv.extend(_strings(config, 'arguments'))
        env = {k: v for k, v in os.environ.items() if k.upper() in SCRIPT_SAFE_ENV_KEYS}
        for env_key, ref in _as_dict(config, 'environmentRefs').items():
            env[str(env_key)] = resolve_secret_reference(db, str(ref), encryption_key=encryption_key)
        for env_key, val in _trusted_mcp_identity(config, actor, 'env').items():
            env[str(env_key)] = val if isinstance(val, str) else json.dumps(val, ensure_ascii=False)

        proc = subprocess.Popen(
            argv,
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            env=env,
            shell=False,
        )
        requests_lines = [
            json.dumps({
                'jsonrpc': '2.0',
                'id': 1,
                'method': 'initialize',
                'params': {'protocolVersion': '2024-11-05', 'capabilities': {}, 'clientInfo': {'name': 'newplatform', 'version': '1.0'}},
            }),
            json.dumps({'jsonrpc': '2.0', 'method': 'notifications/initialized'}),
        ]
        if operation == 'list':
            requests_lines.append(json.dumps({'jsonrpc': '2.0', 'id': 2, 'method': 'tools/list', 'params': {}}))
        else:
            requests_lines.append(json.dumps({
                'jsonrpc': '2.0',
                'id': 2,
                'method': 'tools/call',
                'params': {'name': tool_name, 'arguments': arguments or {}},
            }))
        input_payload = ('\n'.join(requests_lines) + '\n').encode('utf-8')
        try:
            stdout_bytes, _ = proc.communicate(input=input_payload, timeout=timeout)
        except subprocess.TimeoutExpired:
            _terminate_process(proc)
            raise _err(504, 'TIMEOUT', 'MCP Stdio调用超时') from None

        result_payload = None
        for line in stdout_bytes.decode('utf-8', errors='replace').splitlines():
            line = line.strip()
            if not line:
                continue
            try:
                msg = json.loads(line)
            except ValueError:
                continue
            if isinstance(msg, dict) and msg.get('id') == 2:
                if msg.get('error') is not None:
                    raise _err(502, 'MCP_PROTOCOL_ERROR', 'MCP Stdio返回协议错误')
                result_payload = msg.get('result')
        if result_payload is None:
            raise _err(502, 'MCP_PROTOCOL_ERROR', 'MCP返回空结果')
        return result_payload
    finally:
        if proc is not None and proc.poll() is None:
            _terminate_process(proc)
        shutil.rmtree(script_dir, ignore_errors=True)


def _build_mcp_http_headers(
    db,
    config: dict[str, Any],
    actor: dict[str, Any],
    *,
    encryption_key: str | None = None,
) -> dict[str, str]:
    headers: dict[str, str] = {}
    lower_map: dict[str, str] = {}
    for key, val in _as_dict(config, 'headers').items():
        lk = str(key).lower()
        if lk in {'authorization', 'cookie', 'x-user-id', 'x-tenant-id'}:
            raise _err(422, 'VALIDATION_FAILED', 'MCP身份凭证必须使用credentialRef')
        lower_map[lk] = str(key)
        headers[str(key)] = str(val)
    cred = resolve_secret_reference(db, _text(config, 'credentialRef', ''), encryption_key=encryption_key)
    if cred:
        headers['Authorization'] = _text(config, 'credentialPrefix', 'Bearer ') + cred
    for key, val in _trusted_mcp_identity(config, actor, 'header').items():
        # 大小写不敏感覆盖静态头，避免重复头
        lk = str(key).lower()
        if lk in lower_map and lower_map[lk] in headers:
            del headers[lower_map[lk]]
        headers[str(key)] = val if isinstance(val, str) else json.dumps(val, ensure_ascii=False)
    return headers


def discover_mcp_tools(
    engine,
    actor: dict[str, Any],
    resource_id: str,
    *,
    encryption_key: str | None = None,
    http_transport=None,
    mcp_transport=None,
) -> dict[str, Any]:
    """发现 MCP 远端工具并仅保存到草稿，不自动覆盖 allowedTools 或发布（对齐 McpService.discover）。"""
    from repository.audit_chain import append_operation_audit
    from service.model_resources import require

    with engine.connect() as db:
        row = directory_row(db, resource_id)
        if row is None:
            raise _err(404, 'NOT_FOUND', '记录不存在或已删除')
        require(db, row, actor, resource_id, 'EDIT')
        if row['resource_type'] != 'MCP':
            raise _err(422, 'VALIDATION_FAILED', '资源不是MCP')
        snap = load_mcp_revision(db, row['draft_id'])
        if snap is None:
            raise _err(404, 'NOT_FOUND', '记录不存在或已删除')
        config = snap['config']
        expected_version = row['row_version']
        transport = _text(config, 'transport', 'STREAMABLE_HTTP')
        if transport == 'STDIO':
            script_ver = _load_script_package(db, _text(config, 'scriptVersionId', ''))
            script_row = directory_row(db, script_ver['resourceId'])
            require(db, script_row, actor, script_ver['resourceId'], 'EDIT')

        if mcp_transport is not None:
            found = list(mcp_transport.list_tools(resource_id, config, actor))
        elif transport == 'STDIO':
            res = _mcp_stdio_session(db, config, actor, encryption_key=encryption_key, operation='list')
            found = list(res.get('tools') or []) if isinstance(res, dict) else []
        elif transport in ('STREAMABLE_HTTP', 'HTTP', 'SSE'):
            url = _text(config, 'url', '')
            parse_http_uri(url)
            headers = _build_mcp_http_headers(db, config, actor, encryption_key=encryption_key)
            timeout = _timeout_seconds(config)
            _, sess_id = _mcp_http_rpc(
                url, headers, timeout, 'initialize',
                {'protocolVersion': '2024-11-05', 'capabilities': {}, 'clientInfo': {'name': 'newplatform', 'version': '1.0'}},
                http_transport=http_transport,
            )
            res, _ = _mcp_http_rpc(url, headers, timeout, 'tools/list', {}, session_id=sess_id, http_transport=http_transport)
            if not isinstance(res, dict) or not isinstance(res.get('tools'), list):
                raise _err(502, 'MCP_PROTOCOL_ERROR', 'MCP未返回工具列表')
            found = list(res['tools'])
        else:
            raise _err(422, 'VALIDATION_FAILED', '未知MCP传输协议')

    with engine.begin() as db:
        lock(db, 'resource:' + resource_id)
        current = directory_row(db, resource_id)
        if current is None:
            raise _err(404, 'NOT_FOUND', '记录不存在或已删除')
        if current['row_version'] != expected_version:
            raise _err(409, 'VERSION_CONFLICT', 'MCP配置已变更，请重新发现工具')
        _save_mcp_draft_tools(db, current['draft_id'], found)
        saved = db.execute(
            text('UPDATE newplatform.asset_resource SET row_version=row_version+1, updated_at=now() '
                 'WHERE id=:id RETURNING id, row_version, published_version'),
            {'id': resource_id},
        ).mappings().one()
        operation = {
            'schemaVersion': 1,
            'actorName': actor['displayName'],
            'outcome': 'SUCCEEDED',
            'errorCode': None,
            'target': {
                'type': 'MCP',
                'id': resource_id,
                'name': current['draft_name'] or resource_id,
                'recordVersion': saved['row_version'],
                'publishedVersion': saved['published_version'] or None,
                'nameSource': None,
            },
            'changes': None,
            'changedFields': None,
            'dependencies': None,
            'maintenance': {'packageVersionId': None, 'toolCount': len(found)},
            'assignment': None,
            'bundles': None,
            'affectedAudiences': None,
        }
        append_operation_audit(db, actor, 'MCP_TOOLS_DISCOVERED', operation, {})

    return {
        'resourceId': resource_id,
        'tools': found,
        'status': 'DRAFT',
        'message': '发现结果已保存到草稿，请选择allowedTools并发布',
    }


def invoke_mcp_tool(
    engine,
    actor: dict[str, Any],
    resource_id: str,
    args: dict[str, Any],
    *,
    config_override: dict[str, Any] | None = None,
    encryption_key: str | None = None,
    http_transport=None,
    mcp_transport=None,
) -> dict[str, Any]:
    """调用已发布 MCP 快照中的受控只读工具（对齐 McpService.invoke）。"""
    if config_override is None:
        _, snap = _load_resource_snapshot(engine, actor, resource_id, diagnostic=False)
        config = snap['config']
    else:
        config = config_override

    if config.get('readOnly') is not True:
        raise _err(422, 'VALIDATION_FAILED', 'MCP必须由维护者确认只读业务性质')
    tool_name = _text(args, 'toolName', '')
    if tool_name not in _strings(config, 'allowedTools'):
        raise _err(403, 'PERMISSION_DENIED', 'MCP工具不在已发布允许列表')

    snapshot_tools = [t for t in (config.get('tools') or []) if isinstance(t, dict)]
    matched = next((t for t in snapshot_tools if t.get('name') == tool_name), None)
    if matched is None:
        raise _err(404, 'TOOL_NOT_FOUND', '已发布MCP快照未发现该工具')

    # 先叠加服务端可信身份映射，再按发布快照的 inputSchema 校验，防模型伪造身份
    raw_input = _as_dict(args, 'arguments')
    trusted_input = {**raw_input, **_trusted_mcp_identity(config, actor, 'arguments')}
    tool_schema = _as_dict(matched, 'inputSchema')
    if not tool_schema:
        raise _err(422, 'VALIDATION_FAILED', '能力缺少参数Schema')
    validated_input = prepare_schema_arguments(tool_schema, trusted_input)

    transport = _text(config, 'transport', 'STREAMABLE_HTTP')
    with engine.connect() as db:
        if mcp_transport is not None:
            mapped = mcp_transport.call_tool(resource_id, config, actor, tool_name, validated_input)
        elif transport == 'STDIO':
            mapped = _mcp_stdio_session(
                db, config, actor, encryption_key=encryption_key, operation='call',
                tool_name=tool_name, arguments=validated_input,
            )
        elif transport in ('STREAMABLE_HTTP', 'HTTP', 'SSE'):
            url = _text(config, 'url', '')
            parse_http_uri(url)
            headers = _build_mcp_http_headers(db, config, actor, encryption_key=encryption_key)
            timeout = _timeout_seconds(config)
            _, sess_id = _mcp_http_rpc(
                url, headers, timeout, 'initialize',
                {'protocolVersion': '2024-11-05', 'capabilities': {}, 'clientInfo': {'name': 'newplatform', 'version': '1.0'}},
                http_transport=http_transport,
            )
            mapped, _ = _mcp_http_rpc(
                url, headers, timeout, 'tools/call',
                {'name': tool_name, 'arguments': validated_input},
                session_id=sess_id, http_transport=http_transport,
            )
        else:
            raise _err(422, 'VALIDATION_FAILED', '未知MCP传输协议')

    if not isinstance(mapped, dict):
        raise _err(502, 'MCP_PROTOCOL_ERROR', 'MCP返回空结果')
    if mapped.get('isError') is True:
        raise _err(502, 'MCP_TOOL_FAILED', '远端MCP工具返回isError')
    return {'toolName': tool_name, 'result': mapped}


# ---------------------------------------------------------------------------
# 内置只读 Java 查询工具与统一能力调用入口（对齐 CapabilityService.java）
# ---------------------------------------------------------------------------


def _default_java_tools() -> dict[str, dict[str, Any]]:
    return {
        'current_identity': {
            'handlerId': 'current_identity',
            'name': '当前调用者身份',
            'description': '读取当前运行服务端已验证的用户标识、名称、组织和角色',
            'inputSchema': {'type': 'object', 'properties': {}, 'additionalProperties': False},
            'query': lambda actor, _args: {
                'userId': actor['userId'],
                'displayName': actor['displayName'],
                'orgIds': list(actor.get('orgIds') or []),
                'roles': list(actor.get('roles') or []),
            },
        }
    }


def list_java_tools(actor: dict[str, Any], *, java_tools: dict[str, dict[str, Any]] | None = None) -> list[dict[str, Any]]:
    """返回已注册的只读 Java 查询工具清单（仅真人会话，API Key 返回 403）。"""
    _require_human(actor)
    registry = {**_default_java_tools(), **(java_tools or {})}
    return [
        {
            'handlerId': item['handlerId'],
            'name': item['name'],
            'description': item['description'],
            'inputSchema': deepcopy(item['inputSchema']),
        }
        for _, item in sorted(registry.items(), key=lambda kv: kv[0])
    ]


def validate_tool_config(config: dict[str, Any], *, java_tools: dict[str, dict[str, Any]] | None = None) -> None:
    """统一校验 TOOL 资源配置（供 integrator 接入 service/model_resources.py）。"""
    if not isinstance(config, dict):
        raise _err(422, 'VALIDATION_FAILED', 'config 必须为对象')
    kind = _text(config, 'kind', '')
    if kind not in ('HTTP', 'JAVA', 'SCRIPT', 'WEB_SEARCH', 'HTTP_REQUEST'):
        raise _err(422, 'VALIDATION_FAILED', '工具类型须为HTTP/JAVA/SCRIPT/WEB_SEARCH/HTTP_REQUEST')
    if config.get('readOnly') is not True:
        raise _err(422, 'VALIDATION_FAILED', '须明确确认工具只读业务性质')
    if kind == 'HTTP_REQUEST':
        if not _text(config, 'httpRequestId', ''):
            raise _err(422, 'VALIDATION_FAILED', '引用 HTTP 请求工具须提供 httpRequestId')
        return
    if not configured_input_schema(config, {}):
        raise _err(422, 'VALIDATION_FAILED', '工具缺少真实输入Schema')
    validate_schema(config.get('outputSchema'), output=True)
    _timeout_seconds(config)
    if kind == 'JAVA':
        registry = {**_default_java_tools(), **(java_tools or {})}
        handler = registry.get(_text(config, 'handlerId', ''))
        if handler is None:
            raise _err(404, 'TOOL_NOT_FOUND', '未注册该Java只读查询')
        merge_documented_schema(handler['inputSchema'], config)
    elif kind == 'WEB_SEARCH':
        validate_web_search_config(config)
    elif kind == 'HTTP':
        url_preview = re.sub(r'\{[A-Za-z0-9_]+\}', 'preview', _text(config, 'url', ''))
        parse_http_uri(url_preview)
        method = _text(config, 'method', 'GET').upper()
        if method not in ('GET', 'HEAD', 'POST', 'PUT', 'PATCH', 'DELETE', 'OPTIONS'):
            raise _err(422, 'VALIDATION_FAILED', 'HTTP方法无效')
        for rule in _as_dict(config, 'parameterMapping').values():
            if not isinstance(rule, dict) or _text(rule, 'in', '') not in ('query', 'body', 'path'):
                raise _err(422, 'VALIDATION_FAILED', '工具仅支持query/body/path参数映射')


def _execute_legacy_http_tool(
    http: CapabilityHttpClient,
    actor: dict[str, Any],
    run_id: str,
    config: dict[str, Any],
    arguments: dict[str, Any],
) -> dict[str, Any]:
    """兼容旧版 TOOL.config.kind=HTTP 查询执行（对齐 CapabilityService.http）。"""
    if config.get('readOnly') is not True:
        raise _err(422, 'VALIDATION_FAILED', 'HTTP工具必须由维护者确认只读业务性质，不能按HTTP方法推断')
    schema = configured_input_schema(config, {})
    if not schema:
        raise _err(422, 'VALIDATION_FAILED', '能力缺少参数Schema')
    prepared = prepare_schema_arguments(schema, arguments)

    url = _text(config, 'url', '')
    method = _text(config, 'method', 'GET').upper()
    query: dict[str, Any] = {}
    body: dict[str, Any] = deepcopy(_as_dict(config, 'body'))
    mapping = _as_dict(config, 'parameterMapping')

    def _enc(val: Any) -> str:
        return quote(val if isinstance(val, str) else json.dumps(val, ensure_ascii=False), safe='')

    for arg_name, arg_val in prepared.items():
        rule = mapping.get(arg_name) if isinstance(mapping.get(arg_name), dict) else {}
        target = _text(rule, 'name', arg_name)
        loc = _text(rule, 'in', 'query' if method in ('GET', 'HEAD') else 'body')
        if loc == 'query':
            query[target] = arg_val
        elif loc == 'body':
            body[target] = arg_val
        elif loc == 'path':
            url = url.replace('{' + target + '}', _enc(arg_val))
        else:
            raise _err(422, 'VALIDATION_FAILED', '工具仅支持query/body/path受控参数映射')
    if '{' in url or '}' in url:
        raise _err(422, 'VALIDATION_FAILED', '路径参数缺失')

    for id_key, id_rule in _as_dict(config, 'identityMapping').items():
        if not isinstance(id_rule, dict):
            raise _err(422, 'VALIDATION_FAILED', 'identityMapping必须为对象')
        if id_key == 'userId':
            id_val: Any = actor['userId']
        elif id_key == 'orgIds':
            id_val = list(actor.get('orgIds') or [])
        else:
            raise _err(422, 'VALIDATION_FAILED', '身份映射仅支持userId/orgIds')
        target = _text(id_rule, 'name', id_key)
        loc = _text(id_rule, 'in', 'body')
        if loc == 'query':
            query[target] = id_val
        elif loc == 'body':
            body[target] = id_val
        else:
            raise _err(422, 'VALIDATION_FAILED', '身份映射仅支持query/body')

    for qk, qv in query.items():
        url += ('&' if '?' in url else '?') + f'{_enc(qk)}={_enc(qv)}'

    payload = json.dumps(body, ensure_ascii=False).encode('utf-8') if body else None
    _, _, raw_resp = http.request_bytes(
        run_id, method, url, config, body=payload, content_type='application/json' if body else None
    )
    try:
        raw = json.loads(http.safe_text(config, raw_resp.decode('utf-8', errors='replace')))
    except ValueError:
        raise _err(502, 'DOWNSTREAM_RESPONSE_INVALID', '查询工具未返回有效JSON') from None

    out_map = _as_dict(config, 'outputMapping')
    result: dict[str, Any] = {}
    if not out_map:
        result['data'] = raw
    else:
        for field_name, pointer_expr in out_map.items():
            if not isinstance(pointer_expr, str) or not pointer_expr.startswith('/'):
                raise _err(422, 'VALIDATION_FAILED', '输出映射使用JSON Pointer')
            found, val = resolve_json_pointer(raw, pointer_expr)
            if not found:
                raise _err(502, 'DOWNSTREAM_RESPONSE_INVALID', '输出映射字段缺失')
            result[field_name] = val
    if raw is None or (isinstance(raw, list) and not raw):
        raise _err(404, 'NO_DATA', '查询无数据')
    return result


def prepare_tool_invoke(engine, actor: dict[str, Any], resource_id: str) -> dict[str, Any]:
    """前置校验独立能力调用权限并加载已发布快照（建立 SSE 前调用）。"""
    _, resource = _load_resource_snapshot(engine, actor, resource_id, diagnostic=False)
    return resource


def invoke_capability(
    engine,
    actor: dict[str, Any],
    resource_id: str,
    arguments: Any,
    *,
    resource_snapshot: dict[str, Any] | None = None,
    run_id: str = '',
    allowed_origins=None,
    encryption_key: str | None = None,
    gims_config: dict[str, str] | None = None,
    http_transport=None,
    mcp_transport=None,
    java_tools: dict[str, dict[str, Any]] | None = None,
    events: Callable[[str, dict[str, Any]], None] | None = None,
) -> dict[str, Any]:
    """统一已发布能力调用入口（对齐 CapabilityService.invoke）。"""
    if not isinstance(arguments, dict):
        raise _err(422, 'VALIDATION_FAILED', 'arguments 必须为对象')
    resource = resource_snapshot if resource_snapshot is not None else prepare_tool_invoke(engine, actor, resource_id)
    rtype = _text(resource, 'type', '')
    config = _as_dict(resource, 'config')

    if rtype == 'TOOL' and _text(config, 'kind', '') == 'KNOWLEDGE_POLICY':
        raise _err(403, 'POLICY_RESOURCE_ONLY', '知识策略资源只能用于知识库策略绑定')

    output_schema = config.get('outputSchema') if rtype == 'TOOL' else None
    if isinstance(output_schema, dict) and output_schema:
        validate_schema(output_schema, output=True)

    http = _make_http_client(engine, encryption_key=encryption_key, http_transport=http_transport)
    start = perf_counter()

    try:
        if rtype == 'MCP':
            result = invoke_mcp_tool(
                engine, actor, resource_id, arguments,
                config_override=config, encryption_key=encryption_key,
                http_transport=http_transport, mcp_transport=mcp_transport,
            )
        elif rtype == 'SCRIPT':
            result = execute_script(engine, actor, resource_id, config, arguments, run_id=run_id, events=events)
        elif rtype == 'TOOL':
            kind = _text(config, 'kind', '')
            if kind == 'SCRIPT':
                script_id = _text(config, 'scriptId', '')
                _, script_snap = _load_resource_snapshot(engine, actor, script_id, diagnostic=False)
                script_cfg = _as_dict(script_snap, 'config')
                doc_schema = merge_documented_schema(_as_dict(script_cfg, 'argumentsSchema'), config)
                prepared = prepare_schema_arguments(doc_schema, arguments)
                result = execute_script(engine, actor, script_id, script_cfg, prepared, run_id=run_id, events=events)
            elif kind == 'JAVA':
                registry = {**_default_java_tools(), **(java_tools or {})}
                handler = registry.get(_text(config, 'handlerId', ''))
                if handler is None:
                    raise _err(404, 'TOOL_NOT_FOUND', '未注册该Java只读查询')
                doc_schema = merge_documented_schema(handler['inputSchema'], config)
                prepared = prepare_schema_arguments(doc_schema, arguments)
                result = handler['query'](actor, prepared)
            elif kind == 'WEB_SEARCH':
                result = execute_web_search(http, run_id, config, arguments)
            elif kind == 'HTTP_REQUEST':
                http_req_id = _text(config, 'httpRequestId', '')
                exec_res = invoke_http_request(
                    engine, actor, http_req_id, arguments,
                    source='tool', allowed_origins=allowed_origins,
                    encryption_key=encryption_key, gims_config=gims_config,
                    http_transport=http_transport, trace_id=run_id,
                )
                result = exec_res['result']
            elif kind == 'HTTP':
                result = _execute_legacy_http_tool(http, actor, run_id, config, arguments)
            else:
                raise _err(422, 'NOT_IMPLEMENTED', '未配置支持的真实工具类型')
        elif rtype == 'SKILL':
            raise _err(422, 'SKILL_REQUIRES_AGENT', 'Skill请由Harness原生load_skill_through_path加载，不直接模拟执行')
        else:
            raise _err(422, 'VALIDATION_FAILED', '资源不是可调用能力')

        if isinstance(output_schema, dict) and output_schema:
            validator = _compile_validator(output_schema)
            if not validator.is_valid(result):
                raise _err(502, 'DOWNSTREAM_RESPONSE_INVALID', '工具结果不符合已发布输出Schema')

        elapsed_ms = int((perf_counter() - start) * 1000)
        LOG.info('capability_succeeded resourceId=%s type=%s durationMs=%s', resource_id, rtype, elapsed_ms)
        return result
    except Exception as exc:
        code = exc.code if isinstance(exc, SessionError) else 'CAPABILITY_INTERNAL_ERROR'
        elapsed_ms = int((perf_counter() - start) * 1000)
        LOG.warning('capability_failed resourceId=%s type=%s code=%s durationMs=%s', resource_id, rtype, code, elapsed_ms)
        raise
