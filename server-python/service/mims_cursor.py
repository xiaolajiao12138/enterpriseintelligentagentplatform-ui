"""MIMS 金属附件补采游标窗口计算与推进条件。

对齐 Java 基线（AttachmentMigrationService / MimsAttachmentCollector / AttachmentLedger / AttachmentMapper）：
1. 显式传入 mimsFrom 时按独立时间窗口扫描，不读取也不推进默认共享游标；
2. 未传 mimsFrom 且 incremental=True 时读取 kb_attachment_target('MIMS', '') 游标并回退 120 秒作为重叠窗口；
3. 仅当完整扫描到合法空页、未设 limitPerKind、未显式传 mimsFrom、无 MIMS 失败且存在最大源创建时间（含已跳过 DWG）时，
   才单调推进共享游标。
"""

from dataclasses import dataclass
from datetime import datetime, timedelta

from sqlalchemy import text

from repository.bootstrap import lock
from service.local_session import SessionError

MIMS_INITIAL_TIME = "1970-01-01 00:00:00"
MIMS_TIME_FORMAT = "%Y-%m-%d %H:%M:%S"
MIMS_OVERLAP_SECONDS = 120
_MIMS_EPOCH = datetime(1970, 1, 1)
_MIMS_DWG_TYPES = frozenset({
    "dwg",
    ".dwg",
    "image/vnd.dwg",
    "image/x-dwg",
    "application/acad",
    "application/x-acad",
    "application/x-dwg",
    "application/x-autocad",
})


@dataclass(frozen=True)
class MimsScanWindow:
    """单轮 MIMS 列表扫描的起点与游标语义。"""

    since: str
    explicit_from: bool
    watermark: str = ""


@dataclass
class MimsScanProgress:
    """单轮 MIMS 分页扫描进度；只有到达合法空页才可标记 complete=True。"""

    complete: bool = False
    maximum_created_time: str = ""

    def observe(self, created_time: str) -> None:
        """记录本轮观察到的附件源创建时间（包含已跳过的 DWG），保留最大值。"""
        if created_time and created_time > self.maximum_created_time:
            self.maximum_created_time = created_time


def parse_mims_time(value) -> str:
    """入口单次严格校验 yyyy-MM-dd HH:mm:ss 格式（保留 MIMS 本地时间语义）。"""
    if not isinstance(value, str) or len(value) != 19:
        raise SessionError(400, "MIMS_SCAN_DATE_INVALID", "MIMS 时间须采用 yyyy-MM-dd HH:mm:ss")
    try:
        parsed = datetime.strptime(value, MIMS_TIME_FORMAT)
    except ValueError:
        raise SessionError(400, "MIMS_SCAN_DATE_INVALID", "MIMS 时间须采用 yyyy-MM-dd HH:mm:ss") from None
    formatted = parsed.strftime(MIMS_TIME_FORMAT)
    if formatted != value:
        raise SessionError(400, "MIMS_SCAN_DATE_INVALID", "MIMS 时间须采用 yyyy-MM-dd HH:mm:ss")
    return formatted


def is_mims_dwg(file_name: str, file_type: str = "") -> bool:
    """识别 MIMS DWG 图纸（按文件名后缀或 MIME/类型，跳过下载但仍计入最大源创建时间）。"""
    name = (file_name or "").strip().lower()
    kind = (file_type or "").strip().lower()
    return name.endswith(".dwg") or kind in _MIMS_DWG_TYPES


def resolve_mims_window(engine, request: dict) -> MimsScanWindow:
    """解析 MIMS 扫描起点：显式 mimsFrom 独立生效；增量模式读取共享水位并回退 120 秒。"""
    raw_from = request.get("mimsFrom")
    if raw_from is not None:
        if not isinstance(raw_from, str):
            raise SessionError(400, "MIMS_SCAN_DATE_INVALID", "MIMS 时间须采用 yyyy-MM-dd HH:mm:ss")
        explicit = raw_from.strip()
    else:
        explicit = ""
    if explicit:
        return MimsScanWindow(since=parse_mims_time(explicit), explicit_from=True, watermark="")
    if request.get("incremental"):
        with engine.connect() as db:
            cursor = db.execute(
                text(
                    """SELECT cursor_time FROM newplatform.kb_attachment_target
                    WHERE source_kind='MIMS' AND target_key=''"""
                )
            ).scalar_one_or_none()
        watermark = cursor.strip() if isinstance(cursor, str) else ""
        if watermark:
            valid_watermark = parse_mims_time(watermark)
            since_dt = max(_MIMS_EPOCH, datetime.strptime(valid_watermark, MIMS_TIME_FORMAT) - timedelta(seconds=MIMS_OVERLAP_SECONDS))
            return MimsScanWindow(
                since=since_dt.strftime(MIMS_TIME_FORMAT),
                explicit_from=False,
                watermark=valid_watermark,
            )
    return MimsScanWindow(since=MIMS_INITIAL_TIME, explicit_from=False, watermark="")


def should_advance_mims_cursor(
    window: MimsScanWindow,
    progress: MimsScanProgress,
    *,
    limit_per_kind,
    failures,
) -> bool:
    """对齐 Java AttachmentMigrationService 全部推进条件。"""
    if not progress.complete or limit_per_kind is not None or window.explicit_from:
        return False
    if not progress.maximum_created_time:
        return False
    return not any(isinstance(row, dict) and row.get("kind") == "MIMS" for row in failures)


def advance_mims_cursor(
    engine,
    resource_id: str,
    window: MimsScanWindow,
    progress: MimsScanProgress,
    *,
    limit_per_kind,
    failures,
) -> bool:
    """满足全部推进条件时，以分布式事务锁单调推进 MIMS 默认增量游标。"""
    if not resource_id or not should_advance_mims_cursor(
        window, progress, limit_per_kind=limit_per_kind, failures=failures
    ):
        return False
    maximum = parse_mims_time(progress.maximum_created_time)
    with engine.begin() as db:
        lock(db, "attachment-target:MIMS:")
        db.execute(
            text(
                """INSERT INTO newplatform.kb_attachment_target
                    (source_kind, target_key, knowledge_resource_id, cursor_time)
                VALUES ('MIMS', '', :resource, :cursor)
                ON CONFLICT (source_kind, target_key) DO UPDATE
                SET cursor_time = CASE
                    WHEN kb_attachment_target.cursor_time IS NULL
                         OR kb_attachment_target.cursor_time < EXCLUDED.cursor_time
                    THEN EXCLUDED.cursor_time
                    ELSE kb_attachment_target.cursor_time
                END
                WHERE kb_attachment_target.knowledge_resource_id = EXCLUDED.knowledge_resource_id"""
            ),
            {"resource": resource_id, "cursor": maximum},
        )
    return True
