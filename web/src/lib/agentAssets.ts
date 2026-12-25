/** 配置入口使用独立目录，保留资源深链接的精确目标。 */
export function resourceCatalogPath(type: string): string {
  return ({ AGENT: '/agents', MODEL: '/models', WORKFLOW: '/workflows' } as Record<string, string>)[type] || `/resources/${type}`
}
