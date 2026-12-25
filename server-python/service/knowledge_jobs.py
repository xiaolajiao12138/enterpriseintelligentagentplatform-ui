from datetime import datetime, timezone
import json
from uuid import uuid4

from sqlalchemy import text

from repository.bootstrap import lock
from repository.knowledge_documents import current_document, enqueue_job
from repository.model_resources import directory_row, snapshots
from service.local_session import SessionError
from service.model_resources import invalid, require


def job_view(row):
    def timestamp(key):
        return row[f'source_{key}_at_text'] or (
            row['source_created_at' if key == 'created' else 'updated_stage_at'] or row['created_at']).isoformat()

    return {'id': row['id'], 'resourceId': row['knowledge_resource_id'],
            'documentId': row['source_document_id'] or row['document_id'], 'ownerId': row['owner_principal_id'],
            'kind': row['operation'], 'status': row['job_status'], 'stage': row['stage'] or '',
            'attempts': row['attempts'], 'errorCode': row['error_code'] or '', 'error': row['error_message'] or '',
            'createdAt': timestamp('created'), 'updatedAt': timestamp('updated')}


def list_jobs(engine, actor, resource, page, size, q, kind, status):
    paged = page is not None or size is not None
    page = 1 if page is None else page
    size = 20 if size is None else size
    offset = (page - 1) * size
    if page < 1 or not 1 <= size <= 100 or offset > 2147483647:
        invalid('页码须大于0，每页条数须在1到100之间')
    params = {'scope': resource if resource.strip() else actor['userId'], 'q': q, 'kind': kind,
              'status': status, 'size': size, 'offset': offset}
    scope = 'knowledge_resource_id' if resource.strip() else 'owner_principal_id'
    where = f"""FROM newplatform.kb_job WHERE {scope}=:scope AND status_cd='VALID'
        AND (:kind='' OR operation=:kind) AND (:status='' OR job_status=:status)
        AND (:q='' OR strpos(lower(id || ' ' || COALESCE(source_document_id,'') || ' ' || operation
             || ' ' || COALESCE(stage,'') || ' ' || COALESCE(error_message,'')),lower(:q))>0)"""
    with engine.connect() as db:
        if resource.strip():
            require(db, directory_row(db, resource), actor, resource, 'VIEW')
        order = 'created_at DESC,id LIMIT :size OFFSET :offset' if paged else 'created_at,id'
        items = [job_view(row) for row in db.execute(text(f'SELECT * {where} ORDER BY {order}'), params).mappings()]
        if not paged:
            return items
        total = db.execute(text('SELECT count(*) ' + where), params).scalar_one()
        return {'items': items, 'total': total, 'page': page, 'pageSize': size, 'totalPages': (total + size - 1) // size}


def retry_job(engine, actor, *, resource=None, document=None, job=None, project_authorizer=None, project_scope=None):
    from service.directory_management import audit
    from service.docling_parser import check_docling_retry_state
    from service.knowledge_runtime import preserve_previous_index_in_db, validate_knowledge_policy_access

    action = 'KNOWLEDGE_JOB_RETRY_REQUESTED' if job else 'KNOWLEDGE_DOCUMENT_RETRY_REQUESTED'
    target = 'KNOWLEDGE_JOB' if job else 'KNOWLEDGE_DOCUMENT'
    try:
        with engine.begin() as db:
            old = None
            if job:
                old = db.execute(text("SELECT * FROM newplatform.kb_job WHERE id=:id AND status_cd='VALID'"),
                                 {'id': job}).mappings().first()
                if old is None:
                    raise SessionError(404, 'NOT_FOUND', '记录不存在或已删除')
                resource, document = old['knowledge_resource_id'], old['document_id']
            row = directory_row(db, resource)
            require(db, row, actor, resource, 'EDIT')
            if row['resource_type'] != 'KNOWLEDGE':
                invalid('资源类型不是KNOWLEDGE')
            validate_knowledge_policy_access(
                db,
                actor,
                snapshots(db, [row['draft_id']])[row['draft_id']]['config'],
                project_authorizer=project_authorizer,
                project_scope=project_scope,
            )
            lock(db, 'knowledge-document:' + document)
            if old is not None and old['operation'] == 'DELETE_INDEX':
                state = db.execute(text("SELECT job_status FROM newplatform.kb_job WHERE id=:id"),
                                   {'id': job}).scalar_one()
                if state in ('QUEUED', 'RUNNING'):
                    raise SessionError(409, 'CONFLICT', '任务正在处理')
                saved = db.execute(text("""
                    UPDATE newplatform.kb_job SET job_status='QUEUED',stage='QUEUED',error_code=NULL,error_message=NULL,
                      row_version=row_version+1,updated_at=now(),updated_stage_at=now(),source_updated_at_text=NULL
                    WHERE id=:id RETURNING *
                """), {'id': job}).mappings().one()
                next_details = {}
            else:
                doc = current_document(db, document)
                if doc is None:
                    raise SessionError(404, 'NOT_FOUND', '记录不存在或已删除')
                if doc['knowledge_resource_id'] != resource:
                    raise SessionError(404, 'NO_DATA', '知识空间中不存在该文档')
                if doc['document_status'] in ('QUEUED', 'RUNNING'):
                    raise SessionError(409, 'CONFLICT', '文档正在处理，不能重复启动')
                old_job_id = doc.get('latest_job_id')
                next_details = {}
                if old_job_id:
                    raw_opts = db.execute(
                        text("SELECT operation_options_json FROM newplatform.kb_job WHERE id=:id AND status_cd='VALID'"),
                        {'id': old_job_id},
                    ).scalar()
                    if raw_opts:
                        parsed_opts = json.loads(raw_opts)
                        pstate = parsed_opts.get('parser') if isinstance(parsed_opts, dict) else None
                        if isinstance(pstate, dict):
                            next_details = check_docling_retry_state(pstate)
                preserve_previous_index_in_db(db, document)
                values = {'id': document, 'resource': resource, 'job': str(uuid4()), 'owner': actor['userId'],
                          'file': doc['file_id'], 'created': datetime.now(timezone.utc).isoformat().replace('+00:00', 'Z')}
                enqueue_job(db, values, 'INDEX', next_details)
                db.execute(text("""
                    UPDATE newplatform.kb_document SET document_status='QUEUED',latest_job_id=:job,error_code=NULL,
                        error_message=NULL,current_index_active=FALSE,row_version=row_version+1,updated_at=now() WHERE id=:id
                """), values)
                saved = db.execute(text('SELECT * FROM newplatform.kb_job WHERE id=:job'), values).mappings().one()
            result = {**job_view(saved), 'details': next_details}
    except SessionError as exc:
        audit(engine, actor, action, (target, None, None), exc)
        raise
    audit(engine, actor, action, (target, job or document, None), None)
    return result


def knowledge_search(engine, actor, resource_id, body, search, *, project_authorizer=None):
    from service.directory_management import audit
    from service.knowledge_runtime import validate_knowledge_policy_access

    query, limit = body.get('query'), body.get('topK')
    limit = 8 if limit is None else limit
    try:
        if not isinstance(query, str) or not query.strip() or type(limit) is not int or not 1 <= limit <= 50:
            invalid('请求字段或格式不合法')
        with engine.connect() as db:
            row = directory_row(db, resource_id)
            require(db, row, actor, resource_id, 'USE')
            if row['resource_type'] != 'KNOWLEDGE':
                invalid('资源类型不是KNOWLEDGE')
            if not row['published_revision_id']:
                raise SessionError(409, 'RESOURCE_NOT_PUBLISHED', '知识库尚未发布')
            pub_snap = snapshots(db, [row['published_revision_id']])[row['published_revision_id']]
            validate_knowledge_policy_access(
                db,
                actor,
                pub_snap['config'],
                project_authorizer=project_authorizer,
                check_policy_resource=False,
            )
        if search is None:
            raise SessionError(503, 'INDEX_BACKEND_UNAVAILABLE', '知识库检索服务未配置')
        result = search(engine, actor, resource_id, query, limit)
    except SessionError as exc:
        audit(engine, actor, 'KNOWLEDGE_SEARCHED', ('KNOWLEDGE', None, None), exc)
        raise
    audit(engine, actor, 'KNOWLEDGE_SEARCHED', ('KNOWLEDGE', resource_id, None), None)
    return result
