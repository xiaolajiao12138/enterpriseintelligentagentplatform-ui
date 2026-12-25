from hashlib import md5, sha256
import json
from uuid import UUID

from sqlalchemy import text
from repository.workflows import read_graphs, write_graph


AGENT_FIELDS = {
    'modelId': 'model_resource_id', 'systemPrompt': 'system_prompt', 'maxSteps': 'max_steps',
    'replyStyle': 'reply_style', 'reasoningEffort': 'reasoning_effort', 'inputSchema': 'input_schema',
    'outputSchema': 'output_schema', 'promptVariables': 'prompt_variables', 'timeoutSeconds': 'timeout_seconds',
    'agentRole': 'agent_role', 'avatarFileId': 'avatar_file_id',
}
AGENT_JSON_FIELDS = {'inputSchema', 'outputSchema', 'promptVariables'}
MODEL_FIELDS = dict(zip(
    'provider protocol baseUrl model credentialRef maxTokens contextWindow temperature dimension timeoutSeconds rerankProtocol asrProtocol ttsProtocol priceVersion providerOptions supportedReasoningEfforts headers credentialPrefix rerankPath asrPath ttsPath visionPath chatPath voice language systemPrompt maxSteps replyStyle reasoningEffort inputSchema outputSchema promptVariables'.split(),
    'provider protocol base_url provider_model credential_ref max_tokens context_window temperature dimension timeout_seconds rerank_protocol asr_protocol tts_protocol price_version provider_options supported_reasoning_efforts headers credential_prefix rerank_path asr_path tts_path vision_path chat_path voice language system_prompt max_steps reply_style reasoning_effort input_schema output_schema prompt_variables'.split(),
))
JSON_FIELDS = {'providerOptions', 'supportedReasoningEfforts', 'headers', 'inputSchema', 'outputSchema', 'promptVariables'}
TOOL_FIELDS = {
    'kind': 'tool_kind', 'url': 'url', 'method': 'http_method', 'credentialRef': 'credential_ref',
    'timeoutSeconds': 'timeout_seconds', 'readOnly': 'read_only', 'scriptId': 'script_resource_id',
    'httpRequestId': 'http_request_resource_id',
    'handlerId': 'java_tool_name', 'headers': 'headers', 'inputSchema': 'input_schema',
    'outputSchema': 'output_schema', 'outputMapping': 'output_mapping', 'argumentsSchema': 'arguments_schema',
    'identityMapping': 'identity_mapping', 'parameterMapping': 'parameter_mapping',
    'body': 'body', 'credentialPrefix': 'credential_prefix', 'policyType': 'policy_type',
}
TOOL_JSON_FIELDS = {'headers', 'inputSchema', 'outputSchema', 'outputMapping', 'argumentsSchema',
                    'identityMapping', 'parameterMapping', 'body'}
SCRIPT_FIELDS = {'scriptVersionId': 'package_id', 'argumentsSchema': 'arguments_schema',
                 'timeoutSeconds': 'timeout_seconds', 'scriptId': 'script_id', 'kind': 'kind', 'readOnly': 'read_only'}
SKILL_FIELDS = {'skillVersionId': 'package_id', 'skillId': 'native_skill_id', 'description': 'description'}
HTTP_REQUEST_FIELDS = {
    'method': 'http_method', 'url': 'url', 'timeoutSeconds': 'timeout_seconds',
    'bodyEncoding': 'body_encoding', 'headers': 'headers', 'body': 'body',
    'inputSchema': 'input_schema', 'parameterMapping': 'parameter_mapping',
    'outputMapping': 'output_mapping', 'outputSchema': 'output_schema',
    'responseType': 'response_type', 'successStatusCodes': 'success_status_codes',
    'successCondition': 'success_condition', 'authMode': 'auth_mode',
    'readOnly': 'read_only',
}
HTTP_REQUEST_JSON_FIELDS = {
    'headers', 'body', 'inputSchema', 'parameterMapping',
    'outputMapping', 'outputSchema', 'successStatusCodes', 'successCondition',
}
MCP_FIELDS = {
    'transport': 'transport', 'url': 'endpoint_url', 'credentialRef': 'credential_ref',
    'readOnly': 'read_only', 'timeoutSeconds': 'timeout_seconds',
    'scriptVersionId': 'script_package_id', 'headers': 'headers',
    'identityMapping': 'identity_mapping', 'credentialPrefix': 'credential_prefix',
    'arguments': 'arguments', 'environmentRefs': 'environment_refs',
    'protocolVersions': 'protocol_versions',
}
MCP_JSON_FIELDS = {'headers', 'identityMapping', 'arguments', 'environmentRefs', 'protocolVersions'}
GRAPH_REFERENCES = ('modelId', 'extractionModelId', 'knowledgeId')
GRAPH_FIELDS = {
    'modelId': 'model_resource_id',
    'extractionModelId': 'extraction_model_id',
    'knowledgeId': 'knowledge_resource_id',
}
KNOWLEDGE_REFERENCES = ('embeddingModelId', 'rerankModelId', 'visionModelId', 'ocrModelId', 'policyResourceId')
KNOWLEDGE_FIELDS = dict(zip(
    'embeddingModelId rerankModelId visionModelId ocrModelId policyResourceId policyType projectId vectorMode vectorType vectorUrl vectorCredentialRef chunkSize chunkOverlap chunkStrategy parentChunkSize qdrantUrl qdrantCredentialRef retrievalMode parserOptions keywordFallback ocrMaxPages'.split(),
    'embedding_model_id rerank_model_id vision_model_id ocr_model_id policy_resource_id policy_type project_id vector_mode vector_type custom_vector_endpoint custom_vector_credential_ref chunk_size chunk_overlap chunk_strategy parent_chunk_size vector_endpoint vector_credential_ref retrieval_mode parser_options keyword_fallback ocr_max_pages'.split(),
))
WORKFLOW_FIELDS = {'inputSchema': 'input_schema', 'contextVariables': 'context_variables',
                   'maxParallel': 'max_parallel', 'viewport': 'viewport'}
DEFINITIONS = {
    'AGENT': ('agent_definition', AGENT_FIELDS, AGENT_JSON_FIELDS),
    'MODEL': ('model_definition', MODEL_FIELDS, JSON_FIELDS),
    'TOOL': ('tool_definition', TOOL_FIELDS, TOOL_JSON_FIELDS),
    'SCRIPT': ('script_definition', SCRIPT_FIELDS, {'argumentsSchema'}),
    'SKILL': ('skill_definition', SKILL_FIELDS, set()),
    'MCP': ('mcp_definition', MCP_FIELDS, MCP_JSON_FIELDS),
    'WORKFLOW': ('workflow_definition', WORKFLOW_FIELDS, {'inputSchema', 'contextVariables', 'viewport'}),
    'KNOWLEDGE': ('knowledge_base_definition', KNOWLEDGE_FIELDS, {'parserOptions'}),
    'GRAPH': ('graph_definition', GRAPH_FIELDS, set()),
    'HTTP_REQUEST': ('http_request_definition', HTTP_REQUEST_FIELDS, HTTP_REQUEST_JSON_FIELDS),
}

META = {'name': 'name', 'description': 'description', 'category': 'category', 'emoji': 'emoji',
        'versionNotes': 'version_notes', 'ownerOrgId': 'owner_org_id'}


def directory_row(db, identifier):
    return db.execute(text("""
        SELECT r.*, d.id AS draft_id, d.name AS draft_name
        FROM newplatform.asset_resource r LEFT JOIN newplatform.asset_revision d
          ON d.resource_id=r.id AND d.revision_kind='DRAFT' AND d.status_cd='VALID'
        WHERE r.id=:id AND r.status_cd='VALID'
    """), {'id': identifier}).mappings().first()


def _has_http_request_schema(db):
    """探测当前库是否已应用 017 增量迁移（存在 http_request_definition 表）。"""
    dialect = getattr(db, 'dialect', None)
    if dialect is not None and getattr(dialect, 'name', '') != 'postgresql':
        return False
    try:
        return bool(
            db.execute(
                text("SELECT to_regclass('newplatform.http_request_definition') IS NOT NULL")
            ).scalar()
        )
    except Exception:
        return False


def _has_tool_http_request_column(db):
    """探测 tool_definition 表是否包含 017 增量列 http_request_resource_id。"""
    dialect = getattr(db, 'dialect', None)
    if dialect is not None and getattr(dialect, 'name', '') != 'postgresql':
        return False
    try:
        return bool(
            db.execute(
                text("""
                    SELECT EXISTS (
                        SELECT 1 FROM information_schema.columns
                        WHERE table_schema='newplatform'
                          AND table_name='tool_definition'
                          AND column_name='http_request_resource_id'
                    )
                """)
            ).scalar()
        )
    except Exception:
        return False


def snapshots(db, ids):
    if not ids:
        return {}
    has_http_request = _has_http_request_schema(db)
    http_coalesce = ",to_jsonb(h)" if has_http_request else ""
    http_join = (
        "\n        LEFT JOIN newplatform.http_request_definition h ON h.revision_id=r.id AND h.status_cd='VALID'"
        if has_http_request
        else ""
    )
    rows = db.execute(text(f"""
        SELECT r.*,COALESCE(to_jsonb(a),to_jsonb(m),to_jsonb(t),to_jsonb(s),to_jsonb(k),to_jsonb(n),to_jsonb(w),to_jsonb(c),to_jsonb(g){http_coalesce}) AS definition,
          ARRAY(SELECT tag FROM newplatform.asset_revision_tag t WHERE t.revision_id=r.id
            AND t.status_cd='VALID' ORDER BY ordinal) AS tags,
          ARRAY(SELECT capability FROM newplatform.model_capability c WHERE c.revision_id=r.id
            AND c.status_cd='VALID' ORDER BY ordinal) AS capabilities,
          ARRAY(SELECT tool_name FROM newplatform.mcp_allowed_tool mt WHERE mt.revision_id=r.id
            AND mt.status_cd='VALID' ORDER BY ordinal) AS mcp_allowed_tools,
          (SELECT jsonb_agg(jsonb_build_object(
            'name', tool_name, 'description', COALESCE(description, ''), 'title', COALESCE(title, ''),
            'inputSchema', CASE WHEN input_schema IS NOT NULL THEN input_schema::jsonb ELSE NULL END,
            'outputSchema', CASE WHEN output_schema IS NOT NULL THEN output_schema::jsonb ELSE NULL END,
            'annotations', CASE WHEN annotations IS NOT NULL THEN annotations::jsonb ELSE NULL END,
            'metadata', CASE WHEN metadata IS NOT NULL THEN metadata::jsonb ELSE NULL END
          ) ORDER BY ordinal) FROM newplatform.mcp_tool mt
            WHERE mt.revision_id=r.id AND mt.status_cd='VALID') AS mcp_tools,
          (SELECT jsonb_agg(jsonb_build_array(target_resource_id,binding_source,binding_role,target_published_version)
            ORDER BY ordinal) FROM newplatform.asset_dependency d
            WHERE d.revision_id=r.id AND d.status_cd='VALID') AS dependencies
        FROM newplatform.asset_revision r LEFT JOIN newplatform.agent_definition a
          ON a.revision_id=r.id AND a.status_cd='VALID'
        LEFT JOIN newplatform.model_definition m
          ON m.revision_id=r.id AND m.status_cd='VALID'
        LEFT JOIN newplatform.tool_definition t ON t.revision_id=r.id AND t.status_cd='VALID'
        LEFT JOIN newplatform.script_definition s ON s.revision_id=r.id AND s.status_cd='VALID'
        LEFT JOIN newplatform.skill_definition k ON k.revision_id=r.id AND k.status_cd='VALID'
        LEFT JOIN newplatform.knowledge_base_definition n ON n.revision_id=r.id AND n.status_cd='VALID'
        LEFT JOIN newplatform.workflow_definition w ON w.revision_id=r.id AND w.status_cd='VALID'{http_join}
        LEFT JOIN newplatform.mcp_definition c ON c.revision_id=r.id AND c.status_cd='VALID'
        LEFT JOIN newplatform.graph_definition g ON g.revision_id=r.id AND g.status_cd='VALID'
        WHERE r.id=ANY(:ids) AND r.status_cd='VALID'
    """), {'ids': ids}).mappings()
    result = {}
    for row in rows:
        definition = row['definition'] or {}
        _, fields, json_fields = DEFINITIONS[row['resource_type']]
        config = dict.fromkeys(json.loads(definition.get('configured_fields') or '[]'))
        config.update(dict.fromkeys(json.loads(definition.get('blank_references') or '[]'), ''))
        for key, column in fields.items():
            if definition.get(column) is not None:
                config[key] = json.loads(definition[column]) if key in json_fields else definition[column]
        if row['resource_type'] == 'TOOL' and definition.get('http_request_resource_id') is not None:
            config['httpRequestId'] = definition['http_request_resource_id']
        if row['resource_type'] == 'MODEL':
            config['capabilities'] = row['capabilities']
        if row['resource_type'] == 'MCP':
            if row.get('mcp_allowed_tools'):
                config['allowedTools'] = list(row['mcp_allowed_tools'])
            if row.get('mcp_tools'):
                config['tools'] = list(row['mcp_tools'])
        edges = row['dependencies'] or []
        data = {key: row[column] or '' for key, column in META.items()}
        data['ownerOrgId'] = row['owner_org_literal'] or data['ownerOrgId']
        data.update(id=row['resource_id'], type=row['resource_type'], status=row['source_status'],
                    publishedVersion=row['published_version'], tags=row['tags'], config=config,
                    bindings=list(dict.fromkeys(edge[0] for edge in edges if edge[2] != 'VERSION_ONLY')),
                    explicitBindings=list(dict.fromkeys(edge[0] for edge in edges if edge[1] == 'EXPLICIT')),
                    bindingVersions={edge[0]: edge[3] for edge in edges if edge[3] is not None})
        if row['published_at_value'] is not None:
            data['publishedAt'] = row['published_at_value']
        result[row['id']] = data
    work_ids = [key for key, value in result.items() if value['type'] == 'WORKFLOW']
    if work_ids:
        for key, graph in read_graphs(db, work_ids).items():
            result[key]['config'].update(graph)
    return result


def write_snapshot(db, identifier, owner, revision, kind, data, pins, *, replace=False):
    config = data['config']
    org = data['ownerOrgId']
    content = {**{key: data[key] for key in META}, 'type': data['type'], 'tags': data['tags'], 'config': config,
               'ownerOrgFieldState': 'VALUE' if org else 'EMPTY', 'bindings': sorted(data['bindings']),
               'explicitBindings': sorted(data['explicitBindings']), 'bindingVersions': data['bindingVersions'],
               'dependencyRevisions': {}}
    digest = sha256(json.dumps(content, sort_keys=True, ensure_ascii=False, separators=(',', ':')).encode()).hexdigest()
    params = {**data, 'revision': revision, 'resource': identifier, 'owner': owner, 'kind': kind,
              'org': org if org.strip() else None, 'literal': org if org and not org.strip() else None,
              'org_state': 'VALUE' if org else 'EMPTY', 'publishedAt': data.get('publishedAt'), 'digest': digest}
    update = """
      ON CONFLICT (id) DO UPDATE SET published_version=excluded.published_version,source_status=excluded.source_status,
        name=excluded.name,description=excluded.description,category=excluded.category,emoji=excluded.emoji,
        version_notes=excluded.version_notes,owner_org_id=excluded.owner_org_id,owner_org_literal=excluded.owner_org_literal,
        owner_org_field_state=excluded.owner_org_field_state,published_at=excluded.published_at,
        published_at_value=excluded.published_at_value,definition_hash=excluded.definition_hash,
        row_version=asset_revision.row_version+1,updated_at=now()
    """ if replace else ''
    db.execute(text("""
      INSERT INTO newplatform.asset_revision
        (id,resource_id,resource_type,owner_principal_id,revision_kind,published_version,source_status,
         name,description,category,emoji,version_notes,owner_org_id,owner_org_field_state,owner_org_literal,
         published_at,published_at_value,definition_hash,created_at,updated_at)
      VALUES (:revision,:resource,:type,:owner,:kind,:publishedVersion,:status,:name,:description,:category,
        :emoji,:versionNotes,:org,:org_state,:literal,CAST(CAST(:publishedAt AS text) AS timestamptz),:publishedAt,:digest,now(),now())
    """ + update), params)
    table, fields, json_fields = DEFINITIONS[data['type']]
    values = {column: (json.dumps(config[key], ensure_ascii=False)
                       if key in json_fields and config.get(key) is not None else config.get(key))
              for key, column in fields.items()}
    if data['type'] == 'AGENT':
        for column in ('model_resource_id', 'avatar_file_id'):
            if isinstance(values[column], str) and not values[column].strip():
                values[column] = None
    if data['type'] == 'TOOL':
        for column in ('script_resource_id', 'http_request_resource_id'):
            if isinstance(values.get(column), str) and not values[column].strip():
                values[column] = None
        if values.get('http_request_resource_id') is None and not _has_tool_http_request_column(db):
            values.pop('http_request_resource_id', None)
    if data['type'] in ('SCRIPT', 'SKILL') and values['package_id'] == '':
        values['package_id'] = None
    if data['type'] == 'MCP' and isinstance(values.get('script_package_id'), str) and not values['script_package_id'].strip():
        values['script_package_id'] = None
    if data['type'] == 'GRAPH':
        for key in GRAPH_REFERENCES:
            column = GRAPH_FIELDS[key]
            if isinstance(values.get(column), str) and not values[column].strip():
                values[column] = None
    if data['type'] == 'KNOWLEDGE':
        for key in (*KNOWLEDGE_REFERENCES, 'projectId'):
            column = KNOWLEDGE_FIELDS[key]
            if isinstance(values[column], str) and not values[column].strip():
                values[column] = None
    values['configured_fields'] = json.dumps(list(config))
    values['blank_references'] = json.dumps([key for key, value in config.items() if value == ''])
    columns = ','.join(values)
    placeholders = ','.join(':' + column for column in values)
    assignments = ','.join(f'{column}=excluded.{column}' for column in values)
    db.execute(text(f"""
        INSERT INTO newplatform.{table} (revision_id,{columns},created_at,updated_at)
        VALUES (:revision,{placeholders},now(),now())
        ON CONFLICT (revision_id) DO UPDATE SET {assignments},
          row_version={table}.row_version+1,updated_at=now()
    """), {**values, 'revision': revision})
    if data['type'] == 'WORKFLOW':
        write_graph(db, revision, config, replace)
    relations = [('asset_revision_tag', 'tag', data['tags'])]
    if data['type'] == 'MODEL':
        relations.append(('model_capability', 'capability', config['capabilities']))
    if data['type'] == 'MCP':
        allowed_tools = [str(item).strip() for item in (config.get('allowedTools') or []) if str(item).strip()]
        relations.append(('mcp_allowed_tool', 'tool_name', list(dict.fromkeys(allowed_tools))))
    for table, field, items in relations:
        if replace:
            db.execute(text(f"""UPDATE newplatform.{table} SET status_cd='DELETED',row_version=row_version+1,updated_at=now()
                WHERE revision_id=:revision AND status_cd='VALID'"""), params)
        db.execute(text(f"""
            INSERT INTO newplatform.{table} (revision_id,{field},ordinal,created_at,updated_at)
            SELECT :revision,v,ordinal-1,now(),now() FROM unnest(CAST(:items AS text[])) WITH ORDINALITY AS t(v,ordinal)
            ON CONFLICT (revision_id,{field}) DO UPDATE SET status_cd='VALID',ordinal=excluded.ordinal,
                row_version={table}.row_version+1,updated_at=now()
        """), {'revision': revision, 'items': items})
    if replace:
        db.execute(text("""UPDATE newplatform.asset_dependency SET status_cd='DELETED',row_version=row_version+1,
            updated_at=now() WHERE revision_id=:revision AND status_cd='VALID'"""), params)
    if data['type'] == 'AGENT' and config.get('modelId'):
        inferred = [('modelId', config['modelId'])]
    elif data['type'] == 'KNOWLEDGE':
        inferred = [(key, config[key]) for key in KNOWLEDGE_REFERENCES if config.get(key)]
    elif data['type'] == 'GRAPH':
        inferred = [(key, config[key]) for key in GRAPH_REFERENCES if config.get(key)]
    elif data['type'] == 'TOOL':
        inferred = [(key, config[key]) for key in ('httpRequestId', 'scriptId') if config.get(key)]
    elif data['type'] == 'WORKFLOW':
        from service.workflow_ai_nodes import collect_workflow_dependencies
        inferred = [('workflowNode', target) for target in collect_workflow_dependencies(config) if target in data['bindings']]
    else:
        inferred = []
    edges = [(target, 'CONFIG', key, key) for key, target in inferred]
    edges.extend((target, 'EXPLICIT', 'explicit', 'RESOURCE') for target in data['explicitBindings'])
    for target, source, key, role in edges:
        edge = str(UUID(bytes=md5(f'{revision}\0{source}\0{key}\0{target}'.encode()).digest(), version=3))
        db.execute(text("""
            INSERT INTO newplatform.asset_dependency
              (id,revision_id,target_resource_id,target_revision_id,target_published_version,binding_role,
               binding_key,binding_source,ordinal,created_at,updated_at)
            VALUES (:edge,:revision,:target,:pin,:version,:role,:key,:source,:ordinal,now(),now())
            ON CONFLICT(id) DO UPDATE SET status_cd='VALID',target_revision_id=excluded.target_revision_id,
              target_published_version=excluded.target_published_version,ordinal=excluded.ordinal,
              row_version=asset_dependency.row_version+1,updated_at=now()
        """), {'edge': edge, 'revision': revision, 'target': target, 'pin': pins.get(target),
               'version': data['bindingVersions'].get(target), 'ordinal': data['bindings'].index(target),
               'role': role, 'key': key, 'source': source})


# 个人/组织直接资源包与角色资源包按当前有效关系取并集。
GRANTS = """
    SELECT g.bundle_id,g.subject_type,g.subject_user_id,g.subject_org_id,g.org_scope,a.action_code,g.id,'DIRECT_BUNDLE'::text AS source_type,''::text AS role_id
    FROM newplatform.auth_bundle_grant g JOIN newplatform.auth_bundle_grant_action a
      ON a.grant_id=g.id AND a.status_cd='VALID' WHERE g.status_cd='VALID'
    UNION ALL SELECT b.bundle_id,g.subject_type,g.subject_user_id,g.subject_org_id,g.org_scope,a.action_code,g.id,'ROLE_BUNDLE',r.id FROM newplatform.auth_role_assignment g JOIN newplatform.auth_role r
      ON r.id=g.role_id AND r.enabled AND r.status_cd='VALID'
    JOIN newplatform.auth_role_bundle b ON b.role_id=r.id AND b.status_cd='VALID'
    JOIN newplatform.auth_role_bundle_action a ON a.role_id=r.id AND a.bundle_id=b.bundle_id AND a.status_cd='VALID'
    WHERE g.status_cd='VALID'
"""
ORG_TREE = """
    SELECT id::text, parent_id::text, ARRAY[id::text] path
    FROM newplatform.iam_org WHERE id=ANY(:orgs) AND enabled AND directory_present
      AND synced_at IS NOT NULL AND status_cd='VALID'
    UNION ALL
    SELECT p.id::text,p.parent_id::text,t.path || p.id::text
    FROM tree t JOIN newplatform.iam_org p ON p.id=t.parent_id
    WHERE p.enabled AND p.directory_present AND p.synced_at IS NOT NULL
      AND p.status_cd='VALID' AND NOT p.id=ANY(t.path)
"""


def bundle_rows(db, identifiers, actor, *, audience=False):
    if not identifiers:
        return []
    condition = """
        (g.subject_type='USER' AND EXISTS (SELECT 1 FROM newplatform.iam_user u WHERE u.id=g.subject_user_id
          AND u.status_cd='VALID' AND (u.profile_synced_at IS NOT NULL OR u.profile_source='AUTH_CONNECTOR')))
        OR (g.subject_type='ORG' AND EXISTS (SELECT 1 FROM newplatform.iam_org o WHERE o.id=g.subject_org_id
          AND o.status_cd='VALID' AND o.synced_at IS NOT NULL))
    """ if audience else """
        (g.subject_type='USER' AND g.subject_user_id=:user AND EXISTS (
          SELECT 1 FROM newplatform.iam_user u WHERE u.id=:user AND u.enabled AND u.status_cd='VALID'
            AND (u.profile_synced_at IS NOT NULL OR u.profile_source='AUTH_CONNECTOR')))
        OR (g.subject_type='ORG' AND EXISTS (SELECT 1 FROM tree t WHERE t.id=g.subject_org_id
          AND (g.org_scope='SUBTREE' OR cardinality(t.path)=1)))
    """
    return db.execute(text(f"""
        WITH RECURSIVE tree AS ({ORG_TREE}), grants AS ({GRANTS})
        SELECT DISTINCT i.resource_id,g.action_code,g.subject_type,
            COALESCE(g.subject_user_id,g.subject_org_id) AS subject_id
        FROM grants g JOIN newplatform.auth_resource_bundle b ON b.id=g.bundle_id AND b.status_cd='VALID'
        JOIN newplatform.auth_bundle_item i ON i.bundle_id=b.id AND i.status_cd='VALID'
        WHERE i.resource_id=ANY(:ids) AND ({condition})
    """), {'ids': identifiers, 'user': actor['userId'], 'orgs': actor['orgIds']}).all()


def manages(db, actor, kind, identifier):
    if actor['platformAdmin'] or kind == 'USER' and identifier == actor['userId']:
        return True
    seeds = [identifier]
    if kind == 'USER':
        seeds = db.execute(text("""SELECT org_id FROM newplatform.iam_user_org
            WHERE user_id=:id AND status_cd='VALID'"""), {'id': identifier}).scalars().all()
    if set(seeds).intersection(actor['orgIds']):
        return True
    return db.execute(text(f"""
        WITH RECURSIVE tree AS ({ORG_TREE})
        SELECT EXISTS (SELECT 1 FROM tree WHERE id=ANY(:roots))
    """), {'orgs': seeds, 'roots': actor['orgIds']}).scalar_one()


def historical_dependencies(db, revision):
    return set(db.execute(text("""
        WITH RECURSIVE edges(revision_id,resource_id) AS (
          SELECT CAST(:revision AS varchar),NULL::varchar
          UNION
          SELECT d.target_revision_id,d.target_resource_id FROM edges e
            JOIN newplatform.asset_dependency d ON d.revision_id=e.revision_id
          WHERE d.status_cd='VALID' AND d.binding_role<>'VERSION_ONLY'
        ) SELECT resource_id FROM edges WHERE resource_id IS NOT NULL
    """), {'revision': revision}).scalars())








