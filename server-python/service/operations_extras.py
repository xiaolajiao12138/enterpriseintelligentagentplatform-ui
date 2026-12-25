"""运营用量、诊断审计、个人配额汇总与硬配额管理服务。

严格对齐 Java 后端 RuntimeController.java、UsageService.java、
RuntimeMapper.xml 与 OperationsMapper.xml：
1. GET  /api/operations/usage   — 模型调用用量明细（管理员全平台 / 普通用户本人）
2. GET  /api/operations/audits  — 诊断审计列表（白名单 details 投影，不暴露正文）
3. GET  /api/me/usage           — 个人配额聚合与本人明细（管理员亦不扩权）
4. GET  /api/operations/quotas  — 适用配额与管理列表（USER / ORG / SUBTREE / GLOBAL）
5. POST /api/operations/quotas  — 平台管理员维护硬配额规则（含 QUOTA_SAVED 审计）
"""

from __future__ import annotations

from datetime import datetime, timedelta, timezone
import json
from typing import Any
from uuid import uuid4

from sqlalchemy import bindparam, text

from repository.bootstrap import lock
from repository.text_chat import instant
from service.directory_management import audit
from service.local_session import SessionError

VALID_SUBJECT_TYPES = frozenset({"USER", "ORG", "GLOBAL"})
VALID_PERIODS = frozenset({"DAY", "MONTH", "TOTAL"})
VALID_ENFORCEMENTS = frozenset({"BLOCK", "WARN"})
VALID_ORG_SCOPES = frozenset({"SELF", "SUBTREE"})

# 对齐 UsageService.auditDetails 白名单投影字段
AUDIT_DETAIL_WHITELIST = (
    "durationMs",
    "errorCode",
    "errorType",
    "toolName",
    "resourceType",
    "type",
    "version",
    "publishedVersion",
    "bindingIds",
    "grantId",
    "subjectType",
    "subjectId",
    "actions",
    "orgScope",
)


def _invalid(message: str) -> None:
    raise SessionError(400, "VALIDATION_FAILED", message)


def _reject_api_key(actor: dict[str, Any] | None) -> None:
    if actor is None:
        raise SessionError(401, "UNAUTHENTICATED", "请先登录")
    if str(actor.get("userId") or "").startswith("api-key:"):
        raise SessionError(403, "PERMISSION_DENIED", "当前接口不接受 API Key")


def _utc_now() -> datetime:
    return datetime.now(timezone.utc)


def _utc_iso(value: Any) -> str:
    if value is None:
        return ""
    if isinstance(value, str):
        raw = value.strip()
        if not raw:
            return ""
        try:
            dt = datetime.fromisoformat(raw.replace("Z", "+00:00"))
            if dt.tzinfo is None:
                dt = dt.replace(tzinfo=timezone.utc)
            return instant(dt.astimezone(timezone.utc))
        except ValueError:
            return raw
    if isinstance(value, datetime):
        if value.tzinfo is None:
            value = value.replace(tzinfo=timezone.utc)
        return instant(value.astimezone(timezone.utc))
    return str(value)


def _validate_page(page: int | None, page_size: int | None) -> tuple[bool, int, int]:
    paged = page is not None or page_size is not None
    p = 1 if page is None else page
    s = 20 if page_size is None else page_size
    if paged and (p < 1 or not 1 <= s <= 100 or (p - 1) * s > 2147483647):
        _invalid("页码须大于0，每页条数须在1到100之间")
    return paged, p, s


def _page_result(items: list[dict[str, Any]], total: int, page: int, size: int) -> dict[str, Any]:
    return {
        "items": items,
        "total": total,
        "page": page,
        "pageSize": size,
        "totalPages": (total + size - 1) // size if total > 0 else 0,
    }


def _period_bounds(period: str, now: datetime) -> tuple[datetime | None, datetime | None]:
    utc = now.astimezone(timezone.utc)
    if period == "TOTAL":
        return None, None
    if period == "MONTH":
        start = utc.replace(day=1, hour=0, minute=0, second=0, microsecond=0)
        end = (start + timedelta(days=32)).replace(day=1)
        return start, end
    start = utc.replace(hour=0, minute=0, second=0, microsecond=0)
    return start, start + timedelta(days=1)


def _load_call_orgs(db, call_ids: list[str]) -> dict[str, list[str]]:
    if not call_ids:
        return {}
    stmt = text(
        """
        SELECT call_id, org_id
        FROM newplatform.meter_call_org
        WHERE status_cd = 'VALID' AND call_id IN :ids
        ORDER BY call_id, ordinal, org_id
        """
    ).bindparams(bindparam("ids", expanding=True))
    mapping: dict[str, list[str]] = {}
    for row in db.execute(stmt, {"ids": call_ids}).all():
        mapping.setdefault(row.call_id, []).append(row.org_id)
    return mapping


def _load_audit_orgs(db, audit_ids: list[str]) -> dict[str, list[str]]:
    if not audit_ids:
        return {}
    stmt = text(
        """
        SELECT audit_id, org_id
        FROM newplatform.ops_audit_org
        WHERE status_cd = 'VALID' AND audit_id IN :ids
        ORDER BY audit_id, ordinal, org_id
        """
    ).bindparams(bindparam("ids", expanding=True))
    mapping: dict[str, list[str]] = {}
    for row in db.execute(stmt, {"ids": audit_ids}).all():
        mapping.setdefault(row.audit_id, []).append(row.org_id)
    return mapping


def _usage_view(row: dict[str, Any], org_ids: list[str]) -> dict[str, Any]:
    view: dict[str, Any] = {
        "id": row["id"],
        "callId": row["call_id"] or row["id"],
        "runId": row["run_id"] or row["execution_ref"] or "",
        "apiKeyId": row["api_key_id"] or "",
        "requestId": row["request_id"] or "",
        "userId": row["principal_id"],
        "orgIds": org_ids,
        "modelId": row["model_resource_id"] or "",
        "modelName": row["model_name"] or "",
        "model": row["provider_model"] or "",
        "capability": row["capability"] or "",
        "modelVersion": int(row["model_version"]) if row.get("model_version") is not None else 0,
        "priceVersion": row["price_version"] or "UNCONFIGURED",
        "status": row["accounting_status"] or "",
        "startedAt": _utc_iso(row.get("started_at")),
        "inputTokens": int(row["input_tokens"]) if row.get("input_tokens") is not None else -1,
        "outputTokens": int(row["output_tokens"]) if row.get("output_tokens") is not None else -1,
        "totalTokens": int(row["total_tokens"]) if row.get("total_tokens") is not None else -1,
        "reservedTokens": int(row["reserved_tokens"]) if row.get("reserved_tokens") is not None else 0,
        "tokenBoundVerified": bool(row.get("token_bound_verified")),
        "tokenEnforcement": row["token_enforcement"] or "ESTIMATED",
    }
    if row.get("outcome") is not None:
        view["outcome"] = row["outcome"]
    if row.get("finished_at") is not None:
        view["finishedAt"] = _utc_iso(row["finished_at"])
    if row.get("duration_ms") is not None:
        view["durationMs"] = int(row["duration_ms"])
    if row.get("error_code") is not None:
        view["errorCode"] = row["error_code"]
    return view


def _audit_view(row: dict[str, Any], org_ids: list[str]) -> dict[str, Any]:
    raw_details = row.get("details")
    parsed_details: dict[str, Any] = {}
    if isinstance(raw_details, str) and raw_details.strip():
        try:
            loaded = json.loads(raw_details)
            if isinstance(loaded, dict):
                parsed_details = loaded
        except ValueError:
            parsed_details = {}
    elif isinstance(raw_details, dict):
        parsed_details = dict(raw_details)

    # 将实体列补入待过滤详情，然后严格按白名单字段投影
    merged_source = dict(parsed_details)
    if row.get("duration_ms") is not None and "durationMs" not in merged_source:
        merged_source["durationMs"] = int(row["duration_ms"])
    if row.get("error_code") and "errorCode" not in merged_source:
        merged_source["errorCode"] = row["error_code"]
    if row.get("error_type") and "errorType" not in merged_source:
        merged_source["errorType"] = row["error_type"]
    if row.get("tool_name") and "toolName" not in merged_source:
        merged_source["toolName"] = row["tool_name"]
    details = {k: merged_source[k] for k in AUDIT_DETAIL_WHITELIST if k in merged_source and merged_source[k] is not None}

    view: dict[str, Any] = {
        "id": row["id"],
        "userId": row["actor_ref"] or "",
        "orgIds": org_ids,
        "runId": row["run_id"] or row["execution_ref"] or "",
        "action": row["action_code"] or "",
        "resourceId": row["resource_ref"] or "",
        "module": row["module"] or "",
        "timestamp": _utc_iso(row.get("occurred_at")),
        "details": details,
    }
    if row.get("chain_sequence") is not None:
        view["chain"] = {
            "sequence": int(row["chain_sequence"]),
            "previousHash": row.get("previous_hash") or "",
            "hash": row.get("event_hash") or "",
            "formatVersion": int(row["hash_format_version"]) if row.get("hash_format_version") is not None else 1,
        }
    return view


def _quota_doc(row: dict[str, Any]) -> dict[str, Any]:
    subject_type = row["subject_type"] or "USER"
    subject_id = row["subject_principal_id"] if subject_type == "USER" else (row["subject_org_id"] if subject_type == "ORG" else None)
    doc: dict[str, Any] = {
        "id": row["id"],
        "subjectType": subject_type,
        "orgScope": row["org_scope"] or "SELF",
        "period": row["period_code"] or "DAY",
        "enabled": bool(row["enabled"]),
        "enforcement": row["enforcement"] or "BLOCK",
    }
    if subject_id is not None:
        doc["subjectId"] = subject_id
    if row.get("model_resource_id") is not None:
        doc["modelId"] = row["model_resource_id"]
    if row.get("capability") is not None:
        doc["capability"] = row["capability"]
    if row.get("max_calls") is not None:
        doc["maxCalls"] = int(row["max_calls"])
    if row.get("max_concurrent") is not None:
        doc["maxConcurrent"] = int(row["max_concurrent"])
    if row.get("max_tokens") is not None:
        doc["maxTokens"] = int(row["max_tokens"])
    return doc


def _org_ancestors(db, org_ids: list[str]) -> list[str]:
    """查询指定组织列表及其所有有效祖先组织（兼容 PG 与 SQLite）。"""
    clean = [o for o in dict.fromkeys(org_ids) if o]
    if not clean:
        return []
    visited: list[str] = []
    frontier = list(clean)
    seen: set[str] = set()
    while frontier:
        batch = [oid for oid in frontier if oid not in seen]
        if not batch:
            break
        seen.update(batch)
        visited.extend(batch)
        stmt = text(
            """
            SELECT id, parent_id
            FROM newplatform.iam_org
            WHERE status_cd = 'VALID' AND id IN :ids
            """
        ).bindparams(bindparam("ids", expanding=True))
        parents = []
        for row in db.execute(stmt, {"ids": batch}).all():
            if row.parent_id and row.parent_id not in seen:
                parents.append(row.parent_id)
        frontier = parents
    return visited


def _org_descendants(db, root_org_id: str) -> list[str]:
    """查询指定组织及其全部有效后代组织（用于 SUBTREE 聚合，兼容 PG 与 SQLite）。"""
    if not root_org_id:
        return []
    visited: list[str] = [root_org_id]
    seen: set[str] = {root_org_id}
    frontier = [root_org_id]
    while frontier:
        stmt = text(
            """
            SELECT id
            FROM newplatform.iam_org
            WHERE status_cd = 'VALID' AND parent_id IN :ids
            """
        ).bindparams(bindparam("ids", expanding=True))
        children = []
        for row in db.execute(stmt, {"ids": frontier}).all():
            if row.id and row.id not in seen:
                seen.add(row.id)
                visited.append(row.id)
                children.append(row.id)
        frontier = children
    return visited


def _current_user_orgs(db, actor: dict[str, Any]) -> list[str]:
    """优先从数据库刷新当前用户的有效组织归属；离线表无记录时回退 actor['orgIds']。"""
    rows = db.execute(
        text(
            """
            SELECT org_id
            FROM newplatform.iam_user_org
            WHERE user_id = :user_id AND status_cd = 'VALID'
            ORDER BY ordinal, org_id
            """
        ),
        {"user_id": actor["userId"]},
    ).scalars().all()
    if rows:
        return list(rows)
    return [str(o) for o in (actor.get("orgIds") or []) if o]


def _query_usage(
    db,
    owner_filter: str | None,
    *,
    paged: bool,
    page: int,
    size: int,
    q: str = "",
) -> tuple[list[dict[str, Any]], int]:
    clauses = ["status_cd = 'VALID'"]
    params: dict[str, Any] = {"limit": size, "offset": (page - 1) * size}
    if owner_filter is not None:
        clauses.append("principal_id = :owner")
        params["owner"] = owner_filter
    query_text = (q or "").strip()
    if query_text:
        clauses.append(
            "LOWER(CONCAT_WS(' ', id, run_id, execution_ref, principal_id, model_resource_id, "
            "model_name, provider_model, capability, accounting_status, outcome, error_code)) LIKE :pattern"
        )
        params["pattern"] = f"%{query_text.lower()}%"

    where_sql = " WHERE " + " AND ".join(clauses)
    window_sql = " LIMIT :limit OFFSET :offset" if paged else ""
    rows = db.execute(
        text(f"SELECT * FROM newplatform.meter_model_call{where_sql} ORDER BY started_at DESC, id DESC{window_sql}"),
        params,
    ).mappings().all()
    org_map = _load_call_orgs(db, [r["id"] for r in rows])
    items = [_usage_view(dict(r), org_map.get(r["id"], [])) for r in rows]
    total = (
        int(db.execute(text(f"SELECT COUNT(*) FROM newplatform.meter_model_call{where_sql}"), params).scalar_one())
        if paged
        else len(items)
    )
    return items, total


def _aggregate_quota_consumed(db, quota: dict[str, Any], now: datetime) -> dict[str, int]:
    """对齐 RuntimeMapper.aggregateQuota：跨周期统计并发，按 UTC 账期统计调用数、Token 与未知调用数。"""
    period = quota.get("period", "DAY")
    period_from, period_to = _period_bounds(period, now)
    subject_type = quota.get("subjectType", "USER")

    clauses = ["c.status_cd = 'VALID'"]
    params: dict[str, Any] = {}
    if subject_type == "USER" and quota.get("subjectId"):
        clauses.append("c.principal_id = :principal")
        params["principal"] = quota["subjectId"]
    elif subject_type == "ORG" and quota.get("subjectId"):
        org_scope = quota.get("orgScope", "SELF")
        target_orgs = (
            _org_descendants(db, str(quota["subjectId"]))
            if org_scope == "SUBTREE"
            else [str(quota["subjectId"])]
        )
        clauses.append(
            "EXISTS (SELECT 1 FROM newplatform.meter_call_org o "
            "WHERE o.call_id = c.id AND o.status_cd = 'VALID' AND o.org_id IN :target_orgs)"
        )
        params["target_orgs"] = target_orgs
    if quota.get("modelId"):
        clauses.append("c.model_resource_id = :model_id")
        params["model_id"] = quota["modelId"]
    if quota.get("capability"):
        clauses.append("c.capability = :capability")
        params["capability"] = quota["capability"]

    period_cond = "1 = 1"
    if period_from is not None and period_to is not None:
        period_cond = "(c.started_at >= :p_from AND c.started_at < :p_to)"
        params["p_from"] = period_from
        params["p_to"] = period_to

    sql = f"""
        SELECT
          COUNT(CASE WHEN {period_cond} THEN 1 END) AS calls,
          COALESCE(SUM(CASE WHEN c.accounting_status = 'RESERVED' THEN 1 ELSE 0 END), 0) AS concurrent,
          COALESCE(SUM(CASE WHEN {period_cond}
                       THEN CASE WHEN c.accounting_status = 'SETTLED'
                                 THEN COALESCE(c.total_tokens, 0)
                                 ELSE COALESCE(c.reserved_tokens, 0) END
                       ELSE 0 END), 0) AS tokens,
          COALESCE(SUM(CASE WHEN {period_cond} AND c.accounting_status = 'UNKNOWN' THEN 1 ELSE 0 END), 0) AS unknown_calls
        FROM newplatform.meter_model_call c
        WHERE {' AND '.join(clauses)}
    """
    stmt = text(sql)
    if "target_orgs" in params:
        stmt = stmt.bindparams(bindparam("target_orgs", expanding=True))
    row = db.execute(stmt, params).mappings().one()
    return {
        "calls": int(row["calls"]),
        "concurrent": int(row["concurrent"]),
        "tokens": int(row["tokens"]),
        "unknownCalls": int(row["unknown_calls"]),
    }


def _query_quotas(
    db,
    actor: dict[str, Any],
    *,
    admin_all: bool,
    enabled_only: bool,
    user_orgs: list[str],
    paged: bool,
    page: int,
    size: int,
    q: str = "",
) -> tuple[list[dict[str, Any]], int]:
    clauses = ["q.status_cd = 'VALID'"]
    params: dict[str, Any] = {"limit": size, "offset": (page - 1) * size}
    if enabled_only:
        clauses.append("q.enabled = TRUE")

    if not admin_all:
        scope_parts = [
            "q.subject_type = 'GLOBAL'",
            "(q.subject_type = 'USER' AND q.subject_principal_id = :owner)",
        ]
        params["owner"] = actor["userId"]
        direct_orgs = [o for o in dict.fromkeys(user_orgs) if o]
        if direct_orgs:
            ancestor_orgs = _org_ancestors(db, direct_orgs)
            scope_parts.append(
                "(q.subject_type = 'ORG' AND (q.subject_org_id IN :direct_orgs "
                "OR (q.org_scope = 'SUBTREE' AND q.subject_org_id IN :ancestor_orgs)))"
            )
            params["direct_orgs"] = direct_orgs
            params["ancestor_orgs"] = ancestor_orgs
        clauses.append("(" + " OR ".join(scope_parts) + ")")

    query_text = (q or "").strip()
    if query_text:
        clauses.append(
            "LOWER(CONCAT_WS(' ', q.id, q.subject_type, q.subject_principal_id, q.subject_org_id, "
            "q.period_code, q.model_resource_id, q.capability, q.enforcement)) LIKE :pattern"
        )
        params["pattern"] = f"%{query_text.lower()}%"

    where_sql = " WHERE " + " AND ".join(clauses)
    window_sql = " LIMIT :limit OFFSET :offset" if paged else ""
    stmt = text(f"SELECT q.* FROM newplatform.meter_quota_rule q{where_sql} ORDER BY q.id{window_sql}")
    count_stmt = text(f"SELECT COUNT(*) FROM newplatform.meter_quota_rule q{where_sql}")
    if "direct_orgs" in params:
        stmt = stmt.bindparams(
            bindparam("direct_orgs", expanding=True),
            bindparam("ancestor_orgs", expanding=True),
        )
        count_stmt = count_stmt.bindparams(
            bindparam("direct_orgs", expanding=True),
            bindparam("ancestor_orgs", expanding=True),
        )
    rows = db.execute(stmt, params).mappings().all()
    items = [_quota_doc(dict(r)) for r in rows]
    total = int(db.execute(count_stmt, params).scalar_one()) if paged else len(items)
    return items, total


def list_operations_usage(
    engine,
    actor: dict[str, Any],
    *,
    page: int | None = None,
    page_size: int | None = None,
    q: str = "",
) -> list[dict[str, Any]] | dict[str, Any]:
    """GET /api/operations/usage：独立模型用量账本（管理员全平台 / 普通用户本人）。"""
    _reject_api_key(actor)
    paged, p, s = _validate_page(page, page_size)
    owner_filter = None if actor.get("platformAdmin") else actor["userId"]
    with engine.connect() as db:
        items, total = _query_usage(db, owner_filter, paged=paged, page=p, size=s, q=q)
    return _page_result(items, total, p, s) if paged else items


def list_operations_audits(
    engine,
    actor: dict[str, Any],
    *,
    page: int | None = None,
    page_size: int | None = None,
    q: str = "",
) -> list[dict[str, Any]] | dict[str, Any]:
    """GET /api/operations/audits：诊断审计白名单投影（管理员全平台 / 普通用户本人）。"""
    _reject_api_key(actor)
    paged, p, s = _validate_page(page, page_size)
    clauses = ["a.status_cd = 'VALID'"]
    params: dict[str, Any] = {"limit": s, "offset": (p - 1) * s}
    if not actor.get("platformAdmin"):
        clauses.append("a.actor_ref = :owner")
        params["owner"] = actor["userId"]
    query_text = (q or "").strip()
    if query_text:
        clauses.append(
            "LOWER(CONCAT_WS(' ', a.id, a.actor_ref, a.run_id, a.execution_ref, a.request_id, "
            "a.api_key_id, a.resource_ref, a.module, a.action_code, a.tool_name, a.error_code, a.error_type)) LIKE :pattern"
        )
        params["pattern"] = f"%{query_text.lower()}%"

    where_sql = " WHERE " + " AND ".join(clauses)
    window_sql = " LIMIT :limit OFFSET :offset" if paged else ""
    with engine.connect() as db:
        rows = db.execute(
            text(f"SELECT a.* FROM newplatform.ops_audit_event a{where_sql} ORDER BY a.occurred_at DESC, a.id DESC{window_sql}"),
            params,
        ).mappings().all()
        org_map = _load_audit_orgs(db, [r["id"] for r in rows])
        items = [_audit_view(dict(r), org_map.get(r["id"], [])) for r in rows]
        total = (
            int(db.execute(text(f"SELECT COUNT(*) FROM newplatform.ops_audit_event a{where_sql}"), params).scalar_one())
            if paged
            else len(items)
        )
    return _page_result(items, total, p, s) if paged else items


def get_personal_usage(
    engine,
    actor: dict[str, Any],
    *,
    page: int | None = None,
    page_size: int | None = None,
    q: str = "",
) -> dict[str, Any]:
    """GET /api/me/usage：个人配额汇总与本人用量明细（无管理员扩权）。"""
    _reject_api_key(actor)
    paged, p, s = _validate_page(page, page_size)
    now = _utc_now()

    with engine.begin() as db:
        lock(db, "runtime:quota-accounting")
        user_orgs = _current_user_orgs(db, actor)
        applicable, _ = _query_quotas(
            db,
            actor,
            admin_all=False,
            enabled_only=True,
            user_orgs=user_orgs,
            paged=False,
            page=1,
            size=20,
            q="",
        )
        rules: list[dict[str, Any]] = []
        for quota in applicable:
            consumed = _aggregate_quota_consumed(db, quota, now)
            period = quota.get("period", "DAY")
            p_start, p_end = _period_bounds(period, now)
            rule = dict(quota)
            rule.setdefault("enforcement", "BLOCK")
            rule["consumed"] = consumed
            rule["shared"] = quota.get("subjectType", "USER") != "USER"
            rule["timezone"] = "UTC"
            rule["periodStart"] = _utc_iso(p_start) if p_start is not None else ""
            rule["periodEnd"] = _utc_iso(p_end) if p_end is not None else ""
            rules.append(rule)

        # 管理员个人页也严格只返回本人明细，不附带其他用户记录
        usage_items, usage_total = _query_usage(db, actor["userId"], paged=paged, page=p, size=s, q=q)

    result: dict[str, Any] = {
        "userId": actor["userId"],
        "timezone": "UTC",
        "asOf": _utc_iso(now),
        "quotas": rules,
        "usage": usage_items,
    }
    if paged:
        result["usagePagination"] = {
            "total": usage_total,
            "page": p,
            "pageSize": s,
            "totalPages": (usage_total + s - 1) // s if usage_total > 0 else 0,
        }
    return result


def list_operations_quotas(
    engine,
    actor: dict[str, Any],
    *,
    page: int | None = None,
    page_size: int | None = None,
    q: str = "",
) -> list[dict[str, Any]] | dict[str, Any]:
    """GET /api/operations/quotas：管理员查看全平台配额，普通用户查看适用自己的配额（含停用）。"""
    _reject_api_key(actor)
    paged, p, s = _validate_page(page, page_size)
    is_admin = bool(actor.get("platformAdmin"))
    with engine.connect() as db:
        user_orgs = [] if is_admin else _current_user_orgs(db, actor)
        items, total = _query_quotas(
            db,
            actor,
            admin_all=is_admin,
            enabled_only=False,
            user_orgs=user_orgs,
            paged=paged,
            page=p,
            size=s,
            q=q,
        )
    return _page_result(items, total, p, s) if paged else items


def save_operations_quota(engine, actor: dict[str, Any], body: dict[str, Any]) -> dict[str, Any]:
    """POST /api/operations/quotas：平台管理员维护硬配额规则并写入 QUOTA_SAVED 审计。"""
    _reject_api_key(actor)
    try:
        if not actor.get("platformAdmin"):
            raise SessionError(403, "PERMISSION_DENIED", "仅管理员可维护配额")
        if not isinstance(body, dict):
            _invalid("请求字段或格式不合法")

        subject_type = str(body.get("subjectType") or "USER")
        if subject_type not in VALID_SUBJECT_TYPES:
            _invalid("配额主体类型无效")
        period = str(body.get("period") or "DAY")
        if period not in VALID_PERIODS:
            _invalid("配额周期无效")
        enforcement = str(body.get("enforcement") or "BLOCK")
        if enforcement not in VALID_ENFORCEMENTS:
            _invalid("配额执行模式无效")
        org_scope = str(body.get("orgScope") or "SELF")
        if org_scope not in VALID_ORG_SCOPES:
            _invalid("组织配额覆盖范围无效")

        limits: dict[str, int | None] = {}
        for field_name in ("maxCalls", "maxConcurrent", "maxTokens"):
            if field_name in body and body[field_name] is not None:
                raw_val = body[field_name]
                if isinstance(raw_val, bool) or not isinstance(raw_val, (int, float)):
                    _invalid(f"{field_name}不能为负")
                int_val = int(raw_val)
                if int_val < 0:
                    _invalid(f"{field_name}不能为负")
                limits[field_name] = int_val
            else:
                limits[field_name] = None

        raw_enabled = body.get("enabled", True)
        if not isinstance(raw_enabled, bool):
            _invalid("enabled必须为布尔值")

        quota_id = str(body.get("id") or "").strip() or str(uuid4())
        subject_id = str(body.get("subjectId") or "").strip() or None
        if subject_type in ("USER", "ORG") and not subject_id:
            _invalid("USER或ORG配额必须指定subjectId")
        model_id = str(body.get("modelId") or "").strip() or None
        capability = str(body.get("capability") or "").strip() or None
        now = _utc_now()

        with engine.begin() as db:
            lock(db, "runtime:quota-accounting")
            existing = db.execute(
                text("SELECT id, row_version FROM newplatform.meter_quota_rule WHERE id = :id"),
                {"id": quota_id},
            ).mappings().first()
            params = {
                "id": quota_id,
                "created_by": actor["userId"],
                "subject_type": subject_type,
                "subject_principal_id": subject_id if subject_type == "USER" else None,
                "subject_org_id": subject_id if subject_type == "ORG" else None,
                "org_scope": org_scope,
                "period_code": period,
                "model_resource_id": model_id,
                "capability": capability,
                "max_calls": limits["maxCalls"],
                "max_concurrent": limits["maxConcurrent"],
                "max_tokens": limits["maxTokens"],
                "enabled": raw_enabled,
                "enforcement": enforcement,
                "now": now,
            }
            if existing is None:
                db.execute(
                    text(
                        """
                        INSERT INTO newplatform.meter_quota_rule(
                          id, created_by, subject_type, subject_principal_id, subject_org_id,
                          org_scope, period_code, model_resource_id, capability,
                          max_calls, max_concurrent, max_tokens, enabled, enforcement,
                          row_version, status_cd, created_at, updated_at
                        ) VALUES (
                          :id, :created_by, :subject_type, :subject_principal_id, :subject_org_id,
                          :org_scope, :period_code, :model_resource_id, :capability,
                          :max_calls, :max_concurrent, :max_tokens, :enabled, :enforcement,
                          1, 'VALID', :now, :now
                        )
                        """
                    ),
                    params,
                )
            else:
                db.execute(
                    text(
                        """
                        UPDATE newplatform.meter_quota_rule
                        SET created_by = :created_by,
                            subject_type = :subject_type,
                            subject_principal_id = :subject_principal_id,
                            subject_org_id = :subject_org_id,
                            org_scope = :org_scope,
                            period_code = :period_code,
                            model_resource_id = :model_resource_id,
                            capability = :capability,
                            max_calls = :max_calls,
                            max_concurrent = :max_concurrent,
                            max_tokens = :max_tokens,
                            enabled = :enabled,
                            enforcement = :enforcement,
                            row_version = row_version + 1,
                            status_cd = 'VALID',
                            updated_at = :now
                        WHERE id = :id
                        """
                    ),
                    params,
                )
            saved = db.execute(
                text("SELECT * FROM newplatform.meter_quota_rule WHERE id = :id"),
                {"id": quota_id},
            ).mappings().one()
        result = _quota_doc(dict(saved))
    except SessionError as exc:
        audit(engine, actor, "QUOTA_SAVED", ("QUOTA", None, None), exc)
        raise

    audit(engine, actor, "QUOTA_SAVED", ("QUOTA", result["id"], None), None)
    return result
