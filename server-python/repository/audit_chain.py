from datetime import datetime, timezone
from hashlib import sha256
import json
from uuid import uuid4

from sqlalchemy import text

from repository.bootstrap import lock


def canonical(value):
    """Java AuditChainService v1 canonical format, including UTF-16 string lengths."""
    if value is None:
        return 'null;'
    if isinstance(value, bool):
        return 'true;' if value else 'false;'
    if isinstance(value, int):
        return f'n{value};'
    if isinstance(value, str):
        return f's{len(value.encode("utf-16-le")) // 2}:{value}'
    if isinstance(value, list):
        return '[' + ''.join(map(canonical, value)) + ']'
    if isinstance(value, dict):
        return '{' + ''.join(canonical(key) + canonical(value[key])
                             for key in sorted(value, key=lambda item: item.encode('utf-16-be'))) + '}'
    raise TypeError(type(value).__name__)


def append_role_audit(db, actor, action, operation, details):
    append_operation_audit(db, actor, action, operation, details)


def append_operation_audit(db, actor, action, operation, details):
    lock(db, 'operations:audit-chain')
    head = db.execute(text("SELECT sequence,hash FROM newplatform.ops_audit_chain_head WHERE id='global' AND status_cd='VALID'")).one_or_none()
    if head is None and db.execute(text('SELECT EXISTS(SELECT 1 FROM newplatform.ops_audit_event WHERE chain_sequence IS NOT NULL)')).scalar_one():
        raise ValueError('审计链头缺失')
    sequence, previous = (head.sequence + 1, head.hash) if head else (1, 'GENESIS')
    event_id = str(uuid4())
    timestamp = datetime.now(timezone.utc).isoformat().replace('+00:00', 'Z')
    target = operation['target']
    details = {'operation': operation, 'resourceType': target['type'], **details}
    if target['recordVersion'] is not None:
        details['version'] = target['recordVersion']
    body = {'id': event_id, 'userId': actor['userId'], 'orgIds': actor['orgIds'], 'runId': '',
            'resourceId': target['id'] or '', 'apiKeyId': actor['apiKeyId'],
            'requestId': actor['requestId'], 'module': target['type'], 'action': action,
            'timestamp': timestamp, 'details': details}
    digest = sha256(canonical([sequence, previous, body]).encode()).hexdigest()
    db.execute(text('''INSERT INTO newplatform.ops_audit_event
        (id,actor_ref,resource_ref,api_key_id,request_id,module,action_code,occurred_at,details,error_code,
        body_field_mask,chain_sequence,previous_hash,event_hash,hash_format_version,hash_body_json,created_at,updated_at)
        VALUES (:id,:userId,:resourceId,NULLIF(:apiKeyId,''),NULLIF(:requestId,''),:module,:action,
        CAST(:timestamp AS timestamptz),:details_json,:error_code,2047,:sequence,:previous,:digest,1,:body_json,
        CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)'''), {**body, 'details_json': json.dumps(details, ensure_ascii=False),
        'sequence': sequence, 'previous': previous, 'digest': digest, 'body_json': json.dumps(body, ensure_ascii=False),
        'error_code': details.get('errorCode')})
    for ordinal, org_id in enumerate(actor['orgIds']):
        db.execute(text('''INSERT INTO newplatform.ops_audit_org (audit_id,org_id,ordinal,created_at,updated_at)
            VALUES (:id,:org,:ordinal,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)'''),
            {'id': event_id, 'org': org_id, 'ordinal': ordinal})
    result = db.execute(text('''INSERT INTO newplatform.ops_audit_chain_head (id,sequence,hash,audit_event_id,created_at,updated_at)
        VALUES ('global',:sequence,:digest,:id,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
        ON CONFLICT (id) DO UPDATE SET sequence=EXCLUDED.sequence,hash=EXCLUDED.hash,
        audit_event_id=EXCLUDED.audit_event_id,row_version=ops_audit_chain_head.row_version+1,updated_at=CURRENT_TIMESTAMP
        WHERE ops_audit_chain_head.status_cd='VALID' '''),
        {'sequence': sequence, 'digest': digest, 'id': event_id})
    if result.rowcount != 1:
        raise ValueError('审计链头不可更新')
