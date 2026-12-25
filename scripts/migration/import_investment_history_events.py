"""向已完成首轮导入的本机原库补写投资会话的可展示运行事件。"""
import argparse
from collections import Counter, defaultdict
import csv
import io
import json
from pathlib import Path
import re
import subprocess
import uuid


DETAIL_SQL = """
BEGIN;
SELECT pg_advisory_xact_lock(hashtext('investment:history:details'));
CREATE TEMP TABLE investment_history_events ON COMMIT DROP AS
SELECT id,owner_principal_id,run_id,session_id,sequence,event_type,resource_id,occurred_at,event_data
FROM newplatform.runtime_event WHERE false;
COPY investment_history_events FROM STDIN WITH (FORMAT csv);
"""

COMMIT_SQL = """
DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM investment_history_events e
        LEFT JOIN newplatform.runtime_run r ON r.id=e.run_id
            AND r.session_id=e.session_id AND r.owner_principal_id=e.owner_principal_id
            AND r.entry_resource_id=e.resource_id AND r.execution_mode='LEGACY_IMPORT'
            AND r.run_status IN ('COMPLETED','FAILED','CANCELLED','INTERRUPTED') AND r.status_cd='VALID'
        WHERE r.id IS NULL
    ) THEN RAISE EXCEPTION 'investment history owner, session, run or resource mismatch';
    END IF;
    IF EXISTS (
        SELECT 1 FROM investment_history_events e
        JOIN newplatform.runtime_event b ON b.run_id=e.run_id AND b.sequence=e.sequence
        WHERE b.id IS DISTINCT FROM e.id OR b.event_data IS DISTINCT FROM e.event_data
            OR b.event_type IS DISTINCT FROM e.event_type OR b.status_cd<>'VALID'
    ) THEN RAISE EXCEPTION 'investment history event sequence collision';
    END IF;
END
$$;
INSERT INTO newplatform.runtime_event
    (id,owner_principal_id,run_id,session_id,sequence,event_type,resource_id,occurred_at,event_data,created_at,updated_at)
SELECT e.id,e.owner_principal_id,e.run_id,e.session_id,e.sequence,e.event_type,e.resource_id,e.occurred_at,e.event_data,
    e.occurred_at,e.occurred_at
FROM investment_history_events e
WHERE NOT EXISTS (SELECT 1 FROM newplatform.runtime_event b WHERE b.id=e.id);
UPDATE newplatform.runtime_run r
SET last_sequence=imported.max_sequence
FROM (SELECT run_id, MAX(sequence) AS max_sequence FROM investment_history_events GROUP BY run_id) imported
WHERE r.id=imported.run_id AND r.last_sequence<imported.max_sequence;
SELECT b.event_type,COUNT(*)
FROM investment_history_events e JOIN newplatform.runtime_event b ON b.id=e.id
GROUP BY b.event_type ORDER BY b.event_type;
COMMIT;
"""


def read_csv(folder, export_name):
    with (folder / f"investment_{export_name}.csv").open(encoding="utf-8", newline="") as source:
        return list(csv.DictReader(source, strict=True))


def source_key(row):
    return row["session_id"], row["tenant_id"], row["user_id"]


def prepare_events(folder, fixture):
    messages = read_csv(folder, "messages")
    snapshot, = read_csv(folder, "export_snapshot")
    if len(messages) != int(snapshot["message_count"]) or snapshot["transaction_read_only"] != "on":
        raise ValueError("CSV 和源库快照不匹配")
    file_rows = read_csv(folder, "attachments")
    archived = {(source_key(item), item["file_id"]): item for item in file_rows}
    if len(archived) != len(file_rows):
        raise ValueError("附件清单在同一用户会话下存在重复文件 ID")

    output = io.StringIO()
    writer = csv.writer(output, lineterminator="\n")
    next_sequence = defaultdict(int)
    referenced = set()
    counts = Counter()
    for message in sorted(messages, key=lambda row: int(row["message_id"])):
        session, _, user = source_key(message)
        source_run = "/".join((session, user, message["run_id"]))
        run = "investment-history-" + uuid.uuid5(uuid.NAMESPACE_URL, f"investment-run/{source_run}").hex
        owner = fixture["sourceUsers"][user]["platformUserId"]
        resource = fixture["resourceId"]
        message_id = f"inv-msg-{int(message['message_id']):020d}"
        timestamp = message["finished_at"] or message["updated_at"] or message["created_at"]
        file_references = []

        def write_event(kind, payload):
            next_sequence[run] += 1
            sequence = next_sequence[run]
            event_id = f"inv-event-{message_id[8:]}-{sequence:06d}"
            writer.writerow((event_id, owner, run, session, sequence, kind, resource, timestamp,
                             json.dumps(payload, ensure_ascii=False, separators=(",", ":"))))
            counts[kind] += 1

        for index, block in enumerate(json.loads(message["content_blocks_json"])):
            origin = block.get("source") or "agent"
            if origin.upper() in {"SYSTEM", "INTERNAL", "INTERNAL_PROMPT", "DEVELOPER"}:
                continue
            kind = block["type"]
            if kind == "file":
                file = block["file"]
                key = (source_key(message), file["fileId"])
                archive = archived[key]
                expected_role = "INPUT" if message["role"] == "USER" else "OUTPUT"
                if file["direction"] != expected_role or archive["file_role"] != expected_role:
                    raise ValueError("附件角色与消息角色不匹配")
                referenced.add(key)
                reference = uuid.uuid5(uuid.NAMESPACE_URL, f"investment-file/{session}/{file['fileId']}/{file.get('versionId')}")
                file_references.append({"id": f"legacy-file-{reference.hex}", "name": archive["files_name"],
                                        "mimeType": file.get("mimeType") or "", "size": int(archive["files_size"])})
                counts[f"{expected_role}_references"] += 1
                if archive["version_id"] != file.get("versionId"):
                    counts["references_with_another_archive_version"] += 1
            elif message["role"] == "ASSISTANT":
                agent = resource if origin == "agent" else origin
                if kind == "thinking" and block.get("text"):
                    metadata = {"agentId": agent, "messageId": message_id,
                                "blockId": block.get("blockId") or f"{message_id}:{index}"}
                    write_event("reasoning.delta", {**metadata, "delta": block["text"]})
                    write_event("reasoning.completed", metadata)
                elif kind in {"tool_call", "tool_result"} and block.get("tool"):
                    tool = block["tool"]
                    metadata = {"agentId": agent, "messageId": message_id, "callId": f"{origin}/{tool['callId']}",
                                "name": tool["name"], "displayName": tool.get("displayName") or tool["name"]}
                    # 旧块没有可靠耗时，且可能含受权限限制的参数和结果。
                    if kind == "tool_call":
                        write_event("tool.started", metadata)
                    elif tool["status"] in {"SUCCESS", "COMPLETED", "ERROR"}:
                        ok = tool["status"] != "ERROR"
                        write_event("tool.completed" if ok else "tool.failed",
                                    {**metadata, "state": "SUCCESS" if ok else "ERROR"})
        if file_references:
            write_event("legacy.file.references", {"messageId": message_id, "files": file_references})

    counts["unlinked_manifest_files"] = len(archived.keys() - referenced)
    counts["runs_with_events"] = len(next_sequence)
    counts["max_events_on_one_run"] = max(next_sequence.values(), default=0)
    return output.getvalue(), counts


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--export-dir", type=Path, required=True)
    parser.add_argument("--fixture", type=Path, required=True, help="本机首轮导入的资源与用户映射 JSON")
    parser.add_argument("--container", help="仅接受原库在本机 127.0.0.1:5432 的容器 ID。省略则只转换和计数")
    args = parser.parse_args()
    csv.field_size_limit(64 * 1024 * 1024)
    fixture = json.loads(args.fixture.read_text(encoding="utf-8"))
    payload, counts = prepare_events(args.export_dir, fixture)
    print(json.dumps({"snapshotPlan": dict(counts)}, ensure_ascii=False), flush=True)
    if args.container:
        if not re.fullmatch(r"[a-f0-9]{12,64}", args.container):
            raise SystemExit("请使用 Docker 容器 ID")
        port = subprocess.check_output(["docker", "port", args.container, "5432/tcp"], text=True).strip()
        if port != "127.0.0.1:5432":
            raise SystemExit("目标容器未绑定原库端口 127.0.0.1:5432")
        process = subprocess.run(
            ["docker", "exec", "-i", args.container, "psql", "-XAt", "-v", "ON_ERROR_STOP=1",
             "-v", "VERBOSITY=terse", "-U", "postgres", "-d", "agent_platform"],
            input=DETAIL_SQL + payload + "\\.\n" + COMMIT_SQL,
            text=True, check=False,
        )
        if process.returncode:
            raise SystemExit(f"investment_history_details outcome=FAILED exitCode={process.returncode}")
        print("investment_history_details outcome=COMMITTED", flush=True)


if __name__ == "__main__":
    main()

