import json

from sqlalchemy import text

from repository.knowledge_documents import read_documents
from repository.model_resources import directory_row, snapshots
from service.knowledge_configuration import require_plain_knowledge
from service.local_session import SessionError
from service.model_resources import invalid, require


PUBLIC_FIELDS = ('id', 'resourceId', 'name', 'sourceVersion', 'status', 'jobId',
                 'embeddingModelId', 'chunkCount', 'errorCode', 'error')


def document_view(row):
    result = {key: row[key] for key in PUBLIC_FIELDS}
    file_id = row['fileId']
    if file_id is not None:
        result['fileId'] = file_id
    created = row['source_created_at']
    result['createdAt'] = row['source_created_at_text'] or (created.isoformat().replace('+00:00', 'Z') if created else '')
    result['downloadUrl'] = '/api/files/' + (file_id or '') + '/download'
    if row.get('generation_id'):
        result['activeGeneration'] = row['original_generation_id']
        if row['embedding_model_version'] is not None:
            result['embeddingModelVersion'] = row['embedding_model_version']
    if row.get('document_index_settings_present'):
        settings = json.loads(row['parser_options_json'] or '{}')
        for key, column in (('chunkSize', 'chunk_size'), ('chunkOverlap', 'chunk_overlap'),
                            ('chunkStrategy', 'chunk_strategy'), ('parentChunkSize', 'parent_chunk_size')):
            if row[column] is not None:
                settings[key] = row[column]
        result['indexSettings'] = settings
    return result


def knowledge_documents(engine, actor, identifier, *, document=None, page=None, size=None, q='', keyword='',
                        status='', sort='', project_authorizer=None):
    from service.knowledge_runtime import validate_knowledge_policy_access

    offset = 0
    if page is not None or size is not None:
        page, size = (1 if page is None else page), (20 if size is None else size)
        offset = (page - 1) * size
        if page < 1 or not 1 <= size <= 100 or offset > 2147483647:
            invalid('页码须大于0，每页条数须在1到100之间')
    with engine.connect() as db:
        row = directory_row(db, identifier)
        require(db, row, actor, identifier, 'VIEW')
        if row['resource_type'] != 'KNOWLEDGE':
            invalid('资源类型不是KNOWLEDGE')
        draft = snapshots(db, [row['draft_id']])[row['draft_id']]
        validate_knowledge_policy_access(
            db, actor, draft['config'], project_authorizer=project_authorizer, check_policy_resource=False
        )
        if document is not None:
            scope = db.execute(text("""SELECT knowledge_resource_id FROM newplatform.kb_document
                WHERE id=:id AND status_cd='VALID'"""), {'id': document}).scalar()
            if scope is None:
                raise SessionError(404, 'NOT_FOUND', '记录不存在或已删除')
            if scope != identifier:
                raise SessionError(404, 'NO_DATA', '知识空间中不存在该文档')
        rows, total = read_documents(db, identifier, document, q if q.strip() else keyword, status, sort, size, offset)
        items = [document_view(row) for row in rows]
        if total is None:
            return items
        return {'items': items, 'total': total, 'page': page, 'pageSize': size, 'totalPages': (total + size - 1) // size}


def require_file_reader(db, actor, file, identifier, *, project_authorizer=None):
    if actor['userId'] == file['owner_principal_id']:
        return
    from repository.knowledge_documents import file_knowledge_spaces
    from service.knowledge_runtime import validate_knowledge_policy_access
    from service.model_resources import bundle_rows, resource_actions

    spaces = file_knowledge_spaces(db, identifier)
    grants = {}
    for grant in bundle_rows(db, spaces, actor):
        grants.setdefault(grant.resource_id, set()).add(grant.action_code)
    allowed = False
    policy_error = None
    for space in spaces:
        row = directory_row(db, space)
        if row and 'VIEW' in resource_actions(row, actor, grants.get(space, ())):
            draft = snapshots(db, [row['draft_id']]).get(row['draft_id'])
            if not draft:
                continue
            cfg = draft.get('config') or {}
            has_policy = any(str(cfg.get(key) or '').strip() for key in ('policyType', 'policyResourceId', 'projectId'))
            if not has_policy:
                allowed = True
                break
            try:
                validate_knowledge_policy_access(
                    db, actor, cfg, project_authorizer=project_authorizer, check_policy_resource=False
                )
                allowed = True
                break
            except SessionError as exc:
                policy_error = exc
    if not allowed:
        if policy_error is not None:
            raise policy_error
        raise SessionError(403, 'PERMISSION_DENIED', '没有文件或知识原文的独立访问权限')


def download_knowledge_file(engine, actor, identifier, *, preview=False, project_authorizer=None, file_storage=None):
    from service.directory_management import audit
    from service.file_storage import load_file_record, read_file_bytes

    action = 'FILE_PREVIEW_OPENED' if preview else 'FILE_DOWNLOAD_OPENED'
    try:
        with engine.connect() as db:
            file = load_file_record(db, identifier)
            if file is None:
                raise SessionError(404, 'NOT_FOUND', '记录不存在或已删除')
            require_file_reader(db, actor, file, identifier, project_authorizer=project_authorizer)
            raw = read_file_bytes(db, file, file_storage=file_storage)
            if preview:
                if file['mime_type'] not in ('text/plain', 'text/markdown', 'text/csv'):
                    raise SessionError(422, 'FILE_FORMAT_UNSUPPORTED', '当前候选服务只支持纯文本预览')
                try:
                    raw = raw.decode('utf-8-sig').encode('utf-8')
                except UnicodeDecodeError:
                    raise SessionError(422, 'FILE_FORMAT_UNSUPPORTED', '当前候选服务只支持 UTF-8 预览') from None
    except SessionError as exc:
        audit(engine, actor, action, ('FILE', None, None), exc)
        raise
    audit(engine, actor, action, ('FILE', identifier, None), None)
    return raw, file['display_name'] or file['name'], 'text/plain' if preview else file['mime_type']


FILE_LIMIT = 64 * 1024 * 1024


def detect_image_mime(content: bytes) -> str | None:
    """按文件头魔数识别浏览器可安全展示的栅格图片 MIME，不信任扩展名。"""
    if content.startswith(b'\x89PNG\r\n\x1a\n'):
        return 'image/png'
    if content.startswith(b'\xff\xd8\xff'):
        return 'image/jpeg'
    if content.startswith((b'GIF87a', b'GIF89a')):
        return 'image/gif'
    if len(content) >= 12 and content[:4] == b'RIFF' and content[8:12] == b'WEBP':
        return 'image/webp'
    return None


def plain_file_metadata(name, content, relative_path):
    from datetime import datetime, timezone
    from hashlib import sha256
    import re
    from uuid import uuid4


    if not content:
        invalid('文件内容不能为空')
    if len(content) > FILE_LIMIT:
        raise SessionError(413, 'VALIDATION_FAILED', '文件超过平台上传限制')
    raw_name = (name or 'file').replace('\\', '/').rsplit('/', 1)[-1]
    name = re.sub(r'[\x00-\x1f\x7f]', '_', raw_name)[-240:]
    name = name if name.strip() else 'file'
    relative = (relative_path or '').replace('\\', '/').strip()
    segments = relative.split('/') if relative else []
    if (len(relative) > 1024 or any(part in ('', '.', '..') or ':' in part
            or len(part) > 240 or re.search(r'[\x00-\x1f\x7f]', part) for part in segments)):
        invalid('相对路径不合法')
    if segments and segments[-1] != name:
        invalid('相对路径的文件名与上传文件不一致')
    extension = name.rsplit('.', 1)[-1].lower() if '.' in name else ''
    text_formats = {
        'txt': 'text/plain',
        'md': 'text/markdown',
        'csv': 'text/csv',
        'html': 'text/html',
        'htm': 'text/html',
        'json': 'application/json',
        'xml': 'application/xml',
        'yaml': 'application/yaml',
        'yml': 'application/yaml',
    }
    office_formats = {
        'docx': 'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
        'xlsx': 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
        'pptx': 'application/vnd.openxmlformats-officedocument.presentationml.presentation',
    }
    image_mime = detect_image_mime(content)
    if image_mime is not None:
        mime_type = image_mime
    elif content.startswith(b'%PDF-'):
        mime_type = 'application/pdf'
    elif extension in office_formats and content.startswith(b'PK\x03\x04'):
        mime_type = office_formats[extension]
    else:
        try:
            decoded = content.decode('utf-8-sig')
        except UnicodeDecodeError:
            decoded = None
        if extension not in text_formats or decoded is None or '\0' in decoded:
            raise SessionError(422, 'FILE_FORMAT_UNSUPPORTED', '当前服务支持 UTF-8 文本、PDF、Office 文档及常见栅格图片')
        mime_type = text_formats[extension]
    identifier = str(uuid4())
    created = datetime.now(timezone.utc).isoformat().replace('+00:00', 'Z')
    folder = segments[:-1]
    metadata = {'id': identifier, 'name': name, 'size': len(content), 'mimeType': mime_type,
                'sha256': sha256(content).hexdigest(), 'category': 'UPLOAD', 'runId': '', 'createdAt': created,
                'downloadUrl': f'/api/files/{identifier}/download', 'previewUrl': f'/api/files/{identifier}/preview',
                'displayName': name, 'directoryPath': '/'.join(folder), 'relativePath': '/'.join([*folder, name]),
                'lifecycle': 'ACTIVE', 'updatedAt': created, 'referenceKinds': []}
    return metadata, folder


def upload_plain_file(engine, actor, name, content, relative_path, *, file_storage=None):
    from service.directory_management import audit
    from service.file_storage import persist_uploaded_file

    action = 'FILE_UPLOADED'
    try:
        metadata, folder = plain_file_metadata(name, content, relative_path)
        persist_uploaded_file(
            engine,
            actor,
            metadata,
            folder,
            content,
            file_storage=file_storage,
            relative_path=(relative_path or '').strip() or None,
        )
    except SessionError as exc:
        audit(engine, actor, action, ('FILE', None, None), exc)
        raise
    audit(engine, actor, action, ('FILE', metadata['id'], None), None)
    return metadata


def mutate_document(engine, actor, identifier, *, document=None, file_id=None, delete=False, project_authorizer=None,
                    file_storage=None):
    from datetime import datetime, timezone
    from uuid import uuid4

    from sqlalchemy.exc import SQLAlchemyError

    from repository.bootstrap import lock
    from repository.knowledge_documents import (
        bind_document_version, cleanup_references, current_document, enqueue_job, retire_document,
    )
    from service.directory_management import audit
    from service.file_storage import load_file_record, read_file_bytes
    from service.knowledge_runtime import validate_knowledge_policy_access

    action = ('KNOWLEDGE_DOCUMENT_DELETED' if delete else 'KNOWLEDGE_DOCUMENT_ADDED'
              if document is None else 'KNOWLEDGE_DOCUMENT_VERSION_ADDED')
    doc_id = document if document is not None else str(uuid4())
    try:
        if not delete and (not isinstance(file_id, str) or not file_id.strip()):
            invalid('请求字段或格式不合法')
        # S3 原件完整性校验放在事务外执行，避免持锁等待外部对象存储 IO
        if not delete:
            with engine.connect() as db:
                checked_file = load_file_record(db, file_id)
                if checked_file is None:
                    raise SessionError(404, 'NOT_FOUND', '记录不存在或已删除')
                require_file_reader(db, actor, checked_file, file_id, project_authorizer=project_authorizer)
                if checked_file['storage_backend'] == 's3':
                    read_file_bytes(db, checked_file, file_storage=file_storage)
        with engine.begin() as db:
            lock(db, 'resource:' + identifier)
            row = directory_row(db, identifier)
            require(db, row, actor, identifier, 'EDIT')
            if row['resource_type'] != 'KNOWLEDGE':
                invalid('资源类型不是KNOWLEDGE')
            draft = snapshots(db, [row['draft_id']])[row['draft_id']]
            validate_knowledge_policy_access(
                db, actor, draft['config'], project_authorizer=project_authorizer, check_policy_resource=False
            )
            file = None
            if not delete:
                file = load_file_record(db, file_id)
                if file is None:
                    raise SessionError(404, 'NOT_FOUND', '记录不存在或已删除')
                lock(db, 'personal-files:' + file['owner_principal_id'])
                file = load_file_record(db, file_id)
                if file is None:
                    raise SessionError(404, 'NOT_FOUND', '记录不存在或已删除')
                require_file_reader(db, actor, file, file_id, project_authorizer=project_authorizer)
                if file['storage_backend'] != 's3':
                    read_file_bytes(db, file, file_storage=file_storage)
            lock(db, 'knowledge-document:' + doc_id)
            previous = current_document(db, doc_id) if document is not None else None
            if document is not None and previous is None:
                raise SessionError(404, 'NOT_FOUND', '记录不存在或已删除')
            if previous and previous['knowledge_resource_id'] != identifier:
                if delete:
                    raise SessionError(404, 'NO_DATA', '知识空间中不存在该文档')
                invalid('文档不属于当前知识空间')
            job_id = str(uuid4())
            now = datetime.now(timezone.utc).isoformat().replace('+00:00', 'Z')
            values = {'id': doc_id, 'resource': identifier, 'job': job_id, 'owner': actor['userId'], 'created': now}
            if delete:
                values['file'] = previous['file_id']
                enqueue_job(db, values, 'DELETE_INDEX', {'indexes': cleanup_references(db, doc_id)})
                retire_document(db, doc_id)
                result = {'deleted': True}
            else:
                if previous and previous['document_status'] in ('QUEUED', 'RUNNING'):
                    raise SessionError(409, 'CONFLICT', '文档已有处理中版本')
                version = previous['source_version'] + 1 if previous else 1
                values.update(file=file_id, name=file['name'], version=version, version_id=f'{doc_id}:{version}')
                bind_document_version(db, values, previous)
                enqueue_job(db, values, 'INDEX', {})
                result = {'id': doc_id, 'resourceId': identifier, 'fileId': file_id, 'name': file['name'],
                          'sourceVersion': version, 'status': 'QUEUED', 'jobId': job_id, 'embeddingModelId': '',
                          'chunkCount': 0, 'errorCode': '', 'error': '', 'createdAt': now,
                          'downloadUrl': f'/api/files/{file_id}/download'}
    except SessionError as exc:
        audit(engine, actor, action, ('KNOWLEDGE_DOCUMENT', None, None), exc)
        raise
    except SQLAlchemyError:
        audit(engine, actor, action, ('KNOWLEDGE_DOCUMENT', None, None), SessionError(500, 'INTERNAL_ERROR', ''))
        raise
    audit(engine, actor, action, ('KNOWLEDGE_DOCUMENT', doc_id, None), None)
    return result
