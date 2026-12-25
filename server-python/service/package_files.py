from datetime import datetime, timezone
from hashlib import sha256
from io import BytesIO
import json
from pathlib import PureWindowsPath
from posixpath import normpath
import re
from stat import S_ISLNK
from uuid import uuid4
from zipfile import BadZipFile, ZipFile

import yaml
from sqlalchemy import text

from repository.bootstrap import lock
from repository.model_resources import directory_row, snapshots, write_snapshot
from repository.package_files import read_content, skill_files, skill_metadata, store_script, store_skill
from service.local_session import SessionError
from service.model_resources import record_audit, require


MIB = 1024 * 1024
SCRIPT_EXTENSIONS = {'python3': 'py', 'node': 'js', 'bash': 'sh'}


def package_invalid(message):
    raise SessionError(422, 'VALIDATION_FAILED', message)


def upload_metadata(raw):
    try:
        value = json.loads(raw)
    except (ValueError, TypeError):
        package_invalid('metadata必须为JSON对象')
    if not isinstance(value, dict):
        package_invalid('metadata必须为JSON对象')
    return value


def skill_archive(archive):
    if not archive or len(archive) > 32 * MIB:
        package_invalid('Skill ZIP须小于32MiB')
    entries, normalized = {}, set()
    total = 0
    try:
        with ZipFile(BytesIO(archive)) as source:
            for entry in source.infolist():
                name = entry.orig_filename
                if '\\' in name or '\0' in name or S_ISLNK(entry.external_attr >> 16):
                    package_invalid('ZIP路径无效')
                canonical = normpath(name)
                if name.startswith('/') or PureWindowsPath(name).drive or canonical == '..' or canonical.startswith('../'):
                    package_invalid('路径越出能力目录')
                if entry.is_dir():
                    continue
                if len(entries) >= 1000 or name in entries:
                    package_invalid('ZIP文件过多或重名')
                if canonical in normalized:
                    package_invalid('ZIP包含保留路径或重复文件路径')
                if entry.file_size > 16 * MIB or total + entry.file_size > 64 * MIB:
                    package_invalid('Skill解压大小超限')
                with source.open(entry) as part:
                    body = part.read(16 * MIB + 1)
                total += len(body)
                if len(body) > 16 * MIB or total > 64 * MIB:
                    package_invalid('Skill解压大小超限')
                entries[name] = body
                normalized.add(canonical)
    except (BadZipFile, RuntimeError, EOFError, OSError, NotImplementedError):
        raise SessionError(422, 'SKILL_IMPORT_FAILED', 'Skill ZIP读取或保存失败') from None

    manifests = [path for path in entries if path == 'SKILL.md' or path.endswith('/SKILL.md')]
    if len(manifests) != 1:
        package_invalid('ZIP必须包含唯一SKILL.md')
    manifest = manifests[0]
    prefix = manifest[:-len('SKILL.md')]
    if any(not path.startswith(prefix) for path in entries):
        package_invalid('ZIP包含Skill目录外文件')
    files, paths = {}, set()
    for path, body in entries.items():
        relative = path[len(prefix):]
        canonical = normpath(relative)
        if canonical == '..' or canonical.startswith('../') or relative.startswith('/'):
            package_invalid('路径越出能力目录')
        if (canonical in ('.', 'source.zip') or canonical.startswith('source.zip/')
                or canonical in paths or len(relative.encode('utf-8')) > 2011):
            package_invalid('ZIP包含保留路径或重复文件路径')
        paths.add(canonical)
        files[relative] = body
    for path in paths:
        components = path.split('/')
        if any('/'.join(components[:index]) in paths for index in range(1, len(components))):
            package_invalid('ZIP文件路径与目录冲突')
    content = entries[manifest].decode('utf-8', errors='replace')
    if not content.strip():
        package_invalid('SKILL.md不能为空')
    front = re.fullmatch(r'\s*---[ \t]*\r?\n(.*?)\r?\n---[ \t]*\r?\n(.*)', content, flags=re.S)
    try:
        metadata = yaml.safe_load(front[1]) if front else None
    except yaml.YAMLError:
        metadata = None
    if (not isinstance(metadata, dict) or not front[2].strip() or
            any(not isinstance(metadata.get(key), str) or not metadata[key].strip() for key in ('name', 'description'))):
        package_invalid('SKILL.md须包含原生name、description YAML元数据与正文')
    return files, metadata['name'].strip(), metadata['description'].strip()


def upload_package(engine, actor, kind, identifier, content, raw_metadata):
    metadata = upload_metadata(raw_metadata)
    if kind == 'SKILL':
        identifier = metadata.get('resourceId')
        if not isinstance(identifier, str) or not identifier.strip():
            package_invalid('请先创建SKILL资源并提供resourceId')
    with engine.connect() as db:
        row = directory_row(db, identifier)
        require(db, row, actor, identifier, 'EDIT')
        if row['resource_type'] != kind:
            package_invalid('只能给SCRIPT资源上传脚本' if kind == 'SCRIPT' else '资源类型必须为SKILL')

    version_id = str(uuid4())
    version = {'id': version_id, 'resourceId': identifier}
    if kind == 'SCRIPT':
        interpreter = metadata.get('interpreter') if metadata.get('interpreter') is not None else 'python3'
        if not isinstance(interpreter, str) or interpreter not in SCRIPT_EXTENSIONS:
            package_invalid('仅支持python3/node/bash固定入口')
        if not content or len(content) > 4 * MIB:
            package_invalid('脚本须为1字节至4MiB')
        schema = metadata.get('argumentsSchema')
        if not isinstance(schema, dict) or not schema:
            package_invalid('必须提供argumentsSchema')
        order = metadata.get('argumentOrder')
        if order is not None and not isinstance(order, list):
            package_invalid('argumentOrder必须为数组')
        version.update(path=f'{version_id}/main.{SCRIPT_EXTENSIONS[interpreter]}',
                       sha256=sha256(content).hexdigest(), interpreter=interpreter, argumentsSchema=schema,
                       argumentOrder=[str(value) for value in order or []],
                       createdAt=datetime.now(timezone.utc).isoformat().replace('+00:00', 'Z'))
        config = {'kind': 'SCRIPT', 'scriptVersionId': version_id, 'argumentsSchema': schema}
        action = 'SCRIPT_VERSION_UPLOADED'
    else:
        files, name, description = skill_archive(content)
        version.update(name=name, description=description, relativeRoot=version_id,
                       skillId=f'{name}_platform_{version_id}', zipSha256=sha256(content).hexdigest(),
                       hashes={path: sha256(body).hexdigest() for path, body in files.items()},
                       sizes={path: len(body) for path, body in files.items()})
        config = {'skillVersionId': version_id}
        action = 'SKILL_PACKAGE_IMPORTED'

    with engine.begin() as db:
        lock(db, 'resource:' + identifier)
        row = directory_row(db, identifier)
        require(db, row, actor, identifier, 'EDIT')
        before = snapshots(db, [row['draft_id']])[row['draft_id']]
        data = {**before, 'config': {**before['config'], **config}}
        if kind == 'SCRIPT':
            store_script(db, actor['userId'], version, content)
        else:
            store_skill(db, actor['userId'], version, files, content)
        pins = dict(db.execute(text("""
            SELECT target_resource_id,target_revision_id FROM newplatform.asset_dependency
            WHERE revision_id=:id AND status_cd='VALID' AND target_revision_id IS NOT NULL
        """), {'id': row['draft_id']}).all())
        write_snapshot(db, identifier, row['owner_principal_id'], row['draft_id'], 'DRAFT', data, pins, replace=True)
        saved = db.execute(text("""UPDATE newplatform.asset_resource SET row_version=row_version+1,updated_at=now()
            WHERE id=:id RETURNING id,row_version"""), {'id': identifier}).mappings().one()
        record_audit(db, actor, action, saved, before, data, {}, package_id=version_id)

    result = {'resourceId': identifier, 'version': version, 'status': 'DRAFT'}
    if kind == 'SCRIPT':
        result['message'] = '固定脚本已保存，请通过资源发布启用该版本'
    return result


def verified_content(db, key):
    row = read_content(db, 'skill', key)
    if row is None:
        raise SessionError(404, 'CONTENT_NOT_FOUND', '数据库正文不存在')
    body = bytes(row.content)
    if len(body) != row.size_bytes or sha256(body).hexdigest() != row.sha256:
        raise SessionError(500, 'CONTENT_INTEGRITY_FAILED', '数据库正文大小或SHA-256校验失败')
    return body, row.sha256


def view_skill(engine, actor, identifier, mode, version_id=None, path=None):
    with engine.connect() as db:
        row = directory_row(db, identifier)
        require(db, row, actor, identifier, 'VIEW')
        if row['resource_type'] != 'SKILL':
            package_invalid('资源类型必须为SKILL')
        if not version_id or not version_id.strip():
            draft = snapshots(db, [row['draft_id']])[row['draft_id']]
            version_id = draft['config'].get('skillVersionId')
        package = skill_metadata(db, version_id)
        if package is None:
            raise SessionError(404, 'NOT_FOUND', '记录不存在或已删除')
        if package['resource_id'] != identifier:
            raise SessionError(403, 'PERMISSION_DENIED', 'Skill版本不属于当前资源')
        root = package['relative_root'] or version_id
        if mode == 'package':
            body, digest = verified_content(db, root + '/source.zip')
            if digest != package['zip_sha256']:
                raise SessionError(409, 'SKILL_INTEGRITY_FAILED', '原包哈希不一致')
            return body
        files = {item.relative_path: item for item in skill_files(db, version_id)}
        if mode == 'files':
            manifest = next((p for p in files if p == 'SKILL.md' or p.endswith('/SKILL.md')), None)
            if manifest is None:
                raise SessionError(409, 'SKILL_INTEGRITY_FAILED', 'Skill版本缺少SKILL.md正文')
            return {'versionId': version_id, 'skillPath': manifest,
                    'files': [{'path': relative, 'size': item.size_bytes if item.size_bytes is not None
                               else len(verified_content(db, root + '/' + relative)[0])}
                              for relative, item in sorted(files.items())]}
        if path not in files:
            raise SessionError(404, 'NOT_FOUND', 'Skill包内不存在该文件')
        body, digest = verified_content(db, root + '/' + path)
        item = files[path]
        if digest != item.sha256 or item.size_bytes is not None and len(body) != item.size_bytes:
            raise SessionError(409, 'SKILL_INTEGRITY_FAILED', 'Skill资源完整性校验失败')
        response = {'path': path, 'size': len(body), 'previewable': False}
        if len(body) > 512 * 1024:
            return {**response, 'reason': '文件超过512 KiB，请下载压缩包查看'}
        try:
            content = body.decode('utf-8')
        except UnicodeDecodeError:
            content = None
        if content is None or '\0' in content:
            return {**response, 'reason': '文件不是UTF-8文本，请下载压缩包查看'}
        return {**response, 'previewable': True, 'content': content}
