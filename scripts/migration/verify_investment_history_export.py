"""在 CSV 导出目录校验源库快照，只输出计数和校验结果。"""

import argparse
import csv
import sys
from pathlib import Path
from typing import Optional, Sequence


OWNER_FIELDS = ("session_id", "tenant_id", "user_id")


def rows(directory: Path, suffix: str, required: tuple):
    path = directory / f"investment_{suffix}.csv"
    with path.open(encoding="utf-8", newline="") as file:
        reader = csv.DictReader(file, strict=True)
        if not reader.fieldnames or not set(required).issubset(reader.fieldnames):
            raise ValueError(f"{path.name} 表头不完整")
        for row in reader:
            if None in row or None in row.values():
                raise ValueError(f"{path.name} 第 {reader.line_num} 行列数不正确")
            yield row


def verify(directory: Path, attachment_counts: Optional[Sequence[int]]) -> None:
    tables = {
        "messages": "message_count",
        "session_contexts": "context_count",
        "runs": "run_count",
    }
    manifest = list(rows(directory, "export_snapshot", (
        "source_database", "snapshot_at", "tenant_id", "agent_type", "transaction_read_only",
        "transaction_isolation", "session_count", *tables.values(),
    )))
    if len(manifest) != 1:
        raise ValueError("快照信息应有且仅有一行")
    snapshot = manifest[0]
    if (
        snapshot["source_database"] != "gims"
        or not snapshot["snapshot_at"]
        or snapshot["tenant_id"] != "default"
        or snapshot["agent_type"] != "default-chat"
        or snapshot["transaction_read_only"] != "on"
        or snapshot["transaction_isolation"].lower() != "repeatable read"
    ):
        raise ValueError("快照范围或事务模式不正确")

    owners = {}
    for row in rows(directory, "sessions", (*OWNER_FIELDS, "agent_type", "status_cd")):
        session_id = row["session_id"]
        if (
            not session_id or session_id in owners or not row["user_id"]
            or row["tenant_id"] != "default" or row["agent_type"] != "default-chat"
            or row["status_cd"] != "VALID"
        ):
            raise ValueError("会话表存在重复 ID、无归属或超出导出范围的记录")
        owners[session_id] = (row["tenant_id"], row["user_id"])
    if len(owners) != int(snapshot["session_count"]):
        raise ValueError("会话 CSV 行数与快照统计不符")

    counts = {"sessions": len(owners)}
    for table, column in tables.items():
        count = 0
        for row in rows(directory, table, OWNER_FIELDS):
            if owners.get(row["session_id"]) != (row["tenant_id"], row["user_id"]):
                raise ValueError(f"{table} 存在归属不匹配的记录")
            count += 1
        if count != int(snapshot[column]):
            raise ValueError(f"{table} CSV 行数与快照统计不符")
        counts[table] = count

    file_ids = {"INPUT": set(), "OUTPUT": set()}
    attachment_rows = 0
    for row in rows(directory, "attachments", (*OWNER_FIELDS, "file_id", "file_role")):
        if owners.get(row["session_id"]) != (row["tenant_id"], row["user_id"]):
            raise ValueError("附件清单存在归属不匹配的记录")
        if row["file_role"] not in file_ids:
            raise ValueError("附件清单存在未知文件方向")
        attachment_rows += 1
        if row["file_id"]:
            file_ids[row["file_role"]].add(row["file_id"])

    input_count, output_count = len(file_ids["INPUT"]), len(file_ids["OUTPUT"])
    if attachment_counts is not None and (input_count, output_count) != tuple(attachment_counts):
        raise ValueError(f"文件清单与盘点不符，当前上传 {input_count} 个、生成 {output_count} 个")

    print("snapshot_at", snapshot["snapshot_at"])
    for label, count in counts.items():
        print(label, count)
    print("attachment_rows", attachment_rows)
    print("input_files", input_count)
    print("output_files", output_count)
    print("distinct_files", len(file_ids["INPUT"] | file_ids["OUTPUT"]))
    print("EXPORT_CSV_VERIFIED")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", nargs="?", type=Path, default=Path.cwd())
    parser.add_argument("--attachment-counts", type=int, nargs=2, metavar=("INPUT", "OUTPUT"),
                        help="与源库盘点得到的上传和生成文件数量对账")
    args = parser.parse_args()
    csv.field_size_limit(sys.maxsize)
    try:
        verify(args.directory, args.attachment_counts)
    except (OSError, ValueError, csv.Error) as error:
        parser.exit(1, f"导出校验失败，{error}\n")
