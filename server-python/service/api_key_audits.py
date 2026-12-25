from datetime import datetime
import logging
import re
from uuid import uuid4

from sqlalchemy import text
from sqlalchemy.exc import SQLAlchemyError

from service.api_keys import manager
from service.model_resources import invalid
from repository.text_chat import instant


def record_text_model_call(engine, actor, run, revision, started, outcome, error_code):
    call = str(uuid4())
    finished = datetime.now(started.tzinfo)
    with engine.begin() as db:
        db.execute(text("""
            INSERT INTO newplatform.meter_model_call
                (id,call_id,principal_id,run_id,api_key_id,request_id,model_resource_id,model_revision_id,
                 model_version,model_name,provider_model,capability,accounting_status,outcome,started_at,
                 finished_at,duration_ms,reserved_tokens,token_bound_verified,token_enforcement,error_code,
                 created_at,updated_at)
            SELECT :call,:call,:owner,:run,:key,:request,r.resource_id,r.id,r.published_version,r.name,
                COALESCE(m.provider_model,''),'CHAT','UNKNOWN',:outcome,:started,:finished,:duration,0,FALSE,'ESTIMATED',
                :error,now(),now()
            FROM newplatform.asset_revision r JOIN newplatform.model_definition m ON m.revision_id=r.id
            WHERE r.id=:revision
        """), {'call': call, 'owner': actor['userId'], 'run': run, 'key': actor['apiKeyId'],
               'request': actor['requestId'], 'revision': revision, 'started': started,
               'finished': finished,
               'duration': int((finished - started).total_seconds() * 1000),
               'error': error_code, 'outcome': outcome})


CALL_COLUMNS = """c.id,c.call_id AS "callId",COALESCE(c.run_id,c.execution_ref) AS "runId",
 c.api_key_id AS "apiKeyId",c.request_id AS "requestId",c.model_resource_id AS "modelId",c.model_name AS "modelName",
 c.provider_model AS model,c.model_version AS "modelVersion",c.capability,c.accounting_status AS status,c.outcome,
 c.started_at AS "startedAt",c.finished_at AS "finishedAt",c.error_code AS "errorCode",
 c.input_tokens AS "inputTokens",c.output_tokens AS "outputTokens",c.total_tokens AS "totalTokens" """
TOTALS = """count(*) AS "modelCalls",count(*) FILTER(WHERE c.accounting_status='SETTLED') AS "settledModelCalls",
 count(*) FILTER(WHERE c.accounting_status='UNKNOWN') AS "unknownModelCalls",
 count(*) FILTER(WHERE c.accounting_status='RESERVED') AS "reservedModelCalls",
 COALESCE(sum(c.input_tokens) FILTER(WHERE c.accounting_status='SETTLED'),0) AS "inputTokens",
 COALESCE(sum(c.output_tokens) FILTER(WHERE c.accounting_status='SETTLED'),0) AS "outputTokens",
 COALESCE(sum(c.total_tokens) FILTER(WHERE c.accounting_status='SETTLED'),0) AS "totalTokens",
 count(*)=count(*) FILTER(WHERE c.accounting_status='SETTLED' AND c.input_tokens IS NOT NULL
    AND c.output_tokens IS NOT NULL AND c.total_tokens IS NOT NULL) AS "tokenTotalsKnown" """


def record_key_request(engine, identifier, request_id, trace_id, method, path, status, code, duration):
    path = re.sub(r'npk_[0-9a-f-]{36}\.[A-Za-z0-9_-]+', '[redacted]', path)
    outcome = 'DENIED' if status in (401, 403) else 'FAILED' if status >= 400 else 'SUCCESS'
    try:
        with engine.begin() as db:
            db.execute(text("""INSERT INTO newplatform.open_api_request
                (id,api_key_id,request_id,trace_id,http_method,request_path,http_status,error_code,outcome,
                 duration_ms,requested_at,created_at,updated_at)
                VALUES (:id,:key,:request,:trace,:method,:path,:status,NULLIF(:code,''),:outcome,:duration,now(),now(),now())
            """), {'id': str(uuid4()), 'key': identifier, 'request': request_id, 'trace': trace_id,
                   'method': method, 'path': path, 'status': status, 'code': code, 'outcome': outcome, 'duration': duration})
    except SQLAlchemyError as exc:
        logging.getLogger(__name__).warning('API Key调用审计写入失败 requestId=%s errorType=%s', request_id, type(exc).__name__)


def key_audits(engine, actor, filters, page, size):
    manager(actor)
    paged = page is not None or size is not None
    page, size = 1 if page is None else page, 20 if size is None else size
    if page < 1 or not 1 <= size <= 100 or (page - 1) * size > 2147483647:
        invalid('页码须大于0，每页条数须在1到100之间')
    params = {'size': size, 'offset': (page-1)*size}
    for field in ('from', 'to'):
        value = filters.get(field)
        try:
            parsed = datetime.fromisoformat(value.replace('Z', '+00:00')) if value else None
            if parsed is not None and parsed.tzinfo is None:
                raise ValueError()
        except ValueError:
            invalid(field + '需为ISO8601时间')
        params[field] = parsed
    if params['from'] and params['to'] and params['from'] >= params['to']:
        invalid('from必须早于to')
    status = filters.get('status', '')
    if status and status not in ('SUCCESS', 'FAILED', 'DENIED', 'CANCELLED') and not re.fullmatch(r'[1-5][0-9]{2}', status):
        invalid('status需为HTTP状态码或调用结果')
    params.update(key=filters.get('keyId', ''), method=filters.get('method', ''), request=filters.get('requestId', ''),
                  path=filters.get('interface') or filters.get('path') or filters.get('endpoint') or '',
                  model=filters.get('modelId') or filters.get('model') or '', q=filters.get('q', ''),
                  status=status, http=int(status) if status.isdecimal() else None)
    filtered = """WITH requests AS (
        SELECT r.*,COALESCE(k.name,r.api_key_id) key_name FROM newplatform.open_api_request r
        LEFT JOIN newplatform.open_api_key k ON k.id=r.api_key_id AND k.status_cd='VALID'
        WHERE r.status_cd='VALID' AND (:key='' OR r.api_key_id=:key) AND (:method='' OR r.http_method=:method)
          AND (:request='' OR r.request_id=:request) AND (:path='' OR strpos(lower(r.request_path),lower(:path))>0)
          AND (CAST(:from AS timestamptz) IS NULL OR r.requested_at>=:from)
          AND (CAST(:to AS timestamptz) IS NULL OR r.requested_at<:to)
          AND (:status='' OR r.outcome=:status OR r.http_status=CAST(:http AS integer))
          AND (:model='' OR EXISTS (SELECT 1 FROM newplatform.meter_model_call m WHERE m.api_key_id=r.api_key_id
            AND m.request_id=r.request_id AND m.status_cd='VALID'
            AND (:model=m.model_resource_id OR strpos(lower(m.model_name || ' ' || m.provider_model),lower(:model))>0)))
          AND (:q='' OR strpos(lower(r.request_id || ' ' || r.trace_id || ' ' || r.request_path || ' ' ||
            r.api_key_id || ' ' || COALESCE(k.name,'')),lower(:q))>0 OR EXISTS (
              SELECT 1 FROM newplatform.meter_model_call m WHERE m.api_key_id=r.api_key_id AND m.request_id=r.request_id
                AND m.status_cd='VALID' AND strpos(lower(m.model_resource_id || ' ' || m.model_name || ' ' ||
                  m.provider_model),lower(:q))>0))
    ) """
    call_filter = """FROM newplatform.meter_model_call c WHERE c.status_cd='VALID' AND EXISTS (
        SELECT 1 FROM requests r WHERE r.api_key_id=c.api_key_id AND r.request_id=c.request_id)"""
    with engine.connect() as db:
        request_stats = db.execute(text(filtered + """SELECT count(*) requests,
            count(*) FILTER(WHERE outcome='SUCCESS') succeeded,count(*) FILTER(WHERE outcome='FAILED') failed,
            count(*) FILTER(WHERE outcome='DENIED') denied FROM requests"""), params).mappings().one()
        usage = db.execute(text(filtered + ' SELECT ' + TOTALS + call_filter), params).mappings().one()
        models = [dict(row) for row in db.execute(text(filtered + """ SELECT c.model_resource_id AS "modelId",
            min(c.model_name) AS "modelName",min(c.provider_model) model,c.model_version AS "modelVersion","""
            + TOTALS + call_filter + ' GROUP BY c.model_resource_id,c.model_version ORDER BY c.model_resource_id,c.model_version'),
            params).mappings()]
        for model in models:
            for old, new in (('modelCalls', 'calls'), ('settledModelCalls', 'settledCalls'),
                             ('unknownModelCalls', 'unknownCalls'), ('reservedModelCalls', 'reservedCalls')):
                model[new] = model.pop(old)
        rows = db.execute(text(filtered + f"""
            SELECT r.*,COALESCE((SELECT jsonb_agg(to_jsonb(u)) FROM (
                SELECT {CALL_COLUMNS} FROM newplatform.meter_model_call c WHERE c.api_key_id=r.api_key_id
                  AND c.request_id=r.request_id AND c.status_cd='VALID' ORDER BY c.started_at,c.id
            ) u),'[]') calls,
            COALESCE((SELECT jsonb_agg(jsonb_strip_nulls(jsonb_build_object('id',v.id,'resourceId',v.entry_resource_id,'status',v.run_status,
                    'acceptedAt',v.accepted_at,'startedAt',v.started_at,'finishedAt',v.finished_at,'errorCode',v.error_code,
                    'apiKeyId',v.api_key_id,'requestId',v.request_id)) ORDER BY v.accepted_at,v.id)
                FROM newplatform.runtime_run v WHERE v.api_key_id=r.api_key_id AND v.request_id=r.request_id
                  AND v.status_cd='VALID'),'[]') runs
            FROM requests r ORDER BY r.requested_at DESC,r.id
        """ + (' LIMIT :size OFFSET :offset' if paged else '')), params).mappings()
        items = [{'id': row['id'], 'keyId': row['api_key_id'], 'keyName': row['key_name'], 'requestId': row['request_id'],
                  'traceId': row['trace_id'], 'method': row['http_method'], 'path': row['request_path'],
                  'status': row['http_status'], 'errorCode': row['error_code'] or '', 'durationMs': row['duration_ms'],
                  'timestamp': instant(row['requested_at']), 'outcome': row['outcome'], 'runs': row['runs'],
                  'modelUsage': [{key: value for key, value in call.items() if value is not None or key not in
                                  ('runId','outcome','errorCode','finishedAt')} for call in row['calls']]} for row in rows]
    result = {'items': items, 'summary': {**usage, **request_stats}, 'models': models}
    if paged:
        count = request_stats['requests']
        result.update(total=count, page=page, pageSize=size, totalPages=(count + size - 1)//size)
    return result

