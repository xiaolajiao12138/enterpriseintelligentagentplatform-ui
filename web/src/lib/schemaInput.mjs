/** 输入 Schema 的默认值和基础校验；表单与高级 JSON 共享同一序列化规则。 */
export function schemaDefaults(schema = {}) {
  if (Object.hasOwn(schema, 'default')) return structuredClone(schema.default)
  if (schema.type === 'object' || schema.properties) return Object.fromEntries(Object.entries(schema.properties || {}).filter(([, field]) => Object.hasOwn(field, 'default')).map(([key, field]) => [key, structuredClone(field.default)]))
  return schema.type === 'array' ? [] : schema.type === 'boolean' ? false : schema.type === 'number' || schema.type === 'integer' ? undefined : ''
}

/** 与运行时支持范围一致，返回首个字段错误；服务端仍是最终校验来源。 */
export function schemaError(value, schema = {}, path = 'input') {
  if (!schema || !Object.keys(schema).length) return ''
  const matches = type => ({ null: value === null, object: value !== null && typeof value === 'object' && !Array.isArray(value), array: Array.isArray(value), string: typeof value === 'string', boolean: typeof value === 'boolean', number: typeof value === 'number' && Number.isFinite(value), integer: Number.isInteger(value) }[type])
  const types = typeof schema.type === 'string' ? [schema.type] : schema.type || []
  if (types.length && !types.some(matches)) return `${path}：类型应为 ${types.join(' / ')}`
  if (schema.enum && !schema.enum.some(item => JSON.stringify(item) === JSON.stringify(value))) return `${path}：不在允许取值中`
  if (value && typeof value === 'object' && !Array.isArray(value)) {
    for (const key of schema.required || []) if (!Object.hasOwn(value, key)) return `${path}.${key}：缺少必填字段`
    for (const [key, item] of Object.entries(value)) {
      if (schema.properties?.[key]) { const error = schemaError(item, schema.properties[key], `${path}.${key}`); if (error) return error }
      else if (schema.additionalProperties === false) return `${path}.${key}：未声明字段`
    }
  }
  const bounds = Array.isArray(value) ? [value.length, 'minItems', 'maxItems'] : typeof value === 'string' ? [[...value].length, 'minLength', 'maxLength'] : typeof value === 'number' ? [value, 'minimum', 'maximum'] : []
  if (bounds.length && (schema[bounds[1]] !== undefined && bounds[0] < schema[bounds[1]] || schema[bounds[2]] !== undefined && bounds[0] > schema[bounds[2]])) return `${path}：超出允许范围`
  if (Array.isArray(value)) for (let index = 0; index < value.length; index++) { const error = schemaError(value[index], schema.items || {}, `${path}[${index}]`); if (error) return error }
  return ''
}

/** 有 Schema 时解析 JSON；字符串 Schema 同时接受直接文本，兼容旧的字符串输入契约。 */
export function parseSchemaInput(text, schema = {}) {
  try { return JSON.parse(text) } catch { return schema.type === 'string' || Array.isArray(schema.type) && schema.type.includes('string') ? text : undefined }
}

/** 以 JSON 字符串承载结构化输入，保留布尔、数字、数组和对象的真实类型。 */
export function serializeSchemaInput(value) { return JSON.stringify(value) ?? '' }
