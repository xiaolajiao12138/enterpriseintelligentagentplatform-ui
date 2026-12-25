#!/usr/bin/env python3
"""真实HTTP/SQL/AG-UI联调；提供者与材料均为本轮合成夹具，不代表外部系统验收。"""
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
from http.cookiejar import CookieJar
import hashlib
import json
from pathlib import Path
import secrets
import subprocess
import sys
import time
import traceback
import urllib.error
import urllib.request
import uuid

RUNTIME = Path(sys.argv[1])
EVIDENCE = Path(sys.argv[2])
SETTINGS = json.loads((RUNTIME / "settings.json").read_text())
BASE = f"http://127.0.0.1:{SETTINGS['backendPort']}/api"
PROVIDER = f"http://127.0.0.1:{SETTINGS['providerPort']}"
RESULTS = []
TRANSCRIPT = []
TRANSCRIPT_NAME = "http-transcript.json"
CATALOG = "urn:newplatform:a2ui:resource-creation:0.8:1"


def write_json(name, value):
    (EVIDENCE / name).write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n")


class Client:
    def __init__(self):
        self.cookies = CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.cookies))

    def request(self, path, body=None, method=None, expected=200):
        payload = None if body is None else json.dumps(body).encode()
        request = urllib.request.Request(BASE + path, payload, {"Content-Type": "application/json"}, method=method or ("POST" if body is not None else "GET"))
        try:
            response = self.opener.open(request, timeout=30)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            raw = response.read().decode()
            value = json.loads(raw) if raw else None
            TRANSCRIPT.append(dict(method=request.method, path=path, status=response.code, response=value if path != "/credentials" else {"saved": response.code == 200}))
            write_json(TRANSCRIPT_NAME, TRANSCRIPT)
            assert response.code == expected, f"{request.method} {path}: expected {expected}, actual {response.code}: {value}"
            return value

    def login(self, user):
        return self.request("/auth/login", {"userId": user})

    def upload(self, filename, content):
        boundary = "creation-integration-" + secrets.token_hex(8)
        payload = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{filename}"\r\nContent-Type: text/plain\r\n\r\n'.encode()
                   + content + f"\r\n--{boundary}--\r\n".encode())
        request = urllib.request.Request(BASE + "/files", payload, {"Content-Type": "multipart/form-data; boundary=" + boundary})
        with self.opener.open(request, timeout=30) as response:
            assert response.status == 200
            return json.load(response)

    def stream(self, path, body=None, stop_on_wait=True):
        request = urllib.request.Request(BASE + path, None if body is None else json.dumps(body).encode(),
                                         {"Content-Type": "application/json", "Accept": "text/event-stream"})
        events = []
        with self.opener.open(request, timeout=45) as response:
            for raw in response:
                line = raw.decode().strip()
                if not line.startswith("data:"):
                    continue
                event = json.loads(line[5:])
                events.append(event)
                if event.get("type") in ("RUN_FINISHED", "RUN_ERROR"):
                    break
                if stop_on_wait and event.get("type") == "CUSTOM" and event.get("name") == "platform.interaction":
                    break
                if stop_on_wait and event.get("type") == "interaction.required":
                    break
                if event.get("type") in ("run.completed", "run.failed", "run.cancelled", "run.interrupted"):
                    break
        return events


def check(name, work):
    try:
        details = work()
        result = dict(case=name, status="PASS", details=details)
    except Exception as error:
        result = dict(case=name, status="FAIL", error=str(error), exception=type(error).__name__, traceback=traceback.format_exc())
    RESULTS.append(result)
    write_json("http-results.json", RESULTS)
    print(json.dumps(result, ensure_ascii=False), flush=True)
    return result


def control(**settings):
    request = urllib.request.Request(PROVIDER + "/control", json.dumps(settings).encode(), {"Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=5) as response:
        assert response.status == 200


def sql(statement):
    completed = subprocess.run(["docker", "exec", "-i", SETTINGS["container"], "psql", "-X", "-qAt", "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", SETTINGS["database"]],
                               input="SET search_path TO newplatform; " + statement, text=True, capture_output=True, timeout=30)
    assert completed.returncode == 0, completed.stderr
    with (EVIDENCE / "sql-readback.log").open("a") as output:
        output.write(statement + "\n" + completed.stdout + "\n")
    return completed.stdout.strip()


def wait_run(client, run_id, statuses=("WAITING_INPUT", "COMPLETED", "FAILED", "CANCELLED", "INTERRUPTED")):
    for attempt in range(240):
        run = client.request("/runs/" + run_id)
        if run["status"] in statuses:
            return run
        time.sleep(0.1)
    raise AssertionError(f"run {run_id} did not reach {statuses}")


def plan(resource_type, payload, operation="CREATE_RESOURCE", step_key="main"):
    return dict(resourceType=resource_type, steps=[dict(stepKey=step_key, operationKind=operation, resourceType=resource_type, payload=payload, dependsOn=[])], missing=[], sources={"purpose": "本轮合成测试夹具"})


def input_body(session_id, model_id, key=None, text="请创建本轮合成测试资源"):
    request_id = key or str(uuid.uuid4())
    return dict(protocolVersion="1.0", threadId=session_id, runId=request_id, state={}, messages=[dict(id="message-" + request_id, role="user", content=text)], tools=[], context=[],
                forwardedProps=dict(resourceId=model_id, attachmentIds=[], creationContext={}, protocols=dict(agUi="1.0", a2ui="0.8", catalogId=CATALOG)))


def begin(client, model_id, proposal_plan):
    control(mode="plan", plan=proposal_plan)
    session = client.request("/sessions", {"title": "CONTINUE-INTEGRATION-01", "agentId": ""})
    body = input_body(session["id"], model_id)
    events = client.stream(f"/ag-ui/sessions/{session['id']}/runs", body)
    write_json(f"events-{body['runId']}.json", events)
    assert events, "No AG-UI events"
    run_id = events[0]["metadata"]["businessRunId"]
    run = wait_run(client, run_id)
    assert run["status"] == "WAITING_INPUT", f"Expected preview; got {run}"
    snapshots = [event["snapshot"]["creation"] for event in events if event["type"] == "STATE_SNAPSHOT"]
    assert snapshots, f"No creation snapshot: {run}"
    proposal = client.request("/creation-proposals/" + snapshots[-1]["proposalId"])
    return session, body, run_id, proposal, events


def action_body(proposal, name, context=None, key=None):
    return dict(interactionId=proposal["interactionId"], proposalRevision=proposal["revision"], proposalHash=proposal["hash"], clientRequestId=key or str(uuid.uuid4()),
                message=dict(userAction=dict(name=name, surfaceId=proposal["surfaceId"], sourceComponentId=name,
                            timestamp="2026-11-03T15:00:00Z", context={"proposalId": proposal["proposalId"], "revision": proposal["revision"], "hash": proposal["hash"], **(context or {})})))


def send_action(client, proposal, name, context=None, key=None, expected=200):
    body = action_body(proposal, name, context, key)
    value = client.request(f"/creation-proposals/{proposal['proposalId']}/actions", body, expected=expected)
    return body, value


def setup():
    admin = Client()
    admin.login("admin")
    admin.request("/credentials", {"name": "creation.integration", "value": secrets.token_urlsafe(24)})
    model = admin.request("/resources", dict(type="MODEL", name="本机受控协议夹具（非真实模型）", ownerOrgId="group", config=dict(provider="OPENAI", baseUrl=PROVIDER + "/v1", model="creation-integration-controlled", capabilities=["CHAT"], credentialRef="DB:creation.integration")))
    model = admin.request(f"/resources/{model['id']}/publish", {})
    agent = admin.request("/resources", dict(type="AGENT", name="本轮计划依赖夹具", ownerOrgId="group", config=dict(modelId=model["id"], systemPrompt="只用于本机隔离测试")))
    agent = admin.request(f"/resources/{agent['id']}/publish", {})
    outsider = Client()
    outsider.login("alice")
    private = dict(modelId=model["id"], agentId=agent["id"], baseUrl=BASE, frontendUrl=f"http://127.0.0.1:{SETTINGS['frontendPort']}")
    (RUNTIME / "fixtures.json").write_text(json.dumps(private))
    (RUNTIME / "fixtures.json").chmod(0o600)
    return admin, outsider, model["id"], agent["id"]


def tool_payload(name="隔离合成HTTP工具"):
    return dict(name=name, config=dict(kind="HTTP", readOnly=True, url=PROVIDER + "/query", method="GET", inputSchema={"type": "object"}, outputSchema={"type": "object"}, timeoutSeconds=10))


def main():
    admin, outsider, model_id, agent_id = setup()

    def creation_idempotency():
        before = int(sql("SELECT count(*) FROM asset_resource;"))
        session, original_input, run_id, proposal, events = begin(admin, model_id, plan("TOOL", tool_payload()))
        assert int(sql("SELECT count(*) FROM asset_resource;")) == before, "Planning saved a resource before confirmation"
        outsider.request("/creation-proposals/" + proposal["proposalId"], expected=403)
        outsider.request("/runs/" + run_id, expected=403)
        stale = action_body(proposal, "confirm_create")
        stale["proposalHash"] = "0" * 64
        admin.request(f"/creation-proposals/{proposal['proposalId']}/actions", stale, expected=409)
        body = action_body(proposal, "confirm_create")
        with ThreadPoolExecutor(max_workers=2) as pool:
            replies = list(pool.map(lambda _index: admin.request(f"/creation-proposals/{proposal['proposalId']}/actions", body), range(2)))
        assert replies[0] == replies[1], "Duplicate confirmation returned different receipts"
        finished = wait_run(admin, run_id, ("COMPLETED", "FAILED", "CANCELLED"))
        assert finished["status"] == "COMPLETED", finished
        detail = admin.request("/creation-proposals/" + proposal["proposalId"])
        assert detail["steps"][0]["status"] == "SUCCEEDED", detail
        target = detail["steps"][0]["targetId"]
        resource = admin.request("/resources/" + target)
        assert resource["status"] == "DRAFT" and resource["publishedVersion"] == 0, resource
        assert int(sql("SELECT count(*) FROM asset_resource;")) == before + 1
        assert sql(f"SELECT step_status,target_id FROM runtime_creation_step WHERE proposal_id='{proposal['proposalId']}';") == f"SUCCEEDED|{target}"
        duplicate = admin.stream(f"/ag-ui/sessions/{session['id']}/runs", original_input)
        assert duplicate[0]["metadata"]["businessRunId"] == run_id
        original_input["messages"][-1]["content"] += "变更"
        admin.request(f"/ag-ui/sessions/{session['id']}/runs", original_input, expected=409)
        admin.request(f"/creation-proposals/{proposal['proposalId']}/actions", {**body, "clientRequestId": str(uuid.uuid4())}, expected=409)
        assert int(sql(f"SELECT count(*) FROM runtime_event WHERE run_id='{run_id}' AND event_type='run.completed';")) == 1
        return dict(runId=run_id, proposalId=proposal["proposalId"], targetId=target, concurrentDuplicateConfirm="same receipt; exactly one SQL resource", outsider="403", draft=True, publishedVersion=0)

    check("I-01-planning-permission-stale-concurrent-confirm-idempotency", creation_idempotency)

    def create_agent():
        _, _, run_id, proposal, _ = begin(admin, model_id, plan("AGENT", dict(name="本轮对话草稿智能体", config=dict(modelId=model_id, systemPrompt="只使用合成数据回答"))))
        send_action(admin, proposal, "confirm_create")
        finished = wait_run(admin, run_id, ("COMPLETED", "FAILED"))
        assert finished["status"] == "COMPLETED", finished
        detail = admin.request("/creation-proposals/" + proposal["proposalId"])
        target = detail["steps"][0]["targetId"]
        resource = admin.request("/resources/" + target)
        assert resource["status"] == "DRAFT" and resource["publishedVersion"] == 0
        return dict(runId=run_id, targetId=target, status=resource["status"], bindings=resource.get("bindings"))

    check("I-02-agent-draft-domain-sql", create_agent)

    def cancellation_continuation():
        _, _, run_id, proposal, _ = begin(admin, model_id, plan("TOOL", tool_payload("取消后续办草稿")))
        admin.request(f"/runs/{run_id}/cancel", {})
        cancelled = wait_run(admin, run_id, ("CANCELLED",))
        frozen = cancelled.get("result", {}).get("creation", {})
        current = admin.request("/creation-proposals/" + proposal["proposalId"])
        assert current["allowedActions"] == [] and current["canContinue"]
        key = str(uuid.uuid4())
        body = dict(sourceBusinessRunId=run_id, proposalRevision=current["revision"], proposalHash=current["hash"], clientRequestId=key, action="continue_remaining")
        first = admin.request(f"/creation-proposals/{proposal['proposalId']}/continuations", body)
        again = admin.request(f"/creation-proposals/{proposal['proposalId']}/continuations", body)
        assert first["businessRunId"] == again["businessRunId"] and first["businessRunId"] != run_id
        new_run = wait_run(admin, first["businessRunId"])
        assert new_run["status"] == "WAITING_INPUT", new_run
        new_proposal = admin.request("/creation-proposals/" + proposal["proposalId"])
        assert new_proposal["revision"] > current["revision"]
        send_action(admin, new_proposal, "confirm_create")
        finished = wait_run(admin, first["businessRunId"], ("COMPLETED", "FAILED"))
        assert finished["status"] == "COMPLETED", finished
        old = admin.request("/runs/" + run_id)
        assert old["result"]["creation"] == frozen, "Old terminal receipt was changed by continuation"
        return dict(cancelledRunId=run_id, continuedRunId=first["businessRunId"], sameProposal=True, needsNewConfirmation=True, frozenOldReceipt=True)

    check("I-03-stop-terminal-frozen-continuation", cancellation_continuation)

    def schedule_disabled():
        payload = dict(name="本轮不启用计划", resourceId=agent_id, input="合成输入", kind="INTERVAL", intervalSeconds=60, timeZone="Asia/Shanghai", misfirePolicy="SKIP", overlapPolicy="SKIP", maxQueued=1, enabled=False)
        _, _, run_id, proposal, _ = begin(admin, model_id, plan("SCHEDULE", payload, "SAVE_SCHEDULE"))
        send_action(admin, proposal, "confirm_create")
        finished = wait_run(admin, run_id, ("COMPLETED", "FAILED"))
        assert finished["status"] == "COMPLETED", finished
        detail = admin.request("/creation-proposals/" + proposal["proposalId"])
        target = detail["steps"][0]["targetId"]
        schedule = admin.request("/schedules/" + target)
        assert schedule["enabled"] is False
        return dict(runId=run_id, targetId=target, enabled=False, kind=schedule["kind"], notTriggered="no explicit trigger; scheduler disabled")

    check("I-04-schedule-domain-enabled-false", schedule_disabled)

    def model_unsupported_standard():
        control(mode="reject")
        session = admin.request("/sessions", {"title": "同模型仅问答", "agentId": ""})
        body = input_body(session["id"], model_id)
        events = admin.stream(f"/ag-ui/sessions/{session['id']}/runs", body)
        assert events[-1]["type"] == "RUN_ERROR" and events[-1]["code"] == "CREATION_MODEL_UNSUPPORTED", events
        request_id = str(uuid.uuid4())
        standard = admin.stream(f"/sessions/{session['id']}/runs", dict(resourceId=model_id, input="同一模型纯问答", attachmentIds=[], clientRequestId=request_id))
        assert any(event.get("type") == "run.completed" for event in standard), standard
        records = [json.loads(line) for line in (RUNTIME / "provider-requests.jsonl").read_text().splitlines()]
        assert records[-1]["model"] == "creation-integration-controlled" and not records[-1]["hasTools"] and not records[-1]["hasToolHistory"]
        return dict(assistedError="CREATION_MODEL_UNSUPPORTED", standard="COMPLETED", sameModel=True, textOnlyWire=True)

    check("I-05-unsupported-explicit-standard-same-model", model_unsupported_standard)

    def java_tool():
        candidates = admin.request("/java-tools")
        candidate = next(item for item in candidates if item.get("handlerId", item.get("id")) == "current_identity")
        payload = dict(name="本轮Java身份工具草稿", config=dict(kind="JAVA", handlerId="current_identity", readOnly=True,
                        inputSchema=candidate["inputSchema"], outputSchema={"type": "object"}, timeoutSeconds=10))
        _, _, run_id, proposal, _ = begin(admin, model_id, plan("TOOL", payload))
        send_action(admin, proposal, "confirm_create")
        finished = wait_run(admin, run_id, ("COMPLETED", "FAILED"))
        assert finished["status"] == "COMPLETED", finished
        detail = admin.request("/creation-proposals/" + proposal["proposalId"])
        target = detail["steps"][0]["targetId"]
        resource = admin.request("/resources/" + target)
        assert resource["status"] == "DRAFT" and resource["config"]["handlerId"] == "current_identity"
        return dict(runId=run_id, targetId=target, handlerId="current_identity", domainSaved=True, notPublishedOrInvoked=True)

    check("I-06-registered-java-handler-draft", java_tool)

    def parent_child():
        proposal_plan = plan("AGENT", {})
        child = dict(stepKey="child", operationKind="CREATE_RESOURCE", resourceType="TOOL", payload=tool_payload("父子链子草稿"), dependsOn=[])
        parent = dict(stepKey="parent", operationKind="CREATE_RESOURCE", resourceType="AGENT", payload=dict(name="父子链父草稿", config=dict(modelId=model_id, systemPrompt="本轮父子合成输入"), explicitBindings=["step:child"]), dependsOn=["child"])
        proposal_plan["steps"] = [child, parent]
        _, _, run_id, proposal, _ = begin(admin, model_id, proposal_plan)
        send_action(admin, proposal, "confirm_create")
        finished = wait_run(admin, run_id, ("COMPLETED", "FAILED"))
        assert finished["status"] == "COMPLETED", finished
        detail = admin.request("/creation-proposals/" + proposal["proposalId"])
        assert [step["status"] for step in detail["steps"]] == ["SUCCEEDED", "SUCCEEDED"], detail
        children = {step["stepKey"]: step["targetId"] for step in detail["steps"]}
        parent_resource = admin.request("/resources/" + children["parent"])
        assert children["child"] in parent_resource["explicitBindings"]
        assert parent_resource["status"] == "DRAFT" and parent_resource["publishedVersion"] == 0
        return dict(runId=run_id, targetIds=children, realDomainDependencyBound=True, bothRemainDraft=True)

    check("I-07-ordered-child-parent-real-domain", parent_child)

    def skill_generated():
        proposal_plan = plan("SKILL", dict(name="本轮原生规则Skill", description="隔离合成规则", config={}))
        markdown = "---\nname: creation-integration-skill\ndescription: 本轮隔离合成规则\n---\n\n只回答本轮合成测试资料，不执行外部调用。\n"
        proposal_plan["steps"].append(dict(stepKey="package", operationKind="IMPORT_SKILL", resourceType="SKILL", payload=dict(resourceId="step:main", skillMarkdown=markdown), dependsOn=["main"]))
        _, _, run_id, proposal, _ = begin(admin, model_id, proposal_plan)
        send_action(admin, proposal, "confirm_create")
        finished = wait_run(admin, run_id, ("COMPLETED", "FAILED"))
        assert finished["status"] == "COMPLETED", finished
        detail = admin.request("/creation-proposals/" + proposal["proposalId"])
        assert all(step["status"] == "SUCCEEDED" for step in detail["steps"]), detail
        package = next(step for step in detail["steps"] if step["stepKey"] == "package")
        assert package["targetVersionId"] and package["result"]["zipSha256"]
        return dict(runId=run_id, targetId=package["targetId"], targetVersionId=package["targetVersionId"], zipSha256=package["result"]["zipSha256"], material="authored synthetic native SKILL.md; not user's original ZIP")

    check("I-08-native-skill-generated-package-storage", skill_generated)

    def knowledge_empty():
        _, _, run_id, proposal, _ = begin(admin, model_id, plan("KNOWLEDGE", dict(name="本轮明确空库草稿", config={})))
        assert proposal["phase"] == "COLLECTING" and proposal["plan"]["missing"]
        send_action(admin, proposal, "confirm_create", expected=422)
        send_action(admin, proposal, "update_proposal", dict(planJson=json.dumps(proposal["plan"], ensure_ascii=False), fields={"main_emptyKnowledge": True}))
        wait_run(admin, run_id)
        updated = admin.request("/creation-proposals/" + proposal["proposalId"])
        assert updated["revision"] == proposal["revision"] + 1 and updated["phase"] == "WAITING_CONFIRMATION", updated
        send_action(admin, updated, "confirm_create")
        finished = wait_run(admin, run_id, ("COMPLETED", "FAILED"))
        assert finished["status"] == "COMPLETED", finished
        detail = admin.request("/creation-proposals/" + proposal["proposalId"])
        saved = detail["steps"][0]
        assert saved["status"] == "SUCCEEDED" and "空库" in saved["result"]["notice"]
        return dict(runId=run_id, targetId=saved["targetId"], initialMissingBlocked=True, explicitEmptyChoice=True, retrievableKnowledgeNotClaimed=True)

    check("I-09-empty-knowledge-explicit-choice", knowledge_empty)

    def knowledge_history_delete():
        uploaded = admin.upload("creation-integration-synthetic.txt", "本轮合成材料：仅用于HTTP/SQL删除历史投影验证。\n".encode())
        proposal_plan = plan("KNOWLEDGE", dict(name="本轮合成材料知识库", config={}))
        proposal_plan["steps"].append(dict(stepKey="document", operationKind="ATTACH_KNOWLEDGE", resourceType="KNOWLEDGE", payload=dict(resourceId="step:main", fileId=uploaded["id"], shareConfirmed=False), dependsOn=["main"]))
        session, _, run_id, proposal, _ = begin(admin, model_id, proposal_plan)
        assert proposal["phase"] == "COLLECTING"
        send_action(admin, proposal, "update_proposal", dict(planJson=json.dumps(proposal["plan"], ensure_ascii=False), fields={"document_shareConfirmed": True}))
        wait_run(admin, run_id)
        updated = admin.request("/creation-proposals/" + proposal["proposalId"])
        assert updated["phase"] == "WAITING_CONFIRMATION", updated
        send_action(admin, updated, "confirm_create")
        finished = wait_run(admin, run_id, ("COMPLETED", "FAILED"))
        assert finished["status"] == "COMPLETED", finished
        detail = admin.request("/creation-proposals/" + proposal["proposalId"])
        material = next(step for step in detail["steps"] if step["stepKey"] == "document")
        assert material["status"] == "SUCCEEDED" and material["documentId"] and material["jobId"], material
        original = sql(f"SELECT md5(result_data) FROM runtime_run WHERE id='{run_id}';")
        admin.request(f"/knowledge-spaces/{material['targetId']}/documents/{material['documentId']}", method="DELETE")
        reread = admin.request("/runs/" + run_id)
        history = admin.request("/runs")
        paged = admin.request("/runs?page=1&pageSize=100")
        projected = next(step for step in reread["result"]["creation"]["steps"] if step["stepKey"] == "document")
        assert projected["status"] == "SUCCEEDED" and projected["documentId"] == material["documentId"]
        assert projected["currentProcessing"]["availability"] == "DOCUMENT_UNAVAILABLE", projected
        assert original == sql(f"SELECT md5(result_data) FROM runtime_run WHERE id='{run_id}';")
        replay = admin.stream(f"/ag-ui/runs/{run_id}/events", stop_on_wait=False)
        assert replay[-1]["type"] == "RUN_FINISHED", replay[-1]
        write_json("deleted-document-terminal-replay.json", replay)
        return dict(runId=run_id, targetId=material["targetId"], documentId=material["documentId"], jobId=material["jobId"], historyDetailListPageReplay="200", availability="DOCUMENT_UNAVAILABLE", persistentReceiptUnchanged=True, indexing="not accepted; no real embedding/Qdrant")

    check("I-10-synthetic-attachment-delete-history-real-sql", knowledge_history_delete)

    def standard_idempotency_ownership():
        control(mode="text")
        session = admin.request("/sessions", {"title": "纯问答幂等和归属", "agentId": ""})
        key = str(uuid.uuid4())
        body = dict(resourceId=model_id, input="本轮合成纯问答", attachmentIds=[], clientRequestId=key)
        events = admin.stream(f"/sessions/{session['id']}/runs", body)
        run_id = events[0]["runId"]
        assert any(event.get("type") == "run.completed" for event in events)
        repeated = admin.stream(f"/sessions/{session['id']}/runs", body)
        assert repeated[0]["runId"] == run_id
        assert sql(f"SELECT count(*) FROM runtime_run WHERE session_id='{session['id']}' AND client_request_id='{key}';") == "1"
        outsider.request("/runs/" + run_id, expected=403)
        outsider.request("/sessions/" + session["id"], expected=403)
        admin.request(f"/sessions/{session['id']}/runs", {**body, "input": "同键不同输入"}, expected=409)
        return dict(runId=run_id, duplicate="same SQL run", changedPayload="409", outsiderSessionRun="403")

    check("I-11-standard-real-request-idempotency-ownership", standard_idempotency_ownership)

    def active_disconnect_and_cancel():
        before = sql("SELECT count(*) FROM asset_resource;")
        control(mode="hold", seconds=60)
        session = admin.request("/sessions", {"title": "断观察不取消，显式停止", "agentId": ""})
        body = input_body(session["id"], model_id, text="本轮合成挂起请求")
        request = urllib.request.Request(BASE + f"/ag-ui/sessions/{session['id']}/runs", json.dumps(body).encode(), {"Content-Type": "application/json"})
        with admin.opener.open(request, timeout=20) as response:
            for raw in response:
                line = raw.decode().strip()
                if line.startswith("data:"):
                    event = json.loads(line[5:])
                    run_id = event["metadata"]["businessRunId"]
                    break
        active = wait_run(admin, run_id, ("RUNNING",))
        assert active["status"] == "RUNNING"
        admin.request(f"/runs/{run_id}/cancel", {})
        cancelled = wait_run(admin, run_id, ("CANCELLED",))
        assert sql(f"SELECT count(*) FROM runtime_event WHERE run_id='{run_id}' AND event_type='run.cancelled';") == "1"
        assert sql("SELECT count(*) FROM asset_resource;") == before
        return dict(runId=run_id, executionMode="ASSISTED_CREATION", observerClosedWithoutCancel=True, explicitStop=cancelled["status"], terminalEventCount=1, noBusinessWrite=True, proposalState="none; proposal-dependent stop remains blocked if I-03 fails")

    check("I-12-active-assisted-disconnect-explicit-stop", active_disconnect_and_cancel)

    def workflow_interaction_regression():
        graph = dict(nodes=[dict(id="start", type="START"), dict(id="human", type="HUMAN", config=dict(prompt="本轮原工作流人工确认回归")),
                            dict(id="end", type="END", inputMap={"answer": "${nodes.human.output}"})],
                     edges=[dict(source="start", target="human"), dict(source="human", target="end")])
        workflow = admin.request("/resources", dict(type="WORKFLOW", name="本轮原人工交互草稿回归", config=graph))
        assert workflow["status"] == "DRAFT" and workflow["publishedVersion"] == 0
        session = admin.request("/sessions", dict(title="本轮草稿工作流调试", agentId=workflow["id"]))
        events = admin.stream(f"/sessions/{session['id']}/runs", dict(resourceId=workflow["id"], input="合成人工确认", attachmentIds=[], clientRequestId=str(uuid.uuid4()), debug=True))
        run_id = events[0]["runId"]
        waiting = wait_run(admin, run_id)
        assert waiting["status"] == "WAITING_INPUT", waiting
        interaction_id = waiting["waitingInteractions"][0]
        relation = sql(f"SELECT interaction_kind,node_id,creation_proposal_id IS NULL,creation_revision IS NULL FROM runtime_interaction WHERE id='{interaction_id}';")
        assert relation == "WORKFLOW|human|t|t", relation
        assert sql(f"SELECT count(*) FROM runtime_node_run WHERE run_id='{run_id}' AND node_id='human';") == "1"
        outsider.request(f"/interactions/{interaction_id}/responses", dict(response={"approved": True}, clientRequestId=str(uuid.uuid4())), expected=403)
        body = dict(response={"approved": True}, clientRequestId=str(uuid.uuid4()))
        with ThreadPoolExecutor(max_workers=2) as pool:
            statuses = list(pool.map(lambda _index: admin.request(f"/interactions/{interaction_id}/responses", body)["status"], range(2)))
        assert sorted(statuses) == ["ACCEPTED", "ALREADY_ACCEPTED"], statuses
        completed = wait_run(admin, run_id, ("COMPLETED", "FAILED"))
        assert completed["status"] == "COMPLETED" and completed["result"]["answer"] == {"approved": True}, completed
        assert sql(f"SELECT count(*) FROM runtime_event WHERE run_id='{run_id}' AND event_type='interaction.responded';") == "1"
        return dict(runId=run_id, workflowId=workflow["id"], mode="DRAFT diagnosticScope; not published", relation=relation, duplicateResponses=statuses, originalForeignKeyRetained=True)

    check("I-13-original-workflow-human-http-sql", workflow_interaction_regression)

    def domain_receipt_atomicity():
        before = sql("SELECT count(*) FROM asset_resource;")
        _, _, run_id, proposal, _ = begin(admin, model_id, plan("TOOL", tool_payload("本轮回执写失败须回滚草稿")))
        proposal_id = proposal["proposalId"]
        sql(f"""CREATE FUNCTION creation_integration_receipt_fail() RETURNS trigger AS $$
BEGIN
IF NEW.proposal_id='{proposal_id}' AND NEW.step_status='SUCCEEDED' THEN
RAISE EXCEPTION 'synthetic receipt write failure';
END IF;
RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER creation_integration_receipt_fail BEFORE UPDATE ON runtime_creation_step
FOR EACH ROW EXECUTE PROCEDURE creation_integration_receipt_fail();""")
        try:
            send_action(admin, proposal, "confirm_create")
            finished = wait_run(admin, run_id, ("COMPLETED", "FAILED"))
            assert finished["status"] == "FAILED", finished
            assert sql("SELECT count(*) FROM asset_resource;") == before, "Domain save survived a failed step receipt transaction"
            detail = admin.request("/creation-proposals/" + proposal_id)
            failed = detail["steps"][0]
            assert failed["status"] == "FAILED" and failed["errorCode"] == "CREATION_STEP_FAILED" and not failed.get("targetId"), failed
            assert sql(f"SELECT count(*) FROM runtime_event WHERE run_id='{run_id}' AND event_type='run.failed';") == "1"
        finally:
            sql("DROP TRIGGER creation_integration_receipt_fail ON runtime_creation_step; DROP FUNCTION creation_integration_receipt_fail();")
        return dict(runId=run_id, proposalId=proposal_id, injection="owned empty DB trigger rejects SUCCEEDED receipt after actual domain insert", resourceCountUnchanged=True, failedStepHasNoTarget=True, triggerRemoved=True)

    check("I-14-real-domain-step-receipt-transaction-rollback", domain_receipt_atomicity)

    def remaining_tool_kinds():
        root = Path(__file__).resolve().parents[3]
        script = admin.request("/resources", dict(type="SCRIPT", name="本轮合法固定脚本依赖夹具", config={}))
        content = (root / "business-tools/energy_metrics.py").read_bytes()
        schema = json.loads((root / "business-tools/schemas.json").read_text())["energy_metrics"]
        metadata = dict(interpreter="python3", argumentsSchema=schema, argumentOrder=[])
        boundary = "creation-integration-" + secrets.token_hex(8)
        payload = (f'--{boundary}\r\nContent-Disposition: form-data; name="metadata"\r\n\r\n'.encode() + json.dumps(metadata).encode()
                   + f'\r\n--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="energy_metrics.py"\r\nContent-Type: application/octet-stream\r\n\r\n'.encode()
                   + content + f"\r\n--{boundary}--\r\n".encode())
        request = urllib.request.Request(BASE + f"/scripts/{script['id']}/versions", payload, {"Content-Type": "multipart/form-data; boundary=" + boundary})
        with admin.opener.open(request, timeout=30) as response:
            assert response.status == 200
            version = json.load(response)["version"]
        assert version["sha256"] == hashlib.sha256(content).hexdigest()
        script = admin.request(f"/resources/{script['id']}/publish", {})
        assert script["status"] == "PUBLISHED" and script["publishedVersion"] == 1
        variants = {
            "SCRIPT": dict(kind="SCRIPT", readOnly=True, scriptId=script["id"], inputSchema=schema, outputSchema={"type": "object"}, timeoutSeconds=10),
            "WEB_SEARCH": dict(kind="WEB_SEARCH", readOnly=True, url=PROVIDER + "/search", method="GET", body=dict(provider="CUSTOM", maxResults=5),
                               inputSchema=dict(type="object", properties=dict(query=dict(type="string"), count=dict(type="integer", minimum=1, maximum=5)), required=["query"]), outputSchema={"type": "object"}, timeoutSeconds=10),
        }
        saved = []
        for kind, config in variants.items():
            _, _, run_id, proposal, _ = begin(admin, model_id, plan("TOOL", dict(name="本轮" + kind + "工具草稿", config=config)))
            assert proposal["phase"] == "WAITING_CONFIRMATION", proposal["plan"]["missing"]
            send_action(admin, proposal, "confirm_create")
            finished = wait_run(admin, run_id, ("COMPLETED", "FAILED"))
            assert finished["status"] == "COMPLETED", finished
            detail = admin.request("/creation-proposals/" + proposal["proposalId"])
            target = detail["steps"][0]["targetId"]
            resource = admin.request("/resources/" + target)
            assert resource["status"] == "DRAFT" and resource["publishedVersion"] == 0 and resource["config"]["kind"] == kind, resource
            saved.append(dict(kind=kind, runId=run_id, targetId=target, state="DRAFT/0"))
            write_json("remaining-tool-kind-progress.json", saved)
        return dict(variants=saved, scriptFixtureId=script["id"], fixedSource="business-tools/energy_metrics.py", sourceSha256=version["sha256"], fixtureRelease="f10cf276-6791-4e39-9d69-8ce297a03baf", noScriptOrSearchInvocation=True)

    check("I-15-script-web-search-draft-save", remaining_tool_kinds)

    def remaining_schedule_kinds():
        variants = {"ONCE": dict(at=(datetime.now(timezone.utc) + timedelta(days=1)).isoformat()), "CRON": dict(cron="0 0 12 * * ?")}
        saved = []
        for kind, timing in variants.items():
            payload = dict(name="本轮未启用" + kind + "计划", resourceId=agent_id, input="合成输入", kind=kind, timeZone="Asia/Shanghai", misfirePolicy="SKIP", overlapPolicy="SKIP", maxQueued=1, enabled=False, **timing)
            _, _, run_id, proposal, _ = begin(admin, model_id, plan("SCHEDULE", payload, "SAVE_SCHEDULE"))
            send_action(admin, proposal, "confirm_create")
            finished = wait_run(admin, run_id, ("COMPLETED", "FAILED"))
            assert finished["status"] == "COMPLETED", finished
            detail = admin.request("/creation-proposals/" + proposal["proposalId"])
            target = detail["steps"][0]["targetId"]
            schedule = admin.request("/schedules/" + target)
            assert schedule["enabled"] is False and schedule["kind"] == kind, schedule
            assert sql(f"SELECT trigger_kind,enabled FROM auto_schedule WHERE id='{target}';") == kind + "|f"
            saved.append(dict(kind=kind, runId=run_id, targetId=target, enabled=False))
        return dict(variants=saved, enabledScheduleCount=sql("SELECT count(*) FROM auto_schedule WHERE enabled=true;"), actualTrigger="not invoked; scheduler disabled")

    check("I-16-once-cron-disabled-real-sql", remaining_schedule_kinds)

    def preview_atomicity():
        marker = "creation-preview-rollback-" + secrets.token_hex(6)
        before = sql("SELECT count(*) FROM asset_resource;")
        sql(f"""CREATE FUNCTION creation_integration_preview_fail() RETURNS trigger AS $$
BEGIN
IF NEW.interaction_id IS NOT NULL AND NEW.proposal_data LIKE '%{marker}%' THEN
RAISE EXCEPTION 'synthetic preview pointer write failure';
END IF;
RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER creation_integration_preview_fail BEFORE UPDATE ON runtime_creation_proposal
FOR EACH ROW EXECUTE PROCEDURE creation_integration_preview_fail();""")
        try:
            control(mode="plan", plan=plan("TOOL", tool_payload(marker)))
            session = admin.request("/sessions", dict(title="本轮预览事务失败注入", agentId=""))
            events = admin.stream(f"/ag-ui/sessions/{session['id']}/runs", input_body(session["id"], model_id), stop_on_wait=False)
            run_id = events[0]["metadata"]["businessRunId"]
            finished = wait_run(admin, run_id, ("FAILED", "COMPLETED"))
            assert finished["status"] == "FAILED" and finished["errorCode"] not in ("VALIDATION_FAILED", "ACTION_INVALID"), finished
            assert events[-1]["type"] == "RUN_ERROR", events[-1]
            assert sql(f"SELECT phase,interaction_id IS NULL FROM runtime_creation_proposal WHERE active_run_id='{run_id}';") == "FAILED|t"
            assert sql(f"SELECT count(*) FROM runtime_interaction WHERE run_id='{run_id}';") == "0"
            assert sql(f"SELECT count(*) FROM runtime_event WHERE run_id='{run_id}' AND event_type IN ('creation.a2ui','interaction.required');") == "0"
            assert not finished["waitingInteractions"] and sql("SELECT count(*) FROM asset_resource;") == before
            write_json("preview-rollback-events.json", events)
        finally:
            sql("DROP TRIGGER creation_integration_preview_fail ON runtime_creation_proposal; DROP FUNCTION creation_integration_preview_fail();")
        return dict(runId=run_id, injection="owned empty DB trigger rejects proposal pointer after actual interaction insert", previewRelationsRolledBack=True, noWaitingOrA2uiEvent=True, noDomainWrite=True, errorCode=finished["errorCode"])

    check("I-17-real-preview-relation-transaction-rollback", preview_atomicity)

    def partial_parent_continuation():
        before = int(sql("SELECT count(*) FROM asset_resource;"))
        proposal_plan = plan("AGENT", {})
        proposal_plan["steps"] = [dict(stepKey="child", operationKind="CREATE_RESOURCE", resourceType="TOOL", payload=tool_payload("部分成功子草稿"), dependsOn=[]),
                                  dict(stepKey="parent", operationKind="CREATE_RESOURCE", resourceType="AGENT", payload=dict(name="部分失败父草稿", config=dict(modelId=model_id, systemPrompt="本轮部分成功合成输入"), explicitBindings=["step:child"]), dependsOn=["child"])]
        _, _, run_id, proposal, _ = begin(admin, model_id, proposal_plan)
        proposal_id = proposal["proposalId"]
        sql(f"""CREATE FUNCTION creation_integration_parent_fail() RETURNS trigger AS $$
BEGIN
IF NEW.proposal_id='{proposal_id}' AND NEW.step_key='parent' AND NEW.step_status='SUCCEEDED' THEN
RAISE EXCEPTION 'synthetic parent receipt write failure';
END IF;
RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER creation_integration_parent_fail BEFORE UPDATE ON runtime_creation_step
FOR EACH ROW EXECUTE PROCEDURE creation_integration_parent_fail();""")
        try:
            send_action(admin, proposal, "confirm_create")
            finished = wait_run(admin, run_id, ("COMPLETED", "FAILED"))
            assert finished["status"] == "COMPLETED" and finished["result"]["creation"]["phase"] == "PARTIAL", finished
            current = admin.request("/creation-proposals/" + proposal_id)
            steps = {step["stepKey"]: step for step in current["steps"]}
            assert steps["child"]["status"] == "SUCCEEDED" and steps["parent"]["status"] == "FAILED", steps
            child_receipt = steps["child"]
            assert int(sql("SELECT count(*) FROM asset_resource;")) == before + 1
            frozen = finished["result"]["creation"]
        finally:
            sql("DROP TRIGGER creation_integration_parent_fail ON runtime_creation_step; DROP FUNCTION creation_integration_parent_fail();")
        body = dict(sourceBusinessRunId=run_id, proposalRevision=current["revision"], proposalHash=current["hash"], clientRequestId=str(uuid.uuid4()), action="continue_remaining")
        continued = admin.request(f"/creation-proposals/{proposal_id}/continuations", body)
        repeated = admin.request(f"/creation-proposals/{proposal_id}/continuations", body)
        assert continued["businessRunId"] == repeated["businessRunId"]
        waiting = wait_run(admin, continued["businessRunId"])
        assert waiting["status"] == "WAITING_INPUT", waiting
        updated = admin.request("/creation-proposals/" + proposal_id)
        send_action(admin, updated, "confirm_create")
        completed = wait_run(admin, continued["businessRunId"], ("COMPLETED", "FAILED"))
        assert completed["status"] == "COMPLETED" and completed["result"]["creation"]["phase"] == "COMPLETED", completed
        final = admin.request("/creation-proposals/" + proposal_id)
        final_steps = {step["stepKey"]: step for step in final["steps"]}
        assert final_steps["child"] == child_receipt, "Continuation changed a prior successful receipt"
        assert int(sql("SELECT count(*) FROM asset_resource;")) == before + 2
        parent = admin.request("/resources/" + final_steps["parent"]["targetId"])
        assert child_receipt["targetId"] in parent["explicitBindings"] and parent["status"] == "DRAFT" and parent["publishedVersion"] == 0
        assert admin.request("/runs/" + run_id)["result"]["creation"] == frozen
        return dict(runId=run_id, continuationRunId=continued["businessRunId"], childId=child_receipt["targetId"], parentId=parent["id"], partialRetained=True, onlyFailedStepRetried=True, oldReceiptFrozen=True, duplicateContinuationSameRun=True)

    check("I-18-partial-parent-failure-confirmed-continuation", partial_parent_continuation)

    def quota_and_metering_regression():
        quota_id = "creation-integration-" + str(uuid.uuid4())
        rule = dict(id=quota_id, subjectType="USER", subjectId="admin", modelId=model_id, capability="CHAT", period="TOTAL", maxCalls=0, enforcement="BLOCK", enabled=True)
        outsider.request("/operations/quotas", rule, expected=403)
        admin.request("/operations/quotas", rule)
        before_calls = len((RUNTIME / "provider-requests.jsonl").read_text().splitlines())
        before_ledger = sql("SELECT count(*) FROM meter_model_call;")
        control(mode="text")
        try:
            session = admin.request("/sessions", dict(title="本轮额度拒绝回归", agentId=""))
            events = admin.stream(f"/sessions/{session['id']}/runs", dict(resourceId=model_id, input="本轮额度拒绝不触provider", attachmentIds=[], clientRequestId=str(uuid.uuid4())))
            blocked_id = events[0]["runId"]
            failed = wait_run(admin, blocked_id, ("FAILED", "COMPLETED"))
            assert failed["status"] == "FAILED" and failed["errorCode"] == "QUOTA_EXCEEDED", failed
            assert len((RUNTIME / "provider-requests.jsonl").read_text().splitlines()) == before_calls
            assert sql("SELECT count(*) FROM meter_model_call;") == before_ledger
        finally:
            admin.request("/operations/quotas", {**rule, "enabled": False})
        session = admin.request("/sessions", dict(title="本轮计量关系保存回归", agentId=""))
        events = admin.stream(f"/sessions/{session['id']}/runs", dict(resourceId=model_id, input="本轮合成计量协议", attachmentIds=[], clientRequestId=str(uuid.uuid4())))
        completed_id = events[0]["runId"]
        completed = wait_run(admin, completed_id, ("COMPLETED", "FAILED"))
        assert completed["status"] == "COMPLETED", completed
        assert len((RUNTIME / "provider-requests.jsonl").read_text().splitlines()) == before_calls + 1
        ledger = sql(f"SELECT accounting_status,input_tokens,output_tokens,total_tokens,reserved_tokens FROM meter_model_call WHERE run_id='{completed_id}';")
        assert ledger == "SETTLED|7|3|10|0", ledger
        assert sql(f"SELECT count(*) FROM meter_model_call m JOIN runtime_run_resource r ON r.run_id=m.run_id AND r.revision_id=m.model_revision_id WHERE m.run_id='{completed_id}';") == "1"
        return dict(blockedRunId=blocked_id, completedRunId=completed_id, quotaAdminOnly=True, quotaRefusalBeforeProvider=True, blockedLedgerUnchanged=True, disabledTestRule=True, controlledWireLedger=ledger, immutableRevisionForeignKeyPreserved=True, monetaryBilling="not accepted; synthetic usage and unconfigured price")

    check("I-19-quota-refusal-and-model-call-revision", quota_and_metering_regression)
    write_json("http-summary.json", dict(passed=sum(result["status"] == "PASS" for result in RESULTS), failed=sum(result["status"] == "FAIL" for result in RESULTS), results=RESULTS))
    write_json("provider-requests.json", [json.loads(line) for line in (RUNTIME / "provider-requests.jsonl").read_text().splitlines()])
    return 1 if any(result["status"] == "FAIL" for result in RESULTS) else 0


if __name__ == "__main__":
    sys.exit(main())
