"""单元 23 & 25：AG-UI 1.0 协议适配器 + 对话式资源创建（STAR-5 / A2UI 0.8）单元测试。

全部使用内存替身与 FastAPI TestClient 隔离验证，不连接外网或真实业务数据库。
"""

from __future__ import annotations

from contextlib import contextmanager
from copy import deepcopy
from datetime import datetime, timezone
import json
import unittest
from unittest.mock import patch
from uuid import uuid4

from fastapi import APIRouter, FastAPI
from fastapi.responses import JSONResponse
from fastapi.testclient import TestClient

from controller.ag_ui import mount_ag_ui
from controller.creation import mount_creation
from service.ag_ui import (
    AgUiService,
    format_ag_ui_sse,
    parse_ag_ui_cursor,
    project_ag_ui_event,
)
from service.creation import (
    A2UI_CATALOG_ID,
    CREATION_MODE,
    CreationActions,
    CreationPlan,
    CreationService,
    CreationStep,
    ProposalRecord,
    StepRecord,
    build_a2ui_messages,
    canonical_fingerprint,
    validate_a2ui_client_action,
    validate_a2ui_server_message,
    validate_ag_ui_input,
    validate_http_request_creation_config,
)
from service.local_session import SessionError


class FakeEngine:
    @contextmanager
    def connect(self):
        yield object()

    @contextmanager
    def begin(self):
        yield object()


def make_actor(
    user_id: str = 'user-1',
    *,
    admin: bool = False,
    capabilities: tuple[str, ...] = ('RESOURCE_CREATE',),
    api_key_id: str = '',
) -> dict:
    return {
        'userId': user_id,
        'displayName': f'测试员-{user_id}',
        'platformAdmin': admin,
        'capabilities': list(capabilities),
        'orgIds': ['org-1'],
        'apiKeyId': api_key_id,
        'requestId': 'req-agui-1',
    }


def valid_ag_ui_input(
    thread_id: str = 'sess-1',
    run_id: str = 'client-req-1',
    resource_id: str = 'model-1',
    content: str = '请帮我创建一个订单客服智能体',
    creation_context: dict | None = None,
) -> dict:
    forwarded: dict = {
        'resourceId': resource_id,
        'attachmentIds': [],
        'protocols': {
            'agUi': '1.0',
            'a2ui': '0.8',
            'catalogId': A2UI_CATALOG_ID,
        },
    }
    if creation_context is not None:
        forwarded['creationContext'] = creation_context
    return {
        'protocolVersion': '1.0',
        'threadId': thread_id,
        'runId': run_id,
        'state': {},
        'messages': [{'id': 'm-1', 'role': 'user', 'content': content}],
        'tools': [],
        'context': [],
        'forwardedProps': forwarded,
    }


class InMemoryCreationStore:
    """无数据库依赖的内存状态存储，完整模拟事务锁、乐观锁、事件序号与持久化回执。"""

    def __init__(self):
        self.sessions: dict[str, dict] = {}
        self.runs: dict[str, dict] = {}
        self.events: dict[str, list[dict]] = {}
        self.proposals: dict[str, ProposalRecord] = {}
        self.steps: dict[str, list[StepRecord]] = {}
        self.interactions: dict[str, dict] = {}

    def seed_session(self, session_id: str, owner_id: str, entry_resource_id: str = 'model-1') -> dict:
        row = {
            'id': session_id,
            'owner_principal_id': owner_id,
            'entry_resource_id': entry_resource_id,
            'title': '测试会话',
        }
        self.sessions[session_id] = row
        return row

    def seed_run(
        self,
        run_id: str,
        session_id: str,
        owner_id: str,
        *,
        resource_id: str = 'model-1',
        client_request_id: str = 'k-1',
        execution_mode: str = CREATION_MODE,
        run_status: str = 'RUNNING',
        result_data: dict | None = None,
    ) -> dict:
        row = {
            'id': run_id,
            'session_id': session_id,
            'owner_principal_id': owner_id,
            'entry_resource_id': resource_id,
            'client_request_id': client_request_id,
            'execution_mode': execution_mode,
            'run_status': run_status,
            'last_sequence': 0,
            'cancel_requested': False,
            'input_text': '创建资源',
            'result_data': json.dumps(result_data or {}, ensure_ascii=False),
        }
        self.runs[run_id] = row
        self.events.setdefault(run_id, [])
        return row

    def run_in_lock(self, _lock_keys, work):
        return work(object())

    def find_proposal(self, _db, proposal_id: str):
        row = self.proposals.get(proposal_id)
        return deepcopy(row) if row else None

    def get_proposal(self, _db, proposal_id: str):
        row = self.find_proposal(_db, proposal_id)
        if row is None:
            raise SessionError(404, 'NOT_FOUND', '创建提案不存在')
        return row

    def find_active_proposal_by_run(self, _db, run_id: str):
        for row in self.proposals.values():
            if row.active_run_id == run_id and row.status_cd == 'VALID':
                return deepcopy(row)
        return None

    def insert_proposal(self, _db, row: ProposalRecord):
        row.version = 1
        self.proposals[row.id] = deepcopy(row)

    def update_proposal(self, _db, row: ProposalRecord):
        cur = self.proposals[row.id]
        if cur.version != row.version:
            raise SessionError(409, 'VERSION_CONFLICT', '创建提案已被并发修改')
        row.version += 1
        self.proposals[row.id] = deepcopy(row)

    def list_steps(self, _db, proposal_id: str):
        return [deepcopy(s) for s in self.steps.get(proposal_id, [])]

    def insert_step(self, _db, step: StepRecord):
        step.version = 1
        self.steps.setdefault(step.proposal_id, []).append(deepcopy(step))

    def update_step(self, _db, step: StepRecord):
        bucket = self.steps.setdefault(step.proposal_id, [])
        for idx, cur in enumerate(bucket):
            if cur.id == step.id:
                if cur.step_status == 'SUCCEEDED' or cur.version != step.version:
                    raise SessionError(409, 'ACTION_CONFLICT', '步骤已成功或被并发修改')
                step.version += 1
                bucket[idx] = deepcopy(step)
                return
        raise SessionError(404, 'NOT_FOUND', '步骤不存在')

    def used_action_key(self, _db, proposal_id: str, client_request_id: str) -> bool:
        for item in self.interactions.values():
            if (
                (item.get('creation_proposal_id') == proposal_id or str(item.get('node_id', '')).startswith(f'creation:{proposal_id}:r'))
                and item.get('response_request_id') == client_request_id
                and item.get('interaction_status') == 'RESPONDED'
            ):
                return True
        return False

    def get_session(self, _db, session_id: str):
        row = self.sessions.get(session_id)
        if row is None:
            raise SessionError(404, 'NOT_FOUND', '会话不存在或已删除')
        return deepcopy(row)

    def get_run(self, _db, run_id: str):
        row = self.runs.get(run_id)
        if row is None:
            raise SessionError(404, 'NOT_FOUND', '运行不存在或已删除')
        return deepcopy(row)

    def find_run_by_client_request(self, _db, session_id: str, key: str):
        for row in self.runs.values():
            if row['session_id'] == session_id and row.get('client_request_id') == key:
                return deepcopy(row)
        return None

    def get_interaction(self, _db, interaction_id: str):
        row = self.interactions.get(interaction_id)
        if row is None:
            raise SessionError(404, 'NOT_FOUND', '交互不存在或已删除')
        return deepcopy(row)

    def create_creation_interaction(self, _db, interaction_id, owner_id, run_id, proposal_id, revision, form_schema):
        self.interactions[interaction_id] = {
            'id': interaction_id,
            'owner_principal_id': owner_id,
            'run_id': run_id,
            'node_id': f'creation:{proposal_id}:r{revision}',
            'interaction_kind': 'CREATION',
            'creation_proposal_id': proposal_id,
            'creation_revision': revision,
            'interaction_status': 'WAITING',
            'form_schema': json.dumps(form_schema, ensure_ascii=False),
            'response_data': None,
            'response_request_id': None,
        }

    def save_interaction_responded(self, _db, interaction_id, client_request_id, response_payload):
        row = self.interactions[interaction_id]
        row['interaction_status'] = 'RESPONDED'
        row['response_request_id'] = client_request_id
        row['response_data'] = json.dumps(response_payload, ensure_ascii=False)

    def save_run_fields(self, _db, run_id, *, status=None, result_data=None, error_code=None,
                        cancel_requested=None, mark_finished=False, mark_started=False):
        row = self.runs[run_id]
        if status is not None:
            row['run_status'] = status
        if result_data is not None:
            row['result_data'] = json.dumps(result_data, ensure_ascii=False)
        if error_code is not None:
            row['error_code'] = error_code
        if cancel_requested is not None:
            row['cancel_requested'] = cancel_requested
        return deepcopy(row)

    def emit_event(self, _db, run_row, event_type, payload):
        row = self.runs[run_row['id']]
        row['last_sequence'] += 1
        seq = row['last_sequence']
        self.events.setdefault(row['id'], []).append({
            'eventId': f"{row['id']}:{seq}",
            'runId': row['id'],
            'sessionId': row['session_id'],
            'sequence': seq,
            'type': event_type,
            'timestamp': datetime.now(timezone.utc).isoformat().replace('+00:00', 'Z'),
            'payload': deepcopy(payload),
        })
        return deepcopy(row)

    def create_continuation_run(self, _db, actor, source_run, client_request_id, link):
        new_id = f'run-cont-{uuid4().hex[:8]}'
        row = self.seed_run(
            new_id,
            source_run['session_id'],
            actor['userId'],
            resource_id=source_run['entry_resource_id'],
            client_request_id=client_request_id,
            execution_mode=CREATION_MODE,
            run_status='QUEUED',
            result_data={'creationLink': link},
        )
        self.emit_event(_db, row, 'run.accepted', {
            'status': 'QUEUED',
            'resourceId': source_run['entry_resource_id'],
            'creationLink': link,
        })
        return self.get_run(_db, new_id)

    def read_events(self, _engine, actor, run_id: str, after: int):
        row = self.runs.get(run_id)
        if row is None:
            raise SessionError(404, 'NOT_FOUND', '运行不存在或已删除')
        if row['owner_principal_id'] != actor['userId']:
            raise SessionError(403, 'PERMISSION_DENIED', '无权读取其他用户的个人内容')
        items = [e for e in self.events.get(run_id, []) if e['sequence'] > after]
        ended = row['run_status'] in {'COMPLETED', 'FAILED', 'CANCELLED', 'INTERRUPTED'}
        return items, ended, row['last_sequence']


class FakeCreationActions(CreationActions):
    """隔离数据库调用的领域动作替身，用于精准断言权限、草稿保存与幂等次数。"""

    def __init__(self, *, fail_step_keys: set[str] | None = None, allow_view: bool = True):
        super().__init__(FakeEngine(), secret_names=lambda: {'ERP_TOKEN'})
        self.saved_calls: list[tuple[str, dict]] = []
        self.fail_step_keys = set(fail_step_keys or ())
        self.allow_view = allow_view

    def _require_published_resource(self, actor, resource_id, expected_type):
        if resource_id == 'unpublished-model':
            raise SessionError(409, 'RESOURCE_NOT_PUBLISHED', '依赖类型不符或尚未发布')
        return {'id': resource_id, 'type': expected_type, 'status': 'PUBLISHED', 'publishedVersion': 1, 'config': {}}

    def _preview_resource(self, actor, body):
        res = dict(body)
        res['bindings'] = list(body.get('explicitBindings') or [])
        res['dependencyVersions'] = {}
        return res

    def inspect_schedule(self, actor, payload):
        if not {'name', 'resourceId', 'input', 'kind', 'at', 'intervalSeconds', 'cron',
                'timeZone', 'misfirePolicy', 'overlapPolicy', 'maxQueued', 'enabled', 'publishedVersion'}.issuperset(payload.keys()) or payload.get('enabled') is True:
            raise SessionError(422, 'VALIDATION_FAILED', '对话创建计划不允许启用或注入额外字段')
        res = dict(payload)
        res['enabled'] = False
        res['publishedVersion'] = 1
        res.setdefault('kind', 'ONCE')
        res.setdefault('timeZone', 'Asia/Shanghai')
        res.setdefault('misfirePolicy', 'SKIP')
        res.setdefault('overlapPolicy', 'SKIP')
        res.setdefault('maxQueued', 10)
        if not res.get('resourceId'):
            raise SessionError(422, 'VALIDATION_FAILED', '请在预览表单选择已发布的智能体或工作流')
        if not res.get('name'):
            raise SessionError(422, 'VALIDATION_FAILED', '请填写计划名称')
        return res

    def form_options(self, actor, plan):
        return {
            'models': [{'id': 'model-1', 'name': '通义千问', 'capabilities': ['CHAT', 'EMBEDDING']}],
            'organizations': [{'id': 'org-1', 'name': '数字能源部'}],
            'entries': [{'id': 'agent-pub-1', 'name': '巡检助手', 'capabilities': []}],
        }

    def save_resource(self, actor, step, payload):
        if step.step_key in self.fail_step_keys:
            raise SessionError(409, 'RESOURCE_SAVE_CONFLICT', '模拟子步骤落库失败')
        self.saved_calls.append((step.step_key, deepcopy(payload)))
        target_id = f'draft-{step.step_key}-{len(self.saved_calls)}'
        return {
            'id': target_id,
            'targetId': target_id,
            'resourceType': step.resource_type,
            'name': payload.get('name', ''),
            'actualStatus': 'DRAFT',
            'publishedVersion': 0,
            'bindings': payload.get('explicitBindings', []),
            'notice': '已保存草稿，尚未发布。',
        }

    def save_schedule(self, actor, payload):
        self.saved_calls.append(('schedule', deepcopy(payload)))
        return {
            'id': 'sched-1',
            'targetId': 'sched-1',
            'name': payload.get('name', ''),
            'enabled': False,
            'publishedVersion': 1,
            'kind': payload.get('kind', 'ONCE'),
            'timeZone': payload.get('timeZone', 'Asia/Shanghai'),
            'notice': '已保存，当前未启用，不会按计划自动执行；启用须另行确认。',
        }

    def navigation(self, actor, step):
        if step.step_status != 'SUCCEEDED' or not step.target_id:
            return {}
        if step.resource_type == 'SCHEDULE':
            return {'path': f'/schedules?schedule={step.target_id}', 'label': '查看未启用计划'}
        if not self.allow_view:
            return {'notice': '当前无配置查看权限，仅保留安全回执'}
        if step.resource_type == 'AGENT':
            return {'path': f'/agents?resource={step.target_id}', 'label': '查看草稿（尚未发布）'}
        if step.resource_type == 'KNOWLEDGE':
            return {'path': f'/knowledge/{step.target_id}', 'label': '查看草稿（尚未发布）'}
        return {'path': f'/resources/{step.resource_type}?resource={step.target_id}', 'label': '查看草稿（尚未发布）'}

    def processing(self, actor, step):
        if not step.document_id:
            return {}
        if not self.allow_view:
            return {'availability': 'NOT_VISIBLE', 'notice': '当前无文档处理状态查看权限，仅保留历史提交回执。'}
        return {'availability': 'AVAILABLE', 'documentId': step.document_id, 'documentStatus': 'INDEXING', 'jobId': step.job_id or 'job-1'}


def _build_action_envelope(proposal: dict, action_name: str, client_request_id: str, extra_ctx: dict | None = None) -> dict:
    ctx = {
        'proposalId': proposal['proposalId'],
        'revision': proposal['revision'],
        'hash': proposal['hash'],
    }
    if extra_ctx:
        ctx.update(extra_ctx)
    return {
        'interactionId': proposal['interactionId'],
        'proposalRevision': proposal['revision'],
        'proposalHash': proposal['hash'],
        'clientRequestId': client_request_id,
        'message': {
            'userAction': {
                'name': action_name,
                'surfaceId': proposal['surfaceId'],
                'sourceComponentId': action_name,
                'timestamp': '2026-12-22T02:00:00Z',
                'context': ctx,
            }
        },
    }


class AgUiAndCreationTest(unittest.TestCase):
    # ------------------------------------------------------------------
    # 1. AG-UI 1.0 事件映射、协议校验与 SSE 帧测试
    # ------------------------------------------------------------------

    def test_ag_ui_event_projection_matches_official_schema(self):
        run = {
            'id': 'biz-run-1',
            'sessionId': 'sess-1',
            'clientRequestId': 'client-k-1',
            'resourceId': 'model-1',
        }
        ts = '2026-12-22T02:30:00Z'

        e_start = project_ag_ui_event(run, {'sequence': 1, 'type': 'run.accepted', 'timestamp': ts, 'payload': {'status': 'QUEUED'}})
        self.assertEqual(e_start['type'], 'RUN_STARTED')
        self.assertEqual(e_start['protocolVersion'], '1.0')
        self.assertEqual(e_start['threadId'], 'sess-1')
        self.assertEqual(e_start['runId'], 'client-k-1')
        self.assertEqual(e_start['metadata']['businessRunId'], 'biz-run-1')
        self.assertEqual(e_start['metadata']['sequence'], 1)
        self.assertIsInstance(e_start['timestamp'], int)

        e_msg_s = project_ag_ui_event(run, {'sequence': 2, 'type': 'message.started', 'timestamp': ts, 'payload': {'messageId': 'm1'}})
        self.assertEqual(e_msg_s['type'], 'TEXT_MESSAGE_START')
        self.assertEqual(e_msg_s['role'], 'assistant')

        e_msg_d = project_ag_ui_event(run, {'sequence': 3, 'type': 'message.delta', 'timestamp': ts, 'payload': {'messageId': 'm1', 'delta': '你好'}})
        self.assertEqual(e_msg_d['type'], 'TEXT_MESSAGE_CONTENT')
        self.assertEqual(e_msg_d['delta'], '你好')

        e_msg_e = project_ag_ui_event(run, {'sequence': 4, 'type': 'message.completed', 'timestamp': ts, 'payload': {'messageId': 'm1'}})
        self.assertEqual(e_msg_e['type'], 'TEXT_MESSAGE_END')

        # 规划工具 -> 标准 TOOL_CALL_* 事件
        e_t_start = project_ag_ui_event(run, {'sequence': 5, 'type': 'tool.started', 'timestamp': ts, 'payload': {'name': 'propose_resource_creation', 'callId': 'c1'}})
        self.assertEqual(e_t_start['type'], 'TOOL_CALL_START')
        self.assertEqual(e_t_start['toolCallName'], 'propose_resource_creation')

        e_t_args = project_ag_ui_event(run, {'sequence': 6, 'type': 'tool.arguments', 'timestamp': ts, 'payload': {'name': 'propose_resource_creation', 'callId': 'c1', 'arguments': {'resourceType': 'AGENT'}}})
        self.assertEqual(e_t_args['type'], 'TOOL_CALL_ARGS')
        self.assertIn('AGENT', e_t_args['delta'])

        e_t_end = project_ag_ui_event(run, {'sequence': 7, 'type': 'tool.ended', 'timestamp': ts, 'payload': {'name': 'propose_resource_creation', 'callId': 'c1'}})
        self.assertEqual(e_t_end['type'], 'TOOL_CALL_END')

        e_t_res = project_ag_ui_event(run, {'sequence': 8, 'type': 'tool.completed', 'timestamp': ts, 'payload': {'name': 'propose_resource_creation', 'callId': 'c1', 'result': {'proposalId': 'p1'}}})
        self.assertEqual(e_t_res['type'], 'TOOL_CALL_RESULT')
        self.assertEqual(e_t_res['messageId'], 'tool-result-c1')

        # 非规划工具走 CUSTOM
        e_other_tool = project_ag_ui_event(run, {'sequence': 9, 'type': 'tool.started', 'timestamp': ts, 'payload': {'name': 'other_tool', 'callId': 'c2'}})
        self.assertEqual(e_other_tool['type'], 'CUSTOM')
        self.assertEqual(e_other_tool['name'], 'platform.tool.started')

        # 状态快照与 A2UI / 交互 CUSTOM
        e_state = project_ag_ui_event(run, {'sequence': 10, 'type': 'creation.state', 'timestamp': ts, 'payload': {'proposalId': 'p1', 'phase': 'WAITING_CONFIRMATION'}})
        self.assertEqual(e_state['type'], 'STATE_SNAPSHOT')
        self.assertEqual(e_state['snapshot']['creation']['proposalId'], 'p1')

        e_a2ui = project_ag_ui_event(run, {'sequence': 11, 'type': 'creation.a2ui', 'timestamp': ts, 'payload': {'messages': []}})
        self.assertEqual(e_a2ui['type'], 'CUSTOM')
        self.assertEqual(e_a2ui['name'], 'platform.a2ui.v0_8')

        e_int = project_ag_ui_event(run, {'sequence': 12, 'type': 'interaction.required', 'timestamp': ts, 'payload': {'interactionId': 'i1'}})
        self.assertEqual(e_int['type'], 'CUSTOM')
        self.assertEqual(e_int['name'], 'platform.interaction')

        # 终态事件：成功、取消、失败
        e_ok = project_ag_ui_event(run, {'sequence': 13, 'type': 'run.completed', 'timestamp': ts, 'payload': {'result': {'text': '完成'}}})
        self.assertEqual(e_ok['type'], 'RUN_FINISHED')
        self.assertEqual(e_ok['outcome'], {'type': 'success'})

        e_cancel = project_ag_ui_event(run, {'sequence': 14, 'type': 'run.cancelled', 'timestamp': ts, 'payload': {'result': {}}})
        self.assertEqual(e_cancel['type'], 'RUN_FINISHED')
        self.assertEqual(e_cancel['outcome'], {'type': 'cancelled'})

        e_err = project_ag_ui_event(run, {'sequence': 15, 'type': 'run.failed', 'timestamp': ts, 'payload': {'code': 'MODEL_FAILED', 'result': {'partial': True}}})
        self.assertEqual(e_err['type'], 'RUN_ERROR')
        self.assertEqual(e_err['code'], 'MODEL_FAILED')
        self.assertEqual(e_err['metadata']['result'], {'partial': True})

        sse_frame = format_ag_ui_sse(1, e_start)
        self.assertTrue(sse_frame.startswith('id: 1\nevent: RUN_STARTED\ndata: '))
        self.assertTrue(sse_frame.endswith('\n\n'))

    def test_ag_ui_input_and_cursor_validation(self):
        validate_ag_ui_input(valid_ag_ui_input())

        # 不支持的协议/目录 -> 406 PROTOCOL_UNSUPPORTED
        bad_proto = valid_ag_ui_input()
        bad_proto['forwardedProps']['protocols']['catalogId'] = 'urn:other:catalog'
        with self.assertRaises(SessionError) as ctx:
            validate_ag_ui_input(bad_proto)
        self.assertEqual(ctx.exception.status, 406)
        self.assertEqual(ctx.exception.code, 'PROTOCOL_UNSUPPORTED')

        # 客户端注入工具 -> 422 PROTOCOL_INVALID
        injected = valid_ag_ui_input()
        injected['tools'] = [{'name': 'evil', 'description': 'x', 'parameters': {}}]
        with self.assertRaises(SessionError) as ctx:
            validate_ag_ui_input(injected)
        self.assertEqual(ctx.exception.status, 422)
        self.assertEqual(ctx.exception.code, 'PROTOCOL_INVALID')

        # 游标解析边界
        self.assertEqual(parse_ag_ui_cursor(0, '5'), 5)
        self.assertEqual(parse_ag_ui_cursor(3, '9'), 3)
        with self.assertRaises(SessionError) as ctx:
            parse_ag_ui_cursor(-1, None)
        self.assertEqual(ctx.exception.status, 400)
        with self.assertRaises(SessionError) as ctx:
            parse_ag_ui_cursor(0, 'not-a-number')
        self.assertEqual(ctx.exception.status, 400)

    # ------------------------------------------------------------------
    # 2. A2UI 白名单组件、计划校验与草稿/自动化安全边界测试
    # ------------------------------------------------------------------

    def test_a2ui_whitelist_and_security_boundaries(self):
        proposal = ProposalRecord(
            id='p-1', owner_principal_id='user-1', session_id='sess-1',
            run_id='run-1', active_run_id='run-1', surface_id='creation-p-1',
            resource_type='AGENT', revision=1, proposal_hash='abc123',
        )
        plan = CreationPlan.parse({
            'resourceType': 'AGENT',
            'steps': [{
                'stepKey': 'agentMain',
                'operationKind': 'CREATE_RESOURCE',
                'resourceType': 'AGENT',
                'payload': {
                    'name': '订单助手',
                    'ownerOrgId': 'org-1',
                    'config': {'modelId': 'model-1', 'systemPrompt': '解答订单问题'},
                },
                'dependsOn': [],
            }],
            'missing': [],
            'sources': {'name': '用户输入'},
        })
        msgs = build_a2ui_messages(proposal, plan, json.dumps(plan.as_dict(), ensure_ascii=False))
        self.assertEqual(len(msgs), 3)
        self.assertIn('surfaceUpdate', msgs[0])
        self.assertIn('dataModelUpdate', msgs[1])
        self.assertEqual(msgs[2]['beginRendering']['catalogId'], A2UI_CATALOG_ID)

        # 非白名单组件（例如注入自定义 Script 组件）必须被拦截
        evil_msg = {
            'surfaceUpdate': {
                'surfaceId': 'creation-p-1',
                'components': [{'id': 'x', 'component': {'Script': {'code': 'alert(1)'}}}],
            }
        }
        with self.assertRaises(SessionError) as ctx:
            validate_a2ui_server_message(evil_msg)
        self.assertEqual(ctx.exception.status, 422)

        # 非法动作（如尝试直接发布 publish_now）必须被拒绝
        evil_action = {
            'userAction': {
                'name': 'publish_now',
                'surfaceId': 'creation-p-1',
                'sourceComponentId': 'publish_now',
                'timestamp': '2026-12-22T02:00:00Z',
                'context': {},
            }
        }
        with self.assertRaises(SessionError) as ctx:
            validate_a2ui_client_action(evil_action)
        self.assertEqual(ctx.exception.status, 422)
        self.assertEqual(ctx.exception.code, 'ACTION_UNSUPPORTED')

        # 自动化计划严禁传入 enabled=True
        actions = FakeCreationActions()
        sched_plan = CreationPlan.parse({
            'resourceType': 'SCHEDULE',
            'steps': [{
                'stepKey': 'sched1',
                'operationKind': 'SAVE_SCHEDULE',
                'resourceType': 'SCHEDULE',
                'payload': {'name': '日报', 'resourceId': 'agent-pub-1', 'enabled': True, 'kind': 'ONCE', 'at': '2026-12-30T08:00:00Z'},
                'dependsOn': [],
            }],
            'missing': [],
            'sources': {},
        })
        normalized_sched = actions.normalize(make_actor(), sched_plan, user_update=True)
        self.assertTrue(any('不允许启用' in item for item in normalized_sched.missing))

        # HTTP_REQUEST 的 GIMS 签名仅平台管理员可用
        with self.assertRaises(SessionError) as ctx:
            validate_http_request_creation_config(
                make_actor(admin=False),
                {'method': 'GET', 'url': 'https://api.example.com/items', 'readOnly': True, 'authMode': 'GIMS'},
            )
        self.assertEqual(ctx.exception.status, 403)
        self.assertEqual(ctx.exception.code, 'HTTP_GIMS_ADMIN_REQUIRED')

        # 明文密钥必须被拦截
        secret_plan = CreationPlan.parse({
            'resourceType': 'TOOL',
            'steps': [{
                'stepKey': 'tool1',
                'operationKind': 'CREATE_RESOURCE',
                'resourceType': 'TOOL',
                'payload': {'name': '查询工具', 'config': {'kind': 'HTTP', 'url': 'https://example.com', 'apiKey': 'sk-plain'}},
                'dependsOn': [],
            }],
            'missing': [],
            'sources': {},
        })
        with self.assertRaises(SessionError) as ctx:
            actions.normalize(make_actor(), secret_plan, user_update=True)
        self.assertEqual(ctx.exception.code, 'VALIDATION_FAILED')

        # 未在 dependsOn 声明的 step: 引用必须拒绝
        bad_ref = CreationPlan.parse({
            'resourceType': 'AGENT',
            'steps': [
                {'stepKey': 'tool1', 'operationKind': 'CREATE_RESOURCE', 'resourceType': 'TOOL', 'payload': {'name': 'T', 'config': {'kind': 'HTTP', 'url': 'https://a.com'}}, 'dependsOn': []},
                {'stepKey': 'agent1', 'operationKind': 'CREATE_RESOURCE', 'resourceType': 'AGENT', 'payload': {'name': 'A', 'explicitBindings': ['step:tool1'], 'config': {'modelId': 'model-1', 'systemPrompt': 'hi'}}, 'dependsOn': []},
            ],
            'missing': [],
            'sources': {},
        })
        with self.assertRaises(SessionError) as ctx:
            actions.normalize(make_actor(), bad_ref, user_update=False)
        self.assertEqual(ctx.exception.code, 'CREATION_PLAN_INVALID')

    # ------------------------------------------------------------------
    # 3. 端到端 HTTP：提案预览、修订冲突、确认落草稿幂等、越权拒绝
    # ------------------------------------------------------------------

    def _build_client(self, actor_ref: dict, store: InMemoryCreationStore, actions: FakeCreationActions):
        app = FastAPI()
        router = APIRouter(prefix='/api')

        def fake_error(_request, exc, protected=False):
            return JSONResponse({'code': exc.code, 'message': exc.message}, status_code=exc.status)

        creation = CreationService(FakeEngine(), store=store, actions=actions)
        ag_ui = AgUiService(
            FakeEngine(),
            creation,
            event_reader=store.read_events,
            poll_interval=0.01,
        )
        # 替换 require_ag_ui_run 读取内存 store
        def mem_require_ag_ui_run(actor, run_id):
            if actor.get('apiKeyId') or str(actor.get('userId', '')).startswith('api-key:'):
                raise SessionError(403, 'PERMISSION_DENIED', '开放 Key 不支持创建协议')
            row = store.get_run(None, run_id)
            if row['owner_principal_id'] != actor['userId']:
                raise SessionError(403, 'PERMISSION_DENIED', '无权读取其他用户的个人内容')
            if row['execution_mode'] != CREATION_MODE:
                raise SessionError(409, 'TRANSPORT_MISMATCH', '该运行使用原平台事件流')
            return row

        ag_ui.require_ag_ui_run = mem_require_ag_ui_run

        mount_creation(router, FakeEngine(), lambda _req: actor_ref['actor'], fake_error, creation_service=creation)
        mount_ag_ui(router, FakeEngine(), lambda _req: actor_ref['actor'], fake_error, creation_service=creation, ag_ui_service=ag_ui)
        app.include_router(router)
        return TestClient(app), creation, ag_ui

    def test_proposal_preview_update_stale_confirm_idempotent_and_sse(self):
        store = InMemoryCreationStore()
        actions = FakeCreationActions()
        owner = make_actor('user-1')
        actor_ref = {'actor': owner}
        client, creation, _ag_ui = self._build_client(actor_ref, store, actions)

        store.seed_session('sess-1', 'user-1')
        store.seed_run('run-1', 'sess-1', 'user-1', client_request_id='req-k-1', run_status='RUNNING')

        # 1) 规划提案（尚未落库创建任何资源）
        with patch('service.creation.store_message'):
            proposed = creation.propose(owner, 'run-1', {
                'resourceType': 'AGENT',
                'steps': [{
                    'stepKey': 'agentMain',
                    'operationKind': 'CREATE_RESOURCE',
                    'resourceType': 'AGENT',
                    'payload': {
                        'name': '初始名称',
                        'ownerOrgId': 'org-1',
                        'config': {'modelId': 'model-1', 'systemPrompt': '请回答订单查询'},
                    },
                    'dependsOn': [],
                }],
                'missing': [],
                'sources': {'name': '助手建议'},
            })
            proposal_id = proposed['proposalId']
            self.assertEqual(proposed['revision'], 1)
            self.assertEqual(proposed['phase'], 'WAITING_CONFIRMATION')
            self.assertEqual(len(actions.saved_calls), 0)

            # 生成预览交互
            creation.preview(owner, proposal_id)

            # 2) GET /api/creation-proposals/{id} 返回预览与 A2UI messages
            resp_get = client.get(f'/api/creation-proposals/{proposal_id}')
            self.assertEqual(resp_get.status_code, 200)
            p1 = resp_get.json()
            self.assertEqual(p1['revision'], 1)
            self.assertEqual(len(p1['messages']), 3)
            self.assertTrue(p1['allowedActions'])

            # 3) update_proposal 修改名称 -> 推进 revision=2 与新 hash
            updated_plan = deepcopy(p1['plan'])
            update_env = _build_action_envelope(p1, 'update_proposal', 'act-update-1', {
                'planJson': json.dumps(updated_plan, ensure_ascii=False),
                'fields': {'agentMain_name': '订单客服草稿'},
            })
            resp_upd = client.post(f'/api/creation-proposals/{proposal_id}/actions', json=update_env)
            self.assertEqual(resp_upd.status_code, 200)
            self.assertEqual(resp_upd.json()['status'], 'ACCEPTED')
            self.assertEqual(len(actions.saved_calls), 0)  # 更新预览绝不落库创建资源

            p2 = client.get(f'/api/creation-proposals/{proposal_id}').json()
            self.assertEqual(p2['revision'], 2)
            self.assertNotEqual(p2['hash'], p1['hash'])
            self.assertEqual(p2['plan']['steps'][0]['payload']['name'], '订单客服草稿')

            # 4) 用旧 revision=1 的信封尝试 confirm_create -> 被拒 409（旧交互已处理或预览过期）
            stale_env = _build_action_envelope(p1, 'confirm_create', 'act-stale-1')
            resp_stale = client.post(f'/api/creation-proposals/{proposal_id}/actions', json=stale_env)
            self.assertEqual(resp_stale.status_code, 409)

            # 用当前 interactionId 但伪造旧 hash -> 409 PROPOSAL_STALE
            stale_hash_env = _build_action_envelope(p2, 'confirm_create', 'act-stale-2')
            stale_hash_env['proposalHash'] = p1['hash']
            resp_stale_hash = client.post(f'/api/creation-proposals/{proposal_id}/actions', json=stale_hash_env)
            self.assertEqual(resp_stale_hash.status_code, 409)
            self.assertEqual(resp_stale_hash.json()['code'], 'PROPOSAL_STALE')

            # 5) 使用最新 revision=2 + hash 明确确认落草稿
            confirm_env = _build_action_envelope(p2, 'confirm_create', 'act-confirm-1')
            resp_confirm = client.post(f'/api/creation-proposals/{proposal_id}/actions', json=confirm_env)
            self.assertEqual(resp_confirm.status_code, 200)
            accepted_first = resp_confirm.json()
            self.assertEqual(accepted_first['status'], 'ACCEPTED')
            self.assertEqual(len(actions.saved_calls), 1)
            self.assertEqual(actions.saved_calls[0][1]['name'], '订单客服草稿')

            # 6) 幂等重放：相同 clientRequestId + 相同完整信封 -> 返回原回执，绝不重复落库！
            resp_replay = client.post(f'/api/creation-proposals/{proposal_id}/actions', json=confirm_env)
            self.assertEqual(resp_replay.status_code, 200)
            self.assertEqual(resp_replay.json(), accepted_first)
            self.assertEqual(len(actions.saved_calls), 1)

            # 7) 已响应交互换新 clientRequestId -> 409 ACTION_CONFLICT
            conflict_env = _build_action_envelope(p2, 'confirm_create', 'act-confirm-2')
            resp_conflict = client.post(f'/api/creation-proposals/{proposal_id}/actions', json=conflict_env)
            self.assertEqual(resp_conflict.status_code, 409)
            self.assertEqual(resp_conflict.json()['code'], 'ACTION_CONFLICT')

            # 8) 终态读取：无 messages，allowedActions=[]，草稿导航可见
            p_done = client.get(f'/api/creation-proposals/{proposal_id}').json()
            self.assertEqual(p_done['phase'], 'COMPLETED')
            self.assertEqual(p_done['allowedActions'], [])
            self.assertNotIn('messages', p_done)
            self.assertEqual(p_done['steps'][0]['status'], 'SUCCEEDED')
            self.assertEqual(p_done['steps'][0]['result']['actualStatus'], 'DRAFT')
            self.assertEqual(p_done['steps'][0]['result']['publishedVersion'], 0)
            self.assertIn('/agents?resource=', p_done['steps'][0]['navigation']['path'])

            # 撤回 VIEW 权限后实时重算导航，不改历史回执
            actions.allow_view = False
            p_no_view = client.get(f'/api/creation-proposals/{proposal_id}').json()
            self.assertIn('notice', p_no_view['steps'][0]['navigation'])
            self.assertEqual(p_no_view['steps'][0]['status'], 'SUCCEEDED')

            # 9) GET /api/ag-ui/runs/run-1/events 游标复读与 Last-Event-ID 续读
            sse_all = client.get('/api/ag-ui/runs/run-1/events')
            self.assertEqual(sse_all.status_code, 200)
            self.assertIn('text/event-stream', sse_all.headers['content-type'])
            self.assertIn('event: STATE_SNAPSHOT', sse_all.text)
            self.assertIn('event: CUSTOM', sse_all.text)
            self.assertIn('platform.a2ui.v0_8', sse_all.text)
            self.assertIn('event: RUN_FINISHED', sse_all.text)

            last_seq = store.runs['run-1']['last_sequence']
            sse_tail = client.get('/api/ag-ui/runs/run-1/events', headers={'Last-Event-ID': str(last_seq - 1)})
            self.assertEqual(sse_tail.status_code, 200)
            self.assertIn(f'id: {last_seq}\nevent: RUN_FINISHED', sse_tail.text)

    def test_partial_failure_continuation_idempotent_and_stale(self):
        store = InMemoryCreationStore()
        # 第 2 步故意失败，验证 PARTIAL 与续办流程
        actions = FakeCreationActions(fail_step_keys={'agentMain'})
        owner = make_actor('user-1')
        actor_ref = {'actor': owner}
        client, creation, _ag_ui = self._build_client(actor_ref, store, actions)

        store.seed_session('sess-2', 'user-1')
        store.seed_run('run-part-1', 'sess-2', 'user-1', client_request_id='k-part-1', run_status='RUNNING')

        with patch('service.creation.store_message'):
            proposed = creation.propose(owner, 'run-part-1', {
                'resourceType': 'AGENT',
                'steps': [
                    {
                        'stepKey': 'toolSub',
                        'operationKind': 'CREATE_RESOURCE',
                        'resourceType': 'TOOL',
                        'payload': {'name': '订单查询工具', 'config': {'kind': 'HTTP', 'url': 'https://example.com/orders'}},
                        'dependsOn': [],
                    },
                    {
                        'stepKey': 'agentMain',
                        'operationKind': 'CREATE_RESOURCE',
                        'resourceType': 'AGENT',
                        'payload': {
                            'name': '订单助手',
                            'explicitBindings': ['step:toolSub'],
                            'config': {'modelId': 'model-1', 'systemPrompt': '处理订单'},
                        },
                        'dependsOn': ['toolSub'],
                    },
                ],
                'missing': [],
                'sources': {},
            })
            pid = proposed['proposalId']
            creation.preview(owner, pid)
            p1 = client.get(f'/api/creation-proposals/{pid}').json()

            # 确认执行：第 1 步成功、第 2 步失败 -> PARTIAL 且 canContinue=True
            resp = client.post(f'/api/creation-proposals/{pid}/actions', json=_build_action_envelope(p1, 'confirm_create', 'k-cf-1'))
            self.assertEqual(resp.status_code, 200)
            p_partial = client.get(f'/api/creation-proposals/{pid}').json()
            self.assertEqual(p_partial['phase'], 'PARTIAL')
            self.assertTrue(p_partial['canContinue'])
            self.assertEqual(p_partial['steps'][0]['status'], 'SUCCEEDED')
            self.assertEqual(p_partial['steps'][1]['status'], 'FAILED')

            # 续办请求：生成新 Run 并自动进入新预览（不直接保存）
            cont_body = {
                'sourceBusinessRunId': p_partial['activeBusinessRunId'],
                'proposalRevision': p_partial['revision'],
                'proposalHash': p_partial['hash'],
                'clientRequestId': 'kc-1',
                'action': 'continue_remaining',
            }
            resp_cont = client.post(f'/api/creation-proposals/{pid}/continuations', json=cont_body)
            self.assertEqual(resp_cont.status_code, 200)
            cont_receipt = resp_cont.json()
            self.assertNotEqual(cont_receipt['businessRunId'], 'run-part-1')
            self.assertEqual(len(actions.saved_calls), 1)  # 续办仅新预览，未重复保存

            # 同一 clientRequestId 幂等返回相同续办回执
            resp_cont_replay = client.post(f'/api/creation-proposals/{pid}/continuations', json=cont_body)
            self.assertEqual(resp_cont_replay.status_code, 200)
            self.assertEqual(resp_cont_replay.json()['businessRunId'], cont_receipt['businessRunId'])

            # 换新 clientRequestId 但沿用旧 sourceBusinessRunId -> 409 CONTINUATION_STALE
            stale_cont = dict(cont_body, clientRequestId='kc-2')
            resp_stale = client.post(f'/api/creation-proposals/{pid}/continuations', json=stale_cont)
            self.assertEqual(resp_stale.status_code, 409)
            self.assertEqual(resp_stale.json()['code'], 'CONTINUATION_STALE')

    def test_authorization_and_transport_mismatch_rejections(self):
        store = InMemoryCreationStore()
        actions = FakeCreationActions()
        owner = make_actor('user-1')
        actor_ref = {'actor': owner}
        client, creation, _ag_ui = self._build_client(actor_ref, store, actions)

        store.seed_session('sess-1', 'user-1')
        store.seed_run('run-1', 'sess-1', 'user-1', execution_mode=CREATION_MODE)
        store.seed_run('run-std', 'sess-1', 'user-1', execution_mode='STANDARD')

        proposed = creation.propose(owner, 'run-1', {
            'resourceType': 'KNOWLEDGE',
            'steps': [{
                'stepKey': 'kb1',
                'operationKind': 'CREATE_RESOURCE',
                'resourceType': 'KNOWLEDGE',
                'payload': {'name': '测试库', 'emptyKnowledge': True, 'config': {}},
                'dependsOn': [],
            }],
            'missing': [],
            'sources': {},
        })
        pid = proposed['proposalId']

        # 1) 非创建的 STANDARD Run 走 /api/ag-ui/runs/{id}/events -> 409 TRANSPORT_MISMATCH
        resp_mismatch = client.get('/api/ag-ui/runs/run-std/events')
        self.assertEqual(resp_mismatch.status_code, 409)
        self.assertEqual(resp_mismatch.json()['code'], 'TRANSPORT_MISMATCH')

        # 2) 其他用户越权读取提案或事件流 -> 403 PERMISSION_DENIED
        actor_ref['actor'] = make_actor('user-2')
        self.assertEqual(client.get(f'/api/creation-proposals/{pid}').status_code, 403)
        self.assertEqual(client.get('/api/ag-ui/runs/run-1/events').status_code, 403)

        # 3) 开放 API Key 访问创建提案和 AG-UI 接口 -> 403 PERMISSION_DENIED
        actor_ref['actor'] = make_actor('api-key:k1', api_key_id='k1')
        self.assertEqual(client.get(f'/api/creation-proposals/{pid}').status_code, 403)
        self.assertEqual(client.get('/api/ag-ui/runs/run-1/events').status_code, 403)
        resp_start = client.post('/api/ag-ui/sessions/sess-1/runs', json=valid_ag_ui_input())
        self.assertEqual(resp_start.status_code, 403)

        # 4) 无 RESOURCE_CREATE 能力的普通员工创建 AGENT 被拒 403，创建普通 KNOWLEDGE 放行
        plain_user = make_actor('user-plain', capabilities=())
        agent_plan = CreationPlan.parse({
            'resourceType': 'AGENT',
            'steps': [{'stepKey': 'a1', 'operationKind': 'CREATE_RESOURCE', 'resourceType': 'AGENT', 'payload': {'name': 'A', 'config': {'modelId': 'model-1', 'systemPrompt': 'hi'}}, 'dependsOn': []}],
            'missing': [],
            'sources': {},
        })
        with self.assertRaises(SessionError) as ctx:
            actions.normalize(plain_user, agent_plan, user_update=False)
        self.assertEqual(ctx.exception.status, 403)

        kb_plan = CreationPlan.parse({
            'resourceType': 'KNOWLEDGE',
            'steps': [{'stepKey': 'k1', 'operationKind': 'CREATE_RESOURCE', 'resourceType': 'KNOWLEDGE', 'payload': {'name': '个人知识库', 'emptyKnowledge': True, 'config': {}}, 'dependsOn': []}],
            'missing': [],
            'sources': {},
        })
        # 非 user_update 时 emptyKnowledge 强制置 False，不可由模型代勾！
        norm_kb = actions.normalize(plain_user, kb_plan, user_update=False)
        self.assertFalse(norm_kb.steps[0].payload['emptyKnowledge'])
        self.assertTrue(len(norm_kb.missing) >= 1)

    def test_schedule_confirm_disabled_and_cancel_clarify_error_actions(self):
        store = InMemoryCreationStore()
        actions = FakeCreationActions()
        owner = make_actor('user-1')
        actor_ref = {'actor': owner}
        client, creation, _ag_ui = self._build_client(actor_ref, store, actions)

        # 1) 自动化计划确认保存必须保持 enabled=False
        store.seed_session('sess-s', 'user-1')
        store.seed_run('run-s', 'sess-s', 'user-1', client_request_id='k-s', run_status='RUNNING')
        with patch('service.creation.store_message'):
            prop_s = creation.propose(owner, 'run-s', {
                'resourceType': 'SCHEDULE',
                'steps': [{
                    'stepKey': 'schedMain',
                    'operationKind': 'SAVE_SCHEDULE',
                    'resourceType': 'SCHEDULE',
                    'payload': {
                        'name': '每日巡检计划',
                        'resourceId': 'agent-pub-1',
                        'kind': 'ONCE',
                        'at': '2026-12-30T08:00:00Z',
                        'timeZone': 'Asia/Shanghai',
                    },
                    'dependsOn': [],
                }],
                'missing': [],
                'sources': {},
            })
            pid_s = prop_s['proposalId']
            creation.preview(owner, pid_s)
            view_s = client.get(f'/api/creation-proposals/{pid_s}').json()
            # A2UI 错误上报不改变提案状态
            err_env = {
                'interactionId': view_s['interactionId'],
                'proposalRevision': view_s['revision'],
                'proposalHash': view_s['hash'],
                'clientRequestId': 'act-err-1',
                'message': {'error': {'code': 'RENDER_WARN', 'message': '测试错误'}},
            }
            resp_err = client.post(f'/api/creation-proposals/{pid_s}/actions', json=err_env)
            self.assertEqual(resp_err.status_code, 200)
            self.assertEqual(resp_err.json(), {'reported': True, 'proposalId': pid_s})

            # 确认保存自动化计划
            resp_cf = client.post(
                f'/api/creation-proposals/{pid_s}/actions',
                json=_build_action_envelope(view_s, 'confirm_create', 'act-sched-cf-1'),
            )
            self.assertEqual(resp_cf.status_code, 200)
            done_s = client.get(f'/api/creation-proposals/{pid_s}').json()
            self.assertEqual(done_s['phase'], 'COMPLETED')
            self.assertIs(done_s['steps'][0]['result']['enabled'], False)
            self.assertEqual(done_s['steps'][0]['navigation']['path'], '/schedules?schedule=sched-1')

            # 2) clarify 空说明拒绝 422、非空说明推进 revision 并回调；cancel_proposal 冻结为 CANCELLED 且不落库
            store.seed_run('run-c', 'sess-s', 'user-1', client_request_id='k-c', run_status='RUNNING')
            clarified_runs: list[str] = []
            creation._on_resume_clarify = lambda _actor, rid: clarified_runs.append(rid)
            prop_c = creation.propose(owner, 'run-c', {
                'resourceType': 'KNOWLEDGE',
                'steps': [
                    {'stepKey': 'kbMain', 'operationKind': 'CREATE_RESOURCE', 'resourceType': 'KNOWLEDGE', 'payload': {'name': '制度库', 'config': {}}, 'dependsOn': []},
                    {'stepKey': 'kbFile', 'operationKind': 'ATTACH_KNOWLEDGE', 'resourceType': 'KNOWLEDGE', 'payload': {'resourceId': 'step:kbMain', 'fileId': 'file-1', 'shareConfirmed': True}, 'dependsOn': ['kbMain']},
                ],
                'missing': [],
                'sources': {},
            })
            pid_c = prop_c['proposalId']
            # 模型提交的 ATTACH_KNOWLEDGE shareConfirmed 必须强制归 False，处于 COLLECTING 待勾选
            self.assertEqual(prop_c['phase'], 'COLLECTING')
            creation.preview(owner, pid_c)
            view_c1 = client.get(f'/api/creation-proposals/{pid_c}').json()
            # 存在缺项时直接 confirm_create -> 422 CREATION_INCOMPLETE
            resp_inc = client.post(
                f'/api/creation-proposals/{pid_c}/actions',
                json=_build_action_envelope(view_c1, 'confirm_create', 'act-inc-1'),
            )
            self.assertEqual(resp_inc.status_code, 422)
            self.assertEqual(resp_inc.json()['code'], 'CREATION_INCOMPLETE')

            # clarify 空文本 -> 422 VALIDATION_FAILED
            resp_empty_clarify = client.post(
                f'/api/creation-proposals/{pid_c}/actions',
                json=_build_action_envelope(view_c1, 'clarify', 'act-cl-empty', {'text': '   '}),
            )
            self.assertEqual(resp_empty_clarify.status_code, 422)

            # clarify 非空文本 -> 推进 revision 并回调
            resp_clarify = client.post(
                f'/api/creation-proposals/{pid_c}/actions',
                json=_build_action_envelope(view_c1, 'clarify', 'act-cl-1', {'text': '请补充切片大小说明'}),
            )
            self.assertEqual(resp_clarify.status_code, 200)
            self.assertEqual(clarified_runs, ['run-c'])

            # 重新预览后取消提案 -> CANCELLED，无任何资源保存
            before_saves = len(actions.saved_calls)
            creation.preview(owner, pid_c)
            view_c2 = client.get(f'/api/creation-proposals/{pid_c}').json()
            resp_cancel = client.post(
                f'/api/creation-proposals/{pid_c}/actions',
                json=_build_action_envelope(view_c2, 'cancel_proposal', 'act-cancel-1'),
            )
            self.assertEqual(resp_cancel.status_code, 200)
            canceled = client.get(f'/api/creation-proposals/{pid_c}').json()
            self.assertEqual(canceled['phase'], 'CANCELLED')
            self.assertEqual(len(actions.saved_calls), before_saves)

    def test_ag_ui_start_run_endpoint_validation_and_stream(self):
        store = InMemoryCreationStore()
        actions = FakeCreationActions()
        owner = make_actor('user-1')
        actor_ref = {'actor': owner}
        client, _creation, ag_ui = self._build_client(actor_ref, store, actions)

        # threadId 与路径不匹配 -> 422 PROTOCOL_INVALID
        bad_thread = valid_ag_ui_input(thread_id='other-sess')
        resp_bad = client.post('/api/ag-ui/sessions/sess-1/runs', json=bad_thread)
        self.assertEqual(resp_bad.status_code, 422)
        self.assertEqual(resp_bad.json()['code'], 'PROTOCOL_INVALID')

        # 末条消息不是非空 user 文本 -> 422 PROTOCOL_INVALID
        bad_msg = valid_ag_ui_input()
        bad_msg['messages'] = [{'id': 'm1', 'role': 'assistant', 'content': 'hello'}]
        resp_role = client.post('/api/ag-ui/sessions/sess-1/runs', json=bad_msg)
        self.assertEqual(resp_role.status_code, 422)

        # 正常受理并流式返回 AG-UI 事件（RUN_STARTED -> TEXT_MESSAGE_* -> RUN_FINISHED）
        store.seed_session('sess-1', 'user-1')
        run_row = store.seed_run('run-stream-1', 'sess-1', 'user-1', client_request_id='client-req-1', run_status='COMPLETED')
        store.emit_event(None, run_row, 'run.accepted', {'status': 'QUEUED', 'resourceId': 'model-1'})
        store.emit_event(None, run_row, 'message.started', {'messageId': 'msg-1'})
        store.emit_event(None, run_row, 'message.delta', {'messageId': 'msg-1', 'delta': '已为您准备提案'})
        store.emit_event(None, run_row, 'message.completed', {'messageId': 'msg-1'})
        store.emit_event(None, run_row, 'run.completed', {'status': 'COMPLETED', 'result': {'text': '已为您准备提案'}})

        with patch.object(ag_ui, 'accept_creation_run', return_value=(store.get_run(None, 'run-stream-1'), False)):
            resp_ok = client.post('/api/ag-ui/sessions/sess-1/runs', json=valid_ag_ui_input())
        self.assertEqual(resp_ok.status_code, 200)
        self.assertIn('text/event-stream', resp_ok.headers['content-type'])
        self.assertIn('id: 1\nevent: RUN_STARTED', resp_ok.text)
        self.assertIn('id: 3\nevent: TEXT_MESSAGE_CONTENT', resp_ok.text)
        self.assertIn('id: 5\nevent: RUN_FINISHED', resp_ok.text)

    def test_real_sql_alignment_for_auto_schedule_and_kb_document_processing(self):
        """校验 CreationActions.save_schedule 与 processing 的真实 PG 表名/列名契约。"""
        executed_sql: list[str] = []

        class RecordingResult:
            def __init__(self, row=None):
                self._row = row

            def mappings(self):
                return self

            def first(self):
                return self._row

            def one(self):
                return self._row

        class RecordingDB:
            def __init__(self, doc_row=None, job_row=None, sched_row=None):
                self.doc_row = doc_row
                self.job_row = job_row
                self.sched_row = sched_row

            def execute(self, stmt, params=None):
                sql = str(stmt)
                executed_sql.append(sql)
                if 'FROM newplatform.auto_schedule' in sql:
                    return RecordingResult(self.sched_row)
                if 'FROM newplatform.kb_document' in sql:
                    return RecordingResult(self.doc_row)
                if 'FROM newplatform.kb_job' in sql:
                    return RecordingResult(self.job_row)
                return RecordingResult()

        class RecordingEngine:
            def __init__(self, db):
                self._db = db

            @contextmanager
            def connect(self):
                yield self._db

            @contextmanager
            def begin(self):
                yield self._db

        owner = make_actor('user-1')

        # 1) save_schedule 必须读写 newplatform.auto_schedule（并同步冻结 auto_schedule_resource）
        sched_db = RecordingDB(sched_row={
            'id': 'sched-real-1',
            'name': '每日汇总',
            'enabled': False,
            'published_version': 2,
            'trigger_kind': 'ONCE',
            'time_zone': 'Asia/Shanghai',
        })
        actions_sched = CreationActions(RecordingEngine(sched_db))
        entry_meta = {
            'id': 'agent-pub-1',
            'resource_type': 'AGENT',
            'published_version': 2,
            'published_revision_id': 'agent-pub-1:2',
            'lifecycle_status': 'PUBLISHED',
        }
        with patch('service.creation.lock'), \
             patch('service.creation.directory_row', return_value=entry_meta), \
             patch('service.creation.require'):
            receipt = actions_sched.save_schedule(owner, {
                'name': '每日汇总',
                'resourceId': 'agent-pub-1',
                'kind': 'ONCE',
                'at': '2026-12-30T08:00:00Z',
                'timeZone': 'Asia/Shanghai',
                'publishedVersion': 2,
            })
        self.assertIs(receipt['enabled'], False)
        self.assertTrue(any('INSERT INTO newplatform.auto_schedule' in s for s in executed_sql))
        self.assertTrue(any('INSERT INTO newplatform.auto_schedule_resource' in s for s in executed_sql))
        self.assertTrue(any('FROM newplatform.auto_schedule' in s for s in executed_sql))
        self.assertFalse(any('runtime_schedule' in s for s in executed_sql))

        # 2) processing 必须查询 newplatform.kb_document.document_status 并覆盖 4 种 availability
        step = StepRecord(
            id='st-1', proposal_id='p-1', step_key='kbAttach',
            operation_kind='ATTACH_KNOWLEDGE', resource_type='KNOWLEDGE',
            step_status='SUCCEEDED', target_id='kb-1', document_id='doc-1', job_id='job-1',
        )
        kb_row = {'id': 'kb-1', 'resource_type': 'KNOWLEDGE'}

        # NOT_VISIBLE（无 VIEW 权限不查询文档/任务）
        executed_sql.clear()
        actions_nv = CreationActions(RecordingEngine(RecordingDB()))
        with patch('service.creation.directory_row', return_value=kb_row), \
             patch('service.creation.current_actions', return_value=['USE']):
            res_nv = actions_nv.processing(owner, step)
        self.assertEqual(res_nv['availability'], 'NOT_VISIBLE')
        self.assertEqual(executed_sql, [])

        # DOCUMENT_UNAVAILABLE（文档不存在）
        executed_sql.clear()
        actions_du = CreationActions(RecordingEngine(RecordingDB(doc_row=None)))
        with patch('service.creation.directory_row', return_value=kb_row), \
             patch('service.creation.current_actions', return_value=['VIEW']):
            res_du = actions_du.processing(owner, step)
        self.assertEqual(res_du['availability'], 'DOCUMENT_UNAVAILABLE')
        self.assertTrue(any('document_status' in s and 'doc_status' not in s for s in executed_sql))

        # JOB_UNAVAILABLE（文档存在但任务缺失）
        doc_data = {'id': 'doc-1', 'knowledge_resource_id': 'kb-1', 'document_status': 'INDEXING', 'latest_job_id': 'job-1'}
        actions_ju = CreationActions(RecordingEngine(RecordingDB(doc_row=doc_data, job_row=None)))
        with patch('service.creation.directory_row', return_value=kb_row), \
             patch('service.creation.current_actions', return_value=['VIEW']):
            res_ju = actions_ju.processing(owner, step)
        self.assertEqual(res_ju['availability'], 'JOB_UNAVAILABLE')
        self.assertEqual(res_ju['documentStatus'], 'INDEXING')

        # AVAILABLE（文档和任务均正常可读）
        job_data = {'id': 'job-1', 'knowledge_resource_id': 'kb-1', 'document_id': 'doc-1', 'job_status': 'SUCCEEDED', 'stage': 'DONE', 'error_code': ''}
        actions_av = CreationActions(RecordingEngine(RecordingDB(doc_row=doc_data, job_row=job_data)))
        with patch('service.creation.directory_row', return_value=kb_row), \
             patch('service.creation.current_actions', return_value=['VIEW']):
            res_av = actions_av.processing(owner, step)
        self.assertEqual(res_av['availability'], 'AVAILABLE')
        self.assertEqual(res_av['documentStatus'], 'INDEXING')
        self.assertEqual(res_av['jobStatus'], 'SUCCEEDED')


if __name__ == '__main__':
    unittest.main()
