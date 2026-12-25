from datetime import datetime, timezone
from uuid import uuid4

from sqlalchemy import text
from sqlalchemy.exc import SQLAlchemyError

from repository.audit_chain import append_operation_audit
from repository.bootstrap import lock
from repository.model_resources import (
    DEFINITIONS, GRAPH_REFERENCES, HTTP_REQUEST_FIELDS, KNOWLEDGE_REFERENCES, MCP_FIELDS, META, MODEL_FIELDS, TOOL_FIELDS, bundle_rows, directory_row, historical_dependencies, manages, snapshots, write_snapshot,
)
from service.agent_assets import avatar_url, validate_agent_config, validate_avatar_reference
from service.capabilities import validate_mcp_config, validate_tool_config
from service.http_requests import (
    require_gims_signing_authority,
    validate_http_request_config,
    validate_http_request_draft,
)
from service.local_session import SessionError
from service.knowledge_configuration import require_plain_knowledge, validate_knowledge_config
from service.resource_transfer import AdminBundleTransfer
from service.tool_schema import validate_schema
from service.workflows import graph


ACTIONS = ('USE', 'VIEW', 'EDIT', 'PUBLISH', 'ASSIGN')
NUMERIC_FIELDS = {'maxTokens', 'contextWindow', 'temperature', 'dimension', 'timeoutSeconds', 'maxSteps'}


def invalid(message):
    raise SessionError(400, 'VALIDATION_FAILED', message)


def reject_secrets(value):
    if isinstance(value, dict):
        for key, child in value.items():
            if (key.replace('_', '').lower() in {'apikey', 'vectorapikey', 'password', 'token', 'secret',
                                                 'authorization', 'cookie'}
                    and child is not None and str(child).strip()):
                invalid('敏感凭证请使用credentialRef引用')
            reject_secrets(child)
    elif isinstance(value, list):
        for child in value:
            reject_secrets(child)


def _validate_knowledge_policy(db, actor, config, project_authorizer):
    """对齐 KnowledgePolicyService.requireProject：装配授权器时校验策略资源与项目归属，否则保持旧的拒绝语义。"""
    if project_authorizer is None:
        validate_knowledge_config(config)
        return
    # 延迟导入避免 knowledge_runtime -> knowledge_extras -> model_resources 的循环依赖
    from service.knowledge_runtime import validate_knowledge_policy_access
    validate_knowledge_policy_access(db, actor, config, project_authorizer=project_authorizer)
    validate_knowledge_config(config, allow_policy=True)


def fields(db, actor, identifier, body, old, project_authorizer=None):
    data = dict(old or {'id': identifier, 'type': body['type'], 'status': 'DRAFT', 'publishedVersion': 0})
    data.update({key: body[key] for key in (*META, 'tags', 'config') if key in body})
    name = str(data.get('name') or '').strip()
    if not 1 <= len(name.encode('utf-16-le')) // 2 <= 160:
        invalid('资源名称需为1至160字')
    data['name'] = name
    for key in ('category', 'emoji', 'versionNotes'):
        data[key] = str(data.get(key) or '').strip()
    data['description'] = str(data.get('description') or '')
    tags = data.get('tags') or []
    if not isinstance(tags, list):
        invalid('tags 必须为数组')
    data['tags'] = list(dict.fromkeys(str(tag).strip() for tag in tags if str(tag).strip()))
    if len(data['tags']) > 5:
        invalid('最多设置5个标签')
    org = data.get('ownerOrgId')
    if org is None:
        org = actor['orgIds'][0] if actor['orgIds'] else ''
    if not isinstance(org, str):
        org = str(org)
    if org.strip() and (old is None or 'ownerOrgId' in body or org != old.get('ownerOrgId')):
        if not manages(db, actor, 'ORG', org):
            raise SessionError(403, 'PERMISSION_DENIED', '组织不在当前组织范围：' + org)
        if not db.execute(text("""SELECT 1 FROM newplatform.iam_org WHERE id=:id AND enabled
            AND directory_present AND synced_at IS NOT NULL AND status_cd='VALID'"""), {'id': org}).scalar():
            raise SessionError(404, 'NOT_FOUND', '记录不存在或已删除')
    data['ownerOrgId'] = org
    config = data.get('config') or {}
    if not isinstance(config, dict):
        invalid('config 必须为对象')
    reject_secrets(config)
    if data['type'] == 'TOOL':
        kind = config.get('kind')
        if kind not in (None, '', 'HTTP', 'JAVA', 'SCRIPT', 'WEB_SEARCH', 'HTTP_REQUEST', 'KNOWLEDGE_POLICY'):
            invalid('工具类型须为 HTTP、JAVA、SCRIPT、WEB_SEARCH、HTTP_REQUEST 或 KNOWLEDGE_POLICY')
        if kind in (None, '', 'HTTP') and config.get('httpRequestId'):
            invalid('普通 HTTP 工具不能配置 HTTP 请求能力引用')
        if config.get('timeoutSeconds') is not None and (
                not isinstance(config['timeoutSeconds'], (float, int)) or isinstance(config['timeoutSeconds'], bool)):
            invalid('工具超时配置格式不合法')
        if config.get('outputSchema') is not None and not isinstance(config['outputSchema'], dict):
            invalid('outputSchema 必须为对象')
        validate_schema(config.get('inputSchema'))
        data['config'] = {key: config[key] for key in TOOL_FIELDS if key in config}
        for ref_key in ('httpRequestId', 'scriptId'):
            if ref_key in data['config'] and data['config'][ref_key] is not None:
                data['config'][ref_key] = str(data['config'][ref_key]).strip()
        if data['config'].get('readOnly') is not None:
            data['config']['readOnly'] = str(config['readOnly']).lower() == 'true'
    elif data['type'] == 'MODEL':
        caps = config.get('capabilities') or []
        if not isinstance(caps, list):
            invalid('capabilities 必须为数组')
        if any(key in NUMERIC_FIELDS and value is not None and
               (not isinstance(value, (float, int)) or isinstance(value, bool)) for key, value in config.items()):
            invalid('模型数值配置格式不合法')
        data['config'] = {**{key: config[key] for key in MODEL_FIELDS if key in config},
                          'capabilities': list(dict.fromkeys(map(str, caps)))}
    elif data['type'] == 'HTTP_REQUEST':
        validate_http_request_draft(config)
        require_gims_signing_authority(actor, config)
        data['config'] = {key: config[key] for key in HTTP_REQUEST_FIELDS if key in config}
    elif data['type'] == 'MCP':
        if config.get('timeoutSeconds') is not None and (
                not isinstance(config['timeoutSeconds'], (float, int)) or isinstance(config['timeoutSeconds'], bool)):
            invalid('MCP 超时配置格式不合法')
        data['config'] = {key: config[key] for key in MCP_FIELDS if key in config}
        if 'allowedTools' in config:
            allowed = config['allowedTools']
            if allowed is not None and not isinstance(allowed, list):
                invalid('allowedTools 必须为数组')
            data['config']['allowedTools'] = list(dict.fromkeys(str(item).strip() for item in (allowed or []) if str(item).strip()))
        if 'tools' in config and isinstance(config['tools'], list):
            data['config']['tools'] = config['tools']
        if data['config'].get('readOnly') is not None:
            data['config']['readOnly'] = str(config['readOnly']).lower() == 'true'
    else:
        _, config_fields, _ = DEFINITIONS[data['type']]
        data['config'] = {key: config[key] for key in config_fields if key in config}
        if data['type'] == 'AGENT':
            validate_agent_config(config)
            for key in ('modelId', 'avatarFileId'):
                if key in data['config'] and data['config'][key] is not None:
                    data['config'][key] = str(data['config'][key]).strip()
            new_avatar = str(data['config'].get('avatarFileId') or '').strip()
            old_avatar = str((old or {}).get('config', {}).get('avatarFileId') or '').strip()
            if new_avatar and new_avatar != old_avatar:
                validate_avatar_reference(db, actor, new_avatar)
        if data['type'] == 'WORKFLOW':
            graph(config)
            data['config'].update(nodes=config.get('nodes', []), edges=config.get('edges', []))
        if data['type'] == 'KNOWLEDGE':
            if project_authorizer is None:
                require_plain_knowledge((old or {}).get('config', {}))
            _validate_knowledge_policy(db, actor, config, project_authorizer)
            for key in KNOWLEDGE_REFERENCES:
                if key in data['config'] and data['config'][key] is not None:
                    data['config'][key] = str(data['config'][key]).strip()
            if config.get('keywordFallback') is not None:
                data['config']['keywordFallback'] = str(config['keywordFallback']).lower() == 'true'
        if data['type'] == 'GRAPH':
            for key in GRAPH_REFERENCES:
                if key in data['config'] and data['config'][key] is not None:
                    data['config'][key] = str(data['config'][key]).strip()
        if data['type'] == 'SCRIPT':
            validate_schema(config.get('argumentsSchema'))
            if config.get('timeoutSeconds') is not None and (
                    not isinstance(config['timeoutSeconds'], (float, int)) or isinstance(config['timeoutSeconds'], bool)):
                invalid('脚本超时配置格式不合法')
            if data['config'].get('readOnly') is not None:
                data['config']['readOnly'] = str(config['readOnly']).lower() == 'true'
    bindings = body.get('explicitBindings', body.get('bindings', data.get('explicitBindings'))) or []
    if not isinstance(bindings, list):
        invalid('bindings 必须为数组')
    bindings = list(dict.fromkeys(str(value) for value in bindings if str(value).strip()))
    workflow_deps = []
    if data['type'] == 'WORKFLOW':
        from service.workflow_ai_nodes import collect_workflow_dependencies
        workflow_deps = collect_workflow_dependencies(data['config'])
    tool_deps = []
    if data['type'] == 'TOOL':
        if data['config'].get('kind') == 'HTTP_REQUEST' and data['config'].get('httpRequestId'):
            tool_deps.append(data['config']['httpRequestId'])
        if data['config'].get('kind') == 'SCRIPT' and data['config'].get('scriptId'):
            tool_deps.append(data['config']['scriptId'])
    targets = list(dict.fromkeys([
        *bindings,
        *([data['config']['modelId']] if data['type'] == 'AGENT' and data['config'].get('modelId') else []),
        *(data['config'][key] for key in KNOWLEDGE_REFERENCES if data['type'] == 'KNOWLEDGE' and data['config'].get(key)),
        *(data['config'][key] for key in GRAPH_REFERENCES if data['type'] == 'GRAPH' and data['config'].get(key)),
        *tool_deps,
        *workflow_deps,
    ]))
    for target_id in targets:
        if target_id == identifier:
            invalid('资源不能依赖自己')
        target = directory_row(db, target_id)
        if target is None and target_id not in data.get('bindings', []):
            raise SessionError(404, 'NOT_FOUND', '记录不存在或已删除')
        if target and target['resource_type'] == 'HTTP_REQUEST':
            allowed_ref = (
                data['type'] == 'TOOL'
                and data['config'].get('kind') == 'HTTP_REQUEST'
                and target_id == data['config'].get('httpRequestId')
                and target_id not in bindings
            )
            if not allowed_ref:
                invalid('HTTP请求能力请通过引用工具绑定，不能作为通用能力直接绑定')
        if target and target['resource_type'] == 'TOOL' and db.execute(text("""
            SELECT 1 FROM newplatform.tool_definition WHERE revision_id=:id
              AND tool_kind='KNOWLEDGE_POLICY' AND status_cd='VALID'
        """), {'id': target['draft_id']}).scalar():
            if not (data['type'] == 'KNOWLEDGE' and target_id == data['config'].get('policyResourceId')
                    and target_id not in bindings):
                invalid('知识策略资源只能通过知识库策略字段绑定')
        if target_id not in data.get('bindings', []):
            if data['type'] != 'AGENT' and target_id in bindings and target and target['resource_type'] == 'AGENT':
                invalid('请从智能体配置中绑定能力，不支持从能力反向绑定智能体')
            require(db, target, actor, target_id, 'USE')
    data['explicitBindings'], data['bindings'] = bindings, targets
    data.setdefault('bindingVersions', {})
    return data


def resource_actions(row, actor, grants):
    if not row or actor['apiKeyId']:
        return []
    all_actions = actor['platformAdmin'] or row['owner_principal_id'] == actor['userId']
    return [action for action in ACTIONS if (all_actions or action in grants)
            and (action != 'USE' or row['lifecycle_status'] != 'DISABLED')]


def require(db, row, actor, identifier, action):
    actions = current_actions(db, row, actor, identifier)
    if action not in actions:
        name = row['draft_name'] if row and row['draft_name'] else identifier
        raise SessionError(403, 'PERMISSION_DENIED', f'没有资源「{name}」的{action}权限')
    return actions


def freeze_dependencies(db, actor, row, data):
    identifier = row['id']
    pins, versions, direct = {}, {}, {}
    for target in data['bindings']:
        if target == identifier:
            invalid('资源不能依赖自己')
        current = directory_row(db, target)
        if current is None:
            raise SessionError(404, 'NOT_FOUND', '记录不存在或已删除')
        if not current['published_version']:
            raise SessionError(409, 'RESOURCE_NOT_PUBLISHED', '依赖尚未发布')
        direct[target] = current
        pins[target], versions[target] = current['published_revision_id'], current['published_version']
    graph = AdminBundleTransfer(db).published_graph(identifier, candidate=versions)
    added = graph.keys() - historical_dependencies(db, row['published_revision_id'])
    audiences = {(a.subject_type, a.subject_id) for a in bundle_rows(db, [identifier], actor, audience=True)
                 if a.action_code in {'USE', 'EDIT'} and (a.subject_type, a.subject_id) != ('USER', row['owner_principal_id'])}
    if actor['userId'] != row['owner_principal_id']:
        audiences.add(('USER', row['owner_principal_id']))
    if not audiences:
        for target in data['bindings']:
            if not row['published_version'] or target in added:
                require(db, direct[target], actor, target, 'USE')
    elif added:
        if not actor['platformAdmin'] and 'AUTHORIZATION_ASSIGN' not in actor['capabilities']:
            raise SessionError(403, 'PERMISSION_DENIED', '缺少平台能力：AUTHORIZATION_ASSIGN')
        for kind, subject in sorted(audiences):
            if not manages(db, actor, kind, subject):
                raise SessionError(403, 'SHARED_DEPENDENCY_SCOPE_DENIED', '新增依赖将影响管理范围外的受众：' + subject)
        for target in sorted(added):
            current = direct.get(target) or directory_row(db, target)
            require(db, current, actor, target, 'USE')
            require(db, current, actor, target, 'ASSIGN')
    data['bindingVersions'] = versions
    return pins


def record_audit(db, actor, action, row, before, data, pins, *, package_id=None):
    changes = [{'field': key, 'before': before.get(key), 'after': data[key]} for key in ('name', 'status', 'ownerOrgId')
               if before.get(key) != data[key]]
    changed = [key for key in ('description', 'category', 'tags', 'emoji', 'versionNotes', 'bindings', 'explicitBindings')
               if before and before.get(key) != data[key]]
    if before:
        changed.extend('config.' + key for key in sorted(before['config'].keys() | data['config'].keys())
                       if before['config'].get(key) != data['config'].get(key))
    dependencies = db.execute(text("""SELECT resource_id,resource_type,name,published_version
        FROM newplatform.asset_revision WHERE id=ANY(:ids)"""), {'ids': list(pins.values())}).all() if pins else []
    operation = {'schemaVersion': 1, 'actorName': actor['displayName'], 'outcome': 'SUCCEEDED', 'errorCode': None,
                 'target': {'type': data['type'], 'id': row['id'], 'name': data['name'], 'recordVersion': row['row_version'],
                            'publishedVersion': data['publishedVersion'] or None, 'nameSource': None},
                 'changes': changes if package_id is None else None, 'changedFields': changed if package_id is None else None,
                 'dependencies': [{'id': dep.resource_id, 'type': dep.resource_type, 'name': dep.name,
                                   'publishedVersion': dep.published_version} for dep in dependencies] if package_id is None else None,
                 'maintenance': {'packageVersionId': package_id, 'toolCount': None} if package_id else None,
                 **dict.fromkeys(('assignment', 'bundles', 'affectedAudiences'))}
    try:
        append_operation_audit(db, actor, action, operation, {})
    except (SQLAlchemyError, ValueError):
        raise SessionError(503, 'OPERATION_AUDIT_WRITE_FAILED', '操作审计写入失败，本次操作已回滚') from None


def resource_write(engine, actor, mode, body, identifier=None, *, project_authorizer=None):
    create = mode == 'create'
    if create:
        if actor['apiKeyId'] or (body.get('type') != 'KNOWLEDGE' and not actor['platformAdmin']
                                 and 'RESOURCE_CREATE' not in actor['capabilities']):
            raise SessionError(403, 'PERMISSION_DENIED', '缺少平台能力：RESOURCE_CREATE')
        if body.get('type') not in tuple(DEFINITIONS):
            invalid('当前 Python 资源写入支持 AGENT、MODEL、TOOL、SCRIPT、SKILL、MCP、WORKFLOW、KNOWLEDGE、GRAPH 和 HTTP_REQUEST')
        identifier = str(uuid4())
    if identifier in ('system-attachment-embedding', 'system-attachment-vision') or (
            create and body.get('id') in ('system-attachment-embedding', 'system-attachment-vision')):
        raise SessionError(403, 'ATTACHMENT_MODEL_MANAGED', '附件模型由服务端YAML维护，不能通过普通资源接口改写')
    with engine.begin() as db:
        lock(db, 'resource:' + identifier)
        row = directory_row(db, identifier)
        actions = list(ACTIONS) if create else require(db, row, actor, identifier, 'PUBLISH' if mode == 'publish' else 'EDIT')
        if not create and row['resource_type'] not in DEFINITIONS:
            invalid('当前 Python 资源写入支持 AGENT、MODEL、TOOL、SCRIPT、SKILL、MCP、WORKFLOW、KNOWLEDGE、GRAPH 和 HTTP_REQUEST')
        before = snapshots(db, [row['draft_id']])[row['draft_id']] if row else {}
        if row:
            before.update(status=row['lifecycle_status'], publishedVersion=row['published_version'])
        expected = body.get('recordVersion')
        if row and expected is not None and expected != row['row_version']:
            message = '草稿已被更新，请刷新确认后再发布' if mode == 'publish' else '资源已更新，请刷新后保存'
            raise SessionError(409, 'VERSION_CONFLICT', message)
        if before.get('type') == 'TOOL' and before['config'].get('kind') not in (None, '', 'HTTP', 'JAVA', 'SCRIPT', 'WEB_SEARCH', 'HTTP_REQUEST', 'KNOWLEDGE_POLICY'):
            invalid('不支持的工具类型')
        if mode == 'update' and 'type' in body and body['type'] != row['resource_type']:
            invalid('资源类型创建后不能变更')
        owner = row['owner_principal_id'] if row else actor['userId']
        draft_id = row['draft_id'] if row else str(uuid4())
        pins = {}
        if mode == 'publish':
            data = dict(before)
            if data['type'] == 'AGENT':
                validate_agent_config(data['config'])
                model_id = str(data['config'].get('modelId') or '').strip()
                if not model_id:
                    invalid('智能体发布前必须绑定已发布对话模型')
                model_row = directory_row(db, model_id)
                if model_row is None or model_row['resource_type'] != 'MODEL':
                    invalid('智能体绑定的 modelId 不是有效模型')
            if data['type'] == 'MODEL' and (not all(str(data['config'].get(key) or '').strip()
                    for key in ('baseUrl', 'model')) or not data['config']['capabilities']):
                invalid('模型需要地址、模型名及能力类型')
            if data['type'] == 'HTTP_REQUEST':
                validate_http_request_config(data['config'])
                require_gims_signing_authority(actor, data['config'])
            if data['type'] == 'MCP':
                validate_mcp_config(data['config'])
            if data['type'] == 'TOOL':
                config = data['config']
                kind = config.get('kind')
                if kind in (None, '', 'HTTP'):
                    if config.get('readOnly') is not None and not config['readOnly']:
                        invalid('当前范围仅支持只读业务工具')
                    validate_schema(config.get('outputSchema'), output=True)
                    validate_schema(config.get('inputSchema'))
                elif kind in ('JAVA', 'SCRIPT', 'WEB_SEARCH', 'HTTP_REQUEST'):
                    validate_tool_config(config)
                    if kind == 'HTTP_REQUEST':
                        http_req_id = str(config.get('httpRequestId') or '').strip()
                        ref_row = directory_row(db, http_req_id)
                        if ref_row is None or ref_row['resource_type'] != 'HTTP_REQUEST':
                            invalid('工具引用的 httpRequestId 不是有效的 HTTP 请求能力')
            if data['type'] == 'GRAPH':
                for key, expected_type, label in (
                    ('modelId', 'MODEL', '推理模型'),
                    ('extractionModelId', 'MODEL', '抽取模型'),
                    ('knowledgeId', 'KNOWLEDGE', '知识库'),
                ):
                    ref_id = str(data['config'].get(key) or '').strip()
                    if ref_id:
                        ref_row = directory_row(db, ref_id)
                        if ref_row is None or ref_row['resource_type'] != expected_type:
                            invalid(f'知识图谱绑定的 {key} 不是有效的{label}')
            if data['type'] in ('SCRIPT', 'SKILL'):
                table, key = ('script_package', 'scriptVersionId') if data['type'] == 'SCRIPT' else (
                    'skill_package', 'skillVersionId')
                fixed_version = data['config'].get(key)
                if not isinstance(fixed_version, str) or not fixed_version.strip():
                    invalid('请先上传固定版本：' + key)
                package = db.execute(text(f"""SELECT resource_id FROM newplatform.{table}
                    WHERE id=:id AND status_cd='VALID'"""), {'id': fixed_version}).first()
                if package is None:
                    raise SessionError(404, 'NOT_FOUND', '记录不存在或已删除')
                if package.resource_id != identifier:
                    invalid('版本不属于当前资源')
                if data['type'] == 'SCRIPT':
                    validate_schema(data['config'].get('argumentsSchema'))
            if data['type'] == 'WORKFLOW':
                graph(data['config'], publish=True)
            if data['type'] == 'KNOWLEDGE':
                _validate_knowledge_policy(db, actor, data['config'], project_authorizer)
            pins = freeze_dependencies(db, actor, row, data)
            data.update(status='PUBLISHED', publishedAt=datetime.now(timezone.utc).isoformat().replace('+00:00', 'Z'),
                        publishedVersion=(row['published_version'] or 0) + 1)
        else:
            data = fields(db, actor, identifier, body, before, project_authorizer)
            if row and row['published_revision_id']:
                pins = {item.target_resource_id: item.target_revision_id for item in db.execute(text("""
                    SELECT target_resource_id,target_revision_id FROM newplatform.asset_dependency
                    WHERE revision_id=:id AND status_cd='VALID'
                """), {'id': draft_id})}
        revision = f"{identifier}:{data['publishedVersion']}" if mode == 'publish' else None
        directory = db.execute(text("""
            INSERT INTO newplatform.asset_resource
              (id,record_resource_id,resource_type,owner_principal_id,owner_org_id,lifecycle_status,
               published_revision_id,published_version,created_at,updated_at)
            VALUES (:id,:id,:type,:owner,:org,:status,:revision,:version,now(),now())
            ON CONFLICT(id) DO UPDATE SET owner_org_id=excluded.owner_org_id,lifecycle_status=excluded.lifecycle_status,
              published_revision_id=COALESCE(excluded.published_revision_id,asset_resource.published_revision_id),
              published_version=excluded.published_version,row_version=asset_resource.row_version+:increment,updated_at=now()
            RETURNING *
        """), {'id': identifier, 'type': data['type'], 'owner': owner, 'org': data['ownerOrgId'] if data['ownerOrgId'].strip() else None,
               'status': data['status'], 'revision': revision, 'version': data['publishedVersion'],
               'increment': 2 if revision else 1}).mappings().one()
        write_snapshot(db, identifier, owner, draft_id, 'DRAFT', data, pins, replace=not create)
        if revision:
            write_snapshot(db, identifier, owner, revision, 'PUBLISHED', data, pins)
        action = {'create': 'RESOURCE_CREATED', 'update': 'RESOURCE_UPDATED', 'publish': 'RESOURCE_PUBLISHED'}[mode]
        record_audit(db, actor, action, directory, before, data, pins if revision else {})
        return model_view(db, actor, directory, data, actions)


def model_view(db, actor, directory, data, actions, *, published_map=None, author_map=None, favorite_ids=None):
    identifier, owner = directory['id'], directory['owner_principal_id']
    pointer = directory['published_revision_id']
    if published_map is not None:
        published = published_map.get(pointer) if pointer else None
    else:
        published = snapshots(db, [pointer]).get(pointer) if pointer else None
    if author_map is not None:
        author = author_map.get(owner) or owner
    else:
        author = db.execute(text("""SELECT display_name FROM newplatform.iam_user
            WHERE id=:owner AND enabled AND status_cd='VALID'"""), {'owner': owner}).scalar() or owner
    if favorite_ids is not None:
        favorite = identifier in favorite_ids
    else:
        favorite = bool(db.execute(text("""SELECT enabled FROM newplatform.asset_favorite
            WHERE id=:id AND status_cd='VALID'"""), {'id': actor['userId'] + ':' + identifier}).scalar())
    limited = 'VIEW' not in actions and 'EDIT' not in actions
    source = (published or data) if limited else data
    visible = {key: value for key, value in source.items() if not limited or key not in
               {'config', 'bindings', 'explicitBindings', 'bindingVersions'}}
    if data['type'] == 'AGENT':
        shown_version = data['publishedVersion'] if limited and published else 0
        visible['avatarUrl'] = '' if (limited and not published) else avatar_url(
            identifier, source['config'], shown_version, directory['row_version']
        )
        visible['agentRole'] = str(source['config'].get('agentRole') or '').strip() or 'MAIN'
    if data['type'] in ('AGENT', 'WORKFLOW'):
        visible['invocation'] = {'inputSchema': (published or {}).get('config', {}).get('inputSchema') or {},
                                 'publishedVersion': data['publishedVersion'] if published else 0}
    if data['type'] == 'TOOL':
        visible['toolKind'] = '' if limited and not published else source['config'].get('kind') or ''
        if visible['toolKind'] == 'KNOWLEDGE_POLICY':
            visible['policyType'] = source['config'].get('policyType') or ''
    return {**visible, 'status': data['status'], **{key: source['config'][key] for key in
             ('capabilities', 'provider', 'protocol', 'model', 'contextWindow', 'rerankProtocol', 'asrProtocol', 'ttsProtocol')
             if key in source['config']},
            'actions': actions, 'ownerId': owner, 'authorName': author, 'recordVersion': directory['row_version'],
            'createdAt': directory['created_at'], 'updatedAt': directory['updated_at'], 'favorite': favorite,
            'hasUnpublishedChanges': not published or any(data.get(key) != published.get(key)
                for key in (*META, 'tags', 'config', 'bindings', 'explicitBindings'))}


def current_actions(db, row, actor, identifier):
    if actor['apiKeyId']:
        if not row or row['lifecycle_status'] == 'DISABLED' or not row['published_version']:
            return []
        granted = db.execute(text("""
                SELECT EXISTS(SELECT 1 FROM newplatform.open_api_key k
                  JOIN newplatform.open_api_key_bundle kb ON kb.key_id=k.id AND kb.status_cd='VALID'
                  JOIN newplatform.auth_resource_bundle b ON b.id=kb.bundle_id AND b.status_cd='VALID'
                  JOIN newplatform.auth_bundle_item i ON i.bundle_id=b.id AND i.resource_id=:id AND i.status_cd='VALID'
                  WHERE k.id=:key AND k.status_cd='VALID' AND k.enabled AND k.revoked_at IS NULL
                    AND (k.expires_at IS NULL OR k.expires_at>now()))
        """), {'id': identifier, 'key': actor['apiKeyId']}).scalar_one()
        return ['USE'] if granted else []
    grants = bundle_rows(db, [identifier], actor) if row and not actor['platformAdmin'] and row['owner_principal_id'] != actor['userId'] else ()
    return resource_actions(row, actor, {grant.action_code for grant in grants})


def model_detail(engine, actor, identifier, exclude_internal):
    with engine.connect() as db:
        row = directory_row(db, identifier)
        if row is None or exclude_internal and identifier in ('system-attachment-embedding', 'system-attachment-vision'):
            raise SessionError(404, 'NOT_FOUND', '指定资源不存在或当前身份无权访问')
        actions = current_actions(db, row, actor, identifier)
        if not actions:
            raise SessionError(403, 'PERMISSION_DENIED', '没有资源访问权限')
        if row['resource_type'] not in DEFINITIONS:
            invalid('不支持的资源类型：' + str(row['resource_type']))
        data = snapshots(db, [row['draft_id']])[row['draft_id']]
        data.update(status=row['lifecycle_status'], publishedVersion=row['published_version'])
        return model_view(db, actor, row, data, actions)


def list_resources(engine, actor, params, page=None, size=None):
    paged = page is not None or size is not None
    if paged:
        page = 1 if page is None else page
        size = 20 if size is None else size
        if page < 1 or not 1 <= size <= 100 or (page - 1) * size > 2147483647:
            invalid('页码须大于0，每页条数须在1到100之间')
    clauses = ["r.status_cd='VALID'"]
    bind = {}
    if rtype := (params.get('type') or '').strip():
        clauses.append('r.resource_type=:type')
        bind['type'] = rtype
    if status := (params.get('status') or '').strip():
        clauses.append('r.lifecycle_status=:status')
        bind['status'] = status
    if str(params.get('onlyMine', '')).lower() == 'true':
        clauses.append('r.owner_principal_id=:me')
        bind['me'] = actor['userId']
    if str(params.get('excludeInternal', '')).lower() == 'true':
        clauses.append("r.id NOT IN ('system-attachment-embedding','system-attachment-vision')")
    if raw_ids := (params.get('ids') or '').strip():
        id_list = [x.strip() for x in raw_ids.split(',') if x.strip()]
        if id_list:
            clauses.append('r.id = ANY(:ids)')
            bind['ids'] = id_list
    if raw_ex := (params.get('excludeIds') or '').strip():
        ex_list = [x.strip() for x in raw_ex.split(',') if x.strip()]
        if ex_list:
            clauses.append('NOT (r.id = ANY(:exclude_ids))')
            bind['exclude_ids'] = ex_list
    q = (params.get('q') or '').strip().lower()
    want_actions = {a.strip() for a in (params.get('actions') or params.get('action') or 'USE').split(',') if a.strip()}
    with engine.connect() as db:
        rows = db.execute(text(
            "SELECT r.*, d.id AS draft_id, d.name AS draft_name "
            "FROM newplatform.asset_resource r LEFT JOIN newplatform.asset_revision d "
            "ON d.resource_id=r.id AND d.revision_kind='DRAFT' AND d.status_cd='VALID' "
            "WHERE " + ' AND '.join(clauses) + " ORDER BY r.updated_at DESC,r.id DESC"
        ), bind).mappings().all()
        visible = []
        for row in rows:
            if row['resource_type'] not in DEFINITIONS:
                continue
            actions = current_actions(db, row, actor, row['id'])
            if actions and (want_actions & set(actions)):
                visible.append((row, actions))
        loaded = snapshots(db, [row['draft_id'] for row, _ in visible]) if visible else {}
        pub_ids = list({row['published_revision_id'] for row, _ in visible if row['published_revision_id']})
        pub_loaded = snapshots(db, pub_ids) if pub_ids else {}
        owner_ids = list({row['owner_principal_id'] for row, _ in visible if row['owner_principal_id']})
        author_map = (
            dict(db.execute(text(
                "SELECT id, display_name FROM newplatform.iam_user "
                "WHERE id = ANY(:owners) AND enabled AND status_cd='VALID'"
            ), {'owners': owner_ids}).all())
            if owner_ids else {}
        )
        fav_ids = set(db.execute(text(
            "SELECT resource_id FROM newplatform.asset_favorite "
            "WHERE principal_id=:me AND enabled=TRUE AND status_cd='VALID'"
        ), {'me': actor['userId']}).scalars().all()) if visible else set()
        only_fav = str(params.get('onlyFavorites', '')).lower() == 'true'
        items = []
        for row, actions in visible:
            if only_fav and row['id'] not in fav_ids:
                continue
            data = dict(loaded[row['draft_id']])
            data.update(status=row['lifecycle_status'], publishedVersion=row['published_version'])
            if q and q not in f"{row['id']} {data.get('name', '')} {data.get('description', '')}".lower():
                continue
            view = model_view(
                db, actor, row, data, actions,
                published_map=pub_loaded, author_map=author_map, favorite_ids=fav_ids,
            )
            items.append(view)
    total = len(items)
    if paged:
        start = (page - 1) * size
        return {'items': items[start:start + size], 'total': total, 'page': page, 'pageSize': size,
                'totalPages': (total + size - 1) // size}
    return items


def resource_facets(engine, actor, params):
    items = list_resources(engine, actor, params)
    categories, tags, providers, protocols = set(), set(), set(), set()
    for item in items:
        if cat := (item.get('category') or '').strip():
            categories.add(cat)
        for tag in item.get('tags') or ():
            if isinstance(tag, str) and tag.strip():
                tags.add(tag.strip())
        cfg = item.get('config') or {}
        if prov := (cfg.get('provider') or '').strip():
            providers.add(prov)
        if proto := (cfg.get('protocol') or '').strip():
            protocols.add(proto)
    return {'categories': sorted(categories), 'tags': sorted(tags),
            'providers': sorted(providers), 'protocols': sorted(protocols)}


def favorite_resource(engine, actor, identifier, favorite: bool):
    now = datetime.now(timezone.utc)
    fav_id = f"{actor['userId']}:{identifier}"
    with engine.begin() as db:
        row = directory_row(db, identifier)
        if row is None:
            raise SessionError(404, 'NOT_FOUND', '指定资源不存在或当前身份无权访问')
        actions = current_actions(db, row, actor, identifier)
        if not actions:
            raise SessionError(403, 'PERMISSION_DENIED', '没有资源访问权限')
        db.execute(text("""INSERT INTO newplatform.asset_favorite
            (id,principal_id,resource_id,enabled,status_cd,row_version,created_at,updated_at)
            VALUES (:id,:me,:res,:enabled,'VALID',1,:now,:now)
            ON CONFLICT (id) DO UPDATE SET enabled=EXCLUDED.enabled,status_cd='VALID',
            row_version=newplatform.asset_favorite.row_version+1,updated_at=:now"""),
            {'id': fav_id, 'me': actor['userId'], 'res': identifier, 'enabled': bool(favorite), 'now': now})
    return {'resourceId': identifier, 'favorite': bool(favorite)}


def disable_resource(engine, actor, identifier):
    now = datetime.now(timezone.utc)
    with engine.begin() as db:
        row = directory_row(db, identifier)
        require(db, row, actor, identifier, 'PUBLISH')
        db.execute(text("""UPDATE newplatform.asset_resource
            SET lifecycle_status='DISABLED',row_version=row_version+1,updated_at=:now
            WHERE id=:id AND status_cd='VALID'"""), {'id': identifier, 'now': now})
        updated = directory_row(db, identifier)
        data = dict(snapshots(db, [updated['draft_id']])[updated['draft_id']])
        data.update(status='DISABLED', publishedVersion=updated['published_version'])
        record_audit(db, actor, 'RESOURCE_DISABLED', updated, data, data, ())
        actions = current_actions(db, updated, actor, identifier)
        return model_view(db, actor, updated, data, actions)


def delete_resource(engine, actor, identifier):
    now = datetime.now(timezone.utc)
    with engine.begin() as db:
        row = directory_row(db, identifier)
        require(db, row, actor, identifier, 'EDIT')
        data = dict(snapshots(db, [row['draft_id']])[row['draft_id']]) if row['draft_id'] else {}
        db.execute(text("""UPDATE newplatform.asset_resource
            SET status_cd='DELETED',row_version=row_version+1,updated_at=:now
            WHERE id=:id AND status_cd='VALID'"""), {'id': identifier, 'now': now})
        db.execute(text("""UPDATE newplatform.asset_revision
            SET status_cd='DELETED',row_version=row_version+1,updated_at=:now
            WHERE resource_id=:id AND revision_kind='DRAFT' AND status_cd='VALID'"""),
            {'id': identifier, 'now': now})
        record_audit(db, actor, 'RESOURCE_DELETED', row, data, data, ())
    return {'deleted': True}


def model_versions(engine, actor, identifier, page, size):
    with engine.connect() as db:
        row = directory_row(db, identifier)
        require(db, row, actor, identifier, 'VIEW')
        if row['resource_type'] not in DEFINITIONS:
            invalid('不支持的资源类型：' + str(row['resource_type']))
        query = """FROM newplatform.asset_revision WHERE resource_id=:id AND revision_kind='PUBLISHED'
                   AND status_cd='VALID'"""
        params = {'id': identifier}
        paging = ''
        if page is not None or size is not None:
            page = 1 if page is None else page
            size = 20 if size is None else size
            if page < 1 or not 1 <= size <= 100 or (page - 1) * size > 2147483647:
                invalid('页码须大于0，每页条数须在1到100之间')
            paging = ' LIMIT :size OFFSET :offset'
            params.update(size=size, offset=(page - 1) * size)
        ids = db.execute(text('SELECT id ' + query + ' ORDER BY published_version DESC,id' + paging), params).scalars().all()
        loaded = snapshots(db, ids)
        items = [loaded[identifier] for identifier in ids]
        if not paging:
            return items
        total = db.execute(text('SELECT count(*) ' + query), params).scalar_one()
        return {'items': items, 'total': total, 'page': page, 'pageSize': size, 'totalPages': (total + size - 1) // size}












