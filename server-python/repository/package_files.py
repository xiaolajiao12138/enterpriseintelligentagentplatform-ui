from hashlib import sha256
import json

from sqlalchemy import text


def store_script(db, actor_id, version, content):
    db.execute(text("""
        INSERT INTO newplatform.script_package
          (id,resource_id,relative_path,sha256,interpreter,arguments_schema,uploaded_by,content_created_at,created_at,updated_at)
        VALUES (:id,:resourceId,:path,:sha256,:interpreter,:schema,:actor,:createdAt,now(),now())
    """), {**version, 'actor': actor_id, 'schema': json.dumps(version['argumentsSchema'], ensure_ascii=False)})
    db.execute(text("""
        INSERT INTO newplatform.script_argument (package_id,ordinal,argument_name,created_at,updated_at)
        SELECT :id,ordinal-1,name,now(),now() FROM unnest(CAST(:argumentOrder AS text[])) WITH ORDINALITY AS t(name,ordinal)
    """), version)
    store_content(db, 'script', {version['path']: content})


def store_skill(db, actor_id, version, files, archive):
    db.execute(text("""
        INSERT INTO newplatform.skill_package
          (id,resource_id,native_skill_id,skill_name,description,relative_root,zip_sha256,uploaded_by,created_at,updated_at)
        VALUES (:id,:resourceId,:skillId,:name,:description,:relativeRoot,:zipSha256,:actor,now(),now())
    """), {**version, 'actor': actor_id})
    db.execute(text("""
        INSERT INTO newplatform.skill_package_file (package_id,relative_path,sha256,size_bytes,created_at,updated_at)
        SELECT :id,row.path,row.digest,row.size,now(),now()
        FROM json_to_recordset(CAST(:rows AS json)) AS row(path text,digest text,size bigint)
    """), {'id': version['id'], 'rows': json.dumps([
        {'path': path, 'digest': digest, 'size': version['sizes'][path]} for path, digest in version['hashes'].items()
    ], ensure_ascii=False)})
    root = version['relativeRoot']
    store_content(db, 'skill', {**{root + '/' + path: body for path, body in files.items()},
                               root + '/source.zip': archive})


def store_content(db, category, items):
    db.execute(text("""
        INSERT INTO newplatform.platform_binary_content (category,content_key,content,size_bytes,sha256)
        SELECT :category,k,v,size,h FROM unnest(CAST(:keys AS text[]),CAST(:content AS bytea[]),
            CAST(:sizes AS bigint[]),CAST(:hashes AS text[])) AS rows(k,v,size,h)
    """), {'category': category, 'keys': list(items), 'content': list(items.values()),
           'sizes': [len(body) for body in items.values()], 'hashes': [sha256(body).hexdigest() for body in items.values()]})


def skill_metadata(db, version):
    package = db.execute(text("""
        SELECT id,resource_id,relative_root,zip_sha256 FROM newplatform.skill_package
        WHERE id=:id AND status_cd='VALID'
    """), {'id': version}).mappings().first()
    return package


def skill_files(db, version):
    return db.execute(text("""
        SELECT relative_path,sha256,size_bytes FROM newplatform.skill_package_file
        WHERE package_id=:id AND status_cd='VALID' ORDER BY relative_path
    """), {'id': version}).all()


def read_content(db, category, path):
    return db.execute(text("""
        SELECT content,size_bytes,sha256 FROM newplatform.platform_binary_content
        WHERE category=:category AND content_key=:path
    """), {'category': category, 'path': path}).first()
