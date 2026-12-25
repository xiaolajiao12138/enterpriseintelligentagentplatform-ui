"""任务 B 综合验收测试：S3/MinIO 原件存储、显式 rebuild、项目 reconcile、MIMS 金属图纸视觉索引与 Java 21 回滚读取。

全部采用独立临时 PostgreSQL、本地回环模拟 S3/MinIO/GIMS/MIMS/Qdrant/Embedding/Vision 服务端与标准启动：
1. 纯单测：AWS SigV4 签名/条件写/409重试/完整性校验、DrawingReportSupport 七章与 NO_FACTS 规则；
2. 端到端集成：
   - S3/MinIO 原件上传/下载/Range/HTML水印/权限撤权 403/三源采集直写 S3（校验 SigV4 与 If-None-Match）；
   - 项目 reconcile 对账差异上报与孤立来源自动撤回停用；
   - 失败恢复（定时不隐式重试、手动自动恢复）、indexes.incomplete 向量缺口自动对账补建；
   - 模型换版保护 409 ATTACHMENT_EMBEDDING_REBUILD_REQUIRED 与显式全量 rebuild（含 rebuildExisting）；
   - MIMS MetalDrawingParser 逐页视觉识读（PDF + PNG）、INVALID_OUTPUT 落库与重试覆盖、VALID 报告复用、NO_FACTS 终态与旧向量清理；
   - 真实 Java 21 基线 JAR 回滚直连同一 PG 与回环 S3，读取并检索 Python 写入的 S3 原件、索引数据与 NO_FACTS 状态。
"""

from __future__ import annotations

import base64
from contextlib import contextmanager
from hashlib import sha256
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import io
import json
import os
from pathlib import Path
import secrets
import struct
import subprocess
import sys
from tempfile import TemporaryDirectory
import threading
from time import monotonic, sleep
import unittest
from unittest.mock import patch
from urllib.parse import parse_qs, unquote, urlsplit
import zlib

from fastapi.testclient import TestClient
import httpx
from pypdf import PdfWriter
from sqlalchemy import create_engine, text
from sqlalchemy.engine import URL

ROOT = Path(__file__).resolve().parents[2]
if str(ROOT / "scripts/verification") not in sys.path:
    sys.path.insert(0, str(ROOT / "scripts/verification"))

import main  # noqa: E402
from service.attachment_migration import ScheduleTicketStore  # noqa: E402
from service.file_storage import FileStorageService, FileStorageSettings, StorageReference  # noqa: E402
from service.http_requests import CredentialCipher  # noqa: E402
from service.local_session import SessionError  # noqa: E402
from service.metal_drawing import extract_facts, prompt_hash, validate_sections  # noqa: E402

PG_BIN = Path(os.getenv("NEWPLATFORM_TEST_PG_BIN", "D:/PostgreSQL/bin"))
JAVA_BIN = Path(os.getenv("NEWPLATFORM_TEST_JAVA", "C:/DevTools/jdk-21.0.13.1+2/bin/java.exe"))
JAVA_JAR = ROOT / "server/target/newplatform-server-1.0.0.jar"


def _make_png(width: int = 16, height: int = 16, rgb: tuple[int, int, int] = (240, 248, 255)) -> bytes:
    def _chunk(tag: bytes, data: bytes) -> bytes:
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(tag + data) & 0xFFFFFFFF)

    row = b"\x00" + bytes(rgb) * width
    ihdr = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    return b"\x89PNG\r\n\x1a\n" + _chunk(b"IHDR", ihdr) + _chunk(b"IDAT", zlib.compress(row * height)) + _chunk(b"IEND", b"")


def _make_pdf(pages: int = 2) -> bytes:
    writer = PdfWriter()
    for _ in range(pages):
        writer.add_blank_page(width=400, height=300)
    buf = io.BytesIO()
    writer.write(buf)
    return buf.getvalue()


def _valid_seven_chapter_report(fact_tag: str, page_hint: str = "P1-R1") -> str:
    return "\n\n".join(
        [
            f"## 1. 图纸整体概览\n\n【图面标注】本页为金属监督管道焊缝布置图，图号 {fact_tag}（来源：{page_hint}）。",
            f"## 2. 完整外观描述\n\n【图形可确认】主蒸汽管道呈水平长条状布置，中部设法兰连接与支吊架结构，两侧向端面延伸（来源：{page_hint}）。",
            f"## 3. 各视图及对应关系\n\n【图形可确认】左侧主体视图与右侧剖面视图通过中心线对应（来源：{page_hint}）。",
            "## 4. 零部件与装配关系\n\n"
            "序号 | 名称 | 代号或规格 | 数量 | 材料 | 图中位置 | 可见形状 | 相连构件 | 连接依据 | 确定性 | 来源\n"
            "---|---|---|---|---|---|---|---|---|---|---\n"
            f"1 | 主蒸汽管 | DN400 | 1 | P91 | 中部 | 管状 | 法兰 | 焊接 | 图面标注 | {page_hint}",
            "## 5. 尺寸、标高与定位关系\n\n"
            "原始标注 | 所在视图与位置 | 图面方向 | 起止对象或基准 | 表达含义 | 单位 | 确定性 | 来源\n"
            "---|---|---|---|---|---|---|---\n"
            f"Φ406×32 | 左侧主体视图 | 径向 | 管外径与壁厚 | 管道规格 {fact_tag} | mm | 图面标注 | {page_hint}",
            f"## 6. 文字、表格与技术要求\n\n【图面标注】焊缝须执行 100% UT+RT 无损检测，合格级别 I 级（{fact_tag}）。\n\n【无法确认】右下角签字栏字迹模糊。",
            "## 7. 未确认信息与重建边界\n\n【推测】左侧端面可能与外部联箱对接，该推测仅保留在第七章。",
        ]
    )


class MockS3AndUpstreamState:
    def __init__(self, *, gims_ak: str, s3_access: str, s3_secret: str) -> None:
        self.gims_ak = gims_ak
        self.s3_access = s3_access
        self.s3_secret = s3_secret
        self.s3_objects: dict[tuple[str, str], tuple[bytes, str, dict[str, str]]] = {}
        self.s3_put_log: list[dict[str, str]] = []
        self.s3_conflict_once: set[tuple[str, str]] = set()
        self.s3_corrupt_next_get = False

        self.gims_permissions: dict[str, list[str]] = {
            "star": ["PRJ-B01"],
            "v_liyu": ["PRJ-B01"],
            "uh_viewer": ["PRJ-B01"],
        }
        self.gims_projects: dict[str, str] = {"PRJ-B01": "深能B任务示范项目"}
        self.project_attachments: dict[tuple[str, int | None], list[dict]] = {
            ("PRJ-B01", 1): [
                {
                    "code": "PRJ-B01",
                    "name": "立项批复",
                    "updateAt": "2026-12-20 09:00:00",
                    "file": ["/gims/upload/prj/keep_item.txt?fileName=保留项目件.txt"],
                },
                {
                    "code": "PRJ-B01",
                    "name": "待撤回节点",
                    "updateAt": "2026-12-20 09:30:00",
                    "file": ["/gims/upload/prj/vanish_item.txt?fileName=消失项目件.txt"],
                },
            ],
        }
        self.project_full_list_extra: list[dict] = []

        self.global_attachments: dict[str, list[dict]] = {
            "POLICY_DOCUMENT": [
                {
                    "id": "gb-1",
                    "fileName": "全局安全规程.txt",
                    "fileUrl": "/gims/upload/global/safety_v1.txt",
                    "updatedAt": "2026-12-20 10:00:00",
                    "version": "1",
                    "isDeleted": 0,
                }
            ],
            "ANALYSIS_MATERIAL": [],
            "INSTITUTIONAL_DOCUMENT": [],
        }

        self.mims_attachments: list[dict] = [
            {"id": "mims-pdf-01", "fileName": "P91主蒸汽管焊缝图纸.pdf", "createdTime": "2026-12-20 11:00:00"},
            {"id": "mims-blank-02", "fileName": "空白辅助页.png", "createdTime": "2026-12-20 11:05:00"},
            {"id": "mims-dwg-03", "fileName": "原始CAD.dwg", "fileType": "application/acad", "createdTime": "2026-12-20 11:10:00"},
        ]

        self.files: dict[str, tuple[bytes, str, str]] = {
            "/gims/upload/prj/keep_item.txt": (
                "【项目保留件】B任务项目装机容量 300MW，年发电量 4.5 亿千瓦时。".encode("utf-8"),
                '"etag-keep-1"',
                "text/plain",
            ),
            "/gims/upload/prj/vanish_item.txt": (
                "【项目消失件】此文档将在对账阶段被撤回下线，旧关键字 ORPHAN_TOKEN_9981。".encode("utf-8"),
                '"etag-vanish-1"',
                "text/plain",
            ),
            "/gims/upload/global/safety_v1.txt": (
                "【全局安全规程】高压设备检修必须双签票确认，指标 GLOBAL_SAFE_7721。".encode("utf-8"),
                '"etag-global-1"',
                "text/plain",
            ),
            "/mims/rest/open/attachments/download/mims-pdf-01": (
                _make_pdf(pages=2),
                '"etag-mims-pdf-1"',
                "application/pdf",
            ),
            "/mims/rest/open/attachments/download/mims-blank-02": (
                _make_png(24, 24),
                '"etag-mims-blank-1"',
                "image/png",
            ),
        }

        self.fail_embeddings = False
        self.vision_invalid_once = True
        self.vision_calls: list[dict] = []
        self.qdrant_collections: dict[str, dict] = {}


def start_mock_s3_and_upstream(state: MockS3AndUpstreamState):
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *_args):
            return

        def _json(self, code: int, payload: object):
            raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.send_header("Connection", "close")
            self.end_headers()
            self.wfile.write(raw)
            self.close_connection = True

        def _check_s3_auth(self) -> bool:
            auth = self.headers.get("Authorization") or ""
            return auth.startswith(f"AWS4-HMAC-SHA256 Credential={state.s3_access}/")

        def _check_gims_sig(self) -> bool:
            return (
                self.headers.get("ak") == state.gims_ak
                and bool(self.headers.get("timestamp"))
                and len(self.headers.get("signature") or "") == 32
            )

        def do_PUT(self):
            parsed = urlsplit(self.path)
            length = int(self.headers.get("Content-Length", "0") or "0")
            body_bytes = self.rfile.read(length) if length > 0 else b""

            # S3 path-style: /s3/<bucket>/<key...>
            if parsed.path.startswith("/s3/"):
                if not self._check_s3_auth():
                    self.send_response(403)
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                rest = unquote(parsed.path[len("/s3/") :])
                bucket, _, key = rest.partition("/")
                if (bucket, key) in state.s3_conflict_once:
                    state.s3_conflict_once.remove((bucket, key))
                    xml = b"<Error><Code>ConditionalRequestConflict</Code></Error>"
                    self.send_response(409)
                    self.send_header("Content-Type", "application/xml")
                    self.send_header("Content-Length", str(len(xml)))
                    self.end_headers()
                    self.wfile.write(xml)
                    return
                if_none = self.headers.get("If-None-Match") or ""
                if if_none == "*" and (bucket, key) in state.s3_objects:
                    self.send_response(412)
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                ct = self.headers.get("Content-Type") or "application/octet-stream"
                meta = {k.lower(): v for k, v in self.headers.items() if k.lower().startswith("x-amz-meta-")}
                state.s3_objects[(bucket, key)] = (body_bytes, ct, meta)
                state.s3_put_log.append(
                    {
                        "bucket": bucket,
                        "key": key,
                        "ifNoneMatch": if_none,
                        "authPrefix": (self.headers.get("Authorization") or "")[:40],
                    }
                )
                self.send_response(200)
                self.send_header("ETag", f'"{sha256(body_bytes).hexdigest()[:16]}"')
                self.send_header("Content-Length", "0")
                self.end_headers()
                return

            body = json.loads(body_bytes.decode("utf-8")) if body_bytes else {}
            if "/points" in parsed.path:
                col = parsed.path.split("/collections/", 1)[1].split("/points", 1)[0]
                pts = state.qdrant_collections.setdefault(col, {"dim": 4, "points": {}})["points"]
                for p in body.get("points") or []:
                    pts[str(p["id"])] = p
                self._json(200, {"status": "ok", "result": {"status": "completed"}})
                return
            if parsed.path.startswith("/collections/"):
                col = parsed.path.split("/collections/", 1)[1]
                size = int(((body.get("vectors") or {}).get("size")) or 4)
                state.qdrant_collections[col] = {"dim": size, "points": {}}
                self._json(200, {"status": "ok", "result": True})
                return
            self._json(404, {"error": "not_found"})

        def do_DELETE(self):
            parsed = urlsplit(self.path)
            if parsed.path.startswith("/collections/"):
                col = parsed.path.split("/collections/", 1)[1]
                existed = state.qdrant_collections.pop(col, None) is not None
                if existed:
                    self._json(200, {"status": "ok", "result": True})
                else:
                    self._json(404, {"status": {"error": "not found"}})
                return
            self._json(404, {"error": "not_found"})

        def do_GET(self):
            parsed = urlsplit(self.path)
            if parsed.path.startswith("/s3/"):
                if not self._check_s3_auth():
                    self.send_response(403)
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                rest = unquote(parsed.path[len("/s3/") :])
                bucket, _, key = rest.partition("/")
                found = state.s3_objects.get((bucket, key))
                if found is None:
                    self.send_response(404)
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                raw, ct, _meta = found
                if state.s3_corrupt_next_get:
                    state.s3_corrupt_next_get = False
                    raw = b"X" * len(raw)
                self.send_response(200)
                self.send_header("Content-Type", ct)
                self.send_header("Content-Length", str(len(raw)))
                self.send_header("ETag", f'"{sha256(raw).hexdigest()[:16]}"')
                self.end_headers()
                self.wfile.write(raw)
                return

            if parsed.path == "/gims/rest/getProjectCodeAll":
                if not self._check_gims_sig():
                    self._json(401, {"code": 401})
                    return
                q = parse_qs(parsed.query)
                wanted = [c.strip() for c in (q.get("code") or [""])[0].split(",") if c.strip()]
                rows = [{"code": c, "projectName": n} for c, n in state.gims_projects.items() if not wanted or c in wanted]
                self._json(200, {"code": 200, "list": rows})
                return

            if parsed.path == "/gims/rest/getLoadDocData":
                if not self._check_gims_sig():
                    self._json(401, {"code": 401})
                    return
                cat = (parse_qs(parsed.query).get("type") or [""])[0]
                self._json(200, state.global_attachments.get(cat, []))
                return

            if parsed.path in state.files:
                if parsed.path.startswith("/gims/") and not self._check_gims_sig():
                    self._json(401, {"code": 401})
                    return
                raw, etag, ct = state.files[parsed.path]
                if self.headers.get("If-None-Match") == etag:
                    self.send_response(304)
                    self.send_header("ETag", etag)
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                self.send_response(200)
                self.send_header("Content-Type", ct)
                self.send_header("ETag", etag)
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)
                return

            if parsed.path.startswith("/collections/"):
                col = parsed.path.split("/collections/", 1)[1].split("/", 1)[0]
                if col not in state.qdrant_collections:
                    self._json(404, {"status": {"error": "not found"}})
                    return
                dim = state.qdrant_collections[col]["dim"]
                self._json(
                    200,
                    {"status": "ok", "result": {"config": {"params": {"vectors": {"size": dim, "distance": "Cosine"}}}}},
                )
                return

            self._json(404, {"error": "not_found"})

        def do_POST(self):
            parsed = urlsplit(self.path)
            length = int(self.headers.get("Content-Length", "0") or "0")
            body = json.loads(self.rfile.read(length).decode("utf-8")) if length > 0 else {}

            if parsed.path == "/userhub/rest/selectPageQuery":
                rows = [
                    {
                        "userId": "u-viewer",
                        "id": "u-viewer",
                        "userName": "uh_viewer",
                        "displayName": "张审阅",
                        "workNo": "SN2001",
                        "departmentIds": "dept-b",
                        "departmentNames": "项目审阅部",
                        "state": "1",
                    }
                ]
                if body.get("userName"):
                    rows = [u for u in rows if u["userName"] == body["userName"]]
                self._json(200, {"success": True, "code": 200, "total": len(rows), "data": rows})
                return

            if parsed.path == "/userhub/rest/queryDepartment":
                self._json(
                    200,
                    {
                        "success": True,
                        "code": 200,
                        "data": [
                            {
                                "id": "dept-b",
                                "name": "项目审阅部",
                                "parentId": "",
                                "code": "SN_B",
                                "state": "1",
                                "level": 1,
                                "isLeaf": 1,
                                "deleted": 0,
                            }
                        ],
                    },
                )
                return

            if parsed.path == "/gims/rest/getPermissionLogic":
                if not self._check_gims_sig():
                    self._json(401, {"code": 401})
                    return
                uname = str(body.get("userName") or "")
                self._json(200, {"code": 200, "result": json.dumps(state.gims_permissions.get(uname, []))})
                return

            if parsed.path == "/gims/rest/getAttachmentCollection":
                if not self._check_gims_sig():
                    self._json(401, {"code": 401})
                    return
                code = str(body.get("code") or "")
                stage = body.get("type")
                if stage is None:
                    merged = []
                    for (c, st), rows in state.project_attachments.items():
                        if c == code and st is not None:
                            merged.extend(rows)
                    merged.extend(state.project_full_list_extra)
                    self._json(200, {"code": 200, "list": merged})
                else:
                    self._json(200, {"code": 200, "list": state.project_attachments.get((code, int(stage)), [])})
                return

            if parsed.path == "/mims/rest/open/attachments/list":
                page = int(body.get("page", 1))
                since = str(body.get("date") or "1970-01-01 00:00:00")
                matched = [it for it in state.mims_attachments if it["createdTime"] >= since]
                self._json(200, {"code": "200", "data": matched if page == 1 else []})
                return

            if parsed.path == "/v1/embeddings":
                if state.fail_embeddings:
                    self._json(500, {"error": "embedding_temporarily_down"})
                    return
                inputs = body.get("input") or []
                if isinstance(inputs, str):
                    inputs = [inputs]
                vecs = []
                for idx, txt in enumerate(inputs):
                    s = str(txt)
                    vecs.append(
                        {
                            "object": "embedding",
                            "index": idx,
                            "embedding": [
                                1.0 if ("300MW" in s or "项目保留件" in s) else 0.1,
                                1.0 if ("GLOBAL_SAFE_7721" in s or "安全规程" in s) else 0.1,
                                1.0 if ("P91" in s or "MIMS_FACT" in s or "焊缝" in s) else 0.1,
                                1.0 if ("ORPHAN_TOKEN_9981" in s or "消失件" in s) else 0.1,
                            ],
                        }
                    )
                self._json(
                    200,
                    {
                        "object": "list",
                        "model": body.get("model") or "mock-emb",
                        "data": vecs,
                        "usage": {"prompt_tokens": len(vecs), "total_tokens": len(vecs)},
                    },
                )
                return

            if parsed.path == "/v1/chat/completions":
                msgs = body.get("messages") or []
                user_content = msgs[-1].get("content") if msgs else []
                task_text = ""
                if isinstance(user_content, list) and user_content:
                    task_text = str(user_content[0].get("text") or "")
                state.vision_calls.append({"model": body.get("model"), "taskSnippet": task_text[:120]})

                if "空白辅助页.png" in task_text:
                    reply = "[空白页]"
                elif state.vision_invalid_once and '"pageNumber": 1' in task_text and "本次任务：生成一份完整的整页图纸解析报告" in task_text:
                    state.vision_invalid_once = False
                    reply = "## 1. 图纸整体概览\n\n被截断的无效六章报告"
                elif '"pageNumber": 2' in task_text:
                    reply = _valid_seven_chapter_report("MIMS_FACT_PAGE2_DN400", "P2-R1")
                else:
                    reply = _valid_seven_chapter_report("MIMS_FACT_PAGE1_P91", "P1-R1")

                self._json(
                    200,
                    {
                        "id": "cmpl-vision",
                        "object": "chat.completion",
                        "choices": [{"index": 0, "message": {"role": "assistant", "content": reply}, "finish_reason": "stop"}],
                    },
                )
                return

            if "/points/count" in parsed.path:
                col = parsed.path.split("/collections/", 1)[1].split("/points/count", 1)[0]
                col_data = state.qdrant_collections.get(col)
                if col_data is None:
                    self._json(404, {"status": {"error": "not found"}})
                    return
                must = ((body.get("filter") or {}).get("must")) or []
                doc_filter = next((m["match"]["value"] for m in must if m.get("key") == "documentId"), None)
                ver_filter = next((m["match"]["value"] for m in must if m.get("key") == "sourceVersion"), None)
                cnt = 0
                for pt in col_data["points"].values():
                    pl = pt.get("payload") or {}
                    if doc_filter is not None and pl.get("documentId") != doc_filter:
                        continue
                    if ver_filter is not None and int(pl.get("sourceVersion", -1)) != int(ver_filter):
                        continue
                    cnt += 1
                self._json(200, {"status": "ok", "result": {"count": cnt}})
                return

            if "/points/search" in parsed.path:
                col = parsed.path.split("/collections/", 1)[1].split("/points/search", 1)[0]
                col_data = state.qdrant_collections.get(col) or {"points": {}}
                qvec = body.get("vector") or [0, 0, 0, 0]
                limit = int(body.get("limit") or 8)
                must = ((body.get("filter") or {}).get("must")) or []
                doc_filter = next((m["match"]["value"] for m in must if m.get("key") == "documentId"), None)
                ver_filter = next((m["match"]["value"] for m in must if m.get("key") == "sourceVersion"), None)
                scored = []
                for pid, pt in col_data["points"].items():
                    pl = pt.get("payload") or {}
                    if doc_filter is not None and pl.get("documentId") != doc_filter:
                        continue
                    if ver_filter is not None and int(pl.get("sourceVersion", -1)) != int(ver_filter):
                        continue
                    pvec = pt.get("vector") or []
                    dot = sum(float(a) * float(b) for a, b in zip(qvec, pvec))
                    na = sum(float(a) ** 2 for a in qvec) ** 0.5
                    nb = sum(float(b) ** 2 for b in pvec) ** 0.5
                    scored.append({"id": pid, "score": (dot / (na * nb)) if na and nb else 0.0})
                scored.sort(key=lambda x: -x["score"])
                self._json(200, {"status": "ok", "result": scored[:limit]})
                return

            self._json(404, {"error": "not_found"})

    srv = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv


@contextmanager
def _managed_java(cmd: list[str], cwd: Path, log_path: Path, env: dict[str, str]):
    with log_path.open("wb") as lf:
        proc = subprocess.Popen(cmd, cwd=str(cwd), env=env, stdout=lf, stderr=lf)
        try:
            yield proc
        finally:
            if proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    proc.kill()


class S3AndMetalUnitTests(unittest.TestCase):
    def test_s3_conditional_write_conflict_retry_and_integrity_check(self):
        state = MockS3AndUpstreamState(gims_ak="ak-u", s3_access="ak-s3-unit", s3_secret="sk-s3-unit")
        srv = start_mock_s3_and_upstream(state)
        port = srv.server_address[1]
        try:
            secrets_map = {"DB:s3.ak": "ak-s3-unit", "DB:s3.sk": "sk-s3-unit"}
            svc = FileStorageService(
                FileStorageSettings(
                    backend="s3",
                    s3_endpoint=f"http://127.0.0.1:{port}/s3",
                    s3_region="us-east-1",
                    s3_bucket="unit-bucket",
                    s3_prefix="newplatform/",
                    s3_path_style=True,
                    s3_access_key_credential_ref="DB:s3.ak",
                    s3_secret_key_credential_ref="DB:s3.sk",
                ),
                secret_resolver=lambda ref: secrets_map.get(ref, ""),
            )
            payload = b"hello-s3-conditional-payload-2026"
            digest = sha256(payload).hexdigest()
            ref = svc.new_reference("file-cond-1")
            # 模拟一次 409 ConditionalRequestConflict，S3FileStorage 必须携带 If-None-Match:* 重试并成功
            state.s3_conflict_once.add(("unit-bucket", "newplatform/file-cond-1"))
            svc.write_migration(None, ref, payload, "text/plain", digest)
            self.assertEqual(svc.read_bytes(None, ref, len(payload), digest), payload)
            self.assertEqual(state.s3_put_log[-1]["ifNoneMatch"], "*")
            # 第二次相同内容写触发 412，仍通过回读校验成功
            svc.write_migration(None, ref, payload, "text/plain", digest)
            # 模拟远端字节损坏 -> 必须抛出 502 FILE_INTEGRITY_FAILED
            state.s3_corrupt_next_get = True
            with self.assertRaises(SessionError) as err:
                svc.read_bytes(None, ref, len(payload), digest)
            self.assertEqual((err.exception.status, err.exception.code), (502, "FILE_INTEGRITY_FAILED"))
            # 缺失对象 -> 404 NO_DATA
            with self.assertRaises(SessionError) as missing:
                svc.read_bytes(None, StorageReference(**{**ref.__dict__, "key": "newplatform/missing"}), 10, "0" * 64)
            self.assertEqual((missing.exception.status, missing.exception.code), (404, "NO_DATA"))
        finally:
            srv.shutdown()
            srv.server_close()

    def test_drawing_report_validation_and_fact_extraction(self):
        self.assertEqual(len(prompt_hash()), 64)
        self.assertEqual(validate_sections("[空白页]"), [])
        self.assertEqual(extract_facts("[空白页]", 1), [])

        valid_md = _valid_seven_chapter_report("TAG-UNIT-01")
        facts = extract_facts(valid_md, 1)
        self.assertEqual(len(facts), 6)
        self.assertTrue(all("第七章" not in seg.text and "【推测】" not in seg.text for seg in facts))
        self.assertFalse(any("右下角签字栏字迹模糊" in seg.text for seg in facts))

        # 前六章含【推测】必须拒绝
        bad_speculation = valid_md.replace("【图面标注】本页为", "【推测】本页可能为")
        with self.assertRaises(SessionError) as err:
            validate_sections(bad_speculation)
        self.assertEqual((err.exception.status, err.exception.code), (502, "MODEL_OUTPUT_INVALID"))


@unittest.skipUnless((PG_BIN / "initdb.exe").exists() or (PG_BIN / "initdb").exists(), "需要本地 PostgreSQL 二进制")
class AttachmentS3MetalRebuildIntegrationTest(unittest.TestCase):
    def test_s3_reconcile_rebuild_metal_and_java_rollback_read(self):
        from verify_navigation_sql import pg
        from verify_workflow_http import free_port

        s3_ak = "minio-ak-" + secrets.token_hex(4)
        s3_sk = "minio-sk-" + secrets.token_hex(8)
        emb_key = "sk-emb-" + secrets.token_hex(6)
        vis_key = "sk-vis-" + secrets.token_hex(6)
        enc_key = base64.b64encode(secrets.token_bytes(32)).decode("ascii")

        state = MockS3AndUpstreamState(gims_ak="ak-task-b", s3_access=s3_ak, s3_secret=s3_sk)
        srv = start_mock_s3_and_upstream(state)
        mock_port = srv.server_address[1]

        try:
            with TemporaryDirectory(prefix="np-task-b-") as tmp:
                root = Path(tmp).resolve()
                if sys.platform == "win32":
                    subprocess.run(["icacls", str(root), "/grant", "Everyone:(OI)(CI)F", "/Q"], check=True, capture_output=True)
                data = root / "pgdata"
                pw = secrets.token_urlsafe(18)
                pwfile = root / "pw"
                pwfile.write_text(pw + "\n", encoding="ascii")
                try:
                    pg(PG_BIN, "initdb", "-D", data, "--username=fixture", "--auth=scram-sha-256", "--encoding=UTF8", "--no-locale", "--pwfile=" + str(pwfile))
                finally:
                    pwfile.unlink(missing_ok=True)

                pg_port = free_port()
                subprocess.run(
                    [
                        str(PG_BIN / "pg_ctl"),
                        "-D",
                        str(data),
                        "-l",
                        str(root / "pg.log"),
                        "-o",
                        f"-h 127.0.0.1 -p {pg_port} -c unix_socket_directories=",
                        "start",
                    ],
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                    check=True,
                )
                engine = create_engine(
                    URL.create("postgresql+psycopg", username="fixture", password=pw, host="127.0.0.1", port=pg_port, database="postgres")
                )
                try:
                    with engine.connect().execution_options(isolation_level="AUTOCOMMIT") as conn:
                        conn.exec_driver_sql("CREATE SCHEMA newplatform")
                        conn.exec_driver_sql("CREATE ROLE misdb_gims NOLOGIN")
                        for sql_name in ("newplatform_ddl.sql", "newplatform_runtime_dml.sql"):
                            conn.exec_driver_sql((ROOT / "db" / sql_name).read_text(encoding="utf-8"))

                    cipher = CredentialCipher(enc_key)
                    with engine.begin() as db:
                        db.exec_driver_sql(
                            "INSERT INTO newplatform.platform_credential (name, encrypted_value, created_at, updated_at) "
                            "VALUES ('storage.s3.access', %s, now(), now()), "
                            "       ('storage.s3.secret', %s, now(), now()), "
                            "       ('emb.apiKey', %s, now(), now()), "
                            "       ('vis.apiKey', %s, now(), now()), "
                            "       ('userhub.token', %s, now(), now())",
                            (
                                cipher.encrypt("storage.s3.access", s3_ak),
                                cipher.encrypt("storage.s3.secret", s3_sk),
                                cipher.encrypt("emb.apiKey", emb_key),
                                cipher.encrypt("vis.apiKey", vis_key),
                                cipher.encrypt("userhub.token", "uh-task-b-token"),
                            ),
                        )

                    def _write_cfg(path: Path, att_cfg: dict | None = None) -> None:
                        doc = {
                            "spring": {
                                "datasource": {
                                    "url": f"jdbc:postgresql://127.0.0.1:{pg_port}/postgres?currentSchema=newplatform",
                                    "username": "fixture",
                                    "password": pw,
                                }
                            },
                            "platform": {
                                "runtime-directory": str(root / "runtime"),
                                "identity-mode": "simulated",
                                "credentials": {"encryption-key": enc_key},
                                "files": {
                                    "backend": "s3",
                                    "s3": {
                                        "endpoint": f"http://127.0.0.1:{mock_port}/s3",
                                        "region": "us-east-1",
                                        "bucket": "document-attachments",
                                        "prefix": "newplatform/",
                                        "path-style": True,
                                        "access-key-credential-ref": "DB:storage.s3.access",
                                        "secret-key-credential-ref": "DB:storage.s3.secret",
                                    },
                                },
                                "userhub": {
                                    "base-url": f"http://127.0.0.1:{mock_port}",
                                    "authentication": "bearer",
                                    "credential-ref": "DB:userhub.token",
                                },
                                "mims": {"base-url": f"http://127.0.0.1:{mock_port}"},
                                "knowledge": {
                                    "vector": {"type": "QDRANT", "url": f"http://127.0.0.1:{mock_port}"},
                                },
                            },
                            "agent": {
                                "external-api": {
                                    "base-url": f"http://127.0.0.1:{mock_port}",
                                    "ak": "ak-task-b",
                                    "sk": "sk-task-b-secret",
                                }
                            },
                        }
                        if att_cfg:
                            doc["platform"]["knowledge"]["attachment-automation"] = att_cfg
                        path.write_text(json.dumps(doc, ensure_ascii=False), encoding="utf-8")

                    def _wait_jobs(
                        client: TestClient,
                        kb_id: str,
                        hdr: dict,
                        *,
                        allow_failed: bool = False,
                        expected_job_ids: set[str] | None = None,
                    ) -> list[dict]:
                        deadline = monotonic() + 15.0
                        items: list[dict] = []
                        while monotonic() < deadline:
                            raw = client.get("/api/jobs", params={"resourceId": kb_id, "page": 1, "pageSize": 100}, headers=hdr).json()
                            items = raw["items"] if isinstance(raw, dict) else raw
                            if items and all(j["status"] not in ("QUEUED", "RUNNING") for j in items):
                                if expected_job_ids:
                                    by_id = {j["id"]: j for j in items}
                                    if all(jid in by_id for jid in expected_job_ids):
                                        if not allow_failed:
                                            for jid in expected_job_ids:
                                                self.assertEqual(by_id[jid]["status"], "SUCCEEDED", by_id[jid])
                                        return items
                                else:
                                    return items
                            sleep(0.1)
                        self.fail(f"知识库 {kb_id} 任务未在时限内结束: {items}")

                    cfg_init = root / "cfg-init.yml"
                    _write_cfg(cfg_init)

                    with patch.dict(
                        os.environ,
                        {
                            "NEWPLATFORM_CONFIG_FILE": str(cfg_init),
                            "NEWPLATFORM_CREDENTIAL_ENCRYPTION_KEY": enc_key,
                            "NEWPLATFORM_MODEL_ALLOWED_ORIGINS": f"http://127.0.0.1:{mock_port}",
                        },
                        clear=False,
                    ):
                        with TestClient(main.create_app()) as client:
                            admin_login = client.post("/api/auth/login", json={"userName": "star", "password": "star" + "agent"})
                            self.assertEqual(admin_login.status_code, 200)
                            admin_hdr = {"Cookie": f"NP_SESSION={admin_login.cookies.get('NP_SESSION') or client.cookies.get('NP_SESSION')}"}
                            client.cookies.clear()

                            viewer_login = client.post("/api/auth/login", json={"userName": "uh_viewer", "password": "uh_viewer" + "agent"})
                            self.assertEqual(viewer_login.status_code, 200)
                            viewer_id = viewer_login.json()["userId"]
                            viewer_hdr = {"Cookie": f"NP_SESSION={viewer_login.cookies.get('NP_SESSION') or client.cookies.get('NP_SESSION')}"}
                            client.cookies.clear()

                            # 1. 验证直接上传普通文件与 HTML 到 S3，并测试下载字节一致、Range 206/416 与 HTML 动态水印
                            html_raw = b"<html><body><p>S3_HTML_ORIGINAL</p></body></html>"
                            up_html = client.post(
                                "/api/files",
                                headers=admin_hdr,
                                files={"file": ("report.html", html_raw, "text/html")},
                            )
                            self.assertEqual(up_html.status_code, 200, up_html.text)
                            html_fid = up_html.json()["id"]
                            # 确认原件写入 S3 且未写 database_content
                            self.assertIn(("document-attachments", f"newplatform/{html_fid}"), state.s3_objects)
                            with engine.connect() as db:
                                self.assertEqual(
                                    db.execute(
                                        text("SELECT storage_backend FROM newplatform.file_object WHERE id=:id"),
                                        {"id": html_fid},
                                    ).scalar_one(),
                                    "s3",
                                )
                            # HTML 预览带水印且不改写 S3 原件
                            prev_html = client.get(f"/api/files/{html_fid}/preview", headers=admin_hdr)
                            self.assertEqual(prev_html.status_code, 200)
                            self.assertIn("newplatform-html-watermark", prev_html.text)
                            self.assertEqual(state.s3_objects[("document-attachments", f"newplatform/{html_fid}")][0], html_raw)

                            bin_raw = b"0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ"
                            up_txt = client.post(
                                "/api/files",
                                headers=admin_hdr,
                                files={"file": ("range.txt", bin_raw, "text/plain")},
                            )
                            self.assertEqual(up_txt.status_code, 200, up_txt.text)
                            txt_fid = up_txt.json()["id"]
                            r206 = client.get(f"/api/files/{txt_fid}/download", headers={**admin_hdr, "Range": "bytes=4-11"})
                            self.assertEqual(r206.status_code, 206)
                            self.assertEqual(r206.content, b"456789AB")
                            self.assertEqual(r206.headers["content-range"], f"bytes 4-11/{len(bin_raw)}")
                            r416 = client.get(f"/api/files/{txt_fid}/download", headers={**admin_hdr, "Range": "bytes=999-1000"})
                            self.assertEqual(r416.status_code, 416)
                            # 无权非上传者访问 -> 403
                            self.assertEqual(client.get(f"/api/files/{txt_fid}/download", headers=viewer_hdr).status_code, 403)

                            # 2. 创建 Embedding、Vision、项目策略与三类目标知识库
                            emb = client.post(
                                "/api/resources",
                                headers=admin_hdr,
                                json={
                                    "type": "MODEL",
                                    "name": "B任务嵌入模型",
                                    "ownerOrgId": "",
                                    "config": {
                                        "baseUrl": f"http://127.0.0.1:{mock_port}/v1",
                                        "model": "mock-b-emb-v1",
                                        "credentialRef": "DB:emb.apiKey",
                                        "capabilities": ["EMBEDDING"],
                                        "dimension": 4,
                                    },
                                },
                            ).json()
                            self.assertEqual(client.post(f"/api/resources/{emb['id']}/publish", headers=admin_hdr).status_code, 200)

                            vis = client.post(
                                "/api/resources",
                                headers=admin_hdr,
                                json={
                                    "type": "MODEL",
                                    "name": "B任务金属视觉模型",
                                    "ownerOrgId": "",
                                    "config": {
                                        "baseUrl": f"http://127.0.0.1:{mock_port}/v1",
                                        "model": "mock-b-vision-v1",
                                        "credentialRef": "DB:vis.apiKey",
                                        "capabilities": ["VISION"],
                                    },
                                },
                            ).json()
                            self.assertEqual(client.post(f"/api/resources/{vis['id']}/publish", headers=admin_hdr).status_code, 200)

                            pol = client.post(
                                "/api/resources",
                                headers=admin_hdr,
                                json={
                                    "type": "TOOL",
                                    "name": "投资项目级策略",
                                    "ownerOrgId": "",
                                    "config": {"kind": "KNOWLEDGE_POLICY", "readOnly": True, "policyType": "INVESTMENT_PROJECT_V1"},
                                },
                            ).json()
                            self.assertEqual(client.post(f"/api/resources/{pol['id']}/publish", headers=admin_hdr).status_code, 200)

                            kb_proj = client.post(
                                "/api/resources",
                                headers=admin_hdr,
                                json={
                                    "type": "KNOWLEDGE",
                                    "name": "B任务项目库",
                                    "ownerOrgId": "",
                                    "config": {
                                        "embeddingModelId": emb["id"],
                                        "policyType": "INVESTMENT_PROJECT_V1",
                                        "policyResourceId": pol["id"],
                                        "projectId": "PRJ-B01",
                                    },
                                },
                            ).json()
                            self.assertEqual(client.post(f"/api/resources/{kb_proj['id']}/publish", headers=admin_hdr).status_code, 200)

                            kb_glob = client.post(
                                "/api/resources",
                                headers=admin_hdr,
                                json={"type": "KNOWLEDGE", "name": "B任务全局库", "ownerOrgId": "", "config": {"embeddingModelId": emb["id"]}},
                            ).json()
                            self.assertEqual(client.post(f"/api/resources/{kb_glob['id']}/publish", headers=admin_hdr).status_code, 200)

                            kb_mims = client.post(
                                "/api/resources",
                                headers=admin_hdr,
                                json={
                                    "type": "KNOWLEDGE",
                                    "name": "B任务金属监督库",
                                    "ownerOrgId": "",
                                    "config": {"embeddingModelId": emb["id"], "visionModelId": vis["id"]},
                                },
                            ).json()
                            self.assertEqual(client.post(f"/api/resources/{kb_mims['id']}/publish", headers=admin_hdr).status_code, 200)

                            # 给 uh_viewer 授项目知识库 USE+VIEW
                            bdl = client.post(
                                "/api/resource-bundles",
                                headers=admin_hdr,
                                json={"name": "B项目查阅包", "description": "s3权限", "resourceIds": [kb_proj["id"]]},
                            ).json()
                            self.assertEqual(
                                client.post(
                                    "/api/resource-bundle-grants",
                                    headers=admin_hdr,
                                    json={"bundleId": bdl["id"], "subjectType": "USER", "subjectId": viewer_id, "actions": ["USE", "VIEW"]},
                                ).status_code,
                                200,
                            )

                    # 3. 装配三源附件与 S3 后端，全流程测试 S3 采集、失败恢复、MIMS 视觉/NO_FACTS、reconcile、rebuild
                    cfg_run = root / "cfg-run.yml"
                    _write_cfg(
                        cfg_run,
                        {
                            "enabled": True,
                            "global-resource-id": kb_glob["id"],
                            "mims-resource-id": kb_mims["id"],
                            "project-resource-ids": {"PRJ-B01": kb_proj["id"]},
                        },
                    )
                    tickets = ScheduleTicketStore()
                    with patch.dict(
                        os.environ,
                        {
                            "NEWPLATFORM_CONFIG_FILE": str(cfg_run),
                            "NEWPLATFORM_CREDENTIAL_ENCRYPTION_KEY": enc_key,
                            "NEWPLATFORM_MODEL_ALLOWED_ORIGINS": f"http://127.0.0.1:{mock_port}",
                        },
                        clear=False,
                    ):
                        with TestClient(main.create_app(schedule_tickets=tickets)) as client:
                            admin_login = client.post("/api/auth/login", json={"userName": "star", "password": "star" + "agent"})
                            admin_hdr = {"Cookie": f"NP_SESSION={admin_login.cookies.get('NP_SESSION') or client.cookies.get('NP_SESSION')}"}
                            client.cookies.clear()
                            viewer_login = client.post("/api/auth/login", json={"userName": "uh_viewer", "password": "uh_viewer" + "agent"})
                            viewer_hdr = {"Cookie": f"NP_SESSION={viewer_login.cookies.get('NP_SESSION') or client.cookies.get('NP_SESSION')}"}
                            client.cookies.clear()

                            # 3a. 先采集 GLOBAL，故意让 Embedding 失败 -> 文档进入 FAILED，验证失败恢复机制
                            state.fail_embeddings = True
                            g1 = client.post("/api/knowledge-attachment-migrations", headers=admin_hdr, json={"kinds": ["GLOBAL"]})
                            self.assertEqual(g1.status_code, 200, g1.text)
                            _wait_jobs(client, kb_glob["id"], admin_hdr, allow_failed=True)
                            docs_fail = client.get(f"/api/knowledge-spaces/{kb_glob['id']}/documents", headers=admin_hdr).json()
                            self.assertEqual(docs_fail[0]["status"], "FAILED")

                            # 恢复 Embedding 后，定时任务不隐式重试历史失败；手动采集自动恢复！
                            state.fail_embeddings = False
                            t_id = "trig-g-" + secrets.token_hex(3)
                            tkt = tickets.issue("system-global-attachments", t_id)
                            sched_g = client.post(
                                "/internal/automation/attachment-migrations/system-global-attachments",
                                headers={"X-Schedule-Trigger": t_id, "X-Schedule-Ticket": tkt},
                            )
                            self.assertEqual(sched_g.status_code, 200)
                            self.assertIn("processed=0", sched_g.json()["summary"])

                            g_recover = client.post("/api/knowledge-attachment-migrations", headers=admin_hdr, json={"kinds": ["GLOBAL"]})
                            self.assertEqual(g_recover.status_code, 200, g_recover.text)
                            self.assertFalse(g_recover.json()["items"][0]["unchanged"])
                            _wait_jobs(client, kb_glob["id"], admin_hdr)
                            docs_ok = client.get(f"/api/knowledge-spaces/{kb_glob['id']}/documents", headers=admin_hdr).json()
                            self.assertEqual(docs_ok[0]["status"], "INDEXED")
                            self.assertEqual(docs_ok[0]["sourceVersion"], 1)  # 重试恢复不递增 sourceVersion

                            # 3b. 验证 indexes.incomplete 向量缺口对账：清空回环 Qdrant 集合后重采自动补建
                            glob_doc_id = docs_ok[0]["id"]
                            for col_data in state.qdrant_collections.values():
                                col_data["points"].clear()
                            g_audit = client.post("/api/knowledge-attachment-migrations", headers=admin_hdr, json={"kinds": ["GLOBAL"]})
                            self.assertEqual(g_audit.status_code, 200, g_audit.text)
                            self.assertFalse(g_audit.json()["items"][0]["unchanged"], "向量点数归零时 indexes.incomplete 应触发重建")
                            _wait_jobs(client, kb_glob["id"], admin_hdr)
                            s_glob = client.post(
                                f"/api/knowledge-spaces/{kb_glob['id']}/search",
                                headers=admin_hdr,
                                json={"query": "GLOBAL_SAFE_7721", "topK": 3},
                            )
                            self.assertEqual(s_glob.status_code, 200)
                            self.assertTrue(any("GLOBAL_SAFE_7721" in it["text"] for it in s_glob.json()["items"]))

                            # 3c. 验证模型换版保护 409 ATTACHMENT_EMBEDDING_REBUILD_REQUIRED 与显式全量 rebuild（含 rebuildExisting）
                            # 先在全局库手动绑定一个清单未覆盖的现存文档（txt_fid），检验 rebuildExisting 会一并重建
                            bind_extra = client.post(
                                f"/api/knowledge-spaces/{kb_glob['id']}/documents",
                                headers=admin_hdr,
                                json={"fileId": txt_fid},
                            )
                            self.assertEqual(bind_extra.status_code, 200, bind_extra.text)
                            extra_doc_id = bind_extra.json()["id"]
                            _wait_jobs(client, kb_glob["id"], admin_hdr)

                            # 发布 Embedding 模型 v2
                            emb_detail = client.get(f"/api/resources/{emb['id']}", headers=admin_hdr).json()
                            upd_emb = client.put(
                                f"/api/resources/{emb['id']}",
                                headers=admin_hdr,
                                json={
                                    "name": "B任务嵌入模型",
                                    "recordVersion": emb_detail["recordVersion"],
                                    "config": {**emb_detail["config"], "model": "mock-b-emb-v2"},
                                },
                            )
                            self.assertEqual(upd_emb.status_code, 200, upd_emb.text)
                            pub_emb = client.post(f"/api/resources/{emb['id']}/publish", headers=admin_hdr)
                            self.assertEqual(pub_emb.status_code, 200, pub_emb.text)

                            # 不传 rebuild:true 或传 limitPerKind=1 -> 必须返回 409 ATTACHMENT_EMBEDDING_REBUILD_REQUIRED
                            blocked = client.post("/api/knowledge-attachment-migrations", headers=admin_hdr, json={"kinds": ["GLOBAL"]})
                            self.assertEqual(blocked.status_code, 409, blocked.text)
                            self.assertEqual(blocked.json()["code"], "ATTACHMENT_EMBEDDING_REBUILD_REQUIRED")
                            blocked_lim = client.post(
                                "/api/knowledge-attachment-migrations",
                                headers=admin_hdr,
                                json={"kinds": ["GLOBAL"], "rebuild": True, "limitPerKind": 1},
                            )
                            self.assertEqual(blocked_lim.status_code, 409, blocked_lim.text)
                            self.assertEqual(blocked_lim.json()["code"], "ATTACHMENT_EMBEDDING_REBUILD_REQUIRED")

                            # 显式全量重建 rebuild:true -> 成功冻结 v2 并重建清单内文档 + 清单外现存文档
                            rebuilt = client.post(
                                "/api/knowledge-attachment-migrations",
                                headers=admin_hdr,
                                json={"kinds": ["GLOBAL"], "rebuild": True},
                            )
                            self.assertEqual(rebuilt.status_code, 200, rebuilt.text)
                            rebuilt_items = rebuilt.json()["items"]
                            self.assertTrue(any(it["documentId"] == glob_doc_id and not it["unchanged"] for it in rebuilt_items))
                            self.assertTrue(
                                any(it["documentId"] == extra_doc_id and it.get("existingDocument") for it in rebuilt_items),
                                rebuilt_items,
                            )
                            _wait_jobs(client, kb_glob["id"], admin_hdr)
                            docs_v2 = client.get(f"/api/knowledge-spaces/{kb_glob['id']}/documents", headers=admin_hdr).json()
                            self.assertTrue(all(d.get("embeddingModelVersion") == 2 for d in docs_v2), docs_v2)

                            # 3d. 采集 PROJECT（原件写 S3）+ 权限与撤权 403 + 项目 reconcile
                            # 先更新并发布项目库和金属库以同步 Embedding v2（或直接用 rebuild 采集）
                            p1 = client.post("/api/knowledge-attachment-migrations", headers=admin_hdr, json={"kinds": ["PROJECT"], "rebuild": True})
                            self.assertEqual(p1.status_code, 200, p1.text)
                            self.assertEqual(p1.json()["counts"]["PROJECT"], 2)
                            _wait_jobs(client, kb_proj["id"], admin_hdr)

                            proj_file_id = next(it["fileId"] for it in p1.json()["items"] if it["kind"] == "PROJECT")
                            # 验证原件存在 S3，且 uh_viewer 有权 200 下载字节一致，撤权后 403
                            self.assertIn(("document-attachments", f"newplatform/{proj_file_id}"), state.s3_objects)
                            dl_v = client.get(f"/api/files/{proj_file_id}/download", headers=viewer_hdr)
                            self.assertEqual(dl_v.status_code, 200, dl_v.text)
                            self.assertEqual(dl_v.content, state.s3_objects[("document-attachments", f"newplatform/{proj_file_id}")][0])

                            state.gims_permissions["uh_viewer"] = []
                            self.assertEqual(client.get(f"/api/files/{proj_file_id}/download", headers=viewer_hdr).status_code, 403)
                            state.gims_permissions["uh_viewer"] = ["PRJ-B01"]

                            # 模拟消失项目件从 GIMS 阶段清单消失，且全阶段清单多出一条未知归属差异项
                            state.project_attachments[("PRJ-B01", 1)] = [state.project_attachments[("PRJ-B01", 1)][0]]
                            state.project_full_list_extra = [
                                {
                                    "code": "PRJ-B01",
                                    "name": "仅全阶段可见节点",
                                    "updateAt": "2026-12-20 12:00:00",
                                    "file": ["/gims/upload/prj/stage_missing.txt?fileName=缺阶段件.txt"],
                                }
                            ]
                            p_rec = client.post(
                                "/api/knowledge-attachment-migrations",
                                headers=admin_hdr,
                                json={"kinds": ["PROJECT"], "reconcile": True},
                            )
                            self.assertEqual(p_rec.status_code, 200, p_rec.text)
                            rec_body = p_rec.json()
                            # 1) 全阶段差异上报 ATTACHMENT_MISSING_FROM_STAGE
                            self.assertTrue(
                                any(f.get("reason") == "ATTACHMENT_MISSING_FROM_STAGE" for f in rec_body["failures"]),
                                rec_body["failures"],
                            )
                            # 2) 已消失项目来源被撤回停用
                            withdrawn_items = [it for it in rec_body["items"] if it.get("withdrawn") and it.get("reconciled")]
                            self.assertEqual(len(withdrawn_items), 1, rec_body["items"])
                            _wait_jobs(client, kb_proj["id"], admin_hdr)
                            # 检索不再命中消失项目件，但仍命中保留项目件
                            s_p = client.post(
                                f"/api/knowledge-spaces/{kb_proj['id']}/search",
                                headers=admin_hdr,
                                json={"query": "ORPHAN_TOKEN_9981", "topK": 5},
                            )
                            self.assertEqual(s_p.status_code, 200)
                            self.assertFalse(any("ORPHAN_TOKEN_9981" in it["text"] for it in s_p.json()["items"]))
                            s_p2 = client.post(
                                f"/api/knowledge-spaces/{kb_proj['id']}/search",
                                headers=admin_hdr,
                                json={"query": "300MW", "topK": 3},
                            )
                            self.assertTrue(any("300MW" in it["text"] for it in s_p2.json()["items"]))

                            # 3e. MIMS 金属图纸视觉索引：PDF(2页，第1页先 INVALID_OUTPUT 失败再重试覆盖) + 空白图 NO_FACTS + DWG 跳过
                            m1 = client.post(
                                "/api/knowledge-attachment-migrations",
                                headers=admin_hdr,
                                json={"kinds": ["MIMS"], "rebuild": True},
                            )
                            self.assertEqual(m1.status_code, 200, m1.text)
                            self.assertEqual(m1.json()["counts"]["MIMS"], 2)
                            self.assertTrue(any(s["fileName"] == "原始CAD.dwg" for s in m1.json()["skipped"]))
                            _wait_jobs(client, kb_mims["id"], admin_hdr, allow_failed=True)

                            mims_docs_1 = {
                                d["name"]: d
                                for d in client.get(f"/api/knowledge-spaces/{kb_mims['id']}/documents", headers=admin_hdr).json()
                            }
                            # 空白图直接进入 NO_FACTS 终态，不退回 Docling/OCR
                            self.assertEqual(mims_docs_1["空白辅助页.png"]["status"], "NO_FACTS")
                            self.assertEqual(mims_docs_1["空白辅助页.png"]["chunkCount"], 0)
                            # PDF 第1页输出不合七章 -> FAILED 且 kb_metal_page_report 保留了 INVALID_OUTPUT
                            self.assertEqual(mims_docs_1["P91主蒸汽管焊缝图纸.pdf"]["status"], "FAILED")
                            pdf_doc_id = mims_docs_1["P91主蒸汽管焊缝图纸.pdf"]["id"]
                            pdf_file_id = mims_docs_1["P91主蒸汽管焊缝图纸.pdf"]["fileId"]
                            with engine.connect() as db:
                                inv_status = db.execute(
                                    text(
                                        "SELECT validation_status FROM newplatform.kb_metal_page_report "
                                        "WHERE document_id=:doc AND page_number=1"
                                    ),
                                    {"doc": pdf_doc_id},
                                ).scalar_one()
                                self.assertEqual(inv_status, "INVALID_OUTPUT")

                            # 再次触发 MIMS（视觉模型恢复输出完整七章）-> replaceInvalid 覆盖为 VALID，2 页全部落库并 INDEXED
                            m2 = client.post("/api/knowledge-attachment-migrations", headers=admin_hdr, json={"kinds": ["MIMS"]})
                            self.assertEqual(m2.status_code, 200, m2.text)
                            _wait_jobs(client, kb_mims["id"], admin_hdr)

                            mims_docs_2 = {
                                d["name"]: d
                                for d in client.get(f"/api/knowledge-spaces/{kb_mims['id']}/documents", headers=admin_hdr).json()
                            }
                            self.assertEqual(mims_docs_2["P91主蒸汽管焊缝图纸.pdf"]["status"], "INDEXED")
                            self.assertEqual(mims_docs_2["空白辅助页.png"]["status"], "NO_FACTS")
                            with engine.connect() as db:
                                rep_rows = db.execute(
                                    text(
                                        "SELECT page_number, page_count, validation_status, prompt_hash, manifest_json "
                                        "FROM newplatform.kb_metal_page_report WHERE document_id=:doc ORDER BY page_number"
                                    ),
                                    {"doc": pdf_doc_id},
                                ).mappings().all()
                                self.assertEqual(len(rep_rows), 2)
                                self.assertTrue(all(r["validation_status"] == "VALID" and r["page_count"] == 2 for r in rep_rows))
                                self.assertEqual(rep_rows[0]["prompt_hash"], prompt_hash())

                            # 检索 MIMS 知识库：命中第1页和第2页的工程事实，排除第7章推测与 NO_FACTS 文档
                            s_mims = client.post(
                                f"/api/knowledge-spaces/{kb_mims['id']}/search",
                                headers=admin_hdr,
                                json={"query": "P91主蒸汽管焊缝 MIMS_FACT_PAGE2_DN400", "topK": 10},
                            )
                            self.assertEqual(s_mims.status_code, 200, s_mims.text)
                            joined_mims = "\n".join(it["text"] for it in s_mims.json()["items"])
                            self.assertIn("MIMS_FACT_PAGE1_P91", joined_mims)
                            self.assertIn("MIMS_FACT_PAGE2_DN400", joined_mims)
                            self.assertNotIn("【推测】", joined_mims)

                            # 显式 rebuild MIMS：复用 kb_metal_page_report VALID 缓存，视觉模型调用次数不再增加！
                            calls_before_rebuild = len(state.vision_calls)
                            m_rb = client.post(
                                "/api/knowledge-attachment-migrations",
                                headers=admin_hdr,
                                json={"kinds": ["MIMS"], "rebuild": True},
                            )
                            self.assertEqual(m_rb.status_code, 200, m_rb.text)
                            _wait_jobs(client, kb_mims["id"], admin_hdr)
                            self.assertEqual(
                                len(state.vision_calls),
                                calls_before_rebuild,
                                "重建向量应直接复用 kb_metal_page_report VALID 报告，不得重复调用视觉模型",
                            )

                    # =====================================================================
                    # 4. 真实 Java 21 基线 JAR 回滚读取 Python 写入的数据与 S3 原件
                    # =====================================================================
                    if JAVA_BIN.exists() and JAVA_JAR.exists():
                        java_port = free_port()
                        base_env = {k: os.environ[k] for k in ("PATH", "SystemRoot", "WINDIR", "TEMP", "TMP") if k in os.environ}
                        java_cmd = [
                            str(JAVA_BIN),
                            "-jar",
                            str(JAVA_JAR),
                            "--spring.profiles.active=local",
                            "--spring.config.location=" + cfg_run.as_uri(),
                            "--server.address=127.0.0.1",
                            "--server.port=" + str(java_port),
                        ]
                        with _managed_java(java_cmd, root, root / "java-rollback.log", base_env) as jp, httpx.Client(
                            base_url=f"http://127.0.0.1:{java_port}", timeout=30.0, trust_env=False
                        ) as jc:
                            deadline = monotonic() + 50.0
                            ready = False
                            while monotonic() < deadline and jp.poll() is None:
                                try:
                                    if jc.get("/api/health").status_code == 200:
                                        ready = True
                                        break
                                except httpx.TransportError:
                                    pass
                                sleep(0.25)
                            if not ready:
                                tail = "\n".join((root / "java-rollback.log").read_text(encoding="utf-8", errors="replace").splitlines()[-30:])
                                self.fail(f"Java 21 回滚验证启动失败:\n{tail}")

                            jlogin = jc.post("/api/auth/login", json={"userName": "star", "password": "star" + "agent"})
                            self.assertEqual(jlogin.status_code, 200, jlogin.text)
                            jhdr = {"Cookie": f"NP_SESSION={jlogin.cookies.get('NP_SESSION')}"}

                            # 4a. Java S3FileStorage 直接读取 Python 写入 S3 的普通文件与 MIMS PDF 原件，字节 100% 一致
                            j_dl_pdf = jc.get(f"/api/files/{pdf_file_id}/download", headers=jhdr)
                            self.assertEqual(j_dl_pdf.status_code, 200, j_dl_pdf.text)
                            self.assertEqual(j_dl_pdf.content, state.files["/mims/rest/open/attachments/download/mims-pdf-01"][0])

                            j_dl_proj = jc.get(f"/api/files/{proj_file_id}/download", headers=jhdr)
                            self.assertEqual(j_dl_proj.status_code, 200, j_dl_proj.text)
                            self.assertEqual(j_dl_proj.content, state.s3_objects[("document-attachments", f"newplatform/{proj_file_id}")][0])

                            # 4b. Java 读取 Python 写入的 MIMS 文档状态（含 INDEXED 与 NO_FACTS）并执行检索
                            j_docs = {
                                d["name"]: d
                                for d in jc.get(f"/api/knowledge-spaces/{kb_mims['id']}/documents", headers=jhdr).json()
                            }
                            self.assertEqual(j_docs["P91主蒸汽管焊缝图纸.pdf"]["status"], "INDEXED")
                            self.assertEqual(j_docs["空白辅助页.png"]["status"], "NO_FACTS")

                            j_search = jc.post(
                                f"/api/knowledge-spaces/{kb_mims['id']}/search",
                                headers=jhdr,
                                json={"query": "MIMS_FACT_PAGE1_P91", "topK": 5},
                            )
                            self.assertEqual(j_search.status_code, 200, j_search.text)
                            self.assertTrue(
                                any("MIMS_FACT_PAGE1_P91" in it["text"] for it in j_search.json()["items"]),
                                j_search.json(),
                            )

                            # 4c. Java 21 直接重试 Python 写入的 MIMS PDF 文档：
                            #     验证 Java MetalPageReportStore 100% 反序列化并复用 Python 写入的 kb_metal_page_report（含 prompt_hash/manifest_json），
                            #     不重新调用视觉模型！
                            calls_before_java_retry = len(state.vision_calls)
                            j_retry = jc.post(
                                f"/api/knowledge-spaces/{kb_mims['id']}/documents/{pdf_doc_id}/retry",
                                headers=jhdr,
                            )
                            self.assertEqual(j_retry.status_code, 200, j_retry.text)
                            j_retry_job = j_retry.json()["id"]
                            j_deadline = monotonic() + 20.0
                            while monotonic() < j_deadline:
                                jr = jc.get("/api/jobs", params={"resourceId": kb_mims["id"], "page": 1, "pageSize": 50}, headers=jhdr).json()
                                jitems = jr["items"] if isinstance(jr, dict) else jr
                                target_j = next((x for x in jitems if x["id"] == j_retry_job), None)
                                if target_j and target_j["status"] in ("SUCCEEDED", "FAILED"):
                                    self.assertEqual(target_j["status"], "SUCCEEDED", target_j)
                                    break
                                sleep(0.2)
                            else:
                                self.fail("Java 21 重试 MIMS 文档未在时限内完成")
                            self.assertEqual(
                                len(state.vision_calls),
                                calls_before_java_retry,
                                "Java 21 应直接复用 Python 写入的 kb_metal_page_report，不应重发视觉模型请求",
                            )
                finally:
                    engine.dispose()
                    subprocess.run(
                        [str(PG_BIN / "pg_ctl"), "-D", str(data), "-m", "fast", "stop"],
                        stdout=subprocess.DEVNULL,
                        stderr=subprocess.DEVNULL,
                        check=False,
                    )
        finally:
            srv.shutdown()
            srv.server_close()


if __name__ == "__main__":
    unittest.main()
