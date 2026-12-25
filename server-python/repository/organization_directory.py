from datetime import timezone

from sqlalchemy import text

from service.local_session import SessionError


SCOPE = '''WITH RECURSIVE valid AS (
    SELECT * FROM newplatform.iam_org
    WHERE enabled AND directory_present AND synced_at IS NOT NULL AND status_cd='VALID'
), scope(id) AS (
    SELECT id FROM valid WHERE id=ANY(CAST(:roots AS text[]))
    UNION SELECT child.id FROM valid child JOIN scope parent ON child.parent_id=parent.id
)'''

PROJECTION = '''SELECT o.id,o.name,COALESCE(o.parent_id,'') AS "parentId",o.org_type AS type,
    o.directory_source AS "directorySource",o.code,o.company_id AS "companyId",o.company_name AS "companyName",
    o.parent_name AS "parentName",o.description,o.full_name AS "fullName",o.state,o.level,o.is_leaf AS "isLeaf",
    o.deleted,o.enabled,o.directory_present AS "directoryPresent",o.synced_at AS "syncedAt",o.sync_batch AS "syncBatch",
    EXISTS(SELECT 1 FROM valid child WHERE child.parent_id=o.id) AS "hasChildren",
    (WITH RECURSIVE ancestors(id,parent_id,name,visited,depth) AS (
      SELECT o.id::text,o.parent_id::text,o.name,ARRAY[o.id::text],0
      UNION ALL SELECT p.id::text,p.parent_id::text,p.name,a.visited || p.id::text,a.depth+1
      FROM ancestors a JOIN newplatform.iam_org p ON p.id=a.parent_id
      WHERE p.synced_at IS NOT NULL AND p.status_cd='VALID' AND NOT p.id::text=ANY(a.visited)
    ) SELECT json_agg(json_build_object('id',id,'name',name) ORDER BY depth DESC) FROM ancestors) AS path'''


def organizations(engine, actor, *, parent=None, query=None, page=1, page_size=13, ids=None):
    params = {'roots': actor['orgIds'], 'parent': parent, 'q': query,
              'ids': ids, 'limit': page_size, 'offset': (page - 1) * page_size}
    conditions = []
    if not actor['platformAdmin']:
        conditions.append('id IN (SELECT id FROM scope)')
    if ids is not None:
        conditions.append('id=ANY(CAST(:ids AS text[]))')
    elif parent is not None:
        conditions.append('parent_id=:parent')
    elif query is None:
        conditions.append('parent_id IS NULL' if actor['platformAdmin'] else
                          'NOT EXISTS (SELECT 1 FROM scope WHERE scope.id=valid.parent_id)')
    if query is not None:
        conditions.append("STRPOS(LOWER(COALESCE(name,'') || ' ' || id || ' ' || COALESCE(org_type,'') || ' ' || COALESCE(code,'')),LOWER(:q))>0")
    where = ' WHERE ' + ' AND '.join(conditions) if conditions else ''
    order = ' ORDER BY created_at,id'
    with engine.connect() as db:
        if not actor['platformAdmin'] and (parent is not None or ids):
            allowed = set(db.execute(text(SCOPE + ' SELECT id FROM scope WHERE id=ANY(CAST(:requested AS text[]))'),
                                     {**params, 'requested': ids if ids is not None else [parent]}).scalars())
            for identifier in ids if ids is not None else [parent]:
                if identifier not in allowed:
                    raise SessionError(403, 'PERMISSION_DENIED', '组织不在当前组织范围：' + identifier)
        selected = 'SELECT * FROM valid' + where + order
        if ids is None:
            selected += ' LIMIT :limit OFFSET :offset'
        items = [dict(row) for row in db.execute(text(SCOPE + ' ' + PROJECTION + ' FROM (' + selected + ') o ORDER BY o.created_at,o.id'), params).mappings()]
        for item in items:
            value = item['syncedAt'].astimezone(timezone.utc)
            precision = 'seconds' if not value.microsecond else 'milliseconds' if value.microsecond % 1000 == 0 else 'microseconds'
            item['syncedAt'] = value.isoformat(timespec=precision).replace('+00:00', 'Z')
        if ids is not None:
            return items
        total = db.execute(text(SCOPE + ' SELECT count(*) FROM valid' + where), params).scalar_one()
    return {'items': items, 'page': page, 'pageSize': page_size, 'total': total,
            'totalPages': (total + page_size - 1) // page_size}
