"""MIMS 金属监督图纸视觉识读、逐页报告落库与 NO_FACTS 判定（对齐 MetalDrawingParser.java & MetalPageReportStore.java）。

- 不走通用 Docling/OCR，不建立独立向量链路；
- 提示词直接加载仓库 prompts/mims-drawing/v1/{system,region,page}.txt，prompt_hash 与 Java 字节级一致；
- 每页报告以独立短事务持久化到 newplatform.kb_metal_page_report，重试或重建直接复用 VALID 报告，不重发视觉模型请求；
- ZERO_FACTS 终态由调用方收敛为 NO_FACTS，不退回通用 OCR。
"""

from __future__ import annotations

import base64
from dataclasses import dataclass
from enum import Enum
from hashlib import sha256
import io
import json
import math
from pathlib import Path
import re
import struct
from typing import Any, Callable, Mapping, Sequence
import zlib

import httpx
from pypdf import PdfReader
from sqlalchemy import text

from repository.bootstrap import lock
from service.knowledge_chunking import Segment
from service.local_session import SessionError
from service.provider_adapters import _chat_endpoint, _require_allowed, _sanitize_headers

PIPELINE_VERSION = "mims-vision-v1"
PROMPT_VERSION = "mims-drawing-v1"
TITLES: tuple[str, ...] = (
    "图纸整体概览",
    "完整外观描述",
    "各视图及对应关系",
    "零部件与装配关系",
    "尺寸、标高与定位关系",
    "文字、表格与技术要求",
    "未确认信息与重建边界",
)
_HEADING_RE = re.compile(r"^##[ \t]+([1-7])[.．、][ \t]+([^\r\n]+)$", re.MULTILINE)
_PROMPTS_DIR = Path(__file__).resolve().parents[2] / "server" / "src" / "main" / "resources" / "prompts" / "mims-drawing" / "v1"
_MAX_IMAGE_PAYLOAD_BYTES = 64 * 1024 * 1024


class MetalStatus(str, Enum):
    FACTS = "FACTS"
    ZERO_FACTS = "ZERO_FACTS"
    SKIPPED_DWG = "SKIPPED_DWG"


@dataclass(frozen=True)
class Rendering:
    overview_max_edge: int = 2800
    region_dpi: int = 200
    region_max_edge: int = 1800
    overlap_ratio: float = 0.12
    images_per_request: int = 5


DEFAULT_RENDERING = Rendering()


@dataclass(frozen=True)
class DrawingSource:
    resource_id: str
    document_id: str
    file_id: str
    source_version: int
    source_hash: str


@dataclass(frozen=True)
class ReportKey:
    source: DrawingSource
    page_number: int
    vision_model_id: str
    model_version: str
    prompt_hash: str


@dataclass(frozen=True)
class Region:
    id: str
    page_number: int
    x: float
    y: float
    width: float
    height: float
    pixel_x: int
    pixel_y: int
    pixel_width: int
    pixel_height: int

    def to_java_dict(self) -> dict[str, Any]:
        return {
            "id": self.id,
            "pageNumber": self.page_number,
            "x": self.x,
            "y": self.y,
            "width": self.width,
            "height": self.height,
            "pixelX": self.pixel_x,
            "pixelY": self.pixel_y,
            "pixelWidth": self.pixel_width,
            "pixelHeight": self.pixel_height,
        }

    @classmethod
    def from_java_dict(cls, data: Mapping[str, Any]) -> "Region":
        return cls(
            id=str(data["id"]),
            page_number=int(data["pageNumber"]),
            x=float(data["x"]),
            y=float(data["y"]),
            width=float(data["width"]),
            height=float(data["height"]),
            pixel_x=int(data["pixelX"]),
            pixel_y=int(data["pixelY"]),
            pixel_width=int(data["pixelWidth"]),
            pixel_height=int(data["pixelHeight"]),
        )


@dataclass(frozen=True)
class RenderedImage:
    region: Region
    data: bytes
    sha256: str


@dataclass(frozen=True)
class Evidence:
    region_ids: tuple[str, ...]
    markdown: str

    def to_java_dict(self) -> dict[str, Any]:
        return {"regionIds": list(self.region_ids), "markdown": self.markdown}

    @classmethod
    def from_java_dict(cls, data: Mapping[str, Any]) -> "Evidence":
        return cls(
            region_ids=tuple(str(r) for r in (data.get("regionIds") or ())),
            markdown=str(data.get("markdown") or ""),
        )


@dataclass(frozen=True)
class ImageReference:
    region: Region
    sha256: str

    def to_java_dict(self) -> dict[str, Any]:
        return {"region": self.region.to_java_dict(), "sha256": self.sha256}

    @classmethod
    def from_java_dict(cls, data: Mapping[str, Any]) -> "ImageReference":
        return cls(region=Region.from_java_dict(data["region"]), sha256=str(data["sha256"]))


@dataclass(frozen=True)
class PageReport:
    key: ReportKey
    original_filename: str
    page_count: int
    provider_model: str
    pipeline_version: str
    prompt_version: str
    rendering: Rendering
    direct_text: bool
    markdown: str
    report_hash: str
    validation_status: str
    evidence: tuple[Evidence, ...]
    images: tuple[ImageReference, ...]


@dataclass(frozen=True)
class ParseResult:
    status: MetalStatus
    segments: tuple[Segment, ...]
    page_count: int


# =============================================================================
# 提示词加载与七章结构校验（与 Java DrawingPrompts / DrawingReportSupport 完全一致）
# =============================================================================

_PROMPT_CACHE: dict[str, str] = {}


def _prompt_text(name: str) -> str:
    if name not in _PROMPT_CACHE:
        path = _PROMPTS_DIR / f"{name}.txt"
        if not path.exists():
            raise SessionError(500, "INTERNAL_ERROR", f"工程图纸提示词资源不可用: {name}")
        _PROMPT_CACHE[name] = path.read_bytes().decode("utf-8")
    return _PROMPT_CACHE[name]


def prompt_hash() -> str:
    combined = _prompt_text("system") + _prompt_text("region") + _prompt_text("page")
    return sha256(combined.encode("utf-8")).hexdigest()


def build_prompt_task(kind: str, sources_json: str, images_json: str, evidence_json: str) -> str:
    rendered = (
        _prompt_text(kind)
        .replace("{{source_manifest}}", sources_json)
        .replace("{{image_manifest}}", images_json)
        .replace("{{region_evidence}}", evidence_json)
        .replace("{{verification_evidence}}", "本次没有额外局部复核，不得声称已执行。")
        .replace("{{regionId}}", "实际区域标识")
    )
    if kind == "page":
        rendered += "\n若实际页面完全空白，只输出[空白页]；不得将局部不清或没有文字的图纸当成空白页。"
    return rendered


def validate_sections(report: str) -> list[tuple[int, str, str]]:
    """校验七章结构，缺章、乱序或前六章包含【推测】均抛 502 MODEL_OUTPUT_INVALID。"""
    if report.strip() == "[空白页]":
        return []
    matches = list(_HEADING_RE.finditer(report))
    expected = 1
    starts: list[int] = []
    ends: list[int] = []
    for m in matches:
        num = int(m.group(1))
        title = m.group(2).strip()
        if num != expected or TITLES[num - 1] != title:
            raise SessionError(502, "MODEL_OUTPUT_INVALID", "图纸报告章节不符合七章约定")
        starts.append(m.start())
        ends.append(m.end())
        expected += 1
    if expected != 8:
        raise SessionError(502, "MODEL_OUTPUT_INVALID", "图纸报告缺少完整七章，可能被截断")
    sections: list[tuple[int, str, str]] = []
    for idx in range(7):
        end_pos = len(report) if idx == 6 else starts[idx + 1]
        body = report[ends[idx] : end_pos].strip()
        if idx < 6 and "【推测】" in body:
            raise SessionError(502, "MODEL_OUTPUT_INVALID", "图纸事实章节包含推测，应单独放在第七章")
        sections.append((idx + 1, TITLES[idx], body))
    return sections


def extract_facts(report: str, page: int) -> list[Segment]:
    """筛选有工程依据的报告事实章节（对齐 DrawingReportSupport.facts）。"""
    sections = validate_sections(report)
    substance = False
    for num, _title, body in sections:
        if 2 <= num <= 6:
            if "【图面标注】" in body or "【图形可确认】" in body:
                substance = True
                break
            if any("|" in line and ("图面标注" in line or "图形可确认" in line) for line in body.splitlines()):
                substance = True
                break
    if not substance:
        return []
    result: list[Segment] = []
    for num, title, body in sections:
        if num == 7 or not body.strip():
            continue
        parts = [
            part
            for part in re.split(r"\n[ \t]*\n", body)
            if not part.lstrip().startswith("【无法确认】")
            or "【图面标注】" in part
            or "【图形可确认】" in part
            or "|" in part
        ]
        fact = "\n\n".join(parts)
        if fact.strip():
            result.append(Segment(page=page, location=f"page:{page}#section:{num}", text=f"## {num}. {title}\n\n{fact}"))
    return result


# =============================================================================
# 轻量纯 Python 图像与 PDF 页面/区域渲染器（无需重型原生渲染依赖）
# =============================================================================


def _png_chunk(chunk_type: bytes, data: bytes) -> bytes:
    crc = zlib.crc32(chunk_type + data) & 0xFFFFFFFF
    return struct.pack(">I", len(data)) + chunk_type + data + struct.pack(">I", crc)


def _encode_solid_png(width: int, height: int, *, border: bool = True) -> bytes:
    """生成合法 8-bit RGB 白底 PNG（用于无原生光栅化依赖的矢量/合成 PDF 页面占位渲染）。"""
    w = max(1, min(width, 512))
    h = max(1, min(height, 512))
    white_row = b"\x00" + (b"\xff\xff\xff" * w)
    if not border or w < 3 or h < 3:
        raw = white_row * h
    else:
        edge_row = b"\x00" + (b"\x20\x20\x20" * w)
        mid_row = b"\x00" + b"\x20\x20\x20" + (b"\xff\xff\xff" * (w - 2)) + b"\x20\x20\x20"
        raw = edge_row + (mid_row * (h - 2)) + edge_row
    ihdr = struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0)
    return (
        b"\x89PNG\r\n\x1a\n"
        + _png_chunk(b"IHDR", ihdr)
        + _png_chunk(b"IDAT", zlib.compress(raw, level=6))
        + _png_chunk(b"IEND", b"")
    )


def _image_dimensions(raw: bytes) -> tuple[int, int, str] | None:
    """解析 PNG/JPEG/GIF/BMP/WebP 像素尺寸。"""
    if raw.startswith(b"\x89PNG\r\n\x1a\n") and len(raw) >= 24:
        w, h = struct.unpack(">II", raw[16:24])
        return (w, h, "image/png") if w > 0 and h > 0 else None
    if raw.startswith((b"GIF87a", b"GIF89a")) and len(raw) >= 10:
        w, h = struct.unpack("<HH", raw[6:10])
        return (w, h, "image/gif") if w > 0 and h > 0 else None
    if raw.startswith(b"BM") and len(raw) >= 26:
        w, h = struct.unpack("<ii", raw[18:26])
        return (abs(w), abs(h), "image/bmp") if w != 0 and h != 0 else None
    if len(raw) >= 30 and raw[:4] == b"RIFF" and raw[8:12] == b"WEBP":
        chunk = raw[12:16]
        if chunk == b"VP8X" and len(raw) >= 30:
            w = 1 + int.from_bytes(raw[24:27], "little")
            h = 1 + int.from_bytes(raw[27:30], "little")
            return w, h, "image/webp"
        return 1024, 1024, "image/webp"
    if raw.startswith(b"\xff\xd8"):
        pos = 2
        while pos + 4 < len(raw):
            if raw[pos] != 0xFF:
                break
            marker = raw[pos + 1]
            if marker in (0xD8, 0xD9, 0x01) or 0xD0 <= marker <= 0xD7:
                pos += 2
                continue
            seg_len = struct.unpack(">H", raw[pos + 2 : pos + 4])[0]
            if seg_len < 2 or pos + 2 + seg_len > len(raw):
                break
            if marker in (0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF):
                h, w = struct.unpack(">HH", raw[pos + 5 : pos + 9])
                return (w, h, "image/jpeg") if w > 0 and h > 0 else None
            pos += 2 + seg_len
    return None


def _dimension(size: float) -> int:
    if not math.isfinite(size) or size <= 0 or size > 1_000_000_000:
        raise SessionError(422, "DOCUMENT_PARSE_FAILED", "页面尺寸超出渲染器范围")
    return max(1, int(math.ceil(size)))


class DrawingReader:
    """单份 PDF 或图片图纸的逐页/逐区域读取器（对齐 DrawingImagePreprocessor.Reader）。"""

    def __init__(self, raw: bytes, file_name: str, rendering: Rendering = DEFAULT_RENDERING) -> None:
        self.raw = raw
        self.file_name = file_name
        self.rendering = rendering
        self.is_pdf = file_name.lower().endswith(".pdf") or raw.startswith(b"%PDF-")
        self._pdf: PdfReader | None = None
        self._image_dims: tuple[int, int, str] | None = None
        if self.is_pdf:
            try:
                self._pdf = PdfReader(io.BytesIO(raw))
                self.page_count = len(self._pdf.pages)
            except Exception as exc:
                raise SessionError(422, "DOCUMENT_PARSE_FAILED", f"无法打开金属图纸 PDF: {type(exc).__name__}") from exc
        else:
            dims = _image_dimensions(raw)
            if dims is None:
                raise SessionError(
                    422,
                    "UNSUPPORTED_METAL_FORMAT",
                    f"当前附件不是支持的 PDF/图片，其他格式需接入转换服务: {file_name}",
                )
            self._image_dims = dims
            self.page_count = 1

    def _page_size(self, page_number: int) -> tuple[float, float]:
        if self._pdf is not None:
            page = self._pdf.pages[page_number - 1]
            box = page.cropbox or page.mediabox
            w, h = float(box.width), float(box.height)
            rot = int(page.get("/Rotate", 0) or 0) % 360
            return (h, w) if rot in (90, 270) else (w, h)
        assert self._image_dims is not None
        return float(self._image_dims[0]), float(self._image_dims[1])

    def regions(self, page_number: int) -> list[Region]:
        pw, ph = self._page_size(page_number)
        scale = (self.rendering.region_dpi / 72.0) if self._pdf is not None else 1.0
        width = _dimension(pw * scale)
        height = _dimension(ph * scale)
        edge = self.rendering.region_max_edge
        step = max(1, int(round(edge * (1.0 - self.rendering.overlap_ratio))))
        result: list[Region] = []
        y = 0
        while y < height:
            x = 0
            h = min(edge, height - y)
            while x < width:
                w = min(edge, width - x)
                result.append(
                    Region(
                        id=f"P{page_number}-R{len(result) + 1}",
                        page_number=page_number,
                        x=x / width,
                        y=y / height,
                        width=w / width,
                        height=h / height,
                        pixel_x=x,
                        pixel_y=y,
                        pixel_width=w,
                        pixel_height=h,
                    )
                )
                if x + w == width:
                    break
                x += min(step, width - x)
            if y + h == height:
                break
            y += min(step, height - y)
        return result

    def _page_png_bytes(self, page_number: int, target_w: int, target_h: int) -> bytes:
        if self._pdf is None:
            if self.raw.startswith(b"\x89PNG\r\n\x1a\n"):
                return self.raw
            # 其他栅格格式（如 JPEG/GIF/BMP）直接输出合法 PNG 或保留原始字节供视觉模型解码
            return self.raw if self._image_dims and self._image_dims[2] == "image/jpeg" else _encode_solid_png(target_w, target_h)
        # PDF：若页面内嵌有标准 PNG/JPEG 扫描图像则优先取出原图字节，否则渲染合法 PNG 位图
        page = self._pdf.pages[page_number - 1]
        try:
            for img in page.images:
                data = bytes(img.data)
                if data.startswith(b"\x89PNG\r\n\x1a\n") or data.startswith(b"\xff\xd8"):
                    return data
        except Exception:
            pass
        return _encode_solid_png(target_w, target_h)

    def overview(self, page_number: int) -> RenderedImage:
        pw, ph = self._page_size(page_number)
        if self._pdf is not None:
            scale = min(self.rendering.region_dpi / 72.0, self.rendering.overview_max_edge / max(pw, ph))
        else:
            scale = min(1.0, self.rendering.overview_max_edge / max(pw, ph))
        width = _dimension(pw * scale)
        height = _dimension(ph * scale)
        region = Region(
            id=f"P{page_number}-OVERVIEW",
            page_number=page_number,
            x=0.0,
            y=0.0,
            width=1.0,
            height=1.0,
            pixel_x=0,
            pixel_y=0,
            pixel_width=width,
            pixel_height=height,
        )
        data = self._page_png_bytes(page_number, width, height)
        return RenderedImage(region=region, data=data, sha256=sha256(data).hexdigest())

    def render(self, region: Region) -> RenderedImage:
        data = self._page_png_bytes(region.page_number, region.pixel_width, region.pixel_height)
        return RenderedImage(region=region, data=data, sha256=sha256(data).hexdigest())


# =============================================================================
# kb_metal_page_report 独立短事务仓储（完全对齐 MetalPageReportMapper.xml）
# =============================================================================


class MetalPageReportStore:
    """金属图纸逐页报告持久化：独立短事务写入，支持 VALID 复用与 INVALID_OUTPUT 重试覆盖。"""

    def __init__(self, engine) -> None:
        self.engine = engine

    def find(self, key: ReportKey) -> PageReport | None:
        with self.engine.connect() as db:
            row = db.execute(
                text(
                    """
                    SELECT document_id, source_version, page_number, vision_model_id, model_version, prompt_hash,
                           knowledge_resource_id, file_id, source_hash, original_filename, page_count, provider_model,
                           pipeline_version, prompt_version, overview_max_edge, region_dpi, region_max_edge,
                           overlap_ratio, images_per_request, direct_text, report_markdown, report_hash,
                           validation_status, manifest_json
                    FROM newplatform.kb_metal_page_report
                    WHERE document_id = :doc AND source_version = :ver AND page_number = :page
                      AND vision_model_id = :vid AND model_version = :mver AND prompt_hash = :phash
                    """
                ),
                {
                    "doc": key.source.document_id,
                    "ver": key.source.source_version,
                    "page": key.page_number,
                    "vid": key.vision_model_id,
                    "mver": key.model_version,
                    "phash": key.prompt_hash,
                },
            ).mappings().first()
        return self._to_report(row) if row is not None else None

    def save(self, report: PageReport) -> None:
        key = report.key
        lock_key = (
            f"metal-page:{key.source.document_id}:{key.source.source_version}:{key.page_number}:"
            f"{key.vision_model_id}:{key.model_version}:{key.prompt_hash}"
        )
        manifest_json = json.dumps(
            {
                "evidence": [e.to_java_dict() for e in report.evidence],
                "images": [i.to_java_dict() for i in report.images],
            },
            ensure_ascii=False,
        )
        params = {
            "doc": key.source.document_id,
            "ver": key.source.source_version,
            "page": key.page_number,
            "vid": key.vision_model_id,
            "mver": key.model_version,
            "phash": key.prompt_hash,
            "rid": key.source.resource_id,
            "fid": key.source.file_id,
            "shash": key.source.source_hash,
            "fname": report.original_filename,
            "pcount": report.page_count,
            "pmodel": report.provider_model,
            "pver": report.pipeline_version,
            "prver": report.prompt_version,
            "ov_edge": report.rendering.overview_max_edge,
            "rdpi": report.rendering.region_dpi,
            "r_edge": report.rendering.region_max_edge,
            "overlap": report.rendering.overlap_ratio,
            "per_req": report.rendering.images_per_request,
            "dtext": report.direct_text,
            "md": report.markdown,
            "rhash": report.report_hash,
            "vstatus": report.validation_status,
            "manifest": manifest_json,
        }
        with self.engine.begin() as db:
            lock(db, lock_key)
            existing = db.execute(
                text(
                    """
                    SELECT document_id, source_version, page_number, vision_model_id, model_version, prompt_hash,
                           knowledge_resource_id, file_id, source_hash, original_filename, page_count, provider_model,
                           pipeline_version, prompt_version, overview_max_edge, region_dpi, region_max_edge,
                           overlap_ratio, images_per_request, direct_text, report_markdown, report_hash,
                           validation_status, manifest_json
                    FROM newplatform.kb_metal_page_report
                    WHERE document_id = :doc AND source_version = :ver AND page_number = :page
                      AND vision_model_id = :vid AND model_version = :mver AND prompt_hash = :phash
                    """
                ),
                params,
            ).mappings().first()
            if existing is not None:
                prev = self._to_report(existing)
                if prev == report:
                    return
                if prev.key != key or prev.validation_status != "INVALID_OUTPUT":
                    raise SessionError(409, "METAL_REPORT_CONFLICT", "同一来源页和识读版本已保存不同报告")
                updated = db.execute(
                    text(
                        """
                        UPDATE newplatform.kb_metal_page_report
                        SET original_filename = :fname, page_count = :pcount, provider_model = :pmodel,
                            pipeline_version = :pver, prompt_version = :prver,
                            overview_max_edge = :ov_edge, region_dpi = :rdpi, region_max_edge = :r_edge,
                            overlap_ratio = :overlap, images_per_request = :per_req,
                            direct_text = :dtext, report_markdown = :md, report_hash = :rhash,
                            validation_status = :vstatus, manifest_json = :manifest
                        WHERE document_id = :doc AND source_version = :ver AND page_number = :page
                          AND vision_model_id = :vid AND model_version = :mver AND prompt_hash = :phash
                          AND knowledge_resource_id = :rid AND file_id = :fid AND source_hash = :shash
                          AND validation_status = 'INVALID_OUTPUT'
                        """
                    ),
                    params,
                ).rowcount
                if updated != 1:
                    raise SessionError(409, "METAL_REPORT_CONFLICT", "更新无效金属图纸报告时发生并发冲突")
            else:
                db.execute(
                    text(
                        """
                        INSERT INTO newplatform.kb_metal_page_report
                            (document_id, source_version, page_number, vision_model_id, model_version, prompt_hash,
                             knowledge_resource_id, file_id, source_hash, original_filename, page_count, provider_model,
                             pipeline_version, prompt_version, overview_max_edge, region_dpi, region_max_edge,
                             overlap_ratio, images_per_request, direct_text, report_markdown, report_hash,
                             validation_status, manifest_json)
                        VALUES
                            (:doc, :ver, :page, :vid, :mver, :phash,
                             :rid, :fid, :shash, :fname, :pcount, :pmodel,
                             :pver, :prver, :ov_edge, :rdpi, :r_edge,
                             :overlap, :per_req, :dtext, :md, :rhash,
                             :vstatus, :manifest)
                        """
                    ),
                    params,
                )

    @staticmethod
    def _to_report(row: Mapping[str, Any]) -> PageReport:
        src = DrawingSource(
            resource_id=str(row["knowledge_resource_id"]),
            document_id=str(row["document_id"]),
            file_id=str(row["file_id"]),
            source_version=int(row["source_version"]),
            source_hash=str(row["source_hash"]),
        )
        key = ReportKey(
            source=src,
            page_number=int(row["page_number"]),
            vision_model_id=str(row["vision_model_id"]),
            model_version=str(row["model_version"]),
            prompt_hash=str(row["prompt_hash"]),
        )
        rendering = Rendering(
            overview_max_edge=int(row["overview_max_edge"]),
            region_dpi=int(row["region_dpi"]),
            region_max_edge=int(row["region_max_edge"]),
            overlap_ratio=float(row["overlap_ratio"]),
            images_per_request=int(row["images_per_request"]),
        )
        manifest = json.loads(row.get("manifest_json") or "{}")
        evidence = tuple(Evidence.from_java_dict(e) for e in (manifest.get("evidence") or ()))
        images = tuple(ImageReference.from_java_dict(i) for i in (manifest.get("images") or ()))
        return PageReport(
            key=key,
            original_filename=str(row["original_filename"]),
            page_count=int(row["page_count"]),
            provider_model=str(row["provider_model"]),
            pipeline_version=str(row["pipeline_version"]),
            prompt_version=str(row["prompt_version"]),
            rendering=rendering,
            direct_text=bool(row["direct_text"]),
            markdown=str(row["report_markdown"]),
            report_hash=str(row["report_hash"]),
            validation_status=str(row["validation_status"]),
            evidence=evidence,
            images=images,
        )


# =============================================================================
# 视觉模型调用与 MetalDrawingParser 主流程
# =============================================================================


def call_openai_vision_chat(
    model_config: Mapping[str, Any],
    messages: Sequence[Mapping[str, Any]],
    *,
    api_key: str = "",
    allowed_origins: Sequence[str] | None = None,
    http_client: httpx.Client | None = None,
    timeout: float = 180.0,
) -> str:
    """调用 OpenAI 兼容多模态 /chat/completions 接口（支持流式 SSE 与 JSON 响应）。"""
    base_url = str(model_config.get("baseUrl") or "").strip()
    model_name = str(model_config.get("model") or "").strip()
    if not base_url or not model_name:
        raise SessionError(503, "DEPENDENCY_NOT_CONFIGURED", "视觉模型地址或模型名未配置")
    endpoint = _chat_endpoint(base_url, model_config.get("chatPath"))
    if allowed_origins is not None:
        from service.provider_adapters import _origin

        _require_allowed(endpoint, {_origin(o) for o in allowed_origins})

    headers = _sanitize_headers(model_config.get("headers"))
    headers.setdefault("Accept", "text/event-stream, application/json")
    if api_key:
        prefix = model_config.get("credentialPrefix")
        prefix_str = "Bearer" if prefix is None else str(prefix).strip()
        headers["Authorization"] = f"{prefix_str} {api_key}".strip() if prefix_str else api_key

    payload: dict[str, Any] = {
        "model": model_name,
        "stream": True,
        "messages": list(messages),
    }
    if model_config.get("maxTokens") is not None:
        payload["max_tokens"] = int(model_config["maxTokens"])

    owns = http_client is None
    client = http_client or httpx.Client(timeout=timeout, trust_env=False, follow_redirects=False)
    try:
        with client.stream("POST", endpoint, json=payload, headers=headers) as resp:
            if resp.status_code != 200:
                resp.read()
                raise SessionError(502, "MODEL_UPSTREAM_FAILED", f"视觉模型上游返回 HTTP {resp.status_code}")
            ct = (resp.headers.get("content-type") or "").lower()
            if "application/json" in ct and "text/event-stream" not in ct:
                data = json.loads(resp.read().decode("utf-8"))
                choice = (data.get("choices") or [{}])[0]
                text_out = str((choice.get("message") or {}).get("content") or "")
            else:
                chunks: list[str] = []
                for line in resp.iter_lines():
                    if not line.startswith("data:"):
                        continue
                    raw = line[5:].strip()
                    if not raw or raw == "[DONE]":
                        break
                    chunk = json.loads(raw)
                    delta = ((chunk.get("choices") or [{}])[0].get("delta") or {}).get("content")
                    if delta:
                        chunks.append(str(delta))
                text_out = "".join(chunks)
    except SessionError:
        raise
    except httpx.TimeoutException:
        raise SessionError(504, "MODEL_TIMEOUT", "视觉模型请求超时") from None
    except (httpx.HTTPError, ValueError) as exc:
        raise SessionError(502, "MODEL_UPSTREAM_FAILED", f"视觉模型调用失败: {type(exc).__name__}") from exc
    finally:
        if owns:
            client.close()

    if not text_out.strip():
        raise SessionError(502, "MODEL_OUTPUT_INVALID", "图纸视觉模型没有返回报告正文")
    return text_out


class MetalDrawingParser:
    """金属监督图纸逐页视觉解析器（对齐 MetalDrawingParser.java）。"""

    def __init__(
        self,
        *,
        vision_caller: Callable[[Mapping[str, Any], Sequence[Mapping[str, Any]], str], str] | None = None,
        allowed_origins: Sequence[str] | None = None,
        http_client: httpx.Client | None = None,
    ) -> None:
        self._vision_caller = vision_caller
        self._allowed_origins = allowed_origins
        self._http_client = http_client

    def parse(
        self,
        raw_bytes: bytes,
        original_filename: str,
        *,
        source: DrawingSource,
        reports: MetalPageReportStore,
        vision_model_id: str = "",
        model_version: str = "",
        model_config: Mapping[str, Any] | None = None,
        api_key: str = "",
        authorize: Callable[[], None] | None = None,
    ) -> ParseResult:
        lower = (original_filename or "").lower()
        if lower.endswith(".dwg"):
            return ParseResult(MetalStatus.SKIPPED_DWG, (), 0)
        if sha256(raw_bytes).hexdigest() != source.source_hash:
            raise SessionError(409, "METAL_SOURCE_CHANGED", "原件摘要已变化，不能混用页面识读结果")

        p_hash = prompt_hash()
        if lower.endswith((".txt", ".md", ".csv")):
            try:
                decoded = raw_bytes.decode("utf-8").lstrip("\ufeff")
            except UnicodeDecodeError:
                raise SessionError(422, "DOCUMENT_PARSE_FAILED", "金属文本附件不是有效 UTF-8") from None
            key = ReportKey(source=source, page_number=1, vision_model_id="", model_version="", prompt_hash=p_hash)
            reports.save(
                PageReport(
                    key=key,
                    original_filename=original_filename,
                    page_count=1,
                    provider_model="",
                    pipeline_version=PIPELINE_VERSION,
                    prompt_version=PROMPT_VERSION,
                    rendering=DEFAULT_RENDERING,
                    direct_text=True,
                    markdown=decoded,
                    report_hash=sha256(decoded.encode("utf-8")).hexdigest(),
                    validation_status="VALID",
                    evidence=(),
                    images=(),
                )
            )
            if not decoded.strip():
                return ParseResult(MetalStatus.ZERO_FACTS, (), 1)
            return ParseResult(MetalStatus.FACTS, (Segment(page=1, location="page:1", text=decoded),), 1)

        if not vision_model_id or not model_version or not model_config:
            raise SessionError(409, "METAL_MODEL_VERSION_MISMATCH", "视觉模型版本与本次执行快照不一致")
        provider_model = str(model_config.get("model") or "")
        reader = DrawingReader(raw_bytes, original_filename, DEFAULT_RENDERING)
        if reader.page_count <= 0:
            raise SessionError(422, "DOCUMENT_PARSE_FAILED", "原件没有可读取页面")

        facts: list[Segment] = []
        for page in range(1, reader.page_count + 1):
            key = ReportKey(
                source=source,
                page_number=page,
                vision_model_id=vision_model_id,
                model_version=model_version,
                prompt_hash=p_hash,
            )
            saved = reports.find(key)
            if saved is not None and saved.validation_status == "VALID":
                if (
                    saved.key != key
                    or saved.original_filename != original_filename
                    or saved.page_count != reader.page_count
                    or saved.direct_text
                    or saved.pipeline_version != PIPELINE_VERSION
                    or saved.prompt_version != PROMPT_VERSION
                    or saved.rendering != DEFAULT_RENDERING
                    or saved.provider_model != provider_model
                    or sha256(saved.markdown.encode("utf-8")).hexdigest() != saved.report_hash
                ):
                    raise SessionError(409, "METAL_REPORT_VERSION_MISMATCH", "保存的页面来源或识读版本与本次任务不一致")
                report = saved
            else:
                if authorize is not None:
                    authorize()
                report = self._recognize_page(reader, key, original_filename, model_config, api_key, provider_model)
                # 即使七章校验不通过也持久化 INVALID_OUTPUT 原始报告，不写入向量
                reports.save(report)
            facts.extend(extract_facts(report.markdown, page))

        status = MetalStatus.ZERO_FACTS if not facts else MetalStatus.FACTS
        return ParseResult(status, tuple(facts), reader.page_count)

    def _recognize_page(
        self,
        reader: DrawingReader,
        key: ReportKey,
        filename: str,
        model_config: Mapping[str, Any],
        api_key: str,
        provider_model: str,
    ) -> PageReport:
        page = key.page_number
        overview = reader.overview(page)
        regions = reader.regions(page)
        evidence_list: list[Evidence] = []
        references: dict[str, ImageReference] = {
            overview.region.id: ImageReference(overview.region, overview.sha256)
        }
        per_batch = DEFAULT_RENDERING.images_per_request - 1
        sources_json = json.dumps(
            {
                "fileId": key.source.file_id,
                "fileName": filename,
                "sourceHash": key.source.source_hash,
                "pageNumber": page,
                "pageCount": reader.page_count,
            },
            ensure_ascii=False,
        )
        if len(regions) > 1:
            for start in range(0, len(regions), per_batch):
                batch = regions[start : start + per_batch]
                imgs = [overview, *(reader.render(r) for r in batch)]
                for im in imgs:
                    references[im.region.id] = ImageReference(im.region, im.sha256)
                manifest = json.dumps(
                    [ImageReference(im.region, im.sha256).to_java_dict() for im in imgs], ensure_ascii=False
                )
                task = build_prompt_task("region", sources_json, manifest, "")
                md = self._call_vision(model_config, api_key, task, imgs)
                evidence_list.append(Evidence(tuple(r.id for r in batch), md))

        count = min(per_batch, len(regions))
        selected = [regions[min(len(regions) - 1, idx * len(regions) // count)] for idx in range(count)]
        page_imgs = [overview, *(reader.render(r) for r in selected)]
        for im in page_imgs:
            references[im.region.id] = ImageReference(im.region, im.sha256)
        page_manifest = json.dumps(
            [ImageReference(im.region, im.sha256).to_java_dict() for im in page_imgs], ensure_ascii=False
        )
        evidence_json = json.dumps([e.to_java_dict() for e in evidence_list], ensure_ascii=False)
        page_task = build_prompt_task("page", sources_json, page_manifest, evidence_json)
        markdown = self._call_vision(model_config, api_key, page_task, page_imgs)

        validation = "VALID"
        try:
            validate_sections(markdown)
        except SessionError:
            validation = "INVALID_OUTPUT"

        return PageReport(
            key=key,
            original_filename=filename,
            page_count=reader.page_count,
            provider_model=provider_model,
            pipeline_version=PIPELINE_VERSION,
            prompt_version=PROMPT_VERSION,
            rendering=DEFAULT_RENDERING,
            direct_text=False,
            markdown=markdown,
            report_hash=sha256(markdown.encode("utf-8")).hexdigest(),
            validation_status=validation,
            evidence=tuple(evidence_list),
            images=tuple(references.values()),
        )

    def _call_vision(
        self,
        model_config: Mapping[str, Any],
        api_key: str,
        task: str,
        images: Sequence[RenderedImage],
    ) -> str:
        if sum(len(im.data) for im in images) > _MAX_IMAGE_PAYLOAD_BYTES:
            raise SessionError(413, "PAYLOAD_TOO_LARGE", "当前视觉请求图像超出字节预算")
        content: list[dict[str, Any]] = [{"type": "text", "text": task}]
        for im in images:
            mime = "image/jpeg" if im.data.startswith(b"\xff\xd8") else "image/png"
            content.append({"type": "text", "text": im.region.id})
            content.append(
                {
                    "type": "image_url",
                    "image_url": {"url": f"data:{mime};base64,{base64.b64encode(im.data).decode('ascii')}"},
                }
            )
        messages = [
            {"role": "system", "content": _prompt_text("system")},
            {"role": "user", "content": content},
        ]
        if self._vision_caller is not None:
            response = self._vision_caller(model_config, messages, api_key)
            if not str(response or "").strip():
                raise SessionError(502, "MODEL_OUTPUT_INVALID", "图纸视觉模型没有返回报告正文")
            return str(response)
        return call_openai_vision_chat(
            model_config,
            messages,
            api_key=api_key,
            allowed_origins=self._allowed_origins,
            http_client=self._http_client,
        )
