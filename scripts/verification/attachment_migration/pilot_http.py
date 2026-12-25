#!/usr/bin/env python3
"""真实应用的附件迁移 HTTP 试点；只接受主代理确认的隔离回环环境。"""
import argparse
from http.cookiejar import CookieJar
import json
from pathlib import Path
import subprocess
import time
import traceback
from urllib.error import HTTPError
from urllib.parse import urlsplit
from urllib.request import HTTPCookieProcessor, Request, build_opener, urlopen


def rows(value):
    return value if isinstance(value, list) else value.get("items", [])


def loopback(url):
    parsed = urlsplit(url)
    assert parsed.scheme == "http" and parsed.hostname in ("127.0.0.1", "localhost", "::1"), "试点只接受已授权的回环 HTTP 服务"
    assert not parsed.username and not parsed.password and not parsed.query and not parsed.fragment
    return url.rstrip("/")


class Pilot:
    def __init__(self, settings, output):
        assert settings.get("isolated") is True, "需主代理显式设置 isolated:true"
        self.settings = settings
        self.base = loopback(settings["baseUrl"]) + "/api"
        self.fixture = loopback(settings["fixtureUrl"])
        self.qdrant = loopback(settings["qdrantUrl"])
        self.output = Path(output)
        self.output.mkdir(parents=True, exist_ok=True)
        self.results = []
        self.transcript = []
        self.state_path = self.output / "state.json"
        self.state = json.loads(self.state_path.read_text()) if self.state_path.exists() else {}

    def save(self, name, value):
        (self.output / name).write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n")

    def checkpoint(self):
        self.save("state.json", self.state)

    def check(self, name, valid, details=None):
        result = {"case": name, "status": "PASS" if valid else "FAIL", "details": details}
        self.results.append(result)
        self.save("results.json", self.results)
        print(json.dumps(result, ensure_ascii=False), flush=True)
        assert valid, name + ": " + str(details)

    def client(self, account):
        client = Client(self, account)
        credentials = self.settings[account]
        actor = client.call("/auth/login", credentials)
        if account == "admin":
            assert actor.get("platformAdmin") is True, "试点管理员身份未生效"
        else:
            assert actor.get("platformAdmin") is False and actor.get("userId"), "普通用户不能由管理员身份代替"
        client.actor = actor
        return client

    def control(self, **value):
        return self.external(self.fixture + "/control", value)

    def external(self, url, body=None):
        data = None if body is None else json.dumps(body).encode()
        request = Request(url, data, {"Content-Type": "application/json"})
        with urlopen(request, timeout=30) as response:
            return json.load(response)

    def provision(self, admin):
        if "policyResourceId" not in self.state:
            self.state["policyResourceId"] = self.settings.get("policyResourceId") or self.create(admin, "TOOL", "附件试点项目策略", {"kind": "KNOWLEDGE_POLICY", "policyType": "INVESTMENT_PROJECT_V1", "readOnly": True})["id"]
            self.checkpoint()
        for key, capabilities, model in [("embeddingModelId", ["EMBEDDING"], "attachment-pilot-embedding"), ("visionModelId", ["CHAT", "VISION"], "attachment-pilot-vision")]:
            if key in self.state:
                continue
            if self.settings.get(key):
                self.state[key] = self.settings[key]
            else:
                assert self.settings.get("allowFixtureModels") is True, "未提供真实模型资源；若仅验确定性分支需显式 allowFixtureModels:true"
                credential = admin.call("/credentials", {"name": "attachment.pilot.fixture", "value": "synthetic-local-fixture-no-external-key"})["credentialRef"]
                resource = self.create(admin, "MODEL", "附件试点受控模型（合成）", {"provider": "OPENAI", "baseUrl": self.fixture + "/v1", "model": model, "credentialRef": credential, "capabilities": capabilities, "maxTokens": 16384, "timeoutSeconds": 90})
                self.state[key] = resource["id"]
            self.checkpoint()
        self.state["modelEvidence"] = {"embedding": self.settings.get("embeddingEvidence", "controlled-protocol-fixture"), "vision": self.settings.get("visionEvidence", "controlled-protocol-fixture")}
        self.checkpoint()

    def create(self, admin, kind, name, config):
        resource = admin.call("/resources", {"type": kind, "name": name, "config": config})
        return admin.call("/resources/" + resource["id"] + "/publish", {"recordVersion": resource["recordVersion"]})

    def migrate(self, admin, label, **changes):
        body = {"kinds": ["PROJECT", "GLOBAL", "MIMS"], "projectCodes": ["OV-A", "OV-B"], "limitPerKind": 100, "reconcile": True,
                "policyResourceId": self.state["policyResourceId"], "embeddingModelId": self.state["embeddingModelId"], "visionModelId": self.state["visionModelId"],
                "mimsFrom": None, "incremental": False, "rebuild": False}
        body.update(self.settings.get("migrationOptions", {}))
        body.update(changes)
        receipt = admin.call("/knowledge-attachment-migrations", body, timeout=300)
        self.save("migration-" + label + ".json", receipt)
        assert isinstance(receipt.get("targets"), list) and isinstance(receipt.get("items"), list), receipt
        return receipt

    def documents(self, admin, targets, wait=False):
        deadline = time.monotonic() + self.settings.get("indexTimeoutSeconds", 300)
        while True:
            result = {target["resourceId"]: rows(admin.call("/knowledge-spaces/" + target["resourceId"] + "/documents")) for target in targets}
            pending = [doc for values in result.values() for doc in values if doc["status"] not in ("INDEXED", "FAILED", "ZERO_FACTS", "NO_FACTS", "SKIPPED")]
            if not wait or not pending:
                return result
            assert time.monotonic() < deadline, "入库轮询超时：" + str([(doc["id"], doc["status"]) for doc in pending])
            time.sleep(0.4)

    def snapshot(self, admin, targets):
        result = {}
        for target in targets:
            resource_id = target["resourceId"]
            documents = rows(admin.call("/knowledge-spaces/" + resource_id + "/documents"))
            result[resource_id] = {doc["id"]: {"fileId": doc["fileId"], "sourceVersion": doc["sourceVersion"], "jobId": doc["jobId"], "versions": len(rows(admin.call(f"/knowledge-spaces/{resource_id}/documents/{doc['id']}/versions")))} for doc in documents}
        return result

    def sql_snapshot(self, label):
        command = self.settings.get("sqlCommand")
        if not command:
            return None
        tables = ["file_object", "file_write_job", "kb_attachment_target", "kb_attachment_original", "kb_attachment_source", "kb_attachment_source_version", "kb_document", "kb_document_version", "kb_job", "kb_metal_page_report"]
        selects = ["SELECT '" + table + "', count(*) FROM " + table for table in tables]
        selects.append("SELECT 'file_binary_content', count(*) FROM platform_binary_content WHERE category='file'")
        statement = "BEGIN TRANSACTION READ ONLY; SET LOCAL search_path TO newplatform; " + " UNION ALL ".join(selects) + "; COMMIT;"
        completed = subprocess.run(command, input=statement, text=True, capture_output=True, timeout=30)
        evidence = {"command": command, "sql": statement, "exitCode": completed.returncode, "stdout": completed.stdout, "stderr": completed.stderr}
        self.save("sql-" + label + ".json", evidence)
        assert completed.returncode == 0, "隔离库只读计数失败：" + completed.stderr
        return {name: int(count) for name, count in (line.split("|") for line in completed.stdout.splitlines() if "|" in line)}

    def verify_vector_points(self, admin, targets, documents, label="vector-readback"):
        evidence = []
        for target in targets:
            resource_id = target["resourceId"]
            jobs = rows(admin.call("/jobs?resourceId=" + resource_id))
            by_id = {job["id"]: job for job in jobs}
            for doc in documents[resource_id]:
                chunks = rows(admin.call(f"/knowledge-spaces/{resource_id}/documents/{doc['id']}/chunks"))
                generation = doc.get("activeGeneration") or doc["jobId"]
                expected = [chunk for chunk in chunks if chunk.get("chunkRole") != "PARENT"]
                collection = "newplatform_k_" + doc["id"].replace("-", "_") + "_" + generation.replace("-", "_")
                actual = self.external(self.qdrant + "/collections/" + collection + "/points/count", {"exact": True})["result"]["count"]
                point_data = self.external(self.qdrant + "/collections/" + collection + "/points/scroll", {"limit": 100, "with_payload": True, "with_vector": False})["result"]["points"]
                valid = actual == len(expected) > 0 and len(point_data) == actual
                valid = valid and all(point["payload"].get("documentId") == doc["id"] and point["payload"].get("generation") == generation and point["payload"].get("resourceId") == resource_id for point in point_data)
                valid = valid and by_id.get(doc["jobId"], {}).get("status") == "SUCCEEDED"
                evidence.append({"resourceId": resource_id, "documentId": doc["id"], "jobId": doc["jobId"], "generation": generation, "collection": collection, "expected": len(expected), "actual": actual})
                self.check("actual-vector-points-" + doc["id"], valid, evidence[-1])
                if target["kind"] == "MIMS":
                    self.check("mims-no-speculation-" + doc["id"], all("MIMS_SPECULATION_NOT_INDEXED" not in chunk["text"] for chunk in chunks))
                    if doc["name"].lower().endswith((".pdf", ".png")):
                        self.check("mims-page-section-" + doc["id"], bool(chunks) and all(chunk.get("page") == 1 and chunk.get("location") for chunk in chunks))
        self.save(label + ".json", evidence)

    def run(self):
        admin, reader, outsider = (self.client(account) for account in ("admin", "reader", "outsider"))
        self.provision(admin)
        outsider.call("/knowledge-attachment-migrations", {"kinds": ["GLOBAL"], "projectCodes": [], "limitPerKind": 100, "reconcile": False,
                      "policyResourceId": self.state["policyResourceId"], "embeddingModelId": self.state["embeddingModelId"], "visionModelId": self.state["visionModelId"],
                      "mimsFrom": None, "incremental": False, "rebuild": False}, expected=(403,))
        self.check("migration-admin-only", True)
        first = self.migrate(admin, "first")
        self.check("first-no-source-failure", not first.get("failures"), first.get("failures"))
        targets = first["targets"]
        self.state["targets"] = targets
        self.checkpoint()
        identities = {(target["kind"], target.get("projectId", "")): target for target in targets}
        self.check("four-distinct-targets", len(targets) == 4 and len({t["resourceId"] for t in targets}) == 4)
        a = identities[("PROJECT", "OV-A")]
        b = identities[("PROJECT", "OV-B")]
        for target in (a, b):
            resource = admin.call("/resources/" + target["resourceId"])
            self.check("project-name-binding-" + target["projectId"], resource["name"] == "海外风电 A（" + target["projectId"] + "）" and resource["config"]["projectId"] == target["projectId"] and resource["config"]["policyResourceId"] == self.state["policyResourceId"])
        documents = self.documents(admin, targets, wait=True)
        self.save("indexed-documents.json", documents)
        expected_counts = {a["resourceId"]: 5, b["resourceId"]: 2, identities[("GLOBAL", "")]["resourceId"]: 3, identities[("MIMS", "")]["resourceId"]: 3}
        self.check("all-document-counts-indexed", all(len(documents[key]) == count and all(doc["status"] == "INDEXED" for doc in documents[key]) for key, count in expected_counts.items()), {key: [{"id": doc["id"], "status": doc["status"], "errorCode": doc.get("errorCode"), "error": doc.get("error")} for doc in values] for key, values in documents.items()})
        meeting = [doc for doc in documents[a["resourceId"]] if doc["name"].endswith("会议纪要.txt")]
        self.check("same-project-two-stage-file-reuse", len(meeting) == 2 and meeting[0]["id"] != meeting[1]["id"] and meeting[0]["fileId"] == meeting[1]["fileId"], meeting)
        self.check("cross-project-file-isolation", {doc["fileId"] for doc in documents[a["resourceId"]]}.isdisjoint({doc["fileId"] for doc in documents[b["resourceId"]]}))
        self.verify_vector_points(admin, targets, documents)
        initial = self.snapshot(admin, targets)
        self.save("snapshot-before-repeat.json", initial)
        physical_before = self.sql_snapshot("before-repeat")
        before_requests = self.external(self.fixture + "/requests")
        repeat = self.migrate(admin, "repeat")
        self.check("repeat-no-source-failure", not repeat.get("failures"), repeat.get("failures"))
        self.check("repeat-target-stability", {(t["kind"], t.get("projectId", ""), t["resourceId"]) for t in repeat["targets"]} == {(t["kind"], t.get("projectId", ""), t["resourceId"]) for t in targets})
        stable = self.snapshot(admin, targets)
        self.save("snapshot-after-repeat.json", stable)
        self.check("repeat-no-file-doc-version-job-growth", initial == stable)
        physical_after = self.sql_snapshot("after-repeat")
        if physical_before is not None:
            self.check("repeat-physical-table-counts-stable", physical_before == physical_after, {"before": physical_before, "after": physical_after})
        requests = self.external(self.fixture + "/requests")
        conditional = [r for r in requests[len(before_requests):] if r.get("path", "").startswith("/gims/upload/global/")]
        self.check("global-repeat-real-304", len(conditional) == 4 and all(r["status"] == 304 and r["conditional"] for r in conditional), conditional)
        self.check("dwg-no-download", not any(r.get("path", "").endswith(("/000001", "/000002")) for r in requests))
        self.check("mims-dwg-only-page-continued", {r.get("page") for r in requests if r.get("path") == "/mims/rest/open/attachments/list"}.issuperset({1, 2, 3}))
        self.verify_authorization(admin, reader, outsider, targets, a, b)
        self.verify_failure_recovery(admin, targets, initial)
        self.verify_source_update(admin, targets, a, first, initial)
        self.save("summary.json", {"status": "PASS", "passed": len(self.results), "models": self.state["modelEvidence"], "limitations": ["GIMS/MIMS/UserHub 来源为合成回环夹具；不证明真实上游业务系统", "没有执行服务重启或进程崩溃注入", "向量服务为真实服务，模型来源见 models 字段"]})

    def verify_authorization(self, admin, reader, outsider, targets, a, b):
        for target in targets:
            resource = admin.call("/resources/" + target["resourceId"])
            if resource["status"] != "PUBLISHED":
                admin.call("/resources/" + resource["id"] + "/publish", {"recordVersion": resource["recordVersion"]})
        members = [t["resourceId"] for t in targets] + [self.state["policyResourceId"], self.state["embeddingModelId"], self.state["visionModelId"]]
        bundle = admin.call("/resource-bundles", {"name": "附件迁移 HTTP 试点包", "resourceIds": members, "menuIds": []})
        self.state["bundleId"] = bundle["id"]
        self.checkpoint()
        for target in targets:
            reader.call("/knowledge-spaces/" + target["resourceId"] + "/search", {"query": "FACT", "topK": 20}, expected=(403, 404))
            outsider.call("/knowledge-spaces/" + target["resourceId"] + "/search", {"query": "FACT", "topK": 20}, expected=(403, 404))
        grant = admin.call("/resource-bundle-grants", {"bundleId": bundle["id"], "subjectType": "USER", "subjectId": reader.actor["userId"], "actions": ["USE"], "orgScope": "SELF"})
        self.state["grantId"] = grant["id"]
        self.checkpoint()
        for target in targets:
            query = "OV-A_SHARED_STAGE_FACT" if target == a else "OV-B_ONLY_FACT" if target == b else "GLOBAL_SHARED_FACT" if target["kind"] == "GLOBAL" else "MIMS_TEXT_FACT"
            found = reader.call("/knowledge-spaces/" + target["resourceId"] + "/search", {"query": query, "topK": 50})
            self.check("bundle-reader-vector-" + target["resourceId"], found.get("mode") == "VECTOR" and bool(found.get("items")) and all(item.get("retrievalMode") == "VECTOR" and item["resourceId"] == target["resourceId"] for item in found["items"]), found)
            reader.call("/knowledge-spaces/" + target["resourceId"] + "/documents", expected=(403,))
            file_id = rows(admin.call("/knowledge-spaces/" + target["resourceId"] + "/documents"))[0]["fileId"]
            reader.call("/files/" + file_id + "/download", expected=(403,))
            outsider.call("/knowledge-spaces/" + target["resourceId"] + "/search", {"query": query, "topK": 5}, expected=(403, 404))
        a_found = reader.call("/knowledge-spaces/" + a["resourceId"] + "/search", {"query": "会议纪要 投资决策 项目立项", "topK": 50})
        self.check("selected-a-no-b", all("OV-B_ONLY_FACT" not in item["text"] and item["resourceId"] == a["resourceId"] for item in a_found["items"]))
        sources = [item.get("source", {}) for item in a_found["items"]]
        source_text = json.dumps(sources, ensure_ascii=False)
        self.check("stage-and-node-citations", "投资决策" in source_text and "项目立项" in source_text and "建设单位－材料类别" in source_text, sources)
        filing = reader.call("/knowledge-spaces/" + a["resourceId"] + "/search", {"query": "建前准备 F-2026-11", "topK": 50})
        self.check("filing-stage-citation", "建前准备" in json.dumps([v.get("source", {}) for v in filing["items"]], ensure_ascii=False))
        admin.call("/resource-bundle-grants/" + grant["id"], method="DELETE")
        for target in targets:
            reader.call("/knowledge-spaces/" + target["resourceId"] + "/search", {"query": "FACT", "topK": 5}, expected=(403, 404))
        self.check("bundle-revocation-immediate", True)
        self.state["grantRevoked"] = True
        self.checkpoint()

    def verify_failure_recovery(self, admin, targets, initial):
        self.control(stageFailures=[2], mimsFailPage=2)
        try:
            failed = self.migrate(admin, "partial-source-failure")
            self.check("source-failures-visible", bool(failed.get("failures")), failed.get("failures"))
            self.check("partial-source-failure-preserves-documents", self.snapshot(admin, targets) == initial)
        finally:
            self.control(stageFailures=[], mimsFailPage=0)
        recovered = self.migrate(admin, "source-recovery")
        self.check("source-recovery-no-growth", not recovered.get("failures") and self.snapshot(admin, targets) == initial, recovered.get("failures"))

    def verify_source_update(self, admin, targets, target_a, first, initial):
        source = next(item for item in first["items"] if item["kind"] == "PROJECT" and item["projectId"] == "OV-A" and item["stageCode"] == 3)
        document_id = source["documentId"]
        self.control(projectVersion=2)
        changed = self.migrate(admin, "one-stage-new-content", kinds=["PROJECT"])
        self.check("stage-update-no-source-failure", not changed.get("failures"), changed.get("failures"))
        documents = self.documents(admin, targets, wait=True)
        after = self.snapshot(admin, targets)
        self.save("snapshot-one-stage-update.json", after)
        before_version = initial[target_a["resourceId"]][document_id]
        after_version = after[target_a["resourceId"]][document_id]
        self.check("one-stage-keeps-document-adds-version", after_version["sourceVersion"] == before_version["sourceVersion"] + 1 and after_version["versions"] == before_version["versions"] + 1 and after_version["fileId"] != before_version["fileId"] and after_version["jobId"] != before_version["jobId"], {"before": before_version, "after": after_version})
        untouched = {rid: {did: data for did, data in values.items() if did != document_id} for rid, values in initial.items()}
        actual_untouched = {rid: {did: data for did, data in values.items() if did != document_id} for rid, values in after.items()}
        self.check("other-stage-project-global-mims-unchanged", untouched == actual_untouched)
        updated = next(doc for doc in documents[target_a["resourceId"]] if doc["id"] == document_id)
        self.verify_vector_points(admin, [target_a], {target_a["resourceId"]: [updated]}, label="updated-vector-readback")
        before_counts = self.sql_snapshot("updated-before-repeat")
        repeat = self.migrate(admin, "updated-repeat", kinds=["PROJECT"])
        self.check("updated-repeat-stable", not repeat.get("failures") and after == self.snapshot(admin, targets))
        if before_counts is not None:
            after_counts = self.sql_snapshot("updated-after-repeat")
            self.check("updated-repeat-physical-counts-stable", before_counts == after_counts, {"before": before_counts, "after": after_counts})


class Client:
    def __init__(self, pilot, name):
        self.pilot = pilot
        self.name = name
        self.opener = build_opener(HTTPCookieProcessor(CookieJar()))
        self.actor = None

    def call(self, path, body=None, method=None, expected=(200,), timeout=45):
        expected = (expected,) if isinstance(expected, int) else expected
        payload = None if body is None else json.dumps(body, ensure_ascii=False).encode()
        request = Request(self.pilot.base + path, payload, {"Content-Type": "application/json"}, method=method or ("POST" if body is not None else "GET"))
        started = time.time()
        try:
            response = self.opener.open(request, timeout=timeout)
        except HTTPError as error:
            response = error
        with response:
            data = response.read()
            value = json.loads(data) if data else None
            evidence = {"identity": self.name, "method": request.method, "path": path, "status": response.code, "seconds": round(time.time() - started, 3), "response": value}
            if path == "/credentials":
                evidence["response"] = {"saved": response.code == 200}
            self.pilot.transcript.append(evidence)
            self.pilot.save("http-transcript.json", self.pilot.transcript)
            assert response.code in expected, f"{self.name} {request.method} {path}: expected {expected}, actual {response.code}: {value}"
            return value


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--settings", required=True, help="主代理提供的隔离环境私有 JSON，不复制到证据")
    parser.add_argument("--output", required=True)
    args = parser.parse_args()
    pilot = Pilot(json.loads(Path(args.settings).read_text()), args.output)
    try:
        pilot.run()
    except Exception as error:
        pilot.save("failure.json", {"type": type(error).__name__, "error": str(error), "traceback": traceback.format_exc()})
        raise


if __name__ == "__main__":
    main()
