// 表单只改自己负责的字段，其余 JSON Schema 定义原样保留。
export const isObject = value => value !== null && typeof value === 'object' && !Array.isArray(value)
const clone = value => JSON.parse(JSON.stringify(value))
const has = (object, key) => Object.prototype.hasOwnProperty.call(object, key)
const types = ['string', 'integer', 'number', 'boolean', 'object', 'array', 'null']
const bounds = ['minimum', 'maximum', 'minLength', 'maxLength']
export const isDefaultSchema = value => value == null || isObject(value) && Object.keys(value).length === 0

/** JSON.parse 会静默覆盖重复键；高级定义需要保留并提示这种输入错误。 */
export function parseSchemaJson(text) {
  const value = JSON.parse(text), stack = []
  for (const token of text.match(/"(?:\\.|[^"\\])*"|[{}\[\]:,]|-?\d+(?:\.\d+)?(?:e[+\-]?\d+)?|true|false|null/gi) || []) {
    if (token === '{' || token === '[') stack.push({ object: token === '{', key: true, names: new Set() })
    else if (token === '}' || token === ']') stack.pop()
    else {
      const current = stack.at(-1)
      if (!current?.object) continue
      if (token === ',') current.key = true
      else if (token === ':') current.key = false
      else if (current.key && token.startsWith('"')) {
        const name = JSON.parse(token)
        if (current.names.has(name)) throw new Error(`JSON 中的属性名“${name}”重复，请使用唯一名称`)
        current.names.add(name); current.key = false
      }
    }
  }
  return value
}

export function rowsFromSchema(value) {
  const schema = isObject(value) ? value : {}
  return Object.entries(isObject(schema.properties) ? schema.properties : {}).map(([name, definition]) => {
    const field = isObject(definition) ? definition : {}
    return {
      name, originalName: name, definition: clone(definition),
      type: types.includes(field.type) ? field.type : 'advanced',
      description: typeof field.description === 'string' ? field.description : '',
      required: Array.isArray(schema.required) && schema.required.includes(name),
      defaultText: has(field, 'default') ? JSON.stringify(field.default) : '',
      enumText: has(field, 'enum') ? JSON.stringify(field.enum) : '',
      ...Object.fromEntries(bounds.map(key => [key, has(field, key) ? String(field[key]) : ''])),
    }
  })
}

export function schemaFromRows(value, rows) {
  const schema = isObject(value) ? clone(value) : { type: 'object', properties: {} }
  const errors = [], names = new Set(), entries = []
  rows.forEach((row, index) => {
    const label = `参数 ${index + 1}`
    if (!row.name.trim()) errors.push(`${label}：请填写参数名`)
    if (row.name !== row.name.trim()) errors.push(`${label}：参数名首尾不能有空格`)
    if (names.has(row.name)) errors.push(`${label}：参数名“${row.name}”重复`)
    names.add(row.name)
    if (row.type === 'advanced') { entries.push([row.name, clone(row.definition)]); return }
    const field = isObject(row.definition) ? clone(row.definition) : {}
    field.type = row.type
    // 空说明只在原定义含说明时保留，避免一次往返添加无意义字段。
    if (row.description || has(field, 'description')) field.description = row.description
    for (const [key, text] of [['default', row.defaultText], ['enum', row.enumText]]) {
      if (!text.trim()) { delete field[key]; continue }
      try { field[key] = JSON.parse(text) } catch { errors.push(`${label}：${key === 'enum' ? '枚举' : '默认值'}必须为合法 JSON`) }
    }
    for (const key of bounds) {
      const text = row[key]
      if (text === '') delete field[key]
      else {
        const number = Number(text)
        if (!Number.isFinite(number)) errors.push(`${label}：${key}必须为数值`)
        else field[key] = number
      }
    }
    entries.push([row.name, field])
  })
  schema.properties = Object.fromEntries(entries)
  // 不吞掉只能在高级定义中表达的 required；删除或重命名已有参数只处理其自身。
  const originalNames = new Set(Object.keys(isObject(value?.properties) ? value.properties : {}))
  const required = [...(Array.isArray(schema.required) ? schema.required.filter(name => !originalNames.has(name)) : []), ...rows.filter(row => row.required).map(row => row.name)]
  if (required.length || has(schema, 'required')) schema.required = required
  return { schema, errors }
}

function matchesType(value, type) {
  return type === 'null' ? value === null : type === 'array' ? Array.isArray(value) : type === 'object' ? isObject(value)
    : type === 'integer' ? Number.isInteger(value) : type === 'number' ? typeof value === 'number' && Number.isFinite(value) : typeof value === type
}
function valueErrors(value, schema) {
  const errors = [], allowed = Array.isArray(schema.type) ? schema.type : schema.type ? [schema.type] : []
  if (allowed.length && !allowed.some(type => matchesType(value, type))) errors.push(`值必须符合 ${allowed.join(' / ')} 类型`)
  if (Array.isArray(schema.enum) && !schema.enum.some(item => JSON.stringify(canonical(item)) === JSON.stringify(canonical(value)))) errors.push('值不在枚举范围内')
  if (typeof value === 'number') {
    if (typeof schema.minimum === 'number' && value < schema.minimum || typeof schema.maximum === 'number' && value > schema.maximum) errors.push('值超出数值范围')
  }
  if (typeof value === 'string') {
    const length = [...value].length
    if (typeof schema.minLength === 'number' && length < schema.minLength || typeof schema.maxLength === 'number' && length > schema.maxLength) errors.push('值超出长度范围')
  }
  return errors
}

/** 定向检查常用 Schema 关键字；复杂组合、引用与扩展字段保留给服务端编译校验。 */
export function validateParameterSchema(schema) {
  const errors = []
  if (!isObject(schema)) return ['输入参数 Schema 必须为 JSON 对象']
  if (schema.type !== undefined && schema.type !== 'object') errors.push('输入参数 Schema 的根类型必须为 object')
  function visit(node, path) {
    if (typeof node === 'boolean') return
    if (!isObject(node)) { errors.push(`${path}：定义必须为对象或布尔值`); return }
    if (node.type !== undefined && !(types.includes(node.type) || Array.isArray(node.type) && node.type.length && new Set(node.type).size === node.type.length && node.type.every(type => types.includes(type)))) errors.push(`${path}：type 类型无效`)
    for (const key of ['description', 'title', 'pattern']) if (has(node, key) && typeof node[key] !== 'string') errors.push(`${path}：${key}必须为字符串`)
    if (has(node, 'examples') && !Array.isArray(node.examples)) errors.push(`${path}：examples必须为数组`)
    for (const key of ['minimum', 'maximum', 'exclusiveMinimum', 'exclusiveMaximum', 'multipleOf']) if (has(node, key) && (typeof node[key] !== 'number' || !Number.isFinite(node[key]) || key === 'multipleOf' && node[key] <= 0)) errors.push(`${path}：${key}必须为有效数值`)
    for (const key of ['minLength', 'maxLength', 'minItems', 'maxItems', 'minProperties', 'maxProperties']) if (has(node, key) && (!Number.isInteger(node[key]) || node[key] < 0)) errors.push(`${path}：${key}必须为非负整数`)
    for (const [min, max] of [['minimum', 'maximum'], ['minLength', 'maxLength'], ['minItems', 'maxItems']]) if (typeof node[min] === 'number' && typeof node[max] === 'number' && node[min] > node[max]) errors.push(`${path}：${min}不能大于${max}`)
    if (has(node, 'enum')) {
      if (!Array.isArray(node.enum) || !node.enum.length) errors.push(`${path}：枚举必须为非空 JSON 数组`)
      else {
        if (new Set(node.enum.map(value => JSON.stringify(canonical(value)))).size !== node.enum.length) errors.push(`${path}：枚举值重复`)
        for (const value of node.enum) if (valueErrors(value, { type: node.type }).length) { errors.push(`${path}：枚举值与参数类型不一致`); break }
      }
    }
    if (has(node, 'default')) for (const error of valueErrors(node.default, node)) errors.push(`${path}默认值：${error}`)
    if (has(node, 'required') && (!Array.isArray(node.required) || node.required.some(name => typeof name !== 'string') || new Set(node.required).size !== node.required.length)) errors.push(`${path}：required必须为不重复的字符串数组`)
    for (const key of ['properties', 'patternProperties', '$defs', 'definitions', 'dependentSchemas']) if (has(node, key)) {
      if (!isObject(node[key])) errors.push(`${path}：${key}必须为对象`)
      else for (const [name, field] of Object.entries(node[key])) visit(field, `${path}.${name}`)
    }
    for (const key of ['items', 'additionalProperties', 'contains', 'not', 'if', 'then', 'else', 'propertyNames']) if (has(node, key)) visit(node[key], `${path}.${key}`)
    for (const key of ['allOf', 'anyOf', 'oneOf', 'prefixItems']) if (has(node, key)) {
      if (!Array.isArray(node[key]) || !node[key].length) errors.push(`${path}：${key}必须为非空数组`)
      else node[key].forEach((field, index) => visit(field, `${path}.${key}[${index}]`))
    }
  }
  visit(schema, '参数')
  return errors
}

// 只在 Schema 位置忽略描述注解；枚举、default、const 等业务数据不能被当成注解删除。
function structure(schema) {
  if (!isObject(schema)) return schema
  return Object.fromEntries(Object.entries(schema).filter(([key]) => !['description', 'title', 'examples'].includes(key)).map(([key, value]) => {
    if (['properties', 'patternProperties', '$defs', 'definitions', 'dependentSchemas'].includes(key) && isObject(value)) return [key, Object.fromEntries(Object.entries(value).map(([name, item]) => [name, structure(item)]))]
    if (['items', 'additionalProperties', 'contains', 'not', 'if', 'then', 'else', 'propertyNames'].includes(key)) return [key, structure(value)]
    if (['allOf', 'anyOf', 'oneOf', 'prefixItems'].includes(key) && Array.isArray(value)) return [key, value.map(structure)]
    return [key, value]
  }))
}
function canonical(value) {
  if (Array.isArray(value)) return value.map(canonical)
  return isObject(value) ? Object.fromEntries(Object.keys(value).sort().map(key => [key, canonical(value[key])])) : value
}
export function validateDescriptionOverride(base, override) {
  if (isDefaultSchema(override)) return []
  if (!isObject(base)) return ['尚未加载实现的参数基准，不能保存说明覆盖']
  const errors = validateParameterSchema(override)
  if (JSON.stringify(canonical(structure(base))) !== JSON.stringify(canonical(structure(override)))) errors.push('固定能力只允许修改说明、标题和示例，参数结构必须与实现一致；请恢复默认后重新编辑')
  return errors
}

export function renameParameterMapping(mapping, previous, next) {
  if (!isObject(mapping) || !has(mapping, previous) || has(mapping, next)) return mapping
  return Object.fromEntries(Object.entries(mapping).map(([name, value]) => [name === previous ? next : name, value]))
}

/** 仅在明确禁止扩展的简单 Schema 中检查悬空映射，其余字段归属交服务端判断。 */
export function validateHttpParameterMapping(mapping, schema) {
  if (mapping == null) return []
  if (!isObject(mapping)) return ['参数传递映射必须为 JSON 对象']
  if (!isObject(schema?.properties) || schema.additionalProperties !== false) return []
  if (['patternProperties', '$ref', '$dynamicRef', '$recursiveRef', 'allOf', 'anyOf', 'oneOf', 'if', 'then', 'else', 'dependentSchemas', 'dependencies', 'not', 'unevaluatedProperties'].some(key => has(schema, key))) return []
  return Object.keys(mapping).filter(name => !has(schema.properties, name)).map(name => `参数映射“${name}”未对应已声明参数，请更新或移除映射`)
}

export function validateSearchParameters(config, schema) {
  const errors = validateParameterSchema(schema), body = isObject(config.body) ? config.body : {}, properties = isObject(schema?.properties) ? schema.properties : {}
  const query = body.queryInputField || 'query', count = body.countInputField || 'count'
  if (schema?.type !== 'object') errors.push('搜索输入 Schema 的根类型必须为 object')
  if (schema?.additionalProperties !== undefined && schema.additionalProperties !== false) errors.push('搜索参数不能开放未声明字段，请将 additionalProperties 设为 false')
  for (const [name, field] of Object.entries(properties)) if (!isObject(field)) errors.push(`搜索参数“${name}”的定义必须为对象`)
  if (query === count) errors.push('搜索词与结果数量必须使用不同参数')
  // 本地引用和明确组合的有效类型由服务端解析；表单不展开或改写原定义。
  const indirect = field => isObject(field) && (typeof field.$ref === 'string' && field.$ref.startsWith('#') || Array.isArray(field.allOf))
  if (properties[query]?.type !== 'string' && !(properties[query]?.type === undefined && indirect(properties[query]))) errors.push('搜索词角色必须选择 string 参数')
  if (!Array.isArray(schema?.required) || !schema.required.includes(query)) errors.push('搜索词参数必须设为必填')
  if (properties[count]?.type !== 'integer' && !(properties[count]?.type === undefined && indirect(properties[count]))) errors.push('结果数量角色必须选择 integer 参数')
  if (Array.isArray(schema?.required)) for (const name of schema.required) if (!has(properties, name)) errors.push(`必填参数“${name}”尚未定义`)
  const queryMin = properties[query]?.minLength ?? 1, queryMax = properties[query]?.maxLength ?? 500
  if (!Number.isInteger(queryMin) || !Number.isInteger(queryMax) || queryMin < 1 || queryMax < queryMin || queryMax > 500) errors.push('搜索词长度范围必须为 1–500 内的整数，最小长度不能大于最大长度')
  const max = body.maxResults ?? 5, countMin = properties[count]?.minimum ?? 1, countMax = properties[count]?.maximum ?? max, countDefault = properties[count]?.default ?? countMax
  if (!Number.isInteger(countMin) || !Number.isInteger(countMax) || countMin < 1 || countMax < countMin || countMax > max) errors.push('结果数量范围必须为 1 至最大结果数内的整数；修改最大结果数后请同步自定义范围')
  if (!Number.isInteger(countDefault) || countDefault < countMin || countDefault > countMax) errors.push('结果数量默认值必须为参数范围内的整数')
  if (body.provider !== 'CUSTOM' && Object.keys(properties).some(name => ![query, count].includes(name))) errors.push('预置服务仅支持搜索词与结果数量，不能包含额外业务参数')
  if (body.provider !== 'CUSTOM') {
    if (config.parameterMapping != null && (!isObject(config.parameterMapping) || Object.keys(config.parameterMapping).length)) errors.push('下游参数映射仅适用于自定义 HTTP 服务')
    return errors
  }
  const mapping = config.parameterMapping ?? {}, statics = body.parameters ?? {}, location = config.method === 'GET' ? 'query' : 'body'
  if (!isObject(statics)) errors.push('静态请求参数必须为 JSON 对象')
  if (!isObject(mapping)) { errors.push('下游参数映射必须为 JSON 对象'); return errors }
  for (const [field, rule] of Object.entries(mapping)) {
    if (!has(properties, field)) errors.push(`下游映射“${field}”未对应模型参数`)
    if (!isObject(rule) || rule.name !== undefined && (typeof rule.name !== 'string' || !rule.name.trim())) errors.push(`下游映射“${field}”须填写有效 name`)
    if (!isObject(rule) || rule.in !== undefined && rule.in !== location) errors.push(`当前 HTTP 方法的下游映射 in 必须为 ${location}`)
  }
  const targets = new Set()
  for (const field of Object.keys(properties)) {
    const fallback = field === query ? body.queryField || 'query' : field === count ? body.countField || 'count' : field
    const target = isObject(mapping[field]) && mapping[field].name !== undefined ? mapping[field].name : fallback
    if (targets.has(target)) errors.push(`下游字段“${target}”存在重复映射`)
    targets.add(target)
    if (isObject(statics) && has(statics, target)) errors.push(`下游字段“${target}”与静态请求参数冲突`)
  }
  if (config.method === 'GET') {
    try {
      const url = new URL(config.url)
      for (const key of url.searchParams.keys()) if (targets.has(key) || isObject(statics) && has(statics, key)) errors.push(`接口地址中的“${key}”与动态或静态参数重复`)
    } catch { /* 接口地址由服务配置校验，映射检查不替代地址校验。 */ }
  }
  return errors
}
