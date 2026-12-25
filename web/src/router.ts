import {createRouter, createWebHistory} from 'vue-router'
import LoginView from './views/LoginView.vue'

/** 页面目录与业务 API 分离，支持直接访问和浏览器前进后退。 */
export const router = createRouter({ history: createWebHistory(), routes: [
  { path: '/', redirect: '/workbench' },
        {path: '/maintenance/login', name: 'maintenance-login', component: LoginView, props: {maintenance: true}},
  { path: '/workbench', component: () => import('./views/WorkbenchView.vue'), meta: { title: '默认聊天', chatMode: 'default', subtitle: '从一个问题开始' } },
  { path: '/agents/:id/chat', component: () => import('./views/WorkbenchView.vue'), meta: { title: '智能体会话', chatMode: 'agent', subtitle: '与选定的智能体协作' } },
  { path: '/shared/chats/:id', component: () => import('./views/SharedChatView.vue'), meta: { title: '共享对话' } },
  { path: '/agents', component: () => import('./views/ResourcesView.vue'), meta: { title: '智能体', resourceType: 'AGENT', subtitle: '配置智能体、能力与协作关系' } },
  { path: '/models', component: () => import('./views/ResourcesView.vue'), meta: { title: '模型供应商', resourceType: 'MODEL', subtitle: '管理厂商、接入协议与模型能力' } },
  // 旧目录深链接保留原查询参数，迁移到对应的独立配置入口。
  ...Object.entries({ AGENT: '/agents', MODEL: '/models', WORKFLOW: '/workflows' }).map(([type, path]) => ({ path: `/resources/${type}`, redirect: (to: import('vue-router').RouteLocation) => ({ path, query: to.query, hash: to.hash }) })),
  { path: '/resources/:type?', component: () => import('./views/ResourcesView.vue'), meta: { title: '资源与应用', subtitle: '从一个想法，到可复用的企业智能能力' } },
  { path: '/knowledge/:id?', component: () => import('./views/KnowledgeView.vue'), meta: { title: '知识库', subtitle: '让可信资料成为团队的共同知识' } },
  { path: '/workflows', component: () => import('./views/ResourcesView.vue'), meta: { title: '工作流', resourceType: 'WORKFLOW', subtitle: '选择工作流，配置节点与运行方式' } },
  { path: '/workflows/:id/canvas', component: () => import('./views/WorkflowView.vue'), meta: { title: '流程画布', workflowCanvas: true, subtitle: '以清晰、可控的流程连接每一步智能协作' } },
  { path: '/schedules', component: () => import('./views/SchedulesView.vue'), meta: { title: '自动化任务', subtitle: '按计划执行，持续关注每一次真实结果' } },
  { path: '/graphs', component: () => import('./views/GraphsView.vue'), meta: { title: '知识图谱', subtitle: '从实体与关系中发现知识的连接' } },
  { path: '/files', component: () => import('./views/FilesView.vue'), meta: { title: '文件与成果', subtitle: '管理上传材料、运行产物和可追溯成果' } },
  { path: '/organization', component: () => import('./views/OrganizationView.vue'), meta: { title: '组织与授权', subtitle: '将合适的资源，分配给合适的人' } },
  { path: '/roles', component: () => import('./views/RolesView.vue'), meta: { title: '平台角色', subtitle: '配置功能资格与逐包资源权限' } },
  { path: '/resource-bundles', component: () => import('./views/ResourceBundlesView.vue'), meta: { title: '资源包与分配', subtitle: '将项目资源组合后统一分配' } },
        {
            path: '/api-keys',
            component: () => import('./views/ApiKeysView.vue'),
            meta: {title: '开放 API Key', subtitle: '管理对接应用的资源绑定与调用身份'}
        },
  { path: '/api-key-audits', component: () => import('./views/ApiKeyAuditsView.vue'), meta: { title: '开放调用审计', subtitle: '追踪接口调用、运行与模型用量' } },
  { path: '/auth-integrations', component: () => import('./views/AuthIntegrationsView.vue'), meta: { title: '认证接入管理', subtitle: '管理业务系统认证与登录来源' } },
  { path: '/operations', component: () => import('./views/OperationsView.vue'), meta: { title: '运行与治理', subtitle: '以真实运行记录衡量效率、用量与风险' } },
  { path: '/personal', component: () => import('./views/PersonalView.vue'), meta: { title: '个人中心', subtitle: '管理你的长期记忆、通知和工作偏好' } },
  { path: '/:pathMatch(.*)*', redirect: '/workbench' },
] })
