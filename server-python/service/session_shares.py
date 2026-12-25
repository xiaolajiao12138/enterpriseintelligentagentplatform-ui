"""会话只读分享快照服务。

严格对齐 Java 后端 SessionCatalogService.java 与 SessionShareMapper.xml：
1. 创建分享：仅本人会话可创建，同一短事务内撤销旧分享并冻结当前用户/助手纯文本消息；
2. 查看分享：任意已登录用户持分享 ID 可读，同时核验分享与源会话均有效，绝不泄露源会话 ID 或附件授权；
3. 撤销分享：仅分享所有者可撤销，源会话删除后仍可撤销墓碑，重复撤销幂等且不恢复旧链接。
"""

from __future__ import annotations

from datetime import datetime, timezone
from typing import Any
from uuid import uuid4

from sqlalchemy import text

from repository.bootstrap import lock
from repository.text_chat import instant, owned
from service.directory_management import audit
from service.local_session import SessionError


def _missing() -> SessionError:
    return SessionError(404, "NOT_FOUND", "分享不存在或已失效")


def _reject_api_key(actor: dict[str, Any] | None) -> None:
    if actor is None:
        raise SessionError(401, "UNAUTHENTICATED", "请先登录")
    if str(actor.get("userId") or "").startswith("api-key:"):
        raise SessionError(403, "PERMISSION_DENIED", "当前接口不接受 API Key")


def _utc_now() -> datetime:
    return datetime.now(timezone.utc)


def _format_instant(value: Any) -> str:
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
    if isinstance(value, datetime) and value.tzinfo is None:
        value = value.replace(tzinfo=timezone.utc)
    return instant(value)


def create_session_share(engine, actor: dict[str, Any], body: dict[str, Any]) -> dict[str, Any]:
    """将本人会话当前的用户/助手纯文本冻结为新的只读分享，同时撤销该会话的旧链接。"""
    _reject_api_key(actor)
    if not isinstance(body, dict):
        raise SessionError(400, "VALIDATION_FAILED", "请求字段或格式不合法")
    session_id = body.get("sessionId")
    if not isinstance(session_id, str) or not session_id.strip() or len(session_id) > 240:
        raise SessionError(400, "VALIDATION_FAILED", "sessionId不能为空且长度不能超过240")
    # 不允许客户端提供快照正文或伪造所有者
    if any(k in body for k in ("messages", "ownerPrincipalId", "ownerId", "userId")):
        raise SessionError(400, "VALIDATION_FAILED", "分享请求只接受源会话标识")

    session_id = session_id.strip()
    try:
        with engine.begin() as db:
            owned(db, "chat_session", session_id, actor)
            lock(db, "runtime-session:" + session_id)
            session = owned(db, "chat_session", session_id, actor)
            now = _utc_now()
            # 同一短事务内撤销该会话的旧有效分享及旧快照消息
            db.execute(
                text(
                    """
                    UPDATE newplatform.np_session_share_message
                    SET status_cd = 'DELETED', row_version = row_version + 1, updated_at = :now
                    WHERE status_cd = 'VALID' AND share_id IN (
                        SELECT id FROM newplatform.np_session_share
                        WHERE session_id = :session AND status_cd = 'VALID'
                    )
                    """
                ),
                {"session": session_id, "now": now},
            )
            db.execute(
                text(
                    """
                    UPDATE newplatform.np_session_share
                    SET status_cd = 'DELETED', revoked_at = :now, row_version = row_version + 1, updated_at = :now
                    WHERE session_id = :session AND status_cd = 'VALID'
                    """
                ),
                {"session": session_id, "now": now},
            )

            share_id = str(uuid4())
            title = str(session["title"] or "")
            owner_id = str(session["owner_principal_id"])
            db.execute(
                text(
                    """
                    INSERT INTO newplatform.np_session_share
                      (id, session_id, owner_principal_id, title, revoked_at, row_version, status_cd, created_at, updated_at)
                    VALUES
                      (:id, :session, :owner, :title, NULL, 1, 'VALID', :now, :now)
                    """
                ),
                {
                    "id": share_id,
                    "session": session_id,
                    "owner": owner_id,
                    "title": title,
                    "now": now,
                },
            )
            # 单条 INSERT SELECT 冻结当前会话的 user/assistant 纯文本，后续对话不会进入该分享
            db.execute(
                text(
                    """
                    INSERT INTO newplatform.np_session_share_message
                      (share_id, ordinal, role, content, sent_at, row_version, status_cd, created_at, updated_at)
                    SELECT :share, CAST(ROW_NUMBER() OVER (ORDER BY sent_at, id) AS INTEGER),
                           role, content, sent_at, 1, 'VALID', :now, :now
                    FROM newplatform.chat_message
                    WHERE session_id = :session AND owner_principal_id = :owner
                      AND status_cd = 'VALID' AND role IN ('user', 'assistant')
                    """
                ),
                {"share": share_id, "session": session_id, "owner": owner_id, "now": now},
            )
    except SessionError as exc:
        audit(engine, actor, "SESSION_SHARE_CREATED", ("SESSION", session_id, None), exc)
        raise

    audit(engine, actor, "SESSION_SHARE_CREATED", ("SESSION", session_id, None), None)
    return {
        "id": share_id,
        "sessionId": session_id,
        "title": title,
        "createdAt": _format_instant(now),
        "url": f"/shared/chats/{share_id}",
    }


def read_session_share(engine, actor: dict[str, Any], share_id: str) -> dict[str, Any]:
    """已登录用户凭分享链接读取冻结纯文本快照，不暴露源会话标识或附件权限。"""
    _reject_api_key(actor)
    try:
        with engine.connect() as db:
            rows = db.execute(
                text(
                    """
                    SELECT s.id AS share_id, s.title AS share_title, s.created_at AS share_created_at,
                           m.ordinal AS message_ordinal, m.role AS message_role,
                           m.content AS message_content, m.sent_at AS message_sent_at
                    FROM newplatform.np_session_share s
                    JOIN newplatform.chat_session source
                      ON source.id = s.session_id AND source.status_cd = 'VALID'
                    LEFT JOIN newplatform.np_session_share_message m
                      ON m.share_id = s.id AND m.status_cd = 'VALID'
                    WHERE s.id = :id AND s.status_cd = 'VALID' AND s.revoked_at IS NULL
                    ORDER BY m.ordinal
                    """
                ),
                {"id": share_id},
            ).mappings().all()
            if not rows:
                raise _missing()
            head = rows[0]
            messages = [
                {
                    "role": row["message_role"],
                    "content": row["message_content"],
                    "createdAt": _format_instant(row["message_sent_at"]),
                }
                for row in rows
                if row["message_ordinal"] is not None
            ]
            result = {
                "id": head["share_id"],
                "title": head["share_title"] or "",
                "createdAt": _format_instant(head["share_created_at"]),
                "messages": messages,
            }
    except SessionError as exc:
        # 审计不向阅读者暴露源会话标识
        audit(engine, actor, "SESSION_SHARE_READ", ("SESSION_SHARE", "", None), exc)
        raise

    audit(engine, actor, "SESSION_SHARE_READ", ("SESSION_SHARE", "", None), None)
    return result


def revoke_session_share(engine, actor: dict[str, Any], share_id: str) -> dict[str, Any]:
    """仅分享所有者可撤销链接；源会话删除后仍可撤销，重复撤销幂等且不恢复旧链接。"""
    _reject_api_key(actor)
    changed = False
    target_session_id = ""
    try:
        with engine.begin() as db:
            found = db.execute(
                text(
                    """
                    SELECT id, session_id, owner_principal_id, status_cd
                    FROM newplatform.np_session_share
                    WHERE id = :id
                    """
                ),
                {"id": share_id},
            ).mappings().first()
            if found is None:
                raise _missing()
            if found["owner_principal_id"] != actor["userId"]:
                raise SessionError(403, "PERMISSION_DENIED", "无权撤销其他用户的分享链接")

            target_session_id = str(found["session_id"])
            lock(db, "runtime-session:" + target_session_id)
            current = db.execute(
                text(
                    """
                    SELECT id, session_id, owner_principal_id, status_cd
                    FROM newplatform.np_session_share
                    WHERE id = :id
                    """
                ),
                {"id": share_id},
            ).mappings().first()
            if current is None:
                raise _missing()
            if current["owner_principal_id"] != actor["userId"]:
                raise SessionError(403, "PERMISSION_DENIED", "无权撤销其他用户的分享链接")

            if current["status_cd"] == "VALID":
                now = _utc_now()
                db.execute(
                    text(
                        """
                        UPDATE newplatform.np_session_share_message
                        SET status_cd = 'DELETED', row_version = row_version + 1, updated_at = :now
                        WHERE share_id = :id AND status_cd = 'VALID'
                        """
                    ),
                    {"id": share_id, "now": now},
                )
                updated = db.execute(
                    text(
                        """
                        UPDATE newplatform.np_session_share
                        SET status_cd = 'DELETED', revoked_at = :now,
                            row_version = row_version + 1, updated_at = :now
                        WHERE id = :id AND status_cd = 'VALID'
                        """
                    ),
                    {"id": share_id, "now": now},
                )
                changed = (updated.rowcount or 0) > 0
    except SessionError as exc:
        audit(engine, actor, "SESSION_SHARE_REVOKED", ("SESSION", target_session_id or None, None), exc)
        raise

    if changed:
        audit(engine, actor, "SESSION_SHARE_REVOKED", ("SESSION", target_session_id, None), None)
    return {"id": share_id, "revoked": True}
