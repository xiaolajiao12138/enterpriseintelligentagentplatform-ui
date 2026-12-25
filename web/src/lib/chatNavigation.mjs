/** 聊天入口只消费 USE 目录公开的模型信息，兼容集中元信息与已有平铺投影。 */
export function chatModelMetadata(resource) {
  const metadata = resource?.modelMetadata || resource || {}
  return { provider: metadata.provider || '', model: metadata.model || '', contextWindow: metadata.contextWindow, capabilities: Array.isArray(metadata.capabilities) ? metadata.capabilities : [] }
}

/** 默认聊天只展示已发布且具有 USE 的 CHAT/VISION 模型。 */
export function isChatModel(resource) {
  return resource?.type === 'MODEL' && resource.status === 'PUBLISHED' && resource.publishedVersion > 0
    && resource.actions?.includes('USE') && chatModelMetadata(resource).capabilities.some(capability => ['CHAT', 'VISION'].includes(capability))
}

/** 历史恢复以实际运行入口决定路由；MODEL 始终保留在默认聊天。 */
export function chatLocation(resource, context = {}) {
  /** @type {Record<string, string>} Vue Router 的 query 使用明确索引签名。 */
  const query = {}
  if (context.session) query.session = String(context.session)
  else if (context.run) query.run = String(context.run)
  if (context.debug) query.debug = 'true'
  if (resource.type === 'MODEL' && !context.session && !context.run) query.model = resource.id
  return { path: resource.type === 'MODEL' ? '/workbench' : `/agents/${encodeURIComponent(resource.id)}/chat`, query }
}

/** 最近运行比会话初始 agentId 更准确，兼容默认聊天中切换模型的会话。 */
export function latestSessionRun(runs, sessionId) {
  return runs.filter(run => run.sessionId === sessionId)
    .sort((a, b) => String(b.acceptedAt || b.createdAt || '').localeCompare(String(a.acceptedAt || a.createdAt || '')))[0]
}
