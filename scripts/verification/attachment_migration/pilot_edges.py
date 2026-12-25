#!/usr/bin/env python3
"""在主代理确认的新应用上补验 tombstone、视觉失败重试及项目 Run 上下文。"""
import argparse
import json
from pathlib import Path
import time
import traceback
from urllib.request import Request
import uuid

from pilot_http import Pilot, rows


class Edges(Pilot):
    def run_edges(self, baseline):
        self.state = json.loads(Path(baseline).read_text())
        self.checkpoint()
        self.admin = self.client("admin")
        self.reader = self.client("reader")
        self.targets = {(t["kind"], t.get("projectId", "")): t for t in self.state["targets"]}
        a = self.targets[("PROJECT", "OV-A")]["resourceId"]
        b = self.targets[("PROJECT", "OV-B")]["resourceId"]
        agent = self.runnable("AGENT", {"modelId": self.state["visionModelId"], "systemPrompt": "仅使用本次知识工具检索资料。"}, [a, b])
        workflow = self.runnable("WORKFLOW", {"nodes": [{"id": "start", "type": "START", "config": {}},
                     {"id": "lookup", "type": "KNOWLEDGE", "config": {"resourceId": b, "query": "OV-B_ONLY_FACT", "topK": 10}},
                     {"id": "end", "type": "END", "config": {}, "inputMap": {"input": "${nodes.lookup.output}"}}],
                     "edges": [{"source": "start", "target": "lookup"}, {"source": "lookup", "target": "end"}]}, [a, b])
        members = [t["resourceId"] for t in self.state["targets"]] + [self.state[k] for k in ("policyResourceId", "embeddingModelId", "visionModelId")] + [agent["id"], workflow["id"]]
        bundle = self.admin.call("/resource-bundles", {"name": "附件独立分支试点包", "resourceIds": members, "menuIds": []})
        grant = self.admin.call("/resource-bundle-grants", {"bundleId": bundle["id"], "subjectType": "USER", "subjectId": self.reader.actor["userId"], "actions": ["USE"], "orgScope": "SELF"})
        self.state.update(edgeBundleId=bundle["id"], edgeGrantId=grant["id"], edgeAgentId=agent["id"], edgeWorkflowId=workflow["id"])
        self.checkpoint()
        try:
            self.tombstones()
            self.vision_failures()
            self.project_runs(agent["id"], workflow["id"], a, b)
            self.save("summary.json", {"status": "PASS", "passed": len(self.results), "scope": "独立分支；不与首轮物理计数混算", "models": self.state["modelEvidence"]})
        finally:
            self.control(globalTombstoneIds=[], mimsScenario="default", visionMode="facts", agentToolMode=False)
            self.admin.call("/resource-bundle-grants/" + grant["id"], method="DELETE")
            self.state["edgeGrantRevoked"] = True
            self.checkpoint()

    def runnable(self, kind, config, bindings):
        resource = self.admin.call("/resources", {"type": kind, "name": "附件独立分支-" + kind, "config": config, "bindings": bindings})
        return self.admin.call("/resources/" + resource["id"] + "/publish", {"recordVersion": resource["recordVersion"]})

    def tombstones(self):
        rid = self.targets[("GLOBAL", "")]["resourceId"]
        target = self.reader.call("/knowledge-spaces/" + rid + "/search", {"query": "GLOBAL_SHARED_FACT", "topK": 50})
        shared = next(item["documentId"] for item in target["items"] if "GLOBAL_SHARED_FACT" in item["text"])
        baseline = self.snapshot(self.admin, [self.targets[("GLOBAL", "")]])
        self.save("global-tombstone-baseline.json", baseline)
        try:
            self.control(globalTombstoneIds=[101])
            one = self.migrate(self.admin, "global-withdraw-one-alias", kinds=["GLOBAL"])
            found = self.reader.call("/knowledge-spaces/" + rid + "/search", {"query": "GLOBAL_SHARED_FACT", "topK": 50})
            shared_hits = [item for item in found["items"] if item["documentId"] == shared]
            sources = [source for item in shared_hits for source in item["source"]["sources"]]
            self.check("global-one-tombstone-keeps-other-alias", not one["failures"] and bool(shared_hits) and sources and all(source["externalId"] == "201" for source in sources), sources)
            self.control(globalTombstoneIds=[101, 201])
            last = self.migrate(self.admin, "global-withdraw-last-alias", kinds=["GLOBAL"])
            found = self.reader.call("/knowledge-spaces/" + rid + "/search", {"query": "GLOBAL_SHARED_FACT", "topK": 50})
            self.check("global-last-tombstone-no-retrieval", not last["failures"] and all(item["documentId"] != shared and "GLOBAL_SHARED_FACT" not in item["text"] for item in found["items"]), {"remainingDocumentIds": [item["documentId"] for item in found["items"]]})
            self.check("global-tombstone-preserves-original-versions", baseline == self.snapshot(self.admin, [self.targets[("GLOBAL", "")]]))
        finally:
            self.control(globalTombstoneIds=[])
            restored = self.migrate(self.admin, "global-restore-aliases", kinds=["GLOBAL"])
            assert not restored["failures"], restored["failures"]
        found = self.reader.call("/knowledge-spaces/" + rid + "/search", {"query": "GLOBAL_SHARED_FACT", "topK": 50})
        self.check("global-explicit-restore-reuses-version", any(item["documentId"] == shared for item in found["items"]) and baseline == self.snapshot(self.admin, [self.targets[("GLOBAL", "")]]))

    def one_document(self, rid, did):
        for doc in rows(self.admin.call("/knowledge-spaces/" + rid + "/documents")):
            if doc["id"] == did:
                return doc
        raise AssertionError("missing synthetic edge document " + did)

    def wait_document(self, rid, did):
        deadline = time.monotonic() + 180
        while True:
            doc = self.one_document(rid, did)
            if doc["status"] in ("INDEXED", "FAILED", "ZERO_FACTS"):
                return doc
            assert time.monotonic() < deadline, "edge document did not reach terminal"
            time.sleep(0.25)

    def vision_failures(self):
        rid = self.targets[("MIMS", "")]["resourceId"]
        for scenario in ("invalid", "length", "missing-stop"):
            self.control(mimsScenario=scenario, visionMode=scenario)
            failed = self.migrate(self.admin, "mims-" + scenario + "-submit", kinds=["MIMS"])
            self.check("mims-" + scenario + "-source-registered", not failed["failures"] and len(failed["items"]) == 1, failed["failures"])
            item = failed["items"][0]
            doc = self.wait_document(rid, item["documentId"])
            self.save("mims-" + scenario + "-failed-document.json", doc)
            self.check("mims-" + scenario + "-actually-failed", doc["status"] == "FAILED" and doc.get("errorCode") == "MODEL_OUTPUT_INVALID", {"status": doc["status"], "errorCode": doc.get("errorCode"), "error": doc.get("error")})
            before = {key: doc[key] for key in ("id", "fileId", "sourceVersion")}
            self.control(visionMode="facts")
            retried = self.admin.call("/knowledge-spaces/" + rid + "/documents/" + doc["id"] + "/retry", {})
            completed = self.wait_document(rid, doc["id"])
            self.check("mims-" + scenario + "-retry-succeeds-same-source", completed["status"] == "INDEXED" and before == {key: completed[key] for key in before} and completed["jobId"] != doc["jobId"], {"failedJobId": doc["jobId"], "successfulJobId": completed["jobId"], "retryReceipt": retried})
            self.verify_vector_points(self.admin, [self.targets[("MIMS", "")]], {rid: [completed]}, label="mims-" + scenario + "-vector-readback")
        self.control(mimsScenario="default", visionMode="facts")

    def start_run(self, resource_id, project_id, label):
        session = self.reader.call("/sessions", {"title": "附件项目上下文-" + label, "agentId": resource_id})
        request_id = str(uuid.uuid4())
        body = {"resourceId": resource_id, "input": "查询 OV-B_ONLY_FACT", "attachmentIds": [], "clientRequestId": request_id, "debug": False, "projectId": project_id}
        request = Request(self.base + "/sessions/" + session["id"] + "/runs", json.dumps(body).encode(), {"Content-Type": "application/json", "Accept": "text/event-stream"})
        with self.reader.opener.open(request, timeout=120) as response:
            events = [json.loads(line[5:].strip()) for line in response.read().decode().splitlines() if line.startswith("data:")]
        self.save("run-" + label + "-events.json", events)
        receipt = self.reader.call("/sessions/" + session["id"] + "/requests/" + request_id)
        run = self.reader.call("/runs/" + receipt["businessRunId"])
        self.save("run-" + label + "-get.json", run)
        expected_resource = self.targets[("PROJECT", project_id)]["resourceId"]
        self.check("run-" + label + "-get-project-context", run.get("projectId") == project_id and run.get("projectKnowledgeResourceId") == expected_resource and "_knowledgeContext" not in run.get("result", {}), {"runId": run["id"], "status": run["status"], "projectId": run.get("projectId"), "projectKnowledgeResourceId": run.get("projectKnowledgeResourceId")})
        return run, events

    def project_runs(self, agent, workflow, a, b):
        self.control(agentToolMode=True, agentToolQuery="OV-B_ONLY_FACT")
        fixture_start = len(self.external(self.fixture + "/requests"))
        run_a, events_a = self.start_run(agent, "OV-A", "agent-selected-a-query-b")
        received_a = self.external(self.fixture + "/requests")[fixture_start:]
        tool_a = [entry for row in received_a for entry in row.get("toolResults", [])]
        text_a = json.dumps(tool_a, ensure_ascii=False)
        self.check("agent-tool-selected-a-excludes-b", run_a["status"] == "COMPLETED" and bool(tool_a) and b not in text_a and a in text_a, {"toolResultCount": len(tool_a), "eventTypes": [event["type"] for event in events_a]})
        fixture_start = len(self.external(self.fixture + "/requests"))
        run_b, _ = self.start_run(agent, "OV-B", "agent-selected-b-query-b")
        received_b = self.external(self.fixture + "/requests")[fixture_start:]
        tool_b = [entry for row in received_b for entry in row.get("toolResults", [])]
        text_b = json.dumps(tool_b, ensure_ascii=False)
        self.check("agent-tool-selected-b-positive", run_b["status"] == "COMPLETED" and bool(tool_b) and b in text_b and "OV-B_ONLY_FACT" in text_b and a not in text_b)
        self.control(agentToolMode=False)
        run_bad, events_bad = self.start_run(workflow, "OV-A", "workflow-selected-a-target-b")
        self.check("workflow-selected-a-cannot-query-b", run_bad["status"] == "FAILED" and "PROJECT_KNOWLEDGE_SCOPE_DENIED" in json.dumps([run_bad, events_bad], ensure_ascii=False), {"runId": run_bad["id"], "errorCode": run_bad.get("errorCode")})
        run_good, _ = self.start_run(workflow, "OV-B", "workflow-selected-b-target-b")
        self.check("workflow-selected-b-positive", run_good["status"] == "COMPLETED" and "OV-B_ONLY_FACT" in json.dumps(run_good["result"], ensure_ascii=False))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--settings", required=True)
    parser.add_argument("--baseline", required=True)
    parser.add_argument("--output", required=True)
    args = parser.parse_args()
    pilot = Edges(json.loads(Path(args.settings).read_text()), args.output)
    try:
        pilot.run_edges(args.baseline)
    except Exception as error:
        pilot.save("failure.json", {"error": str(error), "type": type(error).__name__, "traceback": traceback.format_exc()})
        raise


if __name__ == "__main__":
    main()
