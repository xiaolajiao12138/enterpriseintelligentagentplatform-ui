#!/usr/bin/env python3
"""通过新平台 HTTP API 验证运行、DAG、身份、配额和调度；不修改生产源码。"""
import argparse
import concurrent.futures
import datetime as dt
import hashlib
import http.cookiejar
import json
import pathlib
import sys
import time
import urllib.error
import urllib.request
import uuid

ROOT = pathlib.Path(__file__).resolve().parents[3]
OUT = ROOT / "evidence/acceptance/runtime"
TERMINAL = {"COMPLETED", "FAILED", "CANCELLED", "INTERRUPTED"}


class Client:
    """令牌仅留在内存，证据文件不保存 Cookie/Authorization。"""
    def __init__(self, base, user=None):
        self.base, self.token = base, None
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))
        if user:
            self.request("POST", "/api/auth/login", {"userId": user})
            self.token = self.request("POST", "/api/auth/tokens", {"name": "accept-run-application"})["token"]
            # 验证后续调用只使用应用 Bearer，不依赖浏览器 Cookie。
            self.opener = urllib.request.build_opener()

    def request(self, method, path, body=None, headers=None, stream=False, expect=200):
        data = None if body is None else json.dumps(body).encode()
        h = {"Accept": "text/event-stream" if stream else "application/json"}
        if data is not None:
            h["Content-Type"] = "application/json"
        if self.token:
            h["Authorization"] = "Bearer " + self.token
        h.update(headers or {})
        try:
            response = self.opener.open(urllib.request.Request(self.base + path, data=data, headers=h, method=method), timeout=45)
        except urllib.error.HTTPError as error:
            raw = error.read()
            # SSE入口的拒绝正文可能按协商结果编码为单个data帧，仍核对真实HTTP状态与业务码。
            if raw.lstrip().startswith(b"data:"):
                raw = b"\n".join(line[5:].lstrip() for line in raw.splitlines() if line.startswith(b"data:"))
            if error.code != expect:
                detail = json.loads(raw) if raw else {}
                raise AssertionError(f"{method} {path}: HTTP {error.code}, code={detail.get('code', '')}") from None
            return json.loads(raw) if raw else {}
        if response.status != expect:
            raise AssertionError(f"{method} {path}: HTTP {response.status}, expected {expect}")
        if stream:
            return response
        with response:
            raw = response.read()
        return json.loads(raw) if raw else {}


def sse(response):
    """按空行解析 SSE，保留服务端事件序号，读取者可主动断开。"""
    frame = {}
    for raw in response:
        line = raw.decode().rstrip("\r\n")
        if not line:
            if "data" in frame:
                yield json.loads(frame["data"])
            frame = {}
        elif not line.startswith(":") and ":" in line:
            key, value = line.split(":", 1)
            frame[key] = value.lstrip()


def wait(fn, predicate, timeout=35):
    """短间隔等待真实 API 状态，超时保留最后可诊断元数据。"""
    end, value = time.monotonic() + timeout, None
    while time.monotonic() < end:
        value = fn()
        if predicate(value):
            return value
        time.sleep(0.15)
    raise AssertionError("状态等待超时: " + json.dumps(value, ensure_ascii=False)[:300])


class Acceptance:
    """每项检查独立记录结论；失败后继续执行不依赖该项的检查。"""
    def __init__(self, base, fixture, phase="core"):
        self.base, self.fixture = base, fixture
        self.workspace_root = ROOT / "runtime/workspaces"
        self.prefix = "accept-run-" + dt.datetime.now(dt.timezone.utc).strftime("%Y%m%dT%H%M%S") + "-" + uuid.uuid4().hex[:6]
        self.report_path = OUT / ("runtime-results.json" if phase in ("all", "core") else "runtime-" + phase + "-results.json")
        self.report = {"prefix": self.prefix, "phase": phase, "baseUrl": base, "fixtureUrl": fixture,
                       "fixtureMeaning": "explicit protocol fixture; not real-model validation", "checks": [], "resources": {}}
        self.report["invocation"] = {"cwd": str(pathlib.Path.cwd()), "command": [sys.executable, *sys.argv],
            "startedAt": dt.datetime.now(dt.timezone.utc).isoformat()}
        self.report["productionSourceSha256"] = {str(p.relative_to(ROOT)): hashlib.sha256(p.read_bytes()).hexdigest()
            for p in sorted((ROOT / "server/src/main/java/com/shenzhenenergy/newplatform/runtime").glob("*.java"))}
        self.report["verificationScriptSha256"] = {str(p.relative_to(ROOT)): hashlib.sha256(p.read_bytes()).hexdigest()
            for p in (pathlib.Path(__file__).resolve(), ROOT / "runtime/fixtures/runtime/protocol_fixture.py")}
        self.admin, self.alice, self.bob, self.builder = (Client(base, x) for x in ("admin", "alice", "bob", "builder"))
        self.ids = self.report["resources"]

    def check(self, name, fn):
        started = time.monotonic()
        try:
            details = fn()
            result = {"name": name, "status": "PASS", "details": details}
        except Exception as error:
            result = {"name": name, "status": "FAIL", "errorType": type(error).__name__, "reason": str(error)}
        result["durationMs"] = round((time.monotonic() - started) * 1000)
        self.report["checks"].append(result)
        self.save()
        print(json.dumps(result, ensure_ascii=False), flush=True)
        return result["status"] == "PASS"

    def save(self):
        OUT.mkdir(parents=True, exist_ok=True)
        self.report_path.write_text(json.dumps(self.report, ensure_ascii=False, indent=2) + "\n")

    def resource(self, key, kind, config, bindings=None):
        r = self.admin.request("POST", "/api/resources", {"name": self.prefix + "-" + key, "type": kind,
            "config": config, "bindings": bindings or []})
        r = self.admin.request("POST", f"/api/resources/{r['id']}/publish")
        self.admin.request("POST", "/api/resource-grants", {"resourceId": r["id"], "subjectType": "USER", "subjectId": "alice", "actions": ["USE"]})
        self.ids[key] = r["id"]
        return r["id"]

    def session(self, resource, client=None):
        return (client or self.alice).request("POST", "/api/sessions", {"title": self.prefix, "agentId": resource})["id"]

    def start(self, resource, text="accept-run", session=None, request_id=None, client=None, debug=None):
        c = client or self.alice
        session = session or self.session(resource, c)
        body = {"resourceId": resource, "input": text, "attachmentIds": [], "clientRequestId": request_id or str(uuid.uuid4())}
        if debug is not None:
            body["debug"] = debug
        response = c.request("POST", f"/api/sessions/{session}/runs", body, stream=True)
        try:
            event = next(sse(response))
        finally:
            response.close()
        return event["runId"]

    def run(self, rid):
        return self.alice.request("GET", f"/api/runs/{rid}")

    def done(self, rid, status="COMPLETED", timeout=35):
        r = wait(lambda: self.run(rid), lambda r: r["status"] in TERMINAL, timeout)
        assert r["status"] == status, (rid, r["status"], r.get("errorCode"))
        return r

    def events(self, rid, after=0, header=None):
        response = self.alice.request("GET", f"/api/runs/{rid}/events?after={after}", headers=header, stream=True)
        with response:
            return list(sse(response))

    def setup(self):
        health = Client(self.base).request("GET", "/api/health")
        assert health["application"] == "newplatform" and health["schema"] == "newplatform", health
        for key in ("fast", "slow", "quota", "restart", "tool-loop"):
            self.resource(key, "MODEL", {"baseUrl": self.fixture + "/v1", "model": self.prefix + "-" + key,
                "capabilities": ["CHAT"], "maxTokens": 64, "timeoutSeconds": 180})
        self.resource("query", "TOOL", {"kind": "HTTP", "url": self.fixture + "/business/query", "readOnly": True,
            "method": "GET", "inputSchema": {"type": "object", "properties": {"label": {"type": "string"}, "delayMs": {"type": "number"}}}})
        self.resource("agent", "AGENT", {"modelId": self.ids["tool-loop"], "maxSteps": 4}, [self.ids["query"]])
        simple = {"nodes": [{"id": "start", "type": "START"}, {"id": "end", "type": "END"}],
                  "edges": [{"source": "start", "target": "end"}]}
        self.resource("simple", "WORKFLOW", simple)
        human = {"nodes": [{"id": "start", "type": "START"}, {"id": "model", "type": "LLM", "config": {"resourceId": self.ids["fast"]}},
                 {"id": "human", "type": "HUMAN", "config": {"prompt": "accept-run-confirm"}},
                 {"id": "end", "type": "END", "inputMap": {"answer": "${nodes.human.output}"}}],
                 "edges": [{"source": "start", "target": "model"}, {"source": "model", "target": "human"}, {"source": "human", "target": "end"}]}
        self.resource("human", "WORKFLOW", human)
        return {"schema": health["schema"], "resourceCount": len(self.ids)}

    def identity(self):
        s = self.session(self.ids["simple"])
        assert self.alice.request("GET", "/api/auth/me")["userId"] == "alice"
        assert s not in [x["id"] for x in self.bob.request("GET", "/api/sessions")]
        denied = self.bob.request("GET", f"/api/sessions/{s}/messages", headers={"X-User-Id": "alice"}, expect=403)
        Client(self.base).request("GET", "/api/sessions", expect=401)
        return {"applicationBearer": True, "crossUserHttp": 403, "spoofHeaderHttp": 403, "unauthenticatedHttp": 401, "code": denied.get("code")}

    def dag(self):
        nodes = [{"id": "start", "type": "START"}, {"id": "condition", "type": "CONDITION", "config": {"expression": {"left": "${input.go}", "operator": "EQ", "right": "yes"}}},
            {"id": "parallel", "type": "PARALLEL"}, {"id": "join", "type": "JOIN"},
            {"id": "human", "type": "HUMAN", "config": {"prompt": "accept-run-confirm"}},
            {"id": "end", "type": "END", "inputMap": {"answer": "${nodes.human.output}", "joined": "${nodes.join.output}"}}]
        for name in ("left", "right", "false"):
            nodes.append({"id": name, "type": "TOOL", "config": {"resourceId": self.ids["query"]}, "inputMap": {"label": name, "delayMs": 650}})
        pairs = [("start", "condition"), ("parallel", "left"), ("parallel", "right"), ("left", "join"), ("right", "join"), ("false", "join"), ("join", "human"), ("human", "end")]
        edges = [{"source": a, "target": b} for a, b in pairs] + [{"source": "condition", "target": "parallel", "condition": "true"}, {"source": "condition", "target": "false", "condition": "false"}]
        rid = self.start(self.resource("dag", "WORKFLOW", {"nodes": nodes, "edges": edges, "maxParallel": 4}), '{"go":"yes"}')
        r = wait(lambda: self.run(rid), lambda x: x["status"] in TERMINAL or x["status"] == "WAITING_INPUT")
        assert r["status"] == "WAITING_INPUT", r.get("errorCode")
        assert r["nodes"]["false"]["status"] == "SKIPPED"
        assert all(r["nodes"][x]["status"] == "COMPLETED" for x in ("left", "right", "join"))
        interaction = r["waitingInteractions"][0]
        def respond(_):
            return self.alice.request("POST", f"/api/interactions/{interaction}/responses", {"response": {"approved": True}, "clientRequestId": self.prefix + "-human"})["status"]
        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
            statuses = list(pool.map(respond, range(2)))
        assert sorted(statuses) == ["ACCEPTED", "ALREADY_ACCEPTED"], statuses
        r = self.done(rid)
        events = self.events(rid)
        assert sum(e["type"] == "interaction.responded" for e in events) == 1
        assert r["result"]["answer"] == {"approved": True}
        stats = Client(self.fixture).request("GET", "/stats")
        calls = [x for x in stats["calls"] if x["kind"] == "business" and x.get("runId") == rid]
        left, right = ([x for x in calls if x["label"] == name][0] for name in ("left", "right"))
        assert max(left["startedAt"], right["startedAt"]) < min(left["finishedAt"], right["finishedAt"]), calls
        assert all(x["label"] != "false" for x in calls)
        return {"runId": rid, "conditionSkipped": "false", "parallelOverlap": True, "join": "COMPLETED", "responses": statuses}

    def edit_only_debug(self):
        draft = self.admin.request("POST", "/api/resources", {"name": self.prefix + "-edit-only-debug", "type": "AGENT", "config": {"modelId": self.ids["fast"]}})
        self.ids["edit-only-debug"] = draft["id"]
        self.admin.request("POST", "/api/resource-grants", {"resourceId": draft["id"], "subjectType": "USER", "subjectId": "builder", "actions": ["EDIT"]})
        session = self.session(draft["id"], self.builder)
        self.builder.request("POST", f"/api/sessions/{session}/runs", {"resourceId": draft["id"], "input": "accept-run",
            "attachmentIds": [], "clientRequestId": self.prefix + "-formal-denied", "debug": False}, stream=True, expect=403)
        rid = self.start(draft["id"], session=session, client=self.builder, debug=True)
        r = wait(lambda: self.builder.request("GET", f"/api/runs/{rid}"), lambda x: x["status"] in TERMINAL)
        assert r["status"] == "COMPLETED", r.get("errorCode")
        return {"resourceId": draft["id"], "runId": rid, "editOnlySessionAllowed": True, "formalHttp": 403, "debugStatus": r["status"]}

    def serial_and_reconnect(self):
        session = self.session(self.ids["slow"])
        request = self.prefix + "-serial-first"
        first = self.start(self.ids["slow"], session=session, request_id=request)
        duplicate = self.start(self.ids["slow"], session=session, request_id=request)
        second = self.start(self.ids["slow"], session=session)
        assert duplicate == first
        queued = self.run(second)
        assert queued["status"] == "QUEUED", queued["status"]
        one, two = self.done(first), self.done(second)
        assert two["startedAt"] >= one["finishedAt"]
        events = self.events(first)
        sequences = [e["sequence"] for e in events]
        assert sequences == list(range(1, one["sequence"] + 1)), sequences
        cut = sequences[len(sequences) // 2]
        replay = self.events(first, header={"Last-Event-ID": first + ":" + str(cut)})
        assert [x["sequence"] for x in replay] == [x for x in sequences if x > cut]
        assert any(x["type"] == "message.delta" for x in events)
        self.bob.request("GET", f"/api/runs/{first}", expect=403)
        self.bob.request("GET", f"/api/runs/{first}/events", stream=True, expect=403)
        return {"firstRun": first, "secondRun": second, "idempotent": True, "queuedBeforeStart": True,
                "disconnectContinued": True, "sequenceCount": len(sequences), "reconnectAfter": cut}

    def cancel(self):
        rid = self.start(self.ids["slow"])
        wait(lambda: self.alice.request("GET", "/api/operations/usage"), lambda rows: any(x["runId"] == rid and x["status"] == "RESERVED" for x in rows))
        self.alice.request("POST", f"/api/runs/{rid}/cancel")
        r = self.done(rid, "CANCELLED")
        self.alice.request("POST", f"/api/runs/{rid}/cancel")
        ledger = wait(lambda: self.alice.request("GET", "/api/operations/usage"), lambda rows: all(x["status"] != "RESERVED" for x in rows if x["runId"] == rid))
        return {"runId": rid, "status": r["status"], "ledgerStatuses": [x["status"] for x in ledger if x["runId"] == rid]}

    def native_tool(self):
        rid = self.start(self.ids["agent"])
        self.done(rid)
        kinds = [x["type"] for x in self.events(rid)]
        assert "tool.started" in kinds and "tool.completed" in kinds, kinds
        calls = [x for x in self.alice.request("GET", "/api/operations/usage") if x["runId"] == rid]
        assert len(calls) >= 2 and all(x["status"] == "SETTLED" for x in calls), [(x["status"], x.get("totalTokens")) for x in calls]
        return {"runId": rid, "modelCalls": len(calls), "toolStarted": True, "toolCompleted": True, "usageTotals": [x["totalTokens"] for x in calls]}

    def workspace_cleanup(self):
        rid = self.start(self.ids["human"])
        r = wait(lambda: self.run(rid), lambda x: x["status"] in TERMINAL or x["status"] == "WAITING_INPUT")
        assert r["status"] == "WAITING_INPUT", r.get("errorCode")
        directory = self.workspace_root / rid
        assert directory.is_dir() and not directory.is_symlink(), "人工等待的本Run工作目录未保留"
        # 主代理显式授权：仅在本脚本API创建的这一个Run目录放入验收marker。
        marker = directory / "accept-run-cleanup-marker.txt"
        marker.write_text("accept-run temporary marker; must disappear after terminal\n")
        assert marker.is_file()
        interaction = r["waitingInteractions"][0]
        self.alice.request("POST", f"/api/interactions/{interaction}/responses", {"response": "confirmed", "clientRequestId": self.prefix + "-cleanup"})
        self.done(rid)
        wait(lambda: directory.exists(), lambda exists: not exists, timeout=10)
        return {"runId": rid, "workspaceKeptWhileWaiting": True, "markerExistedBeforeCompletion": True,
                "workspaceAbsentAfterCompletion": True, "path": str(directory.relative_to(ROOT))}

    def heartbeat(self):
        """人工等待时观察无id注释；断开观察后Run继续等待且业务序号不改变。"""
        rid = self.start(self.ids["human"])
        waiting = wait(lambda: self.run(rid), lambda r: r["status"] == "WAITING_INPUT")
        sequence = waiting["sequence"]
        started, comment, frame = time.monotonic(), None, []
        with self.alice.request("GET", f"/api/runs/{rid}/events?after={sequence}", stream=True) as response:
            for raw in response:
                line = raw.decode().rstrip("\r\n")
                if line:
                    frame.append(line)
                else:
                    if any(part.startswith(":keepalive") or part.startswith(": keepalive") for part in frame):
                        assert not any(part.startswith(("id:", "data:", "event:")) for part in frame), frame
                        comment = "keepalive"
                        break
                    frame = []
        elapsed = round(time.monotonic() - started, 3)
        assert comment == "keepalive" and 12 <= elapsed <= 25, (comment, elapsed)
        current = self.run(rid)
        assert current["status"] == "WAITING_INPUT" and current["sequence"] == sequence, current["status"]
        self.alice.request("POST", f"/api/interactions/{current['waitingInteractions'][0]}/responses",
                           {"response": "confirmed", "clientRequestId": self.prefix + "-heartbeat-response"})
        self.done(rid)
        return {"runId": rid, "comment": comment, "heartbeatElapsedSeconds": elapsed, "sequenceUnchanged": sequence,
                "observerDisconnectedRunContinued": True, "finalStatus": "COMPLETED"}

    def quota(self):
        before = len([x for x in Client(self.fixture).request("GET", "/stats")["calls"] if x.get("model") == self.prefix + "-quota"])
        quota_id = self.prefix + "-quota"
        self.admin.request("POST", "/api/operations/quotas", {"id": quota_id, "subjectType": "USER", "subjectId": "alice",
            "modelId": self.ids["quota"], "period": "TOTAL", "maxConcurrent": 1})
        first = self.start(self.ids["quota"])
        wait(lambda: self.alice.request("GET", "/api/operations/usage"), lambda rows: any(x["runId"] == first and x["status"] == "RESERVED" for x in rows))
        second = self.start(self.ids["quota"])
        rejected = self.done(second, "FAILED")
        assert rejected["errorCode"] == "QUOTA_EXCEEDED", rejected.get("errorCode")
        repeated = self.start(self.ids["quota"])
        assert self.done(repeated, "FAILED")["errorCode"] == "QUOTA_EXCEEDED"
        notifications = wait(lambda: self.alice.request("GET", "/api/notifications"), lambda rows: any(x.get("quotaId") == quota_id for x in rows))
        quota_alerts = [x for x in notifications if x.get("quotaId") == quota_id]
        assert len(quota_alerts) == 1 and quota_alerts[0]["title"] == "配额已到上限", quota_alerts
        self.done(first)
        third = self.start(self.ids["quota"])
        self.done(third)
        calls = [x for x in Client(self.fixture).request("GET", "/stats")["calls"] if x.get("model") == self.prefix + "-quota"]
        assert len(calls) - before == 2, len(calls) - before
        return {"acceptedRuns": [first, third], "rejectedRuns": [second, repeated], "errorCode": rejected["errorCode"], "providerCalls": len(calls) - before,
                "quotaNotificationCount": len(quota_alerts), "notificationId": quota_alerts[0]["id"]}

    def schedules(self):
        ids, evidence = [], []
        try:
            for kind in ("ONCE", "INTERVAL", "CRON"):
                body = {"name": self.prefix + "-" + kind, "resourceId": self.ids["simple"], "kind": kind,
                    "timeZone": "Asia/Shanghai", "misfirePolicy": "COALESCE", "overlapPolicy": "SKIP", "parameters": {"label": "scheduled"},
                    "at": (dt.datetime.now(dt.timezone.utc) + dt.timedelta(seconds=2)).isoformat(), "intervalSeconds": 2, "cron": "*/2 * * * * *"}
                schedule = self.alice.request("POST", "/api/schedules", body)
                ids.append(schedule["id"])
                triggers = wait(lambda: self.alice.request("GET", f"/api/schedules/{schedule['id']}/triggers"), lambda rows: any(x["status"] == "COMPLETED" for x in rows), timeout=20)
                self.alice.request("PUT", f"/api/schedules/{schedule['id']}", {"enabled": False})
                assert len({x["id"] for x in triggers}) == len(triggers)
                evidence.append({"kind": kind, "scheduleId": schedule["id"], "triggerIds": [x["id"] for x in triggers], "statuses": [x["status"] for x in triggers]})
            schedule = self.alice.request("POST", "/api/schedules", {"name": self.prefix + "-manual", "resourceId": self.ids["simple"],
                "kind": "INTERVAL", "intervalSeconds": 3600, "enabled": False})
            ids.append(schedule["id"])
            path = f"/api/schedules/{schedule['id']}/trigger"
            a = self.alice.request("POST", path, {"clientRequestId": self.prefix + "-trigger"})
            b = self.alice.request("POST", path, {"clientRequestId": self.prefix + "-trigger"})
            assert a["id"] == b["id"]
            wait(lambda: self.alice.request("GET", f"/api/schedules/{schedule['id']}/triggers"), lambda rows: len(rows) == 1 and rows[0]["status"] == "COMPLETED")
            evidence.append({"kind": "MANUAL", "scheduleId": schedule["id"], "triggerId": a["id"], "idempotent": True})
            return evidence
        finally:
            for sid in ids:
                self.alice.request("PUT", f"/api/schedules/{sid}", {"enabled": False})

    def before_restart(self):
        waiting = self.start(self.ids["human"])
        wait(lambda: self.run(waiting), lambda r: r["status"] == "WAITING_INPUT")
        assert (self.workspace_root / waiting).is_dir(), "人工等待工作区必须保留到重启"
        model_name = self.prefix + "-restart"
        model_count = lambda: len([x for x in Client(self.fixture).request("GET", "/stats")["calls"] if x.get("model") == model_name])
        before = model_count()
        session = self.session(self.ids["restart"])
        running = self.start(self.ids["restart"], session=session)
        wait(lambda: self.alice.request("GET", "/api/operations/usage"), lambda rows: any(x["runId"] == running and x["status"] == "RESERVED" for x in rows))
        # 必须确认夹具已接到请求，避免将重启前在途请求误判为重放。
        count = wait(model_count, lambda value: value > before)
        assert (self.workspace_root / running).is_dir(), "运行中工作区必须真实存在"
        queued = self.start(self.ids["restart"], session=session)
        assert self.run(queued)["status"] == "QUEUED"
        checkpoint = {"prefix": self.prefix, "waitingRun": waiting, "runningRun": running, "queuedRun": queued,
            "fixtureModel": model_name,
            "fixtureModelCallsBefore": count,
            "createdAt": dt.datetime.now(dt.timezone.utc).isoformat()}
        (OUT / "restart-checkpoint.json").write_text(json.dumps(checkpoint, indent=2) + "\n")
        return {**checkpoint, "nextAction": "Parent restarts backend, then run --phase after-restart; this script does not stop backend"}

    def after_restart(self):
        checkpoint = json.loads((OUT / "restart-checkpoint.json").read_text())
        statuses = {}
        for key in ("waitingRun", "runningRun", "queuedRun"):
            r = self.done(checkpoint[key], "INTERRUPTED")
            wait(lambda: (self.workspace_root / r["id"]).exists(), lambda exists: not exists, timeout=10)
            statuses[key] = {"runId": r["id"], "status": r["status"], "errorCode": r["errorCode"]}
        rows = self.alice.request("GET", "/api/operations/usage")
        assert all(x["status"] != "RESERVED" for x in rows if x["runId"] == checkpoint["runningRun"])
        stats = Client(self.fixture).request("GET", "/stats")
        count = len([x for x in stats["calls"] if x.get("model") == checkpoint["fixtureModel"]])
        assert count == checkpoint["fixtureModelCallsBefore"], count
        return {"runs": statuses, "providerReplayed": False, "modelCalls": count}


def main():
    """分阶段运行，重启只能由父代理在 before/after 之间完成。"""
    parser = argparse.ArgumentParser()
    parser.add_argument("--base-url", default="http://127.0.0.1:18080")
    parser.add_argument("--fixture-url", default="http://127.0.0.1:19104")
    parser.add_argument("--phase", choices=("all", "core", "before-restart", "after-restart"), default="core")
    args = parser.parse_args()
    OUT.mkdir(parents=True, exist_ok=True)
    try:
        a = Acceptance(args.base_url, args.fixture_url, args.phase)
        if args.phase == "after-restart":
            a.check("restart-interruption-no-replay", a.after_restart)
        else:
            if a.check("setup-newplatform-schema-and-fixture-resources", a.setup):
                if args.phase != "before-restart":
                    for name, fn in (("application-bearer-and-user-isolation", a.identity), ("edit-only-session-debug-boundary", a.edit_only_debug),
                        ("dag-condition-parallel-join-human-idempotency", a.dag),
                        ("session-serial-disconnect-reconnect-idempotency", a.serial_and_reconnect), ("explicit-cancel-releases-reservation", a.cancel),
                        ("native-agent-tool-loop-and-per-call-usage", a.native_tool), ("terminal-workspace-cleanup-and-wait-retention", a.workspace_cleanup),
                        ("sse-heartbeat-preserves-waiting-run", a.heartbeat),
                        ("quota-concurrent-reservation", a.quota), ("once-interval-cron-and-trigger-idempotency", a.schedules)):
                        a.check(name, fn)
                if args.phase in ("all", "before-restart"):
                    a.check("restart-checkpoint-prepared", a.before_restart)
        passed = sum(x["status"] == "PASS" for x in a.report["checks"])
        failed = sum(x["status"] == "FAIL" for x in a.report["checks"])
        a.report["invocation"].update(finishedAt=dt.datetime.now(dt.timezone.utc).isoformat(), exitCode=0 if failed == 0 else 1)
        a.report["counts"] = {"passed": passed, "failed": failed}
        a.save()
        print(f"RUNTIME_ACCEPTANCE_RESULT passed={passed} failed={failed} phase={args.phase}")
        return 0 if failed == 0 else 1
    except Exception as error:
        result = {"status": "BLOCKED", "errorType": type(error).__name__, "reason": str(error), "phase": args.phase,
            "cwd": str(pathlib.Path.cwd()), "command": [sys.executable, *sys.argv], "exitCode": 2}
        (OUT / "runtime-blocked.json").write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n")
        print(json.dumps(result, ensure_ascii=False))
        return 2


if __name__ == "__main__":
    sys.exit(main())
