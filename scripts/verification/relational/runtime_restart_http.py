#!/usr/bin/env python3
"""分阶段验收人工流程的重启恢复；只保存本脚本创建记录的安全元数据。"""

import argparse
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
# 证据与检查点只能写入本任务独占的目录，不保存请求正文和认证信息。
OUT = ROOT / "evidence/relational/runtime-restart"
TERMINAL = {"COMPLETED", "FAILED", "CANCELLED", "INTERRUPTED"}
FORBIDDEN_SESSION = "c2a7d1ed-0538-4aee-bbe5-8b067f2779ba"


class CheckFailure(Exception):
    """使用固定诊断码报告失败，避免把HTTP正文或凭证写入证据。"""


def require(condition, code):
    """按明确断言中止当前阶段，诊断码不得包含业务正文。"""
    if not condition:
        raise CheckFailure(code)


def digest(value):
    """稳定序列化后计算哈希，以元数据验证结构化字段和快照。"""
    return hashlib.sha256(json.dumps(value, sort_keys=True, separators=(",", ":"),
                                     ensure_ascii=False).encode()).hexdigest()


def timestamp():
    """返回UTC时间，关联重启前后的两次独立执行。"""
    return dt.datetime.now(dt.timezone.utc).isoformat()


def write_json(path, value):
    """仅在授权证据目录写入已筛选的安全元数据。"""
    require(path.resolve().is_relative_to(OUT.resolve()), "OUTPUT_OUTSIDE_AUTHORIZED_DIRECTORY")
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n")


class Client:
    """Cookie仅在进程内存中，两个阶段各自重新登录，不创建API凭证。"""

    def __init__(self, base):
        """固定目标HTTP服务并构造仅在内存中的Cookie容器。"""
        self.base = base.rstrip("/")
        self.opener = urllib.request.build_opener(
            urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))

    def request(self, method, path, body=None, stream=False):
        """调用指定合成记录接口；错误只暴露HTTP状态和程序错误码。"""
        require(FORBIDDEN_SESSION not in path, "FORBIDDEN_SESSION_ACCESS")
        data = None if body is None else json.dumps(body).encode()
        headers = {"Accept": "text/event-stream" if stream else "application/json"}
        if data is not None:
            headers["Content-Type"] = "application/json"
        try:
            response = self.opener.open(urllib.request.Request(
                self.base + path, data=data, headers=headers, method=method), timeout=15)
        except urllib.error.HTTPError as error:
            # 不读取/保存错误正文，服务可能在其中回显业务输入。
            status = error.code
            error.close()
            raise CheckFailure("HTTP_STATUS_" + str(status)) from None
        if response.status != 200:
            status = response.status
            response.close()
            raise CheckFailure("HTTP_STATUS_" + str(status))
        if stream:
            return response
        with response:
            return json.load(response)


def sse(response):
    """解析持久SSE业务帧；读取者在到达目标序号后关闭观察连接。"""
    data = []
    for raw in response:
        line = raw.decode().rstrip("\r\n")
        if not line:
            if data:
                yield json.loads("\n".join(data))
            data = []
        elif line.startswith("data:"):
            data.append(line[5:].lstrip())


def events_through(client, run_id, sequence):
    """仅读取本次Run到已知序号的事件，等待人工输入时也不会无限订阅。"""
    require(sequence > 0, "MISSING_EVENT_SEQUENCE")
    response = client.request("GET", f"/api/runs/{run_id}/events?after=0", stream=True)
    events = []
    try:
        for event in sse(response):
            require(event.get("runId") == run_id, "EVENT_RUN_MISMATCH")
            require(event.get("sequence") == len(events) + 1, "EVENT_SEQUENCE_GAP")
            events.append(event)
            if event["sequence"] >= sequence:
                break
    finally:
        response.close()
    require(len(events) == sequence, "INCOMPLETE_EVENT_REPLAY")
    return events


def wait_run(client, run_id, desired, timeout):
    """轮询本脚本创建的Run；遇到错误终态立即失败且不保存正文。"""
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        run = client.request("GET", f"/api/runs/{run_id}")
        if run.get("status") == desired:
            return run
        require(run.get("status") not in TERMINAL, "UNEXPECTED_TERMINAL_" + str(run.get("status")))
        time.sleep(0.15)
    raise CheckFailure("RUN_STATUS_TIMEOUT_" + desired)


def workflow_config():
    """仅用START/HUMAN/END验证真实执行链，不调用模型或外部工具。"""
    return {
        "nodes": [
            {"id": "start", "type": "START"},
            {"id": "human", "type": "HUMAN", "config": {
                "prompt": "Synthetic restart confirmation",
                "fields": [{"name": "answer", "label": "Synthetic answer",
                            "type": "string", "required": True}]}},
            {"id": "end", "type": "END", "inputMap": {
                "answer": "${nodes.human.output.answer}"}},
        ],
        "edges": [{"source": "start", "target": "human"},
                  {"source": "human", "target": "end"}],
    }


def published_snapshot(client, resource_id, version):
    """只读取本次合成资源的指定已发布版本，避免列举全量资源。"""
    versions = client.request("GET", f"/api/resources/{resource_id}/versions")
    matches = [value for value in versions if value.get("publishedVersion") == version]
    require(len(matches) == 1, "PUBLISHED_VERSION_MISSING_OR_DUPLICATE")
    require(matches[0].get("id") == resource_id, "PUBLISHED_RESOURCE_ID_MISMATCH")
    return matches[0]


def waiting_metadata(run, events):
    """确认等待节点与fields事件，返回无业务正文的持久化对照信息。"""
    require(run.get("status") == "WAITING_INPUT", "RUN_NOT_WAITING_INPUT")
    require(run.get("sessionId") != FORBIDDEN_SESSION, "FORBIDDEN_SESSION_ACCESS")
    require(run.get("nodes", {}).get("human", {}).get("status") == "WAITING_INPUT",
            "HUMAN_NODE_NOT_WAITING_INPUT")
    waiting = run.get("waitingInteractions", [])
    require(len(waiting) == 1, "WAITING_INTERACTION_COUNT_MISMATCH")
    required = [event for event in events if event.get("type") == "interaction.required"]
    require(len(required) == 1, "REQUIRED_EVENT_COUNT_MISMATCH")
    payload = required[0].get("payload", {})
    require(payload.get("interactionId") == waiting[0], "INTERACTION_ID_MISMATCH")
    fields = payload.get("fields")
    expected = workflow_config()["nodes"][1]["config"]["fields"]
    require(fields == expected, "PERSISTED_EVENT_FIELDS_MISMATCH")
    require(payload.get("status") == "WAITING", "INTERACTION_EVENT_NOT_WAITING")
    return {"runId": run["id"], "sessionId": run["sessionId"],
            "resourceId": run["resourceId"], "status": run["status"],
            "sequence": run["sequence"], "executionMode": run.get("executionMode"),
            "interactionId": waiting[0], "fieldsCount": len(fields),
            "fieldsSha256": digest(fields), "eventHistorySha256": digest(events),
            "eventTypes": [event["type"] for event in events],
            "nodeStatuses": {key: value.get("status") for key, value in run["nodes"].items()}}


def prepare(client, checkpoint_path, report, timeout):
    """创建独立合成记录并保存等待检查点；绝不自动重启服务或提交人工响应。"""
    require(not checkpoint_path.exists(), "CHECKPOINT_ALREADY_EXISTS")
    prefix = "restart-http-" + dt.datetime.now(dt.timezone.utc).strftime("%Y%m%dT%H%M%S") + "-" + uuid.uuid4().hex[:8]
    report["prefix"] = prefix
    resource = client.request("POST", "/api/resources", {
        "name": prefix, "type": "WORKFLOW", "config": workflow_config(), "bindings": []})
    report["resourceId"] = resource["id"]
    resource = client.request("POST", f"/api/resources/{resource['id']}/publish")
    version = resource["publishedVersion"]
    snapshot = published_snapshot(client, resource["id"], version)
    require(snapshot.get("config") == workflow_config(), "PUBLISHED_CONFIG_MISMATCH")
    session = client.request("POST", "/api/sessions", {"title": prefix, "agentId": resource["id"]})
    report["sessionId"] = session["id"]
    require(session["id"] != FORBIDDEN_SESSION, "FORBIDDEN_SESSION_ACCESS")
    response = client.request("POST", f"/api/sessions/{session['id']}/runs", {
        "resourceId": resource["id"], "input": "synthetic-restart-input", "attachmentIds": [],
        "clientRequestId": prefix + "-start", "debug": False}, stream=True)
    try:
        first = next(sse(response))
    finally:
        response.close()
    run_id = first["runId"]
    report["runId"] = run_id
    run = wait_run(client, run_id, "WAITING_INPUT", timeout)
    events = events_through(client, run_id, run["sequence"])
    metadata = waiting_metadata(run, events)
    require(metadata["sessionId"] == session["id"], "CREATED_SESSION_MISMATCH")
    require(metadata["resourceId"] == resource["id"], "CREATED_RESOURCE_MISMATCH")
    checkpoint = {"formatVersion": 1, "baseUrl": client.base, "prefix": prefix,
                  "preparedAt": timestamp(), "scriptSha256": report["scriptSha256"],
                  "waiting": metadata, "publishedVersion": version,
                  "publishedSnapshotSha256": digest(snapshot),
                  "publishedConfigSha256": digest(snapshot["config"])}
    write_json(checkpoint_path, checkpoint)
    report.update({"waiting": metadata, "publishedVersion": version,
                   "publishedSnapshotSha256": digest(snapshot), "status": "PREPARED",
                   "nextAction": "Parent restarts service, then explicitly authorizes verify"})


def verify(client, checkpoint_path, report, timeout):
    """重新登录后核对重启现场，再响应并检查完成及幂等；不启停服务。"""
    checkpoint = json.loads(checkpoint_path.read_text())
    require(checkpoint.get("formatVersion") == 1, "CHECKPOINT_FORMAT_MISMATCH")
    require(checkpoint.get("baseUrl") == client.base, "CHECKPOINT_SERVICE_MISMATCH")
    require(checkpoint.get("scriptSha256") == report["scriptSha256"], "SCRIPT_CHANGED_SINCE_PREPARE")
    old = checkpoint["waiting"]
    require(old["sessionId"] != FORBIDDEN_SESSION, "FORBIDDEN_SESSION_ACCESS")
    run_id, resource_id = old["runId"], old["resourceId"]
    report.update({"prefix": checkpoint["prefix"], "runId": run_id,
                   "sessionId": old["sessionId"], "resourceId": resource_id,
                   "interactionId": old["interactionId"], "preparedAt": checkpoint["preparedAt"]})
    run = client.request("GET", f"/api/runs/{run_id}")
    events = events_through(client, run_id, run["sequence"])
    restored = waiting_metadata(run, events)
    require(restored == old, "WAITING_STATE_CHANGED_ACROSS_RESTART")
    snapshot = published_snapshot(client, resource_id, checkpoint["publishedVersion"])
    require(digest(snapshot) == checkpoint["publishedSnapshotSha256"], "PUBLISHED_SNAPSHOT_CHANGED")
    require(digest(snapshot.get("config")) == checkpoint["publishedConfigSha256"], "PUBLISHED_CONFIG_CHANGED")
    report["restoredWaiting"] = restored
    report["restoredPublishedVersion"] = checkpoint["publishedVersion"]
    report["restoredPublishedSnapshotSha256"] = digest(snapshot)
    # 合成响应由程序确定，不读取任何用户会话；证据中只保留结果哈希。
    answer = checkpoint["prefix"] + "-confirmed"
    body = {"response": {"answer": answer}, "clientRequestId": checkpoint["prefix"] + "-response"}
    endpoint = f"/api/interactions/{old['interactionId']}/responses"
    accepted = client.request("POST", endpoint, body)
    require(accepted.get("status") == "ACCEPTED", "FIRST_RESPONSE_NOT_ACCEPTED")
    completed = wait_run(client, run_id, "COMPLETED", timeout)
    require(completed.get("result") == {"answer": answer}, "COMPLETED_RESULT_MISMATCH")
    require(completed.get("waitingInteractions") == [], "COMPLETED_HAS_WAITING_INTERACTIONS")
    require(all(node.get("status") == "COMPLETED" for node in completed["nodes"].values()),
            "COMPLETED_HAS_NONCOMPLETED_NODE")
    final_events = events_through(client, run_id, completed["sequence"])
    require(final_events[:len(events)] == events, "PRE_RESTART_EVENTS_CHANGED")
    require(sum(event["type"] == "interaction.responded" for event in final_events) == 1,
            "RESPONSE_EVENT_COUNT_MISMATCH")
    require(sum(event["type"] == "run.completed" for event in final_events) == 1,
            "COMPLETION_EVENT_COUNT_MISMATCH")
    duplicate = client.request("POST", endpoint, body)
    require(duplicate.get("status") == "ALREADY_ACCEPTED", "DUPLICATE_RESPONSE_NOT_IDEMPOTENT")
    repeated = client.request("GET", f"/api/runs/{run_id}")
    require(repeated == completed, "DUPLICATE_RESPONSE_CHANGED_RUN")
    repeated_events = events_through(client, run_id, repeated["sequence"])
    require(repeated_events == final_events, "DUPLICATE_RESPONSE_CHANGED_EVENTS")
    report.update({"status": "PASS", "finalStatus": completed["status"],
                   "finalSequence": completed["sequence"], "resultSha256": digest(completed["result"]),
                   "eventTypes": [event["type"] for event in final_events],
                   "interactionRespondedCount": 1, "runCompletedCount": 1,
                   "duplicateResponseStatus": duplicate["status"], "duplicateChangedRun": False})


def main():
    """执行显式选择的单个阶段，输出可审计结果和非零失败退出码。"""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--phase", required=True, choices=["prepare", "verify"])
    parser.add_argument("--base", default="http://127.0.0.1:18080")
    parser.add_argument("--checkpoint", default=str(OUT / "checkpoint.json"))
    parser.add_argument("--timeout", type=float, default=40)
    args = parser.parse_args()
    checkpoint_path = pathlib.Path(args.checkpoint).resolve()
    require(checkpoint_path.is_relative_to(OUT.resolve()), "CHECKPOINT_OUTSIDE_AUTHORIZED_DIRECTORY")
    report = {"phase": args.phase, "baseUrl": args.base.rstrip("/"), "startedAt": timestamp(),
              "cwd": str(pathlib.Path.cwd()), "command": [sys.executable, *sys.argv],
              "checkpoint": str(checkpoint_path.relative_to(ROOT)),
              "scriptSha256": hashlib.sha256(pathlib.Path(__file__).read_bytes()).hexdigest(),
              "sourceSha256": {str(path.relative_to(ROOT)): hashlib.sha256(path.read_bytes()).hexdigest()
                               for path in [ROOT / "server/src/main/java/com/shenzhenenergy/newplatform/runtime" / name
                                            for name in ("RuntimeController.java", "RunService.java", "WorkflowEngine.java")]},
              "evidenceBoundary": {
                  "credentials": "memory only; each phase performs a fresh login",
                  "fields": "persisted interaction.required event replay; no interaction detail HTTP endpoint",
                  "snapshot": "published resource version hash plus resumed workflow result; Run API hides internal resources",
                  "restart": "performed and evidenced by parent outside this script",
                  "records": "only IDs created in this checkpoint; no session/run collection endpoint"}}
    exit_code = 0
    try:
        client = Client(args.base)
        health = client.request("GET", "/api/health")
        require(health.get("application") == "newplatform", "HEALTH_APPLICATION_MISMATCH")
        require(health.get("schema") == "newplatform", "HEALTH_SCHEMA_MISMATCH")
        client.request("POST", "/api/auth/login", {"userId": "admin"})
        report["freshLogin"] = True
        (prepare if args.phase == "prepare" else verify)(client, checkpoint_path, report, args.timeout)
    except Exception as error:
        exit_code = 1
        report.update({"status": "FAIL", "errorType": type(error).__name__,
                       "errorCode": str(error) if isinstance(error, CheckFailure) else "UNEXPECTED_EXCEPTION"})
    report.update({"finishedAt": timestamp(), "exitCode": exit_code})
    result_path = OUT / (args.phase + "-results.json")
    write_json(result_path, report)
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return exit_code


if __name__ == "__main__":
    sys.exit(main())
