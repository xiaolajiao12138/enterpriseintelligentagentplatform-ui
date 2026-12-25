from uuid import uuid4
from datetime import datetime, timezone

from sqlalchemy import text
from sqlalchemy.orm import Session

from repository.bootstrap import lock
from repository.organization_directory import SCOPE
from repository.user_directory import users_by_id
from service.local_session import SessionError


class DirectoryService:
    """接入目录精确查找；查询适配器由装配者注入，默认应用不加载外部凭证。"""

    def __init__(self, engine, lookup):
        self.engine, self.lookup = engine, lookup

    def resolve(self, field, identifier):
        total, rows = self.lookup(field, identifier, 1, 2)
        if total == 0 and not rows:
            if field == 'userId':
                with self.engine.begin() as db:
                    lock(db, 'user:' + identifier)
                    db.execute(text("""UPDATE newplatform.iam_user SET enabled=FALSE, row_version=row_version+1,
                        updated_at=CURRENT_TIMESTAMP WHERE id=:id AND profile_source='USERHUB' AND status_cd='VALID'"""),
                        {'id': identifier})
            raise SessionError(404, 'USERHUB_USER_UNAVAILABLE', '用户中心未找到该有效账号' if field == 'userName' else '用户中心未找到该有效人员')
        if total != 1 or len(rows) != 1 or rows[0].get(field, rows[0].get('id') if field == 'userId' else None) != identifier:
            if field == 'userId':
                raise SessionError(502, 'USERHUB_INVALID_RESPONSE', '按用户ID查询未返回唯一对应人员')
            raise SessionError(409, 'USERHUB_USER_AMBIGUOUS', '账号查询未得到唯一精确匹配，请使用真实用户ID')
        profiles, _ = self.synchronize(rows)
        return profiles[0]['id'], profiles[0]['username']

    @staticmethod
    def profile(row):
        user_id = row.get('userId') or row.get('id')
        if (not isinstance(user_id, str) or not user_id or user_id != user_id.strip() or len(user_id) > 240
                or user_id == 'star' or user_id.startswith(('system:', 'api-key:')) or row.get('id', user_id) != user_id):
            raise SessionError(502, 'USERHUB_RESPONSE_INVALID', '用户中心返回的人员标识无效')
        username = row.get('userName')
        display = row.get('displayName') or username or user_id
        department = row.get('departmentIds')
        if (username is not None and not isinstance(username, str) or not isinstance(display, str)
                or department is not None and (not isinstance(department, str) or ',' in department
                                                 or len(department) > 240 or department != department.strip())):
            raise SessionError(502, 'USERHUB_RESPONSE_INVALID', '用户中心返回的人员资料无效')
        return {'id': user_id, 'username': username, 'name': display, 'department': department}

    def synchronize(self, rows, seen=None):
        profiles = [self.profile(row) for row in rows]
        ids = [row['id'] for row in profiles]
        if len(set(ids)) != len(ids):
            raise SessionError(502, 'USERHUB_INVALID_RESPONSE', '同一用户页含重复ID')
        stats = {'skippedDeletedUserCount': 0, 'skippedDeletedDepartmentUserCount': 0,
                 'skippedUnavailableDepartmentUserCount': 0}
        deleted = set()
        if seen is not None and ids:
            if seen.intersection(ids):
                raise SessionError(502, 'USERHUB_INVALID_RESPONSE', '全量同步期间用户中心跨页返回重复人员，请重新执行全量同步')
            with self.engine.connect() as db:
                deleted = set(db.execute(text("SELECT id FROM newplatform.iam_user WHERE status_cd='DELETED' AND id=ANY(CAST(:ids AS text[]))"), {'ids': ids}).scalars())
        stats['skippedDeletedUserCount'] = len(deleted)
        ready, pending, department_cache = [], {}, {}
        for row in profiles:
            if row['id'] in deleted:
                continue
            department = row['department']
            if department not in department_cache:
                try:
                    department_cache[department] = self.missing_departments(department, full=seen is not None)
                except SessionError as exc:
                    if seen is None or exc.code not in ('USERHUB_DEPARTMENT_UNAVAILABLE', 'USERHUB_DEPARTMENT_DELETED'):
                        raise
                    department_cache[department] = exc.code
            value = department_cache[department]
            if isinstance(value, str):
                count = 'skippedDeletedDepartmentUserCount' if value.endswith('_DELETED') else 'skippedUnavailableDepartmentUserCount'
                stats[count] += 1
                continue
            pending.update((item['id'], item) for item in value)
            ready.append(row)
        if ready:
            with self.engine.begin() as db:
                lock(db, 'identity:userhub-directory')
                self.save_departments(db, pending.values())
                for row in sorted(ready, key=lambda entry: entry['id']):
                    self.save_profile(db, row)
        if seen is not None:
            seen.update(ids)
        return ready, stats

    @staticmethod
    def save_profile(db, params):
        user_id, department = params['id'], params['department']
        lock(db, 'user:' + user_id)
        lock(db, 'principal:' + user_id)
        existing = db.execute(text('SELECT profile_source,status_cd FROM newplatform.iam_user WHERE id=:id'), params).one_or_none()
        if existing is not None and (existing.profile_source != 'USERHUB' or existing.status_cd != 'VALID'):
            raise SessionError(403, 'USER_DISABLED', '人员当前不可用，请刷新人员状态')
        if department and not db.execute(text('''SELECT EXISTS(SELECT 1 FROM newplatform.iam_org WHERE id=:department
            AND status_cd='VALID' AND directory_present AND synced_at IS NOT NULL)'''), params).scalar_one():
            raise SessionError(502, 'USERHUB_DEPARTMENT_UNAVAILABLE', '用户所属部门尚未同步')
        db.execute(text('''INSERT INTO newplatform.iam_principal (id,principal_type,created_at,updated_at)
            VALUES (:id,'USER',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP) ON CONFLICT (id) DO NOTHING'''), params)
        principal_ok = db.execute(text("SELECT EXISTS(SELECT 1 FROM newplatform.iam_principal WHERE id=:id AND principal_type='USER' AND status_cd='VALID')"), params).scalar_one()
        if not principal_ok:
            raise SessionError(409, 'PRINCIPAL_TYPE_CONFLICT', '主体类型冲突')
        db.execute(text('''INSERT INTO newplatform.iam_user
            (id,user_name,display_name,enabled,profile_source,profile_synced_at,membership_synced_at,created_at,updated_at)
            VALUES (:id,:username,:name,TRUE,'USERHUB',CURRENT_TIMESTAMP,
                CASE WHEN CAST(:department AS text) IS NOT NULL THEN CURRENT_TIMESTAMP END,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
            ON CONFLICT (id) DO UPDATE SET user_name=EXCLUDED.user_name,display_name=EXCLUDED.display_name,
            enabled=TRUE,profile_synced_at=EXCLUDED.profile_synced_at,
            membership_synced_at=COALESCE(EXCLUDED.membership_synced_at,iam_user.membership_synced_at),
            row_version=iam_user.row_version+1,updated_at=CURRENT_TIMESTAMP'''), params)
        if department is not None:
            db.execute(text('''UPDATE newplatform.iam_user_org SET status_cd='DELETED',row_version=row_version+1,
                updated_at=CURRENT_TIMESTAMP WHERE user_id=:id AND org_id<>:department AND status_cd='VALID' '''), params)
            if department:
                db.execute(text('''INSERT INTO newplatform.iam_user_org (user_id,org_id,ordinal,created_at,updated_at)
                   VALUES (:id,:department,0,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP) ON CONFLICT (user_id,org_id)
                   DO UPDATE SET status_cd='VALID',ordinal=0,row_version=iam_user_org.row_version+1,
                   updated_at=CURRENT_TIMESTAMP WHERE iam_user_org.status_cd<>'VALID' OR iam_user_org.ordinal<>0'''), params)

    def search(self, *, page, size, query, field, org, actor):
        field = field if field and field.strip() else 'displayName'
        if field not in ('displayName', 'userName', 'workNo', 'userId'):
            raise SessionError(400, 'VALIDATION_FAILED', '查人字段须为姓名、账号、工号或用户ID')
        parameters = {'page': page, 'size': size}
        if query and query.strip():
            parameters[field] = query.strip()
        scope = None
        if org or not actor['platformAdmin']:
            with self.engine.connect() as db:
                if org and not actor['platformAdmin'] and not db.execute(text(SCOPE + ' SELECT EXISTS(SELECT 1 FROM scope WHERE id=:org)'),
                          {'roots': actor['orgIds'], 'org': org}).scalar_one():
                    raise SessionError(403, 'PERMISSION_DENIED', '组织不在当前组织范围：' + org)
                scope = set(db.execute(text(SCOPE + ' SELECT id FROM scope'), {'roots': [org] if org else actor['orgIds']}).scalars())
        if field in ('userId', 'userName') and parameters.get(field) == 'star':
            total = 1 if scope is None else 0
            items = users_by_id(self.engine, ['star']) if total and page == 1 else []
        elif scope == set():
            total, items = 0, []
        else:
            if scope is not None:
                parameters['departmentIds'] = ','.join(sorted(scope))
            total, records = self.lookup.users(parameters)
            if scope is not None and any(not isinstance(row.get('departmentIds'), str) or row['departmentIds'] not in scope for row in records):
                raise SessionError(502, 'USERHUB_INVALID_RESPONSE', '用户中心人员页含查询组织范围外或缺少所属部门的人员')
            profiles, _ = self.synchronize(records)
            items = users_by_id(self.engine, [row['id'] for row in profiles])
        return {'items': items, 'total': total, 'page': page, 'pageSize': size, 'totalPages': (total + size - 1) // size}

    def sync_users(self, batch):
        size = 100
        total, scanned, count, page = None, 0, 0, 1
        seen, skipped = set(), {'skippedDeletedUserCount': 0, 'skippedDeletedDepartmentUserCount': 0,
                                'skippedUnavailableDepartmentUserCount': 0}
        while True:
            current, rows = self.lookup.users({'page': page, 'size': size})
            if total is None:
                total = current
            if total != current or len(rows) != min(size, total - scanned):
                raise SessionError(502, 'USERHUB_INVALID_RESPONSE', '全量同步期间用户中心总数或分页条数变化，请重新执行全量同步')
            profiles, stats = self.synchronize([row for row in rows if row.get('userId') or row.get('id')], seen)
            count += len(profiles)
            for key in skipped:
                skipped[key] += stats[key]
            scanned += len(rows)
            if scanned == total:
                break
            page += 1
        if total and not seen:
            raise SessionError(502, 'USERHUB_INVALID_RESPONSE', '用户中心人员分页的全部记录均缺少 userId 和 id')
        return {'batchId': batch, 'syncedAt': datetime.now(timezone.utc).isoformat().replace('+00:00', 'Z'),
                'count': count, 'total': total, 'pages': page, 'skippedCount': scanned - count, **skipped}

    def sync_departments(self):
        query = getattr(self.lookup, 'departments', None)
        if query is None:
            raise SessionError(424, 'USERHUB_NOT_CONFIGURED', '请配置用户中心服务地址、认证方式及数据库凭证引用')
        batch = str(uuid4())
        synced_at = datetime.now(timezone.utc)
        departments = {}
        for source in query({}):
            identifier = self.department_id(source.get('id'))
            if not identifier or identifier != identifier.strip() or len(identifier) > 240 or identifier.startswith(('system:', 'api-key:')):
                raise SessionError(502, 'USERHUB_INVALID_RESPONSE', '部门标识无效')
            if identifier in departments:
                raise SessionError(502, 'USERHUB_INVALID_RESPONSE', '部门全量数据含重复ID')
            departments[identifier] = self.department_row(identifier, source, batch)
        if not departments:
            raise SessionError(502, 'USERHUB_INVALID_RESPONSE', '完整部门目录为空，本次保留现有目录')
        checked = set()
        for start in departments:
            current, path = start, set()
            while current is not None and current not in checked:
                if current in path:
                    raise SessionError(502, 'USERHUB_INVALID_RESPONSE', '部门父关系存在环')
                if current not in departments:
                    raise SessionError(502, 'USERHUB_INVALID_RESPONSE', '部门目录缺少真实父节点')
                path.add(current)
                current = departments[current]['parent']
            checked.update(path)
        with self.engine.begin() as db:
            lock(db, 'identity:userhub-directory')
            self.save_departments(db, departments.values(), synced_at=synced_at)
            db.execute(text('''UPDATE newplatform.iam_org SET directory_present=FALSE,
                row_version=row_version+1, updated_at=CURRENT_TIMESTAMP
                WHERE directory_source='USERHUB' AND status_cd='VALID' AND synced_at IS NOT NULL
                  AND sync_batch IS DISTINCT FROM :batch'''), {'batch': batch})
        return {'batchId': batch, 'syncedAt': synced_at.isoformat().replace('+00:00', 'Z'), 'count': len(departments)}

    @staticmethod
    def save_departments(db, departments, *, synced_at=None):
        statement = text('''INSERT INTO newplatform.iam_org
            (id,parent_id,name,org_type,enabled,directory_present,synced_at,sync_batch,created_at,updated_at,
             company_id,company_name,code,parent_name,description,full_name,state,level,is_leaf,deleted)
            VALUES (:id,:parent,:name,'DEPARTMENT',:enabled,TRUE,COALESCE(:at,CURRENT_TIMESTAMP),:batch,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,
             :companyId,:companyName,:code,:parentName,:description,:fullName,:state,:level,:isLeaf,:deleted)
            ON CONFLICT (id) DO UPDATE SET parent_id=EXCLUDED.parent_id,name=EXCLUDED.name,enabled=EXCLUDED.enabled,
            directory_present=TRUE,synced_at=EXCLUDED.synced_at,sync_batch=EXCLUDED.sync_batch,
            company_id=EXCLUDED.company_id,company_name=EXCLUDED.company_name,code=EXCLUDED.code,parent_name=EXCLUDED.parent_name,
            description=EXCLUDED.description,full_name=EXCLUDED.full_name,state=EXCLUDED.state,level=EXCLUDED.level,
            is_leaf=EXCLUDED.is_leaf,deleted=EXCLUDED.deleted,row_version=iam_org.row_version+1,updated_at=CURRENT_TIMESTAMP
            WHERE iam_org.status_cd='VALID' AND iam_org.directory_source='USERHUB' ''')
        for item in sorted(departments, key=lambda row: row['id']):
            if not db.execute(statement, {**item, 'at': synced_at}).rowcount:
                raise SessionError(404, 'NOT_FOUND', '记录不存在或已删除')

    def missing_departments(self, identifier, *, full=False):
        if not identifier:
            return []
        batch = 'lookup:' + str(uuid4())
        path, rows = set(), []
        while identifier:
            if identifier in path:
                raise SessionError(502, 'USERHUB_INVALID_RESPONSE', '部门父关系存在环')
            path.add(identifier)
            with self.engine.connect() as db:
                existing = db.execute(text('SELECT parent_id,status_cd,synced_at FROM newplatform.iam_org WHERE id=:id'),
                                      {'id': identifier}).one_or_none()
            if existing is not None and existing.status_cd == 'VALID' and existing.synced_at is not None:
                if not full:
                    break
                identifier = existing.parent_id
                continue
            if full and existing is not None and existing.status_cd == 'DELETED':
                raise SessionError(502, 'USERHUB_DEPARTMENT_DELETED', '用户所属部门或其祖先已删除')
            query = getattr(self.lookup, 'departments', None)
            matched = [] if query is None else [row for row in query({'id': identifier}) if self.department_id(row.get('id')) == identifier]
            if not matched:
                raise SessionError(502, 'USERHUB_DEPARTMENT_UNAVAILABLE', '用户所属部门或其祖先未能完整取得')
            if len(matched) != 1:
                raise SessionError(502, 'USERHUB_INVALID_RESPONSE', '部门补查返回重复ID')
            row = self.department_row(identifier, matched[0], batch)
            rows.append(row)
            identifier = row['parent']
        return rows

    def department_row(self, identifier, source, batch):
        name, parent = source.get('name'), self.department_id(source.get('parentId'))
        if not isinstance(name, str) or not name.strip():
            raise SessionError(502, 'USERHUB_INVALID_RESPONSE', '部门名称缺失')
        if (source.get('parentId') not in (None, '') and not parent
                or parent and (len(parent) > 240 or parent != parent.strip() or parent.startswith(('system:', 'api-key:')))):
            raise SessionError(502, 'USERHUB_INVALID_RESPONSE', '部门父标识无效')
        fields = {'companyId': self.department_id(source.get('companyId')) if source.get('companyId') is not None else None}
        for key in ('companyName', 'code', 'parentName', 'description', 'fullName', 'state', 'level', 'isLeaf', 'deleted'):
            value = source.get(key)
            expected = int if key in ('level', 'isLeaf', 'deleted') else str
            if value is not None and type(value) is not expected:
                raise SessionError(502, 'USERHUB_INVALID_RESPONSE', f'{key}目录字段类型无效')
            fields[key] = value
        return {**fields, 'id': identifier, 'parent': parent or None, 'name': name, 'batch': batch,
                'enabled': fields['state'] != '0' and fields['deleted'] != 1}

    @staticmethod
    def department_id(value):
        return str(value) if type(value) is int else value if isinstance(value, str) else ''
