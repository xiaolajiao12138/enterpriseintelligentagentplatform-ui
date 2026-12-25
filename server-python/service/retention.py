from datetime import datetime, timedelta, timezone
from hashlib import md5, sha256
import json
from uuid import UUID, uuid4

from repository.audit_chain import append_operation_audit
from repository.retention import (
    domain_sources, find_archive, find_archive_content, find_policy,
    list_archives, save_archive_content, save_policy, upsert_archive,
)
from service.local_session import SessionError
from service.model_resources import invalid
from service.operations_usage import utc_iso

MAX_DAYS = 36500
FIELDS = ('sessionDays', 'fileDays', 'knowledgeDays', 'usageDays', 'auditDays')
DOMAINS = (('session', 'sessionDays'), ('file', 'fileDays'), ('knowledge', 'knowledgeDays'),
           ('usage', 'usageDays'), ('audit', 'auditDays'))


def name_uuid(value: str) -> str:
    digest = bytearray(md5(value.encode('utf-8')).digest())
    digest[6] = (digest[6] & 0x0F) | 0x30
    digest[8] = (digest[8] & 0x3F) | 0x80
    return str(UUID(bytes=bytes(digest)))


POLICY_ID = name_uuid('newplatform:retention:policy')


def require_admin(actor):
    if not actor or not actor.get('platformAdmin'):
        raise SessionError(403, 'PERMISSION_DENIED', '仅管理员可维护保留归档策略')


def validate_policy(body):
    if not isinstance(body, dict):
        invalid('五类保留天数必须完整填写')
    result = {}
    for key in FIELDS:
        value = body.get(key)
        if value is None or isinstance(value, bool) or not isinstance(value, int):
            invalid('五类保留天数必须完整填写')
        if not 0 <= value <= MAX_DAYS:
            invalid('保留天数须在0至36500之间')
        result[key] = value
    return result


def get_policy(engine, actor):
    require_admin(actor)
    row = find_policy(engine, POLICY_ID)
    if row is None:
        return {key: 0 for key in FIELDS}
    return {key: int(row[key]) for key in FIELDS}


def _audit(db, actor, action, target_type, target_id=''):
    op = {'schemaVersion': 1, 'outcome': 'SUCCEEDED', 'actorName': actor.get('displayName', ''),
          'target': {'type': target_type, 'id': target_id, 'recordVersion': None}}
    append_operation_audit(db, actor, action, op, {})


def update_policy(engine, actor, body):
    require_admin(actor)
    policy = validate_policy(body)
    save_policy(engine, POLICY_ID, actor['userId'], policy)
    with engine.begin() as db:
        _audit(db, actor, 'RETENTION_POLICY_SAVE', 'RETENTION_POLICY', '')
    return policy


def get_archives(engine, actor, page=None, size=None):
    require_admin(actor)
    paged = page is not None or size is not None
    page, size = 1 if page is None else page, (20 if size is None else size) if paged else None
    if paged and (page < 1 or not 1 <= size <= 100 or (page - 1) * size > 2147483647):
        invalid('页码须大于0，每页条数须在1到100之间')
    rows, total = list_archives(engine, page, size)
    items = [{
        'id': row['id'], 'domain': row['domain'], 'sourceKind': row['sourceKind'],
        'sourceId': row['sourceId'], 'sourceVersion': int(row['sourceVersion']),
        'ownerId': row['ownerId'], 'resourceId': row['resourceId'],
        'anchorAt': utc_iso(row['anchorAt']) if isinstance(row['anchorAt'], datetime) else '',
        'archivedAt': utc_iso(row['archivedAt']) if isinstance(row['archivedAt'], datetime) else '',
        'sha256': row['sha256'], 'path': row['path'], 'status': row['status'], 'errorCode': row['errorCode'],
    } for row in rows]
    return {'items': items, 'total': total, 'page': page, 'pageSize': size,
            'totalPages': (total + size - 1) // size} if paged else items


def trigger_archive(engine, actor):
    require_admin(actor)
    task_id = str(uuid4())
    with engine.begin() as db:
        _audit(db, actor, 'RETENTION_ARCHIVE_REQUESTED', 'RETENTION_ARCHIVE', task_id)
    policy = get_policy(engine, actor)
    started = datetime.now(timezone.utc)
    scanned = archived = existing = protected = not_due = failed = 0
    for domain, field in DOMAINS:
        days = policy[field]
        if days == 0:
            continue
        cutoff = started - timedelta(days=days)
        for source in domain_sources(engine, domain):
            scanned += 1
            if source['protected']:
                protected += 1
                continue
            anchor = source['anchor'] or source['updatedAt']
            if anchor > cutoff:
                not_due += 1
                continue
            archive_id = name_uuid(f"{domain}\x00{source['kind']}\x00{source['id']}\x00{source['version']}")
            path = f"archives/{domain}/{archive_id}.json"
            try:
                with engine.begin() as db:
                    prev = find_archive(db, archive_id)
                    if prev and prev['status'] == 'ARCHIVED':
                        blob = find_archive_content(db, prev['path'])
                        if blob is None or sha256(bytes(blob)).hexdigest() != prev['sha256']:
                            raise SessionError(500, 'ARCHIVE_INTEGRITY_FAILED', '归档正文或SHA-256核验失败')
                        existing += 1
                        continue
                    payload = json.dumps({'formatVersion': 2, 'domain': domain, 'source': {
                        'kind': source['kind'], 'id': source['id'], 'version': int(source['version']),
                        'ownerId': source['ownerId'], 'resourceId': source['resourceId'],
                    }}, sort_keys=True, ensure_ascii=False).encode('utf-8')
                    digest = sha256(payload).hexdigest()
                    meta = {
                        'id': archive_id, 'domain': domain, 'sourceKind': source['kind'],
                        'sourceId': source['id'], 'sourceVersion': int(source['version']),
                        'ownerId': source['ownerId'], 'resourceId': source['resourceId'],
                        'anchorAt': anchor, 'archivedAt': None, 'sha256': digest,
                        'path': path, 'status': 'STAGING', 'errorCode': '',
                    }
                    upsert_archive(db, meta)
                    save_archive_content(db, path, payload, digest)
                    meta['status'] = 'ARCHIVED'
                    meta['archivedAt'] = datetime.now(timezone.utc)
                    upsert_archive(db, meta)
                    archived += 1
            except Exception as exc:
                failed += 1
                code = exc.code if isinstance(exc, SessionError) else 'ARCHIVE_FAILED'
                with engine.begin() as db:
                    upsert_archive(db, {
                        'id': archive_id, 'domain': domain, 'sourceKind': source['kind'],
                        'sourceId': source['id'], 'sourceVersion': int(source['version']),
                        'ownerId': source['ownerId'], 'resourceId': source['resourceId'],
                        'anchorAt': anchor, 'archivedAt': None, 'sha256': '',
                        'path': path, 'status': 'FAILED', 'errorCode': code,
                    })
    status = 'PARTIAL_FAILED' if failed else ('DISABLED_OR_EMPTY' if scanned == 0 else 'COMPLETED')
    finished = datetime.now(timezone.utc)
    return {
        'id': task_id, 'status': status, 'scanned': scanned, 'archived': archived,
        'existing': existing, 'protectedRecords': protected, 'notDue': not_due,
        'failed': failed, 'startedAt': utc_iso(started), 'finishedAt': utc_iso(finished),
        'originalDataRetained': True,
    }
