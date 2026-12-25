"""用户级定时计划与触发调度服务。

严格对齐 Java 后端 ScheduleService.java、RuntimeMapper.xml 与 SystemAttachmentSchedules.java：
1. 用户级定时计划 CRUD、启停切换、预览/版本确认保存、列表分页与上海时区今日汇总；
2. 纯 Python Cron 表达式解析器（兼容 5 段与 Spring 6 段 Cron 及 IANA 时区）；
3. 手动触发、定时 tick 领取、misfirePolicy（SKIP/COALESCE）与 overlapPolicy（SKIP/QUEUE/maxQueued）；
4. targetType=RUN / HTTP_REQUEST / 内置 HTTP 领取与原子状态推进幂等边界（含 $source=scheduledAt 绑定）；
5. 触发历史查询、本人站内通知查询与启动中断恢复。
"""

from __future__ import annotations

from datetime import datetime, timedelta, timezone
from hashlib import md5
import json
import logging
import re
from typing import Any, Callable
from uuid import UUID, uuid4
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

from jsonschema import Draft202012Validator
from sqlalchemy import text

from repository.bootstrap import lock
from repository.model_resources import directory_row, snapshots
from repository.text_chat import TERMINAL as RUN_TERMINAL, instant
from service.agent_runtime import ExecutionScope, freeze_execution_scope
from service.directory_management import audit
from service.local_session import SessionError
from service.model_resources import require

LOG = logging.getLogger(__name__)

# 内置系统附件同步计划（对齐 SystemAttachmentSchedules.java）
SYSTEM_ATTACHMENT_SCHEDULES: dict[str, str] = {
    "system-investment-attachments": "投资项目及全局附件同步",
    "system-metal-attachments": "金属监督附件同步",
}
INVESTMENT_SCHEDULE_ID = "system-investment-attachments"

VALID_KINDS = frozenset({"ONCE", "INTERVAL", "CRON"})
VALID_MISFIRE = frozenset({"SKIP", "COALESCE"})
VALID_OVERLAP = frozenset({"SKIP", "QUEUE"})
USER_TARGET_TYPES = frozenset({"RUN", "HTTP_REQUEST"})
FORBIDDEN_OWNER_FIELDS = ("ownerId", "ownerPrincipalId", "userId")
TIMING_FIELDS = ("kind", "at", "intervalSeconds", "cron", "timeZone")
ERROR_CODE_PATTERN = re.compile(r"^[A-Z][A-Z0-9_]{0,79}$")

MONTH_ALIASES = {
    "JAN": 1, "FEB": 2, "MAR": 3, "APR": 4, "MAY": 5, "JUN": 6,
    "JUL": 7, "AUG": 8, "SEP": 9, "OCT": 10, "NOV": 11, "DEC": 12,
}
DOW_ALIASES = {
    "SUN": 0, "MON": 1, "TUE": 2, "WED": 3, "THU": 4, "FRI": 5, "SAT": 6,
}


def _invalid(message: str) -> None:
    raise SessionError(400, "VALIDATION_FAILED", message)


def _utc_now() -> datetime:
    return datetime.now(timezone.utc)


def _utc_iso(value: datetime | str | None) -> str:
    if value is None:
        return ""
    if isinstance(value, str):
        parsed = _parse_iso(value)
        if parsed is None:
            return value
        value = parsed
    if value.tzinfo is None:
        value = value.replace(tzinfo=timezone.utc)
    return instant(value.astimezone(timezone.utc))


def _parse_iso(raw: str | None) -> datetime | None:
    if not raw or not isinstance(raw, str) or not raw.strip():
        return None
    text_val = raw.strip()
    if text_val.endswith("Z"):
        text_val = text_val[:-1] + "+00:00"
    return datetime.fromisoformat(text_val)


def _parse_at(at_raw: Any, zone_name: str) -> datetime:
    if not isinstance(at_raw, str) or not at_raw.strip():
        _invalid("at必须为ISO8601时间")
    text_val = at_raw.strip()
    try:
        parsed = _parse_iso(text_val)
        if parsed is None:
            _invalid("at必须为ISO8601时间")
        if parsed.tzinfo is None:
            parsed = parsed.replace(tzinfo=ZoneInfo(zone_name))
        return parsed.astimezone(timezone.utc)
    except (ValueError, ZoneInfoNotFoundError):
        _invalid("at必须为ISO8601时间")
        raise AssertionError("unreachable")


def _as_int(value: Any, fallback: int) -> int:
    if isinstance(value, bool) or value is None:
        return fallback
    if isinstance(value, (int, float)):
        return int(value)
    try:
        return int(str(value).strip())
    except ValueError:
        return fallback


def trigger_key(*parts: str) -> str:
    """生成确定性触发主键（对齐 PgAgentStateStore.key），保证重复提交/轮询幂等。"""
    raw = json.dumps(list(parts), ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    return str(UUID(bytes=md5(raw).digest(), version=3))


def _parse_cron_field(
    expr: str,
    low: int,
    high: int,
    *,
    aliases: dict[str, int] | None = None,
    is_dow: bool = False,
) -> set[int]:
    token = expr.strip().upper()
    if not token:
        _invalid("cron表达式无效")
    if token in ("*", "?"):
        return set(range(low, high + 1))

    result: set[int] = set()
    for part in token.split(","):
        part = part.strip()
        if not part:
            _invalid("cron表达式无效")
        step = 1
        if "/" in part:
            base, step_str = part.split("/", 1)
            if not step_str.isdigit() or int(step_str) < 1:
                _invalid("cron表达式无效")
            step = int(step_str)
        else:
            base = part

        if base in ("*", "?"):
            start, end = low, high
        elif "-" in base:
            left, right = base.split("-", 1)
            start = _parse_cron_atom(left, low, high, aliases=aliases, is_dow=is_dow)
            end = _parse_cron_atom(right, low, high, aliases=aliases, is_dow=is_dow)
            if start > end:
                _invalid("cron表达式无效")
        else:
            val = _parse_cron_atom(base, low, high, aliases=aliases, is_dow=is_dow)
            if "/" in part:
                start, end = val, high
            else:
                result.add(val)
                continue

        for val in range(start, end + 1, step):
            result.add(0 if is_dow and val == 7 else val)

    if not result:
        _invalid("cron表达式无效")
    return result


def _parse_cron_atom(
    atom: str,
    low: int,
    high: int,
    *,
    aliases: dict[str, int] | None = None,
    is_dow: bool = False,
) -> int:
    if aliases and atom in aliases:
        return aliases[atom]
    if not atom.isdigit():
        _invalid("cron表达式无效")
    val = int(atom)
    if is_dow and val == 7:
        return 0
    if not low <= val <= high:
        _invalid("cron表达式无效")
    return val


def parse_cron(expression: str) -> tuple[list[int], list[int], list[int], set[int], list[int], set[int], bool, bool]:
    """解析 5 段或 Spring 6 段 Cron 表达式。"""
    if not isinstance(expression, str) or not expression.strip():
        _invalid("cron表达式无效")
    parts = expression.strip().split()
    if len(parts) == 5:
        parts = ["0", *parts]
    if len(parts) != 6:
        _invalid("cron表达式无效")
    sec_s, min_s, hour_s, dom_s, mon_s, dow_s = parts
    seconds = sorted(_parse_cron_field(sec_s, 0, 59))
    minutes = sorted(_parse_cron_field(min_s, 0, 59))
    hours = sorted(_parse_cron_field(hour_s, 0, 23))
    days = _parse_cron_field(dom_s, 1, 31)
    months = sorted(_parse_cron_field(mon_s, 1, 12, aliases=MONTH_ALIASES))
    dows = _parse_cron_field(dow_s, 0, 6, aliases=DOW_ALIASES, is_dow=True)
    dom_any = dom_s.strip() in ("*", "?")
    dow_any = dow_s.strip() in ("*", "?")
    return seconds, minutes, hours, days, months, dows, dom_any, dow_any


def next_cron_time(expression: str, zone_name: str, after: datetime) -> datetime:
    """在指定时区计算严格晚于 after 的下一次 Cron 触发时间（返回 UTC）。"""
    seconds, minutes, hours, days, months, dows, dom_any, dow_any = parse_cron(expression)
    try:
        tz = ZoneInfo(zone_name)
    except ZoneInfoNotFoundError:
        _invalid("无效时区")
        raise AssertionError("unreachable")

    # 严格晚于 after 的下一整秒
    base = after.astimezone(tz).replace(microsecond=0) + timedelta(seconds=1)
    max_year = base.year + 5
    year = base.year

    while year <= max_year:
        for month in months:
            if year == base.year and month < base.month:
                continue
            start_day = base.day if (year == base.year and month == base.month) else 1
            # 确定该月最大天数
            if month == 12:
                next_month_first = datetime(year + 1, 1, 1)
            else:
                next_month_first = datetime(year, month + 1, 1)
            last_day = (next_month_first - timedelta(days=1)).day

            for day in range(start_day, last_day + 1):
                candidate_date = datetime(year, month, day)
                # Python weekday(): Monday=0..Sunday=6 -> Cron: Sunday=0, Monday=1..Saturday=6
                cron_dow = (candidate_date.weekday() + 1) % 7
                dom_match = day in days
                dow_match = cron_dow in dows
                if not dom_any and not dow_any:
                    day_ok = dom_match and dow_match
                elif not dom_any:
                    day_ok = dom_match
                elif not dow_any:
                    day_ok = dow_match
                else:
                    day_ok = True
                if not day_ok:
                    continue

                is_same_day = year == base.year and month == base.month and day == base.day
                for hour in hours:
                    if is_same_day and hour < base.hour:
                        continue
                    is_same_hour = is_same_day and hour == base.hour
                    for minute in minutes:
                        if is_same_hour and minute < base.minute:
                            continue
                        is_same_min = is_same_hour and minute == base.minute
                        for second in seconds:
                            if is_same_min and second < base.second:
                                continue
                            candidate = datetime(year, month, day, hour, minute, second, tzinfo=tz)
                            return candidate.astimezone(timezone.utc)
        year += 1

    _invalid("cron不存在下次触发时间")
    raise AssertionError("unreachable")


def resolve_scheduled_parameters(
    parameters: dict[str, Any] | None,
    scheduled_at_iso: str,
    http_config: dict[str, Any] | None,
) -> dict[str, Any]:
    """对齐 ScheduleService.scheduledParameters：解析 $source=scheduledAt 绑定并校验 inputSchema。"""
    params = dict(parameters or {})
    config = dict(http_config or {})
    input_schema = config.get("inputSchema") if isinstance(config.get("inputSchema"), dict) else {}
    properties = input_schema.get("properties") if isinstance(input_schema.get("properties"), dict) else {}

    resolved: dict[str, Any] = dict(params)
    for name, value in params.items():
        if isinstance(value, dict) and "$source" in value:
            if len(value) != 1 or value.get("$source") != "scheduledAt":
                _invalid("计划参数仅支持$source=scheduledAt绑定")
            prop = properties.get(name) if isinstance(properties.get(name), dict) else {}
            if prop.get("type") != "string":
                _invalid("计划时间只能绑定到显式声明为string的参数")
            resolved[name] = scheduled_at_iso

    if input_schema:
        # 填充 schema 中声明的默认值
        for prop_name, prop_schema in properties.items():
            if prop_name not in resolved and isinstance(prop_schema, dict) and "default" in prop_schema:
                resolved[prop_name] = prop_schema["default"]
        if not Draft202012Validator(input_schema).is_valid(resolved):
            raise SessionError(422, "VALIDATION_FAILED", "计划参数不符合HTTP请求能力inputSchema")
    return resolved


def _validate_page(page: int | None, page_size: int | None) -> tuple[bool, int, int]:
    paged = page is not None or page_size is not None
    p = 1 if page is None else page
    s = 20 if page_size is None else page_size
    if paged and (p < 1 or not 1 <= s <= 100 or (p - 1) * s > 2147483647):
        _invalid("页码须大于0，每页条数须在1到100之间")
    return paged, p, s


class ScheduleService:
    """用户级定时计划 CRUD、启停、手动触发、定时领取与幂等执行服务。"""

    def __init__(
        self,
        engine,
        *,
        run_starter: Callable[[dict[str, Any], str, str, dict[str, Any], str, dict[str, Any]], dict[str, Any]] | None = None,
        http_request_invoker: Callable[[ExecutionScope, str, dict[str, Any], str], dict[str, Any]] | None = None,
        internal_http_executor: Callable[[str, str], str] | None = None,
        actor_resolver: Callable[[str], dict[str, Any]] | None = None,
        scope_freezer: Callable[[dict[str, Any], str, str], ExecutionScope] | None = None,
        version_loader: Callable[[str, int], dict[str, Any]] | None = None,
        access_checker: Callable[[dict[str, Any], str], None] | None = None,
    ) -> None:
        self.engine = engine
        self.run_starter = run_starter
        self.http_request_invoker = http_request_invoker
        self.internal_http_executor = internal_http_executor
        self.actor_resolver = actor_resolver
        self.scope_freezer = scope_freezer
        self.version_loader = version_loader
        self.access_checker = access_checker

    def _reject_api_key(self, actor: dict[str, Any]) -> None:
        if str(actor.get("userId") or "").startswith("api-key:"):
            raise SessionError(403, "PERMISSION_DENIED", "当前接口不接受 API Key")

    def _freeze_scope(self, actor: dict[str, Any], run_id: str, resource_id: str) -> ExecutionScope:
        if self.scope_freezer is not None:
            return self.scope_freezer(actor, run_id, resource_id)
        return freeze_execution_scope(self.engine, actor, run_id, resource_id)

    def _load_resource_version(self, resource_id: str, version: int) -> dict[str, Any]:
        if self.version_loader is not None:
            return self.version_loader(resource_id, version)
        with self.engine.connect() as db:
            rev_id = db.execute(
                text(
                    """
                    SELECT id FROM newplatform.asset_revision
                    WHERE resource_id = :res AND published_version = :ver
                      AND revision_kind = 'PUBLISHED' AND status_cd = 'VALID'
                    LIMIT 1
                    """
                ),
                {"res": resource_id, "ver": version},
            ).scalar()
            if not rev_id:
                raise SessionError(404, "NOT_FOUND", f"指定的资源发布版本不存在：{resource_id}:{version}")
            snap = snapshots(db, [rev_id]).get(rev_id)
            if not snap:
                raise SessionError(404, "NOT_FOUND", f"指定的资源发布版本不存在：{resource_id}:{version}")
            return {**snap, "revisionId": rev_id}

    def _resolve_actor(self, user_id: str) -> dict[str, Any]:
        if self.actor_resolver is not None:
            return self.actor_resolver(user_id)
        with self.engine.connect() as db:
            user = db.execute(
                text("SELECT id, display_name, enabled FROM newplatform.iam_user WHERE id = :id AND status_cd = 'VALID'"),
                {"id": user_id},
            ).mappings().first()
            if user is None or not user["enabled"]:
                raise SessionError(403, "USER_DISABLED", "计划所属用户不可用")
            orgs = db.execute(
                text("SELECT org_id FROM newplatform.iam_user_org WHERE user_id = :id AND status_cd = 'VALID'"),
                {"id": user_id},
            ).scalars().all()
            is_admin = bool(
                db.execute(
                    text(
                        """
                        SELECT EXISTS(
                          SELECT 1 FROM newplatform.auth_role_assignment a
                          JOIN newplatform.auth_role r ON r.id = a.role_id AND r.enabled AND r.status_cd = 'VALID'
                          WHERE a.status_cd = 'VALID' AND a.subject_type = 'USER'
                            AND a.subject_user_id = :id AND r.code = 'PLATFORM_ADMIN'
                        )
                        """
                    ),
                    {"id": user_id},
                ).scalar()
            )
        return {
            "userId": user["id"],
            "displayName": user["display_name"] or user["id"],
            "orgIds": list(orgs),
            "platformAdmin": is_admin,
            "apiKeyId": "",
            "requestId": str(uuid4()),
        }

    def _load_schedule_row(self, db, schedule_id: str) -> dict[str, Any]:
        row = db.execute(
            text("SELECT * FROM newplatform.auto_schedule WHERE id = :id AND status_cd = 'VALID'"),
            {"id": schedule_id},
        ).mappings().first()
        if row is None:
            raise SessionError(404, "NOT_FOUND", "记录不存在或已删除")
        return dict(row)

    def _load_schedule_resources(self, db, schedule_id: str) -> dict[str, dict[str, Any]]:
        rows = db.execute(
            text(
                """
                SELECT resource_id, revision_id FROM newplatform.auto_schedule_resource
                WHERE schedule_id = :id AND status_cd = 'VALID' ORDER BY resource_id
                """
            ),
            {"id": schedule_id},
        ).all()
        if not rows:
            return {}
        revs = [r.revision_id for r in rows if r.revision_id]
        loaded = snapshots(db, revs) if revs else {}
        return {
            r.resource_id: {**loaded[r.revision_id], "revisionId": r.revision_id}
            for r in rows
            if r.revision_id in loaded
        }

    def _load_trigger_resources(self, db, trigger_id: str) -> dict[str, dict[str, Any]]:
        rows = db.execute(
            text(
                """
                SELECT resource_id, revision_id FROM newplatform.auto_trigger_resource
                WHERE trigger_id = :id AND status_cd = 'VALID' ORDER BY resource_id
                """
            ),
            {"id": trigger_id},
        ).all()
        if not rows:
            return {}
        revs = [r.revision_id for r in rows if r.revision_id]
        loaded = snapshots(db, revs) if revs else {}
        return {
            r.resource_id: {**loaded[r.revision_id], "revisionId": r.revision_id}
            for r in rows
            if r.revision_id in loaded
        }

    def _schedule_doc(self, row: dict[str, Any], *, include_resources: bool = False, resources: dict | None = None) -> dict[str, Any]:
        raw_params = row.get("parameters")
        params = json.loads(raw_params) if isinstance(raw_params, str) else (raw_params or {})
        doc: dict[str, Any] = {
            "id": row["id"],
            "targetType": row.get("target_type") or "RUN",
            "systemManaged": bool(row.get("system_managed")),
            "kind": row.get("trigger_kind") or "ONCE",
            "timeZone": row.get("time_zone") or "Asia/Shanghai",
            "parameters": params,
            "misfirePolicy": row.get("misfire_policy") or "SKIP",
            "overlapPolicy": row.get("overlap_policy") or "SKIP",
            "enabled": bool(row.get("enabled")),
            "nextAt": _utc_iso(row.get("next_at")),
            "resourceId": row.get("entry_resource_id") or "",
        }
        if row.get("name") is not None:
            doc["name"] = row["name"]
        if row.get("at_input") is not None:
            doc["at"] = row["at_input"]
        if row.get("interval_seconds") is not None:
            doc["intervalSeconds"] = int(row["interval_seconds"])
        if row.get("cron_expression") is not None:
            doc["cron"] = row["cron_expression"]
        if row.get("max_queued") is not None:
            doc["maxQueued"] = int(row["max_queued"])
        if row.get("last_scheduled_at") is not None:
            doc["lastScheduledAt"] = _utc_iso(row["last_scheduled_at"])
        if row.get("published_version") is not None:
            doc["publishedVersion"] = int(row["published_version"])
        if row.get("scheduled_created_at") is not None:
            doc["createdAt"] = _utc_iso(row["scheduled_created_at"])
        if row.get("business_updated_at") is not None:
            doc["updatedAt"] = _utc_iso(row["business_updated_at"])
        if include_resources and resources is not None:
            doc["resources"] = resources
        return doc

    def _trigger_doc(self, row: dict[str, Any]) -> dict[str, Any]:
        raw_params = row.get("parameters")
        params = json.loads(raw_params) if isinstance(raw_params, str) else (raw_params or {})
        doc: dict[str, Any] = {
            "id": row["id"],
            "scheduleId": row["schedule_id"],
            "resourceId": row.get("entry_resource_id") or "",
            "targetType": row.get("target_type") or "RUN",
            "scheduledAt": _utc_iso(row.get("scheduled_at")),
            "manual": bool(row.get("manual")),
            "status": row["trigger_status"],
            "parameters": params,
        }
        if row.get("reason") is not None:
            doc["reason"] = row["reason"]
        if row.get("run_id") is not None:
            doc["runId"] = row["run_id"]
        if row.get("summary") is not None:
            doc["summary"] = row["summary"]
        if row.get("started_at") is not None:
            doc["startedAt"] = _utc_iso(row["started_at"])
        if row.get("finished_at") is not None:
            doc["finishedAt"] = _utc_iso(row["finished_at"])
        if row.get("triggered_created_at") is not None:
            doc["createdAt"] = _utc_iso(row["triggered_created_at"])
        if row.get("business_updated_at") is not None:
            doc["updatedAt"] = _utc_iso(row["business_updated_at"])
        return doc

    def _require_owned_schedule(self, row: dict[str, Any], actor: dict[str, Any]) -> dict[str, Any]:
        if bool(row.get("system_managed")):
            if not actor.get("platformAdmin"):
                raise SessionError(403, "PERMISSION_DENIED", "只有平台管理员可访问内置计划")
        elif row["owner_principal_id"] != actor["userId"]:
            raise SessionError(403, "PERMISSION_DENIED", "无权读取其他用户的个人内容")
        return row

    def _require_editable(self, row: dict[str, Any]) -> None:
        if bool(row.get("system_managed")) or row["id"] in SYSTEM_ATTACHMENT_SCHEDULES:
            raise SessionError(409, "SYSTEM_SCHEDULE_IMMUTABLE", "内置计划不可编辑、启停或删除")

    def _first_time(self, data: dict[str, Any], now: datetime) -> datetime:
        kind = data["kind"]
        if kind == "ONCE":
            return _parse_at(data.get("at"), data["timeZone"])
        if kind == "INTERVAL":
            return now + timedelta(seconds=max(1, _as_int(data.get("intervalSeconds"), 1)))
        return next_cron_time(str(data.get("cron") or ""), data["timeZone"], now)

    def _next_time(self, data: dict[str, Any], due: datetime, now: datetime) -> datetime:
        if data["kind"] == "CRON":
            return next_cron_time(str(data.get("cron") or ""), data["timeZone"], now)
        step = max(1, _as_int(data.get("intervalSeconds"), 1))
        elapsed = int((now - due).total_seconds())
        periods = max(1, elapsed // step + 1)
        return due + timedelta(seconds=step * periods)

    def _prepare_schedule(self, actor: dict[str, Any], schedule_id: str | None, body: dict[str, Any]) -> dict[str, Any]:
        self._reject_api_key(actor)
        if not isinstance(body, dict):
            _invalid("请求字段或格式不合法")

        old: dict[str, Any] = {}
        if schedule_id is not None:
            with self.engine.connect() as db:
                existing = self._require_owned_schedule(self._load_schedule_row(db, schedule_id), actor)
                self._require_editable(existing)
                old = self._schedule_doc(existing)

        if (
            ("targetType" in body and body.get("targetType") not in USER_TARGET_TYPES)
            or ("systemManaged" in body and body.get("systemManaged") is not False)
            or any(field in body for field in FORBIDDEN_OWNER_FIELDS)
            or str(body.get("id") or "") in SYSTEM_ATTACHMENT_SCHEDULES
        ):
            _invalid("不能指定系统计划类型、归属或内置ID")

        final_id = schedule_id or str(uuid4())
        merged = dict(old)
        merged.update(body)
        target_type = str(merged.get("targetType") or "RUN")
        if old and str(old.get("targetType") or "RUN") != target_type:
            _invalid("计划目标类型创建后不可更改")

        resource_id = str(merged.get("resourceId") or "").strip()
        if not resource_id:
            _invalid("resourceId不能为空")

        kind = str(merged.get("kind") or "ONCE")
        if kind not in VALID_KINDS:
            _invalid("无效计划类型")
        zone_name = str(merged.get("timeZone") or "Asia/Shanghai")
        try:
            ZoneInfo(zone_name)
        except ZoneInfoNotFoundError:
            _invalid("无效时区")

        misfire = str(merged.get("misfirePolicy") or "SKIP")
        overlap = str(merged.get("overlapPolicy") or "SKIP")
        if misfire not in VALID_MISFIRE or overlap not in VALID_OVERLAP:
            _invalid("无效错过/重叠策略")

        if kind == "INTERVAL" and _as_int(merged.get("intervalSeconds"), 0) < 1:
            _invalid("intervalSeconds必须大于零")
        if kind == "CRON":
            parse_cron(str(merged.get("cron") or ""))
        if kind == "ONCE":
            _parse_at(merged.get("at"), zone_name)

        max_queued = _as_int(merged.get("maxQueued"), 10)
        if not 1 <= max_queued <= 1000:
            _invalid("maxQueued范围为1至1000")

        if "enabled" in body and not isinstance(body["enabled"], bool):
            _invalid("enabled必须为布尔值")

        merged["id"] = final_id
        merged["resourceId"] = resource_id
        merged["kind"] = kind
        merged["timeZone"] = zone_name
        merged["misfirePolicy"] = misfire
        merged["overlapPolicy"] = overlap
        merged["maxQueued"] = max_queued
        merged["targetType"] = target_type
        merged["systemManaged"] = False
        if "enabled" not in merged:
            merged["enabled"] = target_type != "HTTP_REQUEST"
        if "parameters" not in merged or merged["parameters"] is None:
            merged["parameters"] = {}
        if not isinstance(merged["parameters"], dict):
            _invalid("parameters必须为对象")

        # 冻结目标资源快照并验证目标类型与参数
        scope = self._freeze_scope(actor, str(uuid4()), resource_id)
        frozen_resources = dict(scope.resources)
        entry_res = frozen_resources.get(resource_id) or {}
        current_version = _as_int(entry_res.get("publishedVersion"), 0)
        bound_version = current_version

        now = _utc_now()
        if target_type == "HTTP_REQUEST":
            bound_version = (
                current_version
                if (not old or old.get("resourceId") != resource_id)
                else _as_int(old.get("publishedVersion"), current_version)
            )
            if "publishedVersion" in body:
                bound_version = _as_int(body.get("publishedVersion"), 0)
            if bound_version != current_version:
                frozen_resources[resource_id] = self._load_resource_version(resource_id, bound_version)
            http_res = frozen_resources.get(resource_id)
            if not http_res or http_res.get("type") != "HTTP_REQUEST":
                _invalid("计划目标必须是已发布的HTTP请求能力")
            first_due = self._first_time(merged, now)
            resolve_scheduled_parameters(merged["parameters"], _utc_iso(first_due), http_res.get("config"))
        elif target_type != "RUN":
            _invalid("无效计划目标类型")

        merged["resources"] = frozen_resources
        merged["publishedVersion"] = bound_version
        merged["updatedAt"] = _utc_iso(now)
        merged.setdefault("createdAt", _utc_iso(now))

        timing_changed = schedule_id is None or any(
            k in body and old.get(k) != body.get(k) for k in TIMING_FIELDS
        )
        if timing_changed or not str(merged.get("nextAt") or "").strip():
            merged["nextAt"] = _utc_iso(self._first_time(merged, now))
        return merged

    def _save_prepared(self, owner_id: str, data: dict[str, Any]) -> dict[str, Any]:
        schedule_id = data["id"]
        now = _utc_now()
        at_time = _parse_at(data["at"], data["timeZone"]) if data.get("at") else None
        next_at = _parse_iso(data.get("nextAt"))
        last_scheduled_at = _parse_iso(data.get("lastScheduledAt"))
        created_at = _parse_iso(data.get("createdAt")) or now
        updated_at = _parse_iso(data.get("updatedAt")) or now

        with self.engine.begin() as db:
            lock(db, "runtime:schedule:" + schedule_id)
            existing = db.execute(
                text("SELECT id, row_version FROM newplatform.auto_schedule WHERE id = :id"),
                {"id": schedule_id},
            ).mappings().first()
            params = {
                "id": schedule_id,
                "owner": owner_id,
                "resource": data.get("resourceId") or None,
                "target_type": data.get("targetType", "RUN"),
                "system_managed": bool(data.get("systemManaged", False)),
                "name": data.get("name"),
                "trigger_kind": data["kind"],
                "at_time": at_time,
                "at_input": data.get("at"),
                "interval_seconds": data.get("intervalSeconds"),
                "cron_expression": data.get("cron"),
                "time_zone": data["timeZone"],
                "parameters": json.dumps(data.get("parameters") or {}, ensure_ascii=False),
                "misfire_policy": data["misfirePolicy"],
                "overlap_policy": data["overlapPolicy"],
                "max_queued": data.get("maxQueued"),
                "enabled": bool(data.get("enabled")),
                "next_at": next_at,
                "last_scheduled_at": last_scheduled_at,
                "published_version": data.get("publishedVersion"),
                "scheduled_created_at": created_at,
                "business_updated_at": updated_at,
                "now": now,
            }
            if existing is None:
                db.execute(
                    text(
                        """
                        INSERT INTO newplatform.auto_schedule(
                          id, owner_principal_id, entry_resource_id, target_type, system_managed,
                          name, trigger_kind, at_time, at_input, interval_seconds, cron_expression,
                          time_zone, parameters, misfire_policy, overlap_policy, max_queued, enabled,
                          next_at, last_scheduled_at, published_version, scheduled_created_at,
                          business_updated_at, row_version, status_cd, created_at, updated_at
                        ) VALUES (
                          :id, :owner, :resource, :target_type, :system_managed,
                          :name, :trigger_kind, :at_time, :at_input, :interval_seconds, :cron_expression,
                          :time_zone, :parameters, :misfire_policy, :overlap_policy, :max_queued, :enabled,
                          :next_at, :last_scheduled_at, :published_version, :scheduled_created_at,
                          :business_updated_at, 1, 'VALID', :now, :now
                        )
                        """
                    ),
                    params,
                )
            else:
                db.execute(
                    text(
                        """
                        UPDATE newplatform.auto_schedule
                        SET entry_resource_id = :resource,
                            target_type = :target_type,
                            system_managed = :system_managed,
                            name = :name,
                            trigger_kind = :trigger_kind,
                            at_time = :at_time,
                            at_input = :at_input,
                            interval_seconds = :interval_seconds,
                            cron_expression = :cron_expression,
                            time_zone = :time_zone,
                            parameters = :parameters,
                            misfire_policy = :misfire_policy,
                            overlap_policy = :overlap_policy,
                            max_queued = :max_queued,
                            enabled = :enabled,
                            next_at = :next_at,
                            last_scheduled_at = :last_scheduled_at,
                            published_version = :published_version,
                            business_updated_at = :business_updated_at,
                            row_version = row_version + 1,
                            status_cd = 'VALID',
                            updated_at = :now
                        WHERE id = :id
                        """
                    ),
                    params,
                )

            # 同步冻结的资源版本关系
            frozen = data.get("resources") or {}
            db.execute(
                text(
                    """
                    UPDATE newplatform.auto_schedule_resource
                    SET status_cd = 'DELETED', row_version = row_version + 1, updated_at = :now
                    WHERE schedule_id = :id AND status_cd = 'VALID'
                    """
                ),
                {"id": schedule_id, "now": now},
            )
            for res_id, snap in frozen.items():
                rev_id = snap.get("revisionId")
                if not rev_id:
                    continue
                db.execute(
                    text(
                        """
                        INSERT INTO newplatform.auto_schedule_resource
                          (schedule_id, resource_id, revision_id, row_version, status_cd, created_at, updated_at)
                        VALUES (:schedule_id, :res_id, :rev_id, 1, 'VALID', :now, :now)
                        ON CONFLICT (schedule_id, resource_id) DO UPDATE
                        SET revision_id = excluded.revision_id, status_cd = 'VALID',
                            row_version = auto_schedule_resource.row_version + 1, updated_at = excluded.updated_at
                        """
                    ),
                    {"schedule_id": schedule_id, "res_id": res_id, "rev_id": rev_id, "now": now},
                )
            saved_row = self._load_schedule_row(db, schedule_id)
        return self._schedule_doc(saved_row)

    def get(self, actor: dict[str, Any], schedule_id: str) -> dict[str, Any]:
        """获取单条计划公开信息（剔除内部 resources 快照）。"""
        self._reject_api_key(actor)
        with self.engine.connect() as db:
            row = self._require_owned_schedule(self._load_schedule_row(db, schedule_id), actor)
        return self._schedule_doc(row)

    def save(self, actor: dict[str, Any], schedule_id: str | None, body: dict[str, Any]) -> dict[str, Any]:
        """新建或更新本人计划（含 enabled 启停切换），保存冻结发布版本。"""
        data = self._prepare_schedule(actor, schedule_id, body)
        return self._save_prepared(actor["userId"], data)

    def preview_creation(self, actor: dict[str, Any], body: dict[str, Any]) -> dict[str, Any]:
        """对齐 ScheduleService.previewCreation：校验并返回草稿预览（不含系统生成字段）。"""
        data = self._prepare_schedule(actor, None, body)
        for key in ("resources", "id", "createdAt", "updatedAt", "nextAt"):
            data.pop(key, None)
        return data

    def save_creation(self, actor: dict[str, Any], body: dict[str, Any], expected_version: int) -> dict[str, Any]:
        """对齐 ScheduleService.saveCreation：核验入口发布版本未变后保存。"""
        data = self._prepare_schedule(actor, None, body)
        if _as_int(data.get("publishedVersion"), 0) != int(expected_version):
            raise SessionError(409, "RESOURCE_VERSION_CHANGED", "自动化入口发布版本已变化，请重新预览")
        return self._save_prepared(actor["userId"], data)

    def delete(self, actor: dict[str, Any], schedule_id: str) -> dict[str, Any]:
        """逻辑删除本人计划，不取消已受理的 Run；内置计划不可删除。"""
        self._reject_api_key(actor)
        with self.engine.begin() as db:
            lock(db, "runtime:schedule:" + schedule_id)
            row = self._require_owned_schedule(self._load_schedule_row(db, schedule_id), actor)
            self._require_editable(row)
            db.execute(
                text(
                    """
                    UPDATE newplatform.auto_schedule
                    SET status_cd = 'DELETED', row_version = row_version + 1, updated_at = :now
                    WHERE id = :id AND status_cd = 'VALID'
                    """
                ),
                {"id": schedule_id, "now": _utc_now()},
            )
        return {"id": schedule_id, "deleted": True}

    def list(
        self,
        actor: dict[str, Any],
        page: int | None = None,
        page_size: int | None = None,
        q: str = "",
    ) -> list[dict[str, Any]] | dict[str, Any]:
        """列出本人计划（管理员含内置 HTTP 计划）；显式分页时附带全筛选范围汇总。"""
        self._reject_api_key(actor)
        paged, p, s = _validate_page(page, page_size)
        is_admin = bool(actor.get("platformAdmin"))
        query_text = (q or "").strip()

        system_clause = "OR (system_managed = TRUE AND target_type = 'HTTP')" if is_admin else ""
        q_clause = (
            "AND LOWER(CONCAT_WS(' ', id, name, entry_resource_id, trigger_kind, target_type)) LIKE :pattern"
            if query_text
            else ""
        )
        where_sql = f"""
            WHERE status_cd = 'VALID'
              AND ((system_managed = FALSE AND owner_principal_id = :owner) {system_clause})
              {q_clause}
        """
        params: dict[str, Any] = {
            "owner": actor["userId"],
            "pattern": f"%{query_text.lower()}%",
            "limit": s,
            "offset": (p - 1) * s,
        }
        window_sql = "LIMIT :limit OFFSET :offset" if paged else ""

        with self.engine.connect() as db:
            rows = db.execute(
                text(f"SELECT * FROM newplatform.auto_schedule {where_sql} ORDER BY created_at, id {window_sql}"),
                params,
            ).mappings().all()
            items = [self._schedule_doc(dict(r)) for r in rows]
            if not paged:
                return items

            shanghai = ZoneInfo("Asia/Shanghai")
            today_start = datetime.now(shanghai).replace(hour=0, minute=0, second=0, microsecond=0)
            today_end = today_start + timedelta(days=1)
            summary_row = db.execute(
                text(
                    f"""
                    WITH matched AS (SELECT id, enabled FROM newplatform.auto_schedule {where_sql}),
                    today_triggers AS (
                      SELECT t.trigger_status
                      FROM newplatform.auto_trigger t
                      JOIN matched m ON m.id = t.schedule_id
                      WHERE t.status_cd = 'VALID' AND t.created_at >= :t_from AND t.created_at < :t_to
                    )
                    SELECT
                      (SELECT COUNT(*) FROM matched) AS total,
                      (SELECT COUNT(*) FROM matched WHERE enabled) AS enabled,
                      (SELECT COUNT(*) FROM matched WHERE NOT enabled) AS disabled,
                      (SELECT COUNT(*) FROM today_triggers) AS today_total,
                      (SELECT COUNT(*) FROM today_triggers WHERE trigger_status IN ('COMPLETED', 'SUCCEEDED')) AS today_succeeded,
                      (SELECT COUNT(*) FROM today_triggers WHERE trigger_status IN ('FAILED', 'CANCELLED', 'INTERRUPTED')) AS today_failed
                    """
                ),
                {**params, "t_from": today_start.astimezone(timezone.utc), "t_to": today_end.astimezone(timezone.utc)},
            ).mappings().one()

        total = int(summary_row["total"])
        return {
            "items": items,
            "total": total,
            "page": p,
            "pageSize": s,
            "totalPages": (total + s - 1) // s if total > 0 else 0,
            "summary": {
                "total": total,
                "enabled": int(summary_row["enabled"]),
                "disabled": int(summary_row["disabled"]),
                "todayTotal": int(summary_row["today_total"]),
                "todaySucceeded": int(summary_row["today_succeeded"]),
                "todayFailed": int(summary_row["today_failed"]),
            },
        }

    def list_triggers(
        self,
        actor: dict[str, Any],
        schedule_id: str,
        page: int | None = None,
        page_size: int | None = None,
        q: str = "",
    ) -> list[dict[str, Any]] | dict[str, Any]:
        """校验计划归属后读取触发历史（不参与领取流程）。"""
        self._reject_api_key(actor)
        paged, p, s = _validate_page(page, page_size)
        query_text = (q or "").strip()
        q_clause = (
            "AND LOWER(CONCAT_WS(' ', id, run_id, entry_resource_id, trigger_status, reason, summary)) LIKE :pattern"
            if query_text
            else ""
        )
        where_sql = f"WHERE status_cd = 'VALID' AND schedule_id = :schedule_id {q_clause}"
        params: dict[str, Any] = {
            "schedule_id": schedule_id,
            "pattern": f"%{query_text.lower()}%",
            "limit": s,
            "offset": (p - 1) * s,
        }
        window_sql = "LIMIT :limit OFFSET :offset" if paged else ""

        with self.engine.connect() as db:
            self._require_owned_schedule(self._load_schedule_row(db, schedule_id), actor)
            rows = db.execute(
                text(f"SELECT * FROM newplatform.auto_trigger {where_sql} ORDER BY created_at DESC, id DESC {window_sql}"),
                params,
            ).mappings().all()
            items = [self._trigger_doc(dict(r)) for r in rows]
            if not paged:
                return items
            total = int(db.execute(text(f"SELECT COUNT(*) FROM newplatform.auto_trigger {where_sql}"), params).scalar_one())
        return {
            "items": items,
            "total": total,
            "page": p,
            "pageSize": s,
            "totalPages": (total + s - 1) // s if total > 0 else 0,
        }

    def list_notifications(
        self,
        actor: dict[str, Any],
        page: int | None = None,
        page_size: int | None = None,
        q: str = "",
    ) -> list[dict[str, Any]] | dict[str, Any]:
        """读取当前认证用户的站内通知列表。"""
        self._reject_api_key(actor)
        paged, p, s = _validate_page(page, page_size)
        query_text = (q or "").strip()
        q_clause = (
            "AND LOWER(CONCAT_WS(' ', id, title, content, run_id, execution_ref)) LIKE :pattern"
            if query_text
            else ""
        )
        where_sql = f"WHERE status_cd = 'VALID' AND recipient_principal_id = :owner {q_clause}"
        params: dict[str, Any] = {
            "owner": actor["userId"],
            "pattern": f"%{query_text.lower()}%",
            "limit": s,
            "offset": (p - 1) * s,
        }
        window_sql = "LIMIT :limit OFFSET :offset" if paged else ""

        with self.engine.connect() as db:
            rows = db.execute(
                text(f"SELECT * FROM newplatform.user_notification {where_sql} ORDER BY created_at DESC, id DESC {window_sql}"),
                params,
            ).mappings().all()
            items = [
                {
                    "id": r["id"],
                    "title": r["title"],
                    "content": r["content"],
                    "read": bool(r["is_read"]),
                    "runId": r["run_id"] or r["execution_ref"] or "",
                    **({"quotaId": r["quota_id"]} if r.get("quota_id") else {}),
                    **({"period": r["period_key"]} if r.get("period_key") else {}),
                    **({"createdAt": _utc_iso(r["notified_at"])} if r.get("notified_at") else {}),
                }
                for r in rows
            ]
            if not paged:
                return items
            total = int(db.execute(text(f"SELECT COUNT(*) FROM newplatform.user_notification {where_sql}"), params).scalar_one())
        return {
            "items": items,
            "total": total,
            "page": p,
            "pageSize": s,
            "totalPages": (total + s - 1) // s if total > 0 else 0,
        }

    def _is_busy(self, db, schedule_id: str) -> bool:
        rows = db.execute(
            text(
                """
                SELECT trigger_status, target_type, run_id
                FROM newplatform.auto_trigger
                WHERE schedule_id = :id AND status_cd = 'VALID' AND trigger_status IN ('CLAIMED', 'RUNNING')
                """
            ),
            {"id": schedule_id},
        ).mappings().all()
        for item in rows:
            if item["trigger_status"] == "CLAIMED":
                return True
            if item["target_type"] in ("HTTP", "HTTP_REQUEST"):
                return True
            run_id = item.get("run_id")
            if not run_id:
                return True
            run_status = db.execute(
                text("SELECT run_status FROM newplatform.runtime_run WHERE id = :run AND status_cd = 'VALID'"),
                {"run": run_id},
            ).scalar()
            if run_status is None or run_status not in RUN_TERMINAL:
                return True
        return False

    def _claim_in_tx(
        self,
        db,
        schedule_row: dict[str, Any],
        trig_id: str,
        due: datetime,
        manual: bool,
        owner_id: str,
        now: datetime,
    ) -> dict[str, Any]:
        misfire = schedule_row.get("misfire_policy") or "SKIP"
        overlap = schedule_row.get("overlap_policy") or "SKIP"
        max_queued = _as_int(schedule_row.get("max_queued"), 10)
        status, reason = "CLAIMED", ""

        if not manual and (now - due).total_seconds() > 5 and misfire == "SKIP":
            status = "SKIPPED_MISFIRE"
            reason = "错过执行时间，按SKIP策略跳过"
        elif self._is_busy(db, schedule_row["id"]):
            if overlap == "QUEUE":
                queued_count = int(
                    db.execute(
                        text(
                            """
                            SELECT COUNT(*) FROM newplatform.auto_trigger
                            WHERE schedule_id = :id AND status_cd = 'VALID' AND trigger_status = 'QUEUED'
                            """
                        ),
                        {"id": schedule_row["id"]},
                    ).scalar_one()
                )
                status = "QUEUED" if queued_count < max_queued else "SKIPPED_QUEUE_FULL"
                reason = "前一个运行仍执行或等待输入"
            else:
                status = "SKIPPED_OVERLAP"
                reason = "前一个运行仍执行或等待输入"

        db.execute(
            text(
                """
                INSERT INTO newplatform.auto_trigger(
                  id, owner_principal_id, schedule_id, entry_resource_id, target_type,
                  scheduled_at, manual, trigger_status, reason, parameters,
                  triggered_created_at, business_updated_at, row_version, status_cd, created_at, updated_at
                ) VALUES (
                  :id, :owner, :schedule_id, :resource_id, :target_type,
                  :scheduled_at, :manual, :status, :reason, :parameters,
                  :now, :now, 1, 'VALID', :now, :now
                )
                """
            ),
            {
                "id": trig_id,
                "owner": owner_id,
                "schedule_id": schedule_row["id"],
                "resource_id": schedule_row.get("entry_resource_id"),
                "target_type": schedule_row.get("target_type") or "RUN",
                "scheduled_at": due,
                "manual": manual,
                "status": status,
                "reason": reason,
                "parameters": schedule_row.get("parameters") or "{}",
                "now": now,
            },
        )
        # 复制计划冻结的资源快照到触发快照表
        db.execute(
            text(
                """
                INSERT INTO newplatform.auto_trigger_resource
                  (trigger_id, resource_id, revision_id, row_version, status_cd, created_at, updated_at)
                SELECT :trig_id, resource_id, revision_id, 1, 'VALID', :now, :now
                FROM newplatform.auto_schedule_resource
                WHERE schedule_id = :schedule_id AND status_cd = 'VALID'
                """
            ),
            {"trig_id": trig_id, "schedule_id": schedule_row["id"], "now": now},
        )
        created = db.execute(
            text("SELECT * FROM newplatform.auto_trigger WHERE id = :id"),
            {"id": trig_id},
        ).mappings().one()
        return dict(created)

    def trigger(
        self,
        actor: dict[str, Any],
        schedule_id: str,
        client_request_id: str | None = None,
        *,
        dispatch: bool = True,
    ) -> dict[str, Any]:
        """人工手动触发计划；同一幂等键重复提交返回同一触发记录且不重复执行。"""
        self._reject_api_key(actor)
        req_id = client_request_id.strip() if isinstance(client_request_id, str) and client_request_id.strip() else str(uuid4())
        is_investment = schedule_id == INVESTMENT_SCHEDULE_ID

        created_new = False
        with self.engine.begin() as db:
            schedule = self._require_owned_schedule(self._load_schedule_row(db, schedule_id), actor)
            owner_id = actor["userId"] if is_investment else schedule["owner_principal_id"]
            trig_id = (
                trigger_key(schedule_id, "manual", owner_id, req_id)
                if is_investment
                else trigger_key(schedule_id, "manual", req_id)
            )
            lock(db, "runtime:schedule:" + schedule_id)
            existing = db.execute(
                text("SELECT * FROM newplatform.auto_trigger WHERE id = :id AND status_cd = 'VALID'"),
                {"id": trig_id},
            ).mappings().first()
            if existing is not None:
                result = self._trigger_doc(dict(existing))
            else:
                fresh = self._load_schedule_row(db, schedule_id)
                now = _utc_now()
                row = self._claim_in_tx(db, fresh, trig_id, now, True, owner_id, now)
                result = self._trigger_doc(row)
                created_new = True

        if created_new:
            status = result["status"]
            action = "SCHEDULE_TRIGGER_ACCEPTED" if status in ("CLAIMED", "QUEUED") else f"SCHEDULE_TRIGGER_{status}"
            audit(self.engine, actor, action, ("SCHEDULE_TRIGGER", result["id"], None), None)
        if result["status"] == "CLAIMED" and dispatch:
            return self.dispatch_trigger(result["id"]) or result
        return result

    def dispatch_trigger(self, trigger_id: str) -> dict[str, Any] | None:
        """原子推进 CLAIMED -> RUNNING 并在事务外执行 targetType 对应副作用。"""
        now = _utc_now()
        with self.engine.begin() as db:
            lock(db, "runtime:trigger:" + trigger_id)
            current = db.execute(
                text("SELECT * FROM newplatform.auto_trigger WHERE id = :id AND status_cd = 'VALID'"),
                {"id": trigger_id},
            ).mappings().first()
            if current is None or current["trigger_status"] != "CLAIMED":
                return None
            db.execute(
                text(
                    """
                    UPDATE newplatform.auto_trigger
                    SET trigger_status = 'RUNNING', started_at = :now, business_updated_at = :now,
                        row_version = row_version + 1, updated_at = :now
                    WHERE id = :id
                    """
                ),
                {"id": trigger_id, "now": now},
            )
            trigger_row = dict(current)
            trigger_row["trigger_status"] = "RUNNING"
            trigger_row["started_at"] = now
            frozen_resources = self._load_trigger_resources(db, trigger_id)

        target_type = trigger_row.get("target_type") or "RUN"
        raw_params = trigger_row.get("parameters")
        params = json.loads(raw_params) if isinstance(raw_params, str) else (raw_params or {})

        try:
            if target_type == "HTTP":
                schedule_id = trigger_row["schedule_id"]
                if schedule_id not in SYSTEM_ATTACHMENT_SCHEDULES:
                    _invalid("未登记的内部HTTP计划")
                if self.internal_http_executor is None:
                    raise SessionError(503, "INTERNAL_HTTP_UNAVAILABLE", "内部HTTP计划执行器未配置")
                summary = str(self.internal_http_executor(schedule_id, trigger_id))
                return self._finish_trigger(trigger_id, "SUCCEEDED", reason=None, summary=summary)

            if target_type == "HTTP_REQUEST":
                actor = self._resolve_actor(trigger_row["owner_principal_id"])
                resource_id = trigger_row.get("entry_resource_id") or ""
                if self.http_request_invoker is None:
                    raise SessionError(503, "HTTP_REQUEST_UNAVAILABLE", "HTTP请求能力执行器未配置")
                scope = ExecutionScope(actor=actor, run_id=trigger_id, entry_resource_id=resource_id, resources=frozen_resources)
                res_cfg = (frozen_resources.get(resource_id) or {}).get("config") or {}
                arguments = resolve_scheduled_parameters(params, _utc_iso(trigger_row.get("scheduled_at")), res_cfg)
                outcome = self.http_request_invoker(scope, resource_id, arguments, "schedule") or {}
                summary = f"HTTP {outcome.get('statusCode', '')} {outcome.get('method', '')} {outcome.get('elapsedMs', 0)}ms".strip()
                return self._finish_trigger(trigger_id, "SUCCEEDED", reason=None, summary=summary)

            # 默认 targetType == 'RUN'
            actor = self._resolve_actor(trigger_row["owner_principal_id"])
            resource_id = trigger_row.get("entry_resource_id") or ""
            if self.access_checker is not None:
                self.access_checker(actor, resource_id)
            else:
                with self.engine.connect() as db:
                    row = directory_row(db, resource_id)
                    require(db, row, actor, resource_id, "USE")
            if self.run_starter is None:
                raise SessionError(503, "RUN_STARTER_UNAVAILABLE", "计划 Run 启动器未配置")
            run = self.run_starter(actor, trigger_row["schedule_id"], resource_id, params, trigger_id, frozen_resources)
            run_id = str((run or {}).get("id") or "")
            return self._update_trigger(trigger_id, "RUNNING", run_id=run_id, reason=None)
        except Exception as exc:
            code = exc.code if isinstance(exc, SessionError) else "SCHEDULE_TRIGGER_FAILED"
            if target_type == "HTTP":
                summary = exc.message if isinstance(exc, SessionError) else "内部HTTP执行失败，请检查服务诊断"
                return self._finish_trigger(trigger_id, "FAILED", reason=code, summary=summary)
            if target_type == "HTTP_REQUEST":
                return self._finish_trigger(trigger_id, "FAILED", reason=code, summary="HTTP请求能力执行失败")
            updated = self._update_trigger(trigger_id, "FAILED", run_id=None, reason=code)
            self._write_notification(trigger_row["owner_principal_id"], "", "计划触发失败", code)
            return updated

    def reconcile(self) -> int:
        """同步正在运行的 RUN 触发终态，防止已完成 Run 继续占住并发槽。"""
        reconciled = 0
        with self.engine.connect() as db:
            rows = db.execute(
                text(
                    """
                    SELECT t.id, t.run_id, r.run_status, r.error_code
                    FROM newplatform.auto_trigger t
                    JOIN newplatform.runtime_run r ON r.id = t.run_id AND r.status_cd = 'VALID'
                    WHERE t.status_cd = 'VALID' AND t.trigger_status = 'RUNNING'
                      AND t.target_type = 'RUN' AND t.run_id IS NOT NULL
                    """
                )
            ).mappings().all()
        for row in rows:
            if row["run_status"] in RUN_TERMINAL:
                self._update_trigger(row["id"], row["run_status"], run_id=row["run_id"], reason=row["error_code"] or "")
                reconciled += 1
        return reconciled

    def tick(self, now: datetime | None = None, *, dispatch: bool = True) -> list[str]:
        """单轮定时扫描：先对账，再领取到期计划与队列任务并在事务外分派。"""
        self.reconcile()
        current_time = (now or _utc_now()).astimezone(timezone.utc)
        dispatched_ids: list[str] = []

        with self.engine.connect() as db:
            candidates = db.execute(
                text(
                    """
                    SELECT id, owner_principal_id, target_type
                    FROM newplatform.auto_schedule
                    WHERE status_cd = 'VALID' AND (
                      (enabled = TRUE AND next_at <= :now)
                      OR EXISTS(
                        SELECT 1 FROM newplatform.auto_trigger t
                        WHERE t.schedule_id = auto_schedule.id AND t.status_cd = 'VALID' AND t.trigger_status = 'QUEUED'
                      )
                    )
                    ORDER BY next_at, id
                    """
                ),
                {"now": current_time},
            ).mappings().all()

        for cand in candidates:
            sched_id = cand["id"]
            try:
                claims: list[str] = []
                skipped: list[tuple[str, str]] = []
                with self.engine.begin() as db:
                    lock(db, "runtime:schedule:" + sched_id)
                    sched = self._load_schedule_row(db, sched_id)
                    busy = self._is_busy(db, sched_id)
                    if not busy:
                        queued = db.execute(
                            text(
                                """
                                SELECT id FROM newplatform.auto_trigger
                                WHERE schedule_id = :id AND status_cd = 'VALID' AND trigger_status = 'QUEUED'
                                ORDER BY created_at, id LIMIT 1
                                """
                            ),
                            {"id": sched_id},
                        ).scalar()
                        if queued:
                            db.execute(
                                text(
                                    """
                                    UPDATE newplatform.auto_trigger
                                    SET trigger_status = 'CLAIMED', business_updated_at = :now,
                                        row_version = row_version + 1, updated_at = :now
                                    WHERE id = :tid
                                    """
                                ),
                                {"tid": queued, "now": current_time},
                            )
                            claims.append(queued)
                            busy = True

                    next_at = sched.get("next_at")
                    if isinstance(next_at, str):
                        next_at = _parse_iso(next_at)
                    if isinstance(next_at, datetime) and next_at.tzinfo is None:
                        next_at = next_at.replace(tzinfo=timezone.utc)
                    if bool(sched.get("enabled")) and next_at is not None and next_at <= current_time:
                        due = next_at.astimezone(timezone.utc)
                        trig_id = trigger_key(sched_id, _utc_iso(due))
                        exists = db.execute(
                            text("SELECT 1 FROM newplatform.auto_trigger WHERE id = :id AND status_cd = 'VALID'"),
                            {"id": trig_id},
                        ).scalar()
                        if not exists:
                            row = self._claim_in_tx(
                                db, sched, trig_id, due, False, sched["owner_principal_id"], current_time
                            )
                            if row["trigger_status"] == "CLAIMED":
                                claims.append(trig_id)
                            elif str(row["trigger_status"]).startswith("SKIPPED_"):
                                skipped.append((trig_id, row["trigger_status"]))

                        doc = self._schedule_doc(sched)
                        if doc["kind"] == "ONCE":
                            new_enabled, new_next = False, None
                        else:
                            new_enabled, new_next = True, self._next_time(doc, due, current_time)
                        db.execute(
                            text(
                                """
                                UPDATE newplatform.auto_schedule
                                SET enabled = :enabled, next_at = :next_at, last_scheduled_at = :due,
                                    business_updated_at = :now, row_version = row_version + 1, updated_at = :now
                                WHERE id = :id
                                """
                            ),
                            {"id": sched_id, "enabled": new_enabled, "next_at": new_next, "due": due, "now": current_time},
                        )

                for tid, st in skipped:
                    self._audit_terminal(tid, st, None)
                for tid in claims:
                    dispatched_ids.append(tid)
                    if dispatch:
                        self.dispatch_trigger(tid)
            except Exception as exc:
                if cand.get("target_type") in ("HTTP", "HTTP_REQUEST"):
                    LOG.warning("计划调度失败 scheduleId=%s errorType=%s", sched_id, type(exc).__name__)
                else:
                    msg = exc.message if isinstance(exc, SessionError) else "计划配置或持久化失败，请检查诊断"
                    self._write_notification(cand["owner_principal_id"], "", "计划调度失败", msg)
        return dispatched_ids

    def recover_interrupted_triggers(self) -> int:
        """启动恢复：将重启前遗留的活跃 HTTP/CLAIMED/QUEUED 或无 runId 触发标记为 INTERRUPTED。"""
        recovered = 0
        with self.engine.connect() as db:
            rows = db.execute(
                text(
                    """
                    SELECT id, target_type, trigger_status, run_id
                    FROM newplatform.auto_trigger
                    WHERE status_cd = 'VALID' AND trigger_status IN ('RUNNING', 'CLAIMED', 'QUEUED')
                    ORDER BY created_at, id
                    """
                )
            ).mappings().all()
        for row in rows:
            if (
                row["target_type"] in ("HTTP", "HTTP_REQUEST")
                or row["trigger_status"] in ("CLAIMED", "QUEUED")
                or not row.get("run_id")
            ):
                self._update_trigger(row["id"], "INTERRUPTED", run_id=None, reason="SERVICE_RESTART")
                recovered += 1
        return recovered

    def _update_trigger(
        self, trigger_id: str, status: str, *, run_id: str | None, reason: str | None
    ) -> dict[str, Any]:
        now = _utc_now()
        changed = False
        with self.engine.begin() as db:
            lock(db, "runtime:trigger:" + trigger_id)
            row = db.execute(
                text("SELECT * FROM newplatform.auto_trigger WHERE id = :id AND status_cd = 'VALID'"),
                {"id": trigger_id},
            ).mappings().first()
            if row is None:
                raise SessionError(404, "NOT_FOUND", "触发记录不存在")
            changed = row["trigger_status"] != status
            finish_ts = (
                now
                if row["target_type"] in ("HTTP", "HTTP_REQUEST") and status not in ("CLAIMED", "RUNNING", "QUEUED")
                else row.get("finished_at")
            )
            db.execute(
                text(
                    """
                    UPDATE newplatform.auto_trigger
                    SET trigger_status = :status,
                        run_id = COALESCE(:run_id, run_id),
                        reason = COALESCE(:reason, reason),
                        finished_at = :finished_at,
                        business_updated_at = :now,
                        row_version = row_version + 1,
                        updated_at = :now
                    WHERE id = :id
                    """
                ),
                {
                    "id": trigger_id,
                    "status": status,
                    "run_id": run_id,
                    "reason": reason,
                    "finished_at": finish_ts,
                    "now": now,
                },
            )
            saved = db.execute(
                text("SELECT * FROM newplatform.auto_trigger WHERE id = :id"),
                {"id": trigger_id},
            ).mappings().one()
        if changed:
            self._audit_terminal(trigger_id, status, reason)
        return self._trigger_doc(dict(saved))

    def _finish_trigger(
        self, trigger_id: str, status: str, *, reason: str | None, summary: str
    ) -> dict[str, Any]:
        now = _utc_now()
        changed = False
        with self.engine.begin() as db:
            lock(db, "runtime:trigger:" + trigger_id)
            row = db.execute(
                text("SELECT * FROM newplatform.auto_trigger WHERE id = :id AND status_cd = 'VALID'"),
                {"id": trigger_id},
            ).mappings().first()
            if row is None:
                raise SessionError(404, "NOT_FOUND", "触发记录不存在")
            changed = row["trigger_status"] != status
            db.execute(
                text(
                    """
                    UPDATE newplatform.auto_trigger
                    SET trigger_status = :status,
                        reason = COALESCE(:reason, reason),
                        summary = :summary,
                        finished_at = :now,
                        business_updated_at = :now,
                        row_version = row_version + 1,
                        updated_at = :now
                    WHERE id = :id
                    """
                ),
                {"id": trigger_id, "status": status, "reason": reason, "summary": summary, "now": now},
            )
            saved = db.execute(
                text("SELECT * FROM newplatform.auto_trigger WHERE id = :id"),
                {"id": trigger_id},
            ).mappings().one()
        if changed:
            self._audit_terminal(trigger_id, status, reason)
        return self._trigger_doc(dict(saved))

    def _audit_terminal(self, trigger_id: str, status: str, reason: str | None) -> None:
        task_actor = {
            "userId": "system:schedule",
            "displayName": "计划调度任务",
            "orgIds": [],
            "platformAdmin": False,
            "apiKeyId": "",
            "requestId": trigger_id,
        }
        if status in ("SUCCEEDED", "COMPLETED"):
            audit(self.engine, task_actor, "SCHEDULE_TRIGGER_COMPLETED", ("SCHEDULE_TRIGGER", trigger_id, None), None)
        elif status == "CANCELLED":
            audit(self.engine, task_actor, "SCHEDULE_TRIGGER_CANCELLED", ("SCHEDULE_TRIGGER", trigger_id, None), None)
        elif status in ("SKIPPED_MISFIRE", "SKIPPED_OVERLAP", "SKIPPED_QUEUE_FULL"):
            audit(self.engine, task_actor, f"SCHEDULE_TRIGGER_{status}", ("SCHEDULE_TRIGGER", trigger_id, None), None)
        elif status in ("FAILED", "INTERRUPTED"):
            code = reason if reason and ERROR_CODE_PATTERN.fullmatch(reason) else "SCHEDULE_TRIGGER_FAILED"
            audit(
                self.engine,
                task_actor,
                "SCHEDULE_TRIGGER_COMPLETED",
                ("SCHEDULE_TRIGGER", trigger_id, None),
                SessionError(500, code, "计划执行未成功"),
            )

    def _write_notification(self, user_id: str, run_id: str, title: str, content: str) -> None:
        try:
            now = _utc_now()
            with self.engine.begin() as db:
                db.execute(
                    text(
                        """
                        INSERT INTO newplatform.user_notification(
                          id, recipient_principal_id, run_id, execution_ref, title, content,
                          is_read, notified_at, row_version, status_cd, created_at, updated_at
                        ) VALUES (
                          :id, :owner, NULL, :exec_ref, :title, :content,
                          FALSE, :now, 1, 'VALID', :now, :now
                        )
                        """
                    ),
                    {
                        "id": str(uuid4()),
                        "owner": user_id,
                        "exec_ref": run_id or None,
                        "title": title,
                        "content": content,
                        "now": now,
                    },
                )
        except Exception as exc:
            LOG.warning("写入计划通知失败 userId=%s errorType=%s", user_id, type(exc).__name__)
