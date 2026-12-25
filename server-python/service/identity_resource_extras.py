"""身份令牌、用户权限诊断、凭证管理与资源访问来源服务。

对齐 Java IdentityController / IdentityService / SecretService / AccessService / ResourceController：
1. POST /api/auth/tokens
2. GET  /api/identity/users/{id}/access
3. GET  /api/credentials
4. POST /api/credentials
5. GET  /api/resources/{id}/access
"""

from __future__ import annotations

from datetime import datetime, timedelta, timezone
from hashlib import sha256
import re
from secrets import token_urlsafe
from typing import Any

from sqlalchemy import text
from sqlalchemy.orm import Session

from repository.model_resources import ORG_TREE, directory_row, manages
from service.directory_management import audit
from service.http_requests import CredentialCipher, _upsert_credential_row
from service.local_session import LocalSessionService, SessionError

RESOURCE_ACTIONS = ('USE', 'VIEW', 'EDIT', 'PUBLISH', 'ASSIGN')
CREDENTIAL_NAME_RE = re.compile(r'^[A-Za-z0-9_.-]{1,120}$')

# 对齐 AccessMapper.xml 中的 EffectiveBundleActions
_EFFECTIVE_BUNDLE_ACTIONS = """
    SELECT g.id, g.bundle_id, g.subject_type, g.subject_user_id, g.subject_org_id,
           g.org_scope, g.granted_by, g.created_at, a.action_code,
           'DIRECT_BUNDLE'::text AS source_type, ''::text AS role_id, ''::text AS role_name
    FROM newplatform.auth_bundle_grant g
    JOIN newplatform.auth_bundle_grant_action a
      ON a.grant_id = g.id AND a.status_cd = 'VALID'
    JOIN newplatform.auth_resource_bundle b
      ON b.id = g.bundle_id AND b.status_cd = 'VALID'
    WHERE g.status_cd = 'VALID'
    UNION ALL
    SELECT g.id, rb.bundle_id, g.subject_type, g.subject_user_id, g.subject_org_id,
           g.org_scope, g.granted_by, g.created_at, a.action_code,
           'ROLE_BUNDLE'::text, r.id, r.name
    FROM newplatform.auth_role_assignment g
    JOIN newplatform.auth_role r
      ON r.id = g.role_id AND r.enabled AND r.status_cd = 'VALID'
    JOIN newplatform.auth_role_bundle rb
      ON rb.role_id = r.id AND rb.status_cd = 'VALID'
    JOIN newplatform.auth_resource_bundle b
      ON b.id = rb.bundle_id AND b.status_cd = 'VALID'
    JOIN newplatform.auth_role_bundle_action a
      ON a.role_id = r.id AND a.bundle_id = b.id AND a.status_cd = 'VALID'
    WHERE g.status_cd = 'VALID'
"""

_SUBJECT_MATCH = """
    (
      (g.subject_type = 'USER' AND g.subject_user_id = :user AND EXISTS (
        SELECT 1 FROM newplatform.iam_user u
        WHERE u.id = g.subject_user_id
          AND (u.profile_synced_at IS NOT NULL OR u.profile_source = 'AUTH_CONNECTOR')
          AND u.enabled AND u.status_cd = 'VALID'
      ))
      OR (g.subject_type = 'ORG' AND EXISTS (
        SELECT 1 FROM tree t
        WHERE t.id = g.subject_org_id
          AND (g.org_scope = 'SUBTREE' OR cardinality(t.path) = 1)
      ))
    )
"""


def _is_api_key(actor: dict[str, Any]) -> bool:
    return bool(actor.get('apiKeyId')) or str(actor.get('userId') or '').startswith('api-key:')


def _require_human(actor: dict[str, Any], message: str = 'API Key不能访问身份目录或身份管理接口') -> None:
    if _is_api_key(actor):
        raise SessionError(403, 'PERMISSION_DENIED', message)


def _require_admin(actor: dict[str, Any]) -> None:
    if _is_api_key(actor) or not actor.get('platformAdmin'):
        raise SessionError(403, 'PERMISSION_DENIED', '需要平台管理权限')


# ---------------------------------------------------------------------------
# 1. POST /api/auth/tokens
# ---------------------------------------------------------------------------


def issue_application_token(engine, actor: dict[str, Any], body: dict[str, Any] | None = None) -> dict[str, Any]:
    """为当前真人用户签发 30 天有效的应用调用令牌（API Key 禁止再签发）。"""
    _require_human(actor, 'API Key不能再签发登录令牌')
    payload = body if body is not None else {}
    if not isinstance(payload, dict):
        raise SessionError(400, 'VALIDATION_FAILED', '请求体必须为对象')
    raw_name = payload.get('name')
    if raw_name is not None and not isinstance(raw_name, str):
        raise SessionError(400, 'VALIDATION_FAILED', '令牌名称必须为字符串')
    token_name = raw_name.strip() if isinstance(raw_name, str) and raw_name.strip() else '应用调用'
    if len(token_name) > 200:
        raise SessionError(400, 'VALIDATION_FAILED', '令牌名称不能超过 200 字')

    token = token_urlsafe(32)
    digest = sha256(token.encode('utf-8')).hexdigest()
    now = datetime.now(timezone.utc)
    expires_at = now + timedelta(days=30)

    with engine.begin() as db:
        db.execute(
            text("""
                INSERT INTO newplatform.iam_login_session
                  (id, user_id, session_kind, name, expires_at, status_cd, row_version, created_at, updated_at)
                VALUES (:id, :user_id, 'APPLICATION', :name, :expires_at, 'VALID', 1, :now, :now)
            """),
            {
                'id': digest,
                'user_id': actor['userId'],
                'name': token_name,
                'expires_at': expires_at,
                'now': now,
            },
        )
    return {'id': digest, 'token': token, 'expiresInDays': 30}


# ---------------------------------------------------------------------------
# 3 & 4. GET /api/credentials & POST /api/credentials
# ---------------------------------------------------------------------------


def list_credentials(engine, actor: dict[str, Any]) -> list[str]:
    """返回平台加密凭证的键名列表（仅真人平台管理员，绝不回显密文或明文）。"""
    _require_admin(actor)
    with engine.connect() as db:
        names = db.execute(
            text('SELECT name FROM newplatform.platform_credential ORDER BY name')
        ).scalars().all()
    return list(names)


def save_credential(
    engine,
    actor: dict[str, Any],
    body: dict[str, Any] | None,
    *,
    encryption_key: str | None = None,
) -> dict[str, Any]:
    """管理员加密保存或轮换平台独立凭证，密文不写入资源配置，审计不记录明文/密文。"""
    saved_name: str | None = None
    try:
        _require_admin(actor)
        if not isinstance(body, dict):
            raise SessionError(400, 'VALIDATION_FAILED', '凭证名称和值不能为空')
        name = body.get('name')
        value = body.get('value')
        if (
            not isinstance(name, str)
            or not CREDENTIAL_NAME_RE.match(name)
            or not isinstance(value, str)
            or not value.strip()
        ):
            raise SessionError(400, 'VALIDATION_FAILED', '凭证名称和值不能为空')
        saved_name = name
        encrypted = CredentialCipher(encryption_key).encrypt(name, value)
        with engine.begin() as db:
            _upsert_credential_row(db, name, encrypted)
    except SessionError as exc:
        audit(engine, actor, 'CREDENTIAL_SAVED', ('CREDENTIAL', None, None), exc)
        raise
    audit(engine, actor, 'CREDENTIAL_SAVED', ('CREDENTIAL', saved_name, None), None)
    return {'credentialRef': f'DB:{saved_name}', 'saved': True}


# ---------------------------------------------------------------------------
# 2 & 5. 授权来源聚合 + GET /api/resources/{id}/access + GET /api/identity/users/{id}/access
# ---------------------------------------------------------------------------


def _key_bundle_ids_for_resource(db, api_key_id: str, resource_id: str) -> list[str]:
    return list(
        db.execute(
            text("""
                SELECT b.id
                FROM newplatform.open_api_key k
                JOIN newplatform.open_api_key_bundle kb ON kb.key_id = k.id AND kb.status_cd = 'VALID'
                JOIN newplatform.auth_resource_bundle b ON b.id = kb.bundle_id AND b.status_cd = 'VALID'
                JOIN newplatform.auth_bundle_item i ON i.bundle_id = b.id AND i.status_cd = 'VALID'
                WHERE k.id = :key_id
                  AND k.status_cd = 'VALID' AND k.enabled AND k.revoked_at IS NULL
                  AND (k.expires_at IS NULL OR k.expires_at > CURRENT_TIMESTAMP)
                  AND i.resource_id = :resource_id
                ORDER BY kb.ordinal, b.id
            """),
            {'key_id': api_key_id, 'resource_id': resource_id},
        ).scalars().all()
    )


def _matching_bundle_sources(db, actor: dict[str, Any], resource_id: str) -> list[dict[str, Any]]:
    rows = db.execute(
        text(f"""
            WITH RECURSIVE tree AS ({ORG_TREE}),
            grants AS ({_EFFECTIVE_BUNDLE_ACTIONS})
            SELECT g.id, g.bundle_id AS "bundleId", g.source_type AS "type",
                   g.role_id AS "roleId", g.role_name AS "roleName",
                   b.name AS "bundleName", g.subject_type AS "subjectType",
                   COALESCE(g.subject_user_id, g.subject_org_id) AS "subjectId",
                   g.org_scope AS "orgScope", g.action_code AS "action",
                   g.granted_by AS "grantedBy"
            FROM grants g
            JOIN newplatform.auth_resource_bundle b ON b.id = g.bundle_id
            WHERE {_SUBJECT_MATCH}
              AND EXISTS (
                SELECT 1 FROM newplatform.auth_bundle_item i
                WHERE i.bundle_id = g.bundle_id
                  AND i.resource_id = :resource_id
                  AND i.status_cd = 'VALID'
              )
            ORDER BY g.created_at, g.id, g.bundle_id, g.action_code
        """),
        {'user': actor['userId'], 'orgs': list(actor.get('orgIds') or []), 'resource_id': resource_id},
    ).mappings().all()

    grouped: dict[str, dict[str, Any]] = {}
    for row in rows:
        key = f"{row['type']}:{row['id']}:{row['bundleId']}"
        source = grouped.get(key)
        if source is None:
            source = {k: v for k, v in row.items() if k != 'action'}
            source['actions'] = []
            grouped[key] = source
        action_code = row['action']
        if action_code and action_code not in source['actions']:
            source['actions'].append(action_code)
    return list(grouped.values())


def _permission_sources(db, actor: dict[str, Any], row: dict[str, Any], actions: list[str]) -> list[dict[str, Any]]:
    """对齐 Java AccessService.sources，返回某主体对单个资源的全部有效权限来源。"""
    resource_id = row['id']
    disabled = row.get('lifecycle_status') == 'DISABLED'
    if _is_api_key(actor):
        if 'USE' not in actions:
            return []
        return [
            {'type': 'API_KEY_BUNDLE', 'bundleId': bundle_id, 'actions': ['USE']}
            for bundle_id in _key_bundle_ids_for_resource(db, actor['apiKeyId'], resource_id)
        ]

    effective = [a for a in RESOURCE_ACTIONS if a != 'USE' or not disabled]
    sources: list[dict[str, Any]] = []
    if actor.get('platformAdmin'):
        sources.append({'type': 'PLATFORM_ROLE', 'label': '平台管理员', 'actions': list(effective)})
    if actor['userId'] == row.get('owner_principal_id'):
        sources.append({'type': 'CREATOR', 'label': '资源创建者', 'actions': list(effective)})
    for item in _matching_bundle_sources(db, actor, resource_id):
        filtered = [a for a in item['actions'] if a != 'USE' or not disabled]
        sources.append({**item, 'actions': filtered})
    return sources


def get_resource_access(engine, actor: dict[str, Any], resource_id: str) -> dict[str, Any]:
    """返回当前身份对指定资源的有效动作集合及全部授权来源（对齐 GET /api/resources/{id}/access）。"""
    from service.model_resources import current_actions

    with engine.connect() as db:
        row = directory_row(db, resource_id)
        if row is None:
            raise SessionError(404, 'NOT_FOUND', '指定资源不存在或当前身份无权访问')
        actions = current_actions(db, row, actor, resource_id)
        if not actions:
            raise SessionError(403, 'PERMISSION_DENIED', '没有资源访问权限')
        sources = _permission_sources(db, actor, row, actions)
    return {'resourceId': resource_id, 'actions': actions, 'sources': sources}


def _load_target_actor(engine, user_id: str) -> dict[str, Any]:
    """按当前数据库成员关系与角色装配目标用户身份，与 Java IdentityService.actor 对齐。"""
    with Session(engine) as session:
        return LocalSessionService(engine, 'simulated').actor(session, '', user_id=user_id)


def _accessible_resource_ids(db, actor: dict[str, Any], action: str) -> list[str]:
    if action not in RESOURCE_ACTIONS:
        return []
    disabled_clause = "AND r.lifecycle_status != 'DISABLED'" if action == 'USE' else ''
    if _is_api_key(actor):
        if action != 'USE':
            return []
        return list(
            db.execute(
                text(f"""
                    SELECT r.id FROM newplatform.asset_resource r
                    WHERE r.status_cd = 'VALID' {disabled_clause} AND r.published_version > 0
                      AND EXISTS (
                        SELECT 1 FROM newplatform.open_api_key k
                        JOIN newplatform.open_api_key_bundle kb ON kb.key_id = k.id AND kb.status_cd = 'VALID'
                        JOIN newplatform.auth_resource_bundle b ON b.id = kb.bundle_id AND b.status_cd = 'VALID'
                        JOIN newplatform.auth_bundle_item i ON i.bundle_id = b.id AND i.status_cd = 'VALID'
                        WHERE k.id = :key_id AND k.status_cd = 'VALID' AND k.enabled
                          AND k.revoked_at IS NULL AND (k.expires_at IS NULL OR k.expires_at > CURRENT_TIMESTAMP)
                          AND i.resource_id = r.id
                      )
                    ORDER BY r.created_at, r.id
                """),
                {'key_id': actor['apiKeyId']},
            ).scalars().all()
        )
    return list(
        db.execute(
            text(f"""
                WITH RECURSIVE tree AS ({ORG_TREE}),
                grants AS ({_EFFECTIVE_BUNDLE_ACTIONS})
                SELECT r.id FROM newplatform.asset_resource r
                WHERE r.status_cd = 'VALID' {disabled_clause}
                  AND (:admin OR r.owner_principal_id = :user OR EXISTS (
                    SELECT 1 FROM grants g
                    JOIN newplatform.auth_bundle_item i ON i.bundle_id = g.bundle_id AND i.status_cd = 'VALID'
                    WHERE i.resource_id = r.id AND g.action_code = :action AND {_SUBJECT_MATCH}
                  ))
                ORDER BY r.created_at, r.id
            """),
            {
                'admin': bool(actor.get('platformAdmin')),
                'user': actor['userId'],
                'orgs': list(actor.get('orgIds') or []),
                'action': action,
            },
        ).scalars().all()
    )


def get_user_access(engine, actor: dict[str, Any], target_user_id: str) -> dict[str, Any]:
    """组织授权页按管理范围查看目标人员有效资源及权限来源（对齐 GET /api/identity/users/{id}/access）。"""
    from service.model_resources import current_actions

    _require_human(actor)
    if not actor.get('platformAdmin') and 'AUTHORIZATION_ASSIGN' not in (actor.get('capabilities') or []):
        raise SessionError(403, 'PERMISSION_DENIED', '缺少平台功能资格：AUTHORIZATION_ASSIGN')

    with engine.connect() as db:
        if not manages(db, actor, 'USER', target_user_id):
            raise SessionError(403, 'PERMISSION_DENIED', '人员不在管理组织范围：' + target_user_id)

    target = _load_target_actor(engine, target_user_id)

    with engine.connect() as db:
        seen_ids: list[str] = []
        seen_set: set[str] = set()
        for action in RESOURCE_ACTIONS:
            for rid in _accessible_resource_ids(db, target, action):
                if rid not in seen_set:
                    seen_set.add(rid)
                    seen_ids.append(rid)

        if not actor.get('platformAdmin'):
            assignable = set(_accessible_resource_ids(db, actor, 'ASSIGN'))
            seen_ids = [rid for rid in seen_ids if rid in assignable]

        resources_out: list[dict[str, Any]] = []
        for rid in seen_ids:
            row = directory_row(db, rid)
            if row is None:
                continue
            actions = current_actions(db, row, target, rid)
            sources = _permission_sources(db, target, row, actions)
            resources_out.append({
                'id': rid,
                'name': row.get('draft_name') or '',
                'actions': actions,
                'sources': sources,
            })

    return {
        'userId': target_user_id,
        'resources': resources_out,
        'limitedToManageableResources': not bool(actor.get('platformAdmin')),
    }
