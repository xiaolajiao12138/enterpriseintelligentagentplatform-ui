import type { Json, Resource } from './types'

export type WebSearchProvider = 'ALIYUN' | 'TAVILY' | 'CUSTOM'

/** 仅用于显示/主动切到自定义；默认模式不把此定义写入资源草稿。 */
export function defaultWebSearchInputSchema(config: Json): Json {
  const value = Number(config.body?.maxResults ?? 5)
  const maxResults = Number.isInteger(value) && value >= 1 && value <= 50 ? value : 5
  const queryName = config.body?.queryInputField || 'query', countName = config.body?.countInputField || 'count'
  return {
    type: 'object',
    properties: {
      [queryName]: { type: 'string', minLength: 1, maxLength: 500, description: '公开网页搜索词' },
      [countName]: { type: 'integer', minimum: 1, maximum: maxResults, default: maxResults, description: '希望返回的搜索结果条数' },
    },
    required: [queryName], additionalProperties: false,
  }
}

export function isWebSearch(resource?: Partial<Resource> | Json): boolean {
  if (resource?.toolKind) return resource.toolKind === 'WEB_SEARCH'
  return resource?.config?.kind === 'WEB_SEARCH'
}

export function createWebSearchConfig(): Json {
  return {
    kind: 'WEB_SEARCH', url: 'https://cloud-iqs.aliyuncs.com/search/unified', method: 'POST',
    credentialRef: '', credentialPrefix: 'Bearer ', headers: {}, timeoutSeconds: 30, readOnly: true,
    body: { provider: 'ALIYUN', maxResults: 5, engineType: 'CNLiteBasic', queryField: 'query', countField: 'count', credentialHeader: 'Authorization', parameters: {} },
    outputMapping: { results: '/pageItems', title: '/title', url: '/link', snippet: '/snippet', source: '/source', publishedAt: '/publishedAt' },
  }
}

function parseObject(value: unknown): Json | undefined {
  if (typeof value === 'string') {
    try { const parsed = JSON.parse(value); return parsed && typeof parsed === 'object' && !Array.isArray(parsed) ? parsed : undefined } catch { return undefined }
  }
  return value && typeof value === 'object' && !Array.isArray(value) ? value as Json : undefined
}

/** Explicit provider changes update provider-owned defaults while retaining credentials and unknown config. */
export function switchWebSearchProvider(config: Json, provider: WebSearchProvider): Json {
  const body: Json = { ...(parseObject(config.body) || {}), provider }
  const custom = provider === 'CUSTOM'
  const next: Json = { ...config, kind: 'WEB_SEARCH', method: custom ? (config.method === 'GET' ? 'GET' : 'POST') : 'POST', body }
  if (provider === 'ALIYUN') {
    next.url = 'https://cloud-iqs.aliyuncs.com/search/unified'
    next.credentialPrefix = 'Bearer '
    body.engineType = body.engineType || 'CNLiteBasic'
    body.queryField = 'query'; body.countField = 'count'; body.credentialHeader = 'Authorization'
    next.outputMapping = { ...(parseObject(config.outputMapping) || {}), results: '/pageItems', title: '/title', url: '/link', snippet: '/snippet', source: '/source', publishedAt: '/publishedAt' }
  } else if (provider === 'TAVILY') {
    next.url = 'https://api.tavily.com/search'
    next.credentialPrefix = 'Bearer '
    body.queryField = 'query'; body.countField = 'count'; body.credentialHeader = 'Authorization'
    next.outputMapping = { ...(parseObject(config.outputMapping) || {}), results: '/results', title: '/title', url: '/url', snippet: '/content', source: '/source', publishedAt: '/publishedAt' }
  } else {
    next.url = config.url || ''
    next.credentialPrefix = config.credentialPrefix ?? ''
    body.queryField = body.queryField || 'query'; body.countField = body.countField || 'count'; body.credentialHeader = body.credentialHeader || 'Authorization'
    next.outputMapping = { ...(parseObject(config.outputMapping) || {}), results: '/results', title: '/title', url: '/url', snippet: '/snippet' }
  }
  return next
}
