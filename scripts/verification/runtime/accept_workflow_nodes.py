#!/usr/bin/env python3
"""用真实API验证前序LLM到END映射及Agent/Skill/知识/图谱组合，不修改借用资源。"""
import argparse
import datetime as dt
import hashlib
import importlib.util
import json
from pathlib import Path
import sys
import uuid

sys.dont_write_bytecode = True
ROOT = Path(__file__).resolve().parents[3]
OUT = ROOT / "evidence/acceptance/runtime"
spec = importlib.util.spec_from_file_location("runtime_acceptance", Path(__file__).with_name("accept_runtime.py"))
helpers = importlib.util.module_from_spec(spec)
spec.loader.exec_module(helpers)


def main():
    """只创建accept-run前缀流程/模型/会话；运行返回仍按原生SSE观察。"""
    parser = argparse.ArgumentParser()
    parser.add_argument("--base-url", default="http://127.0.0.1:18080")
    parser.add_argument("--fixture-url", default="http://127.0.0.1:19104")
    parser.add_argument("--skill-id", default="bd34bb30-bb40-4824-a821-2e92a85b38e1")
    parser.add_argument("--skill-model-id", default="aad9e049-9f61-4d21-a852-4169566fc1e6")
    parser.add_argument("--agent-id", default="61cb84da-dd2e-4ba4-9bf6-c23c488b4394")
    parser.add_argument("--knowledge-id", default="36ee166e-97f5-416a-bd0a-62afc9d7169f")
    parser.add_argument("--graph-id", default="db4b76fa-a330-43fd-bf10-832b3c5044a5")
    args = parser.parse_args()
    OUT.mkdir(parents=True, exist_ok=True)
    prefix = "accept-run-allnodes-" + uuid.uuid4().hex[:12]
    report = {"prefix": prefix, "cwd": str(Path.cwd()), "command": [sys.executable, *sys.argv],
              "startedAt": dt.datetime.now(dt.timezone.utc).isoformat(), "checks": [],
              "fixtureMeaning": "explicit local model protocol fixture; knowledge/graph use existing indexed resources",
              "borrowedResources": {"skill": args.skill_id, "model": args.skill_model_id, "agent": args.agent_id,
                                    "knowledge": args.knowledge_id, "graph": args.graph_id},
              "sourceSha256": {str(p.relative_to(ROOT)): hashlib.sha256(p.read_bytes()).hexdigest()
                               for p in sorted((ROOT / "server/src/main/java/com/shenzhenenergy/newplatform/runtime").glob("*.java"))},
              "scriptSha256": hashlib.sha256(Path(__file__).read_bytes()).hexdigest()}
    path = OUT / "workflow-nodes-results.json"

    def save():
        path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n")

    def check(name, fn):
        try:
            value = {"name": name, "status": "PASS", "details": fn()}
        except Exception as error:
            value = {"name": name, "status": "FAIL", "errorType": type(error).__name__, "reason": str(error)}
        report["checks"].append(value)
        save()
        print(json.dumps(value, ensure_ascii=False), flush=True)
        return value["status"] == "PASS"

    admin = helpers.Client(args.base_url, "admin")

    def resource(name, kind, config, bindings=None):
        created = admin.request("POST", "/api/resources", {"name": prefix + "-" + name, "type": kind,
                                "config": config, "bindings": bindings or []})
        return admin.request("POST", f"/api/resources/{created['id']}/publish")["id"]

    def start(resource_id, text):
        session = admin.request("POST", "/api/sessions", {"title": prefix, "agentId": resource_id})["id"]
        response = admin.request("POST", f"/api/sessions/{session}/runs", {"resourceId": resource_id,
                                 "input": text, "clientRequestId": str(uuid.uuid4())}, stream=True)
        with response:
            run_id = next(helpers.sse(response))["runId"]
        run = helpers.wait(lambda: admin.request("GET", f"/api/runs/{run_id}"),
                           lambda value: value["status"] in helpers.TERMINAL, timeout=90)
        assert run["status"] == "COMPLETED", (run_id, run["status"], run.get("errorCode"))
        return run

    def end_mapping():
        model = resource("fast", "MODEL", {"baseUrl": args.fixture_url + "/v1", "model": prefix + "-fast",
                         "capabilities": ["CHAT"], "maxTokens": 64})
        nodes = [{"id": "start", "type": "START"}, {"id": "compute", "type": "LLM", "config": {"resourceId": model}},
                 {"id": "end", "type": "END", "inputMap": {"input": "${nodes.compute.output.text}"}}]
        flow = resource("end-mapping", "WORKFLOW", {"nodes": nodes, "edges": [
                        {"source": "start", "target": "compute"}, {"source": "compute", "target": "end"}]}, [model])
        original = "THIS_IS_THE_ORIGINAL_INPUT_AND_MUST_NOT_BE_THE_RESULT"
        run = start(flow, original)
        expected = "协议验收完成"
        assert run["nodes"]["compute"]["output"]["text"] == expected
        assert run["nodes"]["end"]["input"] == {"input": expected}
        assert run["result"]["text"] == expected and run["result"]["text"] != original
        return {"workflowId": flow, "runId": run["id"], "precedingModelComputed": True,
                "endInputMapped": True, "resultMatchesModel": True, "resultDiffersFromInitialInput": True}

    def combined():
        # 借用前先实时核实发布状态及图谱真实数据，不把历史报告当本次查询证据。
        for identity in (args.skill_id, args.skill_model_id, args.agent_id, args.knowledge_id, args.graph_id):
            current = admin.request("GET", f"/api/resources/{identity}")
            assert current["status"] == "PUBLISHED", (identity, current["status"])
        graph = admin.request("GET", f"/api/graphs/{args.graph_id}/data")
        assert graph["entities"] and graph["relations"], "借用图谱缺少实际实体关系"
        # 从真实关系端点开始邻接查询，避免人工保留的孤立实体导致无关系结果。
        start_id = graph["relations"][0]["fromId"]
        assert any(entity["id"] == start_id for entity in graph["entities"]), "图谱关系起点缺少可见实体"
        nodes = [{"id": "start", "type": "START"},
                 {"id": "knowledge", "type": "KNOWLEDGE", "config": {"resourceId": args.knowledge_id, "topK": 3},
                  "inputMap": {"query": "${input.query}"}},
                 {"id": "graph", "type": "GRAPH", "config": {"resourceId": args.graph_id},
                  "inputMap": {"startId": start_id, "maxDepth": 2, "limit": 20}},
                 {"id": "agent", "type": "AGENT", "config": {"resourceId": args.agent_id,
                  "prompt": "请通过原生Skill加载工具读取绑定Skill正文与references/proof.txt，完成固定证明。"}},
                 {"id": "skill", "type": "SKILL", "config": {"resourceId": args.skill_id, "modelId": args.skill_model_id,
                  "prompt": "请读取绑定Skill正文和references/proof.txt，完成固定证明。"}},
                 {"id": "end", "type": "END", "inputMap": {"input": {
                  "knowledge": "${nodes.knowledge.output}", "graph": "${nodes.graph.output}",
                  "agent": "${nodes.agent.output.text}", "skill": "${nodes.skill.output.text}"}}}]
        edges = [{"source": left, "target": right} for left, right in zip(
                 ("start", "knowledge", "graph", "agent", "skill"), ("knowledge", "graph", "agent", "skill", "end"))]
        flow = resource("combined", "WORKFLOW", {"nodes": nodes, "edges": edges},
                        [args.knowledge_id, args.graph_id, args.agent_id, args.skill_id, args.skill_model_id])
        run = start(flow, json.dumps({"query": "深圳能源集团"}, ensure_ascii=False))
        result = run["result"]
        assert result["knowledge"]["items"], "KNOWLEDGE节点没有真实召回"
        assert result["knowledge"]["mode"] == "VECTOR", result["knowledge"]["mode"]
        assert result["graph"]["entities"] and result["graph"]["relations"], "GRAPH节点没有实际结果"
        expected = "ACCEPT_CAP_NATIVE_SKILL_LOADED"
        assert result["agent"] == expected and result["skill"] == expected, "原生Agent/Skill未完成资源加载证明"
        assert all(run["nodes"][node]["status"] == "COMPLETED" for node in ("knowledge", "graph", "agent", "skill", "end"))
        return {"workflowId": flow, "runId": run["id"], "knowledgeItemCount": len(result["knowledge"]["items"]),
                "knowledgeMode": result["knowledge"]["mode"], "graphEntityCount": len(result["graph"]["entities"]),
                "graphRelationCount": len(result["graph"]["relations"]), "agentNativeSkillLoaded": True, "skillNativeResourceLoaded": True,
                "completedNodeTypes": ["START", "KNOWLEDGE", "GRAPH", "AGENT", "SKILL", "END"]}

    check("computed-model-output-to-single-input-end", end_mapping)
    check("combined-agent-skill-knowledge-graph", combined)
    failed = sum(row["status"] == "FAIL" for row in report["checks"])
    report.update(exitCode=1 if failed else 0, finishedAt=dt.datetime.now(dt.timezone.utc).isoformat())
    save()
    print(f"WORKFLOW_NODE_ACCEPTANCE_RESULT passed={len(report['checks']) - failed} failed={failed}")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
