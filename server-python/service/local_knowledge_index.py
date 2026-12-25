"""Explicit local verification adapter for UTF-8 documents. Never started by FastAPI."""

from hashlib import sha256
import inspect
import json
import re
from uuid import uuid4

from sqlalchemy import text

from repository.bootstrap import lock
from repository.knowledge_documents import current_document
from repository.model_resources import directory_row, snapshots
from service.docling_parser import DoclingSettings, is_text_document, parse_knowledge_document
from service.file_storage import load_file_record, read_file_bytes
from service.knowledge_chunking import Segment, parse_chunk_settings, plan_chunks
from service.knowledge_configuration import require_plain_knowledge
from service.local_session import SessionError
from service.model_resources import require


def process_local_job(engine, job_id, *, vectors=None, docling_settings=None, file_storage=None):
    with engine.begin() as db:
        job = db.execute(text("SELECT * FROM newplatform.kb_job WHERE id=:id AND status_cd='VALID'"),
                         {'id': job_id}).mappings().first()
        if job is None:
            raise SessionError(404, 'NOT_FOUND', '任务不存在')
        document = job['document_id']
        lock(db, 'knowledge-document:' + document)
        job = db.execute(text("SELECT * FROM newplatform.kb_job WHERE id=:id AND status_cd='VALID'"),
                         {'id': job_id}).mappings().one()
        if job['job_status'] not in ('QUEUED', 'RUNNING'):
            return job['job_status']
        params = {'id': document, 'job': job_id}
        if job['operation'] == 'DELETE_INDEX':
            # The local adapter cannot process cleanup requests for a real vector store.
            options = json.loads(job['operation_options_json'] or '{}')
            if options.get('indexes'):
                raise SessionError(503, 'INDEX_BACKEND_UNAVAILABLE', '离线适配器不能清理外部向量索引')
            if vectors is not None:
                generations = db.execute(text("""SELECT id FROM newplatform.kb_index_generation
                    WHERE document_id=:id AND vector_type='OFFLINE_FIXTURE'"""), params).scalars()
                for generation in generations:
                    vectors.delete(generation)
            db.execute(text("""UPDATE newplatform.kb_index_generation SET generation_status='CLEANED',
                row_version=row_version+1,updated_at=now() WHERE document_id=:id AND vector_type='OFFLINE_FIXTURE'
            """), params)
        elif job['operation'] == 'INDEX':
            doc = current_document(db, document)
            if doc is None or doc['latest_job_id'] != job_id:
                db.execute(text("""UPDATE newplatform.kb_job SET job_status='INTERRUPTED',stage='INTERRUPTED',
                    updated_at=now() WHERE id=:job"""), params)
                return 'INTERRUPTED'
            row = directory_row(db, job['knowledge_resource_id'])
            if not row or not row['published_revision_id']:
                raise SessionError(409, 'RESOURCE_NOT_PUBLISHED', '知识库尚未发布')
            snapshot = snapshots(db, [row['published_revision_id']])[row['published_revision_id']]
            config = snapshot['config']
            require_plain_knowledge(config)
            chunk_settings = parse_chunk_settings(config)
            file = load_file_record(db, doc['file_id'])
            if not file:
                raise SessionError(404, 'NOT_FOUND', '关联文件不存在或已删除')
            raw_bytes = read_file_bytes(db, file, file_storage=file_storage)
            file_name = file.get('display_name') or file.get('name') or 'document.txt'
            mime_type = file.get('mime_type') or ''
            active_docling = docling_settings or DoclingSettings.from_env()
            if mime_type in ('text/plain', 'text/markdown', 'text/csv') or is_text_document(file_name, mime_type):
                try:
                    source = raw_bytes.decode('utf-8-sig')
                except UnicodeDecodeError:
                    raise SessionError(422, 'FILE_FORMAT_UNSUPPORTED', '离线适配器只支持 UTF-8 文本') from None
                if not source.strip():
                    raise SessionError(422, 'VALIDATION_FAILED', '文档无可解析正文')
                segments = [Segment(page=None, location='TEXT', text=source)]
            elif active_docling.base_url:
                segments = parse_knowledge_document(
                    raw_bytes,
                    file_name,
                    mime_type,
                    headings=(chunk_settings.strategy == 'HEADING'),
                    settings=active_docling,
                )
            else:
                raise SessionError(422, 'FILE_FORMAT_UNSUPPORTED', '离线适配器只支持数据库 UTF-8 文本')
            parts = plan_chunks(segments, chunk_settings)
            if not parts:
                raise SessionError(422, 'VALIDATION_FAILED', '文档无可解析正文')
            chunks = [part.segment.text for part in parts]
            locations = [part.segment.location or 'TEXT' for part in parts]
            ids = [str(uuid4()) for _ in parts]
            generation = str(uuid4())
            params.update(
                generation=generation,
                version=doc['source_version'],
                resource=row['id'],
                owner=doc['owner_principal_id'],
                file=file['id'],
                size=chunk_settings.size,
                overlap=chunk_settings.overlap,
                strategy=chunk_settings.strategy,
                chunks=chunks,
                locations=locations,
                count=len(chunks),
                ids=ids,
            )
            embed_model_id = None
            embed_model_version = None
            if vectors is not None:
                # PARENT_CHILD 策略仅将子块送入向量索引，其余策略全部切片向量化
                vector_items = {
                    cid: part.segment.text
                    for cid, part in zip(ids, parts)
                    if not part.is_parent
                }
                if vector_items:
                    sig = inspect.signature(vectors.index)
                    if 'model_config' in sig.parameters and config.get('embeddingModelId'):
                        from service.langchain_embeddings import resolve_embedding_model_config
                        embed_model_id, embed_model_version, embed_cfg = resolve_embedding_model_config(db, snapshot)
                        vectors.index(generation, vector_items, model_config=embed_cfg)
                    else:
                        vectors.index(generation, vector_items)
            params.update(embed_model_id=embed_model_id, embed_model_version=embed_model_version)
            db.execute(text("""
                UPDATE newplatform.kb_index_generation SET generation_status='CLEANED',
                    row_version=row_version+1,updated_at=now()
                WHERE document_id=:id AND vector_type='OFFLINE_FIXTURE' AND generation_status='ACTIVE'
            """), params)
            db.execute(text("""
                INSERT INTO newplatform.kb_index_generation
                    (id,document_id,source_version,job_id,generation_status,vector_type,
                     embedding_model_id,embedding_model_version,chunk_size,
                     chunk_overlap,chunk_strategy,chunk_count,original_generation_id,activated_at,created_at,updated_at)
                VALUES (:generation,:id,:version,:job,'ACTIVE','OFFLINE_FIXTURE',
                        :embed_model_id,:embed_model_version,:size,:overlap,:strategy,
                        :count,:job,now(),now(),now())
            """), params)
            db.execute(text("""
                INSERT INTO newplatform.kb_chunk
                    (id,knowledge_resource_id,owner_principal_id,document_id,document_version,generation_id,
                     file_id,ordinal,source_location,content,created_at,updated_at)
                SELECT c.id,:resource,:owner,:id,:version,:generation,:file,c.ord-1,c.loc,c.body,now(),now()
                FROM unnest(CAST(:ids AS text[]),CAST(:locations AS text[]),CAST(:chunks AS text[]))
                  WITH ORDINALITY AS c(id,loc,body,ord)
            """), params)
            db.execute(text("""
                UPDATE newplatform.kb_document SET document_status='INDEXED',active_generation_id=:generation,
                    current_index_active=TRUE,document_index_settings_present=TRUE,document_chunk_count=:count,
                    row_version=row_version+1,updated_at=now() WHERE id=:id AND latest_job_id=:job
            """), params)
            db.execute(text("""
                UPDATE newplatform.kb_document_version SET source_status='INDEXED',source_generation_id=:generation,
                    source_chunk_count=:count,row_version=row_version+1,updated_at=now()
                WHERE document_id=:id AND source_version=:version
            """), params)
            db.execute(text("UPDATE newplatform.kb_job SET generation_id=:generation WHERE id=:job"), params)
        else:
            raise SessionError(422, 'VALIDATION_FAILED', '离线适配器不支持该任务类型')
        db.execute(text("""UPDATE newplatform.kb_job SET job_status='SUCCEEDED',stage='SUCCEEDED',
            attempts=attempts+CASE WHEN job_status='QUEUED' THEN 1 ELSE 0 END,row_version=row_version+1,updated_stage_at=now(),updated_at=now() WHERE id=:job
        """), params)
        return 'SUCCEEDED'


def search_local_index(engine, actor, resource_id, query, limit=8):
    tokens = list(dict.fromkeys(re.findall(r'\w+', query.lower())))
    if not tokens or not 1 <= limit <= 50:
        raise SessionError(400, 'VALIDATION_FAILED', '请输入检索词且条数须为1至50')
    with engine.connect() as db:
        row = directory_row(db, resource_id)
        require(db, row, actor, resource_id, 'USE')
        if row['resource_type'] != 'KNOWLEDGE':
            raise SessionError(400, 'VALIDATION_FAILED', '资源类型不是KNOWLEDGE')
        snapshot = snapshots(db, [row['draft_id']])[row['draft_id']]
        require_plain_knowledge(snapshot['config'])
        return [dict(hit) for hit in db.execute(text("""
            SELECT c.id,c.document_id,c.document_version,c.file_id,c.content,c.ordinal,c.source_location,
              (SELECT count(*) FROM unnest(CAST(:tokens AS text[])) terms(token)
               WHERE position(terms.token IN lower(c.content))>0) AS score
            FROM newplatform.kb_chunk c JOIN newplatform.kb_document d
              ON d.id=c.document_id AND d.active_generation_id=c.generation_id AND d.source_version=c.document_version
            JOIN newplatform.kb_index_generation g ON g.id=c.generation_id AND g.vector_type='OFFLINE_FIXTURE'
            WHERE c.knowledge_resource_id=:resource AND c.status_cd='VALID' AND d.status_cd='VALID'
              AND d.document_status<>'NO_FACTS'
              AND d.current_index_active AND g.generation_status='ACTIVE' AND g.status_cd='VALID'
              AND EXISTS (SELECT 1 FROM unnest(CAST(:tokens AS text[])) terms(token)
                  WHERE position(terms.token IN lower(c.content))>0)
            ORDER BY score DESC,c.document_id,c.ordinal LIMIT :limit
        """), {'resource': resource_id, 'tokens': tokens, 'limit': limit}).mappings()]



def local_search_response(engine, actor, resource_id, query, limit):
    hits = search_local_index(engine, actor, resource_id, query, limit)
    items = []
    for hit in hits:
        source = {'documentId': hit['document_id'], 'fileId': hit['file_id'],
                  'version': hit['document_version'], 'location': hit['source_location']}
        items.append({'id': hit['id'], 'documentId': source['documentId'], 'resourceId': resource_id,
                      'sourceVersion': source['version'], 'fileId': source['fileId'], 'index': hit['ordinal'],
                      'location': source['location'], 'text': hit['content'], 'score': hit['score'],
                      'retrievalMode': 'KEYWORD', 'source': source})
    return {'items': items, 'warnings': [], 'query': query, 'mode': 'KEYWORD'}





def vector_search_response(engine, actor, resource_id, query, limit, vectors):
    with engine.connect() as db:
        resource = directory_row(db, resource_id)
        require(db, resource, actor, resource_id, 'USE')
        draft = snapshots(db, [resource['published_revision_id'] or resource['draft_id']])[
            resource['published_revision_id'] or resource['draft_id']
        ]
        require_plain_knowledge(draft['config'])
        sig = inspect.signature(vectors.search)
        if 'model_config' in sig.parameters and draft['config'].get('embeddingModelId'):
            from service.langchain_embeddings import resolve_embedding_model_config
            _, _, embed_cfg = resolve_embedding_model_config(db, draft)
            hits = dict(vectors.search(query, model_config=embed_cfg))
        else:
            hits = dict(vectors.search(query))
        if not hits:
            return {'items': [], 'warnings': [], 'query': query, 'mode': 'VECTOR'}
        rows = db.execute(text("""
            SELECT c.id,c.document_id,c.document_version,c.file_id,c.content,c.ordinal,c.source_location
            FROM newplatform.kb_chunk c JOIN newplatform.kb_document d
              ON d.id=c.document_id AND d.active_generation_id=c.generation_id AND d.source_version=c.document_version
            JOIN newplatform.kb_index_generation g ON g.id=c.generation_id
            WHERE c.id=ANY(:ids) AND d.knowledge_resource_id=:resource AND d.status_cd='VALID'
              AND d.document_status<>'NO_FACTS'
              AND d.current_index_active AND c.status_cd='VALID' AND g.status_cd='VALID'
              AND g.generation_status='ACTIVE' AND g.vector_type='OFFLINE_FIXTURE'
        """), {'ids': list(hits), 'resource': resource_id}).mappings().all()
        ordered = sorted(rows, key=lambda row: (-hits[row['id']], row['id']))[:limit]
        items = []
        for row in ordered:
            source = {'documentId': row['document_id'], 'fileId': row['file_id'],
                      'version': row['document_version'], 'location': row['source_location']}
            items.append({'id': row['id'], 'documentId': source['documentId'], 'resourceId': resource_id,
                          'sourceVersion': source['version'], 'fileId': source['fileId'], 'index': row['ordinal'],
                          'location': source['location'], 'text': row['content'], 'score': hits[row['id']],
                          'retrievalMode': 'VECTOR', 'source': source})
        return {'items': items, 'warnings': [], 'query': query, 'mode': 'VECTOR'}
