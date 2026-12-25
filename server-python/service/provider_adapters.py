"""外部模型与向量服务协议适配器（对齐 Java ModelService / AgentModelHttpTransport 契约）。"""

from __future__ import annotations

import asyncio
from contextlib import aclosing
import json
from typing import Any
from urllib.parse import urlsplit

import httpx

from service.local_session import SessionError


def _origin(url: str) -> str:
    parsed = urlsplit(str(url or '').strip())
    if parsed.scheme not in ('http', 'https') or not parsed.netloc:
        raise SessionError(400, 'VALIDATION_FAILED', '上游服务地址格式无效')
    return f'{parsed.scheme}://{parsed.netloc}'


def _require_allowed(url: str, allowed_origins: set[str]):
    origin = _origin(url)
    if origin not in allowed_origins:
        raise SessionError(403, 'UPSTREAM_ORIGIN_DENIED', f'上游端点未在显式白名单中：{origin}')


def _chat_endpoint(base_url: str, chat_path: str | None = None) -> str:
    base = str(base_url or '').strip().rstrip('/')
    if not base:
        raise SessionError(503, 'DEPENDENCY_NOT_CONFIGURED', '模型地址或模型名未配置')
    _origin(base)
    path = str(chat_path or '').strip()
    if path:
        if not path.startswith('/'):
            path = '/' + path
        return base + path
    if base.endswith('/chat/completions'):
        return base
    return f'{base}/chat/completions'


def _sanitize_headers(raw_headers: Any) -> dict[str, str]:
    headers: dict[str, str] = {}
    if not isinstance(raw_headers, dict):
        return headers
    for key, value in raw_headers.items():
        name = str(key or '').strip()
        val = str(value or '').strip()
        if not name or '\r' in name or '\n' in name or '\r' in val or '\n' in val:
            continue
        headers[name] = val
    return headers


def _build_openai_messages(message: str, history: list[dict[str, Any]], options: dict[str, Any] | None) -> list[dict[str, Any]]:
    messages: list[dict[str, Any]] = []
    system_prompt = str((options or {}).get('systemPrompt') or '').strip()
    has_system = any(str(item.get('role') or '') == 'system' for item in (history or []))
    if system_prompt and not has_system:
        messages.append({'role': 'system', 'content': system_prompt})

    for item in history or []:
        role = str(item.get('role') or 'user')
        if role == 'tool':
            # 将平台工具步骤转成模型可理解的上下文摘要，兼容标准 OpenAI 协议。
            tool_name = str(item.get('name') or 'tool')
            call_id = str(item.get('callId') or f'call_{tool_name}')
            args_json = json.dumps(item.get('arguments') or {}, ensure_ascii=False, separators=(',', ':'))
            result_json = json.dumps(item.get('result'), ensure_ascii=False, separators=(',', ':'))
            messages.append({
                'role': 'assistant',
                'content': None,
                'tool_calls': [{
                    'id': call_id,
                    'type': 'function',
                    'function': {'name': tool_name, 'arguments': args_json},
                }],
            })
            messages.append({
                'role': 'tool',
                'tool_call_id': call_id,
                'name': tool_name,
                'content': result_json,
            })
        else:
            messages.append({'role': role, 'content': str(item.get('content') or '')})

    messages.append({'role': 'user', 'content': str(message or '')})
    return messages


def _build_openai_tools(raw_tools: Any) -> list[dict[str, Any]]:
    if not isinstance(raw_tools, list):
        return []
    result: list[dict[str, Any]] = []
    for item in raw_tools:
        if not isinstance(item, dict):
            continue
        if item.get('type') == 'function' and isinstance(item.get('function'), dict):
            result.append(item)
            continue
        name = str(item.get('name') or '').strip()
        if not name:
            continue
        result.append({
            'type': 'function',
            'function': {
                'name': name,
                'description': str(item.get('description') or ''),
                'parameters': item.get('inputSchema') or {'type': 'object', 'properties': {}},
            },
        })
    return result


def _parse_tool_arguments(raw_args: str) -> dict[str, Any]:
    text_val = (raw_args or '').strip()
    if not text_val:
        return {}
    try:
        parsed = json.loads(text_val)
    except ValueError:
        raise SessionError(502, 'MODEL_OUTPUT_INVALID', '模型返回的工具参数不是有效 JSON') from None
    if not isinstance(parsed, dict):
        raise SessionError(502, 'MODEL_OUTPUT_INVALID', '模型返回的工具参数必须为对象')
    return parsed


def default_text_model(
    engine,
    *,
    encryption_key: str | None = None,
    allowed_origins: set[str] | list[str] | tuple[str, ...] | None = None,
    http_transport: httpx.AsyncBaseTransport | None = None,
    default_timeout: float = 180.0,
):
    """标准启动默认文本模型适配器：按已发布模型配置与凭证引用流式调用 OpenAI 兼容上游。"""
    allowed = {_origin(item) for item in allowed_origins} if allowed_origins is not None else None

    def _resolve_auth_header(config: dict[str, Any]) -> tuple[str, str] | None:
        cred_ref = str(config.get('credentialRef') or '').strip()
        if not cred_ref:
            return None
        from service.capabilities import resolve_secret_reference

        with engine.connect() as db:
            secret = resolve_secret_reference(db, cred_ref, encryption_key=encryption_key)
        if not secret:
            return None
        prefix = config.get('credentialPrefix')
        if prefix is None:
            prefix_str = 'Bearer'
        else:
            prefix_str = str(prefix).strip()
        value = f'{prefix_str} {secret}'.strip() if prefix_str else secret
        return 'Authorization', value

    async def stream_reply(
        config: dict[str, Any],
        message: str,
        history: list[dict[str, Any]],
        options: dict[str, Any] | None = None,
    ):
        if not isinstance(config, dict):
            raise SessionError(503, 'DEPENDENCY_NOT_CONFIGURED', '模型配置缺失')
        base_url = str(config.get('baseUrl') or '').strip()
        model_name = str(config.get('model') or '').strip()
        if not base_url or not model_name:
            raise SessionError(503, 'DEPENDENCY_NOT_CONFIGURED', '模型地址或模型名未配置')

        endpoint = _chat_endpoint(base_url, config.get('chatPath'))
        if allowed is not None:
            _require_allowed(endpoint, allowed)

        headers = _sanitize_headers(config.get('headers'))
        headers.setdefault('Accept', 'text/event-stream, application/json')
        auth_pair = await asyncio.to_thread(_resolve_auth_header, config)
        if auth_pair is not None:
            headers[auth_pair[0]] = auth_pair[1]

        opt = dict(options or {})
        raw_timeout = opt.get('timeoutSeconds', config.get('timeoutSeconds', default_timeout))
        try:
            timeout_val = max(1.0, min(600.0, float(raw_timeout)))
        except (TypeError, ValueError):
            timeout_val = default_timeout

        payload: dict[str, Any] = {
            'model': model_name,
            'stream': True,
            'messages': _build_openai_messages(message, history, opt),
            'stream_options': {'include_usage': True},
        }
        if opt.get('maxTokens') is not None:
            payload['max_tokens'] = int(opt['maxTokens'])
        elif config.get('maxTokens') is not None:
            payload['max_tokens'] = int(config['maxTokens'])
        if opt.get('temperature') is not None:
            payload['temperature'] = float(opt['temperature'])
        elif config.get('temperature') is not None:
            payload['temperature'] = float(config['temperature'])
        if opt.get('chat_template_kwargs') is not None:
            payload['chat_template_kwargs'] = opt['chat_template_kwargs']
        if opt.get('reasoningEffort'):
            payload['reasoning_effort'] = opt['reasoningEffort']
        tools = _build_openai_tools(opt.get('tools'))
        if tools:
            payload['tools'] = tools

        client_kwargs: dict[str, Any] = {
            'timeout': timeout_val,
            'trust_env': False,
            'follow_redirects': False,
        }
        if http_transport is not None:
            client_kwargs['transport'] = http_transport

        pending_tool_calls: dict[int, dict[str, str]] = {}

        def _flush_tool_calls() -> list[dict[str, Any]]:
            emitted: list[dict[str, Any]] = []
            for idx in sorted(pending_tool_calls):
                item = pending_tool_calls[idx]
                name = item.get('name', '').strip()
                if not name:
                    continue
                emitted.append({
                    'type': 'tool_call',
                    'callId': item.get('id') or f'call_{idx}',
                    'name': name,
                    'arguments': _parse_tool_arguments(item.get('arguments', '')),
                })
            pending_tool_calls.clear()
            return emitted

        try:
            async with httpx.AsyncClient(**client_kwargs) as client:
                async with client.stream('POST', endpoint, json=payload, headers=headers) as response:
                    if response.status_code != 200:
                        raise SessionError(502, 'MODEL_UPSTREAM_FAILED', f'模型上游返回 HTTP {response.status_code}')
                    content_type = (response.headers.get('content-type') or '').lower()
                    if 'application/json' in content_type and 'text/event-stream' not in content_type:
                        raw_body = await response.aread()
                        try:
                            data = json.loads(raw_body.decode('utf-8'))
                        except ValueError:
                            raise SessionError(502, 'MODEL_OUTPUT_INVALID', '模型返回了无效 JSON') from None
                        choice = (data.get('choices') or [{}])[0]
                        msg = choice.get('message') or {}
                        reasoning = msg.get('reasoning_content') or msg.get('reasoning')
                        if reasoning:
                            yield {'type': 'reasoning', 'delta': str(reasoning)}
                        for tc in msg.get('tool_calls') or []:
                            fn = tc.get('function') or {}
                            yield {
                                'type': 'tool_call',
                                'callId': str(tc.get('id') or ''),
                                'name': str(fn.get('name') or ''),
                                'arguments': _parse_tool_arguments(str(fn.get('arguments') or '{}')),
                            }
                        if msg.get('content'):
                            yield str(msg['content'])
                        usage = data.get('usage')
                        if isinstance(usage, dict):
                            yield {
                                'type': 'usage',
                                'promptTokens': int(usage.get('prompt_tokens') or 0),
                                'completionTokens': int(usage.get('completion_tokens') or 0),
                                'totalTokens': int(usage.get('total_tokens') or 0),
                            }
                        return

                    async with aclosing(response.aiter_lines()) as lines:
                        async for line in lines:
                            if not line.startswith('data:'):
                                continue
                            raw = line[5:].strip()
                            if not raw or raw == '[DONE]':
                                break
                            try:
                                chunk = json.loads(raw)
                            except ValueError:
                                raise SessionError(502, 'MODEL_OUTPUT_INVALID', '模型 SSE 数据块不是有效 JSON') from None
                            usage = chunk.get('usage')
                            if isinstance(usage, dict):
                                yield {
                                    'type': 'usage',
                                    'promptTokens': int(usage.get('prompt_tokens') or 0),
                                    'completionTokens': int(usage.get('completion_tokens') or 0),
                                    'totalTokens': int(usage.get('total_tokens') or 0),
                                }
                            choices = chunk.get('choices') or []
                            if not choices:
                                continue
                            choice = choices[0]
                            delta = choice.get('delta') or {}
                            reasoning = delta.get('reasoning_content') or delta.get('reasoning')
                            if reasoning:
                                yield {'type': 'reasoning', 'delta': str(reasoning)}
                            for tc in delta.get('tool_calls') or []:
                                idx = int(tc.get('index', 0))
                                slot = pending_tool_calls.setdefault(idx, {'id': '', 'name': '', 'arguments': ''})
                                if tc.get('id'):
                                    slot['id'] = str(tc['id'])
                                fn = tc.get('function') or {}
                                if fn.get('name'):
                                    slot['name'] += str(fn['name'])
                                if fn.get('arguments'):
                                    slot['arguments'] += str(fn['arguments'])
                            content = delta.get('content')
                            if content:
                                yield str(content)
                            if choice.get('finish_reason') == 'tool_calls' and pending_tool_calls:
                                for tool_event in _flush_tool_calls():
                                    yield tool_event

                    for tool_event in _flush_tool_calls():
                        yield tool_event
        except asyncio.CancelledError:
            raise
        except SessionError:
            raise
        except httpx.TimeoutException:
            raise SessionError(504, 'MODEL_TIMEOUT', '模型上游请求超时') from None
        except httpx.HTTPError as exc:
            raise SessionError(502, 'MODEL_UPSTREAM_FAILED', f'模型上游连接失败：{type(exc).__name__}') from None

    return stream_reply


def openai_sse_text_model(allowed_origins: set[str], *, timeout: float = 15.0):
    """OpenAI 兼容 SSE 流式模型适配器；仅允许显式白名单端点。"""
    allowed = {_origin(item) for item in allowed_origins}

    async def stream_reply(config: dict, message: str, history: list[dict], options: dict | None = None):
        base = (config.get('baseUrl') or '').rstrip('/')
        _require_allowed(base, allowed)
        messages = _build_openai_messages(message, history, options)
        payload = {'model': config.get('model') or 'default', 'stream': True, 'messages': messages}
        async with httpx.AsyncClient(timeout=timeout, trust_env=False, follow_redirects=False) as client:
            async with client.stream('POST', f'{base}/chat/completions', json=payload) as response:
                if response.status_code != 200:
                    raise SessionError(502, 'MODEL_UPSTREAM_FAILED', f'模型上游返回 HTTP {response.status_code}')
                async with aclosing(response.aiter_lines()) as lines:
                    async for line in lines:
                        if not line.startswith('data:'):
                            continue
                        raw = line[5:].strip()
                        if not raw or raw == '[DONE]':
                            break
                        chunk = json.loads(raw)
                        delta = ((chunk.get('choices') or [{}])[0].get('delta') or {}).get('content')
                        if delta:
                            yield delta

    return stream_reply


class HttpVectorBackend:
    """OpenAI 兼容 Embeddings（经 LangChain 适配）+ Qdrant 兼容向量检索适配器；仅允许显式白名单端点。"""

    def __init__(
        self,
        embedding_base: str,
        qdrant_base: str,
        collection: str,
        allowed_origins: set[str],
        *,
        timeout: float = 10.0,
        embedding_model: str = 'fixture-embed',
        api_key: str = 'fixture-key',
    ):
        self.allowed = {_origin(item) for item in allowed_origins}
        self.embedding_base = embedding_base.rstrip('/')
        self.qdrant_base = qdrant_base.rstrip('/')
        self.collection = collection
        self.timeout = timeout
        self.embedding_model = embedding_model
        self.api_key = api_key
        _require_allowed(self.embedding_base, self.allowed)
        _require_allowed(self.qdrant_base, self.allowed)

    def embed(self, text_value: str) -> list[float]:
        from service.langchain_embeddings import create_langchain_embeddings

        base = self.embedding_base if self.embedding_base.endswith('/v1') else f'{self.embedding_base}/v1'
        embedder = create_langchain_embeddings(
            {'baseUrl': base, 'model': self.embedding_model, 'timeoutSeconds': self.timeout},
            api_key=self.api_key,
        )
        return embedder.embed_query(text_value)

    def embed_documents(self, texts: list[str]) -> list[list[float]]:
        from service.langchain_embeddings import create_langchain_embeddings

        base = self.embedding_base if self.embedding_base.endswith('/v1') else f'{self.embedding_base}/v1'
        embedder = create_langchain_embeddings(
            {'baseUrl': base, 'model': self.embedding_model, 'timeoutSeconds': self.timeout},
            api_key=self.api_key,
        )
        return embedder.embed_documents(texts)

    def upsert(self, point_id: str, vector: list[float], payload: dict):
        with httpx.Client(timeout=self.timeout, trust_env=False, follow_redirects=False) as client:
            resp = client.put(
                f'{self.qdrant_base}/collections/{self.collection}/points',
                json={'points': [{'id': point_id, 'vector': vector, 'payload': payload}]},
            )
            if resp.status_code != 200:
                raise SessionError(502, 'VECTOR_UPSERT_FAILED', f'向量写入返回 HTTP {resp.status_code}')

    def search(self, vector: list[float], limit: int = 8) -> list[dict]:
        with httpx.Client(timeout=self.timeout, trust_env=False, follow_redirects=False) as client:
            resp = client.post(
                f'{self.qdrant_base}/collections/{self.collection}/points/search',
                json={'vector': vector, 'limit': limit, 'with_payload': True},
            )
            if resp.status_code != 200:
                raise SessionError(502, 'VECTOR_SEARCH_FAILED', f'向量检索返回 HTTP {resp.status_code}')
            return list(resp.json().get('result', []))
