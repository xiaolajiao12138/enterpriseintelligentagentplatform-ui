#!/usr/bin/env python3
"""在真实Java进程被本轮父进程结束前后，检查活动Run与等待Run恢复。"""
import importlib.util
import json
from pathlib import Path
import sys
import time
import urllib.request

MODULE_PATH = Path(__file__).with_name("integration-http.py")
SPEC = importlib.util.spec_from_file_location("integration_http", MODULE_PATH)
HTTP = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(HTTP)
HTTP.TRANSCRIPT_NAME = "restart-" + sys.argv[3] + "-http-transcript.json"
FIXTURES = json.loads((HTTP.RUNTIME / "fixtures.json").read_text())
STATE = HTTP.RUNTIME / "restart-state.json"
ADMIN = HTTP.Client()


def prepare():
    ADMIN.login("admin")
    waiting_id, proposal, waiting_error = None, None, None
    try:
        _, _, waiting_id, proposal, _ = HTTP.begin(ADMIN, FIXTURES["modelId"], HTTP.plan("TOOL", HTTP.tool_payload("重启后仍须确认的草稿")))
    except AssertionError as error:
        waiting_error = str(error)
    if proposal:
        _, _, active_id, active_proposal, _ = HTTP.begin(ADMIN, FIXTURES["modelId"], HTTP.plan("TOOL", HTTP.tool_payload("身份失效时仍须终结的提案")))
        before_requests = len((HTTP.RUNTIME / "provider-requests.jsonl").read_text().splitlines())
        HTTP.control(mode="hold", seconds=60)
        HTTP.send_action(ADMIN, active_proposal, "clarify", {"text": "补充合成要求后继续规划"})
    else:
        before_requests = len((HTTP.RUNTIME / "provider-requests.jsonl").read_text().splitlines())
        HTTP.control(mode="hold", seconds=60)
        session = ADMIN.request("/sessions", {"title": "不含提案的活动Run重启", "agentId": ""})
        body = HTTP.input_body(session["id"], FIXTURES["modelId"])
        request = urllib.request.Request(HTTP.BASE + f"/ag-ui/sessions/{session['id']}/runs", json.dumps(body).encode(), {"Content-Type": "application/json"})
        with ADMIN.opener.open(request, timeout=20) as response:
            for raw in response:
                line = raw.decode().strip()
                if line.startswith("data:"):
                    active_id = json.loads(line[5:])["metadata"]["businessRunId"]
                    break
    active = HTTP.wait_run(ADMIN, active_id, ("RUNNING",))
    for attempt in range(50):
        if len((HTTP.RUNTIME / "provider-requests.jsonl").read_text().splitlines()) > before_requests:
            break
        time.sleep(0.1)
    else:
        raise AssertionError("Controlled provider did not receive active request before crash")
    HTTP.sql("UPDATE iam_user SET enabled=false,row_version=row_version+1 WHERE id='admin'; SELECT enabled FROM iam_user WHERE id='admin';")
    HTTP.sql("SELECT count(*) FROM asset_resource;")
    STATE.write_text(json.dumps(dict(waitingId=waiting_id, waitingError=waiting_error, activeId=active_id, proposal=proposal, activeStatus=active["status"],
                                    resourceCount=HTTP.sql("SELECT count(*) FROM asset_resource;"),
                                    providerRequests=len((HTTP.RUNTIME / "provider-requests.jsonl").read_text().splitlines()))))
    print(json.dumps(dict(waitingRunId=waiting_id, activeRunId=active_id, activeStatus=active["status"], state="ready-for-owned-process-crash")), flush=True)


def verify():
    state = json.loads(STATE.read_text())
    assert HTTP.sql("SELECT enabled FROM iam_user WHERE id='admin';") == "f"
    assert HTTP.sql(f"SELECT run_status FROM runtime_run WHERE id='{state['activeId']}';") == "INTERRUPTED"
    HTTP.sql("UPDATE iam_user SET enabled=true,row_version=row_version+1 WHERE id='admin';")
    ADMIN.login("admin")
    interrupted = HTTP.wait_run(ADMIN, state["activeId"], ("INTERRUPTED",))
    if state["waitingId"]:
        waiting = ADMIN.request("/runs/" + state["waitingId"])
        assert waiting["status"] == "WAITING_INPUT", waiting
        current = ADMIN.request("/creation-proposals/" + state["proposal"]["proposalId"])
        for field in ("proposalId", "revision", "hash", "interactionId", "activeBusinessRunId"):
            assert current[field] == state["proposal"][field], f"Waiting proposal changed: {field}"
    assert HTTP.sql("SELECT count(*) FROM asset_resource;") == state["resourceCount"]
    assert len((HTTP.RUNTIME / "provider-requests.jsonl").read_text().splitlines()) == state["providerRequests"], "Restart replayed provider call"
    assert HTTP.sql(f"SELECT count(*) FROM runtime_event WHERE run_id='{state['activeId']}' AND event_type='run.interrupted';") == "1"
    if state["waitingId"]:
        HTTP.send_action(ADMIN, current, "confirm_create")
        completed = HTTP.wait_run(ADMIN, state["waitingId"], ("COMPLETED", "FAILED"))
        assert completed["status"] == "COMPLETED", completed
    replay = ADMIN.stream(f"/ag-ui/runs/{state['activeId']}/events", stop_on_wait=False)
    assert replay[-1]["type"] == "RUN_ERROR" and replay[-1]["code"] == "SERVICE_RESTART", replay
    after = replay[-1]["metadata"]["sequence"] - 1
    incremental = ADMIN.stream(f"/ag-ui/runs/{state['activeId']}/events?after={after}", stop_on_wait=False)
    assert len(incremental) == 1 and incremental[0] == replay[-1]
    HTTP.write_json("restart-terminal-replay.json", replay)
    HTTP.write_json("restart-cursor-replay.json", incremental)
    HTTP.write_json("restart-results.json", dict(status="PASS" if state["waitingId"] else "PARTIAL", activeRunId=state["activeId"], activeTerminal=interrupted["status"],
                    waitingRunId=state["waitingId"], waitingRecovery="PASS" if state["waitingId"] else "BLOCKED: could not obtain WAITING_INPUT; INTEGRATION-DR-03",
                    sameInteraction=bool(state["waitingId"]), explicitConfirmAfterRestart="COMPLETED" if state["waitingId"] else "NOT_EXECUTED", terminalEventCount=1,
                    noProviderReplay=True, cursorReplay=True, noResourceWriteBeforeConfirm=True, ownerDisabledDuringRecovery=True,
                    disabledIdentityBoundary="real local mock-user row; not enterprise IAM expiry"))
    print("Real Java process active-run restart: PASS; waiting-recovery evidence is classified separately", flush=True)


if sys.argv[3] == "prepare":
    prepare()
else:
    verify()
