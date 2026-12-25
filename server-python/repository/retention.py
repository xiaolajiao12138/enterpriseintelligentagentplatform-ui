from datetime import datetime, timezone

from sqlalchemy import text

POLICY_COLS = """id,maintained_by_ref AS "maintainedByRef",session_days AS "sessionDays",file_days AS "fileDays",
 knowledge_days AS "knowledgeDays",usage_days AS "usageDays",audit_days AS "auditDays",
 row_version AS version,created_at AS "createdAt",updated_at AS "updatedAt" """

ARCHIVE_COLS = """id,source_domain AS domain,source_kind AS "sourceKind",source_id AS "sourceId",
 source_version AS "sourceVersion",COALESCE(owner_ref,'') AS "ownerId",COALESCE(resource_ref,'') AS "resourceId",
 anchor_at AS "anchorAt",archived_at AS "archivedAt",COALESCE(content_hash,'') AS sha256,
 COALESCE(archive_path,'') AS path,COALESCE(archive_status,'') AS status,COALESCE(error_code,'') AS "errorCode" """


def find_policy(engine, policy_id):
    with engine.connect() as db:
        return db.execute(text(f"SELECT {POLICY_COLS} FROM newplatform.ops_retention_policy "
                               "WHERE id=:id AND status_cd='VALID'"), {'id': policy_id}).mappings().one_or_none()


def save_policy(engine, policy_id, user_id, policy):
    now = datetime.now(timezone.utc)
    params = {'id': policy_id, 'user': user_id, 'now': now, **policy}
    with engine.begin() as db:
        existing = db.execute(text("SELECT row_version FROM newplatform.ops_retention_policy WHERE id=:id FOR UPDATE"),
                              {'id': policy_id}).scalar_one_or_none()
        if existing is None:
            db.execute(text("""INSERT INTO newplatform.ops_retention_policy
                (id,maintained_by_ref,session_days,file_days,knowledge_days,usage_days,audit_days,
                 status_cd,row_version,created_at,updated_at)
                VALUES (:id,:user,:sessionDays,:fileDays,:knowledgeDays,:usageDays,:auditDays,
                        'VALID',1,:now,:now)"""), params)
        else:
            db.execute(text("""UPDATE newplatform.ops_retention_policy
                SET maintained_by_ref=:user,session_days=:sessionDays,file_days=:fileDays,
                    knowledge_days=:knowledgeDays,usage_days=:usageDays,audit_days=:auditDays,
                    status_cd='VALID',row_version=row_version+1,updated_at=:now
                WHERE id=:id"""), params)


def list_archives(engine, page=None, size=None):
    with engine.connect() as db:
        if size is None:
            rows = db.execute(text(f"SELECT {ARCHIVE_COLS} FROM newplatform.ops_archive "
                                   "WHERE status_cd='VALID' ORDER BY archived_at,id")).mappings().all()
            return rows, len(rows)
        rows = db.execute(text(f"SELECT {ARCHIVE_COLS} FROM newplatform.ops_archive "
                               "WHERE status_cd='VALID' ORDER BY archived_at,id LIMIT :limit OFFSET :offset"),
                          {'limit': size, 'offset': (page - 1) * size}).mappings().all()
        total = db.execute(text("SELECT count(*) FROM newplatform.ops_archive WHERE status_cd='VALID'")).scalar_one()
        return rows, total


def find_archive(db, archive_id):
    return db.execute(text(f"SELECT {ARCHIVE_COLS},row_version AS version FROM newplatform.ops_archive WHERE id=:id"),
                      {'id': archive_id}).mappings().one_or_none()


def upsert_archive(db, row):
    now = datetime.now(timezone.utc)
    params = {**row, 'now': now}
    existing = db.execute(text("SELECT row_version FROM newplatform.ops_archive WHERE id=:id FOR UPDATE"),
                          {'id': row['id']}).scalar_one_or_none()
    if existing is None:
        db.execute(text("""INSERT INTO newplatform.ops_archive
            (id,source_domain,source_kind,source_id,source_version,owner_ref,resource_ref,anchor_at,archived_at,
             content_hash,archive_path,archive_status,error_code,original_data_retained,source_format,
             status_cd,row_version,created_at,updated_at)
            VALUES (:id,:domain,:sourceKind,:sourceId,:sourceVersion,:ownerId,:resourceId,:anchorAt,:archivedAt,
                    :sha256,:path,:status,:errorCode,TRUE,'relational-v2','VALID',1,:now,:now)"""), params)
    else:
        db.execute(text("""UPDATE newplatform.ops_archive
            SET anchor_at=:anchorAt,archived_at=:archivedAt,content_hash=:sha256,archive_path=:path,
                archive_status=:status,error_code=:errorCode,status_cd='VALID',row_version=row_version+1,
                updated_at=:now
            WHERE id=:id"""), params)


def find_archive_content(db, path):
    return db.execute(text("SELECT content FROM newplatform.platform_binary_content "
                           "WHERE category='archive' AND content_key=:key"),
                      {'key': path}).scalar_one_or_none()


def save_archive_content(db, path, payload, digest):
    now = datetime.now(timezone.utc)
    db.execute(text("""INSERT INTO newplatform.platform_binary_content
        (category,content_key,content,size_bytes,sha256,created_at)
        VALUES ('archive',:key,:body,:size,:sha256,:now)
        ON CONFLICT (category,content_key) DO NOTHING"""),
               {'key': path, 'body': payload, 'size': len(payload), 'sha256': digest, 'now': now})


def domain_sources(engine, domain):
    with engine.connect() as db:
        if domain == 'audit':
            return db.execute(text("""SELECT id,'audit-record' AS kind,row_version AS version,
                COALESCE(actor_ref,'') AS "ownerId",COALESCE(resource_ref,'') AS "resourceId",
                occurred_at AS anchor,updated_at AS "updatedAt",FALSE AS protected
                FROM newplatform.ops_audit_event WHERE status_cd='VALID' ORDER BY id""")).mappings().all()
        if domain == 'usage':
            return db.execute(text("""SELECT id,'model-usage' AS kind,row_version AS version,
                COALESCE(principal_id,'') AS "ownerId",COALESCE(model_resource_id,'') AS "resourceId",
                COALESCE(finished_at,updated_at) AS anchor,updated_at AS "updatedAt",
                (accounting_status!='SETTLED') AS protected
                FROM newplatform.meter_model_call WHERE status_cd='VALID' ORDER BY id""")).mappings().all()
        if domain == 'file':
            return db.execute(text("""SELECT f.id,'personal-file' AS kind,f.row_version AS version,
                COALESCE(f.owner_id,'') AS "ownerId",'' AS "resourceId",
                f.created_at AS anchor,f.updated_at AS "updatedAt",
                (EXISTS (SELECT 1 FROM newplatform.knowledge_document d WHERE d.status_cd='VALID'
                         AND (d.file_id=f.id OR d.previous_file_id=f.id))
                 OR EXISTS (SELECT 1 FROM newplatform.runtime_run r WHERE r.status_cd='VALID'
                            AND r.run_status NOT IN ('COMPLETED','FAILED','CANCELLED','INTERRUPTED')
                            AND (r.id=f.run_id OR EXISTS (SELECT 1 FROM newplatform.runtime_run_attachment a
                                 WHERE a.run_id=r.id AND a.file_id=f.id AND a.status_cd='VALID')))) AS protected
                FROM newplatform.personal_file f WHERE f.status_cd='VALID' ORDER BY f.id""")).mappings().all()
        if domain == 'session':
            return db.execute(text("""SELECT s.id,'runtime-session' AS kind,s.row_version AS version,
                COALESCE(s.owner_principal_id,'') AS "ownerId",COALESCE(s.entry_resource_id,'') AS "resourceId",
                GREATEST(s.created_at,
                         COALESCE((SELECT max(COALESCE(r.finished_at,r.accepted_at)) FROM newplatform.runtime_run r
                                   WHERE r.session_id=s.id AND r.status_cd='VALID'),s.created_at),
                         COALESCE((SELECT max(m.created_at) FROM newplatform.runtime_message m
                                   WHERE m.session_id=s.id AND m.status_cd='VALID'),s.created_at)) AS anchor,
                s.updated_at AS "updatedAt",
                EXISTS (SELECT 1 FROM newplatform.runtime_run r WHERE r.session_id=s.id AND r.status_cd='VALID'
                        AND r.run_status NOT IN ('COMPLETED','FAILED','CANCELLED','INTERRUPTED')) AS protected
                FROM newplatform.runtime_session s WHERE s.status_cd='VALID' ORDER BY s.id""")).mappings().all()
        if domain == 'knowledge':
            return db.execute(text("""SELECT v.id,'knowledge-document-version' AS kind,v.row_version AS version,
                '' AS "ownerId",COALESCE(v.space_id,'') AS "resourceId",
                COALESCE(v.updated_at,v.created_at) AS anchor,v.updated_at AS "updatedAt",
                EXISTS (SELECT 1 FROM newplatform.knowledge_document d WHERE d.id=v.document_id AND d.status_cd='VALID'
                        AND (d.source_version=v.source_version OR d.previous_source_version=v.source_version)) AS protected
                FROM newplatform.knowledge_document_version v WHERE v.status_cd='VALID' ORDER BY v.id""")).mappings().all()
    return []
