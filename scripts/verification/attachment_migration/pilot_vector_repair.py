#!/usr/bin/env python3
"""仅删除本试点新建 edge-missing-stop 文档活动代的一点并验证重扫修复。"""
import argparse
import json
from pathlib import Path
import traceback
from urllib.request import Request, urlopen

from pilot_edges import Edges
from pilot_http import rows


def put_json(url, body):
    request = Request(url, json.dumps(body).encode(), {"Content-Type": "application/json"}, method="PUT")
    with urlopen(request, timeout=30) as response:
        return json.load(response)


def run(pilot, baseline):
    pilot.state = json.loads(Path(baseline).read_text())
    pilot.admin = pilot.client("admin")
    target = next(t for t in pilot.state["targets"] if t["kind"] == "MIMS")
    rid = target["resourceId"]
    docs = rows(pilot.admin.call("/knowledge-spaces/" + rid + "/documents"))
    matches = [doc for doc in docs if doc["name"] == "独立分支-missing-stop.png"]
    assert len(matches) == 1 and matches[0]["status"] == "INDEXED", "仅允许本轮精确合成文档"
    doc = matches[0]
    did, generation = doc["id"], doc["activeGeneration"]
    collection = "newplatform_k_" + did.replace("-", "_") + "_" + generation.replace("-", "_")
    baseline_docs = pilot.snapshot(pilot.admin, pilot.state["targets"])
    baseline_counts = pilot.sql_snapshot("before-loss")
    before_count = pilot.external(pilot.qdrant + "/collections/" + collection + "/points/count", {"exact": True})["result"]["count"]
    points = pilot.external(pilot.qdrant + "/collections/" + collection + "/points/scroll", {"limit": 1, "with_payload": True, "with_vector": True})["result"]["points"]
    assert len(points) == 1 and before_count > 1
    point = points[0]
    assert point["payload"]["documentId"] == did and point["payload"]["resourceId"] == rid and point["payload"]["generation"] == generation
    pilot.save("loss-target.json", {"resourceId": rid, "documentId": did, "generation": generation, "collection": collection, "pointId": point["id"], "beforeCount": before_count, "before": baseline_docs[rid][did]})
    changed = False
    try:
        pilot.external(pilot.qdrant + "/collections/" + collection + "/points/delete?wait=true", {"points": [point["id"]]})
        changed = True
        after_delete = pilot.external(pilot.qdrant + "/collections/" + collection + "/points/count", {"exact": True})["result"]["count"]
        pilot.check("known-single-point-removed", after_delete == before_count - 1, {"before": before_count, "after": after_delete})
        pilot.control(mimsScenario="missing-stop", visionMode="facts")
        scan = pilot.migrate(pilot.admin, "single-point-loss-rescan", kinds=["MIMS"])
        pilot.check("point-loss-rescan-no-failure", not scan["failures"], scan["failures"])
        restored = pilot.wait_document(rid, did)
        pilot.save("repaired-document.json", restored)
        pilot.check("point-loss-only-rebuilds-index", restored["status"] == "INDEXED" and restored["fileId"] == doc["fileId"] and restored["sourceVersion"] == doc["sourceVersion"] and restored["jobId"] != doc["jobId"] and restored["activeGeneration"] != generation, {key: restored.get(key) for key in ("id", "fileId", "sourceVersion", "jobId", "activeGeneration")})
        pilot.verify_vector_points(pilot.admin, [target], {rid: [restored]})
        after = pilot.snapshot(pilot.admin, pilot.state["targets"])
        expected_others = {resource: {document: data for document, data in values.items() if document != did} for resource, values in baseline_docs.items()}
        actual_others = {resource: {document: data for document, data in values.items() if document != did} for resource, values in after.items()}
        pilot.check("point-loss-other-documents-unchanged", expected_others == actual_others)
        after_counts = pilot.sql_snapshot("after-repair")
        stable = ("file_object", "file_write_job", "kb_attachment_original", "kb_attachment_source", "kb_attachment_source_version", "kb_document", "kb_document_version", "file_binary_content")
        pilot.check("point-loss-no-file-source-document-version-growth", all(baseline_counts[key] == after_counts[key] for key in stable), {"before": {key: baseline_counts[key] for key in stable}, "after": {key: after_counts[key] for key in stable}})
        pilot.save("summary.json", {"status": "PASS", "passed": len(pilot.results), "scope": "仅本轮新建金属分支文档活动代的一点；未触及首轮集合"})
    finally:
        pilot.control(mimsScenario="default", visionMode="facts")
        # 若重扫未修复，精确恢复仍处于活动状态的旧点；向量仅在内存保存，不写证据。
        current = pilot.one_document(rid, did)
        if changed and current.get("activeGeneration") == generation:
            put_json(pilot.qdrant + "/collections/" + collection + "/points?wait=true", {"points": [{key: point[key] for key in ("id", "vector", "payload")}]})
            pilot.save("failure-restoration.json", {"restoredExactPoint": point["id"], "collection": collection})


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--settings", required=True)
    parser.add_argument("--baseline", required=True)
    parser.add_argument("--output", required=True)
    args = parser.parse_args()
    pilot = Edges(json.loads(Path(args.settings).read_text()), args.output)
    try:
        run(pilot, args.baseline)
    except Exception as error:
        pilot.save("failure.json", {"error": str(error), "type": type(error).__name__, "traceback": traceback.format_exc()})
        raise


if __name__ == "__main__":
    main()
