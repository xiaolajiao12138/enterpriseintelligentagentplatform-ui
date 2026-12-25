import json
from hashlib import md5
from uuid import UUID

from sqlalchemy import text


NODE_CONFIG = {'expression': 'condition_expression', 'inputSchema': 'input_schema',
               'outputSchema': 'output_schema', 'resultSchema': 'result_schema',
               'left': 'expression_left', 'right': 'expression_right', 'prompt': 'prompt_template',
               'formSchema': 'form_schema', 'fields': 'human_fields', 'options': 'human_options'}
NODE_FIELDS = {'name': 'name', 'position': 'layout', 'inputMap': 'input_mapping'}
EDGE_FIELDS = {'condition': 'condition_expression', 'style': 'layout'}


def read_graphs(db, ids):
    graphs = {identifier: {'nodes': [], 'edges': []} for identifier in ids}
    for table, kind, projection in (('workflow_node', 'nodes', NODE_FIELDS), ('workflow_edge', 'edges', EDGE_FIELDS)):
        for row in db.execute(text(f"""SELECT * FROM newplatform.{table} WHERE revision_id=ANY(:ids)
            AND status_cd='VALID' ORDER BY revision_id,ordinal"""), {'ids': ids}).mappings():
            value = dict.fromkeys(json.loads(row['node_fields' if kind == 'nodes' else 'edge_fields'] or '[]'))
            for key, column in projection.items():
                if row[column] is not None:
                    value[key] = row[column] if key == 'name' else json.loads(row[column])
            if kind == 'nodes':
                value.update(id=row['node_id'], type=row['node_type'])
                config = dict.fromkeys(json.loads(row['config_fields'] or '[]'))
                for key, column in NODE_CONFIG.items():
                    if row[column] is not None:
                        config[key] = json.loads(row[column])
                if row['timeout_seconds'] is not None:
                    config['timeoutSeconds'] = row['timeout_seconds']
                if row['expression_op'] is not None:
                    config['operator'] = row['expression_op']
                if 'config' in value or config:
                    value['config'] = config
            else:
                value.update(source=row['source_node_id'], target=row['target_node_id'])
                if 'id' in value:
                    value['id'] = row['edge_id']
            graphs[row['revision_id']][kind].append(value)
    return graphs


def write_graph(db, revision, config, replace):
    for table, kind, key, projection in (('workflow_node', 'nodes', 'node_id', NODE_FIELDS),
                                         ('workflow_edge', 'edges', 'edge_id', EDGE_FIELDS)):
        if replace:
            db.execute(text(f"""UPDATE newplatform.{table} SET status_cd='DELETED',row_version=row_version+1,
                                updated_at=now() WHERE revision_id=:id AND status_cd='VALID'"""), {'id': revision})
        rows = []
        for index, value in enumerate(config.get(kind, [])):
            data = {column: (value.get(field) if field == 'name' else json.dumps(value[field], ensure_ascii=False)
                             if field in value else None) for field, column in projection.items()}
            if kind == 'nodes':
                settings = value.get('config') or {}
                data.update({column: json.dumps(settings[field], ensure_ascii=False) if field in settings else None
                             for field, column in NODE_CONFIG.items()})
                data.update(node_id=value['id'], node_type=value['type'], node_fields=json.dumps(list(value)),
                            config_fields=json.dumps(list(settings)), expression_op=settings.get('operator'),
                            timeout_seconds=settings.get('timeoutSeconds'))
            else:
                source, target = value['source'], value['target']
                fallback = str(UUID(bytes=md5(f'{source}\0{target}\0{index}'.encode()).digest(), version=3))
                data.update(edge_id=value.get('id') or fallback, source_node_id=source, target_node_id=target,
                            edge_fields=json.dumps(list(value)))
            rows.append({'revision_id': revision, 'ordinal': index, **data})
        if rows:
            columns = list(rows[0])
            fields = ','.join(columns)
            params = ','.join(':' + column for column in columns)
            assignments = ','.join(f'{column}=excluded.{column}' for column in columns if column not in ('revision_id', key))
            db.execute(text(f"""INSERT INTO newplatform.{table} ({fields},created_at,updated_at)
                VALUES ({params},now(),now()) ON CONFLICT (revision_id,{key}) DO UPDATE
                SET {assignments},status_cd='VALID',row_version={table}.row_version+1,updated_at=now()
            """), rows)

