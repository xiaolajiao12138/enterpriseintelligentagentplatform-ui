from datetime import datetime, timedelta, timezone

from repository.operations_usage import trace_rows, usage_rows
from service.model_resources import invalid
from service.operations_audits import window_value


def utc_iso(value):
    value = value.astimezone(timezone.utc)
    precision = 'microseconds' if value.microsecond % 1000 else 'milliseconds' if value.microsecond else 'seconds'
    return value.isoformat(timespec=precision).replace('+00:00', 'Z')


def usage(engine, actor, filters, page=None, size=None, *, overview=False):
    params = dict(filters)
    params['q'] = params.get('q', '').strip()
    try:
        start, end = window_value(params.get('from')), window_value(params.get('to'))
        if overview:
            mode = params.get('range', 'DAY')
            if mode == 'CUSTOM':
                if start is None or end is None:
                    raise ValueError()
            else:
                days = {'DAY': 1, '7D': 7, '30D': 30}[mode]
                end = datetime.now(timezone.utc).replace(hour=0, minute=0, second=0, microsecond=0) + timedelta(days=1)
                start = end - timedelta(days=days)
        if start is not None and end is not None and start >= end:
            raise ValueError()
    except (ValueError, KeyError):
        invalid('时间范围无效，请使用UTC ISO时间或日期，结束时间必须晚于开始时间')
    params.update({'from': start, 'to': end})
    if overview:
        totals, trend, ranking = usage_rows(engine, actor, params, 1, None, overview=True)
        days = {item['label']: dict(item) for item in trend}
        if (end - start).days <= 366:
            day = start.astimezone(timezone.utc).replace(hour=0, minute=0, second=0, microsecond=0)
            while day < end:
                label = day.date().isoformat()
                days.setdefault(label, dict(label=label, calls=0, tokens=0, reservedTokens=0, succeeded=0, failed=0))
                day += timedelta(days=1)
        calls_with_outcome = totals['succeeded'] + totals['failed']
        return {'from': utc_iso(start), 'to': utc_iso(end), 'timezone': 'UTC',
                'summary': {'calls': totals['calls'], 'succeeded': totals['succeeded'], 'failed': totals['failed'],
                            'knownTokens': totals['tokens'], 'reservedTokens': totals['reservedTokens'],
                            'unknownCalls': totals['unknownCalls'],
                            'successRate': totals['succeeded'] / calls_with_outcome if calls_with_outcome else None,
                            'costStatus': 'NOT_CALCULATED' if totals['priced'] else 'PRICE_NOT_CONFIGURED'},
                'trend': [days[label] for label in sorted(days)], 'modelRanking': [dict(item) for item in ranking]}
    paged = page is not None or size is not None
    page, size = 1 if page is None else page, (20 if size is None else size) if paged else None
    if paged and (page < 1 or not 1 <= size <= 100 or (page - 1) * size > 2147483647):
        invalid('页码须大于0，每页条数须在1到100之间')
    rows, total = usage_rows(engine, actor, params, page, size)
    items = [{key: utc_iso(value) if isinstance(value, datetime) else value
              for key, value in row.items() if not (key == 'finishedAt' and value is None)} for row in rows]
    return {'items': items, 'total': total, 'page': page, 'pageSize': size,
            'totalPages': (total + size - 1) // size} if paged else items


def traces(engine, actor, filters, page=None, size=None):
    params = dict(filters)
    params['q'] = params.get('q', '').strip()
    try:
        start, end = window_value(params.get('from')), window_value(params.get('to'))
        if start is not None and end is not None and start >= end:
            raise ValueError()
    except ValueError:
        invalid('时间范围无效，请使用UTC ISO时间或日期，结束时间必须晚于开始时间')
    params.update({'from': start, 'to': end})
    paged = page is not None or size is not None
    page, size = 1 if page is None else page, (20 if size is None else size) if paged else None
    if paged and (page < 1 or not 1 <= size <= 100 or (page - 1) * size > 2147483647):
        invalid('页码须大于0，每页条数须在1到100之间')
    rows, total = trace_rows(engine, actor, params, page, size)
    items = []
    for row in rows:
        accepted = row['acceptedAt']
        item = {
            'id': row['id'], 'runId': row['id'], 'sessionId': row['sessionId'],
            'resourceId': row['resourceId'], 'status': row['status'], 'sequence': row['sequence'],
            'userId': row['userId'], 'acceptedAt': utc_iso(accepted), 'createdAt': utc_iso(accepted),
            'updatedAt': utc_iso(row['updatedAt']),
        }
        if row['startedAt'] is not None:
            item['startedAt'] = utc_iso(row['startedAt'])
        if row['finishedAt'] is not None:
            item['finishedAt'] = utc_iso(row['finishedAt'])
        if row['errorCode'] is not None:
            item['errorCode'] = row['errorCode']
        snapshot = bool(row['hasUsage'])
        item['orgIds'] = list(row['callOrgs'] if snapshot else row['userOrgs'])
        item['orgIdsSource'] = 'CALL_SNAPSHOT' if snapshot else 'CURRENT_MEMBERSHIP'
        if row['finishedAt'] is not None:
            anchor = row['startedAt'] or accepted
            delta = row['finishedAt'] - anchor
            item['durationMs'] = max(0, (delta.days * 86400 + delta.seconds) * 1000 + delta.microseconds // 1000)
        items.append(item)
    return {'items': items, 'total': total, 'page': page, 'pageSize': size,
            'totalPages': (total + size - 1) // size} if paged else items
