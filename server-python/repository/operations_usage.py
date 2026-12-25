from sqlalchemy import text

from repository.organization_directory import SCOPE
from service.local_session import SessionError


RESOURCE = 'COALESCE(r.entry_resource_id,c.model_resource_id)'
PROJECTION = f"""SELECT c.id,c.call_id AS "callId",COALESCE(c.run_id,c.execution_ref) AS "runId",
 c.api_key_id AS "apiKeyId",c.request_id AS "requestId",c.principal_id AS "userId",{RESOURCE} AS "resourceId",
 c.model_resource_id AS "modelId",c.model_name AS "modelName",c.provider_model AS model,c.capability,
 c.model_version AS "modelVersion",c.price_version AS "priceVersion",c.accounting_status AS status,c.outcome,
 c.error_code AS "errorCode",c.started_at AS "startedAt",c.finished_at AS "finishedAt",c.duration_ms AS "durationMs",
 COALESCE(c.input_tokens,-1) AS "inputTokens",COALESCE(c.output_tokens,-1) AS "outputTokens",
 COALESCE(c.total_tokens,-1) AS "totalTokens",c.reserved_tokens AS "reservedTokens",
 c.token_bound_verified AS "tokenBoundVerified",c.token_enforcement AS "tokenEnforcement",
 ARRAY(SELECT o.org_id FROM newplatform.meter_call_org o WHERE o.call_id=c.id AND o.status_cd='VALID'
       ORDER BY o.ordinal,o.org_id) AS "orgIds" """
AGGREGATES = """count(*) AS calls,count(*) FILTER(WHERE c.outcome='SUCCEEDED') AS succeeded,
 count(*) FILTER(WHERE c.outcome='FAILED') AS failed,
 COALESCE(sum(GREATEST(c.total_tokens,0)),0) AS tokens,
 COALESCE(sum(GREATEST(c.reserved_tokens,0)),0) AS "reservedTokens" """


def usage_rows(engine, actor, params, page, size, *, overview=False):
    params = {**params, 'owner': '' if actor['platformAdmin'] else actor['userId'],
              'limit': size, 'offset': (page - 1) * size if size else 0}
    clauses = ["c.status_cd='VALID'"]
    for key, column in {'owner': 'c.principal_id', 'userId': 'c.principal_id',
                        'resourceId': RESOURCE, 'status': 'c.accounting_status'}.items():
        if params.get(key):
            clauses.append(f'{column}=:{key}')
    for key, comparison in (('from', '>='), ('to', '<')):
        if params.get(key):
            clauses.append(f'c.started_at {comparison} :{key}')
    if params.get('action') or params.get('module'):
        clauses.append('FALSE')
    if params.get('q'):
        clauses.append("""lower(concat_ws(' ',c.id,c.call_id,c.run_id,c.execution_ref,c.principal_id,
            c.model_resource_id,c.model_name,c.provider_model,c.capability,c.accounting_status,c.outcome,
            c.error_code,r.entry_resource_id)) LIKE '%' || lower(:q) || '%'""")
    prefix = ''
    with engine.connect().execution_options(isolation_level='REPEATABLE READ') as db:
        if org := params.get('orgId'):
            if not actor['platformAdmin'] and not db.execute(text(SCOPE + ' SELECT :org IN (SELECT id FROM scope)'),
                                                          {'roots': actor['orgIds'], 'org': org}).scalar_one():
                raise SessionError(403, 'PERMISSION_DENIED', '组织不在当前组织范围：' + org)
            prefix = SCOPE + ' '
            params['roots'] = [org]
            clauses.append("EXISTS (SELECT 1 FROM newplatform.meter_call_org o WHERE o.call_id=c.id "
                           "AND o.status_cd='VALID' AND o.org_id IN (SELECT id FROM scope))")
        source = (" FROM newplatform.meter_model_call c LEFT JOIN newplatform.runtime_run r "
                  "ON r.id=c.run_id AND r.status_cd='VALID' WHERE " + ' AND '.join(clauses))
        if overview:
            totals = db.execute(text(prefix + 'SELECT ' + AGGREGATES + """,
                count(*) FILTER(WHERE c.accounting_status='UNKNOWN') AS "unknownCalls",
                count(*) FILTER(WHERE c.price_version IS NOT NULL AND c.price_version!='UNCONFIGURED') AS priced
            """ + source), params).mappings().one()
            trend = db.execute(text(prefix + "SELECT to_char(c.started_at AT TIME ZONE 'UTC','YYYY-MM-DD') AS label,"
                                    + AGGREGATES + source + ' GROUP BY 1 ORDER BY 1'), params).mappings().all()
            ranking = db.execute(text(prefix + 'SELECT c.model_resource_id AS label,' + AGGREGATES + source
                                      + ' GROUP BY 1 ORDER BY tokens DESC,label LIMIT 20'), params).mappings().all()
            return totals, trend, ranking
        rows = db.execute(text(prefix + PROJECTION + source + ' ORDER BY c.started_at DESC,c.id DESC'
                               + (' LIMIT :limit OFFSET :offset' if size else '')), params).mappings().all()
        total = db.execute(text(prefix + 'SELECT count(*)' + source), params).scalar_one() if size else len(rows)
    return rows, total


TRACE_PROJECTION = """SELECT r.id,r.session_id AS "sessionId",r.owner_principal_id AS "userId",
 r.entry_resource_id AS "resourceId",r.run_status AS status,r.last_sequence AS sequence,
 r.accepted_at AS "acceptedAt",r.started_at AS "startedAt",r.finished_at AS "finishedAt",
 r.error_code AS "errorCode",r.updated_at AS "updatedAt",
 EXISTS (SELECT 1 FROM newplatform.meter_model_call c WHERE c.run_id=r.id AND c.status_cd='VALID') AS "hasUsage",
 ARRAY(SELECT o.org_id FROM newplatform.meter_model_call c JOIN newplatform.meter_call_org o ON o.call_id=c.id
       WHERE c.run_id=r.id AND c.status_cd='VALID' AND o.status_cd='VALID'
       GROUP BY o.org_id ORDER BY MIN(c.started_at),MIN(o.ordinal),o.org_id) AS "callOrgs",
 ARRAY(SELECT u.org_id FROM newplatform.iam_user_org u WHERE u.user_id=r.owner_principal_id AND u.status_cd='VALID'
       ORDER BY u.ordinal,u.org_id) AS "userOrgs" """


def trace_rows(engine, actor, params, page, size):
    params = {**params, 'owner': '' if actor['platformAdmin'] else actor['userId'],
              'limit': size, 'offset': (page - 1) * size if size else 0}
    clauses = ["r.status_cd='VALID'"]
    for key, column in {'owner': 'r.owner_principal_id', 'userId': 'r.owner_principal_id',
                        'resourceId': 'r.entry_resource_id', 'status': 'r.run_status'}.items():
        if params.get(key):
            clauses.append(f'{column}=:{key}')
    for key, comparison in (('from', '>='), ('to', '<')):
        if params.get(key):
            clauses.append(f'r.accepted_at {comparison} :{key}')
    if params.get('action') or params.get('module'):
        clauses.append('FALSE')
    if params.get('q'):
        clauses.append("""lower(concat_ws(' ',r.id,r.session_id,r.owner_principal_id,r.entry_resource_id,
            r.run_status,r.error_code)) LIKE '%' || lower(:q) || '%'""")
    prefix = ''
    with engine.connect().execution_options(isolation_level='REPEATABLE READ') as db:
        if org := params.get('orgId'):
            if not actor['platformAdmin'] and not db.execute(text(SCOPE + ' SELECT :org IN (SELECT id FROM scope)'),
                                                          {'roots': actor['orgIds'], 'org': org}).scalar_one():
                raise SessionError(403, 'PERMISSION_DENIED', '组织不在当前组织范围：' + org)
            prefix = SCOPE + ' '
            params['roots'] = [org]
            clauses.append("""(EXISTS (SELECT 1 FROM newplatform.meter_model_call c
                JOIN newplatform.meter_call_org o ON o.call_id=c.id
                WHERE c.run_id=r.id AND c.status_cd='VALID' AND o.status_cd='VALID'
                  AND o.org_id IN (SELECT id FROM scope))
                OR (NOT EXISTS (SELECT 1 FROM newplatform.meter_model_call c
                    WHERE c.run_id=r.id AND c.status_cd='VALID')
                AND EXISTS (SELECT 1 FROM newplatform.iam_user_org u
                    WHERE u.user_id=r.owner_principal_id AND u.status_cd='VALID'
                      AND u.org_id IN (SELECT id FROM scope))))""")
        source = ' FROM newplatform.runtime_run r WHERE ' + ' AND '.join(clauses)
        rows = db.execute(text(prefix + TRACE_PROJECTION + source + ' ORDER BY r.accepted_at DESC,r.id DESC'
                               + (' LIMIT :limit OFFSET :offset' if size else '')), params).mappings().all()
        total = db.execute(text(prefix + 'SELECT count(*)' + source), params).scalar_one() if size else len(rows)
    return rows, total
