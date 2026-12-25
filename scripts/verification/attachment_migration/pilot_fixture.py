#!/usr/bin/env python3
"""附件迁移专用回环协议夹具；所有资料、身份和模型响应均为合成输入。"""
import argparse
import base64
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import math
from pathlib import Path
import re
import threading
import time
from urllib.parse import parse_qs, unquote, urlsplit


PROJECTS = [{"code": code, "projectName": "海外风电 A"} for code in ("OV-A", "OV-B")]
TITLES = ["图纸整体概览", "完整外观描述", "各视图及对应关系", "零部件与装配关系", "尺寸、标高与定位关系", "文字、表格与技术要求", "未确认信息与重建边界"]
REPORT = "\n\n".join(f"## {n}. {title}\n\n" + body for n, (title, body) in enumerate(zip(TITLES, [
    "【图面标注】合成管道图 DRAWING D-101。",
    "【图形可确认】图中有一段直管和两个法兰。",
    "【图形可确认】单一正视图。",
    "【图面标注】PIPE DN80。",
    "【图面标注】压力 P=2.5MPa，长度 L=1200mm。",
    "【图面标注】MIMS_DRAWING_FACT_25；图号 D-101。",
    "【推测】MIMS_SPECULATION_NOT_INDEXED，推测材质为钛合金，图面没有依据。",
]), 1))


def sha(data):
    return hashlib.sha256(data).hexdigest()


def synthetic_pdf():
    """有真实文字和矢量管线的一页 PDF，供实际 PDF 渲染分支读取。"""
    stream = b"BT /F1 24 Tf 70 720 Td (DRAWING D-101) Tj 0 -50 Td (PIPE DN80  P=2.5MPa) Tj 0 -50 Td (L=1200mm) Tj ET 3 w 100 430 m 500 430 l S 100 405 m 100 455 l S 500 405 m 500 455 l S"
    objects = [b"<< /Type /Catalog /Pages 2 0 R >>", b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
               b"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>",
               b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>", b"<< /Length " + str(len(stream)).encode() + b" >>\nstream\n" + stream + b"\nendstream"]
    data = bytearray(b"%PDF-1.4\n")
    offsets = [0]
    for index, body in enumerate(objects, 1):
        offsets.append(len(data))
        data.extend(str(index).encode() + b" 0 obj\n" + body + b"\nendobj\n")
    start = len(data)
    data.extend(b"xref\n0 6\n0000000000 65535 f \n" + b"".join(f"{offset:010} 00000 n \n".encode() for offset in offsets[1:]))
    data.extend(f"trailer\n<< /Size 6 /Root 1 0 R >>\nstartxref\n{start}\n%%EOF\n".encode())
    return bytes(data)


def synthetic_png():
    """用本机 Pillow 画可辨数字与管道；只在缺少 Pillow 时给出明确依赖错误。"""
    from PIL import Image, ImageDraw, ImageFont
    import io
    image = Image.new("RGB", (1280, 720), "white")
    draw = ImageDraw.Draw(image)
    font_path = "/System/Library/Fonts/Supplemental/Arial.ttf"
    font = ImageFont.truetype(font_path, 46) if Path(font_path).exists() else ImageFont.load_default(size=46)
    for y, text in [(70, "DRAWING D-101"), (160, "PIPE DN80  P=2.5MPa"), (250, "L=1200mm")]:
        draw.text((80, y), text, fill="black", font=font)
    draw.line([(120, 480), (1080, 480)], fill="black", width=10)
    for x in (120, 1080):
        draw.line([(x, 430), (x, 530)], fill="black", width=10)
    output = io.BytesIO()
    image.save(output, format="PNG")
    return output.getvalue()


def materials():
    shared = "OV-A_SHARED_STAGE_FACT：项目立项和投资决策的会议纪要原件相同。批准装机 80MW。\n".encode()
    files = {
        "/gims/upload/OV-A/stage0/初期研判.txt": "OV-A_EARLY_FACT：初期研判风速 7.1m/s。\n".encode(),
        "/gims/upload/OV-A/stage1/会议纪要.txt": shared,
        "/gims/upload/OV-A/stage2/前期工作.txt": "OV-A_PREWORK_FACT：地勘深度 20m。\n".encode(),
        "/gims/upload/OV-A/stage3/会议纪要.txt": shared,
        "/gims/upload/OV-A/stage4/备案材料.txt": "OV-A_FILING_FACT：备案编号 F-2026-11。\n".encode(),
        "/gims/upload/OV-B/stage0/会议纪要.txt": shared,
        "/gims/upload/OV-B/stage0/独有材料.txt": "OV-B_ONLY_FACT：此文件仅属于 OV-B，装机 160MW。\n".encode(),
        "/gims/upload/global/policy-shared.txt": "GLOBAL_SHARED_FACT：跨类别共同规范，设备间距 6m。\n".encode(),
        "/gims/upload/global/analysis-shared.txt": "GLOBAL_SHARED_FACT：跨类别共同规范，设备间距 6m。\n".encode(),
        "/gims/upload/global/policy-unique.txt": "GLOBAL_POLICY_FACT：监管要求按季度报告。\n".encode(),
        "/gims/upload/global/institution.txt": "GLOBAL_INSTITUTION_FACT：制度审批需两名复核人。\n".encode(),
        "/mims/rest/open/attachments/download/000101": "MIMS_TEXT_FACT：金属监督合成文本，壁厚 12mm。\n".encode(),
        "/mims/rest/open/attachments/download/000102": synthetic_pdf(),
        "/mims/rest/open/attachments/download/000103": synthetic_png(),
        "/mims/rest/open/attachments/download/edge-invalid": synthetic_png(),
        "/mims/rest/open/attachments/download/edge-length": synthetic_png(),
        "/mims/rest/open/attachments/download/edge-missing-stop": synthetic_png(),
    }
    return files


def embedding(value, dimensions=16):
    # 确定性模型只验证协议和实际向量链路；报告不能把它称作真实语义模型。
    text = str(value)
    vector = [0.0] * dimensions
    for word in re.findall(r"[\w]+", text.lower()):
        digest = hashlib.sha256(word.encode()).digest()
        vector[int.from_bytes(digest[:2], "big") % dimensions] += 1.0
    norm = math.sqrt(sum(part * part for part in vector)) or 1.0
    return [part / norm for part in vector]


class Fixture:
    def __init__(self, output):
        self.output = Path(output)
        self.output.mkdir(parents=True, exist_ok=True)
        self.files = materials()
        self.lock = threading.Lock()
        self.requests = []
        self.control = {"stageFailures": [], "missingCodeStages": [], "mimsFailPage": 0, "downloadErrors": [], "visionMode": "facts", "globalWithdrawIds": [], "globalTombstoneIds": [], "projectVersion": 1,
                        "mimsScenario": "default", "agentToolMode": False, "agentToolQuery": "OV-B_ONLY_FACT"}

    def record(self, record):
        with self.lock:
            self.requests.append(record)
            with (self.output / "fixture-requests.jsonl").open("a") as stream:
                stream.write(json.dumps(record, ensure_ascii=False) + "\n")

    def handler(self):
        state = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *_args):
                pass

            def send(self, value, status=200, mime="application/json", headers=None):
                payload = value if isinstance(value, bytes) else json.dumps(value, ensure_ascii=False).encode()
                self.send_response(status)
                self.send_header("Content-Type", mime)
                self.send_header("Content-Length", str(len(payload)))
                for name, value in (headers or {}).items():
                    self.send_header(name, value)
                self.end_headers()
                self.wfile.write(payload)

            def do_GET(self):
                parts = urlsplit(self.path)
                path = unquote(parts.path)
                if path == "/health":
                    return self.send({"fixture": True, "externalCalls": 0, "materialCount": len(state.files)})
                if path == "/requests":
                    with state.lock:
                        return self.send(list(state.requests))
                if path == "/gims/rest/getProjectCodeAll":
                    query = parse_qs(parts.query, keep_blank_values=True)
                    selected = query.get("code", [""])[0].split(",")
                    values = PROJECTS if selected == [""] else [p for p in PROJECTS if p["code"] in selected]
                    state.record({"method": "GET", "path": path, "query": query, "status": 200})
                    return self.send({"code": 200, "msg": "合成国外项目", "list": values})
                if path == "/gims/rest/getLoadDocData":
                    kind = parse_qs(parts.query).get("type", [""])[0]
                    rows = {"POLICY_DOCUMENT": [(101, "policy-shared.txt"), (102, "policy-unique.txt")],
                            "ANALYSIS_MATERIAL": [(201, "analysis-shared.txt")],
                            "INSTITUTIONAL_DOCUMENT": [(301, "institution.txt")]}.get(kind, [])
                    docs = [{"id": key, "fileName": name, "fileUrl": f"/gims/upload/global/{name}?literal=a+b&encoded=%2B&中文=样本", "updatedAt": "2026-11-22T00:00:00Z", "version": "1", "isDeleted": 1 if key in state.control["globalTombstoneIds"] else 0}
                            for key, name in rows if key not in state.control["globalWithdrawIds"]]
                    state.record({"method": "GET", "path": path, "kind": kind, "count": len(docs), "status": 200})
                    return self.send(docs)
                if path in state.files or path.startswith("/mims/rest/open/attachments/download/"):
                    if path in state.control["downloadErrors"]:
                        state.record({"method": "GET", "path": path, "status": 503})
                        return self.send({"error": "合成下载失败"}, 503)
                    if path not in state.files:
                        state.record({"method": "GET", "path": path, "status": 404, "unexpectedDownload": True})
                        return self.send({"error": "不应下载 DWG 或未知附件"}, 404)
                    content = state.files[path]
                    if state.control["projectVersion"] > 1 and "/OV-A/stage3/" in path:
                        content += f"OV-A_CHANGED_FACT：修订 {state.control['projectVersion']}。\n".encode()
                    etag = '"' + sha(content) + '"'
                    status = 304 if self.headers.get("If-None-Match") == etag else 200
                    state.record({"method": "GET", "path": path, "rawQuery": parts.query, "conditional": bool(self.headers.get("If-None-Match")), "status": status, "sha256": sha(content), "bytes": len(content)})
                    mime = "application/pdf" if content.startswith(b"%PDF") else "image/png" if content.startswith(b"\x89PNG") else "text/plain; charset=utf-8"
                    return self.send(b"" if status == 304 else content, status, mime, {"ETag": etag})
                self.send({"error": "unimplemented fixture route", "path": path}, 404)

            def do_POST(self):
                body = json.loads(self.rfile.read(int(self.headers.get("Content-Length", "0"))) or b"{}")
                path = urlsplit(self.path).path
                if path == "/control":
                    unknown = set(body) - set(state.control)
                    if unknown:
                        return self.send({"error": "unknown control", "fields": sorted(unknown)}, 400)
                    state.control.update(body)
                    return self.send(state.control)
                if path == "/gims/rest/getPermissionLogic":
                    allowed = [] if body.get("userName") == "pilot_outsider" else ["OV-A", "OV-B"]
                    state.record({"method": "POST", "path": path, "userName": body.get("userName"), "enumItem": body.get("enumItem"), "status": 200})
                    return self.send({"code": 200, "msg": "合成项目授权", "result": json.dumps(allowed)})
                if path == "/gims/rest/getAttachmentCollection":
                    code, stage = body.get("code"), body.get("type")
                    status = 503 if stage in state.control["stageFailures"] else 200
                    state.record({"method": "POST", "path": path, "project": code, "stage": stage, "explicitType": "type" in body, "receivedBody": body, "status": status})
                    if status != 200:
                        return self.send({"error": "合成阶段失败"}, status)
                    stages = range(5) if stage is None else [stage]
                    rows = []
                    for current in stages:
                        for key in state.files:
                            if key.startswith(f"/gims/upload/{code}/stage{current}/"):
                                rows.append({"code": code, "name": f"建设单位－材料类别－材料{current}", "file": [key.removeprefix("/gims")], "updateAt": "2026-11-22T00:00:00Z"})
                    result = {"code": 200, "msg": "暂未上传" if stage == 3 else "success", "list": rows}
                    if stage in state.control["missingCodeStages"]:
                        result.pop("code")
                    return self.send(result)
                if path == "/mims/rest/open/attachments/list":
                    page = body.get("page", 1)
                    state.record({"method": "POST", "path": path, "page": page, "size": body.get("size"), "date": body.get("date"), "status": 200})
                    if page == state.control["mimsFailPage"]:
                        return self.send({"code": "503", "msg": "合成清单失败", "data": None})
                    files = {1: [("000001", "跳过一.DWG"), ("000002", "跳过二.dWg")],
                             2: [("000101", "金属文本.txt"), ("000102", "图纸 D-101.pdf"), ("000103", "图纸 D-101.png")]}.get(page, [])
                    if state.control["mimsScenario"] != "default":
                        scenario = state.control["mimsScenario"]
                        files = [("edge-" + scenario, "独立分支-" + scenario + ".png")] if page == 1 else []
                    return self.send({"code": "200", "msg": "success", "data": [{"id": key, "fileName": name, "fileType": name.rsplit(".", 1)[-1], "remark": "合成验收材料", "createdBy": "pilot", "createdByName": "试点", "createdTime": "2026-11-21 08:00:00"} for key, name in files]})
                if path == "/userhub/rest/selectPageQuery":
                    people = [{"userId": "pilot-reader", "userName": "pilot_reader", "displayName": "附件试点普通员工", "departmentIds": "pilot-org", "state": "1"},
                              {"userId": "pilot-outsider", "userName": "pilot_outsider", "displayName": "附件试点未获包员工", "departmentIds": "pilot-org", "state": "1"}]
                    for key in ("userId", "userName"):
                        if body.get(key):
                            people = [person for person in people if person[key] == body[key]]
                    state.record({"method": "POST", "path": path, "count": len(people), "status": 200})
                    return self.send({"success": True, "code": 200, "data": people, "total": len(people)})
                if path == "/userhub/rest/queryDepartment":
                    return self.send([{"id": "pilot-org", "name": "附件迁移合成试点组织", "parentId": "", "state": "1", "level": 1, "isLeaf": 1, "deleted": 0}])
                if path == "/v1/embeddings":
                    inputs = body.get("input", [])
                    inputs = inputs if isinstance(inputs, list) else [inputs]
                    dimensions = body.get("dimensions") or 16
                    state.record({"method": "POST", "path": path, "model": body.get("model"), "inputCount": len(inputs), "dimensions": dimensions, "status": 200, "syntheticModel": True})
                    return self.send({"object": "list", "model": body.get("model"), "data": [{"object": "embedding", "index": i, "embedding": embedding(value, dimensions)} for i, value in enumerate(inputs)], "usage": {"prompt_tokens": 10, "total_tokens": 10}})
                if path == "/v1/chat/completions":
                    messages = body.get("messages", [])
                    if state.control["agentToolMode"] and body.get("tools"):
                        names = [tool.get("function", {}).get("name") for tool in body["tools"]]
                        results = [message for message in messages if message.get("role") == "tool"]
                        call_tool = "search_knowledge" in names and not results
                        state.record({"method": "POST", "path": path, "model": body.get("model"), "agentToolMode": True, "toolNames": names, "toolResults": results, "status": 200, "syntheticModel": True})
                        delta = {"role": "assistant"}
                        if call_tool:
                            delta["tool_calls"] = [{"index": 0, "id": "pilot-knowledge-call", "type": "function", "function": {"name": "search_knowledge", "arguments": json.dumps({"query": state.control["agentToolQuery"], "topK": 20})}}]
                        else:
                            delta["content"] = "PILOT_SEARCH_COMPLETE"
                        finish = "tool_calls" if call_tool else "stop"
                        chunks = [{"id": "pilot-agent", "object": "chat.completion.chunk", "created": 1, "model": body.get("model"), "choices": [{"index": 0, "delta": delta, "finish_reason": None}]},
                                  {"id": "pilot-agent", "object": "chat.completion.chunk", "created": 1, "model": body.get("model"), "choices": [{"index": 0, "delta": {}, "finish_reason": finish}], "usage": {"prompt_tokens": 20, "completion_tokens": 10, "total_tokens": 30}}]
                        return self.send(("".join("data: " + json.dumps(chunk, ensure_ascii=False) + "\n\n" for chunk in chunks) + "data: [DONE]\n\n").encode(), mime="text/event-stream")
                    images = [part.get("image_url", {}).get("url", "") for message in messages if isinstance(message.get("content"), list) for part in message["content"] if part.get("type") == "image_url"]
                    systems = [message.get("content", "") for message in messages if message.get("role") == "system"]
                    state.record({"method": "POST", "path": path, "model": body.get("model"), "imageCount": len(images), "imageHashes": [sha(base64.b64decode(url.split(",", 1)[1])) for url in images if url.startswith("data:")], "systemHashes": [sha(value.encode()) for value in systems if isinstance(value, str)], "maxTokens": body.get("max_tokens"), "status": 200, "syntheticModel": True})
                    mode = state.control["visionMode"]
                    report = "[空白页]" if mode == "blank" else "## 1. 不完整报告" if mode == "invalid" else REPORT
                    identity = f"pilot-{time.time_ns()}"
                    if not body.get("stream"):
                        return self.send({"id": identity, "object": "chat.completion", "model": body.get("model"), "choices": [{"index": 0, "message": {"role": "assistant", "content": report}, "finish_reason": "stop"}], "usage": {"prompt_tokens": 20, "completion_tokens": 100, "total_tokens": 120}})
                    chunks = [{"id": identity, "object": "chat.completion.chunk", "created": 1, "model": body.get("model"), "choices": [{"index": 0, "delta": {"role": "assistant", "content": report}, "finish_reason": None}]},
                              {"id": identity, "object": "chat.completion.chunk", "created": 1, "model": body.get("model"), "choices": [{"index": 0, "delta": {}, "finish_reason": "stop"}], "usage": {"prompt_tokens": 20, "completion_tokens": 100, "total_tokens": 120}}]
                    if mode == "length":
                        chunks[-1]["choices"][0]["finish_reason"] = "length"
                    elif mode == "missing-stop":
                        chunks[-1]["choices"][0].pop("finish_reason")
                    return self.send(("".join("data: " + json.dumps(chunk, ensure_ascii=False) + "\n\n" for chunk in chunks) + "data: [DONE]\n\n").encode(), mime="text/event-stream")
                self.send({"error": "unimplemented fixture route", "path": path}, 404)

        return Handler


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", required=True)
    parser.add_argument("--port", type=int, default=0)
    args = parser.parse_args()
    state = Fixture(args.output)
    server = ThreadingHTTPServer(("127.0.0.1", args.port), state.handler())
    ready = {"fixtureUrl": f"http://127.0.0.1:{server.server_port}", "pid": __import__("os").getpid(), "synthetic": True}
    (state.output / "fixture-ready.json").write_text(json.dumps(ready) + "\n")
    print(json.dumps(ready), flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
