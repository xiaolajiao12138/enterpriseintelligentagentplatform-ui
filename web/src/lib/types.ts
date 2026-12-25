/** 平台管理接口使用平铺资源；高级配置保留服务端允许的 JSON 属性。 */
export type Json = Record<string, any>
export interface Resource extends Json {
  id: string; type: string; name: string; description?: string; ownerOrgId: string
  status: string; publishedVersion: number; config: Json; bindings: string[]; actions: string[]
}
export interface Actor { userId: string; displayName: string; orgIds: string[]; roles: string[]; capabilities: string[]; platformAdmin: boolean; roleNames: Record<string, string> }

export interface Organization {
    id: string;
    name: string;
    parentId?: string;
    type?: string;
    code?: string;
    companyId?: string;
    companyName?: string
    parentName?: string;
    description?: string;
    fullName?: string;
    state?: string;
    deleted?: boolean;
    enabled?: boolean
    directoryPresent?: boolean;
    syncedAt?: string;
    syncBatch?: string
    hasChildren: boolean;
    path: { id: string; name: string }[]
}

export interface Person {
    id: string;
    name: string;
    orgIds: string[];
    roles: string[];
    roleNames: Record<string, string>;
    enabled: boolean
    userName?: string;
    workNo?: string;
    phone?: string;
    email?: string;
    telPhone?: string;
    sex?: string;
    state?: string
    deleted?: boolean;
    companyIds?: string[];
    companyNames?: string[];
    positionIds?: string[];
    positionNames?: string[]
    profileSyncedAt?: string;
    membershipSyncedAt?: string
}
export interface PlatformRole { id: string; code: string; name: string; description: string; enabled: boolean; systemRole: string; recordVersion: number; capabilities: string[]; bundles: { bundleId: string; bundleName?: string; actions: string[] }[] }

export interface RoleAssignment {
    id: string;
    roleId: string;
    roleName: string;
    subjectType: string;
    subjectId: string;
    subjectName?: string;
    orgScope: string;
    grantedBy: string;
    createdAt: string
}
export const actionLabels: Record<string, string> = { USE: '使用', VIEW: '查看配置', EDIT: '维护编辑', PUBLISH: '发布', ASSIGN: '资源分配' }
export const capabilityLabels: Record<string, string> = { RESOURCE_CREATE: '新建资源', BUNDLE_MANAGE: '管理资源包', AUTHORIZATION_ASSIGN: '分配授权' }
export interface RunEvent {
  eventId: string; runId: string; sessionId?: string; sequence: number; type: string; timestamp: string; payload: Json
}
export const resourceTypes = [
  { value: 'AGENT', label: '智能体', icon: 'Bot' }, { value: 'WORKFLOW', label: '工作流', icon: 'Workflow' },
  { value: 'KNOWLEDGE', label: '知识库', icon: 'Library' }, { value: 'HTTP_REQUEST', label: 'HTTP 请求', icon: 'Globe' }, { value: 'TOOL', label: '查询工具', icon: 'Wrench' },
  { value: 'SCRIPT', label: '固定脚本', icon: 'FileCode2' }, { value: 'SKILL', label: '业务技能', icon: 'Sparkles' },
  { value: 'MCP', label: 'MCP 连接', icon: 'Plug' }, { value: 'MODEL', label: '模型服务', icon: 'Cpu' },
  { value: 'GRAPH', label: '知识图谱', icon: 'Network' },
]
export const typeLabel = (type: string) => resourceTypes.find(item => item.value === type)?.label || type
export const statusLabel = (status?: string) => ({ DRAFT: '草稿', PUBLISHED: '已发布', DISABLED: '已停用', RUNNING: '运行中', QUEUED: '排队中', WAITING: '待补充', WAITING_INPUT: '等待输入', COMPLETED: '已完成', SUCCEEDED: '已完成', FAILED: '失败', CANCELLED: '已取消', INTERRUPTED: '已中断', PENDING: '待处理', PROCESSING: '处理中', READY: '就绪', INDEXED: '已入库', STOPPING: '正在停止' }[status || ''] || status || '—')
export const formatDate = (value?: string) => value ? new Date(value).toLocaleString('zh-CN', { hour12: false }) : '—'
export const shortId = (value?: string) => value?.slice(0, 8) || '—'
export const can = (resource: Resource | undefined, action: string) => !!resource?.actions?.includes(action)
export const listData = (value: any): Json[] => Array.isArray(value) ? value : value?.items || value?.records || []
export const pretty = (value: unknown) => JSON.stringify(value, null, 2)
/** 列表分页接口的统一投影，总数由后端在权限和筛选条件内计算。 */
export interface PageResult<T> { items: T[]; total: number; page: number; pageSize: number; totalPages: number }
