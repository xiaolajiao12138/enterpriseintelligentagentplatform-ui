import asyncio
import inspect
import json
import logging
from contextlib import aclosing
from datetime import datetime, timezone
from uuid import uuid4
from time import monotonic

from jsonschema import Draft202012Validator
from sqlalchemy import text

from repository.bootstrap import lock
from repository.knowledge_documents import database_file
from service.knowledge_documents import require_file_reader
from service.workflows import execute_graph
from repository.model_resources import directory_row, snapshots
from repository.text_chat import TERMINAL, append_event, instant, node_states, owned, read_events, run_change, run_view, session_view, store_message, waiting_interactions
from service.local_session import SessionError
from service.api_key_audits import record_text_model_call
from service.model_resources import invalid, require


def attachment_view(file):
    identifier = file['id']
    return {'id': identifier, 'name': file['display_name'] or file['name'], 'size': file['size_bytes'],
            'mimeType': file['mime_type'], 'category': file['category'], 'sha256': file['sha256'],
            'runId': file['run_id'] or '', 'createdAt': file['file_created_at_iso'] or instant(file['created_at']),
            'downloadUrl': f'/api/files/{identifier}/download', 'previewUrl': f'/api/files/{identifier}/preview'}


def fixed_calculation_tool():
    def handler(_engine, _actor, arguments):
        efficiency = arguments.get('efficiency', 1.0)
        output = round(arguments['capacityMw'] * arguments['hours'] * efficiency, 2)
        return {'outputMwh': output, 'readOnly': True}

    return {
        'readOnly': True,
        'inputSchema': {
            'type': 'object',
            'additionalProperties': False,
            'required': ['capacityMw', 'hours'],
            'properties': {
                'capacityMw': {'type': 'number', 'exclusiveMinimum': 0},
                'hours': {'type': 'number', 'minimum': 0},
                'efficiency': {'type': 'number', 'exclusiveMinimum': 0, 'maximum': 1},
            },
        },
        'handler': handler,
    }


def knowledge_search_tool(search_index):
    def handler(engine, actor, arguments):
        if search_index is None:
            raise SessionError(503, 'SEARCH_UNAVAILABLE', '知识库检索服务未配置')
        space_id = arguments['knowledgeSpaceId']
        with engine.connect() as db:
            resource = directory_row(db, space_id)
            require(db, resource, actor, space_id, 'USE')
            if resource['resource_type'] != 'KNOWLEDGE' or not resource['published_revision_id']:
                raise SessionError(409, 'RESOURCE_NOT_PUBLISHED', '知识库尚未发布')
        return search_index(engine, actor, space_id, {
            'query': arguments['query'],
            'topK': arguments.get('topK', 5),
        })

    return {
        'readOnly': True,
        'inputSchema': {
            'type': 'object',
            'additionalProperties': False,
            'required': ['knowledgeSpaceId', 'query'],
            'properties': {
                'knowledgeSpaceId': {'type': 'string', 'minLength': 1},
                'query': {'type': 'string', 'minLength': 1},
                'topK': {'type': 'integer', 'minimum': 1, 'maximum': 20},
            },
        },
        'handler': handler,
    }


class TextChat:
    def __init__(
        self,
        engine,
        model,
        *,
        tools=None,
        max_tool_rounds=4,
        search_index=None,
        graph_query=None,
        capability_invoker=None,
        usage_meter=None,
        creation_service=None,
        http_allowed_origins=None,
        credential_encryption_key=None,
        gims_config=None,
        http_transport=None,
        mcp_transport=None,
        project_authorizer=None,
    ):
        self.engine, self.model = engine, model
        self.tools = dict(tools or {})
        self.max_tool_rounds = max_tool_rounds
        self.search_index = search_index
        self.graph_query = graph_query
        self.capability_invoker = capability_invoker
        self.usage_meter = usage_meter
        self.creation_service = creation_service
        self.http_allowed_origins = http_allowed_origins
        self.credential_encryption_key = credential_encryption_key
        self.gims_config = gims_config
        self.http_transport = http_transport
        self.mcp_transport = mcp_transport
        self.project_authorizer = project_authorizer
        self.tasks = {}
        self.cancelled_runs: set[str] = set()
        self.shutdown_interrupted_runs: set[str] = set()
        self._shutting_down: bool = False
        self._event_waiters: dict[str, set[asyncio.Event]] = {}

    def _wake_events(self, run: str) -> None:
        waiters = self._event_waiters.get(run)
        if not waiters:
            return
        for ev in list(waiters):
            ev.set()

    def _wake_all_events(self) -> None:
        for run in list(self._event_waiters):
            self._wake_events(run)

    def create(self, actor, body):
        title, entry = body.get('title'), body.get('agentId')
        if title is not None and not isinstance(title, str) or entry is not None and not isinstance(entry, str):
            invalid('请求字段或格式不合法')
        with self.engine.begin() as db:
            if entry and entry.strip():
                resource = directory_row(db, entry)
                try:
                    require(db, resource, actor, entry, 'USE')
                except SessionError:
                    require(db, resource, actor, entry, 'EDIT')
            row = db.execute(text("""
                INSERT INTO newplatform.chat_session(id,owner_principal_id,entry_resource_id,title,opened_at,created_at,updated_at)
                VALUES(:id,:owner,:entry,:title,now(),now(),now()) RETURNING *
            """), {'id': str(uuid4()), 'owner': actor['userId'], 'entry': entry if entry and entry.strip() else None,
                   'title': title if title and title.strip() else '新会话'}).mappings().one()
        return session_view(row)

    def list(self, actor, page, size, query, kind, resource, pinned_first):
        params = {'owner': actor['userId'], 'q': query.strip(), 'kind': kind, 'resource': resource}
        where = """FROM newplatform.chat_session s LEFT JOIN LATERAL (
            SELECT r.entry_resource_id,a.resource_type FROM newplatform.runtime_run r
            JOIN newplatform.asset_resource a ON a.id=r.entry_resource_id WHERE r.session_id=s.id AND r.status_cd='VALID'
            ORDER BY r.accepted_at DESC,r.id DESC LIMIT 1
        ) recent ON TRUE
        WHERE s.status_cd='VALID' AND s.owner_principal_id=:owner
          AND strpos(lower(s.title),lower(:q))>0 AND (:kind='' OR recent.resource_type=:kind)
          AND (:resource='' OR recent.entry_resource_id=:resource)"""
        with self.engine.connect() as db:
            order = ('s.pinned DESC,' if pinned_first else '') + 's.updated_at DESC,s.id'
            rows = db.execute(text('SELECT s.* ' + where + ' ORDER BY ' + order), params).mappings()
            items = [session_view(row) for row in rows]
        if page is None and size is None:
            return items
        page, size = 1 if page is None else page, 20 if size is None else size
        if page < 1 or not 1 <= size <= 100 or (page - 1) * size > 2147483647:
            invalid('页码须大于0，每页条数须在1到100之间')
        return {'items': items[(page-1)*size:page*size], 'total': len(items), 'page': page, 'pageSize': size,
                'totalPages': (len(items) + size - 1) // size}

    def read(self, actor, identifier, kind):
        with self.engine.connect() as db:
            if kind == 'run':
                view = run_view(owned(db, 'runtime_run', identifier, actor))
                view['attachmentIds'] = db.execute(text("""SELECT file_id FROM newplatform.runtime_run_attachment
                    WHERE run_id=:id AND status_cd='VALID' ORDER BY ordinal,file_id
                """), {'id': identifier}).scalars().all()
                view['nodes'] = node_states(db, [identifier]).get(identifier, {})
                view['waitingInteractions'] = waiting_interactions(db, [identifier]).get(identifier, [])
                return view
            session = owned(db, 'chat_session', identifier, actor)
            if kind == 'session':
                return session_view(session)
            rows = db.execute(text("""
                SELECT m.id,m.run_id,m.role,m.content,m.sent_at,r.run_status,r.entry_resource_id,r.accepted_at,r.finished_at
                FROM newplatform.chat_message m LEFT JOIN newplatform.runtime_run r ON r.id=m.run_id
                WHERE m.session_id=:id AND m.status_cd='VALID'
                ORDER BY COALESCE(r.accepted_at,m.sent_at),r.id,CASE WHEN m.role='user' THEN 0 ELSE 1 END,m.sent_at,m.id
            """), {'id': identifier}).all()
            attachment_rows = db.execute(text("""SELECT a.run_id,a.file_id FROM newplatform.runtime_run_attachment a
                JOIN newplatform.runtime_run r ON r.id=a.run_id WHERE r.session_id=:id AND a.status_cd='VALID'
                ORDER BY a.ordinal,a.file_id"""), {'id': identifier}).all()
            attachments = {}
            for item in attachment_rows:
                file = database_file(db, item.file_id)
                if file is None:
                    continue
                try:
                    require_file_reader(db, actor, file, item.file_id)
                except SessionError as exc:
                    if exc.status != 403:
                        raise
                    continue
                attachments.setdefault(item.run_id, []).append(attachment_view(file))
        return [{'id': row.id, 'sessionId': identifier, 'runId': row.run_id, 'role': row.role, 'content': row.content,
                 'createdAt': instant(row.sent_at),
                 **({'attachments': attachments.get(row.run_id, [])} if row.role == 'user' else {'artifacts': []}), **({'run': {'id': row.run_id, 'resourceId': row.entry_resource_id,
                    'status': row.run_status, 'acceptedAt': instant(row.accepted_at),
                    'finishedAt': instant(row.finished_at)}} if row.run_status else {})} for row in rows]

    def request(self, actor, identifier, key):
        with self.engine.connect() as db:
            owned(db, 'chat_session', identifier, actor)
            row = db.execute(text("""SELECT id,execution_mode,run_status FROM newplatform.runtime_run
                WHERE session_id=:id AND client_request_id=:key AND status_cd='VALID'"""),
                {'id': identifier, 'key': key}).first()
        return {'accepted': True, 'businessRunId': row.id, 'executionMode': row.execution_mode,
                'status': row.run_status,
                'transport': 'AG_UI' if row.execution_mode == 'ASSISTED_CREATION' else 'PLATFORM'} if row else {'accepted': False}

    def _resolve_knowledge_context(self, db, actor, resources, selected_project):
        """对齐 RunService.knowledgeAuthorization 与 RunKnowledgeContext.select。"""
        project_kbs = []
        for res_id, res in resources.items():
            if res.get('type') != 'KNOWLEDGE':
                continue
            cfg = res.get('config') or {}
            policy_type = str(cfg.get('policyType') or '').strip()
            if not policy_type and cfg.get('policyResourceId'):
                policy_res = resources.get(str(cfg.get('policyResourceId')))
                if policy_res:
                    policy_type = str((policy_res.get('config') or {}).get('policyType') or '').strip()
            if policy_type == 'INVESTMENT_PROJECT_V1':
                project_kbs.append((res_id, str(cfg.get('projectId') or '').strip()))

        evaluated_at = datetime.now(timezone.utc).isoformat().replace('+00:00', 'Z')
        has_policy_kb = bool(project_kbs)
        if not has_policy_kb and not selected_project:
            return {
                'authorization': {
                    'investmentProjectPolicy': False,
                    'allowedProjectIds': [],
                    'evaluatedAt': '1970-01-01T00:00:00Z',
                },
                'projectId': '',
                'resourceId': '',
            }, None

        if self.project_authorizer is not None:
            raw_auth = self.project_authorizer(actor, resources)
            if isinstance(raw_auth, dict):
                policy_enabled = bool(raw_auth.get('investmentProjectPolicy', True))
                allowed_ids = {str(p).strip() for p in (raw_auth.get('allowedProjectIds') or []) if str(p).strip()}
                evaluated_at = str(raw_auth.get('evaluatedAt') or evaluated_at)
            else:
                policy_enabled = True
                allowed_ids = {str(p).strip() for p in (raw_auth or []) if str(p).strip()}
        else:
            if has_policy_kb:
                raise SessionError(503, 'KNOWLEDGE_POLICY_UNAVAILABLE', '知识库策略服务不可用')
            policy_enabled = False
            allowed_ids = set()

        auth_data = {
            'investmentProjectPolicy': policy_enabled,
            'allowedProjectIds': sorted(allowed_ids),
            'evaluatedAt': evaluated_at,
        }
        if not selected_project:
            return {'authorization': auth_data, 'projectId': '', 'resourceId': ''}, (allowed_ids if policy_enabled else set())

        if not (policy_enabled and selected_project in allowed_ids):
            raise SessionError(403, 'PROJECT_PERMISSION_DENIED', '当前用户没有该投资项目的知识检索权限')

        matched = [res_id for res_id, kb_project in project_kbs if kb_project == selected_project]
        if len(matched) > 1:
            raise SessionError(409, 'PROJECT_KNOWLEDGE_AMBIGUOUS', '本次运行未能确定唯一项目知识库')
        if not matched:
            raise SessionError(403, 'PROJECT_KNOWLEDGE_UNAVAILABLE', '本次运行没有可用的当前项目知识库')

        selected_kb_id = matched[0]
        require(db, directory_row(db, selected_kb_id), actor, selected_kb_id, 'USE')
        return {
            'authorization': auth_data,
            'projectId': selected_project,
            'resourceId': selected_kb_id,
        }, allowed_ids

    def accept(self, actor, identifier, body):
        key, entry, message = (body.get(field) for field in ('clientRequestId', 'resourceId', 'input'))
        if not isinstance(key, str) or not key.strip() or message is not None and not isinstance(message, str):
            invalid('请求字段或格式不合法')
        raw_debug = body.get('debug', False)
        if raw_debug is None:
            raw_debug = False
        if not isinstance(raw_debug, bool):
            invalid('debug 必须为布尔值')
        debug = raw_debug

        raw_project = body.get('projectId')
        if raw_project is not None and not isinstance(raw_project, str):
            invalid('projectId 必须为字符串')
        selected_project = (raw_project or '').strip()

        raw_thinking = body.get('thinkingEnabled', True)
        if raw_thinking is None:
            raw_thinking = True
        if not isinstance(raw_thinking, bool):
            invalid('thinkingEnabled 必须为布尔值')
        thinking_enabled = raw_thinking

        attachment_ids = body.get('attachmentIds')
        if attachment_ids is None:
            attachment_ids = []
        if not isinstance(attachment_ids, list) or any(not isinstance(item, str) or not item.strip() for item in attachment_ids):
            invalid('附件标识无效')
        attachment_ids = list(dict.fromkeys(attachment_ids))

        execution_mode = 'FROZEN' if debug else 'STANDARD'
        input_text = message or ''

        with self.engine.begin() as db:
            lock(db, 'runtime:session:' + identifier)
            session = owned(db, 'chat_session', identifier, actor)
            entry = (entry.strip() if isinstance(entry, str) and entry.strip() else '') or (session['entry_resource_id'] or '')
            if not isinstance(entry, str) or not entry:
                invalid('请选择运行入口资源')

            # 对齐 RunService.accept：同会话同 clientRequestId 核对全部请求语义，一致复用、不一致报 409 ACTION_CONFLICT
            old = db.execute(text("""
                SELECT id,entry_resource_id,input_text,execution_mode,result_data
                FROM newplatform.runtime_run
                WHERE session_id=:id AND client_request_id=:key AND status_cd='VALID'
            """), {'id': identifier, 'key': key}).mappings().first()
            if old:
                old_attachments = db.execute(text("""
                    SELECT file_id FROM newplatform.runtime_run_attachment
                    WHERE run_id=:run AND status_cd='VALID' ORDER BY ordinal,file_id
                """), {'run': old['id']}).scalars().all()
                old_result = json.loads(old['result_data'] or '{}')
                old_project = str(((old_result.get('_knowledgeContext') or {}).get('projectId')) or '')
                old_thinking = bool(old_result.get('_thinkingEnabled', True))
                if (
                    old['entry_resource_id'] != entry
                    or (old['input_text'] or '') != input_text
                    or list(old_attachments) != attachment_ids
                    or old['execution_mode'] != execution_mode
                    or old_project != selected_project
                    or old_thinking != thinking_enabled
                ):
                    raise SessionError(409, 'ACTION_CONFLICT', '请求键已用于不同内容或模式')
                return old['id'], None

            run_id = str(uuid4())
            from service.agent_runtime import freeze_execution_scope, parse_prompt_input
            scope = freeze_execution_scope(
                self.engine,
                actor,
                run_id,
                entry,
                thinking_enabled=thinking_enabled,
                debug=debug,
                db=db,
            )
            entry_snap = scope.resources[entry]
            entry_type = entry_snap['type']
            if entry_type not in ('AGENT', 'MODEL', 'WORKFLOW'):
                invalid('当前候选服务支持智能体、模型和工作流')
            model = entry_snap['config']
            revision = entry_snap['revisionId']
            if entry_type == 'MODEL' and 'CHAT' not in (model.get('capabilities') or []):
                invalid('请选择聊天模型')
            if entry_type in ('AGENT', 'MODEL') and self.model is None:
                raise SessionError(503, 'MODEL_UNAVAILABLE', '文本模型服务未配置')
            if entry_type == 'AGENT':
                parse_prompt_input(input_text, model)

            knowledge_ctx, allowed_projects = self._resolve_knowledge_context(
                db, actor, scope.resources, selected_project
            )
            scope.project_knowledge_resource_id = knowledge_ctx['resourceId']
            scope.allowed_projects = allowed_projects

            history = [dict(row) for row in db.execute(text("""
                SELECT m.role,m.content FROM newplatform.chat_message m
                JOIN newplatform.runtime_run r ON r.id=m.run_id
                WHERE m.session_id=:session AND m.owner_principal_id=:owner AND m.status_cd='VALID'
                  AND r.run_status='COMPLETED' AND r.status_cd='VALID'
                ORDER BY r.accepted_at,r.id,CASE WHEN m.role='user' THEN 0 ELSE 1 END,m.sent_at,m.id
            """), {'session': identifier, 'owner': actor['userId']}).mappings()]
            files = {}
            for file_id in attachment_ids:
                file = database_file(db, file_id)
                if file is None:
                    raise SessionError(404, 'NOT_FOUND', '记录不存在或已删除')
                files[file_id] = file
            for owner in sorted({file['owner_principal_id'] for file in files.values()}):
                lock(db, 'personal-files:' + owner)
            for file_id in attachment_ids:
                file = database_file(db, file_id)
                if file is None:
                    raise SessionError(404, 'NOT_FOUND', '记录不存在或已删除')
                require_file_reader(db, actor, file, file_id)
                files[file_id] = file
            initial_result = {
                '_pythonTextChat': True,
                '_thinkingEnabled': thinking_enabled,
                '_knowledgeContext': knowledge_ctx,
            }
            params = {
                'id': run_id,
                'session': identifier,
                'entry': entry,
                'owner': actor['userId'],
                'request': actor['requestId'],
                'api_key': actor['apiKeyId'] or None,
                'key': key,
                'mode': execution_mode,
                'input': input_text,
                'revision': revision,
                'result': json.dumps(initial_result, ensure_ascii=False),
            }
            row = db.execute(text("""
                INSERT INTO newplatform.runtime_run
                  (id,session_id,entry_resource_id,owner_principal_id,request_id,api_key_id,client_request_id,execution_mode,
                   run_status,last_sequence,cancel_requested,input_text,result_data,accepted_at,business_updated_at,created_at,updated_at)
                VALUES(:id,:session,:entry,:owner,:request,:api_key,:key,:mode,'QUEUED',0,FALSE,:input,:result,now(),now(),now(),now())
                RETURNING *
            """), params).mappings().one()
            for res_id, snap in scope.resources.items():
                db.execute(text("""INSERT INTO newplatform.runtime_run_resource
                    (run_id,resource_id,revision_id,is_entry,created_at,updated_at)
                    VALUES(:run,:res,:rev,:is_entry,now(),now())
                    ON CONFLICT (run_id,resource_id) DO NOTHING"""), {
                    'run': run_id,
                    'res': res_id,
                    'rev': snap['revisionId'],
                    'is_entry': res_id == entry,
                })
            db.execute(text('UPDATE newplatform.chat_session SET updated_at=now() WHERE id=:session'), params)
            if attachment_ids:
                db.execute(text("""INSERT INTO newplatform.runtime_run_attachment
                    (run_id,file_id,ordinal,created_at,updated_at)
                    SELECT :run,id,ordinal-1,now(),now()
                    FROM unnest(CAST(:files AS text[])) WITH ORDINALITY AS items(id,ordinal)
                """), {'run': row['id'], 'files': attachment_ids})
            store_message(db, row, 'user', params['input'])
            accepted_payload = {'status': 'QUEUED', 'resourceId': entry}
            if selected_project:
                accepted_payload['projectId'] = selected_project
                accepted_payload['projectKnowledgeResourceId'] = knowledge_ctx['resourceId']
            append_event(db, row, 'run.accepted', accepted_payload)
        return row['id'], (model, params['input'], history, entry_type, revision, entry, thinking_enabled, debug, scope)

    async def start(self, actor, identifier, body):
        run, work = await asyncio.to_thread(self.accept, actor, identifier, body)
        if work is not None:
            self.schedule(actor, run, work)
        return run

    def schedule(self, actor, run, work):
        if run in self.tasks:
            return
        if self._shutting_down:
            run_change(self.engine, actor, run, 'run.interrupted', {'status': 'INTERRUPTED', 'code': 'SERVICE_SHUTDOWN'})
            self._wake_events(run)
            return
        if len(work) >= 9:
            model, message, history, resource_type, revision, entry_id, thinking_enabled, debug, scope = work[:9]
            coro = self.execute(
                actor, run, model, message, history, resource_type, revision,
                entry_resource_id=entry_id, thinking_enabled=thinking_enabled, debug=debug, scope=scope,
            )
        elif len(work) >= 7:
            model, message, history, resource_type, revision, entry_id, thinking_enabled = work[:7]
            coro = self.execute(
                actor, run, model, message, history, resource_type, revision,
                entry_resource_id=entry_id, thinking_enabled=thinking_enabled,
            )
        else:
            coro = self.execute(actor, run, *work)
        task = asyncio.create_task(coro)
        self.tasks[run] = task

        def release(completed):
            if self.tasks.get(run) is completed:
                self.tasks.pop(run, None)
        task.add_done_callback(release)

    def workflow_state(self, run):
        with self.engine.connect() as db:
            previous = node_states(db, [run]).get(run, {})
            responses = {row.node_id: json.loads(row.response_data) for row in db.execute(text("""
                SELECT node_id,response_data FROM newplatform.runtime_interaction WHERE run_id=:id
                  AND status_cd='VALID' AND interaction_status='RESPONDED'
            """), {'id': run})}
        return previous, responses

    def require_current_model(self, actor, run):
        with self.engine.connect() as db:
            row = owned(db, 'runtime_run', run, actor)
            identifier = row['entry_resource_id']
            action = 'EDIT' if row['execution_mode'] == 'FROZEN' else 'USE'
            require(db, directory_row(db, identifier), actor, identifier, action)

    async def stream_model(self, actor, run, revision, model, message, history):
        started = datetime.now(timezone.utc)
        outcome, code = 'CANCELLED', None
        allowed_dict_types = {
            'tool_call', 'text', 'thinking', 'reasoning',
            'thinking_end', 'reasoning_end', 'usage',
        }
        try:
            async for delta in self.model(model, message, history):
                if not isinstance(delta, str) and not (
                    isinstance(delta, dict) and delta.get('type') in allowed_dict_types
                ):
                    raise SessionError(502, 'MODEL_OUTPUT_INVALID', '模型返回格式错误')
                yield delta
            outcome = 'SUCCEEDED'
        except Exception as exc:
            outcome, code = 'FAILED', exc.code if isinstance(exc, SessionError) else 'MODEL_FAILED'
            raise
        finally:
            if actor['apiKeyId']:
                await asyncio.to_thread(record_text_model_call, self.engine, actor, run, revision,
                                        started, outcome, code)

    def invoke_tool(self, actor, call):
        name = call.get('name')
        arguments = call.get('arguments')
        spec = self.tools.get(name) if isinstance(name, str) else None
        if spec is None or not spec.get('readOnly'):
            raise SessionError(403, 'TOOL_NOT_ALLOWED', '仅允许调用已注册的只读本地工具')
        if not isinstance(arguments, dict):
            raise SessionError(422, 'TOOL_ARGUMENTS_INVALID', '工具参数必须为对象')
        schema = spec.get('inputSchema')
        if schema:
            validator = Draft202012Validator(schema)
            if not validator.is_valid(arguments):
                raise SessionError(422, 'TOOL_ARGUMENTS_INVALID', '工具参数校验失败')
        resource_id = spec.get('resourceId')
        if resource_id:
            with self.engine.connect() as db:
                require(db, directory_row(db, resource_id), actor, resource_id, 'USE')
        return spec['handler'](self.engine, actor, arguments)

    def _build_runtime_callbacks(self):
        """构造供 AgentRuntime 与工作流 AI 节点共用的知识库/图谱/能力回调适配器。"""
        knowledge_cb = None
        if self.search_index is not None:
            accepts_scope = False
            try:
                sig = inspect.signature(self.search_index)
                accepts_scope = 'scope' in sig.parameters or any(
                    p.kind == inspect.Parameter.VAR_KEYWORD for p in sig.parameters.values()
                )
            except (TypeError, ValueError):
                accepts_scope = False

            def knowledge_cb(scope, space_id, query, top_k):
                if accepts_scope:
                    return self.search_index(self.engine, scope.actor, space_id, {'query': query, 'topK': top_k}, scope=scope)
                return self.search_index(self.engine, scope.actor, space_id, {'query': query, 'topK': top_k})

        graph_cb = self.graph_query
        if graph_cb is None:
            async def graph_cb(scope, graph_id, arguments):
                from service.graphs import query_graph
                return await asyncio.to_thread(query_graph, self.engine, scope.actor, graph_id, arguments)

        capability_cb = self.capability_invoker
        if capability_cb is None:
            async def capability_cb(scope, target_id, arguments, _events=None):
                from service.capabilities import invoke_capability
                return await asyncio.to_thread(
                    invoke_capability,
                    self.engine,
                    scope.actor,
                    target_id,
                    arguments,
                    resource_snapshot=scope.resources.get(target_id),
                    run_id=scope.run_id,
                    allowed_origins=self.http_allowed_origins,
                    encryption_key=self.credential_encryption_key,
                    gims_config=self.gims_config,
                    http_transport=self.http_transport,
                    mcp_transport=self.mcp_transport,
                )

        return knowledge_cb, graph_cb, capability_cb

    async def execute(
        self,
        actor,
        run,
        model,
        message,
        history,
        resource_type,
        revision,
        *,
        entry_resource_id=None,
        thinking_enabled=True,
        debug=False,
        scope=None,
    ):
        async def emit(kind, payload):
            if run in self.cancelled_runs and kind != 'run.cancelled':
                return {'id': run, 'status': 'CANCELLED'}
            if run in self.shutdown_interrupted_runs and kind != 'run.interrupted':
                return {'id': run, 'status': 'INTERRUPTED'}
            saved = await asyncio.to_thread(run_change, self.engine, actor, run, kind, payload)
            self._wake_events(run)
            return saved

        partial = []
        fields = {'messageId': run + ':reply', 'blockId': run + ':text'}
        try:
            if (await emit('run.started', {'status': 'RUNNING'}))['status'] != 'RUNNING':
                return
            await asyncio.to_thread(self.require_current_model, actor, run)
            if resource_type == 'WORKFLOW':
                async def emit_node(kind, payload, node_type, state):
                    saved = await asyncio.to_thread(run_change, self.engine, actor, run, kind, payload,
                                                    node=(revision, node_type, state))
                    return saved['status'] == 'RUNNING'

                wf_scope = None
                wf_ai_adapter = None
                from service.workflows import _has_ai_nodes
                if _has_ai_nodes(model):
                    from service.agent_runtime import AgentRuntime, UsageMeter, freeze_execution_scope
                    from service.workflow_ai_nodes import build_ai_node_executor
                    target_entry = entry_resource_id or revision.rsplit(':', 1)[0]
                    wf_scope = scope or await asyncio.to_thread(
                        freeze_execution_scope, self.engine, actor, run, target_entry,
                        thinking_enabled=thinking_enabled, debug=debug,
                    )
                    kb_cb, graph_cb, cap_cb = self._build_runtime_callbacks()
                    meter = self.usage_meter if self.usage_meter is not None else UsageMeter(self.engine)
                    runtime = AgentRuntime(
                        self.engine,
                        self.model,
                        usage_meter=meter,
                        tools=self.tools,
                        knowledge_search=kb_cb,
                        graph_query=graph_cb,
                        capability_invoker=cap_cb,
                    )
                    wf_ai_adapter = build_ai_node_executor(
                        agent_runtime=runtime,
                        capability_invoker=cap_cb,
                        knowledge_search=kb_cb,
                        graph_query=graph_cb,
                    )

                while True:
                    previous, responses = await asyncio.to_thread(self.workflow_state, run)
                    result = await execute_graph(
                        model, message, emit_node,
                        previous=previous, responses=responses,
                        scope=wf_scope, ai_adapter=wf_ai_adapter, emit_sub_event=emit,
                    )
                    if result is not None:
                        await emit('run.completed', {'status': 'COMPLETED', 'result': result, 'code': ''})
                        return
                    if (await emit('workflow.waiting', {}))['status'] != 'RUNNING':
                        return
            if resource_type == 'AGENT':
                from service.agent_runtime import UsageMeter, run_agent_execution
                target_entry = entry_resource_id or revision.rsplit(':', 1)[0]
                kb_cb, graph_cb, cap_cb = self._build_runtime_callbacks()
                meter = self.usage_meter if self.usage_meter is not None else UsageMeter(self.engine)
                result = await run_agent_execution(
                    self.engine,
                    actor,
                    run,
                    target_entry,
                    message,
                    history,
                    model_fn=self.model,
                    events=emit,
                    thinking_enabled=thinking_enabled,
                    tools=self.tools,
                    knowledge_search=kb_cb,
                    graph_query=graph_cb,
                    capability_invoker=cap_cb,
                    usage_meter=meter,
                    scope=scope,
                    debug=debug,
                )
                if result is None or run in self.cancelled_runs or run in self.shutdown_interrupted_runs:
                    return
                await emit('run.completed', {'status': 'COMPLETED', 'result': result, 'code': ''})
                return
            working_history = list(history)
            tool_rounds = 0
            message_started = False
            reasoning_active = False
            reasoning_fields = {'messageId': run + ':reply', 'blockId': run + ':thinking'}
            while True:
                round_tool_calls = []
                async with aclosing(self.stream_model(actor, run, revision, model, message, working_history)) as deltas:
                    async for delta in deltas:
                        if isinstance(delta, dict):
                            chunk_type = delta.get('type')
                            if chunk_type == 'usage':
                                continue
                            if chunk_type in ('thinking', 'reasoning'):
                                r_delta = str(delta.get('delta') or '')
                                if r_delta and thinking_enabled:
                                    reasoning_active = True
                                    saved = await emit('reasoning.delta', {**reasoning_fields, 'delta': r_delta})
                                    if saved['status'] in TERMINAL:
                                        return
                                continue
                            if chunk_type in ('thinking_end', 'reasoning_end'):
                                if reasoning_active:
                                    await emit('reasoning.completed', reasoning_fields)
                                    reasoning_active = False
                                continue
                            if chunk_type == 'text':
                                delta = str(delta.get('delta') or '')
                                if not delta:
                                    continue
                            elif chunk_type == 'tool_call':
                                if reasoning_active:
                                    await emit('reasoning.completed', reasoning_fields)
                                    reasoning_active = False
                                tool_rounds += 1
                                if tool_rounds > self.max_tool_rounds:
                                    raise SessionError(422, 'TOOL_MAX_ROUNDS_EXCEEDED', '工具调用超过最大轮数限制')
                                name = delta.get('name', '')
                                arguments = delta.get('arguments')
                                saved = await emit('tool.started', {'toolName': name, 'round': tool_rounds, 'arguments': arguments})
                                if saved['status'] in TERMINAL:
                                    return
                                result = await asyncio.to_thread(self.invoke_tool, actor, delta)
                                saved = await emit('tool.completed', {'toolName': name, 'round': tool_rounds, 'result': result})
                                if saved['status'] in TERMINAL:
                                    return
                                step = {'role': 'tool', 'name': name, 'arguments': arguments, 'result': result}
                                working_history.append(step)
                                round_tool_calls.append(step)
                                continue
                            else:
                                raise SessionError(502, 'MODEL_OUTPUT_INVALID', '模型返回格式错误')
                        if reasoning_active:
                            await emit('reasoning.completed', reasoning_fields)
                            reasoning_active = False
                        if not message_started:
                            await emit('message.started', fields)
                            message_started = True
                        saved = await emit('message.delta', {**fields, 'delta': delta})
                        if saved['status'] in TERMINAL:
                            return
                        partial.append(delta)
                if not round_tool_calls:
                    break
            if reasoning_active:
                await emit('reasoning.completed', reasoning_fields)
            if not message_started:
                await emit('message.started', fields)
            await emit('message.completed', fields)
            await emit('run.completed', {'status': 'COMPLETED', 'result': {'text': ''.join(partial)}, 'code': ''})
        except asyncio.CancelledError:
            # 区分三类取消：
            # 1) 用户显式取消（cancelled_runs）：保持 CANCELLED 终态，不再追加事件；
            # 2) 服务优雅停机超时（shutdown_interrupted_runs / _shutting_down）：持久化一次 INTERRUPTED + SERVICE_SHUTDOWN；
            # 3) 其他外部任务取消：持久化 INTERRUPTED + SERVICE_RESTARTED。
            if run in self.cancelled_runs:
                raise
            if run in self.shutdown_interrupted_runs or self._shutting_down:
                await asyncio.shield(
                    emit('run.interrupted', {'status': 'INTERRUPTED', 'code': 'SERVICE_SHUTDOWN'})
                )
                return
            await asyncio.shield(
                emit('run.interrupted', {'status': 'INTERRUPTED', 'code': 'SERVICE_RESTARTED'})
            )
            raise
        except Exception as exc:
            if run in self.cancelled_runs or run in self.shutdown_interrupted_runs:
                return
            if not isinstance(exc, SessionError):
                logging.getLogger(__name__).warning('运行失败 runId=%s errorType=%s sqlState=%s',
                    run, type(exc).__name__, getattr(getattr(exc, 'orig', None), 'sqlstate', ''))
            await emit('run.failed', {'status': 'FAILED', 'code': exc.code if isinstance(exc, SessionError) else 'WORKFLOW_FAILED' if resource_type == 'WORKFLOW' else 'MODEL_FAILED'})
        finally:
            current = asyncio.current_task()
            if current is not None and self.tasks.get(run) is current:
                self.tasks.pop(run, None)
            self.cancelled_runs.discard(run)
            self.shutdown_interrupted_runs.discard(run)
            self._wake_events(run)

    async def shutdown_drain(self, *, grace_seconds: float | None = 0.0, force_exit_check=None) -> None:
        """优雅停机排空：先给予宽限期内自然完成机会，截止时主动取消剩余运行、等待上游清理并收尾终态。"""
        # 1. 宽限期内等待正在运行的聊天任务自然结束
        if self.tasks and (grace_seconds is None or grace_seconds > 0):
            deadline = None if grace_seconds is None else (monotonic() + grace_seconds)
            while self.tasks:
                if force_exit_check is not None and force_exit_check():
                    break
                active = [t for t in list(self.tasks.values()) if not t.done()]
                if not active:
                    break
                if deadline is None:
                    timeout = 0.1
                else:
                    remaining = deadline - monotonic()
                    if remaining <= 0:
                        break
                    timeout = min(0.1, remaining)
                await asyncio.wait(active, timeout=timeout)

        # 2. 截止后标记停机，对仍在运行的聊天任务主动取消并等待其完成上游流关闭与数据库 INTERRUPTED 收尾
        self._shutting_down = True
        remaining_items = [(rid, t) for rid, t in list(self.tasks.items()) if not t.done()]
        if remaining_items:
            tasks_to_await = []
            for rid, task in remaining_items:
                if rid not in self.cancelled_runs:
                    self.shutdown_interrupted_runs.add(rid)
                task.cancel()
                tasks_to_await.append(task)
            await asyncio.gather(*tasks_to_await, return_exceptions=True)
            for rid, task in remaining_items:
                if self.tasks.get(rid) is task:
                    self.tasks.pop(rid, None)
        self._wake_all_events()

    def cancel(self, actor, run):
        if run not in self.cancelled_runs:
            self.cancelled_runs.add(run)
        try:
            run_change(self.engine, actor, run, 'run.cancelled', {'status': 'CANCELLED', 'code': ''})
            view = self.read(actor, run, 'run')
        except Exception:
            self.cancelled_runs.discard(run)
            raise
        if view['status'] == 'CANCELLED':
            self._wake_events(run)
            task = self.tasks.get(run)
            if task is not None and not task.done():
                try:
                    loop = task.get_loop()
                    if not loop.is_closed():
                        loop.call_soon_threadsafe(task.cancel)
                except RuntimeError:
                    pass
        else:
            self.cancelled_runs.discard(run)
        return view

    async def events(self, actor, run, cursor=0):
        last_frame = monotonic()
        waiter = asyncio.Event()
        self._event_waiters.setdefault(run, set()).add(waiter)
        try:
            while True:
                waiter.clear()
                events, ended, latest = await asyncio.to_thread(read_events, self.engine, actor, run, cursor)
                for event in events:
                    cursor = event['sequence']
                    last_frame = monotonic()
                    yield f"id: {event['eventId']}\nevent: {event['type']}\ndata: {json.dumps(event, ensure_ascii=False)}\n\n"
                if ended and cursor >= latest:
                    return
                if not events:
                    if monotonic() - last_frame >= 15:
                        last_frame = monotonic()
                        yield ':keepalive\n\n'
                    try:
                        await asyncio.wait_for(waiter.wait(), timeout=0.05)
                    except TimeoutError:
                        pass
        except (asyncio.CancelledError, GeneratorExit):
            # 客户端断开或事件流关闭时立即退出轮询，不吞掉控制异常也不再产出事件
            raise
        finally:
            bucket = self._event_waiters.get(run)
            if bucket is not None:
                bucket.discard(waiter)
                if not bucket:
                    self._event_waiters.pop(run, None)

    def list_runs(self, actor, session='', resource='', status='', kind='', query='', page=None, size=None):
        paged = page is not None or size is not None
        page, size = 1 if page is None else page, 20 if size is None else size
        offset = (page - 1) * size
        if page < 1 or not 1 <= size <= 100 or offset > 2147483647:
            invalid('页码须大于0，每页条数须在1到100之间')
        values = {'owner': actor['userId'], 'session': session, 'resource': resource, 'status': status,
                  'kind': kind, 'q': query, 'size': size, 'offset': offset}
        filters = """FROM newplatform.runtime_run r JOIN newplatform.asset_resource a ON a.id=r.entry_resource_id
            WHERE r.owner_principal_id=:owner AND r.status_cd='VALID'
              AND (:session='' OR r.session_id=:session) AND (:resource='' OR r.entry_resource_id=:resource)
              AND (:status='' OR r.run_status=:status) AND (:kind='' OR a.resource_type=:kind)
              AND strpos(lower(r.input_text),lower(:q))>0"""
        with self.engine.connect() as db:
            if session:
                owned(db, 'chat_session', session, actor)
            items = [run_view(row) for row in db.execute(text('SELECT r.* ' + filters
                + ' ORDER BY r.accepted_at DESC,r.id' + (' LIMIT :size OFFSET :offset' if paged else '')), values).mappings()]
            states = node_states(db, [item['id'] for item in items])
            waiting = waiting_interactions(db, [item['id'] for item in items])
            for item in items:
                item['waitingInteractions'] = waiting.get(item['id'], [])
                item['nodes'] = states.get(item['id'], {})
            if not paged:
                return items
            total = db.execute(text('SELECT count(*) ' + filters), values).scalar_one()
            return {'items': items, 'total': total, 'page': page, 'pageSize': size, 'totalPages': (total + size - 1) // size}




    def update_session(self, actor, identifier, body):
        title, pinned = body.get('title'), body.get('pinned')
        if ('title' in body and (not isinstance(title, str) or not title.strip() or len(title.encode('utf-16-le')) // 2 > 160)
                or 'pinned' in body and not isinstance(pinned, bool)):
            invalid('请求字段或格式不合法')
        with self.engine.begin() as db:
            lock(db, 'runtime-session:' + identifier)
            row = owned(db, 'chat_session', identifier, actor)
            if 'title' in body or 'pinned' in body:
                row = db.execute(text("""UPDATE newplatform.chat_session SET title=COALESCE(:title,title),
                    pinned=COALESCE(:pinned,pinned),row_version=row_version+1
                    WHERE id=:id RETURNING *"""), {'id': identifier, 'title': title, 'pinned': pinned}).mappings().one()
            return session_view(row)

    def delete_session(self, actor, identifier):
        with self.engine.begin() as db:
            lock(db, 'runtime:session:' + identifier)
            lock(db, 'runtime-session:' + identifier)
            owned(db, 'chat_session', identifier, actor)
            runs = db.execute(text("""SELECT id FROM newplatform.runtime_run WHERE session_id=:id
                AND status_cd='VALID' AND NOT run_status=ANY(:terminal)"""),
                {'id': identifier, 'terminal': list(TERMINAL)}).scalars().all()
            for run in runs:
                self.cancel(actor, run)
            db.execute(text("""UPDATE newplatform.chat_session SET status_cd='DELETED',
                row_version=row_version+1,updated_at=now() WHERE id=:id"""), {'id': identifier})
        return {'id': identifier, 'deleted': True}








    def submit_response(self, actor, identifier, body):
        from service.directory_management import audit

        key = body.get('clientRequestId')
        action = 'WORKFLOW_INTERACTION_RESPONDED'
        try:
            if not isinstance(key, str) or not key.strip():
                invalid('clientRequestId不能为空')
            # 先在无锁只读连接中判定交互类型，避免持 runtime:run 咨询锁时重入 CreationService 导致真实 PG 死锁
            with self.engine.connect() as db:
                preview_item = owned(db, 'runtime_interaction', identifier, actor)
                is_creation = preview_item['interaction_kind'] == 'CREATION'
            if is_creation:
                creation_svc = self.creation_service
                if creation_svc is None:
                    from service.creation import CreationService
                    creation_svc = CreationService(self.engine)
                return creation_svc.respond(actor, identifier, body, key), None
            with self.engine.begin() as db:
                item = owned(db, 'runtime_interaction', identifier, actor)
                run = item['run_id']
                lock(db, 'runtime:run:' + run)
                item = owned(db, 'runtime_interaction', identifier, actor)
                row = owned(db, 'runtime_run', run, actor)
                if item['interaction_kind'] != 'WORKFLOW':
                    invalid('当前候选服务只支持工作流或对话式创建人工输入')
                if item['interaction_status'] == 'RESPONDED':
                    return {'interactionId': identifier, 'runId': run, 'status': 'ALREADY_ACCEPTED'}, None
                if row['run_status'] in TERMINAL:
                    raise SessionError(409, 'RUN_TERMINATED', '运行已经终结，不能继续')
                if row['run_status'] not in ('WAITING_INPUT', 'RUNNING', 'QUEUED') or item['interaction_status'] != 'WAITING':
                    raise SessionError(409, 'CONFLICT', '人工输入当前不可提交')
                entry = row['entry_resource_id']
                require(db, directory_row(db, entry), actor, entry, 'USE')
                if item['expires_at'] is not None and db.execute(text('SELECT clock_timestamp()>=:expires'),
                                                                  {'expires': item['expires_at']}).scalar_one():
                    raise SessionError(409, 'INTERACTION_EXPIRED', '人工输入已过期')
                fixed = db.execute(text("""SELECT revision_id FROM newplatform.runtime_run_resource
                    WHERE run_id=:id AND is_entry AND status_cd='VALID'"""), {'id': run}).scalar_one()
                snapshot = snapshots(db, [fixed])[fixed]
                if snapshot['type'] != 'WORKFLOW':
                    invalid('当前候选服务只支持普通工作流人工输入')
                response = body.get('response')
                db.execute(text("""
                    UPDATE newplatform.runtime_interaction SET interaction_status='RESPONDED',response_data=:response,
                        response_request_id=:key,responded_at=now(),row_version=row_version+1,updated_at=now()
                    WHERE id=:id
                """), {'id': identifier, 'key': key, 'response': json.dumps('' if response is None else response,
                                                                           ensure_ascii=False)})
                db.execute(text("""UPDATE newplatform.runtime_node_run SET node_status='PENDING',
                    row_version=row_version+1,updated_at=now() WHERE run_id=:id AND node_id=:node"""),
                    {'id': run, 'node': item['node_id']})
                resume = row['run_status'] == 'WAITING_INPUT'
                if resume:
                    db.execute(text("UPDATE newplatform.runtime_run SET run_status='QUEUED' WHERE id=:id"), {'id': run})
                append_event(db, row, 'interaction.responded', {'interactionId': identifier, 'nodeId': item['node_id']})
                work = (snapshot['config'], row['input_text'], [], 'WORKFLOW', fixed) if resume else None
        except SessionError as exc:
            audit(self.engine, actor, action, ('INTERACTION', None, None), exc)
            raise
        audit(self.engine, actor, action, ('INTERACTION', identifier, None), None)
        return {'interactionId': identifier, 'runId': run, 'status': 'ACCEPTED'}, work


