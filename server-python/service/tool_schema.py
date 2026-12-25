from jsonschema import Draft202012Validator
from jsonschema.exceptions import SchemaError
from referencing import Registry, Resource
from referencing.exceptions import Unresolvable

from service.local_session import SessionError


SCHEMA_MAPS = {'properties', 'patternProperties', '$defs', 'dependentSchemas', 'definitions', 'dependencies'}
SCHEMA_ARRAYS = {'allOf', 'anyOf', 'oneOf', 'prefixItems'}
SCHEMA_CHILDREN = {'items', 'additionalItems', 'contains', 'not', 'if', 'then', 'else', 'additionalProperties',
                   'unevaluatedProperties', 'unevaluatedItems', 'propertyNames', 'contentSchema'}
DIALECT = 'https://json-schema.org/draft/2020-12/schema'


def schema_nodes(schema, path=()):
    if not isinstance(schema, dict):
        return
    yield path, schema
    for key, child in schema.items():
        if key in SCHEMA_MAPS and isinstance(child, dict):
            for name, branch in child.items():
                yield from schema_nodes(branch, (*path, key, name))
        elif key in SCHEMA_ARRAYS and isinstance(child, list):
            for index, branch in enumerate(child):
                yield from schema_nodes(branch, (*path, key, str(index)))
        elif key in SCHEMA_CHILDREN:
            yield from schema_nodes(child, (*path, key))


def validate_schema(schema, output=False):
    label = '工具输出' if output else '输入参数'

    def invalid(message):
        raise SessionError(422, 'VALIDATION_FAILED', message)

    if schema is None:
        return
    if not isinstance(schema, dict):
        invalid(label + 'Schema必须为对象')
    if not schema:
        return
    if not output and schema.get('type', 'object') != 'object':
        invalid('工具输入Schema根类型必须为object')
    nodes = list(schema_nodes(schema))
    for _, node in nodes:
        if '$schema' in node and node['$schema'] not in (DIALECT, DIALECT + '#'):
            invalid(label + 'Schema仅支持Draft 2020-12')
        for key in ('$ref', '$dynamicRef', '$recursiveRef'):
            if key in node and (not isinstance(node[key], str) or not node[key].startswith('#')):
                invalid(label + 'Schema仅支持文档内引用')
    try:
        Draft202012Validator.check_schema(schema)
    except SchemaError:
        invalid(label + 'Schema不符合Draft 2020-12规范')
    registry = Registry()
    origin = schema.get('$id') or 'urn:newplatform:tool-schema'
    resource = Resource.from_contents({'$schema': DIALECT, **schema})
    resolver = registry.with_resource(origin, resource).resolver(origin)
    try:
        for path, node in nodes:
            for keyword in ('$ref', '$dynamicRef', '$recursiveRef'):
                if keyword in node:
                    resolver.lookup(node[keyword])
            if not output and 'default' in node:
                validator = Draft202012Validator(node, registry=registry, _resolver=resolver)
                if not validator.is_valid(node['default']):
                    pointer = '/' + '/'.join(segment.replace('~', '~0').replace('/', '~1') for segment in path) if path else ''
                    invalid('参数默认值不符合Schema：' + pointer)
    except (Unresolvable, RecursionError):
        invalid(label + 'Schema配置无效')
