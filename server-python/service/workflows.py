import asyncio
import json
import operator
import re

from jsonschema import Draft202012Validator
from referencing import Registry

from repository.workflows import NODE_CONFIG
from service.local_session import SessionError
from service.tool_schema import validate_schema


REFERENCE = re.compile(r'\$\{([^}]+)}')
PURE_TYPES = {'START', 'END', 'CONDITION', 'PARALLEL', 'JOIN', 'HUMAN'}
AI_NODE_TYPES = {'LLM', 'AGENT', 'SKILL', 'TOOL', 'KNOWLEDGE', 'GRAPH'}
NUMERIC = {'GT': operator.gt, '>': operator.gt, 'GTE': operator.ge, '>=': operator.ge,
           'LT': operator.lt, '<': operator.lt, 'LTE': operator.le, '<=': operator.le}


def _has_ai_nodes(config):
    nodes = config.get('nodes') if isinstance(config, dict) else None
    return isinstance(nodes, list) and any(
        isinstance(node, dict) and node.get('type') in AI_NODE_TYPES for node in nodes
    )


def invalid(message):
    raise SessionError(400, 'VALIDATION_FAILED', message)


def graph(config, *, publish=False):
    if _has_ai_nodes(config):
        # 延迟导入避免与 service.workflow_ai_nodes 产生顶层循环依赖
        from service.workflow_ai_nodes import validate_workflow_graph
        return validate_workflow_graph(config, publish=publish)
    nodes, edges = config.get('nodes', []), config.get('edges', [])
    if not isinstance(nodes, list) or not isinstance(edges, list):
        invalid('nodes和edges必须为数组')
    by_id = {}
    for node in nodes:
        if not isinstance(node, dict) or not isinstance(node.get('id'), str) or not node['id'].strip() or node['id'] in by_id:
            invalid('节点ID为空或重复')
        if node.get('type') not in PURE_TYPES:
            invalid('不支持的节点类型：' + str(node.get('type', '')))
        settings = node.get('config') or {}
        if not isinstance(settings, dict) or settings.keys() - NODE_CONFIG.keys() - {'operator', 'timeoutSeconds'}:
            invalid('当前候选服务仅支持纯数据节点配置')
        if 'timeoutSeconds' in settings and (type(settings['timeoutSeconds']) is not int
                                             or not 0 <= settings['timeoutSeconds'] <= 2147483647):
            invalid('timeoutSeconds 必须为非负整数')
        if node.get('inputMap') is not None and not isinstance(node['inputMap'], dict):
            invalid('节点输入映射必须为对象')
        by_id[node['id']] = node
    incoming = {key: [] for key in by_id}
    outgoing = {key: [] for key in by_id}
    edge_ids = set()
    for edge in edges:
        if not isinstance(edge, dict) or any(not isinstance(edge.get(k), str) or edge[k] not in by_id for k in ('source', 'target')):
            invalid('连线引用不存在的节点')
        if 'id' in edge:
            key = edge['id']
            if not isinstance(key, str) or not key or key in edge_ids:
                invalid('连线ID为空或重复')
            edge_ids.add(key)
        incoming[edge['target']].append(edge)
        outgoing[edge['source']].append(edge)
    if not publish:
        return by_id, incoming, []
    starts = [key for key, node in by_id.items() if node['type'] == 'START']
    if len(starts) != 1 or not any(node['type'] == 'END' for node in nodes):
        invalid('流程需要一个START和至少一个END')
    start = starts[0]
    if incoming[start]:
        invalid('START节点不能有入边')
    ready = [key for key in by_id if not incoming[key]]
    degree = {key: len(value) for key, value in incoming.items()}
    order = []
    for key in ready:
        order.append(key)
        for edge in outgoing[key]:
            target = edge['target']
            degree[target] -= 1
            if degree[target] == 0:
                ready.append(target)
    if len(order) != len(nodes):
        invalid('流程包含循环连线')
    if any(key != start and not incoming[key] for key in by_id):
        invalid('流程存在START不可达节点')
    for key, node in by_id.items():
        if node['type'] != 'END' and not outgoing[key]:
            invalid('非END节点缺少后继')
        for value in strings(node.get('inputMap') or {}):
            for ref in REFERENCE.findall(value):
                if ref.startswith('nodes.') and ref.split('.')[1] not in by_id:
                    invalid('变量引用不存在的节点：' + ref.split('.')[1])
        settings = node.get('config') or {}
        for name in ('inputSchema', 'outputSchema', 'resultSchema'):
            validate_schema(settings.get(name), output=True)
    validate_schema(config.get('inputSchema'), output=True)
    return by_id, incoming, order


def strings(value):
    if isinstance(value, str):
        yield value
    elif isinstance(value, dict):
        for child in value.values():
            yield from strings(child)
    elif isinstance(value, list):
        for child in value:
            yield from strings(child)


def as_text(value):
    return '' if value is None else value if isinstance(value, str) else json.dumps(value, ensure_ascii=False, separators=(',', ':'))


def resolve(value, variables):
    if isinstance(value, str):
        def path(match):
            parts = match[1].split('.')
            node = variables if parts[0] in variables else variables['nodes']
            for key in parts:
                if isinstance(node, dict) and key in node:
                    node = node[key]
                elif isinstance(node, list) and key.isdecimal() and int(key) < len(node):
                    node = node[int(key)]
                else:
                    invalid('变量路径不存在：' + match[1])
            return node

        whole = REFERENCE.fullmatch(value)
        return path(whole) if whole else REFERENCE.sub(lambda match: as_text(path(match)), value)
    if isinstance(value, dict):
        return {key: resolve(child, variables) for key, child in value.items()}
    if isinstance(value, list):
        return [resolve(child, variables) for child in value]
    return value


def truth(value):
    return bool(as_text(value).strip()) and as_text(value).lower() not in ('false', '0')


def condition(expression, variables):
    if not isinstance(expression, dict):
        return truth(resolve(expression, variables))
    left, right = (resolve(expression.get(key), variables) for key in ('left', 'right'))
    op = str(expression.get('operator') or expression.get('op') or 'EQ').upper()
    if op in ('EQ', '==', 'NE', '!='):
        equal = as_text(left) == as_text(right)
        return equal if op in ('EQ', '==') else not equal
    if op in NUMERIC:
        try:
            return NUMERIC[op](float(as_text(left)), float(as_text(right)))
        except ValueError:
            invalid('比较值必须为数字')
    if op == 'CONTAINS':
        return right in left if isinstance(left, list) else as_text(right) in as_text(left)
    if op == 'EXISTS':
        return left is not None
    invalid('不支持的条件运算符')


def activate(edge, state, variables):
    source = state[edge['source']]
    if source['status'] != 'COMPLETED':
        return False
    expr = edge.get('condition')
    if expr is None or expr == '':
        return True
    if isinstance(expr, str) and expr.lower() in ('true', 'false'):
        output = source['output']
        return (expr.lower() == 'true') == truth(output.get('branch') if isinstance(output, dict) else None)
    return condition(expr, variables)


def validate_value(value, schema):
    if schema and not Draft202012Validator(schema, registry=Registry()).is_valid(value):
        raise SessionError(422, 'VALIDATION_FAILED', '流程数据不符合Schema')


async def execute_graph(
    config,
    message,
    emit,
    *,
    previous=None,
    responses=None,
    scope=None,
    ai_adapter=None,
    emit_sub_event=None,
):
    if ai_adapter is not None or scope is not None or _has_ai_nodes(config):
        # 包含 6 类 AI 节点或显式传入执行上下文时，委托完整工作流 AI 节点执行器
        from service.workflow_ai_nodes import execute_workflow_graph
        return await execute_workflow_graph(
            config,
            message,
            emit,
            previous=previous,
            responses=responses,
            scope=scope,
            ai_adapter=ai_adapter,
            emit_sub_event=emit_sub_event,
        )
    by_id, incoming, order = graph(config, publish=True)
    try:
        data = json.loads(message)
    except ValueError:
        data = {'text': message}
    validate_value(data, config.get('inputSchema'))
    state = {key: value for key, value in (previous or {}).items() if value['status'] in ('COMPLETED', 'SKIPPED') or (value['status'] == 'WAITING_INPUT' and key not in (responses or {}))}
    results = {key: value['output'] for key, value in state.items()
               if value['status'] == 'COMPLETED' and by_id[key]['type'] == 'END'}
    responses = responses or {}
    context = config.get('contextVariables') or {}
    parallel = config.get('maxParallel')
    try:
        parallel = max(1, min(16, int(parallel))) if parallel is not None else 4
    except (TypeError, ValueError, OverflowError):
        invalid('maxParallel 必须为整数')
    capacity = asyncio.Semaphore(parallel)

    async def execute_node(key, active, variables):
        async with capacity:
            node = by_id[key]
            kind = node['type']
            cfg = node.get('config') or {}
            mapped = resolve(node.get('inputMap') or {}, variables)
            if not mapped:
                mapped = {'input': data, **{edge['source']: state[edge['source']]['output'] for edge in active}}
            validate_value(mapped, cfg.get('inputSchema'))
            started = {'status': 'RUNNING', 'input': mapped}
            if not await emit('node.started', {'nodeId': key, 'nodeType': kind}, kind, started):
                return False
            if kind == 'HUMAN' and key not in responses:
                waiting = {**started, 'status': 'WAITING_INPUT'}
                if not await emit('interaction.required', {'nodeId': key, **cfg}, kind, waiting):
                    return False
                state[key] = waiting
                return True
            try:
                output = data if kind == 'START' else mapped
                if kind == 'END':
                    output = mapped['input'] if set(mapped) == {'input'} else mapped
                elif kind == 'HUMAN':
                    output = responses[key]
                elif kind == 'CONDITION':
                    branch = condition(cfg.get('expression', cfg), variables)
                    output = {'branch': branch, 'value': branch}
                validate_value(output, cfg.get('resultSchema'))
            except SessionError as exc:
                await emit('node.failed', {'nodeId': key, 'errorType': 'ApiException'}, kind,
                           {**started, 'status': 'FAILED', 'errorCode': exc.code, 'errorType': 'ApiException'})
                raise
            complete = {**started, 'status': 'COMPLETED', 'output': output}
            if not await emit('node.completed', {'nodeId': key, 'nodeType': kind, 'output': output}, kind, complete):
                return False
            state[key] = complete
            if kind == 'END':
                results[key] = output
            return True

    while any(state.get(key, {}).get('status') not in ('COMPLETED', 'SKIPPED') for key in order):
        runnable = []
        for key in order:
            if key in state or any(state.get(edge['source'], {}).get('status') not in ('COMPLETED', 'SKIPPED') for edge in incoming[key]):
                continue
            variables = {'input': data, 'nodes': dict(state), 'context': context}
            active = [edge for edge in incoming[key] if activate(edge, state, variables)]
            kind = by_id[key]['type']
            if kind == 'START' or active:
                runnable.append((key, active, variables))
            else:
                state[key] = {'status': 'SKIPPED'}
                if not await emit('node.skipped', {'nodeId': key}, kind, state[key]):
                    return None
        if not runnable and any(value['status'] == 'WAITING_INPUT' for value in state.values()):
            return None
        if not runnable:
            continue
        tasks = [asyncio.create_task(execute_node(key, active, variables)) for key, active, variables in runnable]
        try:
            if not all(await asyncio.gather(*tasks)):
                return None
        finally:
            for task in tasks:
                if not task.done():
                    task.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)
    if len(results) == 1:
        output = next(iter(results.values()))
        return output if isinstance(output, dict) else {'value': output, 'text': as_text(output)}
    return {key: results[key] for key in order if key in results}



