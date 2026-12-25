"""将投资助手同一快照的六个 CSV 转为平台 PostgreSQL 导入 SQL。"""
from __future__ import annotations

import argparse
from collections import Counter, defaultdict
import csv
from datetime import datetime, timezone
from hashlib import sha256
import io
import json
import mimetypes
import os
from pathlib import Path, PurePosixPath
import re
import sys
import tarfile
import tempfile
from urllib.parse import urlsplit
import uuid


EXPORT_COLUMNS = {
    "export_snapshot": "source_database snapshot_at tenant_id agent_type transaction_read_only transaction_isolation session_count message_count context_count run_count",
    "sessions": "session_id tenant_id user_id agent_type status_cd title created_at updated_at last_message_at",
    "messages": "message_id session_id tenant_id user_id run_id role generation_status content content_blocks_json created_at updated_at finished_at",
    "runs": "run_id session_id tenant_id user_id request_id status started_at finished_at",
    "session_contexts": "session_id tenant_id user_id session_memory compact_summary protected_context_json",
    "attachments": "session_id tenant_id user_id run_id file_id file_role version_id content_sha256 files_name files_size files_path file_status_cd",
}

TARGET_COLUMNS = {
    "chat_session": "id owner_principal_id entry_resource_id title opened_at created_at updated_at",
    "runtime_run": "id session_id owner_principal_id entry_resource_id request_id execution_mode run_status last_sequence cancel_requested input_text result_data accepted_at started_at finished_at business_updated_at created_at updated_at",
    "chat_message": "id owner_principal_id session_id run_id role content sent_at created_at updated_at",
    "file_object": "id owner_principal_id run_id name size_bytes mime_type sha256 category storage_backend endpoint region bucket object_key path_style access_key_credential_ref secret_key_credential_ref file_created_at_iso created_at updated_at",
    "runtime_run_attachment": "run_id file_id ordinal created_at updated_at",
    "runtime_event": "id owner_principal_id run_id session_id sequence event_type resource_id occurred_at event_data created_at updated_at",
    "native_agent_state": "id principal_ref principal_ref_present session_namespace state_key state_version serialization_version value_kind state_json native_deleted created_at updated_at",
}
ACTIVE_SOURCE_FILES = {"0", "VALID"}
TERMINAL = {"SUCCESS": "COMPLETED", "FAILED": "FAILED", "CANCELLED": "CANCELLED", "INTERRUPTED": "INTERRUPTED"}
INTERNAL_SOURCES = {"SYSTEM", "INTERNAL", "INTERNAL_PROMPT", "DEVELOPER"}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def index_by(rows, key, name):
    indexed = {key(row): row for row in rows}
    require(len(indexed) == len(rows), f"{name} 存在重复键")
    return indexed


def read_csv(stream, columns, name):
    reader = csv.DictReader(stream, strict=True)
    require(reader.fieldnames and len(set(reader.fieldnames)) == len(reader.fieldnames)
            and set(columns.split()).issubset(reader.fieldnames), f"{name} 表头不正确")
    result = []
    for row in reader:
        require(None not in row and None not in row.values(), f"{name} 第 {reader.line_num} 行列数不正确")
        result.append(row)
    return result


def read_archive(path):
    expected = {f"investment_{name}.csv": name for name in EXPORT_COLUMNS}
    data = {}
    with tarfile.open(path, "r:gz") as archive:
        for member in archive:
            member_path = PurePosixPath(member.name)
            name = expected.get(member_path.name)
            if name is None:
                continue
            require(member.isfile() and not member_path.is_absolute() and ".." not in member_path.parts
                    and name not in data, "压缩包内的 CSV 路径、类型或名称重复")
            with archive.extractfile(member) as binary, io.TextIOWrapper(binary, "utf-8-sig", newline="") as text:
                data[name] = read_csv(text, EXPORT_COLUMNS[name], member_path.name)
    require(data.keys() == EXPORT_COLUMNS.keys(), "压缩包缺少投资助手导出的 CSV")
    return data


def timestamp(value):
    if not value:
        return None
    normalized = datetime.fromisoformat(re.sub(r"([+-]\d{2})$", r"\1:00", value))
    require(normalized.tzinfo is not None, "CSV 时间缺少时区")
    return normalized.isoformat(sep=" ")


def compact_json(value):
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"))


def scope_key(row):
    return row["session_id"], row["tenant_id"], row["user_id"]


def run_key(row):
    return (*scope_key(row), row["run_id"])


def stable_id(prefix, namespace):
    return prefix + uuid.uuid5(uuid.NAMESPACE_URL, namespace).hex


def new_run_id(row):
    session_id, _, user_id, run_id = run_key(row)
    return stable_id("investment-history-", f"investment-run/{session_id}/{user_id}/{run_id}")


def new_message_id(row):
    value = row["message_id"]
    require(value.isascii() and value.isdecimal() and len(value) <= 20, "历史消息 ID 应为旧库整数 ID")
    return f"inv-msg-{int(value):020d}"


def source_snapshot(data):
    require(len(data["export_snapshot"]) == 1, "导出快照应有且仅有一行")
    snapshot = data["export_snapshot"][0]
    require((snapshot["source_database"], snapshot["tenant_id"], snapshot["agent_type"]) == ("gims", "default", "default-chat")
            and snapshot["transaction_read_only"] == "on"
            and snapshot["transaction_isolation"].lower() == "repeatable read", "快照范围或事务模式不正确")
    for table, count in (("sessions", "session_count"), ("messages", "message_count"),
                         ("runs", "run_count"), ("session_contexts", "context_count")):
        require(len(data[table]) == int(snapshot[count]), f"{table} 行数与快照不符")
    require(data["sessions"], "没有可导入的会话")
    require(not data["session_contexts"], "源包含旧专用上下文，须先确认该批次的 AgentScope 状态转换")
    return timestamp(snapshot["snapshot_at"])


def build_rows(data, args):
    snapshot_at = source_snapshot(data)
    sessions = index_by(data["sessions"], lambda row: row["session_id"], "会话")
    runs = index_by(data["runs"], run_key, "Run")
    messages = index_by(data["messages"], new_message_id, "消息")
    attachments = index_by(data["attachments"], lambda row: (*scope_key(row), row["file_id"]), "附件版本清单")
    source_users = {row["user_id"] for row in sessions.values()}
    require(all(row["session_id"] and row["user_id"] and row["tenant_id"] == "default"
                and row["status_cd"] == "VALID" and row["agent_type"] == "default-chat"
                for row in sessions.values()), "会话归属或导出范围不正确")
    for name in ("runs", "messages", "attachments"):
        for row in data[name]:
            session = sessions.get(row["session_id"])
            require(session is not None and scope_key(row) == scope_key(session), f"{name} 中有记录的归属与会话不一致")

    rows = {table: [] for table in TARGET_COLUMNS}
    message_runs = defaultdict(dict)
    session_messages = defaultdict(list)
    message_blocks = {}
    counts = Counter()
    for mid, message in sorted(messages.items()):
        key = run_key(message)
        role = message["role"]
        require(role in {"USER", "ASSISTANT"} and key in runs and role not in message_runs[key],
                "消息必须有明确 Run 和角色，同一 Run 的角色不能重复")
        message_runs[key][role] = message
        session_messages[message["session_id"]].append(message)
        blocks = json.loads(message["content_blocks_json"])
        require(isinstance(blocks, list) and all(isinstance(block, dict) for block in blocks), "消息内容块格式不正确")
        message_blocks[mid] = blocks
        created = timestamp(message["created_at"])
        require(created, "消息缺少创建时间")
        rows["chat_message"].append((mid, message["user_id"], message["session_id"], new_run_id(message), role.lower(),
                                     message["content"], created, created, timestamp(message["updated_at"]) or created))

    for session_id, session in sorted(sessions.items()):
        history = session_messages[session_id]
        first_prompt = next((message["content"] for message in history if message["role"] == "USER"), "")
        title = session["title"].strip() or " ".join(first_prompt.split())[:45] or "历史会话"
        created = timestamp(session["created_at"])
        require(created, "会话缺少创建时间")
        last = timestamp(session["last_message_at"]) or timestamp(session["updated_at"]) or created
        rows["chat_session"].append((session_id, session["user_id"], args.agent_id, title, created, created, last))
        completed = {run_key(message) for message in history if message["role"] == "ASSISTANT"
                     and message["generation_status"] in {"COMPLETED", ""} and message["content"].strip()}
        context = [message for message in history if run_key(message) in completed and message["content"].strip()]
        if context:
            namespace = f"{session_id}:{args.agent_id}"
            state = agent_state(namespace, context)
            rows["native_agent_state"].append((namespace, session["user_id"], True, namespace, "agent_state", 1, 1,
                                                "VALUE", compact_json(state), False, snapshot_at, snapshot_at))

    run_times = {}
    for key, run in sorted(runs.items()):
        require(run["run_id"] and run["status"] in TERMINAL, "导出中包含非终态或未识别的 Run")
        pair = message_runs[key]
        user = pair.get("USER", {})
        assistant = pair.get("ASSISTANT", {})
        status = TERMINAL[run["status"]]
        if assistant.get("generation_status") in {"FAILED", "CANCELLED", "INTERRUPTED"}:
            status = assistant["generation_status"]
        started = timestamp(run["started_at"])
        accepted = started or timestamp(user.get("created_at")) or timestamp(run["finished_at"]) \
            or timestamp(sessions[run["session_id"]]["created_at"])
        finished = timestamp(run["finished_at"]) or timestamp(assistant.get("finished_at")) \
            or timestamp(assistant.get("created_at")) or accepted
        run_times[key] = finished
        rows["runtime_run"].append((new_run_id(run), run["session_id"], run["user_id"], args.agent_id, run["request_id"] or None,
                                    "LEGACY_IMPORT", status, 0, status == "CANCELLED", user.get("content", ""),
                                    compact_json({"text": assistant.get("content", "")}), accepted, started, finished, finished,
                                    accepted, finished))

    file_mentions = defaultdict(list)
    legacy_events = []
    last_sequences = defaultdict(int)
    upload_links = set()
    for mid, message in sorted(messages.items()):
        rid = new_run_id(message)
        at = timestamp(message["finished_at"] or message["updated_at"] or message["created_at"])
        files_for_message = []
        for block_index, block in enumerate(message_blocks[mid]):
            origin = block.get("source") or "agent"
            if origin.upper() in INTERNAL_SOURCES:
                continue
            kind = block["type"]
            if kind == "file":
                file = block["file"]
                key = (*scope_key(message), file["fileId"])
                record = attachments.get(key)
                wanted = "INPUT" if message["role"] == "USER" else "OUTPUT"
                require(record is not None and record["file_role"] == wanted and file["direction"] == wanted,
                        "消息文件引用缺少同账号同会话的附件清单或文件方向有冲突")
                require(file.get("fileName") in {record["files_name"], None, ""}, "同一文件 ID 的名称不一致")
                files_for_message.append(key)
                file_mentions[key].append((message, file.get("mimeType"), len(files_for_message) - 1))
                counts[f"{wanted.lower()}_message_references"] += 1
                if record["version_id"] != (file.get("versionId") or ""):
                    counts["references_with_different_archive_version"] += 1
                continue
            if message["role"] != "ASSISTANT":
                continue
            for event_type, payload in visible_trace(block, origin, block_index, mid, args.agent_id):
                last_sequences[rid] += 1
                number = last_sequences[rid]
                event_id = f"inv-event-{mid[8:]}-{number:06d}"
                rows["runtime_event"].append(event_row(event_id, message, number, event_type, args.agent_id, at, payload))
        if files_for_message:
            # 本机早期试跑的提示事件占过一个序号，保留其确定性 ID 以便资料补齐后退役。
            last_sequences[rid] += 1
            event_id = f"inv-event-{mid[8:]}-{last_sequences[rid]:06d}"
            legacy_events.append((event_id, message["user_id"], rid, message["session_id"]))

    seen_keys = {}
    mime_detector = mimetypes.MimeTypes()
    for key, source in sorted(attachments.items()):
        stored = source["files_path"]
        bucket, slash, object_key = stored.partition("/")
        require(slash and re.fullmatch(r"[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]", bucket)
                and object_key and not object_key.startswith("/") and stored == stored.strip(), "附件对象路径不是 bucket/object_key")
        checksum = source["content_sha256"].lower()
        require(re.fullmatch(r"[0-9a-f]{64}", checksum) and source["file_status_cd"] in ACTIVE_SOURCE_FILES,
                "附件原件 SHA-256 缺失或文件元数据无效")
        size = int(source["files_size"])
        require(size >= 0 and source["file_id"] and source["files_name"] and source["file_role"] in {"INPUT", "OUTPUT"},
                "附件元数据缺少文件标识、文件名、大小或方向")
        same_object = seen_keys.setdefault((bucket, object_key), (source["user_id"], size, checksum))
        require(same_object == (source["user_id"], size, checksum), "同一对象键关联了不同账号或不同原件")
        source_file = "/".join(key)
        fid = stable_id("inv-file-", f"investment-file-object/{source_file}")
        mentions = file_mentions.get(key, [])
        mime = next((value for _, value, _ in mentions if value), None) or \
            mime_detector.guess_type(source["files_name"])[0] or "application/octet-stream"
        file_role = source["file_role"]
        output_run = None
        rids = {new_run_id(message) for message, _, _ in mentions}
        if file_role == "OUTPUT":
            require(len(rids) <= 1, "一个生成文件被多个旧 Run 声明")
            if rids:
                output_run = next(iter(rids))
        at = run_times.get(run_key(source)) or timestamp(sessions[source["session_id"]]["created_at"])
        rows["file_object"].append((fid, source["user_id"], output_run, source["files_name"], size, mime, checksum,
                                    "UPLOAD" if file_role == "INPUT" else "ARTIFACT", "s3", args.s3_endpoint, args.s3_region,
                                    bucket, object_key, True, args.s3_access_ref, args.s3_secret_ref, at, at, at))
        counts["input_files" if file_role == "INPUT" else "output_files"] += 1
        if not mentions:
            counts["files_without_message"] += 1
        if file_role == "INPUT":
            for message, _, ordinal in mentions:
                link = (new_run_id(message), fid)
                if link not in upload_links:
                    upload_links.add(link)
                    rows["runtime_run_attachment"].append((*link, ordinal, at, at))
        elif output_run:
            message, _, _ = mentions[0]
            last_sequences[output_run] += 1
            event_id = stable_id("inv-artifact-", f"investment-artifact/{output_run}/{fid}")
            file = {"id": fid, "name": source["files_name"], "mimeType": mime, "size": size}
            rows["runtime_event"].append(event_row(event_id, message, last_sequences[output_run], "artifact.ready",
                                                   args.agent_id, at, {"file": file}))

    for key, values in rows.items():
        counts[key] = len(values)
    counts["users"] = len(source_users)
    counts["minio_objects"] = len(seen_keys)
    return rows, legacy_events, source_users, snapshot_at, dict(sorted(counts.items()))


def visible_trace(block, origin, block_index, mid, agent_id):
    agent = agent_id if origin == "agent" else origin
    base = {"agentId": agent, "messageId": mid}
    if block["type"] == "thinking" and block.get("text"):
        payload = {**base, "blockId": block.get("blockId") or f"{mid}:{block_index}"}
        yield "reasoning.delta", {**payload, "delta": block["text"]}
        yield "reasoning.completed", payload
    if block["type"] in {"tool_call", "tool_result"} and block.get("tool"):
        tool = block["tool"]
        payload = {**base, "callId": f"{origin}/{tool['callId']}", "name": tool["name"],
                   "displayName": tool.get("displayName") or tool["name"]}
        if block["type"] == "tool_call":
            yield "tool.started", payload
        elif tool["status"] in {"SUCCESS", "COMPLETED", "ERROR"}:
            success = tool["status"] != "ERROR"
            yield ("tool.completed" if success else "tool.failed"), {**payload, "state": "SUCCESS" if success else "ERROR"}


def event_row(event_id, message, sequence, kind, resource, instant, payload):
    return (event_id, message["user_id"], new_run_id(message), message["session_id"], sequence, kind, resource, instant,
            compact_json(payload), instant, instant)


def agent_state(namespace, context):
    # AgentScope 2.0.4 的 AgentState JSON。所属账号及 UUID 存储键在目标库解析后生成。
    messages = []
    for row in context:
        instant = datetime.fromisoformat(timestamp(row["created_at"])).astimezone(timezone.utc)
        messages.append({"id": new_message_id(row), "name": row["role"].lower(), "role": row["role"],
                         "content": [{"type": "text", "text": row["content"]}], "metadata": {},
                         "timestamp": instant.replace(tzinfo=None).isoformat(sep=" ", timespec="milliseconds"), "usage": None})
    return {
        "session_id": namespace, "summary": "", "context": messages,
        "reply_id": stable_id("", f"investment-context/{namespace}"), "cur_iter": 0, "shutdown_interrupted": False,
        "permission_context": {"mode": "default", "working_directories": {}, "allow_rules": {},
                               "deny_rules": {}, "ask_rules": {}},
        "tool_context": {"max_cache_files": 100, "max_cache_bytes": 25000.0, "activated_groups": [], "spawn_registry": {}},
        "tasks_context": {"tasks": []}, "plan_mode_context": {"plan_active": False, "current_plan_file": None},
    }


def sql_value(value):
    if value is None:
        return "NULL"
    if isinstance(value, bool):
        return "TRUE" if value else "FALSE"
    if isinstance(value, int):
        return str(value)
    require("\0" not in value, "导出中包含 PostgreSQL 文本不能保存的 NUL")
    escaped = value.replace("\\", "\\\\").replace("'", "''").replace("\r", "\\r").replace("\n", "\\n").replace("\t", "\\t")
    return "E'" + escaped + "'"


def sql_insert(out, table, columns, rows):
    for offset in range(0, len(rows), 100):
        batch = rows[offset:offset + 100]
        out.write(f"INSERT INTO {table} ({columns}) VALUES\n")
        out.write(",\n".join("    (" + ", ".join(map(sql_value, row)) + ")" for row in batch))
        out.write(";\n")


def sql_guard(out, predicate, error):
    out.write(
        f"DO $$ BEGIN\n    IF {predicate} THEN\n"
        f"        RAISE EXCEPTION {sql_value(error)};\n"
        "    END IF;\nEND $$;\n"
    )


def sql_merge(out, table, keys, stable_columns):
    columns = TARGET_COLUMNS[table].split()
    stage = f"investment_{table}"
    linked = " AND ".join(f"existing.{key}=incoming.{key}" for key in keys.split())
    differs = " OR ".join(f"existing.{column} IS DISTINCT FROM incoming.{column}" for column in stable_columns.split())
    sql_guard(out, f"""EXISTS (
        SELECT 1 FROM {stage} incoming JOIN newplatform.{table} existing ON {linked}
        WHERE existing.status_cd <> 'VALID' OR {differs}
    )""", f"导入中止，目标 {table} 存在归属、数据或状态冲突")
    out.write(f"""INSERT INTO newplatform.{table} ({", ".join(columns)})
SELECT {", ".join("incoming." + column for column in columns)}
FROM {stage} incoming
WHERE NOT EXISTS (SELECT 1 FROM newplatform.{table} existing WHERE {linked});\n\n""")


def sql_for_archive(out, rows, legacy_events, users, snapshot, counts, args):
    out.write(f"-- 投资助手历史快照 {snapshot}\n")
    out.write("-- " + compact_json(counts) + "\n")
    out.write("BEGIN;\nSET LOCAL client_encoding TO 'UTF8';\nSET LOCAL search_path TO pg_catalog, pg_temp, newplatform;\n")
    sql_guard(out, "current_database() <> " + sql_value(args.target_database), "导入中止，当前数据库与目标数据库不一致")
    out.write("SELECT pg_advisory_xact_lock(hashtext('investment:history:details'));\n")
    agent = sql_value(args.agent_id)
    sql_guard(out, f"""NOT EXISTS (
        SELECT 1 FROM newplatform.asset_resource
        WHERE id={agent} AND resource_type='AGENT' AND status_cd='VALID'
          AND lifecycle_status='PUBLISHED' AND published_version > 0
    )""", "导入中止，目标智能体不存在或未发布")
    access = sql_value(args.s3_access_ref[3:])
    secret = sql_value(args.s3_secret_ref[3:])
    if rows["file_object"]:
        sql_guard(out, f"(SELECT COUNT(*) FROM newplatform.platform_credential WHERE name IN ({access},{secret})) <> 2",
                  "导入中止，目标平台缺少共享 MinIO 的两项 DB 凭证引用")
    out.write("""CREATE TEMP TABLE investment_subjects (
    source_user_id TEXT PRIMARY KEY,
    external_subject_id TEXT NOT NULL
) ON COMMIT DROP;
""")
    sql_insert(out, "investment_subjects", "source_user_id, external_subject_id",
               [(user, args.login_aliases.get(user, user)) for user in sorted(users)])
    out.write("""CREATE TEMP TABLE investment_owners ON COMMIT DROP AS
SELECT s.source_user_id, e.platform_user_id
FROM investment_subjects s
JOIN newplatform.auth_connector c ON c.id='investment' AND c.code='investment' AND c.status_cd='VALID'
JOIN newplatform.auth_external_identity e ON e.connector_id=c.id
    AND e.external_subject_id=s.external_subject_id AND e.status_cd='VALID'
JOIN newplatform.iam_user u ON u.id=e.platform_user_id AND u.status_cd='VALID'
JOIN newplatform.iam_principal p ON p.id=e.platform_user_id AND p.status_cd='VALID';
""")
    out.write("""SELECT s.source_user_id AS unmapped_source_user FROM investment_subjects s
WHERE NOT EXISTS (SELECT 1 FROM investment_owners o WHERE o.source_user_id=s.source_user_id)
ORDER BY s.source_user_id;
""")
    sql_guard(out, f"""(SELECT COUNT(*) FROM investment_owners) <> {len(users)}
        OR (SELECT COUNT(DISTINCT platform_user_id) FROM investment_owners) <> {len(users)}""",
        "导入中止，存在缺失或重复的投资账号映射")
    for table, spec in TARGET_COLUMNS.items():
        columns = ", ".join(spec.split())
        stage = f"investment_{table}"
        # 临时表复用目标列类型，事务结束即释放。
        out.write(f"CREATE TEMP TABLE {stage} ON COMMIT DROP AS SELECT {columns} FROM newplatform.{table} WHERE FALSE;\n")
        sql_insert(out, stage, columns, rows[table])
        if "owner_principal_id" in spec.split():
            out.write(f"""UPDATE {stage} staged SET owner_principal_id=mapping.platform_user_id
FROM investment_owners mapping WHERE staged.owner_principal_id=mapping.source_user_id;\n""")
    out.write("""CREATE TEMP TABLE investment_previous_file_events ON COMMIT DROP AS
SELECT id, owner_principal_id, run_id, session_id FROM newplatform.runtime_event WHERE FALSE;
""")
    sql_insert(out, "investment_previous_file_events", "id, owner_principal_id, run_id, session_id", legacy_events)
    out.write("""UPDATE investment_previous_file_events staged SET owner_principal_id=mapping.platform_user_id
FROM investment_owners mapping WHERE staged.owner_principal_id=mapping.source_user_id;

""")

    sql_merge(out, "chat_session", "id", "owner_principal_id entry_resource_id")
    sql_merge(out, "runtime_run", "id", "owner_principal_id session_id entry_resource_id execution_mode run_status input_text result_data")
    sql_merge(out, "chat_message", "id", "owner_principal_id session_id run_id role content")
    sql_merge(out, "file_object", "id",
              "owner_principal_id run_id size_bytes sha256 storage_backend endpoint region bucket object_key path_style access_key_credential_ref secret_key_credential_ref")
    sql_merge(out, "runtime_run_attachment", "run_id file_id", "ordinal")
    sql_write_events(out)
    sql_write_states(out)
    out.write("""SELECT (SELECT COUNT(*) FROM investment_owners) AS users,
       (SELECT COUNT(*) FROM investment_chat_session) AS sessions,
       (SELECT COUNT(*) FROM investment_chat_message) AS messages,
       (SELECT COUNT(*) FROM investment_runtime_run) AS historical_runs,
       (SELECT COUNT(*) FROM investment_native_agent_state) AS state_candidates,
       (SELECT COUNT(*) FROM investment_file_object) AS minio_file_records,
       (SELECT COUNT(*) FROM investment_runtime_run_attachment) AS upload_links,
       (SELECT COUNT(*) FROM investment_runtime_event WHERE event_type='artifact.ready') AS artifact_links;
COMMIT;
""")


def sql_write_events(out):
    sql_guard(out, """EXISTS (
        SELECT 1 FROM investment_runtime_event incoming JOIN newplatform.runtime_event existing ON existing.id=incoming.id
        WHERE existing.status_cd <> 'VALID' OR existing.owner_principal_id IS DISTINCT FROM incoming.owner_principal_id
          OR existing.run_id IS DISTINCT FROM incoming.run_id OR existing.session_id IS DISTINCT FROM incoming.session_id
          OR existing.resource_id IS DISTINCT FROM incoming.resource_id OR existing.event_type IS DISTINCT FROM incoming.event_type
          OR existing.event_data IS DISTINCT FROM incoming.event_data
    )""", "导入中止，目标运行事件 ID 对应不同的数据")
    sql_guard(out, """EXISTS (
        SELECT 1 FROM investment_previous_file_events staged JOIN newplatform.runtime_event existing ON existing.id=staged.id
        WHERE existing.event_type <> 'legacy.file.references'
          OR existing.owner_principal_id IS DISTINCT FROM staged.owner_principal_id
          OR existing.run_id IS DISTINCT FROM staged.run_id OR existing.session_id IS DISTINCT FROM staged.session_id
    )""", "导入中止，旧附件提示事件不是本批会话数据")
    out.write("""WITH base AS (
    SELECT r.id, COALESCE(MAX(e.sequence),0) AS last_sequence
    FROM investment_runtime_run r LEFT JOIN newplatform.runtime_event e ON e.run_id=r.id
    GROUP BY r.id
), missing AS (
    SELECT i.*, b.last_sequence + ROW_NUMBER() OVER (PARTITION BY i.run_id ORDER BY i.sequence, i.id) AS assigned_sequence
    FROM investment_runtime_event i JOIN base b ON b.id=i.run_id
    WHERE NOT EXISTS (SELECT 1 FROM newplatform.runtime_event e WHERE e.id=i.id)
)
INSERT INTO newplatform.runtime_event
    (id, owner_principal_id, run_id, session_id, sequence, event_type, resource_id, occurred_at, event_data, created_at, updated_at)
SELECT id, owner_principal_id, run_id, session_id, assigned_sequence, event_type, resource_id, occurred_at, event_data, created_at, updated_at
FROM missing;
UPDATE newplatform.runtime_event e SET status_cd='DELETED', row_version=e.row_version+1, updated_at=CURRENT_TIMESTAMP
FROM investment_previous_file_events staged WHERE e.id=staged.id AND e.status_cd='VALID';
WITH cursors AS (
    SELECT r.id, COALESCE(MAX(e.sequence),0) AS last_sequence
    FROM investment_runtime_run r LEFT JOIN newplatform.runtime_event e ON e.run_id=r.id AND e.status_cd='VALID'
    GROUP BY r.id
)
UPDATE newplatform.runtime_run r SET last_sequence=c.last_sequence, row_version=r.row_version+1
FROM cursors c WHERE r.id=c.id AND r.last_sequence IS DISTINCT FROM c.last_sequence;

""")


def sql_write_states(out):
    # PostgreSQL 9.2 的 MD5 与 UUID 实现 Java UUID.nameUUIDFromBytes 的第 3 版 UUID。
    out.write("""WITH prepared AS (
    SELECT s.*, o.platform_user_id,
           md5(array_to_json(ARRAY[o.platform_user_id,s.session_namespace,s.state_key])::text) AS digest,
           (SELECT row_to_json(v)::text FROM (SELECT o.platform_user_id AS user_id) v) AS user_json
    FROM investment_native_agent_state s JOIN investment_owners o ON o.source_user_id=s.principal_ref
), resolved AS (
    SELECT (substr(digest,1,12) || '3' || substr(digest,14,3)
        || substr('89ab',mod(strpos('0123456789abcdef',substr(digest,17,1))-1,4)+1,1)
        || substr(digest,18))::uuid::text AS native_id,
        p.*, left(user_json,-1) || ',' || substr(state_json,2) AS native_json
    FROM prepared p
)
INSERT INTO newplatform.native_agent_state
    (id, principal_ref, principal_ref_present, session_namespace, state_key, state_version, serialization_version,
     value_kind, state_json, native_deleted, created_at, updated_at)
SELECT native_id, platform_user_id, principal_ref_present, session_namespace, state_key, state_version, serialization_version,
       value_kind, native_json, native_deleted, created_at, updated_at
FROM resolved s
WHERE NOT EXISTS (
    SELECT 1 FROM newplatform.native_agent_state n
    WHERE n.id=s.native_id OR (n.principal_ref=s.platform_user_id AND n.session_namespace=s.session_namespace AND n.state_key=s.state_key)
);

""")


def parse_args():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path, help="investment_data.tar.gz")
    parser.add_argument("--output", type=Path, required=True, help="生成的 UTF-8 SQL 文件")
    parser.add_argument("--agent-id", required=True, help="已发布智能体资源 ID")
    parser.add_argument("--target-database", default="gims", help="平台数据库名，默认 gims")
    parser.add_argument("--s3-endpoint", required=True, help="平台服务可访问的共享 MinIO S3 API 地址")
    parser.add_argument("--s3-region", default="us-east-1")
    parser.add_argument("--s3-access-ref", default="DB:storage.s3.access")
    parser.add_argument("--s3-secret-ref", default="DB:storage.s3.secret")
    parser.add_argument("--login-map", type=Path, help="可选 CSV，列为 source_user_id,investment_login_name")
    args = parser.parse_args()
    try:
        require(args.output.resolve() != args.archive.resolve(), "SQL 输出路径与压缩包路径相同")
        args.agent_id = str(uuid.UUID(args.agent_id))
        require(re.fullmatch(r"[A-Za-z0-9_.-]{1,63}", args.target_database), "目标数据库名称格式不正确")
        endpoint = urlsplit(args.s3_endpoint)
        require(endpoint.scheme in {"http", "https"} and endpoint.hostname and endpoint.username is None
                and not endpoint.query and not endpoint.fragment and not re.search(r"\s", args.s3_endpoint),
                "MinIO 地址须为不含凭证和查询参数的 HTTP(S) 地址")
        args.s3_endpoint = args.s3_endpoint.rstrip("/")
        require(re.fullmatch(r"[A-Za-z0-9-]+", args.s3_region), "S3 region 格式不正确")
        require(args.s3_access_ref != args.s3_secret_ref and all(re.fullmatch(r"DB:[A-Za-z0-9_.-]{1,120}", ref)
                for ref in (args.s3_access_ref, args.s3_secret_ref)), "S3 必须使用两项不同的 DB 凭证引用")
        args.login_aliases = {}
        if args.login_map:
            require(args.login_map.resolve() != args.output.resolve(), "SQL 输出路径与账号别名 CSV 相同")
            with args.login_map.open(encoding="utf-8-sig", newline="") as stream:
                aliases = read_csv(stream, "source_user_id investment_login_name", "投资账号别名")
            args.login_aliases = {key: value["investment_login_name"] for key, value in
                                  index_by(aliases, lambda row: row["source_user_id"], "投资账号别名").items()}
            require(all(args.login_aliases.values()), "投资账号别名缺少经核对的登录名")
    except (OSError, ValueError, csv.Error) as error:
        parser.exit(1, f"参数校验失败，{error}\n")
    return args


def main():
    csv.field_size_limit(64 * 1024 * 1024)
    args = parse_args()
    try:
        data = read_archive(args.archive)
        rows, legacy, users, snapshot, counts = build_rows(data, args)
        require(set(args.login_aliases).issubset(users), "投资账号别名包含这批未导出的旧账号")
        args.output.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(prefix="investment-sql-", dir=args.output.parent) as temporary:
            staged = Path(temporary) / args.output.name
            with open(staged, "x", encoding="utf-8", newline="\n", opener=lambda name, flags: os.open(name, flags, 0o600)) as output:
                sql_for_archive(output, rows, legacy, users, snapshot, counts, args)
            os.replace(staged, args.output)
    except (OSError, ValueError, KeyError, TypeError, csv.Error, tarfile.TarError) as error:
        print(f"SQL 生成失败，{error}", file=sys.stderr)
        return 1
    print(compact_json({"status": "GENERATED", "output": str(args.output), "snapshot": snapshot, **counts}))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

