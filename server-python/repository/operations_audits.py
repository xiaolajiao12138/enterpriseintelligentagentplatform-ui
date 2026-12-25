from sqlalchemy import text

from repository.bootstrap import lock
from repository.organization_directory import SCOPE
from service.local_session import SessionError


def audit_rows(engine, actor, params, page, size, *, mcp=False):
    params = {**params, 'owner': '' if actor['platformAdmin'] else actor['userId'],
              'limit': size, 'offset': (page - 1) * size if size else 0}
    clauses = ["a.status_cd='VALID'"]
    for key, column in {'identifier': 'id', 'owner': 'actor_ref', 'userId': 'actor_ref',
                        'resourceId': 'resource_ref', 'action': 'action_code', 'module': 'module'}.items():
        if params.get(key):
            clauses.append(f'a.{column}=:{key}')
    for key, comparison in (('from', '>='), ('to', '<')):
        if params.get(key):
            clauses.append(f'a.occurred_at {comparison} :{key}')
    if params.get('status'):
        clauses.append("""COALESCE(CASE WHEN a.details::jsonb #>> '{operation,schemaVersion}'='1'
              AND a.details::jsonb #>> '{operation,outcome}' IN ('SUCCEEDED','DENIED','FAILED')
              THEN a.details::jsonb #>> '{operation,outcome}' END,
            CASE WHEN a.action_code LIKE '%FAILED' THEN 'FAILED'
                 WHEN a.action_code LIKE '%SUCCEEDED' THEN 'SUCCEEDED' ELSE 'RECORDED' END)=:status""")
    if params.get('q'):
        clauses.append("""lower(concat_ws(chr(10),a.id,a.actor_ref,a.run_id,a.execution_ref,a.request_id,
            a.api_key_id,a.resource_ref,a.module,a.action_code,a.tool_name,a.error_code,a.error_type))
            LIKE '%' || lower(:q) || '%'""")
    if mcp:
        clauses.append("a.module='MCP' AND left(a.action_code,11)='CAPABILITY_'")
    prefix = ''
    with engine.connect() as db:
        if org := params.get('orgId'):
            if not actor['platformAdmin'] and not db.execute(text(SCOPE + ' SELECT :org IN (SELECT id FROM scope)'),
                                                          {'roots': actor['orgIds'], 'org': org}).scalar_one():
                raise SessionError(403, 'PERMISSION_DENIED', '组织不在当前组织范围：' + org)
            prefix = SCOPE + ' '
            params['roots'] = [org]
            clauses.append('EXISTS (SELECT 1 FROM newplatform.ops_audit_org o WHERE o.audit_id=a.id '
                           'AND o.org_id IN (SELECT id FROM scope))')
        source = ' FROM newplatform.ops_audit_event a WHERE ' + ' AND '.join(clauses)
        projection = """SELECT a.*, ARRAY(SELECT org_id FROM newplatform.ops_audit_org o
            WHERE o.audit_id=a.id ORDER BY ordinal,org_id) org_ids,
            CASE WHEN a.action_code='RESOURCE_PUBLISHED' THEN
              (SELECT CASE WHEN count(*)=1 THEN min(r.name) END FROM newplatform.asset_revision r
               WHERE r.resource_id=a.resource_ref AND r.revision_kind='PUBLISHED'
                 AND r.published_version::text=(a.details::jsonb->>'publishedVersion')) END published_name"""
        order = ' ORDER BY a.occurred_at DESC,a.id DESC'
        rows = db.execute(text(prefix + projection + source + order +
                               (' LIMIT :limit OFFSET :offset' if size else '')), params).mappings().all()
        total = db.execute(text(prefix + 'SELECT count(*)' + source), params).scalar_one() if size else len(rows)
    return rows, total


def audit_chain_snapshot(engine):
    with engine.begin() as db:
        lock(db, 'operations:audit-chain')
        head = db.execute(text("""SELECT sequence,hash,audit_event_id AS "recordId"
            FROM newplatform.ops_audit_chain_head WHERE id='global' AND status_cd='VALID'""")).mappings().one_or_none()
        rows = db.execute(text("""SELECT a.*, ARRAY(SELECT org_id FROM newplatform.ops_audit_org o
            WHERE o.audit_id=a.id ORDER BY ordinal,org_id) org_ids
            FROM newplatform.ops_audit_event a ORDER BY chain_sequence NULLS LAST,id""")).mappings().all()
    return rows, dict(head) if head is not None else {}
