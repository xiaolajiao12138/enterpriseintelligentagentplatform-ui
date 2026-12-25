from threading import Lock
from uuid import uuid4

from repository.audit_chain import append_operation_audit
from service.local_session import SessionError
from service.model_resources import invalid

KINDS = ('PROJECT', 'GLOBAL', 'MIMS')


class ScheduleTicketStore:
    def __init__(self):
        self._lock = Lock()
        self._tickets = {}

    def issue(self, schedule_id: str, trigger_id: str) -> str:
        ticket = str(uuid4())
        with self._lock:
            self._tickets[ticket] = (schedule_id, trigger_id)
        return ticket

    def consume(self, schedule_id: str, trigger_id: str | None, ticket: str | None):
        if not ticket or not trigger_id:
            raise SessionError(403, 'SCHEDULE_TICKET_INVALID', '内部任务调用凭据无效')
        with self._lock:
            bound = self._tickets.pop(ticket, None)
        if bound != (schedule_id, trigger_id):
            raise SessionError(403, 'SCHEDULE_TICKET_INVALID', '内部任务调用凭据无效')


def _validate_request(body, *, scheduled=False):
    req = body if isinstance(body, dict) else {}
    if scheduled and req.get('rebuild'):
        invalid('内置同步任务不支持重建，请使用显式迁移修复入口')
    raw_kinds = req.get('kinds')
    if raw_kinds is not None and (not isinstance(raw_kinds, list) or any(k not in KINDS for k in raw_kinds)):
        invalid('kinds 仅支持 PROJECT、GLOBAL、MIMS')
    selected = list(KINDS) if raw_kinds is None else list(dict.fromkeys(raw_kinds))
    if not selected:
        invalid('kinds 仅支持 PROJECT、GLOBAL、MIMS')
    limit = req.get('limitPerKind')
    if limit is not None and (isinstance(limit, bool) or not isinstance(limit, int) or limit < 1):
        invalid('limitPerKind 必须为正整数')
    codes = req.get('projectCodes')
    if codes is not None and (not isinstance(codes, list) or any(not isinstance(c, str) or not c.strip() for c in codes)):
        invalid('projectCodes 中含空编码')
    return req, selected, limit


def start_attachment_migration(engine, actor, body, collector=None, *, scheduled=False):
    if not actor or not actor.get('platformAdmin'):
        raise SessionError(403, 'PERMISSION_DENIED', '仅平台管理员可启动业务附件迁移')
    req, selected, limit = _validate_request(body, scheduled=scheduled)
    if collector is None:
        raise SessionError(503, 'ATTACHMENT_MIGRATION_UNCONFIGURED', '当前候选实例未装配外部业务附件采集器')
    counts = {k: 0 for k in selected}
    items, failures, skipped, targets = [], [], [], []
    for kind in selected:
        try:
            if hasattr(collector, 'collect'):
                collected, errors, excluded, destinations = collector.collect(actor, kind, req, scheduled=scheduled)
                failures.extend(errors)
                skipped.extend(excluded)
                targets.extend(destinations)
            else:
                collected = collector(kind, req)
            if limit is not None:
                collected = collected[:limit]
            counts[kind] = len(collected)
            items.extend(collected)
        except SessionError as exc:
            if exc.code == 'ATTACHMENT_EMBEDDING_REBUILD_REQUIRED':
                raise
            failures.append({'kind': kind, 'stage': 'COLLECT', 'reason': str(exc.code)})
        except Exception as exc:
            failures.append({'kind': kind, 'stage': 'COLLECT', 'reason': type(exc).__name__})
    with engine.begin() as db:
        op = {'schemaVersion': 1, 'outcome': 'SUCCEEDED', 'actorName': actor.get('displayName', ''),
              'target': {'type': 'ATTACHMENT_MIGRATION', 'id': actor.get('requestId', ''), 'recordVersion': None}}
        append_operation_audit(db, actor, 'ATTACHMENT_MIGRATION_ACCEPTED', op, {})
        for job_id in dict.fromkeys(str(item.get('jobId', '')) for item in items if item.get('jobId') and not item.get('unchanged')):
            job_op = {'schemaVersion': 1, 'outcome': 'SUCCEEDED', 'actorName': actor.get('displayName', ''),
                      'target': {'type': 'KNOWLEDGE_JOB', 'id': job_id, 'recordVersion': None}}
            append_operation_audit(db, actor, 'ATTACHMENT_MIGRATION_JOB_LINKED', job_op, {})
        if failures:
            fail_op = {
                'schemaVersion': 1,
                'outcome': 'FAILED',
                'errorCode': 'ATTACHMENT_MIGRATION_PARTIAL_FAILURE',
                'actorName': actor.get('displayName', ''),
                'target': {'type': 'ATTACHMENT_MIGRATION', 'id': actor.get('requestId', ''), 'recordVersion': None},
            }
            append_operation_audit(db, actor, 'ATTACHMENT_MIGRATION_COLLECTION_COMPLETED', fail_op, {})
    return {'counts': counts, 'items': items, 'failures': failures, 'targets': targets, 'skipped': skipped}


def execute_scheduled_attachment(engine, schedule_id, trigger_id, ticket, ticket_store, collector=None):
    ticket_store.consume(schedule_id, trigger_id, ticket)
    # 对齐 AttachmentAutomationController.java:68：定时采集入库使用内置管理员主体 star，满足 iam_principal 外键约束
    actor = {'userId': 'star', 'displayName': '业务附件采集任务',
             'platformAdmin': True, 'orgIds': [], 'apiKeyId': '', 'requestId': trigger_id}
    if schedule_id == 'system-metal-attachments':
        req = {'kinds': ['MIMS'], 'incremental': True}
    elif schedule_id == 'system-investment-attachments':
        req = {'kinds': ['PROJECT', 'GLOBAL'], 'incremental': False}
    else:
        req = {'kinds': ['GLOBAL'], 'incremental': True}
    report = start_attachment_migration(engine, actor, req, collector=collector, scheduled=True)
    processed = sum(1 for item in report['items'] if not item.get('unchanged'))
    unchanged = sum(1 for item in report['items'] if item.get('unchanged'))
    failed = len(report['failures'])
    return {'successful': failed == 0,
            'summary': f'schedule={schedule_id} processed={processed} unchanged={unchanged} failed={failed}'}
