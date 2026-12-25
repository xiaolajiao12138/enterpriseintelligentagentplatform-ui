/** 展示平台维护的角色名称；稳定编码只在缺少名称时回显。 */
export function roleLabel(role: string, names?: Record<string, string>): string { return names?.[role] || role }
