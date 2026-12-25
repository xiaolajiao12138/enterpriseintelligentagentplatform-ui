import assert from 'node:assert/strict'
import {
  isDefaultSchema, rowsFromSchema, schemaFromRows, validateParameterSchema,
  validateDescriptionOverride, validateHttpParameterMapping, validateSearchParameters, renameParameterMapping, parseSchemaJson,
} from '../../../web/src/lib/toolParameters.mjs'

let passed = 0
function check(name, run) { run(); passed++; console.log(`PASS ${name}`) }
check('default-does-not-confuse-explicit-schema', () => {
  for (const value of [undefined, null, {}]) assert.equal(isDefaultSchema(value), true)
  for (const value of [[], '', { type: 'object', properties: {} }]) assert.equal(isDefaultSchema(value), false)
})
check('form-roundtrip-preserves-complex-and-unknown-schema', () => {
  const schema = { type: 'object', title: '测试', $defs: { nested: { type: 'string' } }, additionalProperties: false, properties: { query: { type: 'string', description: '原说明', pattern: '^x', 'x-vendor': 7 }, nested: { anyOf: [{ $ref: '#/$defs/nested' }, { type: 'null' }] } }, required: ['query'], 'x-extra': { value: 1 } }
  const rows = rowsFromSchema(schema)
  assert.deepEqual(schemaFromRows(schema, rows).schema, schema)
  rows[0].description = '新说明'; rows[0].name = 'searchText'
  const result = schemaFromRows(schema, rows)
  assert.deepEqual(result.errors, [])
  assert.equal(result.schema.properties.searchText.pattern, '^x')
  assert.equal(result.schema.properties.searchText['x-vendor'], 7)
  assert.deepEqual(result.schema.required, ['searchText'])
  assert.deepEqual(result.schema.properties.nested, schema.properties.nested)
  assert.deepEqual(result.schema.$defs, schema.$defs)
})
check('duplicate-names-and-invalid-json-block-form', () => {
  const schema = { type: 'object', properties: { one: { type: 'string' }, two: { type: 'integer' } } }
  const rows = rowsFromSchema(schema)
  rows[1].name = 'one'
  assert.match(schemaFromRows(schema, rows).errors.join(' '), /重复/)
  rows[1].name = 'two'; rows[1].defaultText = 'abc'
  assert.match(schemaFromRows(schema, rows).errors.join(' '), /JSON/)
  assert.throws(() => parseSchemaJson('{"properties":{"same":{"type":"string"},"same":{"type":"integer"}}}'), /重复/)
  assert.deepEqual(parseSchemaJson('{"properties":{"nested":{"default":{"name":"a"}}},"title":"properties"}').properties.nested.default, { name: 'a' })
})
check('type-default-enum-and-range-validation', () => {
  for (const property of [
    { type: 'integer', default: '2' }, { type: 'integer', default: 1.5 },
    { type: 'number', minimum: '1' }, { type: 'string', minLength: -1 },
    { type: 'string', minLength: 4, maxLength: 2 }, { type: 'wrong' },
    { type: 'integer', enum: ['a'] }, { type: 'integer', minimum: 2, default: 1 },
  ]) assert.notDeepEqual(validateParameterSchema({ type: 'object', properties: { value: property } }), [], JSON.stringify(property))
  assert.deepEqual(validateParameterSchema({ type: 'object', properties: { value: { type: 'integer', minimum: 1, maximum: 5, enum: [1, 2], default: 2 } } }), [])
  assert.notDeepEqual(validateParameterSchema([]), [])
  for (const [type, value] of [['integer', 0], ['boolean', false], ['null', null]]) assert.deepEqual(validateParameterSchema({ type: 'object', properties: { value: { type, default: value } } }), [])
})
check('fixed-tools-only-allow-annotations', () => {
  const base = { type: 'object', properties: { count: { type: 'integer', default: 5 } }, required: ['count'] }
  const override = structuredClone(base)
  override.properties.count.description = '业务说明'; override.title = '查询'; override.examples = [{ count: 5 }]
  assert.deepEqual(validateDescriptionOverride(base, override), [])
  override.properties.count.default = 3
  assert.match(validateDescriptionOverride(base, override).join(' '), /结构/)
  assert.deepEqual(validateDescriptionOverride(undefined, {}), [])
  assert.notDeepEqual(validateDescriptionOverride(undefined, base), [])
})
check('http-mapping-defers-advanced-and-open-schema-fields', () => {
  const mapping = { x_region: { name: 'area', in: 'query' } }
  const closed = { type: 'object', properties: {}, additionalProperties: false }
  const pattern = { ...closed, patternProperties: { '^x_': { type: 'string' } } }
  assert.deepEqual(validateHttpParameterMapping(mapping, pattern), [], 'patternProperties 声明的字段不能被判为悬空')
  for (const additionalProperties of [true, { type: 'string' }, undefined]) {
    const schema = { ...closed, additionalProperties }
    assert.deepEqual(validateHttpParameterMapping(mapping, schema), [], '允许扩展的 Schema 应交给服务端校验')
  }
  for (const keyword of ['if', 'then', 'else', 'dependentSchemas', 'dependencies', 'not', 'unevaluatedProperties', '$dynamicRef']) {
    assert.deepEqual(validateHttpParameterMapping(mapping, { ...closed, [keyword]: {} }), [], `${keyword} 的字段归属不能只检查 properties`)
  }
  assert.deepEqual(schemaFromRows(pattern, rowsFromSchema(pattern)).schema, pattern)
  assert.match(validateHttpParameterMapping(mapping, closed).join(' '), /x_region/)
})
check('http-rename-conflict-and-deleted-parameter-mapping', () => {
  const original = { query: { name: 'q', in: 'query' } }
  const renamed = renameParameterMapping(original, 'query', 'searchText')
  const schema = { type: 'object', properties: { searchText: { type: 'string' } }, additionalProperties: false }
  assert.deepEqual(renamed, { searchText: { name: 'q', in: 'query' } })
  assert.deepEqual(original, { query: { name: 'q', in: 'query' } })
  assert.deepEqual(validateHttpParameterMapping(renamed, schema), [])
  assert.match(validateHttpParameterMapping(original, schema).join(' '), /映射.*query.*未对应/)
  assert.match(validateHttpParameterMapping(renamed, { type: 'object', properties: {}, additionalProperties: false }).join(' '), /searchText/)
  const conflict = { ...original, searchText: { name: 'existing', in: 'query' } }
  assert.deepEqual(renameParameterMapping(conflict, 'query', 'searchText'), conflict)
  assert.match(validateHttpParameterMapping(conflict, schema).join(' '), /query/)
  assert.deepEqual(validateHttpParameterMapping(original, { allOf: [{ properties: { query: { type: 'string' } } }] }), [])
})
check('search-roles-provider-limits-and-mapping-collisions', () => {
  const schema = { type: 'object', properties: { text: { type: 'string', minLength: 1, maxLength: 500 }, size: { type: 'integer', minimum: 1, maximum: 5 }, region: { type: 'string' } }, required: ['text'], additionalProperties: false }
  const config = { method: 'POST', inputSchema: schema, body: { provider: 'CUSTOM', maxResults: 5, queryInputField: 'text', countInputField: 'size', queryField: 'q', countField: 'n', parameters: { language: 'zh' } }, parameterMapping: { region: { name: 'area', in: 'body' } } }
  assert.deepEqual(validateSearchParameters(config, schema), [])
  assert.match(validateSearchParameters({ ...config, body: { ...config.body, provider: 'TAVILY' } }, schema).join(' '), /额外/)
  assert.match(validateSearchParameters({ ...config, parameterMapping: { region: { name: 'q', in: 'body' } } }, schema).join(' '), /重复/)
  assert.match(validateSearchParameters({ ...config, parameterMapping: { region: { name: 'language', in: 'body' } } }, schema).join(' '), /静态/)
  assert.match(validateSearchParameters({ ...config, parameterMapping: { region: { name: 'area', in: 'query' } } }, schema).join(' '), /body/)
  assert.match(validateSearchParameters({ ...config, body: { ...config.body, queryInputField: 'size' } }, schema).join(' '), /string/)
  assert.match(validateSearchParameters({ ...config, body: { ...config.body, maxResults: 3 } }, schema).join(' '), /结果数量范围/)
  assert.match(validateSearchParameters(config, { ...schema, additionalProperties: true }).join(' '), /未声明字段/)
  assert.match(validateSearchParameters({ ...config, method: 'GET', url: 'https://fixture.invalid/?area=x', parameterMapping: { region: { name: 'area', in: 'query' } } }, schema).join(' '), /接口地址/)
  assert.deepEqual(validateSearchParameters({ ...config, parameterMapping: { region: { name: 'area' } } }, schema), [])
  const referenced = { ...schema, $defs: { query: schema.properties.text, count: schema.properties.size }, properties: { ...schema.properties, text: { $ref: '#/$defs/query' }, size: { allOf: [{ $ref: '#/$defs/count' }] } } }
  assert.deepEqual(validateSearchParameters(config, referenced), [])
  assert.deepEqual(schemaFromRows(referenced, rowsFromSchema(referenced)).schema, referenced)
  assert.deepEqual(renameParameterMapping({ old: { name: 'remote', in: 'body' } }, 'old', 'new'), { new: { name: 'remote', in: 'body' } })
})
console.log(`TOOL_PARAMETERS_HELPERS_PASSED ${passed}`)
