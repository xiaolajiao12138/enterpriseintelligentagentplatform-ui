import json
from hashlib import md5
from uuid import UUID, uuid4

from sqlalchemy import text

from repository.bootstrap import lock
from service.local_session import SessionError


TERMINAL = {'COMPLETED', 'FAILED', 'CANCELLED', 'INTERRUPTED'}
INTERNAL_RESULT_KEYS = {'_pythonTextChat', '_knowledgeContext', '_thinkingEnabled'}


def instant(value):
    return value.isoformat().replace('+00:00', 'Z') if value else ''


def owned(db, table, identifier, actor):
    row = db.execute(text(f"SELECT * FROM newplatform.{table} WHERE id=:id AND status_cd='VALID'"),
                     {'id': identifier}).mappings().first()
    if row is None:
        raise SessionError(404, 'NOT_FOUND', '记录不存在或已删除')
    if row['owner_principal_id'] != actor['userId']:
        raise SessionError(403, 'PERMISSION_DENIED', '无权读取其他用户的个人内容')
    return row


def run_view(row):
    raw_result = json.loads(row['result_data'] or '{}')
    knowledge_ctx = raw_result.get('_knowledgeContext') if isinstance(raw_result, dict) else None
    view = {'id': row['id'], 'sessionId': row['session_id'], 'resourceId': row['entry_resource_id'],
            'status': row['run_status'], 'sequence': row['last_sequence'], 'executionMode': row['execution_mode'],
            'acceptedAt': instant(row['accepted_at']), 'startedAt': instant(row['started_at']),
            'finishedAt': instant(row['finished_at']), 'updatedAt': instant(row['business_updated_at']),
            'errorCode': row['error_code'] or '', 'cancelRequested': row['cancel_requested'],
            'input': row['input_text'], 'attachmentIds': [], 'waitingInteractions': [],
            'result': {key: value for key, value in raw_result.items()
                       if key not in INTERNAL_RESULT_KEYS}}
    if isinstance(knowledge_ctx, dict) and str(knowledge_ctx.get('projectId') or '').strip():
        view['projectId'] = str(knowledge_ctx.get('projectId') or '').strip()
        view['projectKnowledgeResourceId'] = str(knowledge_ctx.get('resourceId') or '').strip()
    return view


def session_view(row):
    return {'id': row['id'], 'title': row['title'], 'agentId': row['entry_resource_id'] or '',
            'createdAt': instant(row['opened_at'] or row['created_at']), 'pinned': row['pinned']}


def append_event(db, row, kind, payload):
    seq = row['last_sequence'] + 1
    db.execute(text("""
        INSERT INTO newplatform.runtime_event
          (id,owner_principal_id,run_id,session_id,sequence,event_type,occurred_at,event_data,created_at,updated_at)
        VALUES (:event,:owner,:run,:session,:seq,:kind,clock_timestamp(),:payload,now(),now())
    """), {'event': f"{row['id']}:{seq}", 'owner': row['owner_principal_id'], 'run': row['id'],
           'session': row['session_id'], 'seq': seq, 'kind': kind, 'payload': json.dumps(payload, ensure_ascii=False)})
    db.execute(text("""UPDATE newplatform.runtime_run SET last_sequence=:seq,business_updated_at=clock_timestamp(),
        updated_at=now(),row_version=row_version+1 WHERE id=:run"""), {'seq': seq, 'run': row['id']})


def store_message(db, row, role, content):
    db.execute(text("""
        INSERT INTO newplatform.chat_message
          (id,owner_principal_id,session_id,run_id,role,content,sent_at,created_at,updated_at)
        VALUES (:id,:owner,:session,:run,:role,:content,clock_timestamp(),now(),now())
    """), {'id': str(uuid4()), 'owner': row['owner_principal_id'], 'session': row['session_id'],
           'run': row['id'], 'role': role, 'content': content})


def run_change(engine, actor, identifier, kind, payload=None, *, node=None, expired_interaction=None):
    with engine.begin() as db:
        lock(db, 'runtime:run:' + identifier)
        row = owned(db, 'runtime_run', identifier, actor)
        if row['run_status'] in TERMINAL:
            return None if expired_interaction else run_view(row)
        if expired_interaction:
            timed_out = db.execute(text("""
                UPDATE newplatform.runtime_interaction SET interaction_status='TIMEOUT',
                   row_version=row_version+1,updated_at=now()
                WHERE id=:interaction AND run_id=:run AND status_cd='VALID'
                  AND interaction_status='WAITING' AND expires_at<=clock_timestamp()
                RETURNING id
            """), {'interaction': expired_interaction, 'run': identifier}).scalar()
            if not timed_out:
                return None
            db.execute(text("""
                UPDATE newplatform.runtime_interaction SET interaction_status='TIMEOUT',
                    row_version=row_version+1,updated_at=now()
                WHERE run_id=:run AND status_cd='VALID' AND interaction_kind='WORKFLOW'
                  AND interaction_status='WAITING' AND expires_at<=clock_timestamp()
            """), {'run': identifier})
        if node is not None:
            revision, node_type, state = node
            db.execute(text("""
                INSERT INTO newplatform.runtime_node_run
                  (run_id,node_id,workflow_revision_id,node_type,node_status,input_data,output_data,
                   error_code,error_type,started_at,finished_at,created_at,updated_at)
                VALUES (:run,:node,:revision,:type,:status,:input,:output,:code,:error_type,
                        CASE WHEN CAST(:status AS varchar) IN ('RUNNING','WAITING_INPUT') THEN now() END,
                        CASE WHEN CAST(:status AS varchar) NOT IN ('RUNNING','WAITING_INPUT') THEN now() END,now(),now())
                ON CONFLICT (run_id,node_id) DO UPDATE SET node_status=excluded.node_status,
                  output_data=excluded.output_data,error_code=excluded.error_code,error_type=excluded.error_type,
                  finished_at=excluded.finished_at,updated_at=now(),row_version=runtime_node_run.row_version+1
            """), {'run': identifier, 'node': payload['nodeId'], 'revision': revision, 'type': node_type,
                   'status': state['status'], 'input': json.dumps(state['input'], ensure_ascii=False) if 'input' in state else None,
                   'output': json.dumps(state['output'], ensure_ascii=False) if 'output' in state else None,
                   'code': state.get('errorCode'), 'error_type': state.get('errorType')})
        if kind == 'interaction.required':
            node_id = payload['nodeId']
            interaction = str(UUID(bytes=md5(json.dumps([identifier, node_id], ensure_ascii=False,
                                                       separators=(',', ':')).encode()).digest(), version=3))
            params = {'id': interaction, 'run': identifier, 'owner': row['owner_principal_id'], 'node': node_id,
                      'prompt': payload.get('prompt'), 'timeout': payload.get('timeoutSeconds')}
            for key in ('fields', 'inputSchema', 'formSchema', 'resultSchema'):
                params[key] = json.dumps(payload[key], ensure_ascii=False) if key in payload else None
            saved = db.execute(text("""
                INSERT INTO newplatform.runtime_interaction
                    (id,run_id,owner_principal_id,node_id,interaction_status,prompt_text,timeout_seconds,expires_at,
                     input_fields,input_schema,form_schema,result_schema,requested_at,created_at,updated_at)
                VALUES (:id,:run,:owner,:node,'WAITING',:prompt,:timeout,
                    CASE WHEN CAST(:timeout AS bigint)>0 THEN now()+make_interval(secs=>CAST(:timeout AS double precision)) END,
                    :fields,:inputSchema,:formSchema,:resultSchema,now(),now(),now())
                RETURNING requested_at,expires_at
            """), params).one()

            payload = {**payload, 'id': interaction, 'interactionId': interaction, 'runId': identifier,
                       'status': 'WAITING', 'createdAt': instant(saved.requested_at)}
            payload.setdefault('prompt', '请补充流程所需输入')
            if saved.expires_at is not None:
                payload['expiresAt'] = instant(saved.expires_at)
        if kind == 'workflow.waiting':
            pending = db.execute(text("""
                SELECT EXISTS(SELECT 1 FROM newplatform.runtime_node_run n
                    JOIN newplatform.runtime_interaction i ON i.run_id=n.run_id AND i.node_id=n.node_id
                    WHERE n.run_id=:id AND n.node_status='PENDING' AND i.interaction_status='RESPONDED'
                      AND n.status_cd='VALID' AND i.status_cd='VALID')
            """), {'id': identifier}).scalar_one()
            if not pending:
                db.execute(text("""UPDATE newplatform.runtime_run SET run_status='WAITING_INPUT',
                    row_version=row_version+1,updated_at=now() WHERE id=:id"""), {'id': identifier})
            return run_view(owned(db, 'runtime_run', identifier, actor))
        if kind == 'run.started':
            db.execute(text("UPDATE newplatform.runtime_run SET run_status='RUNNING',started_at=COALESCE(started_at,now()) WHERE id=:id"),
                       {'id': identifier})
        if kind in ('run.completed', 'run.failed', 'run.cancelled', 'run.interrupted'):
            if kind != 'run.completed':
                partial = db.execute(text("""SELECT COALESCE(string_agg(CAST(event_data AS json)->>'delta','' ORDER BY sequence),'')
                  FROM newplatform.runtime_event WHERE run_id=:id AND event_type='message.delta' AND status_cd='VALID'
                """), {'id': identifier}).scalar_one()
                payload = {**payload, 'result': {'text': partial} if partial else {}}
            status = payload['status']
            result = payload['result']
            if status != 'COMPLETED':
                db.execute(text("""UPDATE newplatform.runtime_node_run
                  SET node_status=:status,finished_at=clock_timestamp(),updated_at=now(),row_version=row_version+1
                  WHERE run_id=:id AND node_status='RUNNING' AND status_cd='VALID'
                """), {'id': identifier, 'status': 'INTERRUPTED' if status == 'FAILED' else status})
            answer = result.get('text', json.dumps(result, ensure_ascii=False) if status == 'COMPLETED' else '')
            store_message(db, row, 'assistant', answer)
            existing_meta = {
                key: value
                for key, value in json.loads(row['result_data'] or '{}').items()
                if key in INTERNAL_RESULT_KEYS
            }
            stored_result = {**existing_meta, **(result if isinstance(result, dict) else {})}
            db.execute(text("""UPDATE newplatform.runtime_run SET run_status=:status,result_data=:result,
                  error_code=NULLIF(:code,''),finished_at=now(),cancel_requested=:cancel WHERE id=:id
            """), {'id': identifier, 'status': status, 'result': json.dumps(stored_result, ensure_ascii=False),
                   'code': payload['code'], 'cancel': status == 'CANCELLED'})
        append_event(db, row, kind, payload)
        return run_view(owned(db, 'runtime_run', identifier, actor))


def read_events(engine, actor, identifier, after):
    with engine.connect() as db:
        row = owned(db, 'runtime_run', identifier, actor)
        events = db.execute(text("""
            SELECT id,sequence,event_type,occurred_at,event_data FROM newplatform.runtime_event
            WHERE run_id=:id AND status_cd='VALID' AND sequence>:after AND sequence<=:last
            ORDER BY sequence LIMIT 100
        """), {'id': identifier, 'after': after, 'last': row['last_sequence']}).all()
        return [{'eventId': event.id, 'runId': identifier, 'sessionId': row['session_id'],
                 'sequence': event.sequence, 'type': event.event_type, 'timestamp': instant(event.occurred_at),
                 'payload': json.loads(event.event_data)} for event in events], row['run_status'] in TERMINAL, row['last_sequence']





def node_states(db, ids):
    if not ids:
        return {}
    states = {}
    for row in db.execute(text("""
        SELECT run_id,node_id,node_status,input_data,output_data,started_at,finished_at,error_code,error_type
        FROM newplatform.runtime_node_run WHERE run_id=ANY(:ids) AND status_cd='VALID'
        ORDER BY started_at,node_id
    """), {'ids': ids}).mappings():
        data = {'status': row['node_status']}
        for key in ('input', 'output'):
            raw = row[key + '_data']
            if raw is not None:
                data[key] = json.loads(raw)
        for public, stored in (('startedAt', 'started_at'), ('finishedAt', 'finished_at'),
                               ('errorCode', 'error_code'), ('errorType', 'error_type')):
            if row[stored] is not None:
                data[public] = instant(row[stored]) if public.endswith('At') else row[stored]
        states.setdefault(row['run_id'], {})[row['node_id']] = data
    return states




def waiting_interactions(db, run_ids):
    if not run_ids:
        return {}
    rows = db.execute(text("""
        SELECT i.id,i.run_id FROM newplatform.runtime_interaction i JOIN newplatform.runtime_run r ON r.id=i.run_id
        WHERE i.run_id=ANY(:ids) AND i.status_cd='VALID' AND i.interaction_status='WAITING'
          AND r.run_status NOT IN ('COMPLETED','FAILED','CANCELLED','INTERRUPTED')
        ORDER BY i.created_at,i.id
    """), {'ids': run_ids}).all()
    waiting = {}
    for row in rows:
        waiting.setdefault(row.run_id, []).append(row.id)
    return waiting



def expire_workflow_interactions(engine):
    with engine.connect() as db:
        candidates = db.execute(text("""
            SELECT i.id,i.run_id,r.owner_principal_id
            FROM newplatform.runtime_interaction i JOIN newplatform.runtime_run r ON r.id=i.run_id
            WHERE i.status_cd='VALID' AND i.interaction_kind='WORKFLOW' AND i.interaction_status='WAITING'
              AND i.expires_at<=clock_timestamp() AND r.status_cd='VALID'
              AND r.run_status NOT IN ('COMPLETED','FAILED','CANCELLED','INTERRUPTED')
              AND CAST(r.result_data AS json)->>'_pythonTextChat'='true'
            ORDER BY i.expires_at,i.id LIMIT 100
        """)).all()
    count = 0
    for item in candidates:
        finished = run_change(engine, {'userId': item.owner_principal_id}, item.run_id, 'run.failed',
                              {'status': 'FAILED', 'code': 'INTERACTION_TIMEOUT'}, expired_interaction=item.id)
        count += finished is not None
    return count



