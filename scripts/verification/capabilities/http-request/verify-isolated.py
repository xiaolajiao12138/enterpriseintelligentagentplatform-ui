#!/usr/bin/env python3
"""HTTP 请求真实平台隔离验收：仅合成数据、自有回环服务和新的 PostgreSQL 9.2。

prepare 创建独立空库并应用正常基线；start 应用 017、018 后启动隔离服务；verify 和
verify-creation 分别验收 HTTP 能力和默认聊天创建流程。PID、端口及精确命令均在证据目录。不会构建、
读取项目私有配置、访问真实模型或业务系统，也不会清理其他任务的资源。
"""
import argparse
import base64
from datetime import datetime, timedelta, timezone
import hashlib
from http.cookiejar import CookieJar
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import socket
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

ROOT = Path(__file__).resolve().parents[4]
TERMINAL = {"COMPLETED", "SUCCEEDED", "FAILED", "CANCELLED", "INTERRUPTED", "UNKNOWN"}


def write_json(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n")
    path.chmod(0o600)


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def run(out, label, command, input_text=None, check=True):
    completed = subprocess.run(command, input=input_text, capture_output=True, text=True, timeout=120)
    (out / (label + ".log")).write_text(completed.stdout + completed.stderr)
    (out / (label + ".log")).chmod(0o600)
    with (out / "commands.jsonl").open("a") as log:
        log.write(json.dumps(dict(at=datetime.now(timezone.utc).isoformat(), cwd=str(ROOT),
                                  command=command, exitCode=completed.returncode, log=label + ".log")) + "\n")
    if check and completed.returncode:
        raise RuntimeError(f"{label} exited {completed.returncode}; see {out / (label + '.log')}")
    return completed


def sql(out, settings, label, statement):
    return run(out, label, ["docker", "exec", "-i", settings["container"], "psql", "-X", "-qAt",
                           "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", "postgres"], statement).stdout.strip()


def allocate_ports(count):
    sockets = []
    try:
        for _ in range(count):
            connection = socket.socket()
            connection.bind(("127.0.0.1", 0))
            sockets.append(connection)
        return [connection.getsockname()[1] for connection in sockets]
    finally:
        for connection in sockets:
            connection.close()


def prepare(out):
    if (out / "settings.json").exists():
        raise RuntimeError("证据目录已初始化；请用新的目录，不覆盖旧环境")
    out.mkdir(parents=True, exist_ok=True)
    out.chmod(0o700)
    ports = allocate_ports(3)
    settings = dict(container="http-request-isolated-" + secrets.token_hex(6), backendPort=ports[0],
                    frontendPort=ports[1], fixturePort=ports[2], host="127.0.0.1", image="postgres:9.2",
                    scope="synthetic loopback only; no real upstream/model; preserve owned services")
    write_json(out / "settings.json", settings)
    run(out, "image", ["docker", "image", "inspect", settings["image"], "--format", "{{.Id}} {{.Architecture}}"])
    env_path = out / "postgres.env"
    env_path.write_text("POSTGRES_PASSWORD=" + secrets.token_urlsafe(30) + "\n")
    env_path.chmod(0o600)
    result = run(out, "container-create", ["docker", "run", "--detach", "--name", settings["container"],
                  "--label", "codex.task=http-request-isolated", "--publish", "127.0.0.1::5432",
                  "--env-file", str(env_path), settings["image"]])
    settings["containerId"] = result.stdout.strip()
    settings["dbPort"] = int(run(out, "container-port", ["docker", "port", settings["container"], "5432/tcp"]).stdout.strip().rsplit(":", 1)[1])
    write_json(out / "settings.json", settings)
    run(out, "container-bindings", ["docker", "inspect", settings["container"], "--format", "{{json .NetworkSettings.Ports}} {{json .Mounts}}"])
    for _ in range(90):
        # 镜像初始化会先启动临时 PostgreSQL，正式进程接管后再跑事务脚本。
        process = run(out, "database-main-process", ["docker", "exec", settings["container"],
                      "cat", "/proc/1/comm"], check=False)
        if process.returncode or process.stdout.strip() != "postgres":
            time.sleep(0.5)
            continue
        ready = run(out, "database-ready", ["docker", "exec", settings["container"], "psql", "-X", "-U", "postgres", "-d", "postgres", "-Atqc", "SELECT 1"], check=False)
        if ready.returncode == 0:
            break
        time.sleep(0.5)
    else:
        raise RuntimeError("任务自有 PostgreSQL 未就绪")
    empty = sql(out, settings, "database-empty-precheck", "SELECT count(*) FROM information_schema.tables WHERE table_schema NOT IN ('pg_catalog','information_schema');")
    assert empty == "0", "必须从空数据库开始"
    baseline = [ROOT / "db/newplatform_ddl.sql", ROOT / "db/newplatform_runtime_dml.sql"]
    sql(out, settings, "schema-create", "CREATE ROLE misdb_gims; CREATE SCHEMA newplatform;")
    for path in baseline:
        sql(out, settings, path.stem, path.read_text())
    write_json(out / "database-manifest.json", [{"file": str(path.relative_to(ROOT)), "sha256": digest(path)} for path in baseline])
    password = env_path.read_text().strip().split("=", 1)[1]
    local = out / "application-local.yml"
    local.write_text(f"""server:
  address: 127.0.0.1
  port: {settings['backendPort']}
spring:
  datasource:
    url: jdbc:postgresql://127.0.0.1:{settings['dbPort']}/postgres?currentSchema=newplatform
    username: postgres
    password: {password}
platform:
  identity-mode: simulated
  runtime-directory: {out / 'runtime'}
  http-requests:
    allowed-origins: http://127.0.0.1:{settings['fixturePort']}
  credentials:
    encryption-key: {base64.b64encode(secrets.token_bytes(32)).decode()}
  userhub:
    base-url:
    department-sync-cron: "-"
  mims:
    base-url: http://127.0.0.1:{settings['fixturePort']}/not-mims
  memory:
    qdrant-url: http://127.0.0.1:{settings['fixturePort']}/not-qdrant
  knowledge:
    qdrant-url: http://127.0.0.1:{settings['fixturePort']}/not-qdrant
agent:
  external-api:
    base-url: http://127.0.0.1:{settings['fixturePort']}/not-investment
""")
    local.chmod(0o600)
    print(json.dumps({"phase": "prepared", **settings, "localConfig": str(local)}, ensure_ascii=False))


def clean_environment():
    return {key: value for key, value in os.environ.items() if key in {"PATH", "HOME", "TMPDIR", "LANG", "LC_ALL"}}


def start_process(out, name, command):
    log = (out / (name + ".log")).open("a")
    os.chmod(log.name, 0o600)
    child = subprocess.Popen(command, cwd=out, env=clean_environment(), stdin=subprocess.DEVNULL,
                             stdout=log, stderr=subprocess.STDOUT, start_new_session=True)
    log.close()
    processes_path = out / "processes.json"
    processes = json.loads(processes_path.read_text()) if processes_path.exists() else {}
    processes[name] = dict(pid=child.pid, command=command, cwd=str(out))
    write_json(processes_path, processes)
    return child


def wait_http(url, child=None):
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    for _ in range(180):
        if child and child.poll() is not None:
            raise RuntimeError(f"任务进程提前退出：{child.pid}={child.returncode}")
        try:
            with opener.open(url, timeout=2) as response:
                if response.status == 200:
                    return
        except (OSError, urllib.error.URLError):
            time.sleep(0.5)
    raise RuntimeError("服务未就绪：" + url)


def start(out, jar, web, extra_config=None):
    settings = json.loads((out / "settings.json").read_text())
    processes = json.loads((out / "processes.json").read_text()) if (out / "processes.json").exists() else {}
    if "application" in processes:
        raise RuntimeError("此环境已有应用进程登记，禁止重复启动")
    migration = ROOT / "db/017_http_request_resources.sql"
    if not migration.exists():
        candidates = sorted((ROOT / "db").glob("017*.sql"))
        if len(candidates) != 1:
            raise RuntimeError("017 迁移尚未明确就绪")
        migration = candidates[0]
    manifest = json.loads((out / "database-manifest.json").read_text())
    for row in manifest:
        if digest(ROOT / row["file"]) != row["sha256"]:
            raise RuntimeError("初始化后基线已变化，须由主代理确认新的空库方案")
    for path in (migration, ROOT / "db/018_conversational_http_request.sql"):
        if not any(row["file"] == str(path.relative_to(ROOT)) for row in manifest):
            sql(out, settings, "migration-" + path.stem, path.read_text())
            manifest.append({"file": str(path.relative_to(ROOT)), "sha256": digest(path)})
            write_json(out / "database-manifest.json", manifest)
    jar = jar.resolve()
    web = web.resolve()
    target = out / "newplatform-server.jar"
    shutil.copy2(jar, target)
    if not (out / "web").exists():
        shutil.copytree(web, out / "web")
    write_json(out / "artifact.json", dict(sourceJar=str(jar), sha256=digest(target), sourceWeb=str(web),
                                           gitHead=run(out, "git-head", ["git", "-C", str(ROOT), "rev-parse", "HEAD"]).stdout.strip()))
    java_home = run(out, "jdk-home", ["/usr/libexec/java_home", "-v", "21"]).stdout.strip()
    run(out, "jdk-version", [java_home + "/bin/java", "-version"])
    fixture_child = None if "fixture" in processes else start_process(out, "fixture", [sys.executable, str(Path(__file__).resolve()), "fixture", "--out", str(out)])
    wait_http(f"http://127.0.0.1:{settings['fixturePort']}/health", fixture_child)
    command = [java_home + "/bin/java", "-jar", str(target),
               "--spring.config.location=file:" + str(out / "application-local.yml")]
    if extra_config:
        extra_config = extra_config.resolve()
        if not extra_config.is_file() or extra_config.stat().st_mode & 0o777 != 0o600:
            raise RuntimeError("附加本地 YAML 必须存在且权限为0600；脚本只转交路径，不读取内容")
        command.append("--spring.config.additional-location=file:" + str(extra_config))
    backend = start_process(out, "application", command)
    wait_http(f"http://127.0.0.1:{settings['backendPort']}/api/health", backend)
    # 应用按正常行为创建每日内置计划；本验收保留后台，专门停用自有库中的两条任务。
    # 不改变生产默认值，避免本任务在下一日01:00自行执行非验收操作。
    sql(out, settings, "isolation-disable-builtin-schedules", "UPDATE newplatform.auto_schedule SET enabled=FALSE WHERE target_type='HTTP' AND system_managed=TRUE AND id IN ('system-investment-attachments','system-metal-attachments');")
    frontend = out / "frontend.mjs"
    frontend.write_text('''import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
const [port, backend, root] = process.argv.slice(2);
const types = {'.html':'text/html','.js':'text/javascript','.css':'text/css','.svg':'image/svg+xml','.json':'application/json','.png':'image/png','.ico':'image/x-icon'};
http.createServer((req,res)=>{
  if (/^\\/api(?:\\/|$)/.test(req.url)) {
    const upstream=http.request({hostname:'127.0.0.1',port:backend,path:req.url,method:req.method,headers:req.headers},r=>{res.writeHead(r.statusCode,r.headers);r.pipe(res)});
    upstream.on('error',()=>{res.writeHead(502);res.end('fixture proxy unavailable')});req.pipe(upstream);return;
  }
  const relative=decodeURIComponent(req.url.split('?')[0]);
  let file=path.resolve(root,'.'+relative);
  if (!file.startsWith(root+path.sep) && file!==root) {res.writeHead(403);res.end();return}
  if (!fs.existsSync(file) || fs.statSync(file).isDirectory()) file=path.join(root,'index.html');
  res.setHeader('Content-Type',types[path.extname(file)]||'application/octet-stream');fs.createReadStream(file).pipe(res);
}).listen(Number(port),'127.0.0.1');
''')
    ui = start_process(out, "frontend", ["node", str(frontend), str(settings["frontendPort"]), str(settings["backendPort"]), str(out / "web")])
    wait_http(f"http://127.0.0.1:{settings['frontendPort']}/", ui)
    sql(out, settings, "database-postcheck", "SELECT version(); SELECT count(*) FROM information_schema.tables WHERE table_schema='newplatform';")
    print(json.dumps(dict(phase="ready", backend=f"http://127.0.0.1:{settings['backendPort']}", frontend=f"http://127.0.0.1:{settings['frontendPort']}")))


def fixture(out):
    settings = json.loads((out / "settings.json").read_text())
    lock = threading.Lock()
    control = {}

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *_args):
            pass

        def reply(self, body, status=200):
            payload = json.dumps(body, ensure_ascii=False).encode()
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

        def do_GET(self):
            self.reply({"syntheticFixture": True, "externalCalls": 0})

        def do_POST(self):
            payload = json.loads(self.rfile.read(int(self.headers.get("Content-Length", "0"))) or "{}")
            if self.path == "/control":
                # 上级可为另一条验收路径切换工具和参数；只放内存，不记录请求正文。
                with lock:
                    control.clear()
                    control.update(payload)
                self.reply({"configured": True})
                return
            if self.path == "/synthetic/projects":
                exact = payload == {"enumItem": "0", "userName": "fixture-user"}
                authenticated = self.headers.get("X-Synthetic-Auth") == "fixture-header-value"
                caller_matched = self.headers.get_all("x-agentPlatform-user") == ["star"]
                record = dict(at=time.time(), path=self.path, method=self.command, argumentsMatched=exact,
                              syntheticArguments=payload.get("enumItem") == "0" and payload.get("userName") in {"fixture-user", "fixture-rejected"},
                              callerMatched=caller_matched,
                              syntheticCredentialMatched=authenticated, traceId=self.headers.get("X-Trace-Id"),
                              requestId=self.headers.get("X-Request-Id"))
                with lock, (out / "upstream-events.jsonl").open("a") as log:
                    log.write(json.dumps(record) + "\n")
                self.reply({"code": 200 if exact and authenticated and caller_matched else 403,
                            "result": json.dumps(["SYNTHETIC-PROJECT-A", "SYNTHETIC-PROJECT-B"])})
                return
            if self.path != "/v1/chat/completions":
                self.reply({"syntheticFixture": True, "error": "unsupported fixture path"}, 404)
                return
            messages = payload.get("messages", [])
            last_user = max((i for i, item in enumerate(messages) if item.get("role") == "user"), default=-1)
            turn_results = [item for item in messages[last_user + 1:] if item.get("role") in {"tool", "function"}]
            already_called = bool(turn_results)
            tools = payload.get("tools", [])
            names = [tool.get("function", {}).get("name") for tool in tools]
            with lock:
                configured = dict(control)
            wanted = configured.get("toolName")
            selected = wanted if wanted in names else next((name for name in names if name.startswith("cap_")), None)
            use_tool = bool(selected) and not already_called
            arguments = configured.get("arguments", {"enumItem": "0", "userName": "fixture-user"})
            answer = "本地受控协议夹具已完成工具调用；业务结果以工具响应为准。"
            if "sequence" in configured and payload.get("model") == "creation-fixture":
                step = configured["sequence"][min(len(turn_results), len(configured["sequence"]) - 1)]
                selected, arguments = step.get("tool"), dict(step.get("arguments", {}))
                expected = step.get("previousContent", "")
                previous = str(turn_results[-1].get("content", "")) if turn_results else ""
                ready = expected in previous
                if selected == "load_skill_through_path":
                    messages_text = " ".join(str(item.get("content", "")) for item in messages if item.get("role") == "system")
                    skill = re.search(r"<skill-id>(resource-creation[^<]*)</skill-id>", messages_text)
                    ready = ready and skill is not None
                    if skill:
                        arguments["skillId"] = skill.group(1)
                use_tool = selected in names and ready
                answer = step.get("answer", "合成模型未找到本步骤所需的工具或指引") if ready else "合成模型未收到指引或工具回执"
            with lock, (out / "model-events.jsonl").open("a") as log:
                log.write(json.dumps(dict(at=time.time(), path=self.path, model=payload.get("model"), toolNames=names,
                                          toolCalled=use_tool, hasToolResult=already_called)) + "\n")
            delta = {"role": "assistant"}
            if use_tool:
                delta["tool_calls"] = [dict(index=0, id="call-" + str(uuid.uuid4()), type="function",
                    function=dict(name=selected, arguments=json.dumps(arguments)))]
            else:
                delta["content"] = answer
            reply_id = "fixture-" + str(uuid.uuid4())
            if payload.get("stream", False):
                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream")
                self.end_headers()
                chunks = [dict(id=reply_id, object="chat.completion.chunk", created=1, model=payload.get("model"), choices=[dict(index=0, delta=delta, finish_reason=None)]),
                          dict(id=reply_id, object="chat.completion.chunk", created=1, model=payload.get("model"), choices=[dict(index=0, delta={}, finish_reason="tool_calls" if use_tool else "stop")], usage=dict(prompt_tokens=7, completion_tokens=3, total_tokens=10))]
                for chunk in chunks:
                    self.wfile.write(("data: " + json.dumps(chunk, ensure_ascii=False) + "\n\n").encode())
                    self.wfile.flush()
                self.wfile.write(b"data: [DONE]\n\n")
            else:
                self.reply(dict(id=reply_id, object="chat.completion", created=1, model=payload.get("model"),
                                choices=[dict(index=0, message=delta, finish_reason="tool_calls" if use_tool else "stop")],
                                usage=dict(prompt_tokens=7, completion_tokens=3, total_tokens=10)))

    ThreadingHTTPServer(("127.0.0.1", settings["fixturePort"]), Handler).serve_forever()


class Client:
    def __init__(self, out, settings):
        self.out = out
        self.base = f"http://127.0.0.1:{settings['backendPort']}/api"
        self.opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), urllib.request.HTTPCookieProcessor(CookieJar()))

    def request(self, method, path, body=None, expected=200, stream=False, stop_on_interaction=False):
        payload = None if body is None else json.dumps(body, ensure_ascii=False).encode()
        request_id = "synthetic-http-" + secrets.token_hex(8)
        req = urllib.request.Request(self.base + path, data=payload, method=method,
              headers={"Content-Type": "application/json", "Accept": "text/event-stream" if stream else "application/json", "X-Request-Id": request_id})
        started = time.monotonic()
        try:
            response = self.opener.open(req, timeout=60)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            status = response.code
            trace_id = response.headers.get("X-Request-Id", request_id)
            if stream and status == 200:
                value = []
                for line in response:
                    if not line.startswith(b"data:") or line[5:].strip() == b"[DONE]":
                        continue
                    event = json.loads(line[5:])
                    value.append(event)
                    if stop_on_interaction and event.get("name") == "platform.interaction":
                        break
            else:
                raw = response.read()
                value = json.loads(raw) if raw else None
        with (self.out / "http-events.jsonl").open("a") as log:
            log.write(json.dumps(dict(method=method, path=path, status=status, expected=expected, traceId=trace_id,
                                      elapsedMs=round((time.monotonic() - started) * 1000))) + "\n")
        if status != expected:
            raise AssertionError(f"{method} {path}: expected {expected}, actual {status}: {value}")
        return value


def verify(out):
    settings = json.loads((out / "settings.json").read_text())
    attempt = out / ("attempt-" + datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S%fZ"))
    attempt.mkdir(mode=0o700)
    client = Client(attempt, settings)
    results = []

    def checked(name, condition, **details):
        results.append(dict(case=name, status="PASS" if condition else "FAIL", **details))
        write_json(attempt / "results.json", results)
        if not condition:
            raise AssertionError(name + ": " + json.dumps(details, ensure_ascii=False))

    def create(resource_type, name, config, bindings=None):
        body = dict(type=resource_type, name=name, description="仅本任务合成回环验收", config=config)
        if bindings:
            body["explicitBindings"] = bindings
        return client.request("POST", "/resources", body)

    def publish(resource):
        return client.request("POST", f"/resources/{resource['id']}/publish", {})

    def line_count(name):
        path = out / name
        return len(path.read_text().splitlines()) if path.exists() else 0

    def await_trigger(schedule_id, trigger_id=None, manual=None):
        latest = []
        for _ in range(120):
            latest = client.request("GET", f"/schedules/{schedule_id}/triggers")
            candidate = next((item for item in latest if (trigger_id is None or item["id"] == trigger_id)
                              and (manual is None or item.get("manual") is manual)
                              and item.get("status") in TERMINAL), None)
            if candidate:
                return candidate
            time.sleep(0.5)
        raise AssertionError("计划未进入终态：" + json.dumps(latest, ensure_ascii=False))

    def json_contains(value, key, expected):
        if isinstance(value, dict):
            return value.get(key) == expected or any(json_contains(item, key, expected) for item in value.values())
        if isinstance(value, list):
            return any(json_contains(item, key, expected) for item in value)
        return False

    try:
        health = client.request("GET", "/health")
        checked("real-application-health", health.get("status") == "UP" and health.get("schema") == "newplatform")
        actor = client.request("POST", "/auth/login", {"userName": "star", "password": "staragent"})
        checked("synthetic-local-admin-login", actor.get("platformAdmin") is True)
        arguments = {"enumItem": "0", "userName": "fixture-user"}
        schema = dict(type="object", properties={"enumItem": dict(type="string", enum=["0"], default="0"),
                     "userName": dict(type="string", default="fixture-user")}, required=["enumItem", "userName"], additionalProperties=False)
        config = dict(method="POST", readOnly=True, bodyEncoding="JSON", responseType="JSON",
                      url=f"http://127.0.0.1:{settings['fixturePort']}/synthetic/projects", timeoutSeconds=5,
                      headers={"X-AgentPlatform-User": "fixture-static-value"},
                      inputSchema=schema, parameterMapping={name: dict(name=name, **{"in": "body"}) for name in arguments},
                      outputMapping={"projects": "/result"}, outputSchema=dict(type="object", properties={"projects": {"type": "string"}}, required=["projects"]),
                      successCondition=dict(pointer="/code", equals=200), authMode="HEADERS")
        capability = create("HTTP_REQUEST", "合成项目查询 HTTP 请求", config)
        capability_id = capability["id"]
        credential = client.request("PUT", f"/http-requests/{capability_id}/credentials", {"headers": {
            "X-Synthetic-Auth": "fixture-header-value", "X-AGENTPLATFORM-USER": "fixture-credential-value"}})
        write_json(attempt / "credential-receipt.json", {"resourceId": capability_id, "saved": credential})
        before_upstream = line_count("upstream-events.jsonl")
        preview = client.request("POST", f"/http-requests/{capability_id}/preview", {"arguments": arguments})
        caller_values = [value for name, value in preview["headers"].items() if name.lower() == "x-agentplatform-user"]
        checked("preview-shows-current-account-without-sending", caller_values == ["star"]
                and line_count("upstream-events.jsonl") == before_upstream)
        test = client.request("POST", f"/http-requests/{capability_id}/test", {"arguments": arguments})
        projects = json.dumps(["SYNTHETIC-PROJECT-A", "SYNTHETIC-PROJECT-B"])
        checked("draft-real-http-post-and-json-pointer-string", json_contains(test, "projects", projects), resourceId=capability_id)
        write_json(attempt / "test-result.json", test)
        rejected = client.request("POST", f"/http-requests/{capability_id}/test", {"arguments": {"enumItem": "0", "userName": "fixture-rejected"}}, expected=502)
        checked("business-rejection-has-safe-error", json_contains(rejected, "code", "HTTP_BUSINESS_REJECTED") and "fixture-header-value" not in json.dumps(rejected))
        write_json(attempt / "business-rejection.json", rejected)
        capability = publish(capability)
        contract = client.request("GET", f"/http-requests/{capability_id}/contract")
        checked("published-use-contract", json_contains(contract, "inputSchema", schema), resourceId=capability_id)
        checked("contract-hides-address-and-credentials", "fixture-header-value" not in json.dumps(contract) and "synthetic/projects" not in json.dumps(contract))
        invoked = client.request("POST", f"/http-requests/{capability_id}/invoke", {"arguments": arguments})
        checked("published-direct-invoke", json_contains(invoked, "projects", projects), resourceId=capability_id)
        write_json(attempt / "contract.json", contract)
        write_json(attempt / "invoke-result.json", invoked)
        tool = publish(create("TOOL", "fixture_projects", {"kind": "HTTP_REQUEST", "httpRequestId": capability_id, "readOnly": True}))
        tool_result = client.request("POST", f"/tools/{tool['id']}/invoke", {"arguments": arguments}, stream=True)
        checked("published-tool-delegates-http-request", json_contains(tool_result, "projects", projects), toolId=tool["id"])
        model = publish(create("MODEL", "合成 OpenAI 回环模型", dict(provider="OPENAI", baseUrl=f"http://127.0.0.1:{settings['fixturePort']}/v1",
                                 model="synthetic-http-request-model", capabilities=["CHAT"], maxTokens=256, timeoutSeconds=20)))
        agent = publish(create("AGENT", "合成项目工具智能体", dict(modelId=model["id"], systemPrompt="仅查询合成项目，必须调用绑定的工具后回答。", maxSteps=4), [tool["id"]]))
        session = client.request("POST", "/sessions", {"title": "HTTP_REQUEST 合成 AgentScope 验收", "agentId": agent["id"]})
        before_model = line_count("model-events.jsonl")
        events = client.request("POST", f"/sessions/{session['id']}/runs", dict(resourceId=agent["id"], input="查询本轮合成项目", attachmentIds=[], clientRequestId=str(uuid.uuid4())), stream=True)
        write_json(attempt / "agent-events.json", events)
        run_id = next((event.get("runId") for event in events if event.get("runId")), None)
        if not run_id:
            runs = client.request("GET", "/runs?sessionId=" + urllib.parse.quote(session["id"]))
            run_id = runs[0]["id"] if runs else None
        checked("agent-run-created", bool(run_id), sessionId=session["id"], runId=run_id)
        agent_run = client.request("GET", "/runs/" + run_id)
        checked("agentscope-tool-call-reaches-terminal", agent_run.get("status") == "COMPLETED", runId=run_id, actualStatus=agent_run.get("status"))
        checked("agentscope-native-tool-success-event", any(event.get("type") == "tool.completed" and json_contains(event, "state", "SUCCESS") for event in events), runId=run_id)
        model_events = [json.loads(line) for line in (out / "model-events.jsonl").read_text().splitlines()[before_model:]]
        checked("openai-fixture-proves-tool-call-and-result", any(event["toolCalled"] for event in model_events) and any(event["hasToolResult"] for event in model_events), calls=len(model_events))
        write_json(attempt / "agent-run.json", agent_run)
        schedule = client.request("POST", "/schedules", dict(name="合成HTTP请求默认停用计划", targetType="HTTP_REQUEST", resourceId=capability_id,
                     parameters=arguments, kind="INTERVAL", intervalSeconds=60, timeZone="Asia/Shanghai", misfirePolicy="SKIP", overlapPolicy="SKIP", maxQueued=1))
        checked("http-request-schedule-default-disabled", schedule.get("enabled") is False and schedule.get("targetType") == "HTTP_REQUEST", scheduleId=schedule["id"])
        manual = client.request("POST", f"/schedules/{schedule['id']}/trigger", {"clientRequestId": str(uuid.uuid4())})
        manual = await_trigger(schedule["id"], manual["id"])
        checked("manual-http-request-trigger-succeeded", manual.get("status") == "SUCCEEDED" and not manual.get("runId"), triggerId=manual["id"], statusValue=manual.get("status"))
        once_at = (datetime.now(timezone.utc) + timedelta(seconds=4)).isoformat()
        schedule = client.request("PUT", f"/schedules/{schedule['id']}", dict(kind="ONCE", at=once_at, enabled=True))
        timed = await_trigger(schedule["id"], manual=False)
        checked("timed-http-request-trigger-succeeded", timed.get("status") == "SUCCEEDED" and not timed.get("runId"), triggerId=timed["id"], statusValue=timed.get("status"))
        client.request("PUT", f"/schedules/{schedule['id']}", {"enabled": False})
        v2_config = json.loads(json.dumps(config))
        v2_config["inputSchema"]["properties"]["fixtureMarker"] = {"type": "string"}
        v2_config["inputSchema"]["required"].append("fixtureMarker")
        v2_config["parameterMapping"]["fixtureMarker"] = {"in": "header", "name": "x-AgentPlatform-user"}
        current = client.request("GET", "/resources/" + capability_id)
        updated = client.request("PUT", "/resources/" + capability_id, {"recordVersion": current["recordVersion"], "config": v2_config})
        published_v2 = publish(updated)
        checked("http-request-v2-published", published_v2.get("publishedVersion") == 2, resourceId=capability_id)
        old_contract = client.request("GET", f"/http-requests/{capability_id}/contract?publishedVersion=1")
        new_contract = client.request("GET", f"/http-requests/{capability_id}/contract")
        checked("explicit-v1-contract-keeps-original-required-fields", old_contract.get("publishedVersion") == 1 and old_contract.get("inputSchema") == schema)
        checked("latest-v2-contract-has-new-required-field", new_contract.get("publishedVersion") == 2 and "fixtureMarker" in new_contract.get("inputSchema", {}).get("required", []))
        edited = client.request("PUT", f"/schedules/{schedule['id']}", {"name": "合成HTTP计划编辑保留v1"})
        checked("editing-existing-http-plan-keeps-v1", edited.get("publishedVersion") == 1 and edited.get("parameters") == arguments, scheduleId=schedule["id"])
        old_version_trigger = client.request("POST", f"/schedules/{schedule['id']}/trigger", {"clientRequestId": str(uuid.uuid4())})
        old_version_trigger = await_trigger(schedule["id"], old_version_trigger["id"])
        checked("existing-v1-plan-still-executes-after-v2", old_version_trigger.get("status") == "SUCCEEDED", triggerId=old_version_trigger["id"])
        invalid_upgrade = client.request("PUT", f"/schedules/{schedule['id']}", {"publishedVersion": 2}, expected=422)
        checked("explicit-upgrade-validates-new-required-field", json_contains(invalid_upgrade, "code", "VALIDATION_FAILED"))
        unchanged = client.request("GET", f"/schedules/{schedule['id']}")
        checked("failed-upgrade-preserves-plan-v1", unchanged.get("publishedVersion") == 1 and unchanged.get("parameters") == arguments)
        upgraded = client.request("PUT", f"/schedules/{schedule['id']}", {"publishedVersion": 2, "parameters": {**arguments, "fixtureMarker": "v2"}})
        checked("explicit-upgrade-binds-v2-with-valid-parameters", upgraded.get("publishedVersion") == 2 and upgraded.get("parameters", {}).get("fixtureMarker") == "v2")
        upgraded_trigger = client.request("POST", f"/schedules/{schedule['id']}/trigger", {"clientRequestId": str(uuid.uuid4())})
        upgraded_trigger = await_trigger(schedule["id"], upgraded_trigger["id"])
        checked("upgraded-v2-plan-executes", upgraded_trigger.get("status") == "SUCCEEDED", triggerId=upgraded_trigger["id"])
        frozen_tool = client.request("POST", f"/tools/{tool['id']}/invoke", {"arguments": arguments}, stream=True)
        checked("published-tool-keeps-frozen-http-v1", json_contains(frozen_tool, "projects", projects), toolId=tool["id"])
        write_json(attempt / "version-contracts.json", {"v1": old_contract, "v2": new_contract})
        legacy = client.request("POST", "/schedules", dict(name="合成既有RUN兼容计划", targetType="RUN", resourceId=agent["id"], input="合成回归", enabled=False,
                      kind="INTERVAL", intervalSeconds=60, timeZone="Asia/Shanghai", misfirePolicy="SKIP", overlapPolicy="SKIP", maxQueued=1))
        run_trigger = client.request("POST", f"/schedules/{legacy['id']}/trigger", {"clientRequestId": str(uuid.uuid4())})
        run_trigger = await_trigger(legacy["id"], run_trigger["id"])
        checked("legacy-run-schedule-compatible", run_trigger.get("status") == "COMPLETED" and bool(run_trigger.get("runId")), scheduleId=legacy["id"], triggerId=run_trigger["id"], runId=run_trigger.get("runId"), statusValue=run_trigger.get("status"))
        schedules = client.request("GET", "/schedules")
        builtin = [item for item in schedules if item["id"] in {"system-investment-attachments", "system-metal-attachments"}]
        checked("builtin-http-schedules-compatible-and-isolation-disabled", len(builtin) == 2 and all(item.get("targetType") == "HTTP" and item.get("systemManaged") is True and item.get("enabled") is False for item in builtin))
        upstream = [json.loads(line) for line in (out / "upstream-events.jsonl").read_text().splitlines()[before_upstream:]]
        checked("every-upstream-request-is-synthetic-and-authenticated", sum(item["argumentsMatched"] for item in upstream) >= 7 and all(item["syntheticArguments"] and item["syntheticCredentialMatched"] for item in upstream), calls=len(upstream))
        checked("every-outbound-request-carries-only-current-account", all(item["callerMatched"] for item in upstream), calls=len(upstream))
        checked("fixture-and-response-hide-synthetic-credential", all("fixture-header-value" not in (attempt / name).read_text() for name in ["contract.json", "test-result.json", "invoke-result.json", "agent-run.json"]))
        summary = dict(status="PASS", checks=len(results), artifact=json.loads((out / "artifact.json").read_text()), attempt=str(attempt),
                       resourceIds=dict(httpRequest=capability_id, tool=tool["id"], model=model["id"], agent=agent["id"]),
                       runId=run_id, scheduleIds=[schedule["id"], legacy["id"]], triggerIds=[manual["id"], timed["id"], old_version_trigger["id"], upgraded_trigger["id"], run_trigger["id"]],
                       upstreamCalls=len(upstream), externalCalls=0, servicesPreserved=True)
        write_json(attempt / "summary.json", summary)
        write_json(out / "verification-summary.json", summary)
        print(json.dumps(summary, ensure_ascii=False))
    except Exception as error:
        write_json(attempt / "summary.json", dict(status="FAIL", checks=results, errorType=type(error).__name__, error=str(error)))
        print(json.dumps(dict(status="FAIL", evidence=str(attempt), error=str(error)), ensure_ascii=False), file=sys.stderr)
        raise


def verify_creation(out):
    settings = json.loads((out / "settings.json").read_text())
    attempt = out / ("creation-" + datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S%fZ"))
    attempt.mkdir(mode=0o700)
    client = Client(attempt, settings)
    client.request("POST", "/auth/login", {"userName": "star", "password": "staragent"})
    provider = f"http://127.0.0.1:{settings['fixturePort']}"
    model = client.request("POST", "/resources", dict(type="MODEL", name="对话创建合成协议模型",
                          config=dict(provider="OPENAI", baseUrl=provider + "/v1", model="creation-fixture",
                                      capabilities=["CHAT"], maxTokens=1024, timeoutSeconds=20)))
    client.request("POST", f"/resources/{model['id']}/publish", {})
    session = client.request("POST", "/sessions", {"title": "合成 HTTP 请求对话创建", "agentId": ""})
    catalog = "urn:newplatform:a2ui:resource-creation:0.8:1"
    checks = []

    def checked(name, condition):
        checks.append(dict(case=name, status="PASS" if condition else "FAIL"))
        write_json(attempt / "results.json", checks)
        assert condition, f"{name}: {attempt}"

    def turn(message, steps, label):
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        control = urllib.request.Request(provider + "/control", data=json.dumps({"sequence": steps}).encode(),
                                         headers={"Content-Type": "application/json"})
        with opener.open(control, timeout=5):
            pass
        request_id = str(uuid.uuid4())
        body = dict(protocolVersion="1.0", threadId=session["id"], runId=request_id, state={},
                    messages=[dict(id=request_id, role="user", content=message)], tools=[], context=[],
                    forwardedProps=dict(resourceId=model["id"], attachmentIds=[], creationContext={},
                                        protocols=dict(agUi="1.0", a2ui="0.8", catalogId=catalog)))
        events = client.request("POST", f"/ag-ui/sessions/{session['id']}/runs", body, stream=True, stop_on_interaction=True)
        write_json(attempt / (label + ".json"), events)
        run_id = events[0]["metadata"]["businessRunId"]
        snapshots = [event["snapshot"]["creation"] for event in events if event["type"] == "STATE_SNAPSHOT"]
        return run_id, events, snapshots[-1] if snapshots else None

    def confirmation(proposal):
        ids = dict(proposalId=proposal["proposalId"], revision=proposal["revision"], hash=proposal["hash"])
        return dict(interactionId=proposal["interactionId"], proposalRevision=proposal["revision"],
                    proposalHash=proposal["hash"], clientRequestId=str(uuid.uuid4()),
                    message=dict(userAction=dict(name="confirm_create", surfaceId=proposal["surfaceId"],
                                                 sourceComponentId="confirm_create",
                                                 timestamp=datetime.now(timezone.utc).isoformat(), context=ids)))

    def count_resources(label):
        return int(sql(attempt, settings, label, "SELECT count(*) FROM newplatform.asset_resource WHERE resource_type='HTTP_REQUEST';"))

    before = count_resources("before")
    upstream = out / "upstream-events.jsonl"
    before_upstream = upstream.stat().st_size if upstream.exists() else 0
    load_guides = [
        dict(tool="load_skill_through_path", arguments={"path": "SKILL.md"}),
        dict(tool="load_skill_through_path", arguments={"path": "references/http-request.md"},
             previousContent="references/http-request.md"),
    ]
    _, events, proposal = turn("给我创建一个只读 POST 请求能力，叫合成项目查询，无鉴权",
                               [*load_guides, dict(previousContent="propose_http_request_creation", answer="请提供请求 URL。")],
                               "missing-url")
    asked = "".join(event.get("delta", "") for event in events if event["type"] == "TEXT_MESSAGE_CONTENT")
    checked("packaged-skill-navigation-and-http-guide-drive-missing-url-question", "请提供请求 URL" in asked)
    checked("missing-url-does-not-create-resource", proposal is None and count_resources("missing-url-count") == before)

    uri = provider + "/synthetic/projects"
    config = dict(method="POST", url=uri, readOnly=True, authMode="NONE",
                  inputSchema={"type": "object", "properties": {"projectCode": {"type": "string"}}, "required": ["projectCode"]},
                  parameterMapping={"projectCode": {"in": "body", "name": "projectCode"}},
                  outputMapping={"projects": "/result"})
    payload = dict(name="合成项目查询", config=config)
    run_id, events, proposal = turn("使用这个地址和 projectCode 参数创建，返回 result 字段 " + uri, [
        *load_guides,
        dict(tool="propose_http_request_creation", arguments=payload, previousContent="parameterMapping"),
        dict(answer="预览已生成，请在页面确认保存。", previousContent="WAITING_CONFIRMATION"),
    ], "complete")
    checked("native-http-tool-produces-confirmable-preview", proposal is not None
            and proposal["phase"] == "WAITING_CONFIRMATION" and proposal["plan"]["resourceType"] == "HTTP_REQUEST"
            and any(event.get("toolCallName") == "propose_http_request_creation" for event in events))
    checked("preview-does-not-create-business-resource", count_resources("preview-count") == before)
    route = f"/creation-proposals/{proposal['proposalId']}/actions"
    action = confirmation(proposal)
    accepted = client.request("POST", route, action)
    repeat = client.request("POST", route, action)
    checked("repeat-confirmation-reuses-receipt", accepted == repeat)
    for _ in range(100):
        run = client.request("GET", "/runs/" + run_id)
        if run["status"] in TERMINAL:
            break
        time.sleep(0.1)
    write_json(attempt / "confirmed-run.json", run)
    checked("confirmed-run-completes", run["status"] == "COMPLETED")
    receipt = client.request("GET", f"/creation-proposals/{proposal['proposalId']}")["steps"][0]
    resource = client.request("GET", f"/resources/{receipt['targetId']}")
    checked("one-http-request-draft-is-saved-after-confirmation", resource["type"] == "HTTP_REQUEST"
            and resource["status"] == "DRAFT" and resource["publishedVersion"] == 0
            and resource["config"]["parameterMapping"] == config["parameterMapping"]
            and resource["config"]["outputMapping"] == config["outputMapping"]
            and count_resources("after") == before + 1)

    invalid = dict(payload, config=dict(config, parameterMapping={"undeclared": {"in": "body"}}))
    _, events, invalid_proposal = turn("再建一个合成的请求，检查错误映射", [
        dict(tool="propose_http_request_creation", arguments=invalid),
        dict(previousContent="请求映射只能引用已声明参数", answer="请补充或修正请求参数。"),
    ], "invalid-mapping")
    checked("invalid-mapping-prompts-for-correction-without-proposal", invalid_proposal is None
            and any("请补充或修正请求参数" in event.get("delta", "") for event in events))
    sample = "synthetic-example-signature"
    invalid = dict(payload, config=dict(config, headers={"signature": sample}))
    _, events, invalid_proposal = turn("再建一个合成的请求，检查签名头", [
        dict(tool="propose_http_request_creation", arguments=invalid),
        dict(previousContent="凭证配置中维护", answer="请在独立凭证配置中维护签名。"),
    ], "reserved-header")
    checked("reserved-header-is-rejected-without-proposal-or-trace-details", invalid_proposal is None
            and any("独立凭证配置中维护签名" in event.get("delta", "") for event in events)
            and sample not in json.dumps(events) and count_resources("invalid-count") == before + 1)
    checked("creation-does-not-call-upstream", (upstream.stat().st_size if upstream.exists() else 0) == before_upstream)
    print(json.dumps(dict(status="PASS", checks=len(checks), evidence=str(attempt)), ensure_ascii=False))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("phase", choices=["prepare", "start", "verify", "verify-creation", "fixture", "status"])
    parser.add_argument("--out", type=Path, required=True, help="新的 evidence/http-request 下独立目录或 mktemp 目录")
    parser.add_argument("--jar", type=Path, default=ROOT / "server/target/newplatform-server-1.0.0.jar")
    parser.add_argument("--web", type=Path, default=ROOT / "web/dist")
    parser.add_argument("--extra-config", type=Path, help="仅向 Spring 转交的0600本地YAML；不读取、不复制内容")
    args = parser.parse_args()
    out = args.out.resolve()
    os.umask(0o077)
    if args.phase != "fixture":
        out.mkdir(parents=True, exist_ok=True)
        out.chmod(0o700)
        with (out / "invocations.jsonl").open("a") as invocation:
            invocation.write(json.dumps(dict(at=datetime.now(timezone.utc).isoformat(), cwd=str(Path.cwd()),
                                            argv=[sys.executable, *sys.argv])) + "\n")
    if args.phase == "prepare":
        prepare(out)
    elif args.phase == "start":
        start(out, args.jar, args.web, args.extra_config)
    elif args.phase == "fixture":
        fixture(out)
    elif args.phase == "verify":
        verify(out)
    elif args.phase == "verify-creation":
        verify_creation(out)
    else:
        print((out / "settings.json").read_text())
        if (out / "processes.json").exists():
            print((out / "processes.json").read_text())


if __name__ == "__main__":
    main()
