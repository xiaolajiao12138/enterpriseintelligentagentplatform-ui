from sqlalchemy import text


DOCUMENT_FIELDS = """
    d.id,d.knowledge_resource_id AS "resourceId", d.name,
    v.file_id AS "fileId",COALESCE(g.source_version,d.source_version) AS "sourceVersion",
    d.document_status AS status,COALESCE(d.latest_job_id,'') AS "jobId",
    COALESCE(g.embedding_model_id,d.document_embedding_model_id,'') AS "embeddingModelId",
    COALESCE(g.chunk_count,d.document_chunk_count,0) AS "chunkCount",
    COALESCE(d.error_code,'') AS "errorCode",COALESCE(d.error_message,'') AS error,
    d.source_created_at_text,d.source_created_at,g.original_generation_id,g.embedding_model_version,
    d.document_index_settings_present,g.parser_options_json,g.chunk_size,g.chunk_overlap,g.chunk_strategy,
    g.parent_chunk_size,g.id AS generation_id
"""
VERSION_FIELDS = """
    d.document_id AS id,d.knowledge_resource_id AS "resourceId",d.name,d.file_id AS "fileId",
    d.source_version AS "sourceVersion",COALESCE(d.source_status,'') AS status,
    COALESCE(d.source_job_id,'') AS "jobId",COALESCE(d.source_embedding_model_id,'') AS "embeddingModelId",
    COALESCE(d.source_chunk_count,0) AS "chunkCount",COALESCE(d.source_error_code,'') AS "errorCode",
    COALESCE(d.source_error_message,'') AS error,d.source_created_at_text,d.source_created_at
"""


def read_documents(db, resource_id, document_id, query, status, sort, size, offset):
    params = {'resource': resource_id, 'document': document_id, 'q': query or '',
              'status': status or '', 'size': size, 'offset': offset}
    filters = """d.knowledge_resource_id=:resource AND d.status_cd='VALID'
        AND position(lower(:q) IN lower(COALESCE(d.name,'')))>0"""
    if document_id is None:
        table, columns = 'kb_document', DOCUMENT_FIELDS
        filters += " AND (:status='' OR d.document_status=:status)"
        joins = """
          LEFT JOIN newplatform.kb_document_version v ON v.document_id=d.id AND v.source_version=d.source_version
          LEFT JOIN newplatform.kb_index_generation g ON g.id=d.active_generation_id AND d.current_index_active
        """
        order = 'lower(d.name),d.id' if sort == 'NAME' else (
            'd.created_at DESC,d.id' if size is not None or sort == 'NEWEST' else 'd.created_at,d.id')
    else:
        table, columns, joins = 'kb_document_version', VERSION_FIELDS, ''
        filters += " AND d.document_id=:document AND (:status='' OR d.source_status=:status)"
        order = 'd.created_at DESC,d.id' if size is not None else 'd.source_version,d.id'
    paging = ' LIMIT :size OFFSET :offset' if size is not None else ''
    rows = db.execute(text(f"""
        SELECT {columns} FROM newplatform.{table} d {joins}
        WHERE {filters} ORDER BY {order} {paging}
    """), params).mappings().all()
    total = db.execute(text(f'SELECT count(*) FROM newplatform.{table} d WHERE {filters}'), params).scalar_one() if paging else None
    return rows, total


def database_file(db, identifier):
    return db.execute(text("""
        SELECT f.id,f.owner_principal_id,f.name,f.mime_type,f.sha256,f.size_bytes,f.object_key,f.storage_backend,
               f.category,f.run_id,f.file_created_at_iso,f.created_at,
               p.display_name
        FROM newplatform.file_object f LEFT JOIN newplatform.file_personal_entry p
            ON p.file_id=f.id AND p.owner_principal_id=f.owner_principal_id AND p.status_cd='VALID'
        WHERE f.id=:id AND f.status_cd='VALID'
    """), {'id': identifier}).mappings().first()


def file_knowledge_spaces(db, identifier):
    return db.execute(text("""
        SELECT DISTINCT d.knowledge_resource_id
        FROM newplatform.kb_document_version v JOIN newplatform.kb_document d ON d.id=v.document_id
        WHERE v.file_id=:id AND v.status_cd='VALID' AND d.status_cd='VALID'
          AND v.knowledge_resource_id=d.knowledge_resource_id
    """), {'id': identifier}).scalars().all()


def insert_plain_file(db, actor, metadata, folder, content):
    from uuid import uuid4

    from repository.package_files import store_content

    identifier = metadata['id']
    owner = actor['userId']
    db.execute(text("""
        INSERT INTO newplatform.file_object
          (id,owner_principal_id,name,size_bytes,mime_type,sha256,category,storage_backend,object_key,
           file_created_at_iso,created_at,updated_at)
        VALUES (:id,:owner,:name,:size,:mimeType,:sha256,'UPLOAD','database',CAST(:id AS varchar),:createdAt,now(),now())
    """), {**metadata, 'owner': owner})
    store_content(db, 'file', {identifier: content})
    parent = None
    for name in folder:
        current = db.execute(text("""
            SELECT id FROM newplatform.file_folder WHERE owner_principal_id=:owner
              AND parent_folder_id IS NOT DISTINCT FROM CAST(:parent AS varchar) AND name=:name AND status_cd='VALID'
        """), {'owner': owner, 'parent': parent, 'name': name}).scalar()
        if current is None:
            current = str(uuid4())
            db.execute(text("""
                INSERT INTO newplatform.file_folder(id,owner_principal_id,parent_folder_id,name,created_at,updated_at)
                VALUES (:id,:owner,:parent,:name,now(),now())
            """), {'id': current, 'owner': owner, 'parent': parent, 'name': name})
        parent = current
    db.execute(text("""
        INSERT INTO newplatform.file_personal_entry
            (id,file_id,owner_principal_id,folder_id,display_name,placement_lifecycle,
             placement_updated_at_iso,created_at,updated_at)
        VALUES (:id,:id,:owner,:parent,:name,'ACTIVE',:createdAt,now(),now())
    """), {**metadata, 'owner': owner, 'parent': parent})


def current_document(db, identifier):
    return db.execute(text("""
        SELECT d.*,v.file_id,v.source_created_at_text AS version_created_at_text
        FROM newplatform.kb_document d JOIN newplatform.kb_document_version v
          ON v.document_id=d.id AND v.source_version=d.source_version
        WHERE d.id=:id AND d.status_cd='VALID'
    """), {'id': identifier}).mappings().first()


def enqueue_job(db, values, operation, options):
    import json

    db.execute(text("""
        INSERT INTO newplatform.kb_job
          (id,knowledge_resource_id,document_id,source_document_id,source_file_id,owner_principal_id,
           operation,job_status,stage,operation_options_json,source_created_at,updated_stage_at,
           source_created_at_text,source_updated_at_text,created_at,updated_at)
        VALUES (:job,:resource,:id,:id,:file,:owner,:operation,'QUEUED','QUEUED',:options,now(),now(),:created,:created,now(),now())
    """), {**values, 'operation': operation, 'options': json.dumps(options, ensure_ascii=False)})


def bind_document_version(db, values, previous):
    preserved_gen = None
    if previous:
        from service.knowledge_runtime import preserve_previous_index_in_db

        preserved_gen = preserve_previous_index_in_db(db, values['id'])
        db.execute(text("""
            UPDATE newplatform.kb_document_version v SET
              source_status=d.document_status,source_job_id=d.latest_job_id,
              source_collection=COALESCE(g.collection_name,''),
              source_embedding_model_id=COALESCE(g.embedding_model_id,d.document_embedding_model_id),
              source_chunk_count=COALESCE(g.chunk_count,d.document_chunk_count),source_error_code=d.error_code,
              source_error_message=d.error_message,source_generation_id=g.id,
              row_version=v.row_version+1,updated_at=now()
            FROM newplatform.kb_document d LEFT JOIN newplatform.kb_index_generation g
              ON g.id=d.active_generation_id AND d.current_index_active
            WHERE d.id=:id AND v.document_id=d.id AND v.source_version=d.source_version
        """), values)
    db.execute(text("""
        INSERT INTO newplatform.kb_document
          (id,knowledge_resource_id,owner_principal_id,name,source_version,document_status,latest_job_id,
           source_created_at,source_created_at_text,created_at,updated_at)
        VALUES (:id,:resource,:owner,:name,:version,'QUEUED',:job,now(),:created,now(),now())
        ON CONFLICT (id) DO UPDATE SET owner_principal_id=excluded.owner_principal_id,name=excluded.name,
          source_version=excluded.source_version,document_status='QUEUED',latest_job_id=excluded.latest_job_id,
          source_created_at=excluded.source_created_at,source_created_at_text=excluded.source_created_at_text,
          document_embedding_model_id=NULL,document_chunk_count=NULL,error_code=NULL,error_message=NULL,
          active_generation_id=COALESCE(:preserved_gen, kb_document.active_generation_id),
          current_index_active=FALSE,document_index_settings_present=FALSE,
          row_version=kb_document.row_version+1,updated_at=now()
    """), {**values, 'preserved_gen': preserved_gen})
    db.execute(text("""
        INSERT INTO newplatform.kb_document_version
          (id,document_id,knowledge_resource_id,owner_principal_id,source_version,file_id,name,source_status,
           source_job_id,source_created_at,source_created_at_text,created_at,updated_at)
        VALUES (:version_id,:id,:resource,:owner,:version,:file,:name,'QUEUED',:job,now(),:created,now(),now())
    """), values)


def cleanup_references(db, identifier):
    return [{'collection': row.collection_name, 'config': {'vectorType': row.vector_type or 'QDRANT',
             'qdrantUrl': row.vector_endpoint or '', 'qdrantCredentialRef': row.vector_credential_ref or ''}}
            for row in db.execute(text("""
                SELECT DISTINCT collection_name,vector_type,vector_endpoint,vector_credential_ref
                FROM newplatform.kb_index_generation WHERE document_id=:id AND status_cd='VALID'
                  AND collection_name IS NOT NULL AND collection_name<>''
            """), {'id': identifier})]


def retire_document(db, identifier):
    db.execute(text("""
        UPDATE newplatform.kb_document SET status_cd='DELETED',current_index_active=FALSE,
            row_version=row_version+1,updated_at=now() WHERE id=:id
    """), {'id': identifier})
    db.execute(text("""
        UPDATE newplatform.kb_chunk SET status_cd='DELETED',row_version=row_version+1,updated_at=now()
        WHERE document_id=:id AND status_cd='VALID'
    """), {'id': identifier})

