"""知识库高级分块与父子重排回取（对齐 DocumentChunker.java / KnowledgeService.java）。

支持四种确定性策略：
- GENERAL：固定字符窗口与指定重叠
- RECURSIVE：优先段落、再句子、最后硬长度，不跨解析段/PDF 页
- HEADING：按可识别标题层级分节，有效重叠固定为 0，保留所属标题上下文
- PARENT_CHILD：无重叠递归父块 + 父块内递归子块，仅子块向量化，命中子块后去重回取父块再重排
"""

from __future__ import annotations

from bisect import bisect_left, bisect_right
from dataclasses import dataclass
from hashlib import md5
import math
import re
from typing import Any, Callable, Mapping, Sequence
from uuid import UUID

from service.local_session import SessionError

VALID_STRATEGIES = ("GENERAL", "RECURSIVE", "HEADING", "PARENT_CHILD")

# 与 Java DocumentChunker 正则保持一致
_PARAGRAPH_RE = re.compile(
    r"(?:\r\n|[\n\r\u2028\u2029])[\t ]*(?:(?:\r\n|[\n\r\u2028\u2029])[\t ]*)*"
)
_SENTENCE_RE = re.compile(r"(?:[。！？!?；;]+|\.(?=\s|$))[”’\"'）)】]*[\t ]*")
_MARKDOWN_RE = re.compile(r"^ {0,3}(#{1,6})[\t ]+\S.*$")
_CHINESE_RE = re.compile(r"^第[〇零一二三四五六七八九十百千万两0-9]+([章节篇部卷])(?:[\t ]*.*)$")
_CHINESE_NUMBER_RE = re.compile(r"^([一二三四五六七八九十百]+)、[\t ]*(\S.*)$")
_CHINESE_NESTED_RE = re.compile(r"^[（(][一二三四五六七八九十百]+[）)][\t ]*(\S.*)$")
_DECIMAL_RE = re.compile(r"^([1-9][0-9]*(?:\.[1-9][0-9]*){1,5})[.、]?[\t ]+(\S.*)$")
_NUMBER_RE = re.compile(r"^[1-9][0-9]*[.、]?[\t ]+(\S.*)$")
_BODY_PUNCTUATION_RE = re.compile(r"[。！？!?；;，,]")
_LINE_RE = re.compile(r"[^\r\n]*(?:\r\n|\r|\n|$)")


@dataclass(frozen=True)
class Segment:
    """解析后的文本片段或 PDF 页面；无唯一页码时 page 为 None。"""

    page: int | None
    location: str
    text: str


@dataclass(frozen=True)
class ChunkSettings:
    """校验后的分块参数；HEADING 有效 overlap 恒为 0，非 PARENT_CHILD 时 parent_size 为 0。"""

    strategy: str = "GENERAL"
    size: int = 1000
    overlap: int = 150
    parent_size: int = 0


@dataclass(frozen=True)
class ChunkPart:
    """分块计划条目；parent_ordinal 指向同一计划中的父块下标，普通策略为 None。"""

    segment: Segment
    parent_ordinal: int | None
    is_parent: bool


@dataclass(frozen=True)
class _Heading:
    level: int
    text: str


@dataclass(frozen=True)
class _Line:
    start: int
    text: str


def _invalid(message: str) -> SessionError:
    return SessionError(400, "VALIDATION_FAILED", message)


def _exact_int(config: Mapping[str, Any], key: str, fallback: int) -> int:
    value = config.get(key)
    if value is None:
        return fallback
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise _invalid(f"{key}须为整数数字")
    if isinstance(value, float):
        if not math.isfinite(value) or int(value) != value:
            raise _invalid(f"{key}须为整数且不超过允许范围")
        value = int(value)
    if not -2147483648 <= value <= 2147483647:
        raise _invalid(f"{key}须为整数且不超过允许范围")
    return value


def parse_chunk_settings(config: Mapping[str, Any] | None) -> ChunkSettings:
    """解析并校验知识库分块配置；省略或空白策略按历史缺省 GENERAL 处理。"""
    cfg = config or {}
    raw_strategy = cfg.get("chunkStrategy")
    if raw_strategy is not None and not isinstance(raw_strategy, str):
        raise _invalid("切片策略须为字符串")
    name = (raw_strategy or "").strip()
    strategy = name if name else "GENERAL"
    if strategy not in VALID_STRATEGIES:
        raise _invalid("不支持的切片策略，仅支持GENERAL、RECURSIVE、HEADING、PARENT_CHILD")

    size = _exact_int(cfg, "chunkSize", 1000)
    overlap = _exact_int(cfg, "chunkOverlap", 150)
    parent_size = _exact_int(cfg, "parentChunkSize", 4000)

    if size < 64 or size > 16000 or overlap < 0 or overlap > 15999 or (strategy != "HEADING" and overlap >= size):
        raise _invalid("切片大小须在64至16000间，重叠须为非负整数且小于切片大小")
    if parent_size < 64 or parent_size > 16000:
        raise _invalid("父块长度须为64至16000间的整数")
    if strategy == "PARENT_CHILD" and parent_size <= size:
        raise _invalid("父块长度必须大于子块长度")

    return ChunkSettings(
        strategy=strategy,
        size=size,
        overlap=0 if strategy == "HEADING" else overlap,
        parent_size=parent_size if strategy == "PARENT_CHILD" else 0,
    )


def _slice(source: Segment, start: int, end: int, prefix: str) -> Segment:
    return Segment(
        page=source.page,
        location=f"{source.location}:chars:{start}-{end}",
        text=prefix + source.text[start:end],
    )


def _boundaries(pattern: re.Pattern[str], text: str, start: int, end: int) -> list[int]:
    return [match.end() for match in pattern.finditer(text, start, end)]


def _last_boundary(boundaries: list[int], start: int, limit: int) -> int:
    idx = bisect_right(boundaries, limit) - 1
    return boundaries[idx] if idx >= 0 and boundaries[idx] > start else start


def _first_boundary(boundaries: list[int], minimum: int, end: int) -> int:
    idx = bisect_left(boundaries, minimum)
    return boundaries[idx] if idx < len(boundaries) and boundaries[idx] < end else end


def _is_high_surrogate(ch: str) -> bool:
    code = ord(ch)
    return 0xD800 <= code <= 0xDBFF


def _is_low_surrogate(ch: str) -> bool:
    code = ord(ch)
    return 0xDC00 <= code <= 0xDFFF


def _safe_end(text: str, end: int) -> int:
    if 0 < end < len(text) and _is_high_surrogate(text[end - 1]) and _is_low_surrogate(text[end]):
        return end - 1
    return end


def _recursive(
    source: Segment,
    from_pos: int,
    to_pos: int,
    size: int,
    overlap: int,
    first_prefix: str,
    continuation_prefix: str,
    output: list[Segment],
) -> None:
    text = source.text
    paragraphs = _boundaries(_PARAGRAPH_RE, text, from_pos, to_pos)
    sentences = _boundaries(_SENTENCE_RE, text, from_pos, to_pos)
    covered = from_pos
    start = from_pos
    while start < to_pos:
        prefix = first_prefix if start == from_pos else continuation_prefix
        limit = min(to_pos, start + size - len(prefix))
        end = to_pos if limit == to_pos else _last_boundary(paragraphs, covered, limit)
        if end <= covered:
            end = _last_boundary(sentences, covered, limit)
        if end <= covered:
            end = _safe_end(text, limit)
        if end <= covered:
            start += 1
            if start < to_pos and _is_low_surrogate(text[start]):
                start += 1
            continue
        output.append(_slice(source, start, end, prefix))
        covered = end
        if end == to_pos:
            break
        nxt = end
        if overlap > 0:
            minimum = max(start + 1, end - overlap)
            nxt = _first_boundary(paragraphs, minimum, end)
            if nxt == end:
                nxt = _first_boundary(sentences, minimum, end)
            if nxt == end:
                nxt = minimum
            if nxt < len(text) and _is_low_surrogate(text[nxt]):
                nxt += 1
        start = nxt


def _match_heading(raw: str, isolated: bool) -> _Heading | None:
    stripped = raw.strip()
    md_match = _MARKDOWN_RE.match(raw)
    if md_match:
        return _Heading(len(md_match.group(1)), stripped)
    cn_match = _CHINESE_RE.match(stripped)
    if len(stripped) <= 120 and cn_match and not _BODY_PUNCTUATION_RE.search(stripped):
        return _Heading(2 if cn_match.group(1) == "节" else 1, stripped)
    if len(stripped) > 80 or _BODY_PUNCTUATION_RE.search(stripped):
        return None
    dec_match = _DECIMAL_RE.match(stripped)
    if dec_match:
        return _Heading(len(dec_match.group(1).split(".")), stripped)
    if not isolated:
        return None
    if _CHINESE_NUMBER_RE.match(stripped) or _NUMBER_RE.match(stripped):
        return _Heading(1, stripped)
    if _CHINESE_NESTED_RE.match(stripped):
        return _Heading(2, stripped)
    return None


def _heading_context(hierarchy: list[_Heading], count: int, budget: int) -> str:
    parts: list[str] = []
    used = 0
    for idx in range(count - 1, -1, -1):
        if used >= budget:
            break
        heading_text = hierarchy[idx].text
        remaining = budget - used - 1
        end = _safe_end(heading_text, min(len(heading_text), max(remaining, 0)))
        if end > 0:
            piece = heading_text[:end] + "\n"
            parts.insert(0, piece)
            used += len(piece)
    return "".join(parts)


def _emit_section(
    source: Segment,
    start: int,
    end: int,
    size: int,
    hierarchy: list[_Heading],
    starts_with_heading: bool,
    output: list[Segment],
) -> None:
    if start == end:
        return
    continuation = _heading_context(hierarchy, len(hierarchy), size // 2)
    first = _heading_context(hierarchy, len(hierarchy) - 1, size // 2) if starts_with_heading else continuation
    _recursive(source, start, end, size, 0, first, continuation, output)


def _split_headings(source: Segment, size: int, hierarchy: list[_Heading], output: list[Segment]) -> None:
    lines: list[_Line] = []
    for match in _LINE_RE.finditer(source.text):
        if match.start() < match.end():
            lines.append(_Line(match.start(), match.group().rstrip()))
    section_start = 0
    starts_with_heading = False
    for idx, line in enumerate(lines):
        isolated = (idx == 0 or not lines[idx - 1].text.strip()) and (
            idx == len(lines) - 1 or not lines[idx + 1].text.strip()
        )
        heading = _match_heading(line.text, isolated)
        if heading is None:
            continue
        _emit_section(source, section_start, line.start, size, hierarchy, starts_with_heading, output)
        hierarchy[:] = [prev for prev in hierarchy if prev.level < heading.level]
        hierarchy.append(heading)
        section_start = line.start
        starts_with_heading = True
    _emit_section(source, section_start, len(source.text), size, hierarchy, starts_with_heading, output)


def split_segments(segments: Sequence[Segment], settings: ChunkSettings) -> list[Segment]:
    """按策略切分解析片段；PARENT_CHILD 时仅返回可检索子块，完整父子结构请调用 plan_chunks。"""
    if settings.strategy == "PARENT_CHILD":
        return [part.segment for part in plan_chunks(segments, settings) if not part.is_parent]

    result: list[Segment] = []
    hierarchy: list[_Heading] = []
    step = settings.size - settings.overlap
    for segment in segments:
        if settings.strategy == "GENERAL":
            length = len(segment.text)
            start = 0
            while start < length:
                end = min(length, start + settings.size)
                result.append(_slice(segment, start, end, ""))
                if end == length:
                    break
                start += step
        elif settings.strategy == "HEADING":
            _split_headings(segment, settings.size, hierarchy, result)
        else:
            _recursive(segment, 0, len(segment.text), settings.size, settings.overlap, "", "", result)
    return result


def plan_chunks(segments: Sequence[Segment], settings: ChunkSettings) -> list[ChunkPart]:
    """生成完整切片计划；PARENT_CHILD 输出无重叠父块及其归属子块，便于仅向量化子块。"""
    if settings.strategy != "PARENT_CHILD":
        return [ChunkPart(seg, None, False) for seg in split_segments(segments, settings)]

    result: list[ChunkPart] = []
    parent_settings = ChunkSettings("RECURSIVE", settings.parent_size, 0, 0)
    child_settings = ChunkSettings("RECURSIVE", settings.size, settings.overlap, 0)
    for parent in split_segments(segments, parent_settings):
        parent_ordinal = len(result)
        result.append(ChunkPart(parent, None, True))
        for child in split_segments([parent], child_settings):
            result.append(ChunkPart(child, parent_ordinal, False))
    return result


def java_name_uuid_from_bytes(raw: bytes) -> str:
    """与 Java UUID.nameUUIDFromBytes 完全一致的 RFC 4122 Version 3 (MD5) UUID。"""
    digest = bytearray(md5(raw).digest())
    digest[6] = (digest[6] & 0x0F) | 0x30
    digest[8] = (digest[8] & 0x3F) | 0x80
    return str(UUID(bytes=bytes(digest)))


def build_persisted_chunks(
    *,
    resource_id: str,
    document_id: str,
    file_id: str,
    source_version: int,
    generation_id: str,
    segments: Sequence[Segment],
    settings: ChunkSettings,
    attachment: Mapping[str, Any] | None = None,
) -> list[dict[str, Any]]:
    """将分块计划转换为可持久化切片列表，含确定性 ID、chunkRole 与 parentChunkId。"""
    parts = plan_chunks(segments, settings)
    chunks: list[dict[str, Any]] = []
    is_project = (attachment or {}).get("kind") == "PROJECT"
    stage_name = str((attachment or {}).get("stageName") or "")
    node_name = str((attachment or {}).get("nodeName") or "")

    for part in parts:
        seg = part.segment
        body_text = seg.text
        location = seg.location
        if is_project:
            body_text = f"阶段：{stage_name}\n节点：{node_name}\n{body_text}"
            location = f"{stage_name}／{node_name}／{location}"
        ordinal = len(chunks)
        chunk_id = java_name_uuid_from_bytes(f"{document_id}:{generation_id}:{ordinal}".encode("utf-8"))
        role = "PARENT" if part.is_parent else (None if part.parent_ordinal is None else "CHILD")
        parent_id = None if part.parent_ordinal is None else chunks[part.parent_ordinal]["id"]
        chunks.append(
            {
                "id": chunk_id,
                "resourceId": resource_id,
                "documentId": document_id,
                "fileId": file_id,
                "sourceVersion": source_version,
                "generation": generation_id,
                "ordinal": ordinal,
                "page": seg.page,
                "location": location,
                "text": body_text,
                "chunkRole": role,
                "parentChunkId": parent_id,
            }
        )
    return chunks


def vectorizable_chunks(chunks: Sequence[Mapping[str, Any]]) -> list[Mapping[str, Any]]:
    """筛选需要写入向量的切片：跳过 PARENT 父块，仅保留 CHILD 与普通块。"""
    return [chunk for chunk in chunks if chunk.get("chunkRole") != "PARENT"]


def resolve_retrieval_chunk(
    chunk: Mapping[str, Any] | None,
    local_chunks: Mapping[str, Mapping[str, Any]],
) -> Mapping[str, Any] | None:
    """父子回取复核：仅接受本地有效代次中的普通块或具备合法父块的 CHILD 块，绝不回退返回子块正文。"""
    if not chunk:
        return None
    role = str(chunk.get("chunkRole") or "")
    if role == "PARENT":
        return None
    if role != "CHILD":
        return chunk
    parent_id = str(chunk.get("parentChunkId") or "")
    parent = local_chunks.get(parent_id)
    if parent is not None and str(parent.get("chunkRole") or "") == "PARENT":
        return parent
    return None


def lexical_score(query: str, text: str) -> float:
    """对齐 Java KnowledgeService.lexical 的关键词匹配评分。"""
    haystack = text.lower()
    needle = query.lower().strip()
    if not needle:
        return 0.0
    if needle in haystack:
        return 1.0
    terms = set(needle.split())
    if len(terms) == 1 and len(needle) > 1:
        terms = {needle[i : i + 2] for i in range(len(needle) - 1)}
    if not terms:
        return 0.0
    matches = sum(1 for term in terms if term in haystack)
    return matches / len(terms)


def candidate_fetch_limit(local_chunks: Mapping[str, Mapping[str, Any]], top_k: int) -> int:
    """父子索引有限扩量：存在子块时按 3*topK 取候选子块，普通索引按 topK。"""
    has_child = any(str(c.get("chunkRole") or "") == "CHILD" for c in local_chunks.values())
    return top_k * 3 if has_child else top_k


def _build_result_item(
    chunk: Mapping[str, Any],
    score: float,
    retrieval_mode: str,
    sources: Sequence[Mapping[str, Any]] = (),
) -> dict[str, Any]:
    item = dict(chunk)
    item["score"] = float(score)
    item["retrievalMode"] = retrieval_mode
    source: dict[str, Any] = {
        "documentId": str(chunk.get("documentId") or ""),
        "fileId": str(chunk.get("fileId") or ""),
        "version": int(chunk.get("sourceVersion") or 1),
        "location": str(chunk.get("location") or ""),
    }
    if sources:
        source["fileName"] = str(sources[0].get("fileName") or "")
        if chunk.get("page") is not None:
            source["page"] = chunk.get("page")
    item["source"] = source
    return item


def merge_and_rerank_hits(
    raw_hits: Sequence[Mapping[str, Any]],
    local_chunks: Mapping[str, Mapping[str, Any]],
    *,
    top_k: int,
    query: str = "",
    retrieval_mode: str = "VECTOR",
    sources: Sequence[Mapping[str, Any]] = (),
    reranker: Callable[[str, list[str], int], Sequence[Mapping[str, Any]]] | None = None,
) -> list[dict[str, Any]]:
    """对向量或关键词命中执行父块回取、重排前按父 ID 去重取最高分、可选重排与 topK 截断。

    - raw_hits: 每项包含 {"id": chunk_id, "score": float}
    - local_chunks: 当前文档有效代次的本地切片映射 {chunk_id: chunk_dict}
    - reranker: 可选回调 (query, texts, top_k) -> [{"index": int, "relevance_score": float}, ...]
    """
    resolved_items: list[dict[str, Any]] = []
    for hit in raw_hits:
        hit_id = str(hit.get("id") or "")
        score = float(hit.get("score") or 0.0)
        target = resolve_retrieval_chunk(local_chunks.get(hit_id), local_chunks)
        if target is not None:
            resolved_items.append(_build_result_item(target, score, retrieval_mode, sources))

    # 重排前按父块（或普通块）ID 去重，同一父块命中多个子块时保留最高子块分数
    unique: dict[str, dict[str, Any]] = {}
    for item in resolved_items:
        item_id = str(item["id"])
        prev = unique.get(item_id)
        if prev is None or item["score"] > prev["score"]:
            unique[item_id] = item

    items = sorted(unique.values(), key=lambda m: float(m["score"]), reverse=True)
    items = items[: max(top_k, top_k * 3)]

    if reranker is not None and items:
        ranked = reranker(query, [str(item.get("text") or "") for item in items], top_k)
        reordered: list[dict[str, Any]] = []
        seen: set[int] = set()
        for entry in ranked:
            raw_idx = entry.get("index")
            if isinstance(raw_idx, bool) or not isinstance(raw_idx, (int, float)):
                raise SessionError(502, "DOWNSTREAM_INVALID_RESPONSE", "重排接口返回无效切片下标")
            idx = int(raw_idx)
            if idx != raw_idx or idx < 0 or idx >= len(items) or idx in seen:
                raise SessionError(502, "DOWNSTREAM_INVALID_RESPONSE", "重排接口返回无效切片下标")
            seen.add(idx)
            copied = dict(items[idx])
            copied["rerankScore"] = entry.get("relevance_score")
            reordered.append(copied)
        items = reordered

    return items[:top_k]


def keyword_recall_with_parent_child(
    query: str,
    local_chunks: Mapping[str, Mapping[str, Any]],
    *,
    top_k: int,
    sources: Sequence[Mapping[str, Any]] = (),
    reranker: Callable[[str, list[str], int], Sequence[Mapping[str, Any]]] | None = None,
) -> list[dict[str, Any]]:
    """关键词回退：对子块/普通块评分后统一回取父块，不将父子两级混排返回。"""
    hits: list[dict[str, Any]] = []
    for chunk_id, chunk in local_chunks.items():
        if resolve_retrieval_chunk(chunk, local_chunks) is None:
            continue
        score = lexical_score(query, str(chunk.get("text") or ""))
        if score > 0:
            hits.append({"id": chunk_id, "score": score})
    return merge_and_rerank_hits(
        hits,
        local_chunks,
        top_k=top_k,
        query=query,
        retrieval_mode="KEYWORD",
        sources=sources,
        reranker=reranker,
    )


def compute_chunk_statistics(
    chunks: Sequence[Mapping[str, Any]],
    *,
    vector_count: int | None = None,
) -> dict[str, Any]:
    """计算文档切片及向量覆盖率统计；父块计入 chunkCount，不作为 vectorCoverage 分母。"""
    total_chunks = len(chunks)
    vectorizable = len(vectorizable_chunks(chunks))
    actual_vectors = vectorizable if vector_count is None else max(0, int(vector_count))
    coverage = 100.0 if vectorizable == 0 else min(100.0, actual_vectors * 100.0 / vectorizable)
    return {
        "chunkCount": total_chunks,
        "vectorizableCount": vectorizable,
        "vectorCount": actual_vectors,
        "vectorCoverage": coverage,
    }


def detect_chunk_drift(
    current_config: Mapping[str, Any],
    active_generation: Mapping[str, Any] | None,
) -> bool:
    """比较当前分块配置与活动索引代次快照是否存在漂移；章节模式忽略未使用的重叠保留值。"""
    if not active_generation:
        return False
    current = parse_chunk_settings(current_config)
    gen_strategy = str(active_generation.get("chunkStrategy") or active_generation.get("chunk_strategy") or "").strip() or "GENERAL"
    gen_size = active_generation.get("chunkSize")
    if gen_size is None:
        gen_size = active_generation.get("chunk_size", 1000)
    gen_overlap = active_generation.get("chunkOverlap")
    if gen_overlap is None:
        gen_overlap = active_generation.get("chunk_overlap", 150)
    effective_gen_overlap = 0 if gen_strategy == "HEADING" else int(gen_overlap)

    if current.strategy != gen_strategy:
        return True
    if current.size != int(gen_size):
        return True
    if current.overlap != effective_gen_overlap:
        return True
    if current.strategy == "PARENT_CHILD":
        gen_parent = active_generation.get("parentChunkSize")
        if gen_parent is None:
            gen_parent = active_generation.get("parent_chunk_size")
        if gen_parent is None or current.parent_size != int(gen_parent):
            return True
    return False
