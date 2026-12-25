#!/usr/bin/env python3
"""对实际回环夹具执行协议自检，不启动业务应用或访问数据库。"""
import argparse
import base64
import json
from pathlib import Path
import threading
from urllib.error import HTTPError
from urllib.request import Request, urlopen
from http.server import ThreadingHTTPServer

from pilot_fixture import Fixture, sha


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", required=True)
    args = parser.parse_args()
    output = Path(args.output)
    state = Fixture(output)
    server = ThreadingHTTPServer(("127.0.0.1", 0), state.handler())
    worker = threading.Thread(target=server.serve_forever, daemon=True)
    worker.start()
    base = f"http://127.0.0.1:{server.server_port}"
    results = []

    def call(path, body=None, headers=None):
        request = Request(base + path, None if body is None else json.dumps(body).encode(), {"Content-Type": "application/json", **(headers or {})})
        try:
            response = urlopen(request, timeout=5)
        except HTTPError as error:
            response = error
        with response:
            raw = response.read()
            return response.code, response.headers, json.loads(raw) if response.headers.get("Content-Type") == "application/json" else raw

    def check(name, valid):
        results.append({"case": name, "status": "PASS" if valid else "FAIL"})
        (output / "fixture-selfcheck.json").write_text(json.dumps(results, ensure_ascii=False, indent=2) + "\n")
        assert valid, name

    try:
        _, _, catalog = call("/gims/rest/getProjectCodeAll?code=&type=1")
        check("same-name-distinct-project-codes", len(catalog["list"]) == 2 and catalog["list"][0]["projectName"] == catalog["list"][1]["projectName"] and catalog["list"][0]["code"] != catalog["list"][1]["code"])
        union = set()
        for stage in range(5):
            _, _, data = call("/gims/rest/getAttachmentCollection", {"code": "OV-A", "type": stage})
            union.update(path for row in data["list"] for path in row["file"])
            check("stage-" + str(stage), data["code"] == 200 and len(data["list"]) == 1)
        _, _, all_stages = call("/gims/rest/getAttachmentCollection", {"code": "OV-A", "type": None})
        check("all-stage-reconciliation-union", union == {path for row in all_stages["list"] for path in row["file"]})
        check("same-content-two-stage-originals", state.files["/gims/upload/OV-A/stage1/会议纪要.txt"] == state.files["/gims/upload/OV-A/stage3/会议纪要.txt"])
        check("same-content-different-project-originals", state.files["/gims/upload/OV-A/stage1/会议纪要.txt"] == state.files["/gims/upload/OV-B/stage0/会议纪要.txt"])
        _, _, first = call("/mims/rest/open/attachments/list", {"page": 1, "size": 20, "date": "1970-01-01 00:00:00"})
        _, _, second = call("/mims/rest/open/attachments/list", {"page": 2, "size": 20, "date": "1970-01-01 00:00:00"})
        _, _, third = call("/mims/rest/open/attachments/list", {"page": 3, "size": 20, "date": "1970-01-01 00:00:00"})
        check("mims-dwg-page-real-page-empty", all(item["fileName"].lower().endswith(".dwg") for item in first["data"]) and len(second["data"]) == 3 and third["data"] == [])
        _, _, pdf = call("/mims/rest/open/attachments/download/000102")
        _, _, png = call("/mims/rest/open/attachments/download/000103")
        check("real-pdf-png-materials", pdf.startswith(b"%PDF-") and png.startswith(b"\x89PNG\r\n"))
        status, headers, content = call("/gims/upload/global/policy-shared.txt?literal=a+b&encoded=%2B")
        second_status, _, reused = call("/gims/upload/global/policy-shared.txt?literal=a+b&encoded=%2B", headers={"If-None-Match": headers["ETag"]})
        check("etag-real-http-304", status == 200 and second_status == 304 and reused == b"" and sha(content) in headers["ETag"])
        _, _, embedding = call("/v1/embeddings", {"model": "fixture", "input": ["same", "same", "other"]})
        vectors = [row["embedding"] for row in embedding["data"]]
        check("embedding-protocol-deterministic", len(vectors[0]) == 16 and vectors[0] == vectors[1] and vectors[0] != vectors[2])
        image = "data:image/png;base64," + base64.b64encode(png).decode()
        _, _, report = call("/v1/chat/completions", {"model": "fixture", "stream": False, "messages": [{"role": "system", "content": "synthetic"}, {"role": "user", "content": [{"type": "image_url", "image_url": {"url": image}}]}]})
        text = report["choices"][0]["message"]["content"]
        check("vision-seven-chapter-fixture", all("## " + str(index) + ". " in text for index in range(1, 8)) and "MIMS_SPECULATION_NOT_INDEXED" in text and any(row.get("imageCount") == 1 for row in state.requests))
        call("/control", {"stageFailures": [2]})
        status, _, _ = call("/gims/rest/getAttachmentCollection", {"code": "OV-A", "type": 2})
        check("failure-injection-is-controllable", status == 503)
        call("/control", {"stageFailures": [], "globalTombstoneIds": [101]})
        _, _, policy = call("/gims/rest/getLoadDocData?type=POLICY_DOCUMENT")
        _, _, analysis = call("/gims/rest/getLoadDocData?type=ANALYSIS_MATERIAL")
        check("explicit-tombstone-keeps-other-alias", next(row for row in policy if row["id"] == 101)["isDeleted"] == 1 and analysis[0]["isDeleted"] == 0)
        call("/control", {"mimsScenario": "invalid"})
        _, _, page = call("/mims/rest/open/attachments/list", {"page": 1, "size": 20, "date": "1970-01-01 00:00:00"})
        check("independent-mims-edge-source", len(page["data"]) == 1 and page["data"][0]["id"] == "edge-invalid")
        for mode in ("length", "missing-stop"):
            call("/control", {"visionMode": mode})
            _, _, stream = call("/v1/chat/completions", {"model": "fixture", "stream": True, "messages": []})
            events = [json.loads(line[5:]) for line in stream.decode().splitlines() if line.startswith("data:") and "[DONE]" not in line]
            check("vision-wire-" + mode, events[-1]["choices"][0].get("finish_reason") == ("length" if mode == "length" else None))
        call("/control", {"agentToolMode": True})
        tools = [{"type": "function", "function": {"name": "search_knowledge"}}]
        _, _, stream = call("/v1/chat/completions", {"model": "fixture", "stream": True, "messages": [], "tools": tools})
        events = [json.loads(line[5:]) for line in stream.decode().splitlines() if line.startswith("data:") and "[DONE]" not in line]
        check("agent-search-tool-call", events[0]["choices"][0]["delta"]["tool_calls"][0]["function"]["name"] == "search_knowledge")
        _, _, stream = call("/v1/chat/completions", {"model": "fixture", "stream": True, "messages": [{"role": "tool", "content": "synthetic"}], "tools": tools})
        check("agent-search-tool-result-completes", b"PILOT_SEARCH_COMPLETE" in stream)
        print(json.dumps({"status": "PASS", "count": len(results), "applicationExecuted": False, "databaseAccessed": False}))
    finally:
        server.shutdown()
        server.server_close()
        worker.join(timeout=5)


if __name__ == "__main__":
    main()
