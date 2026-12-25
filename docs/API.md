# 接口与运行契约

本文归纳前后端和业务系统接入必须保持的接口语义，不是完整的自动生成接口字典。字段以当前 Controller、前端类型和 [ApiKeyScopes](../server/src/main/java/com/shenzhenenergy/newplatform/openapi/ApiKeyScopes.java) 为准；新增接口时同时更新本文或对应专题，并在 [变更记录](CHANGELOG.md) 留下记录。

## 1. 入口、身份与错误

- 业务 API 前缀为 `/api`。浏览器通过同源代理请求，既有封装使用 `credentials: same-origin`，不从前端请求正文接收可信用户或角色。
- `GET /api/health`、`GET /api/auth/mode` 提供健康和身份模式信息。`POST /api/auth/login` 用于模拟登录，
  `POST /api/auth/maintenance-login` 用于已配置账号的应急登录。`GET /api/auth/me` 读取当前主体，`POST /api/auth/logout`
  注销当前会话。
- 浏览器会话 Cookie 与真人 Bearer 是既有用户凭证通道。已登录真人可通过 `POST /api/auth/tokens` 签发自身令牌；这不是企业 API Key 的创建接口。
- API Key 必须通过 `Authorization: Bearer <API Key>` 提交。Key 调用按当前状态认证，并受资源绑定包、发布状态和本人数据隔离限制。
- 普通成功响应直接使用领域对象、数组或分页对象，不另造统一成功包装。失败使用真实 HTTP 状态，通常包含 `code`、`message`、`traceId`；Key 认证链还可附带 `requestId`。

典型错误响应如下，仅为协议示例，不代表已发起调用：

```json
{
  "code": "PERMISSION_DENIED",
  "message": "没有执行该操作的权限",
  "traceId": "示例追踪标识"
}
```

不要将 401、403、409、数据库故障或模型异常变成 200 和空列表。错误信息不得包含密码、授权头、主密钥或私人正文。服务端错误入口见 [ApiErrorHandler](../server/src/main/java/com/shenzhenenergy/newplatform/core/ApiErrorHandler.java)。

## 2. 列表与分页

支持分页的列表只要出现 `page` 或 `pageSize` 就进入分页模式；通常默认补齐为第 1 页、每页 20 条，组织目录始终分页且默认每页
13 条。页码从 1 开始，每页 1—100 条，同时校验偏移可表示范围。部分既有接口全省略分页时仍返回数组，不能未经兼容评估就统一改形状。

分页对象字段：

| 字段 | 含义 |
| --- | --- |
| `items` | 当前页数据 |
| `total` | 相同权限和筛选条件下的总条数 |
| `page` / `pageSize` | 当前页码与页大小 |
| `totalPages` | 总页数，无记录时为 0 |

前端使用 `apiPage` 组合筛选参数，保留有效的 `false` 和 `0`。计数与分页应在服务端按相同过滤条件完成，不能全量读取后由浏览器截页。

### 资源与应用目录

「资源与应用」及模型供应商页对 `GET /api/resources`、`GET /api/resources/facets` 和目录链接使用的
`GET /api/resources/{id}` 传入 `excludeInternal=true`。服务端根据固定 ID 排除附件自动化嵌入模型和视觉模型，并按
`KNOWLEDGE_POLICY` 子类型和 `INVESTMENT_PROJECT_V1` 策略代码排除投资项目知识策略。列表、搜索、收藏、总数及筛选候选共用过滤条件，
通过旧链接定位这些资源返回 `404 NOT_FOUND`，管理员也使用此目录范围。

该参数默认值为 `false`。资源包选择继续使用通用授权目录。知识库策略候选通过 `GET /api/knowledge-policies` 查询已发布且当前用户有
`USE` 的策略，附件任务通过服务端资源解析和发布依赖使用这些资源。

### 智能体协作配置

所有智能体同级，前端通过原有资源保存接口的 `explicitBindings` 绑定协作智能体，不新增协作接口。候选查询使用 `type=AGENT`、
`actions=USE` 与 `excludeIds=<当前智能体ID>`，不再发送主/子角色筛选；运行时复用已有绑定发布版本、当前权限及委派工具。各智能体使用自己的模型、提示词和能力。

编辑器不再提供角色选择，保存统一提交历史兼容值 `config.agentRole=MAIN`。后端旧 `agentRole` 字段和筛选参数仍保留兼容，历史
`SUB`
不影响独立使用或被选择协作；本轮无存量数据迁移。配置及验证见[专题说明](智能体配置与能力绑定改造/04-配置变更说明.md#协作智能体2026-11-13)。

### 智能体系统提示词优化

`POST /api/agents/optimize-prompt` 接收 `{ "agent": <当前智能体表单> }`，返回 `{ "systemPrompt": "优化后的提示词" }`
。新建表单要求真人具备 `RESOURCE_CREATE`；已有资源要求该 `AGENT` 的 `EDIT`。所选 `config.modelId` 必须是当前用户可 `USE`
的已发布对话模型，调用按现有模型额度和用量账本计量，模型失败按真实错误返回。

服务端使用表单中尚未保存的名称、说明、维护组织、分类、标签、备用图标、版本说明、系统提示词、回复风格、角色、模型与执行/Schema
配置，以及当前可见的显式绑定资源名称、类型和说明作为优化上下文。绑定资源使用现有权限投影，不发送依赖配置、头像文件 ID
或凭证。结果仅返回编辑器回填，不创建、保存或发布智能体；编辑器仍由用户明确保存。配置超过输入上限、未选择模型或模型输出为空时返回校验或模型输出错误，原提示词保持不变。

## 3. 会话、运行与人工响应

| 接口                                         | 用途与边界                                           |
|--------------------------------------------|-------------------------------------------------|
| `POST /api/sessions`                       | 新建本人会话；请求可包含 `title`、`agentId`                  |
| `GET /api/sessions`                        | 本人会话列表，支持分页及相应筛选                                |
| `GET /api/sessions/{id}`                   | 精确读取本人会话元数据；请求仍按当前 Key 主体校验                     |
| `GET /api/sessions/{id}/messages`          | 读取本人会话消息                                        |
| `DELETE /api/sessions/{id}`                | 删除本人会话并取消尚未结束的执行，不据此删除用量或审计                     |
| `POST /api/sessions/{id}/runs`             | 幂等受理执行并返回 SSE；客户端声明 `Accept: text/event-stream` |
| `GET /api/runs/{id}`                       | 读取本人运行快照及对应事件信息                                 |
| `GET /api/runs/{id}/events?after=sequence` | 观察原 Run 的增量 SSE 事件，不再次启动执行                      |
| `POST /api/runs/{id}/cancel`               | 显式请求协作取消，返回当前真实运行状态                             |
| `POST /api/interactions/{id}/responses`    | 提交人工响应，使用原 Run 继续执行                             |

启动请求示例中的 ID 必须替换为当前主体可用资源，不能复制历史环境中的固定 ID：

```json
{
  "resourceId": "当前已发布且可用的资源ID",
  "input": "请总结本次材料",
  "attachmentIds": [],
  "clientRequestId": "客户端为本次逻辑提交生成的稳定唯一标识",
  "thinkingEnabled": true,
  "debug": false
}
```

`thinkingEnabled` 是每个 Run 的可选布尔值。省略、传 `null` 或传 `true` 时开启深度思考，传 `false` 时关闭。
平台在本轮每次生成式模型调用的请求体顶层发送 `"chat_template_kwargs": {"thinking": true}` 或对应的 `false`
，包括工具执行后继续生成、子智能体和工作流节点。
关闭时省略模型请求中的 `reasoning_effort`。相同 `clientRequestId` 必须沿用原开关值，改值时返回 `409 ACTION_CONFLICT`。

同一逻辑提交重试复用原 `clientRequestId`，下一次独立提交使用新标识。它不是每次网络重试随意变化的随机值。草稿调试有独立权限约束，不能让 Key 通过 `debug=true` 绕过发布。

`GET /api/sessions/{id}/messages` 的 `run.lastSequence` 为服务端已持久化的事件游标。页面可按需通过 Run
事件接口加载思考和工具步骤。已迁入的文件使用 `attachments` 或 `artifacts`，当前主体通过文件接口预览和下载。投资历史中仅有清单的消息可额外返回
`legacyFiles`，含 `id`、`name`、`mimeType` 和 `size`，其中 `id` 标识历史引用。原件迁入前，页面显示文件名和待迁移状态。

人工响应字段为 `response` 和 `clientRequestId`，`response` 可为文本或结构化值。不要误写成新的会话执行请求，也不要用重复提交推进同一交互两次。

## 4. SSE、重连与取消

1. 启动与重连均消费同一事件语义；服务端返回 `text/event-stream`，客户端确认 Content-Type 后再解析。
2. 支持任意字节/字符分片、UTF-8、CRLF、多行 `data` 和注释心跳。网络数据块不等于一帧事件，不能直接按每个 chunk 做 JSON 解析。
3. 保存原 Run ID 和已处理 `sequence`，重连使用 `after` 游标；服务端也支持未指定有效 `after` 时使用 `Last-Event-ID`。不要把业务序列、事件 ID 和正文增量混为一谈。
4. 心跳不表示业务推进或完成。以持久化事件和运行快照决定 UI 状态，避免重复追加历史、推理轨迹或结果。
5. 关闭页面、AbortController 或断开观察只结束连接，不自动取消 Run。只有显式取消请求才表达业务停止意图；已经发生的外部副作用不会自动回滚。
6. 服务重启后的中断与人工等待恢复按 [架构说明](ARCHITECTURE.md) 处理，不自动重放启动请求。

前端共用 [api.ts](../web/src/lib/api.ts) 与 [sse.mjs](../web/src/lib/sse.mjs)。无后端的解析边界检查为 `npm --prefix web run verify:sse`；它不覆盖真实代理、重启、鉴权或模型执行。

## 5. API Key 的资源级授权

API Key 是开放业务接口的独立服务身份。它不再配置或匹配 HTTP method/path 接口范围；调用请求先按当前 Key
状态认证，再由各资源入口校验对应资源是否存在、已发布且可用，并且仍是该 Key 绑定的有效资源包成员。请求数据和会话、文件等私人内容仍按
Key 主体隔离。

- Key 只有绑定资源的 `USE`，不继承创建者、组织或平台管理角色的配置查看、发布、编辑和转授能力；没有资源 ID
  或资源不存在时，接口返回对应的资源/权限错误。
- 资源包成员变化、资源停用、Key 禁用、过期或吊销须影响后续请求，不能把创建 Key 时的快照当永久授权。已删除的包或成员不会继续提供资源使用权。
- API Key 管理仍仅限平台管理员：`POST /api/api-keys/{id}/revoke` 吊销并保留可追踪墓碑，`DELETE /api/api-keys/{id}`
  逻辑删除并从管理列表隐藏；两者都会立即使原 secret 失效，删除不会清除历史审计或关系记录。
- `GET /api/api-keys/scopes` 保留旧路径兼容，但返回空目录；历史 `apiScopes` 字段和关系数据可继续读取/迁移，不参与运行时授权。
- 组织/人员目录、人员刷新、组织同步、用户权限查询和 `GET /api/java-tools` 内部能力目录属于平台治理入口，仅接受真人会话；API
  Key 调用返回 `403 PERMISSION_DENIED`，不影响业务资源接口的资源级校验。
- API 请求审计与模型调用账本是不同记录，可通过 `apiKeyId`、`requestId`、Run 等关联；没有模型调用的请求也可能有接口审计。

更完整的接入业务背景见 [子公司 API 接入说明](工作台与开放平台/03-子公司API接入说明.md)。

## 6. 修改接口时的检查

- 同步 Controller 请求/响应、前端类型和封装、资源级 Key 校验、相关专题说明及验证用例。
- 保留真实 HTTP 错误语义、用户与组织隔离、幂等、分页兼容和 SSE 重连语义。
- 正向请求、未授权、资源停用/撤权、非法参数、重复请求和断流场景都应有相应验证或明确未验证说明。
- 字段、范围、错误码或状态变化写入 [变更记录](CHANGELOG.md)，说明兼容影响，不以“接口还能返回 200”作为验收标准。

## 7. 对话式资源创建（STAR-5 未部署增量）

实现的原始边界见 [实施记录](对话式资源创建/03-实施记录.md)，续办以 [隔离联调](对话式资源创建/07-隔离联调记录.md)
为准。下列是当前源码契约；需要先受控应用005与006，不表示既有业务目标已部署或通过端到端验证。新增路径仍受资源绑定和主体隔离校验。

| 接口 | 契约 |
| --- | --- |
| `POST /api/ag-ui/sessions/{id}/runs` | AG-UI 1.0 RunAgentInput；本人 session，已发布可用 MODEL；只取本次末条 user 文本，附件及类型来自 forwardedProps；客户端不能注入 tools/context/系统历史或 resume |
| `GET /api/ag-ui/runs/{id}/events?after=sequence` | 只观察本人 ASSISTED_CREATION Run，AG-UI 官方事件；`Last-Event-ID` 可补游标，非创建 Run 返回 TRANSPORT_MISMATCH |
| `GET /api/sessions/{id}/requests/{key}` | 先核对原受理键；返回 accepted/businessRunId/executionMode/status/transport，不启动 Run |
| `GET /api/creation-proposals/{id}` | 本人提案及步骤回执；仅当前可编辑阶段附 A2UI messages，终态无授权动作，导航重查当前权限 |
| `POST /api/creation-proposals/{id}/actions` | 当前 interactionId/proposalRevision/proposalHash/clientRequestId/message；message 是 A2UI 0.8 userAction 或 error |
| `POST /api/creation-proposals/{id}/continuations` | action=`continue_remaining`，sourceBusinessRunId/proposalRevision/proposalHash/clientRequestId；显式新 Run、同 P，不能兼任保存确认 |
| `GET /api/schedules/{id}` | 本人计划的安全精确投影，供 `/schedules?schedule=<id>` 定位；不启用/触发 |

启动需要 `protocolVersion="1.0"`、`threadId=本人session`、`runId=原请求键K`、state、messages、空 tools/context；forwardedProps 包含 resourceId、attachmentIds、creationContext（可选 resourceType）及 protocols `{agUi:"1.0",a2ui:"0.8",catalogId:"urn:newplatform:a2ui:resource-creation:0.8:1"}`。不接受其他协议/目录并静默降级。

- AG-UI runId 是 K，不冒充业务 Run B；业务ID/session/sequence/sourceType 放官方 metadata。SSE id 是业务 sequence，不给严格事件增加非法 eventId。创建的原子业务事件映射为一帧；文本/工具/状态走标准事件，其余以有名 CUSTOM（如 `platform.a2ui.v0_8`）承载。
- A2UI 组件目录为 creation-catalog/1：Column、Row、Text、TextField、MultipleChoice、CheckBox、DateTimeInput、Button、FileReference。未知组件/动作拒绝，无脚本执行；标准 dataModelUpdate 只采用固定 0.8 允许的数据绑定层级。
- 只允许 `clarify`、`update_proposal`、`confirm_create`、`cancel_proposal`；确认只保存草稿/显式未启用计划，不授权发布/启用/触发。修改后必须先更新预览，旧修订/hash不能授权新内容。
- 006将持久化人工交互显式区分为 WORKFLOW/CREATION：前者仍由原节点外键约束，后者关联本人提案及正数修订，不能伪造工作流节点。HTTP/SSE继续使用原虚拟 `creation:<proposal>:r<revision>` nodeId，新增关系列不由客户端提供，也不改变确认与归属校验；不能只部署005后运行新Mapper。
- 同一动作键/完整指纹只读返回原受理结果；同键异参、换键旧卡/旧 responses 均拒绝，创建 respond 优先于旧 workflow 分支。Kc 先幂等读取再源 CAS，成功步骤不复制；终态旧卡只读，新 Run 必须新预览/独立 Fn。
- 创建终态只冻结提案、步骤和成功回执，不装配当前身份相关的导航或知识进度；停用用户或 IAM 过期不阻断失败、取消、中断等权威终态落盘。本人读取和新的保存仍执行当前身份/权限校验，不接受旧身份继续授权。
- Run 详情、列表、提案读取及 AG-UI 回放按当前权限重算 `navigation` 和可选的 `currentProcessing`，不重写历史 `status`、`result`、`targetId/documentId/jobId`。有文档回执时，`currentProcessing.availability` 为 `AVAILABLE`（当前状态可读，不代表处理成功）、`DOCUMENT_UNAVAILABLE`（文档不存在、已删除或不属于该知识库）、`JOB_UNAVAILABLE`（当前文档的 job 不存在、已删除或不匹配）、`NOT_VISIBLE`（无 VIEW，不查询文档/job）。后三者附安全 `notice`，界面明确展示；无文档步骤仍返回空对象。非预期存储/身份错误继续返回真实错误，不吞异常假称索引成功。详见 [DEV-RETURN-01](对话式资源创建/05-返修记录.md)。
- 默认聊天在服务端注册 `lookup_chat_resources` 和 `invoke_chat_resource`。按资源名称查询时，列表按当前登录用户的 `USE`
  和发布状态分页。列表和详情返回的 `resourceId` 直接用于详情查询和调用，详情提供可调用资源信息和参数
  Schema。每次调用按当前权限建立目标发布快照，协作智能体沿用既有入口依赖随用。
  Agent 可查找智能体、工具、脚本、MCP、知识库、图谱和 Skill，知识权限策略仅在知识库配置中绑定。类型及工具子类型限制参与目录分页和计数，直接查询或调用已授权的知识权限策略返回
  `POLICY_RESOURCE_ONLY`。
  资源标识不存在或当前用户无法使用时统一返回 `PERMISSION_DENIED`，应按名称重新查询并使用本轮返回的 `resourceId`
  。执行所需正文缺失时返回 `CONTENT_NOT_FOUND`。用户在工作台选择对话模型、从专属入口执行工作流，并在创建预览表单中选择对应的模型或工作流。
- 默认聊天的新请求固定使用 ASSISTED_CREATION，不显示模式选择器、页面意图说明或“仅问答”切换按钮；智能体页保留“让智能体帮我创建”，其他建设页面移除“对话式创建”快捷按钮。结果不明先核对 P/B/steps 或原 K，再决定原键重取。专属应用聊天仍使用 STANDARD；STANDARD 接口及原平台 SSE 继续保留，历史与重连按每个 Run 的持久 executionMode 选 transport。
- 默认聊天的 `propose_http_request_creation` 使用 `{name,description?,ownerOrgId?,config}` 生成 `HTTP_REQUEST` 提案，沿用上述预览和确认动作。提案配置经过只读 HTTP 定义、创建资格和签名权限校验。确认后回执指向 `DRAFT` 资源，`publishedVersion=0`。 [HTTP 能力使用指南](HTTP请求能力设计.md#在默认聊天创建)
- 主要错误：PROTOCOL_INVALID/UNSUPPORTED、ACTION_INVALID/UNSUPPORTED/CONFLICT、PROPOSAL_STALE、CONTINUATION_STALE、RUN_TERMINATED、RUN_NOT_TERMINAL、NO_REMAINING_STEPS、CREATION_INCOMPLETE、RESOURCE_VERSION_CHANGED、CREATION_MODEL_UNSUPPORTED。403/领域校验和当前撤权不被包装成创建成功。

## 8. 业务技能包预览与下载

资源与应用中的业务技能提供包内文件原文预览和 ZIP 下载。下面的 `{id}` 是 `SKILL` 资源 ID；每次请求均独立校验当前 `VIEW` 权限，
`USE`、`EDIT` 或入口依赖随用不授予原文读取权，API Key 也不会因此取得 `VIEW` 原文权限。

| 接口                                                 | 契约                                                                                                                    |
|----------------------------------------------------|-----------------------------------------------------------------------------------------------------------------------|
| `GET /api/skills/{id}/files`                       | 读取当前草稿配置引用的已保存技能包，返回 `{versionId, skillPath, files:[{path,size}]}`；`skillPath` 为登记的 `SKILL.md` 路径，`size` 单位为字节        |
| `GET /api/skills/{id}/file?path=...&versionId=...` | `path` 必填且精确匹配该包文件清单；返回 `{path,size,previewable,content?,reason?}`。有效 UTF-8、无零字节且大小不超过 512 KiB 时返回原文；其余返回不可预览原因，不返回正文 |
| `GET /api/skills/{id}/package?versionId=...`       | 返回 `application/zip` 附件，保留原始上传 ZIP 字节，不重新压缩                                                                           |

`versionId` 是导入形成的技能包 ID，不是资源发布版本号。单文件和 ZIP 接口省略该参数时沿用当前草稿包；显式传入时必须属于同一资源。预览窗口使用文件清单返回的包
ID 固定后续读取和下载，目录按钮直接下载当前已保存的包。本次不提供历史发布版本选择，也不读取未保存的编辑内容。

文件预览按文本显示，不解释 HTML、不执行脚本。二进制和超限文件可下载完整压缩包后查看；空文本单独提示。没有导入包时页面显示空态并禁用下载。包或文件不存在返回
404，无查看权限或跨资源包返回 403，文件大小/摘要或原 ZIP 摘要不一致返回完整性错误（409）。底层内容存储校验失败保留原错误，不伪装成空文件。

前端下载先检查 HTTP 成功状态，再交给浏览器保存；失败继续展示原业务错误和追踪标识，不将错误 JSON 保存为
ZIP。卡片、列表与弹窗入口保持同一权限条件。

定向后端验证命令：`bash scripts/verification/skills/verify-preview.sh`。需要 JDK 21、Python 3，以及已构建的
`server/target/newplatform-server-1.0.0.jar` 和 `server/target/classes`；脚本复用 JAR 中的依赖，重新编译本次
SkillService、CapabilityController 和隔离探针，产物写入 `evidence/skill-preview-20261104/`。它验证真实服务逻辑及
ContentData，使用内存存储和授权替身，不连接数据库、不执行真实 HTTP 或
IAM。当前实际构建与浏览器验证结果见[变更记录](CHANGELOG.md)。

## 9. 真实组织、人员资料与临时登录

`GET /api/auth/mode` 返回 `{mode: "simulated" | "disabled", users: []}`。`prod` profile 默认 `disabled`，公开页提示从业务系统进入，
`POST /api/auth/login` 返回 `503 LOGIN_DISABLED`。外部认证见第 16 节。开发环境的 `simulated` 模式展示临时登录页。
`POST /api/auth/login` 接受 `userName` 或 `userId`
中的一项，并且必须提供非空字符串 `password`。后端精确查询真实人员，以资料中的 `userName + "agent"` 校验临时密码后建立平台会话；使用用户
ID 登录时也按真实用户名计算，密码区分大小写且不去除首尾空格。
唯一例外为用户指定的本地管理员 `star`：两种登录标识均可使用 `star`，本地初始化后同样校验临时密码，不调用用户中心。
缺失、null、空白或非字符串密码返回 `400 VALIDATION_FAILED`；密码不匹配或人员没有可用用户名返回 `401 INVALID_CREDENTIALS`
，不分配角色或签发会话。
其他账号查询失败、查无或歧义仍不签发会话，不能在正文中指定平台角色。临时密码仅在后端校验，不转发至用户中心或持久化；代码保留
TODO，后续替换为正式认证。

### 管理员应急登录

`POST /api/auth/maintenance-login` 接受 JSON 正文中的 `userName` 和 `password`，省略 `userName` 时按 `star` 处理。
模式为 `disabled` 时，服务端使用当前环境中该账号的口令摘要和绑定用户 ID。成功后返回该用户当前身份并设置 1 小时的
`NP_SESSION`，
属性为 `HttpOnly` 和 `SameSite=Lax`，HTTPS 会话额外设置 `Secure`。账号状态和当前有效权限均参与校验。
HTTP 登录仅允许 `local` 环境的回环连接和回环主机名，启用 `prod` 时要求 HTTPS。

未启用返回 `404 NOT_FOUND`，不满足传输条件返回 `403 HTTPS_REQUIRED`，账号未登记或口令不匹配返回 `401 INVALID_CREDENTIALS`。
账号停用或 `star` 的管理员资格撤回时返回 `403`。请求通过 `requestId` 和 `traceId` 关联 `maintenance_login` 日志。
生产页面及配置见[部署指南](DEPLOYMENT.md#生产登录与管理员应急入口)。

### 人员与组织接口

| 接口                                               | 规则                                                                                                                                        |
|--------------------------------------------------|-------------------------------------------------------------------------------------------------------------------------------------------|
| `GET /api/identity/organizations`                | 始终返回分页对象，默认可选范围顶层第1页/每页13；管理员查询全目录根，其他用户查询本人组织及有效下级构成的森林；`parentId` 查询范围内直属下级，`q` 在可选范围内搜索，组合时只搜索该直属层；显式页大小支持1至100                        |
| `GET /api/identity/organizations/lookup?ids=...` | 最多100个所需组织ID本地批量回显；非管理员提交任何范围外ID均返回403，返回组织数组及真实祖先路径，不读取整份目录                                                                              |
| `POST /api/identity/organizations/sync`          | 仅平台管理员执行一次完整部门同步，返回 `batchId/syncedAt/count`                                                                                              |
| `GET /api/identity/users`                        | 默认 `source=local`，在当前身份许可范围内查询已接入人员（含外部认证来源）；支持 `page/pageSize/q/orgId/role/status/enabled`，`orgId` 包含本级及全部有效下级组织人员，管理员无组织筛选时仍可查本地 `star` |
| `GET /api/identity/users?source=userhub`         | 查询并同步上游同一页；默认页 1/20，`q` 配合 `searchBy=displayName/userName/workNo/userId`；后台将 `orgId` 对应的本级及有效下级ID合为 `departmentIds`，一次远端分页查询；不接受本地角色/状态筛选 |
| `POST /api/identity/users/sync`                  | 真人平台管理员触发 UserHub 全员同步，请求无需正文。每页 100 条，完成后返回 `batchId/syncedAt/count/skippedCount/total/pages`。失败页之前已提交的人员可在重跑时继续更新                       |
| `GET /api/identity/users/lookup?ids=...`         | 最多 100 个 ID 的本地批量回显，不联网                                                                                                                   |
| `POST /api/identity/users/{id}/refresh`          | 用户中心来源精确查询并回写；外部来源只校验本地用户及连接器/映射；用户中心查无返回 404 `USERHUB_USER_UNAVAILABLE`，并使该本地人员不可用                                                       |

远端人员查询始终返回标准分页对象，保留上游 `total`
、本页顺序及范围；不把本地已同步人数冒充全员。本地人员列表全省略分页参数时保留数组形状。组织目录已按用户要求改为始终分页，不再保留无参数全量数组；前端与接口须一同升级。上述目录接口需要平台会话；API
Key 不因此取得组织目录或管理权限。

全量人员同步按 UserHub 返回的原始条数翻页。每页可识别的人员整批提交，缺席人员保留原状态。`userId` 和 `id` 均缺失、为 null
或空白的记录
计入 `skippedCount`。本地已删除人员，以及所属部门或祖先已在本地删除的人员也计入该值，并分别返回
`skippedDeletedUserCount` 和 `skippedDeletedDepartmentUserCount`。部门补查成功但所属部门或祖先无法精确匹配的人员计入
`skippedUnavailableDepartmentUserCount`，也包含在 `skippedCount` 中。
`count` 为本次实际提交人数，`total` 为上游记录数。
上游有记录但全批缺 ID，或出现总数变化、分页异常、重复人员 ID 时，返回 `502 USERHUB_INVALID_RESPONSE`。目录 ID 格式错误的消息包含
字段名和原因。操作员可用 `X-Request-Id` 查询已提交页并重跑。
该接口同步等待完成，网关和客户端需允许整个批次的响应时间。

组织可选范围由当前服务端身份计算：平台管理员不受组织范围限制；其他角色统一限于本人有效组织及其有效下级，多组织归属取并集且不重复，没有有效归属返回空目录。范围限制先于数据库分页和计数执行，不能由浏览器传入根组织扩大。
非管理员显式提交范围外 `parentId`、组织回显 ID 或人员查询 `orgId`，返回 `403 PERMISSION_DENIED`；用户中心模式也在远端请求前校验。
人员列表的本地与用户中心两种来源均遵守相同范围：未传 `orgId` 时，非管理员默认查询本人有效组织及全部有效下级的并集；多归属去重，无有效归属返回空结果，用户中心不发起全员查询。传入合法
`orgId` 只会进一步缩小到该组织的有效子树。平台管理员沿用全组织范围。范围在数据库分页、计数或远端分页请求前确定，不能通过省略组织条件绕过。
用户中心请求有部门范围时，每条返回人员必须具有该范围内的单个部门；若包含范围外人员或缺少有效部门，整页返回
`502 USERHUB_INVALID_RESPONSE`，同步前拒绝，不截取部分结果或改写上游 `total`。管理员未筛选组织的查询保留原有可空部门资料语义。
此规则适用于授权、资源维护组织、API Key 及运营组织选择；角色/API Key/配额管理原有的管理员入口限制继续生效。资源创建或显式提交
`ownerOrgId`（包括原值保存）仍需通过后端范围校验；编辑时省略该字段可保留历史维护组织。

人员资料及本人适用的配额记录可能引用可选范围外的组织；组织名称回显被上述范围校验拒绝时，只读列表保留合法记录并回退显示组织ID。该回退不改变选择器错误、可选范围或保存权限，其他接口错误仍正常展示。

组织节点增加 `hasChildren: boolean` 和 `path: {id,name}[]`。前者按有效直属子节点计算，后者为真实祖先到自身的有序路径，不依赖上游可空的
`level/isLeaf/fullName`。展开只请求该父节点的一页下级，叶节点不显示展开按钮；已选择的深层组织按 ID
回显，不预加载整树。失效父节点的下级不自动重挂根节点。

非管理员的目录顶层按其可选森林计算；真实路径中的上级组织仅作位置说明，不由此成为可选项或可查询的父节点。

查人时前端只传单个 `orgId` 和分页参数，后台按真实父子关系计算该组织及全部有效下级。已同步人员在数据库内统一过滤、去重、计数和分页；用户中心模式从本地目录取所需子树ID，使用原协议支持的逗号分隔
`departmentIds` 发起一次分页请求，保留上游总数及本页顺序。无有效子树返回空页，不退回全员查询。目录分页与人员范围分别处理，未在页面展开的下级也纳入查人范围；这不改变授权的
`SELF/SUBTREE` 规则。

直接选人的共用组件在人员来源与搜索框上方提供组织筛选，覆盖角色分配、资源包个人分配和个人配额；运行治理已有外部组织筛选时复用该条件。切换或清除组织会清空原人选并回到第一页。未选组织也只能选择后台许可范围内人员，清除筛选不会扩大权限。既有按
ID 人员回显用于展示已关联记录，不能替代受限候选列表或授权保存时的范围校验。

组织多选使用两个新增接口：`POST /api/role-assignments/batch` 和 `POST /api/resource-bundle-grants/batch`。正文使用
`subjectType: "ORG"`、1至100个唯一字符串 `subjectIds`、`orgScope: "SELF" | "SUBTREE"`，以及对应的 `roleId` 或
`bundleId/actions`；不能同时传单个 `subjectId`。返回 `{items: [...], count}`
，记录顺序对应选择顺序。每个目标均校验有效性、管理与转授范围；任一失败整批回滚。角色重复分配沿用409，资源包保留独立追加来源语义。原个人单选接口不变，多选不会自动选中子孙或改变组织范围。

角色分配记录增加 `subjectName`，从该记录关联的本地人员或组织资料读取；缺少可用名称时返回 `subjectId`
。记录搜索直接使用返回名称，支持首次搜索未浏览页面中的对象，不靠预加载目录补齐名称。该字段仅用于展示，不参与授权判定。

人员继续提供 `id/name/displayName/orgIds/enabled` 以及平台 `roles/capabilities/roleNames/platformAdmin`
；新增账号、工号、联系方式、公司/岗位元资料和同步时间。用户中心 `role*` 字段不用于平台授权。当前单部门：非空 `departmentIds`
替换一个关系，空字符串清空，缺失/null 保留；逗号多部门返回明确契约错误。

新增角色或人员资源包分配，以及后台计划一次新执行，在写事务外刷新目标/执行人员；`star` 只校验本地可用状态，外部认证来源不访问用户中心，校验本地用户与外部来源可用性。按账号或 ID
精确查找/刷新 `star` 同样不联网，按部门筛选不会返回无部门的 `star`；其他远端分页规则不变。上游响应不得占用保留 ID `star`
。普通会话、导航、权限回显、轮询和 SSE 读取本地状态。有效部门同时要求在册、启用、真实同步和未本地删除；已失效主体的未撤销授权仍参加扩权审核。

错误包括缺服务/凭证配置 424、上游数据或 HTTP 失败 502、网络不可用 503、超时 504。错误不含原始人员响应、密钥或
Token。旧模拟身份维护接口和路由已移除。实现与迁移限制见[同步方案](组织与人员对接/组织与人员同步方案.md)。

## 10. 运行治理的组织筛选

运行治理的 `orgId` 表示所选组织及其全部有效下级，适用于 `/api/operations/overview`、`traces`、
`usage-records`、`audit-records`、`mcp-calls` 和 `audit-records.csv`。前端只传单个组织 ID，由后台按当前
`iam_org.parent_id` 递归确定范围；无需展开全部目录。有效组织须同时启用、在册、已有同步时间且未被逻辑删除，
失效分支不向下穿透；起点失效或不存在返回空结果，不回退全员。未传 `orgId` 时沿用原查询范围。

页面先选择组织、再选择用户。人员弹窗对已同步和用户中心两种来源均向既有 `/api/identity/users` 传入相同
`orgId`，候选只覆盖本级及全部有效下级；切换或清除组织会清空原用户条件，避免保留旧组织的人选。未选组织时采用第9节规定的当前身份默认许可范围。

列表、总数、概览汇总、每日趋势、模型排行及 CSV 导出使用相同组织范围，多个组织关系不会重复计数。
用量按调用组织快照、审计按审计组织快照匹配；运行存在有效调用记录时按调用组织快照匹配，仅无有效调用时
使用当前人员组织关系。组织层级以查询时的有效目录为准，不重建历史层级。普通用户仍受本人范围限制，
组织筛选不能扩大读取权限；非管理员提交范围外的 `orgId` 返回 `403 PERMISSION_DENIED`
，不执行列表或聚合查询。返回内容仍是既有元数据投影，普通用户继续受本人主体条件限制。配额与保留策略继续使用各自的管理范围，不受顶部组织筛选控制。

### 操作审计列表、明细和导出

| 接口                                       | 返回及权限                                                                                                                 |
|------------------------------------------|-----------------------------------------------------------------------------------------------------------------------|
| `GET /api/operations/audit-records`      | 保留历史列表字段与可选分页。新增 `summary`，包含操作时的操作者名称、对象、直接分配受众、来源和范围、已知资源数、结果及错误码。                                                  |
| `GET /api/operations/audit-records/{id}` | 复用列表的管理员或本人条件，返回同一行及类型化 `operation` 明细。无权读取和记录缺失均返回 `404 NOT_FOUND`。                                                  |
| `GET /api/operations/audit-records.csv`  | 沿用列表筛选与主体范围。默认投影保留原列与顺序，`includeDetails=true` 时增加操作对象、请求标识、受众、关系、范围、版本、差异、逐包权限和完整成员。嵌套清单作为 JSON 单元格，使用 CSV 转义和公式前缀防护。 |
| `GET /api/operations/audit-integrity`    | 平台管理员可校验在线摘要链与链头的一致性，并查看未纳链的历史事件数量。                                                                                   |

新版 `operation.schemaVersion=1`。对象含类型、完整 ID、当时名称及适用版本。资源配置差异只保存已建模字段名称，
发布事件保存实际冻结的依赖版本。授权明细包含受众、关系 ID、授予来源、组织范围、包内动作、资源与菜单，
角色分配附当时的平台功能资格。仅管理员详情和明细 CSV 包含包或角色配置变化涉及的其他受众
`affectedAudiences`。受众范围与查询组织筛选各自独立，`orgId` 匹配事件操作者的组织快照。

新版结果取 `SUCCEEDED`、`DENIED` 或 `FAILED`。列表和详情保留诊断字段及已有请求和运行标识。
可唯一匹配不可变发布版本的历史发布名称标记 `nameSource=PUBLISHED_VERSION`。历史受众 ID、动作和范围沿用原值，
缺项在页面显示「历史未记录」。审计写入错误使资源或授权操作回滚，接口返回 `503 OPERATION_AUDIT_WRITE_FAILED`。
后续管理操作的结果在各自业务退出后写入，任务受理与持久终态分别记录。动作覆盖见 [变更记录](CHANGELOG.md#实现操作审计历史明细与覆盖)。

### 当前服务日志查询

部署端启用后，使用 `GET` 访问该环境配置的运维路由。请求通过 `X-Internal-Log-Key` 携带专用密钥，响应为 JSON 并设置
`Cache-Control: no-store`
。服务端读取当前实例配置的一个活跃日志文件，过滤后的正文按文件顺序返回。 [部署配置](DEPLOYMENT.md#62-当前服务日志查询)

| 查询参数                             | 规则                                                                                         |
|----------------------------------|--------------------------------------------------------------------------------------------|
| `mode`                           | `tail`（默认）从文件尾向前，`head` 从文件头向后，`range` 按物理行范围，`follow` 用追读游标读取新增内容。                        |
| `limit`                          | 默认 200，范围 1–1000，限制每页命中行数。                                                                 |
| `startLine`、`endLine`            | `range` 必填，从 1 开始，包含区间两端。                                                                  |
| `q`、`exclude`                    | 字面包含或排除。各可重复最多 5 次。默认所有 `q` 均须命中，`match=any` 表示任一命中。任一排除词命中即排除。可用 `ignoreCase=true` 忽略大小写。 |
| `since`、`until`、`level`、`logger` | 识别 Spring Boot 日志头。时间使用带偏移的 ISO 8601，包含起点和排除终点。重复 `level` 取并集，`logger` 匹配日志器名称片段。          |
| `requestId`、`traceId`、`taskId`   | 按日志行内对应标识的值匹配。                                                                             |
| `before`、`after`                 | 命中前后物理行，各 0–20。同页重叠的上下文合并。                                                                 |
| `format`                         | 默认 `lines`，`count` 只统计当前扫描窗口并省略 `lines`，按分页累计得到整个查询范围的计数。计数使用扫描预算推进。                       |
| `cursor`                         | 普通分页传上页的 `nextCursor`，追读传 `tail` 或上一轮 `follow` 返回的 `followCursor`。保持原筛选条件。                 |

响应包含 `instanceId`、`matchedCount`、`hasMore`。行模式下 `lines` 的每项有 `text`、`matched`、`truncated`。
每次最多扫描 8 MiB，响应最多 1 MiB。遇到对应预算会返回 `limitedBy=SCAN_BYTES` 或 `RESPONSE_BYTES`。
`hasMore=true` 表示仍有扫描范围，当前页可零命中。普通游标固定初始文件长度，追读只返回新增的已换行内容。
到达扫描边界时，续查游标可补回尚未读取的上下文。单行超过 64 KiB 时以占位行标记截断。
文件按已知凭据格式脱敏后再筛选和计数。

| HTTP 状态 | 条件                                                 |
|---------|----------------------------------------------------|
| 400     | `LOG_QUERY_INVALID`。字段、格式、游标签名、模式或筛选条件不符。          |
| 401     | `LOG_QUERY_KEY_INVALID`。专用密钥缺失、不匹配或重复。             |
| 404     | 接口关闭或启动配置未通过校验。                                    |
| 409     | `LOG_CURSOR_STALE`。文件替换、检测到截短、游标过期或实例变化。以当前文件重新查询。 |
| 429     | `LOG_QUERY_BUSY`。当前实例的四个读取名额已满。                    |
| 500     | `LOG_QUERY_FAILED`。查询遇到未预期的应用故障。                   |
| 503     | `LOG_SOURCE_UNAVAILABLE`。当前日志文件不可读。                |

## 11. 平台管理员角色定义保护

角色维护接口继续仅允许当前有效平台管理员调用，身份来自服务端 `systemRole=PLATFORM_ADMIN`
，不按名称或编码判定。管理员的完整治理与资源权限无需通过额外资格、资源包或菜单绑定授予；账号认证、资源和依赖状态、私人数据归属以及
API Key 绑定资源、资源状态和主体隔离仍按现行规则校验。

| 接口                                                              | 契约                                                                            |
|-----------------------------------------------------------------|-------------------------------------------------------------------------------|
| `GET /api/roles`                                                | 沿用角色读取响应；`systemRole` 标识系统角色，无新增只读字段                                          |
| `POST /api/roles`                                               | 沿用普通角色创建；请求提交 `systemRole/platformAdmin` 仍为非法输入                               |
| `PUT /api/roles/{id}`                                           | 目标为系统管理员角色时，在任何定义写入之前返回 `409 SYSTEM_ROLE_IMMUTABLE`；原值保存、名称/说明/启停、资格或包绑定更新均拒绝 |
| `POST /api/role-assignments`、`POST /api/role-assignments/batch` | 沿用成员分配、目标可用性、组织范围、重复及事务语义；不因角色定义只读而拒绝                                         |
| `DELETE /api/role-assignments/{id}`                             | 沿用成员撤销；撤销分配不等于删除系统角色定义                                                        |

不可变错误的 `message` 为“平台管理员为系统预置角色，不可编辑”；错误不会修改角色行版本、资格/包/动作关系，也不会产生角色保存成功审计。普通角色的
`VERSION_CONFLICT`、非法参数和非管理员调用的 `403 PERMISSION_DENIED` 保持原语义。当前没有角色定义删除接口。

前端按响应中的系统标记将管理员卡片呈现为只读，保留分配、查看分配入口；旧客户端仍由后端拒绝更新。已有管理员角色不因启动被重置或修复，管理员成员撤销后也不自动重授；无需新增
Schema 或配置。具体覆盖与未验证项见[实施记录](组织与授权重构/04-管理员保护实施与验证记录.md)。

## 12. 资源包已清理成员与有效转授

资源包保留原成员关联供追溯，不在读取、分配或删除资源时批量改写历史包。`GET /api/resource-bundles` 的旧数组和分页 `items`
均返回：

| 字段                       | 含义                                             |
|--------------------------|------------------------------------------------|
| `resourceIds`            | 原声明成员，包括已删除资源的历史 ID；含义保持兼容                     |
| `unavailableResourceIds` | 后端确认资源身份为 `DELETED` 的成员 ID，不根据当前账号是否可见推断删除     |
| `cleanedResources`       | 新增的安全历史元数据数组，每项仅 `id`、`name`、`type`，不含配置、凭证或正文 |
| `menuIds`                | 当前有效菜单成员，沿用既有契约                                |

页面显示有效资源数及“已清理”数量，已清理行保留名称并灰显，不参与授权动作交集。有效但未返回、权限不足或停用的成员不能被当作已删除成员忽略。编辑时仍可保留历史关联；显式移除成员沿用原保存与版本冲突规则。

`POST /api/resource-bundle-grants`、`POST /api/resource-bundle-grants/batch`、角色新增转授及 Key
新增绑定/扩大受众均从数据库重新读取有效成员，再沿用平台功能资格、目标管理范围、资源动作及发布依赖校验。普通分配员的数组、分页列表和总数采用同一规则：混合包及纯菜单包可在原资格范围内管理，有效成员仍必须全部具有
`ASSIGN`；真正空包仅由管理员或创建者维护。

- 清理后只剩菜单：仅可用 `USE` 分配菜单访问，其他动作返回 `400 VALIDATION_FAILED`。
- 无有效资源和菜单：不能新增转授，返回 `409 RESOURCE_BUNDLE_EMPTY`，提示“资源包暂无有效内容”。
- 有效智能体等资源仍绑定已删除或不存在的依赖：依赖构图返回 `409 DEPENDENCY_UNAVAILABLE`，提示具体依赖 ID；资源入口本身不存在仍为
  `404 NOT_FOUND`。不因资源包清理而修改发布快照或忽略实际依赖。

以上为当前源码契约，不代表既有服务已部署。没有新增
DDL、依赖或配置，原权限来源和私人内容隔离保持不变；专项入口及当次证据见[资源包说明](资源包菜单权限/README.md#当前规则2026-11-05)
和[变更记录](CHANGELOG.md)。

## 13. 知识库分块策略

普通登录用户可以直接创建自己的 `KNOWLEDGE` 草稿，`POST /api/resources` 及对话式创建的 `CREATE_RESOURCE` 预检在资源类型为
`KNOWLEDGE` 时不再要求平台功能资格 `RESOURCE_CREATE`；创建人自动成为资源所有者，后续编辑、发布和文档操作仍按资源动作权限校验。
`MODEL`、`TOOL`、`AGENT` 等其他资源继续要求 `RESOURCE_CREATE`，API Key 也不能借此创建资源。知识库的维护组织、依赖 `USE`
、明文凭证拒绝、
策略资源 `USE` 与项目权限校验保持不变；未配置业务策略的普通知识库继续使用平台默认权限范围。

知识库资源创建/编辑沿用现有资源接口，`config.chunkStrategy` 允许 `GENERAL`、`RECURSIVE`、`HEADING`、`PARENT_CHILD`。省略、
`null` 或空白策略保持General；新建表单显式选择递归，不改变API历史默认。未知策略或非法数字返回 `400 VALIDATION_FAILED`
，不静默改成其他策略。父子模式复用 `chunkSize`、`chunkOverlap` 作为子块参数；新增 `parentChunkSize`
默认4000，为64～16000的整数且须大于子块长度。省略或null按默认解释，旧配置不自动补写。

`chunkSize` 为 64～16000 的整数字符长度，缺省 1000；`chunkOverlap` 缺省 150，固定长度/递归要求非负且小于长度。章节模式实际重叠为
0，保留的显式参数要求 0～15999 的整数，不受当前长度限制。长度和重叠使用数字，不接受小数或字符串数字。

每代 `indexSettings` 保存实际 `chunkStrategy`，章节模式记录有效 `chunkOverlap=0`，父子模式额外冻结 `parentChunkSize`
；旧快照缺省仍按General比较。统计的 `indexMismatchCount`/`rebuildRequired`
包括策略及有效父长度变化；保存配置不会自动重建已有文档。草稿、冻结发布、权限和任务代次切换规则沿用既有边界。详细格式及008、010部署要求见[知识库分块策略](知识库分块策略.md)。

父子索引只有子块参与Embedding/向量召回，命中后返回同一有效文档、来源版本和代次内的父块。检索项
`id/text/page/location/source` 均属于父块，`chunkRole=PARENT`
；同父多个子命中取最高召回分并在重排前去重，重排输入为父块正文，最终topK是父块上限。关键词回退遵循相同规则，无有效父块时不回退输出子块。普通旧索引保持原响应。切片查看可返回
`chunkRole=PARENT/CHILD` 和子块的 `parentChunkId`；旧行缺少角色字段。`chunkCount` 按全部持久化父子行计数，统计
`vectorCount` 及 `vectorCoverage` 只按可向量化的普通块和子块计算；已有文档须重建后才应用新策略。

`GET /api/knowledge-spaces/{id}/statistics` 在通过空间访问校验后，用两条 SQL 分别读取文档与活动索引代际的元数据、按文档和代际聚合有效切片。
向量覆盖率的分母包括子块、普通切片和角色为空的历史切片。文档重建期间按活动索引和已有历史快照匹配代际。

知识入库的解析规则、异步阶段及失败重试见[知识文档解析](知识文档解析.md)。`GET /api/jobs` 可出现新的解析阶段，仍不返回内部
`details`；外部 Docling 任务标识由内部任务选项和安全日志关联。
`POST /api/knowledge-spaces/{id}/documents/{documentId}/retry` 和既有任务重试入口在有未完成 Docling 任务时续查原任务；提交未确认且缺少
taskId 时返回 `409 DOCLING_SUBMISSION_UNKNOWN`，不盲目重发。

### 删除知识库

在知识库卡片的「更多操作」中选择「删除知识库」，确认后调用 `DELETE /api/resources/{id}`。普通登录用户只能删除 `ownerId`
为本人的知识库，平台管理员可以删除任意知识库。资源包授予的 `EDIT` 可用于编辑，但不能用于删除他人的知识库。无删除资格时返回
`403 PERMISSION_DENIED`。能力目录卡片的删除入口也按这一条件显示。

成功返回 `{"deleted":true}`。删除把 `asset_resource.status_cd` 标记为 `DELETED`，后续目录查询和检索会排除该资源。操作与
`RESOURCE_DELETED`
审计在同一事务提交，保留历史版本、文档、原件及向量索引。

## 14. 知识库默认与自定义向量连接

知识库资源配置新增 `vectorMode`（`DEFAULT` / `CUSTOM`）、`vectorType`（`QDRANT` / `MILVUS` / `WEAVIATE` / `PGVECTOR` /
`ELASTICSEARCH`）、`vectorUrl` 和 `vectorCredentialRef`。新建表单默认 `DEFAULT`；API省略/null/空白模式亦使用默认，旧配置不自动补写。默认类型、地址及凭证从
`platform.knowledge.vector` 读取，自定义字段不覆盖默认模式。HTTP类型要求合法HTTP(S)
地址，无内嵌凭证、查询参数和片段；密钥可空或知识专用接口生成的绑定类型/地址引用（不接受任意全局DB引用）。PG使用
`postgresql://主机:端口/数据库` 或带 `jdbc:` 前缀的等价地址，只允许可选的 `sslmode`
参数，禁止内嵌账号密码和片段，且自定义资源必须先保存数据库账户取得专用凭证引用。非字符串、未知值及配置中的明文密码/密钥返回
`400 VALIDATION_FAILED`。

`POST /api/knowledge-vector-credentials` 只供知识库维护者保存自定义连接密钥：请求为
`{ "resourceId": "已有知识库ID，新建省略", "vectorType": "QDRANT", "vectorUrl": "https://vector.example.com", "value": "密钥原文" }`
，响应仅 `{ "credentialRef": "DB:knowledge.vector.<目标摘要>.<UUID>" }`。新建自定义连接密钥仍需 `RESOURCE_CREATE`
（普通知识库使用默认向量连接时无需调用此接口），编辑需目标KNOWLEDGE的
`EDIT`，API
Key拒绝；服务端生成随机新名称，不允许指定名称、覆盖或列举全局凭证。密钥不能为空、最长16384字符，沿用独立加密表及主密钥，使用专用AAD和类型/地址绑定，通用凭证解析器不能跨用途解开该密文。连接目标变化需重新保存密钥。

`PGVECTOR` 的 `value` 为仅含 `username`、`password`
两个字符串字段的JSON字符串：用户名必填，密码可空；整个账户作为同一凭证加密保存，客户端不把账户写入资源配置或保存事件。两种PG地址写法、主机大小写和默认5432端口等价，
`sslmode` 参与目标绑定。`ELASTICSEARCH` 的 `value` 是已编码的API Key，发往ES时使用 `Authorization: ApiKey …`。

索引 `indexConfig` 新增实际 `vectorType`，旧无类型快照按Qdrant；地址和引用仍用历史字段名 `qdrantUrl` /
`qdrantCredentialRef`。检索和统计按类型加地址判定 `INDEX_REBUILD_REQUIRED`
；仅轮换凭证不要求重建。配置文件明文密钥不进入快照，使用受服务端限制的标识；默认DB引用在新快照编码为
`CONFIG:knowledge.vector:DB:<名称>`
，客户端不能伪造这些标识作为自定义凭证，新代的裸全局DB引用亦被运行时拒绝。旧索引清理按冻结连接执行，文件密钥对应地址变更后明确拒绝向旧服务发送新密钥。部署前需应用009；完整字段、协议和兼容说明见[向量连接](知识库向量连接.md)。

## 15. 项目知识库策略与资源门控

平台管理员可用 `POST /api/knowledge-attachment-migrations` 重建国外投资项目、投资全局及金属附件。接口返回目标库、来源文件和异步索引任务回执。默认重跑复用已登记原件。创建
Run 时可附 `projectId`
，服务端在已授权、已绑定的知识库中确定唯一的项目库。参数、完整示例及资源包验收见[附件重建实施记录](业务知识权限/05-附件重建实施与试跑记录.md)。

平台还维护两项固定的系统计划：`system-investment-attachments` 与 `system-metal-attachments`，目标类型为 `HTTP`，每天
01:00（`Asia/Shanghai`）触发。真人平台管理员可在计划列表查看并手动触发；这些计划不可通过客户端编辑、启停或删除，非管理员不能查看或触发。现有
`RUN`
计划及历史触发记录继续兼容。内部请求由服务端固定映射到附件重建动作，使用绑定本次计划和触发的短时票据；客户端不传目标
URL，也不能借此调用任意 HTTP 地址。

投资附件计划的手动触发使用发起人的当前平台管理员身份和 GIMS 项目权限。同一发起人的 `clientRequestId` 用于重放去重。首次创建的目标库由
发起人所有，已登记项目继续使用原库及原所有者。凌晨由平台本地管理员执行资源维护，并以 `v_liyu` 的 GIMS 权限限定项目范围。索引任务开始时复核
同一 GIMS 账号的权限。

自动模式处理新附件、可靠版本标记变化和明确撤回；稳定来源 ID
与相同显式版本标记下仅下载地址轮换时，更新来源地址并复用原回执，不下载内容。已有完整回执（含历史失败、中断及在运行任务）跳过，不重试或修复向量。上游无可靠版本字段时，同路径静默内容变化无法自动发现；失败修复及显式索引重建仍由管理员调用原迁移接口。MIMS
使用持久游标；新入库任务终态写入触发摘要。完整边界及验证记录见[附件重建实施记录](业务知识权限/05-附件重建实施与试跑记录.md#4-系统自动化试点)。

两项固定计划不要求调用方填写 Embedding 或视觉模型资源
ID，也不按唯一匹配已有模型资源来决定模型。服务端依据运行配置创建或复用真实模型资源，并将其作为发布依赖；模型调用继续经过现有权限与计量链。手动调用附件迁移接口时，省略模型
ID 也从同一文件配置读取；显式传入旧模型 ID 的请求保留兼容行为。投资项目策略属于业务规则，项目附件任务使用既有
`INVESTMENT_PROJECT_V1` 策略；若环境内存在多个匹配策略，可通过配置中的 `policy-resource-id`
明确选择。具体配置见[部署指南](DEPLOYMENT.md#33-模型向量服务与凭证)
和[附件重建实施记录](业务知识权限/05-附件重建实施与试跑记录.md#模型连接配置与重建边界)。

项目知识库策略沿用资源目录的 `TOOL` 类型，固定子类型为 `config.kind=KNOWLEDGE_POLICY`
。策略协议和策略代码只在服务端实现；策略资源只能由平台管理员创建、编辑、发布、停用或删除，普通工具、Agent 和模型不能调用它。

知识库创建页使用以下两个接口取得候选。两者都使用当前登录主体，不能通过请求参数指定其他用户：

| 接口                                                           | 行为                                                                                 |
|--------------------------------------------------------------|------------------------------------------------------------------------------------|
| `GET /api/knowledge-policies`                                | 仅返回当前主体具有 `USE`、资源状态为 `PUBLISHED` 的策略资源安全投影；没有资源时返回空数组                             |
| `GET /api/knowledge-policies/projects?policyResourceId={id}` | 先校验该策略资源存在、已发布、类型为 `KNOWLEDGE_POLICY` 且当前主体有 `USE`，再通过统一 GIMS 客户端查询当前主体可绑定的项目编号和名称 |

项目候选接口保留 `projectIds` 兼容字段，同时返回 `projects` 展示选项；保存时只提交 `projectId` 项目编号：

```json
{
  "projectIds": ["ISE0000001202600006"],
  "projects": [{"code": "ISE0000001202600006", "name": "示例项目"}],
  "evaluatedAt": "2026-11-10T11:00:00Z"
}
```

知识策略路径的 GIMS 出站由 `AgentExternalApiClient` 负责。该客户端保留旧客户端已对接的全部公共方法和 DTO，统一发送 `ak`、`timestamp`、
`signature`，签名为 `MD5(ak+sk+timestamp)`；`ak/sk` 从服务端配置的 `agent.external-api.ak`、`agent.external-api.sk` 读取，也支持
`EXTERNAL_API_AK`、`EXTERNAL_API_SK` 环境变量回退，`sk` 不进入请求体、请求头或日志。当前知识策略使用其中的
`getPermissionLogic` 与 `getProjectCodeAll`，其他方法供后续业务接入复用。独立 HTTP 能力复用此客户端的精确同源校验及签名生成，不限制业务接口路径，再由 `HttpRequestService` 发送，见 [专用接口](#17-独立-http-请求能力)。

知识库资源的配置字段如下：

```json
{
  "policyResourceId": "已发布策略资源ID",
  "policyType": "INVESTMENT_PROJECT_V1",
  "projectId": "ISE0000001202600006"
}
```

提交创建时，后台再次验证策略资源和项目权限后才写入。知识库创建完成后，编辑接口不接受策略或项目归属变更；即使请求伪造字段，服务端也恢复历史值并拒绝修改。未配置策略的历史知识库继续走原平台
`USE` 门禁。

策略资源不存在、未发布、停用、类型不匹配或当前主体没有 `USE` 时，返回 `403 PERMISSION_DENIED`、`409 RESOURCE_NOT_PUBLISHED`
或相应校验错误；投资权限接口失败、超时或返回格式错误时拒绝受保护操作，不降级为全库检索。策略资源字段不作为模型工具参数，Run
内部只保存类型化的项目授权快照。

本节描述当前工作区首期实现，`db/011_knowledge_project_policy.sql` 仍需在核对目标库和既有增量后由获授权操作者执行；真实投资平台、数据库、部署和重启尚未在本轮联调。


## 16. 统一外部票据认证与管理员配置

`GET|POST /auth/ticket/{entryCode}` 是浏览器真人认证入口。`entryCode` 选择持久化入口及连接器，不接受浏览器指定校验地址、服务凭证、用户、组织或角色。只从配置的 QUERY/HEADER/COOKIE/FORM/JSON 位置和字段名提取一份票据；FORM/JSON 须 POST。重复参数不接受，不从其他位置兜底，票据最多8192字符；JSON正文最多16KiB。

已有有效平台 Cookie 时沿用原身份并记录 REUSED。建立新会话时，平台按 `connector.code` 调用同名
`BusinessAuthAdapter`，由业务代码组装请求和转换响应。标准票据校验结果须包含有效用户、时间和完整组织链。外部认证通过即可建立本地
AUTH_CONNECTOR 用户，无需用户中心查询；本地停用和撤权仍生效。

投资管理系统的同源会话入口使用 `HEADER`，字段名为 `Cookie`。当投资连接器的校验地址以
`/rest/getTokenCode` 结尾时，平台去掉 `NP_SESSION` 后携带浏览器 Cookie 和 GIMS 服务签名调用投资接口的 GET。投资响应以
`loginName` 标识用户，
并提供从当前组织到根的组织链。平台每次建立新会话时实时核验投资 Cookie，标准票据继续按摘要单次消费。

跳转入口成功响应为 `303 See Other`，`Location` 为白名单内的站内路径，新会话 Cookie 为8小时
HttpOnly/Secure/SameSite=Lax。响应包含 no-store/no-referrer。`target` 只允许安全站内页面路径，省略用默认值，不允许带查询参数。

投资助手在当前页通过 `POST /auth/ticket/investment/exchange` 兑换平台会话。浏览器通过同源请求发送投资 Cookie。固定的
`investment` 入口须启用，连接投资 Cookie 查人协议并配置 `HEADER` / `Cookie`。平台每次校验当前投资 Cookie，通过后返回空正文
`204 No Content`，用同一组安全属性设置 `NP_SESSION`，响应附带 no-store/no-referrer。已有平台会话时仍按当前投资账号兑换。部署在
`/agentPlatform` 时，前端请求 `/agentPlatform/auth/ticket/investment/exchange`，成功后可通过
`GET /agentPlatform/api/auth/me` 确认身份。 [投资助手接入计划](认证与单点登录/06-投资助手接入与会话迁移计划.md)

失败使用统一 JSON
错误，常见包括入口不存在404、入口停用403、票据缺失/无效/重放401、上游失败或响应/组织链非法502、根绑定不可用409/403、兑换入口协议不匹配或配置版本变化409。新会话只在校验成功并提交后签发。认证入口仅供真人登录，管理接口另要求真人平台管理员。

| 管理接口                                              | 契约                                                             |
|---------------------------------------------------|----------------------------------------------------------------|
| `GET /api/admin/auth/metadata`                    | 有效 `businessSystems`（id/name/configured及行元数据）与协议名称，无前台业务标识新增接口 |
| `GET /api/admin/auth/root-organizations`          | page/pageSize/q，默认13条；数据库分页与搜索始终只返回有效顶级组织的id/name；不展开下级        |
| `GET /api/admin/auth/connectors`                  | page/pageSize/q，数据库分页                                          |
| `PUT /api/admin/auth/connectors/{id}`             | id必须是已登记业务，一业务一配置；启用须有代码实现；更新携带version，重复/冲突409                |
| `GET /api/admin/auth/entries`                     | page/pageSize/connectorId，数据库分页                                |
| `PUT /api/admin/auth/entries/{id}`                | 创建/完整更新，更新携带 version；既有入口不能改绑连接器                               |
| `GET /api/admin/auth/login-events`                | page/pageSize/connectorId/outcome；SUCCESS/FAILED/REUSED        |
| `GET /api/admin/auth/config-events`               | page/pageSize；返回操作人及 before/after 配置                           |
| `POST /api/admin/auth/investment/identities/bind` | 按经核对的投资登录名批量预绑定平台人员。真人平台管理员权限，要求启用投资 Cookie 查人协议               |

投资账号预绑定请求含 `bindings`，每批 1 至 100 条，登录名须唯一且保持实际投资登录名的大小写。通常按登录名唯一精确匹配已同步的
UserHub 账号。同名结果有多条时，可提供核对后的 `userHubUserId` 确定归属，所选人员的 UserHub 账号仍需与投资登录名精确一致。示例请求如下。

```json
{
  "bindings": [
    { "investmentLoginName": "employee-a" },
    { "investmentLoginName": "employee-b", "userHubUserId": "verified-userhub-id" }
  ]
}
```

响应包含 `boundCount`、`alreadyBoundCount`、`skippedCount` 和 `items`，每项返回 `investmentLoginName`、`platformUserId` 和
`outcome`。本批可写入的映射通过一个事务提交。未匹配项的 `platformUserId` 可以为空。

| outcome                                    | 含义                                |
|--------------------------------------------|-----------------------------------|
| `BOUND`                                    | 本次新建绑定                            |
| `ALREADY_BOUND`                            | 有可用的既有绑定，沿用原平台用户                  |
| `USER_NOT_FOUND` / `USER_AMBIGUOUS`        | 用户中心匹配无结果或命中多个账号                  |
| `USER_UNAVAILABLE` / `BINDING_UNAVAILABLE` | 平台用户、主体或既有绑定不可用                   |
| `OWNER_CONFLICT`                           | 指定的 ID 与已有绑定冲突，或同一投资连接器内多账号指向同一主体 |

预绑定后，投资用户下次通过有效 Cookie 兑换，会沿用绑定的 `platformUserId` 并记录首次登录。批量绑定与历史导入的执行顺序见
[投资助手迁移步骤](认证与单点登录/06-投资助手接入与会话迁移计划.md#导入前同步人员并预绑定投资账号)。

连接器只接受 `name/enabled/verifyUrl/timeoutSeconds/organizationBindingMode/rootOrgId` 等有效配置与版本元数据；组织模式省略默认
`NEW_ROOT`，绑定已有组织只接受有效顶级组织。旧
`httpMethod/serviceAuth/credentialRef/authHeader/authPrefix/adapterType/requestLocation/ticketField/requestFields/responseMapping/boundExternalOrgId`
字段提交返回400，不提供前台服务鉴权或字段映射。业务未登记返回400；缺少代码启用/登录返回503 `AUTH_ADAPTER_UNAVAILABLE`
。配置停用仍占用业务标识。

外部根不再手填，首次有效响应自动建立根映射；后续变更根拒绝。已有映射后不允许直接改组织绑定。详细配置和兼容边界见[当前接入规范](认证与单点登录/05-业务适配器与接入规范.md)
；标准入参、返参和组织路径见[对接协议](认证与单点登录/02-外部认证与组织链对接协议.md)
。部署需013→014；预绑定仅增加可用归属，已建立的绑定保留原平台主体。该认证入口的GIMS签名仅合成HTTP验证，真实投资票据校验接口尚未联调。独立HTTP能力的权限查询验证见 [使用指南](HTTP请求能力设计.md#6-部署排障与验证边界)。

## 17. 独立 HTTP 请求能力

`HTTP_REQUEST` 复用 `/api/resources` 的目录、草稿、发布、版本及动作权限。目录可用 `type=HTTP_REQUEST`；引用工具可用
`type=TOOL&toolKind=HTTP_REQUEST` 筛选。仅 USE 的普通资源 DTO 隐藏配置，安全合同通过下列专用接口取得。配置字段、请求映射和合成示例见 [使用指南](HTTP请求能力设计.md)。

以下专用接口均要求真人身份。API Key 使用已授权工具的原执行入口，不直接调用这些管理及诊断接口；GIMS 签名模式另限真人平台管理员。

GIMS 签名支持四种只读请求方式，出站使用所配置的 `method`。目标协议、域名和有效端口须与部署的 GIMS 地址一致，接口路径可更换；目标源仍须在部署允许列表内，Query 由 `parameterMapping` 生成。 [GIMS 签名配置](HTTP请求能力设计.md#3-鉴权与独立凭证)

| 接口 | 权限及契约 |
| --- | --- |
| `GET /api/http-requests/{id}/contract` | 当前 USE、资源可用且已发布；返回 `resourceId/publishedVersion/inputSchema/outputSchema`。可选 `publishedVersion=1` 读取指定正整数版本的安全契约；省略使用当前发布版，仍核验当前资源状态及 USE。 |
| `POST /api/http-requests/{id}/preview` | EDIT 及草稿依赖门禁；请求 `{ "arguments": { ... } }`，读取已保存草稿，返回 `method/url/headers/bodyEncoding`，凭证头值为 `[REDACTED]`；不发送业务请求。 |
| `POST /api/http-requests/{id}/test` | EDIT 及草稿依赖门禁；同一参数对象，完整校验已保存草稿后实际发送一次查询。 |
| `POST /api/http-requests/{id}/invoke` | 当前 USE 及当前发布快照；同一参数对象，实际发送一次查询。无任意 URL 或配置覆盖参数。 |
| `PUT /api/http-requests/{id}/credentials` | EDIT 及草稿依赖门禁；草稿须为 `authMode=HEADERS` 且地址获准；接收 `headers` 对象，1 至 16 个非空合法凭证头，整组替换该资源及地址绑定的凭证，仅返回 `{ "configured": true }`。 |

生产投资工具的 `Authorization` 由平台出站时按当前执行身份生成，绑定具体工具并在 60 秒内有效。网关使用
`POST /api/auth/investment-tools/verify` 核验，提交 `Authorization: Bearer …` 及请求体 `{"toolName":"<工具名>"}`，
成功返回 `{"userName":"<已核验账号>"}`，无效、过期或不匹配的凭证返回 `401 INVESTMENT_TOOL_BEARER_INVALID`。
该接口只核验本次平台凭证。 [部署说明](DEPLOYMENT.md#生产投资工具-authorization)

`arguments` 必须为对象。调用前按输入 Schema 补缺省默认值并校验，只接受已声明参数；Path/Query/Header/Body 映射、JSON 和表单编码由能力定义控制。专用请求头凭证按资源 ID、规范化源和路径模板加密隔离，资源、合同、发布快照及预览不返回明文凭证。

真人执行的出站请求固定注入 `x-agentPlatform-user`，值取当前执行主体的 `userName`。Agent 使用运行主体，自动化使用计划所有者。预览的 `headers` 返回同一系统值。静态头、参数映射及凭证中的同名值由平台统一替换，API Key 调用省略此头。真人身份缺少登录账号时返回 `424 HTTP_CALLER_USER_NAME_UNAVAILABLE`。

试跑和直接调用返回相同结果形状，以下为合成示例：

```json
{
  "statusCode": 200,
  "elapsedMs": 25,
  "method": "GET",
  "result": { "items": [] },
  "traceId": "示例追踪标识"
}
```

`result` 为最终映射对象：JSON 无映射时为 `{ "data": <JSON值> }`，TEXT 为 `{ "data": "文本" }`，EMPTY 为 `{}`。输出 Schema 校验该对象。默认接受 2xx，可配置 `successStatusCodes` 和 JSON 业务成功条件；不以 HTTP 200 单独判断业务成功。

工具引用配置为 `config: { "kind": "HTTP_REQUEST", "httpRequestId": "示例能力ID", "readOnly": true }`，仅保存引用，发布时冻结依赖并继承其输入输出。旧 `kind=HTTP` 保持原契约。独立 HTTP_REQUEST 不作为通用 Agent 工具直接绑定。工具依赖随用与受众转授继续检查当前权限。

自动化使用既有 `POST /api/schedules`、`PUT /api/schedules/{id}`、`POST /api/schedules/{id}/trigger` 和
`GET /api/schedules/{id}/triggers`，新增 `targetType: "HTTP_REQUEST"`、`resourceId`、可选 `publishedVersion` 及 `parameters`。新建省略 `enabled` 默认停用；目标类型创建后不可变。已有计划省略版本保留原绑定，显式换版本重新校验参数。参数值对象 `{ "$source": "scheduledAt" }` 仅用于 Schema 显式为 string 的参数，替换为该次计划时间，普通字符串不插值。

HTTP_REQUEST 手动触发响应只表示受理，执行结果查看触发记录：成功 `SUCCEEDED`、失败 `FAILED`、重启中断 `INTERRUPTED`；不创建 Run，`runId` 为空。触发记录仅保存 HTTP 状态、方法、耗时及安全错误摘要，业务结果正文不进入历史。原 RUN 及固定内置 HTTP 计划保留原规则。

| 错误码 | HTTP 状态与含义 |
| --- | --- |
| `VALIDATION_FAILED` / `HTTP_REQUEST_TYPE_REQUIRED` | 422，参数、配置或资源类型不符合契约。 |
| `HTTP_ORIGIN_DENIED` | 403，目标源未登记在部署允许列表。 |
| `HTTP_GIMS_ADMIN_REQUIRED` / `HTTP_GIMS_TARGET_INVALID` | 403 / 422，缺少签名权限或目标协议、域名、有效端口与部署的 GIMS 地址不一致；接口路径不受限制。 |
| `HTTP_CREDENTIALS_MISSING` | 424，当前资源地址缺少独立凭证或服务端 GIMS 凭证。 |
| `HTTP_TIMEOUT` | 504，本次请求超过配置超时。 |
| `HTTP_CONNECTION_FAILED` / `HTTP_UPSTREAM_STATUS` | 502，连接失败或上游 HTTP 状态不符合成功配置。 |
| `HTTP_BUSINESS_REJECTED` | 502，JSON 业务成功条件不满足。 |
| `HTTP_RESPONSE_TOO_LARGE` / `HTTP_RESPONSE_INVALID` | 502，响应超过 1 MiB、JSON 无效或映射结果不符合输出 Schema。 |

执行禁止重定向与自动重试，超时限 1 至 60 秒；接入边界及 017 迁移见 [部署指南](DEPLOYMENT.md#14-http-请求能力-017-增量)。入口见 [HttpRequestController](../server/src/main/java/com/shenzhenenergy/newplatform/capabilities/HttpRequestController.java)。

## 18. 文件与成果的 HTML 预览

`GET /api/files/{id}/preview` 与 `GET /api/files/{id}/download` 均先校验当前用户的文件归属或关联知识原文查看权限，再打开文件。平台管理员不因此获得他人私人文件的访问权。

- 对 `text/html`（含带 charset 的 MIME），预览保留原 HTML 正文并附加姓名时间水印，使用 HTML 类型和 `Content-Disposition: inline`，不通过文档解析器提取文字。编码按 BOM、MIME charset 或前 4096 字节中的 meta charset 识别，未声明时按生成物默认 UTF-8；响应明确返回所用 charset。
- HTML 响应使用 `sandbox allow-scripts`，允许内嵌 CSS、内嵌 JavaScript、data/blob 图片及 data 字体。源保持隔离，不授予 `allow-same-origin`；默认禁止网络资源、fetch/XHR、表单提交和 base 地址改写。报表自身的切换、筛选和弹窗可以运行，依赖 CDN 或业务接口实时取数的功能不在本次预览支持范围内。
- 「文件与成果」的 HTML iframe 同样只授予 `allow-scripts`；工作台成果卡片及新窗口复用同一接口。不能将脚本直接插入平台 DOM，也不能同时给 HTML iframe 授予脚本和同源权限。
- HTML 下载同样在本次响应中附加水印，保持 `attachment`，保存后离线打开、禁用脚本时水印仍可显示。非 HTML 文件下载继续返回原始字节；PDF、非 SVG 图片、音视频及媒体 Range 响应保留既有行为，Office、SVG 等继续返回解析文字。Skill 包单文件预览仍按第 8 节显示源码，不受此调整影响。

水印参考原投资智能体的 HTML 水印：64 个浅色文字单元，以 -28° 斜向平铺、固定覆盖视口。内容为服务端已认证 `Actor.displayName` 与本次响应的 `Asia/Shanghai` 时间（`yyyy-MM-dd HH:mm:ss`），姓名先做 HTML 转义，不接收请求参数指定姓名或时间，也不额外调用 IAM。水印忽略鼠标操作且 `aria-hidden`，不拦截报表按钮或重复朗读。

水印只注入返回内容，不覆盖持久原件；原件大小和 SHA-256 元数据仍描述存储原件，HTML 下载字节因水印而变化。响应 `Content-Length` 按注入后的实际字节重算；HTML 的 Range 请求返回 200 完整水印文件，媒体 Range 继续支持 206。历史 HTML 通过同一预览/下载入口自动获得水印，无需重新生成或配置 Skill。

响应保留 `X-Content-Type-Options: nosniff`、`Cache-Control: private, no-store` 和既有文件审计、临时句柄释放逻辑。未登录返回 401，无原文权限返回 403，文件不存在返回 404。预览修复及水印不新增配置或数据库迁移；部署对应后端和前端后生效。HTML 在既有阻塞工作线程中读取并注入水印，非 HTML 保留原流式响应方式。

本地验证入口：`bash scripts/verification/knowledge/verify-file-preview.sh`，随后运行 `node scripts/verification/knowledge/verify-file-preview-browser.mjs`。前者使用已构建 JAR 的真实控制器和文件归属逻辑，后者使用真实 Vue 组件与前者记录的响应；都是合成夹具，不代表生产认证、存储或业务接口已联调。结果见 [变更记录](CHANGELOG.md)。
