from datetime import datetime, timezone
from hashlib import sha256
import json
import re

from repository.audit_chain import canonical
from repository.operations_audits import audit_chain_snapshot, audit_rows
from repository.text_chat import instant
from service.local_session import SessionError
from service.model_resources import invalid


BODY = 'id userId orgIds runId resourceId apiKeyId requestId module action timestamp details'.split()
DETAILS = ('durationMs errorCode errorType toolName resourceType type version publishedVersion bindingIds '
           'grantId assignmentId subjectType subjectId actions orgScope').split()
COLUMNS = 'id timestamp module action userId resourceId runId status toolName errorCode errorType durationMs chainStatus'.split()
EXTRA = ('requestId apiKeyId actorName targetType targetId targetName targetRecordVersion targetPublishedVersion '
         'targetNameSource subjectType subjectId subjectName assignmentSource relationshipId orgScope resourceCount '
         'outcome operationErrorCode changes changedFields dependencies assignmentBundles capabilities bundlesBefore '
         'bundlesAfter addedResources removedResources addedMenus removedMenus').split()
FIELDS = {
    'operation': 'schemaVersion outcome actorName target changes changedFields dependencies assignment bundles affectedAudiences maintenance errorCode',
    'target': 'type id name recordVersion publishedVersion nameSource',
    'changes': 'field before after', 'dependencies': 'id type name publishedVersion',
    'assignment': 'source relationshipId subject orgScope bundles capabilities', 'subject': 'type id name',
    'bundle': 'id name version actions resources menus',
    'bundles': 'before after addedResources removedResources addedMenus removedMenus',
    'resources': 'id type name', 'menus': 'id name',
    'affectedAudiences': 'source relationshipId subject orgScope roleId roleName bundleId actions',
    'maintenance': 'packageVersionId toolCount',
}
RECORDS = {'addedResources': 'resources', 'removedResources': 'resources', 'addedMenus': 'menus',
           'removedMenus': 'menus', 'before': 'bundle', 'after': 'bundle'}
SECRET = re.compile(r'npk_[0-9a-fA-F-]{36}\.[A-Za-z0-9_-]+')


def safe(value, kind=None):
    if isinstance(value, dict):
        fields = FIELDS.get(kind, '').split()
        if kind == 'changes' and re.search(r'password|secret|token|credential|authorization|cookie|api.?key',
                                          str(value.get('field', '')), re.IGNORECASE):
            return {key: safe(value[key]) if key == 'field' else '[redacted]'
                    for key in fields if value.get(key) is not None}
        return {key: safe(value[key], ('bundle' if key == 'bundles' and kind == 'assignment'
                                      else RECORDS.get(key, key)))
                for key in fields if key in value and value[key] is not None}
    if isinstance(value, list):
        return [safe(item, kind) for item in value]
    return SECRET.sub('[redacted]', value) if isinstance(value, str) else value


def window_value(value):
    if not value or not value.strip():
        return None
    if re.fullmatch(r'\d{4}-\d{2}-\d{2}', value):
        return datetime.fromisoformat(value).replace(tzinfo=timezone.utc)
    if 'T' not in value:
        raise ValueError()
    result = datetime.fromisoformat(value.replace('Z', '+00:00'))
    if result.tzinfo is None:
        raise ValueError()
    return result


def document(row):
    details = json.loads(row['details'] or '{}')
    values = (row['id'], row['actor_ref'], row['org_ids'], row['run_id'] or row['execution_ref'] or '',
              row['resource_ref'], row['api_key_id'] or '', row['request_id'] or '', row['module'],
              row['action_code'], instant(row['occurred_at'].astimezone(timezone.utc)), details)
    body = dict(zip(BODY, values))
    if row['chain_sequence'] is None:
        if any(row[key] is not None for key in ('previous_hash', 'event_hash', 'hash_format_version', 'hash_body_json')):
            raise SessionError(500, 'AUDIT_CHAIN_INVALID', '审计原始证据或摘要已损坏')
        return {key: body[key] for index, key in enumerate(BODY) if row['body_field_mask'] & (1 << index)}
    try:
        if row['hash_format_version'] != 1:
            raise ValueError()
        signed = json.loads(row['hash_body_json'])
        digest = sha256(canonical([row['chain_sequence'], row['previous_hash'], signed]).encode()).hexdigest()
    except (ValueError, TypeError, AttributeError):
        raise SessionError(500, 'AUDIT_CHAIN_INVALID', '审计原始证据或摘要已损坏') from None
    if any((signed.get(key) or '') != (body[key] or '') for key in BODY if key != 'timestamp') or (
            window_value(signed.get('timestamp')) != row['occurred_at']):
        raise SessionError(500, 'AUDIT_PROJECTION_MISMATCH', '审计结构化投影与原始摘要证据不一致')
    if digest != row['event_hash']:
        raise SessionError(500, 'AUDIT_CHAIN_INVALID', '审计原始证据或摘要已损坏')
    return {**signed, 'chain': {'sequence': row['chain_sequence'], 'previousHash': row['previous_hash'],
                               'hash': row['event_hash']}}


def view(row, admin):
    body = document(row)
    details, action = body.get('details', {}), body.get('action', '')
    operation = safe(details.get('operation', {}), 'operation')
    fallback = 'FAILED' if action.endswith('FAILED') else 'SUCCEEDED' if action.endswith('SUCCEEDED') else 'RECORDED'
    if 'operation' not in details:
        target = {'id': body.get('resourceId'), 'recordVersion': details.get('version'),
                  'publishedVersion': details.get('publishedVersion'), 'type': details.get('resourceType', details.get('type'))}
        if action.startswith(('RESOURCE_BUNDLE_', 'ROLE_')):
            target['type'] = 'RESOURCE_BUNDLE' if action.startswith('RESOURCE_BUNDLE_') else 'ROLE'
        if row['published_name'] is not None:
            target.update(name=row['published_name'], nameSource='PUBLISHED_VERSION', type=target['type'] or row['module'])
        operation = {'target': safe(target, 'target')} if any(v is not None for v in target.values()) else {}
        if action in ('RESOURCE_BUNDLE_GRANTED', 'RESOURCE_BUNDLE_GRANT_REVOKED', 'ROLE_ASSIGNED', 'ROLE_ASSIGNMENT_REVOKED'):
            direct = action.startswith('RESOURCE_BUNDLE_')
            assignment = {'source': 'DIRECT' if direct else 'ROLE', 'orgScope': details.get('orgScope'),
                          'relationshipId': details.get('grantId' if direct else 'assignmentId')}
            if 'subjectId' in details or 'subjectType' in details:
                assignment['subject'] = {'type': details.get('subjectType'), 'id': details.get('subjectId')}
            if direct and 'actions' in details:
                assignment['bundles'] = [{'id': body.get('resourceId'), 'actions': details['actions']}]
            operation['assignment'] = safe(assignment, 'assignment')
        if fallback != 'RECORDED':
            operation['outcome'] = fallback
        if 'errorCode' in details:
            operation['errorCode'] = safe(details['errorCode'])
    if not admin:
        operation.pop('affectedAudiences', None)
    assignment = operation.get('assignment', {})
    bundles = assignment.get('bundles', operation.get('bundles', {}).get('before' if action.endswith('DELETED') else 'after'))
    count = (len({resource['id'] for bundle in bundles for resource in bundle['resources'] if 'id' in resource})
             if isinstance(bundles, list) and all('resources' in bundle for bundle in bundles) else None)
    outcome = operation.get('outcome')
    result = {key: safe(value) for key, value in body.items() if key in BODY and key != 'details'}
    if 'chain' in body:
        result['chain'] = {key: safe(value) for key, value in body['chain'].items()}
    result.setdefault('module', safe(details.get('resourceType', details.get('type', 'RUNTIME'))))
    result['details'] = {key: safe(details[key]) for key in DETAILS if key in details}
    result.update({key: safe(details.get(key, '')) for key in ('toolName', 'errorCode', 'errorType')})
    result.update(durationMs=safe(details.get('durationMs')),
                  status=outcome if operation.get('schemaVersion') == 1 and outcome in ('SUCCEEDED', 'DENIED', 'FAILED') else fallback,
                  chainStatus='CHAINED' if 'chain' in body else 'LEGACY_UNVERIFIED',
                  summary={'actorName': operation.get('actorName'), 'target': operation.get('target'),
                           'subject': assignment.get('subject'), 'source': assignment.get('source'),
                           'orgScope': assignment.get('orgScope'), 'resourceCount': count,
                           'outcome': outcome, 'errorCode': operation.get('errorCode')})
    return result, operation


def csv_row(row, operation, columns):
    target, assignment = operation.get('target', {}), operation.get('assignment', {})
    subject, bundles = assignment.get('subject', {}), operation.get('bundles', {})
    fields = {**row, **row['summary'], 'operationErrorCode': operation.get('errorCode')}
    fields['errorCode'] = row['errorCode']
    for prefix, item in (('target', target), ('subject', subject)):
        fields.update({prefix + key[0].upper() + key[1:]: value for key, value in item.items()})
    fields.update(assignmentSource=assignment.get('source'), relationshipId=assignment.get('relationshipId'))
    nested = {**operation, **bundles, 'assignmentBundles': assignment.get('bundles'),
              'capabilities': assignment.get('capabilities'), 'bundlesBefore': bundles.get('before'),
              'bundlesAfter': bundles.get('after')}
    for key in columns:
        value = fields.get(key, nested.get(key))
        cell = '' if value is None else json.dumps(value, ensure_ascii=False, separators=(',', ':')) if isinstance(value, (dict, list)) else str(value)
        if cell.lstrip() and (cell.lstrip()[0] in '=+-@' or ord(cell[0]) < 32 or 127 <= ord(cell[0]) <= 159):
            cell = "'" + cell
        yield '"' + cell.replace('"', '""') + '"'


def query_audits(engine, actor, filters, page=None, size=None, *, identifier=None, mcp=False, export=None):
    params = dict(filters)
    if identifier is not None:
        params = {'identifier': identifier}
    try:
        params.update({key: window_value(params.get(key)) for key in ('from', 'to')})
        if params['from'] and params['to'] and params['from'] >= params['to']:
            raise ValueError()
    except ValueError:
        invalid('时间范围无效，请使用UTC ISO时间或日期，结束时间必须晚于开始时间')
    params['q'] = params.get('q', '').strip()
    paged = export is None and (page is not None or size is not None)
    page, size = 1 if page is None else page, (20 if size is None else size) if paged else None
    if paged and (page < 1 or not 1 <= size <= 100 or (page - 1) * size > 2147483647):
        invalid('页码须大于0，每页条数须在1到100之间')
    rows, total = audit_rows(engine, actor, params, page, size, mcp=mcp)
    items = [view(row, actor['platformAdmin']) for row in rows]
    if identifier is not None:
        if not items:
            raise SessionError(404, 'NOT_FOUND', '审计记录不存在或无权查看')
        row, operation = items[0]
        return {**row, 'operation': operation}
    if export is not None:
        columns = COLUMNS + (EXTRA + (['affectedAudiences'] if actor['platformAdmin'] else []) + ['maintenance'] if export else [])
        return '\ufeff' + ','.join(columns) + '\r\n' + ''.join(
            ','.join(csv_row(row, operation, columns)) + '\r\n' for row, operation in items)
    result = [row for row, _ in items]
    return {'items': result, 'total': total, 'page': page, 'pageSize': size,
            'totalPages': (total + size - 1) // size} if paged else result


def integrity(engine, actor):
    if not actor['platformAdmin']:
        raise SessionError(403, 'PERMISSION_DENIED', '仅管理员可校验审计链')
    rows, head = audit_chain_snapshot(engine)
    problems, previous, last, count = [], 'GENESIS', '', 0
    for row in rows:
        body = document(row)
        if 'chain' not in body:
            continue
        count += 1
        if row['chain_sequence'] != count:
            problems.append(f'SEQUENCE_GAP_OR_DUPLICATE:{count}')
        if row['previous_hash'] != previous:
            problems.append('PREVIOUS_HASH_MISMATCH:' + safe(row['id']))
        previous, last = row['event_hash'], row['id']
    if not count and head:
        problems.append('HEAD_WITHOUT_RECORDS')
    elif count and not head:
        problems.append('HEAD_MISSING')
    elif count and head != {'sequence': count, 'hash': previous, 'recordId': last}:
        problems.append('HEAD_MISMATCH_OR_MISSING_RECORD')
    return {'status': 'INCONSISTENT' if problems else 'CONSISTENT' if count else 'NO_CHAINED_RECORDS',
            'chainedRecords': count, 'legacyUnverifiedRecords': len(rows) - count, 'problems': problems,
            'head': {key: safe(value) for key, value in head.items()}, 'assurance': 'INTERNAL_CONSISTENCY_ONLY'}
