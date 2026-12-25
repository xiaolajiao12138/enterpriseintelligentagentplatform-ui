# 深能智能平台 Web

独立 Vue 3 + TypeScript + Vite 应用。浏览器通过同源 `/api` 请求后端，开发代理读取 `NEWPLATFORM_PORT`，默认指向
`127.0.0.1:18080`，与启动脚本保持一致。身份来自服务端 HttpOnly Cookie；当前按真实人员账号或 ID 模拟登录，仅 `star`
为指定本地管理员例外，登录页明确标示尚未接入真实认证。

## 界面与外观

界面沿用原有蓝灰色背景和登录页深蓝底，采用细分隔线和适中的信息密度。页面直接显示中文标题；主色用于主要操作和当前状态，避免用重复宣传标题、大面积彩色卡片或阴影装饰业务内容。

- 默认聊天依次显示问候、最近应用和输入区；已有会话继续使用消息滚动区。会话历史、附件、模型选择、轨迹与详情入口沿用原有交互。
- 智能体不区分主/子角色；“协作智能体”用于选择当前智能体可分派任务的其他智能体，候选沿用使用权限并排除自身。每个智能体独立维护模型、提示词和能力，目录卡片及列表统一展示为“智能体”。旧分类仅保留兼容，编辑器保存统一提交
  `MAIN`。
- 资源目录将名称与用途放在卡片上方，搜索、分类、状态、收藏、列表切换和分页仍按原契约工作。资源自定义头像和图标保留，操作继续按服务端
  `actions` 展示。
- 业务技能的卡片和列表提供“预览文件”和“下载压缩包”，需独立 `VIEW`
  权限。预览沿用“文件与成果”的工具栏和面板样式，左侧显示可展开、收起的目录树，右侧显示带行号的只读原文；默认打开 `SKILL.md`
  ，长行支持横向滚动，行号固定在左侧。空文件、二进制和超过 512 KiB 的文件分别提示。预览窗口下载所打开的包版本，目录直接下载当前已保存的包；ZIP
  保留上传原字节。未导入包时显示空态，下载不可用。接口与验证入口见[业务技能包说明](../docs/API.md#8-业务技能包预览与下载)。
- 登录页输入真实账号或用户 ID，后端查到用户中心唯一有效人员后模拟登录；本地管理员 `star` 登录不调用用户中心。不再提供其他固定模拟账号和模拟身份维护路由。
- 组织页区分“已同步人员”和“用户中心”。部门树由后台默认每页13条根节点，展开才分页读取直属下级，搜索结果显示完整父路径；管理员完整同步与页面按需读取分别处理。常规页面的组织选择统一使用
  `OrganizationPicker` 弹窗，角色/包授权多选、所属组织和筛选单选；确认选择只回填，父表单保存才提交原子批量授权，取消不修改原值。远端找人和翻页回写本次人员，角色、资源包及配额使用
  `PersonPicker`
  分页选人；历史人员/组织名按当前实际引用ID批量查本地，不加载全目录。选择上级公司时前端只传组织ID，后台包含全部有效下级并统一分页；已同步来源仍只覆盖本地已同步人员。接口及单部门规则见[同步方案](../docs/组织与人员对接/组织与人员同步方案.md)。
- 侧栏“企业工作空间”的图标和文字在标签内垂直居中；API Key 卡片的操作栏贴住底部，同排卡片不因说明或资源包数量不同而错位，吊销与删除均使用确认交互。API
  Key 编辑器固定展示“全部业务接口开放”，不再要求选择接口范围；组织人员目录等平台治理入口仍要求真人会话。
- 公共视觉规则位于 `src/enterprise-ui.css`，浅色/深色与浏览器偏好配合 `src/lib/preferences.css`
  。本轮不更改已保存的主题、主辅色、密度或专注设置；移动导航及会话历史继续使用可关闭的抽屉。

视觉与浏览器验证的范围、命令和限制记录在[项目变更记录](../docs/CHANGELOG.md)，受控页面数据不代表真实 IAM、模型或业务服务验收。

## 运行与构建

在 `newplatform/web` 执行：

```bash
npm ci --cache ../.cache/npm --no-audit --no-fund
npm run dev
npm run build
npm run verify:sse
node scripts/verify-interactions.mjs
node scripts/verify-voice.mjs
node scripts/verify-retention.mjs
```

开发端口为 `15173`，`strictPort` 避免静默切换。产物在 `web/dist`；`npm run build` 成功后自动重建 `web/dist.zip`，解压顶层为
`dist/`，其下为 `index.html`、`assets/` 等完整构建内容。构建机需提供系统 `zip`
命令，压缩失败会使构建失败；总构建脚本也沿用这一流程。压缩包属于忽略的构建产物。部署静态站点应将 `/api` 转发到后端，并为非
`/api` 页面配置 history fallback 到 `index.html`。生产网关需要保留 SSE 流式发送、取消与 Cookie 语义。录音需要 HTTPS 或
localhost 以及浏览器麦克风授权。

## 路由与功能

| 路由                  | 页面与可操作功能                                                                                       |
|---------------------|------------------------------------------------------------------------------------------------|
| `/workbench`        | 智能体/流程选择、草稿调试、会话创建/历史/删除、附件上传、SSE 内容/事件、并行人工补充队列、字段/JSON/文本响应、取消、游标重连、成果下载、录音 ASR 与转写确认、TTS 播放 |
| `/resources/:type?` | 九类型资源目录、搜索/筛选/列表、服务端收藏、实用配置表单、绑定依赖、草稿、发布/停用/删除、版本、真实模型/Tool/MCP 调试、Skill 包与固定脚本版本上传            |
| `/knowledge`        | 知识空间创建、文档上传入库、状态/版本/切片、失败重试、原文、重建、检索/重排结果与引用、处理任务                                              |
| `/workflows`        | DAG 节点库、拖拽节点、端口连线、分支条件、输入变量映射、节点参数、完整定义、保存/发布/调试/运行记录                                          |
| `/schedules`        | 单次/间隔/Cron 计划、时区、错过/重叠策略、有界排队、CRUD、启停、立即触发、触发记录与运行跳转                                           |
| `/graphs`           | 图谱创建、实体/关系 CRUD、属性/来源、可视化探索与缩放、关系路径、文本/文档 SSE 抽取、服务端来源解析                                       |
| `/files`            | 上传、搜索、真实文件列表、预览、下载                                                                             |
| `/organization`     | 真实部门树、已同步人员/用户中心分页查人、部门同步与单人刷新、已有资源分配、SELF/SUBTREE、指定人员、单条撤销及有效权限来源                            |
| `/operations`       | 当前可见运行追踪、事件/快照、独立用量账本、计量来源与未知状态、调用/并发/Token 硬配额、审计；管理员五类保留期、真实归档扫描结果及归档元数据                     |
| `/personal`         | 个人资料、显式长期记忆保存/更正/遗忘、站内通知、本人用量、本浏览器主题和密度、历史入口                                                   |

`USE/VIEW/EDIT/PUBLISH/ASSIGN` 五类独立目录合并后去重；依赖随用不会进入独立目录。配置、发布、分配与编辑入口依照服务端 `actions`。USE-only 知识资源可检索，查看原文仍由后端单独校验。凭证保存仅管理员使用 `/api/credentials`，页面只保留凭证引用。前端不模拟后端成功，不凭浏览器状态推断后台完成。

## 验证

- 从仓库根目录执行
  `IDENTITY_BROWSER_EVIDENCE_DIR=evidence/organization-picker-20261104/subtree-13/browser/manual node scripts/verification/identity/verify-browser.mjs`
  ：组织层级、弹窗多选、人员选择与临时登录的合成 API
  浏览器回归；仅启动本任务静态文件服务，不连接业务后端。指定证据目录以保留前次记录。当前结果及未验证项见[同步方案](../docs/组织与人员对接/组织与人员同步方案.md)
  ，不能代替真实用户中心或数据库验收。
- `npm run build`：类型检查、生产打包与生成 `dist.zip`。
- `node scripts/verify-run-trace.mjs`：以合成事件运行实际 AG-UI 适配和轨迹投影，检查回答合并、实时/历史一致及运行、Agent、消息、内容块隔离；不连接业务服务。已验证
  Node.js 23.11.0 的 TypeScript 擦除能力，较旧 Node 版本未验证。
- `npm run verify:sse`：对任意字符/UTF-8 分片、CRLF、多行 data、注释及无终止换行的解析验证。
- `node scripts/verify-interactions.mjs`：按交互 ID 校验并行人工项逐一响应。
- `node scripts/verify-voice.mjs`：校验真实语音消费函数对 ASR 增量/全文、TTS 文件与失败事件的处理。
- `node scripts/verify-retention.mjs`：执行实际 Vue 保留策略方法并加载真实 Vite 配置，核验完整五项保存、显式0、失败结果、元数据刷新及默认/覆盖端口。
- `node scripts/verification/browser/platform-web.mjs`：在 `newplatform` 目录运行，需本地前后端健康。使用 bundled Playwright 和本机 Chrome，对真实页面执行操作，证据写到 `evidence/acceptance/browser`。
- `node scripts/verification/browser/platform-retention.mjs`：在 `newplatform` 目录对真实管理员策略读写、恢复0、归档结果与元数据、普通用户隐藏入口及接口拒绝做定向验收，证据在 `evidence/acceptance/browser/retention`。

保留期的会话、文件、知识、用量、审计五项均为0–36500整数天；0永久保留，正天数到期仅生成归档副本。原文与在线历史不删除、用量及审计继续保留，不释放空间。归档页面仅有元数据，管理员身份不授予其他用户正文访问权；普通用户不展示管理员策略入口。

构建、SSE 日志和前端文件清单位于 `evidence/web`。语音浏览器脚本为 `scripts/verification/browser/platform-voice.mjs`，在平台供应商协议与模型资源就绪后，通过 `VOICE_ASR_RESOURCE_ID`、`VOICE_TTS_RESOURCE_ID`、`VOICE_TTS_VOICE` 指定验收资源；实际执行结果见独立语音证据。

真实语音验收在 `newplatform` 运行：

```bash
VOICE_ASR_RESOURCE_ID="$ASR_RESOURCE_ID" VOICE_TTS_RESOURCE_ID="$TTS_RESOURCE_ID" VOICE_TTS_VOICE=Cherry node scripts/verification/browser/platform-voice.mjs
VOICE_ASR_RESOURCE_ID="$ASR_RESOURCE_ID" node scripts/verification/browser/platform-voice-fixture.mjs
```

第一条通过界面真实合成/播放、上传转写和确认插入，并尝试 Chrome 固定文件假麦。本机固定文件输入实际为静音，因此该录制项失败并保留证据。第二条复用第一条保存的真实 TTS WAV，仅将 `getUserMedia` 输入换为 WebAudio 媒体流夹具，核验 UI 开始/停止、原生 MediaRecorder 有声编码、真实供应商 ASR、编辑确认及插入；先检查录音 RMS 再发送真实请求，不替换业务响应。

本次真实 TTS 播放、上传 ASR 及替代输入夹具录制链路已通过，结果与原始音频在 `evidence/acceptance/browser/voice`，完整命令、退出码和限制见 `evidence/web/交付与验证.md`。输入夹具不代表硬件麦克风、真人语音或环境噪声验收。浏览器检查也不代替真实 IAM、MCP 服务、向量和其他模型的业务集成验收；相关错误按后端结果展示。
