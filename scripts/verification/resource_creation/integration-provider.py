#!/usr/bin/env python3
"""只绑定回环地址的合成 OpenAI 协议提供者，不访问网络上的其他服务。"""
import json
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import sys
import threading
import time
import uuid

RUNTIME = Path(sys.argv[1])
SETTINGS = json.loads((RUNTIME / "settings.json").read_text())
CONTROL = {"mode": "text"}
LOCK = threading.Lock()


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *_args):
        pass

    def do_GET(self):
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(b'{"controlledProvider":true,"externalCalls":0}')

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers.get("Content-Length", "0"))))
        if self.path == "/control":
            with LOCK:
                CONTROL.clear()
                CONTROL.update(body)
            self.do_GET()
            return
        if self.path != "/v1/chat/completions":
            self.send_error(404)
            return
        with LOCK:
            control = dict(CONTROL)
        messages = body.get("messages", [])
        last_user = max((index for index, message in enumerate(messages) if message.get("role") == "user"), default=-1)
        already_called = any(message.get("role") == "tool" for message in messages[last_user + 1:])
        has_tools = bool(body.get("tools"))
        record = dict(at=time.time(), path=self.path, model=body.get("model"), mode=control.get("mode"),
                      hasTools=has_tools, hasToolChoice="tool_choice" in body,
                      toolNames=[tool.get("function", {}).get("name") for tool in body.get("tools", [])],
                      roles=[message.get("role") for message in messages], alreadyCalled=already_called,
                      hasToolHistory=any(message.get("tool_calls") or message.get("role") in ("tool", "function") for message in messages),
                      hasAttachments=any(isinstance(message.get("content"), list) for message in messages))
        with LOCK:
            with (RUNTIME / "provider-requests.jsonl").open("a") as output:
                output.write(json.dumps(record) + "\n")
        if has_tools and control.get("mode") == "reject":
            self.send_response(400)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(b'{"error":{"message":"tools not supported"}}')
            return
        if control.get("mode") == "hold":
            time.sleep(control.get("seconds", 45))
        reply_id = "controlled-" + str(uuid.uuid4())
        use_tool = has_tools and control.get("plan") and not already_called
        delta = {"role": "assistant"}
        if use_tool:
            delta["tool_calls"] = [{"index": 0, "id": "call-" + str(uuid.uuid4()), "type": "function", "function": {
                "name": "propose_resource_creation", "arguments": json.dumps(control["plan"], ensure_ascii=False)}}]
        else:
            delta["content"] = "受控本机协议夹具：提案需用户确认，未调用外部服务。"
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Cache-Control", "no-cache")
        self.end_headers()
        chunks = [dict(id=reply_id, object="chat.completion.chunk", created=1, model=body.get("model"),
                       choices=[dict(index=0, delta=delta, finish_reason=None)]),
                  dict(id=reply_id, object="chat.completion.chunk", created=1, model=body.get("model"),
                       choices=[dict(index=0, delta={}, finish_reason="tool_calls" if use_tool else "stop")],
                       usage=dict(prompt_tokens=7, completion_tokens=3, total_tokens=10))]
        try:
            for chunk in chunks:
                self.wfile.write(("data: " + json.dumps(chunk, ensure_ascii=False) + "\n\n").encode())
                self.wfile.flush()
            self.wfile.write(b"data: [DONE]\n\n")
            self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError):
            pass


ThreadingHTTPServer(("127.0.0.1", SETTINGS["providerPort"]), Handler).serve_forever()
