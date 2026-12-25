"""LangChain 文本向量化适配器（对齐 Java Spring AI Embedding 契约）。

通过 `langchain_openai.OpenAIEmbeddings`（`langchain_core.embeddings.Embeddings`）承担实际文本向量化，
按知识库发布快照解析嵌入模型配置与凭证引用，保持维度校验、批处理与失败错误码兼容。
"""

from __future__ import annotations

import math
from typing import Any
from urllib.parse import urlsplit

import httpx
from langchain_core.embeddings import Embeddings
from langchain_openai import OpenAIEmbeddings

from repository.model_resources import directory_row, snapshots
from service.local_session import SessionError


DEFAULT_BATCH_SIZE = 16
DEFAULT_TIMEOUT_SECONDS = 30.0


def _normalize_origin(url: str) -> str:
    parsed = urlsplit(str(url or "").strip())
    if parsed.scheme not in ("http", "https") or not parsed.netloc:
        raise SessionError(400, "VALIDATION_FAILED", "嵌入模型地址格式无效")
    return f"{parsed.scheme}://{parsed.netloc}"


def _sanitize_headers(raw: Any) -> dict[str, str]:
    headers: dict[str, str] = {}
    if not isinstance(raw, dict):
        return headers
    for key, val in raw.items():
        name = str(key or "").strip()
        value = str(val or "").strip()
        if not name or "\r" in name or "\n" in name or "\r" in value or "\n" in value:
            continue
        headers[name] = value
    return headers


def resolve_embedding_model_config(
    db,
    knowledge_snapshot: dict[str, Any],
) -> tuple[str, int, dict[str, Any]]:
    """按知识库发布快照及其冻结依赖版本解析嵌入模型配置与版本号。"""
    kb_config = knowledge_snapshot.get("config") or {}
    model_id = str(kb_config.get("embeddingModelId") or "").strip()
    if not model_id:
        raise SessionError(503, "DEPENDENCY_NOT_CONFIGURED", "知识库未配置嵌入模型")

    binding_versions = knowledge_snapshot.get("bindingVersions") or {}
    pinned_version = binding_versions.get(model_id)
    if pinned_version is not None and int(pinned_version) > 0:
        rev_id = f"{model_id}:{int(pinned_version)}"
        loaded = snapshots(db, [rev_id])
        snap = loaded.get(rev_id)
        if snap is not None:
            return model_id, int(pinned_version), dict(snap.get("config") or {})

    row = directory_row(db, model_id)
    if row is None or row["resource_type"] != "MODEL" or not row["published_revision_id"]:
        raise SessionError(409, "RESOURCE_NOT_PUBLISHED", "嵌入模型尚未发布")
    loaded = snapshots(db, [row["published_revision_id"]])
    snap = loaded.get(row["published_revision_id"])
    if snap is None:
        raise SessionError(409, "RESOURCE_NOT_PUBLISHED", "嵌入模型发布快照不可用")
    return model_id, int(row["published_version"] or 1), dict(snap.get("config") or {})


class PlatformLangChainEmbeddings(Embeddings):
    """基于 LangChain OpenAIEmbeddings 的平台文本向量化封装，含维度校验、批处理与错误码归一化。"""

    def __init__(
        self,
        *,
        base_url: str,
        model: str,
        api_key: str = "no-key",
        dimension: int | None = None,
        batch_size: int = DEFAULT_BATCH_SIZE,
        timeout_seconds: float = DEFAULT_TIMEOUT_SECONDS,
        headers: dict[str, str] | None = None,
        http_client: httpx.Client | None = None,
        allowed_origins: set[str] | list[str] | tuple[str, ...] | None = None,
    ) -> None:
        clean_base = str(base_url or "").strip().rstrip("/")
        clean_model = str(model or "").strip()
        if not clean_base or not clean_model:
            raise SessionError(503, "DEPENDENCY_NOT_CONFIGURED", "嵌入模型地址或模型名未配置")
        origin = _normalize_origin(clean_base)
        if allowed_origins is not None:
            allowed = {_normalize_origin(item) for item in allowed_origins}
            if origin not in allowed:
                raise SessionError(403, "UPSTREAM_ORIGIN_DENIED", f"上游端点未在显式白名单中：{origin}")

        self.base_url = clean_base
        self.model = clean_model
        self.dimension = int(dimension) if dimension is not None and int(dimension) > 0 else None
        self.batch_size = max(1, min(256, int(batch_size or DEFAULT_BATCH_SIZE)))
        self.timeout_seconds = max(1.0, min(300.0, float(timeout_seconds or DEFAULT_TIMEOUT_SECONDS)))
        self._owns_client = http_client is None
        self._http_client = http_client or httpx.Client(
            timeout=self.timeout_seconds,
            trust_env=False,
            follow_redirects=False,
        )

        embed_kwargs: dict[str, Any] = {
            "model": self.model,
            "openai_api_base": self.base_url,
            "openai_api_key": api_key or "no-key",
            "chunk_size": self.batch_size,
            "max_retries": 0,
            "check_embedding_ctx_length": False,
            "http_client": self._http_client,
        }
        if self.dimension is not None:
            embed_kwargs["dimensions"] = self.dimension
        clean_headers = _sanitize_headers(headers)
        if clean_headers:
            embed_kwargs["default_headers"] = clean_headers

        self.client = OpenAIEmbeddings(**embed_kwargs)

    def _validate_vectors(self, vectors: list[list[float]], expected_count: int) -> list[list[float]]:
        if len(vectors) != expected_count:
            raise SessionError(
                502,
                "EMBEDDING_UPSTREAM_FAILED",
                f"嵌入向量数量不匹配：预期 {expected_count}，实际 {len(vectors)}",
            )
        normalized: list[list[float]] = []
        inferred_dim = self.dimension
        for vec in vectors:
            if not isinstance(vec, list) or not vec:
                raise SessionError(502, "EMBEDDING_UPSTREAM_FAILED", "嵌入上游返回空向量")
            floats = [float(x) for x in vec]
            if inferred_dim is None:
                inferred_dim = len(floats)
            elif len(floats) != inferred_dim:
                raise SessionError(
                    502,
                    "EMBEDDING_DIMENSION_MISMATCH",
                    f"嵌入向量维度不匹配：预期 {inferred_dim}，实际 {len(floats)}",
                )
            normalized.append(floats)
        return normalized

    def embed_documents(self, texts: list[str]) -> list[list[float]]:
        if not texts:
            return []
        try:
            all_vectors: list[list[float]] = []
            for start in range(0, len(texts), self.batch_size):
                batch = [str(item) for item in texts[start : start + self.batch_size]]
                raw = self.client.embed_documents(batch)
                all_vectors.extend(self._validate_vectors(raw, len(batch)))
            return all_vectors
        except SessionError:
            raise
        except httpx.TimeoutException:
            raise SessionError(504, "EMBEDDING_TIMEOUT", "嵌入服务请求超时") from None
        except Exception as exc:
            status = getattr(exc, "status_code", None)
            detail = f"HTTP {status}" if status else type(exc).__name__
            raise SessionError(502, "EMBEDDING_UPSTREAM_FAILED", f"嵌入上游调用失败：{detail}") from None

    def embed_query(self, text: str) -> list[float]:
        vectors = self.embed_documents([str(text)])
        return vectors[0]

    def close(self) -> None:
        if self._owns_client:
            self._http_client.close()


def create_langchain_embeddings(
    model_config: dict[str, Any],
    *,
    engine=None,
    api_key: str | None = None,
    encryption_key: str | None = None,
    batch_size: int = DEFAULT_BATCH_SIZE,
    http_client: httpx.Client | None = None,
    allowed_origins: set[str] | list[str] | tuple[str, ...] | None = None,
) -> PlatformLangChainEmbeddings:
    """根据已发布模型配置创建 LangChain OpenAIEmbeddings 实例。"""
    resolved_key = api_key
    cred_ref = str(model_config.get("credentialRef") or "").strip()
    if resolved_key is None and cred_ref and engine is not None:
        from service.capabilities import resolve_secret_reference

        with engine.connect() as db:
            resolved_key = resolve_secret_reference(db, cred_ref, encryption_key=encryption_key)
    raw_dim = model_config.get("dimension")
    dimension = int(raw_dim) if isinstance(raw_dim, (int, float)) and not isinstance(raw_dim, bool) and int(raw_dim) > 0 else None
    raw_timeout = model_config.get("timeoutSeconds", DEFAULT_TIMEOUT_SECONDS)
    return PlatformLangChainEmbeddings(
        base_url=str(model_config.get("baseUrl") or ""),
        model=str(model_config.get("model") or ""),
        api_key=resolved_key or "no-key",
        dimension=dimension,
        batch_size=batch_size,
        timeout_seconds=float(raw_timeout or DEFAULT_TIMEOUT_SECONDS),
        headers=model_config.get("headers") if isinstance(model_config.get("headers"), dict) else None,
        http_client=http_client,
        allowed_origins=allowed_origins,
    )


def _cosine_similarity(a: list[float], b: list[float]) -> float:
    if len(a) != len(b) or not a:
        return 0.0
    dot = sum(x * y for x, y in zip(a, b))
    norm_a = math.sqrt(sum(x * x for x in a))
    norm_b = math.sqrt(sum(y * y for y in b))
    if norm_a == 0.0 or norm_b == 0.0:
        return 0.0
    return dot / (norm_a * norm_b)


class LangChainVectorIndexAdapter:
    """基于 LangChain 向量化的知识库索引与检索适配器，支持直接接入 process_local_job 与 vector_search_response。"""

    def __init__(
        self,
        engine,
        *,
        encryption_key: str | None = None,
        batch_size: int = DEFAULT_BATCH_SIZE,
        http_client: httpx.Client | None = None,
        allowed_origins: set[str] | list[str] | tuple[str, ...] | None = None,
        default_model_config: dict[str, Any] | None = None,
    ) -> None:
        self.engine = engine
        self.encryption_key = encryption_key
        self.batch_size = batch_size
        self.http_client = http_client
        self.allowed_origins = allowed_origins
        self.default_model_config = default_model_config
        self._store: dict[str, dict[str, list[float]]] = {}
        self._last_model_config: dict[str, Any] | None = default_model_config
        self.embed_calls = 0

    def _build_embedder(self, model_config: dict[str, Any] | None = None) -> PlatformLangChainEmbeddings:
        cfg = model_config or self._last_model_config or self.default_model_config
        if not cfg:
            raise SessionError(503, "DEPENDENCY_NOT_CONFIGURED", "嵌入模型配置不可用")
        return create_langchain_embeddings(
            cfg,
            engine=self.engine,
            encryption_key=self.encryption_key,
            batch_size=self.batch_size,
            http_client=self.http_client,
            allowed_origins=self.allowed_origins,
        )

    def index(
        self,
        generation_id: str,
        items: dict[str, str],
        *,
        model_config: dict[str, Any] | None = None,
    ) -> None:
        if not items:
            self._store[generation_id] = {}
            return
        if model_config:
            self._last_model_config = model_config
        ids = list(items.keys())
        texts = [items[cid] for cid in ids]
        embedder = self._build_embedder(model_config)
        try:
            vectors = embedder.embed_documents(texts)
            self.embed_calls += 1
        finally:
            embedder.close()
        self._store[generation_id] = {cid: vec for cid, vec in zip(ids, vectors)}

    def delete(self, generation_id: str) -> None:
        self._store.pop(generation_id, None)

    def search(
        self,
        query: str,
        *,
        model_config: dict[str, Any] | None = None,
        top_k: int = 32,
    ) -> list[tuple[str, float]]:
        if model_config:
            self._last_model_config = model_config
        embedder = self._build_embedder(model_config)
        try:
            query_vec = embedder.embed_query(query)
            self.embed_calls += 1
        finally:
            embedder.close()
        scored: list[tuple[str, float]] = []
        for entries in self._store.values():
            for cid, vec in entries.items():
                score = _cosine_similarity(query_vec, vec)
                if score > 0.0:
                    scored.append((cid, round(score, 6)))
        scored.sort(key=lambda pair: (-pair[1], pair[0]))
        return scored[:top_k]
