#!/usr/bin/env python3
"""仅经真实API创建独立合成计划，验证时区、错过和重叠策略，不修改生产源码。"""
import datetime as dt
import hashlib
import importlib.util
import json
from pathlib import Path
import sys
import time
import uuid
from zoneinfo import ZoneInfo

sys.dont_write_bytecode = True
ROOT = Path(__file__).resolve().parents[3]
OUT = ROOT / "evidence/acceptance/runtime"
spec = importlib.util.spec_from_file_location("runtime_helpers", Path(__file__).with_name("accept_runtime.py"))
helpers = importlib.util.module_from_spec(spec)
spec.loader.exec_module(helpers)


def main():
    """所有计划归属alice，结束只停用本轮计划并取消本轮遗留Run，不删除记录。"""
    base = "http://127.0.0.1:18080"
    admin, alice, bob = (helpers.Client(base, user) for user in ("admin", "alice", "bob"))
    prefix = "accept-run-schedule-policy-" + uuid.uuid4().hex[:12]
    path = OUT / "schedule-policies-results.json"
    source = ROOT / "server/src/main/java/com/shenzhenenergy/newplatform/runtime/ScheduleService.java"
    report = {"prefix": prefix, "cwd": str(Path.cwd()), "command": [sys.executable, *sys.argv],
              "startedAt": dt.datetime.now(dt.timezone.utc).isoformat(), "checks": [], "schedules": [],
              "sourceSha256": hashlib.sha256(source.read_bytes()).hexdigest(),
              "scriptSha256": hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
              "databaseDirectWrites": False}
    schedules = []

    def save():
        OUT.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n")

    def check(name, fn):
        started = time.monotonic()
        try:
            row = {"name": name, "status": "PASS", "details": fn()}
        except Exception as error:
            row = {"name": name, "status": "FAIL", "errorType": type(error).__name__, "reason": str(error)}
        row["durationMs"] = round((time.monotonic() - started) * 1000)
        report["checks"].append(row)
        save()
        print(json.dumps(row, ensure_ascii=False), flush=True)

    def resource(suffix, nodes, edges):
        item = admin.request("POST", "/api/resources", {"name": prefix + "-" + suffix, "type": "WORKFLOW",
                             "config": {"nodes": nodes, "edges": edges}, "bindings": []})
        admin.request("POST", f"/api/resources/{item['id']}/publish")
        admin.request("POST", "/api/resource-grants", {"resourceId": item["id"], "subjectType": "USER",
                      "subjectId": "alice", "actions": ["USE"]})
        return item["id"]

    health = helpers.Client(base).request("GET", "/api/health")
    assert health["application"] == "newplatform" and health["schema"] == "newplatform"
    simple = resource("simple", [{"id": "start", "type": "START"}, {"id": "end", "type": "END"}],
                      [{"source": "start", "target": "end"}])
    human = resource("human", [{"id": "start", "type": "START"}, {"id": "human", "type": "HUMAN",
                     "config": {"prompt": "合成调度策略验收"}}, {"id": "end", "type": "END"}],
                     [{"source": "start", "target": "human"}, {"source": "human", "target": "end"}])

    def schedule(suffix, **overrides):
        body = {"name": prefix + "-" + suffix, "resourceId": simple, "kind": "INTERVAL", "intervalSeconds": 3600,
                "timeZone": "Asia/Shanghai", "misfirePolicy": "COALESCE", "overlapPolicy": "SKIP", "enabled": False}
        body.update(overrides)
        item = alice.request("POST", "/api/schedules", body)
        schedules.append(item["id"])
        report["schedules"].append(item["id"])
        save()
        return item

    def triggers(sid):
        return alice.request("GET", f"/api/schedules/{sid}/triggers")

    def trigger(sid, suffix):
        return alice.request("POST", f"/api/schedules/{sid}/trigger", {"clientRequestId": prefix + "-" + suffix})

    def current(sid):
        return next(item for item in alice.request("GET", "/api/schedules") if item["id"] == sid)

    def waiting(sid):
        item = helpers.wait(lambda: triggers(sid), lambda rows: any(x["status"] == "RUNNING" and x.get("runId") for x in rows))
        active = next(row for row in item if row["status"] == "RUNNING")
        run = helpers.wait(lambda: alice.request("GET", f"/api/runs/{active['runId']}"), lambda r: r["status"] == "WAITING_INPUT")
        assert run["userId"] == "alice", "调度运行借用了其他用户身份"
        bob.request("GET", f"/api/runs/{run['id']}", expect=403)
        return active, run

    def timezones():
        # 同一本地墙钟时间在两个时区必须生成不同Instant；不改系统时钟或主服务配置。
        local = (dt.datetime.now(dt.timezone.utc) + dt.timedelta(days=2)).replace(microsecond=0, tzinfo=None)
        once = {zone: schedule("once-" + zone.replace("/", "-"), kind="ONCE", at=local.isoformat(), timeZone=zone)
                for zone in ("UTC", "Asia/Shanghai")}
        instant = lambda value: dt.datetime.fromisoformat(value.replace("Z", "+00:00"))
        assert (instant(once["UTC"]["nextAt"]) - instant(once["Asia/Shanghai"]["nextAt"])).total_seconds() == 28800
        cron = {zone: schedule("cron-" + zone.replace("/", "-"), kind="CRON", cron="0 30 9 * * *", timeZone=zone)
                for zone in ("UTC", "Asia/Shanghai")}
        for zone, item in cron.items():
            local_next = instant(item["nextAt"]).astimezone(ZoneInfo(zone))
            assert (local_next.hour, local_next.minute, local_next.second) == (9, 30, 0)
            assert instant(item["nextAt"]) > dt.datetime.now(dt.timezone.utc)
        # 使用无offset的上海时间实际触发一次，防止只核对配置回显。
        due = (dt.datetime.now(ZoneInfo("Asia/Shanghai")) + dt.timedelta(seconds=3)).replace(microsecond=0)
        actual = schedule("timezone-live", kind="ONCE", enabled=True, at=due.replace(tzinfo=None).isoformat())
        assert instant(actual["nextAt"]) == due.astimezone(dt.timezone.utc)
        rows = helpers.wait(lambda: triggers(actual["id"]), lambda rows: len(rows) == 1 and rows[0]["status"] == "COMPLETED")
        run = alice.request("GET", f"/api/runs/{rows[0]['runId']}")
        assert run["userId"] == "alice" and instant(run["acceptedAt"]) >= due.astimezone(dt.timezone.utc)
        return {"onceUtc": once["UTC"]["nextAt"], "onceShanghai": once["Asia/Shanghai"]["nextAt"],
                "differenceSeconds": 28800, "cronNextAt": {zone: row["nextAt"] for zone, row in cron.items()},
                "liveScheduleId": actual["id"], "liveRunId": run["id"], "liveUserId": run["userId"]}

    def misfires():
        past = (dt.datetime.now(dt.timezone.utc) - dt.timedelta(seconds=30)).isoformat()
        skipped = schedule("misfire-skip", kind="ONCE", at=past, misfirePolicy="SKIP", enabled=True)
        rows = helpers.wait(lambda: triggers(skipped["id"]), lambda rows: len(rows) == 1)
        assert rows[0]["status"] == "SKIPPED_MISFIRE" and not rows[0].get("runId")
        coalesced = schedule("misfire-coalesce", kind="ONCE", at=past, enabled=True)
        ran = helpers.wait(lambda: triggers(coalesced["id"]), lambda rows: len(rows) == 1 and rows[0]["status"] == "COMPLETED")
        # 跨过两个真实poll后仍只有同一条记录，不能用瞬时列表宣称不重复。
        for _ in range(3):
            time.sleep(1.1)
            assert len(triggers(coalesced["id"])) == 1 and len(triggers(skipped["id"])) == 1
        assert current(skipped["id"])["enabled"] is False and current(coalesced["id"])["enabled"] is False
        return {"skipped": {"scheduleId": skipped["id"], "triggerId": rows[0]["id"], "status": rows[0]["status"], "runCreated": False},
                "coalesced": {"scheduleId": coalesced["id"], "triggerId": ran[0]["id"], "status": ran[0]["status"], "runId": ran[0]["runId"]},
                "observedPollsWithoutDuplicates": 3}

    def skip_overlap():
        item = schedule("overlap-skip", resourceId=human)
        trigger(item["id"], "skip-first")
        first, run = waiting(item["id"])
        second = trigger(item["id"], "skip-second")
        assert second["status"] == "SKIPPED_OVERLAP" and not second.get("runId")
        assert alice.request("GET", f"/api/runs/{run['id']}")["status"] == "WAITING_INPUT"
        notices = helpers.wait(lambda: alice.request("GET", "/api/notifications"),
                              lambda rows: any(x.get("runId") == run["id"] and x.get("title") == "需要人工输入" for x in rows))
        notice_id = next(x["id"] for x in notices if x.get("runId") == run["id"] and x.get("title") == "需要人工输入")
        assert all(x.get("id") != notice_id for x in bob.request("GET", "/api/notifications"))
        alice.request("POST", f"/api/runs/{run['id']}/cancel")
        helpers.wait(lambda: triggers(item["id"]), lambda rows: any(x["id"] == first["id"] and x["status"] == "CANCELLED" for x in rows))
        return {"scheduleId": item["id"], "activeRunId": run["id"], "secondTriggerStatus": second["status"],
                "activeWaitPreserved": True, "creatorUserId": run["userId"], "crossUserHttp": 403,
                "ownerNotificationId": notice_id, "otherUserNotificationAbsent": True}

    def queue_overlap():
        item = schedule("overlap-queue", resourceId=human, overlapPolicy="QUEUE", maxQueued=1)
        trigger(item["id"], "queue-first")
        first, run = waiting(item["id"])
        queued = trigger(item["id"], "queue-second")
        duplicate = trigger(item["id"], "queue-second")
        full = trigger(item["id"], "queue-third")
        assert queued["status"] == "QUEUED" and queued["id"] == duplicate["id"] and not queued.get("runId")
        assert full["status"] == "SKIPPED_QUEUE_FULL" and not full.get("runId")
        cancelled = alice.request("POST", f"/api/runs/{run['id']}/cancel")
        rows = helpers.wait(lambda: triggers(item["id"]),
                            lambda rows: any(x["id"] == queued["id"] and x["status"] == "RUNNING" and x.get("runId") for x in rows))
        queued_active = next(row for row in rows if row["id"] == queued["id"])
        resumed = helpers.wait(lambda: alice.request("GET", f"/api/runs/{queued_active['runId']}"), lambda r: r["status"] == "WAITING_INPUT")
        assert resumed["userId"] == "alice" and resumed["acceptedAt"] >= cancelled["finishedAt"]
        alice.request("POST", f"/api/interactions/{resumed['waitingInteractions'][0]}/responses",
                      {"response": "已验收", "clientRequestId": prefix + "-queue-response"})
        helpers.wait(lambda: triggers(item["id"]), lambda rows: any(x["id"] == queued["id"] and x["status"] == "COMPLETED" for x in rows))
        final = triggers(item["id"])
        assert len(final) == 3 and len({x["id"] for x in final}) == 3
        assert next(x for x in final if x["id"] == full["id"])["status"] == "SKIPPED_QUEUE_FULL"
        return {"scheduleId": item["id"], "firstRunId": run["id"], "queuedTriggerId": queued["id"],
                "queuedRunId": resumed["id"], "queuedClientRequestIdempotent": True, "maxQueued": 1,
                "overflowStatus": full["status"], "startedAfterPreviousFinished": True,
                "finalStatuses": {x["id"]: x["status"] for x in final}}

    try:
        check("timezone-once-cron-and-live-creator-execution", timezones)
        check("misfire-skip-and-coalesce", misfires)
        check("overlap-skip-owner-identity-and-notifications", skip_overlap)
        check("overlap-queue-capacity-idempotency-and-drain", queue_overlap)
    finally:
        # 禁止对其他计划和Run进行清理；本轮排队任务也要落到终态。
        for sid in schedules:
            alice.request("PUT", f"/api/schedules/{sid}", {"enabled": False})
        for _ in range(3):
            for sid in schedules:
                for item in triggers(sid):
                    if item.get("runId"):
                        current_run = alice.request("GET", f"/api/runs/{item['runId']}")
                        if current_run["status"] not in helpers.TERMINAL:
                            alice.request("POST", f"/api/runs/{item['runId']}/cancel")
            time.sleep(1.1)
        report["cleanup"] = {"allSchedulesDisabled": all(current(sid)["enabled"] is False for sid in schedules),
                             "remainingActiveTriggers": [{"scheduleId": sid, "id": item["id"], "status": item["status"]}
                                 for sid in schedules for item in triggers(sid) if item["status"] in ("CLAIMED", "QUEUED", "RUNNING")]}
        report["sourceUnchanged"] = report["sourceSha256"] == hashlib.sha256(source.read_bytes()).hexdigest()
        failed = sum(row["status"] == "FAIL" for row in report["checks"])
        valid = not failed and len(report["checks"]) == 4 and report["sourceUnchanged"] and report["cleanup"]["allSchedulesDisabled"] and not report["cleanup"]["remainingActiveTriggers"]
        report.update(exitCode=0 if valid else 1, finishedAt=dt.datetime.now(dt.timezone.utc).isoformat())
        save()
    print(f"SCHEDULE_POLICY_ACCEPTANCE_RESULT passed={len(report['checks']) - failed} failed={failed} exit={report['exitCode']}")
    return report["exitCode"]


if __name__ == "__main__":
    sys.exit(main())
