from sqlalchemy import text

from service.local_session import SessionError


class AdminBundleTransfer:
    """角色写入口只接受平台管理员，仍须校验当前资源、动作和发布依赖。"""

    def __init__(self, db):
        self.db = db
        self.resources = {}
        self.graphs = {}

    def resource(self, identifier):
        if identifier not in self.resources:
            self.resources[identifier] = self.db.execute(text('''
                SELECT r.owner_principal_id,r.lifecycle_status,r.published_version,
                       COALESCE(d.name,p.name,r.id) AS name
                FROM newplatform.asset_resource r
                LEFT JOIN newplatform.asset_revision d ON d.resource_id=r.id AND d.revision_kind='DRAFT' AND d.status_cd='VALID'
                LEFT JOIN newplatform.asset_revision p ON p.id=r.published_revision_id
                WHERE r.id=:id AND r.status_cd='VALID'
            '''), {'id': identifier}).one_or_none()
        return self.resources[identifier]

    def published_graph(self, root, *, candidate=None):
        if candidate is None and root in self.graphs:
            return self.graphs[root]
        versions = {}
        stack = set()

        def collect(identifier, pinned, depth):
            if depth > 16:
                raise SessionError(400, 'DEPENDENCY_DEPTH_EXCEEDED', '资源依赖层级过深')
            if identifier in stack:
                raise SessionError(400, 'DEPENDENCY_CYCLE', '资源依赖包含循环')
            current = self.resource(identifier)
            if current is None:
                raise SessionError(409, 'DEPENDENCY_UNAVAILABLE', '绑定依赖已删除或不存在：' + identifier)
            if current.lifecycle_status == 'DISABLED':
                raise SessionError(409, 'RESOURCE_DISABLED', '绑定资源已停用')
            version = pinned if pinned is not None else current.published_version or 0
            if identifier in versions:
                if versions[identifier] != version:
                    raise SessionError(409, 'DEPENDENCY_VERSION_CONFLICT', '同一运行的依赖版本冲突，请统一依赖发布版本')
                return
            if version < 1:
                raise SessionError(409, 'RESOURCE_NOT_PUBLISHED', '绑定资源尚未发布：' + current.name)
            revision = self.db.execute(text('''
                SELECT id,status_cd,revision_kind FROM newplatform.asset_revision
                WHERE id=:legacy OR (resource_id=:resource AND published_version=:version AND revision_kind='PUBLISHED')
                ORDER BY (id=:legacy) DESC LIMIT 1
            '''), {'legacy': f'{identifier}:{version}', 'resource': identifier, 'version': version}).one_or_none()
            if revision is None or revision.status_cd != 'VALID' or revision.revision_kind == 'DRAFT':
                raise SessionError(404, 'NOT_FOUND', '记录不存在或已删除')
            dependencies = self.db.execute(text('''
                SELECT target_resource_id,target_published_version,binding_role FROM newplatform.asset_dependency
                WHERE revision_id=:id AND status_cd='VALID' ORDER BY ordinal
            '''), {'id': revision.id}).all()
            targets = dict.fromkeys(row.target_resource_id for row in dependencies if row.binding_role != 'VERSION_ONLY')
            pins = {row.target_resource_id: row.target_published_version for row in dependencies if row.target_published_version is not None}
            stack.add(identifier)
            for target in targets:
                collect(target, pins.get(target), depth + 1)
            stack.remove(identifier)
            versions[identifier] = version

        if candidate is None:
            collect(root, None, 0)
            self.graphs[root] = versions
        else:
            stack.add(root)
            for identifier, version in candidate.items():
                collect(identifier, version, 1)
        return versions

    def require(self, bundle, actions, subject_type, subject_id):
        if not bundle['resources']:
            if not bundle['menus']:
                raise SessionError(409, 'RESOURCE_BUNDLE_EMPTY', '资源包暂无有效内容')
            if actions != ['USE']:
                raise SessionError(400, 'VALIDATION_FAILED', '纯菜单资源包仅支持USE菜单访问')
        for member in bundle['resources']:
            identifier = member['id']
            current = self.resource(identifier)
            if current is None:
                raise SessionError(404, 'NOT_FOUND', '记录不存在或已删除')
            # 管理员拥有有效资源的 ASSIGN 等动作，唯有停用资源仍禁止 USE。
            private_target = subject_type == 'USER' and current.owner_principal_id == subject_id
            if not private_target and (current.published_version or 0) > 0 and ('USE' in actions or 'EDIT' in actions):
                self.published_graph(identifier)
            if 'USE' in actions and current.lifecycle_status == 'DISABLED':
                raise SessionError(403, 'PERMISSION_DENIED', f'没有资源「{current.name}」的USE权限')


