# 后端分模块迁移与验收

## 业务链及执行顺序

认证配置接口保留管理员权限、数据库分页、配置校验、根组织创建、乐观版本和配置审计。配置保存后由外部票据入口读取数据库当前配置，隔离 HTTP 验证停用立即生效。专项脚本覆盖未注册适配器拒绝、禁止提交由代码维护的凭证字段及版本冲突。隔离 PostgreSQL 已通过故障注入验证入口配置新增和更新在审计写入失败时回滚。Java MyBatis 候选匹配 SQL 与 Python 在同批样本绑定前后结果一致。Java HTTP 的同样本对照仍待执行。

远端人员搜索、人员全量同步和单人刷新已接入候选 HTTP 接口。外部认证的标准票据入口已验证。投资同源签名、Cookie 兑换和预绑定首次登录已用合成密钥、回环服务及隔离 PostgreSQL 实测。认证配置管理的六个读接口和连接器、入口写接口已在隔离 PostgreSQL 通过 Python HTTP 回归。投资身份批量预绑定已通过隔离 HTTP 验证。Java/Python 同样本 HTTP、真实部署和 Vue 端到端对照仍待完成。

本地人员列表支持原有数组和分页两种响应、组织范围与角色/状态筛选。组织全量同步已通过本地 HTTP 替身和隔离 PostgreSQL，覆盖空目录与缺父快照拒绝、管理员权限、合法缺席标记及独立审计。人员全量同步和远端人员分页搜索仍待实现；外部来源会话校验已实现，但票据签发及生产配置装配仍待迁移。

UserHub 查询已接入本地 HTTP 替身，覆盖请求白名单、Bearer 头、响应包装、超时不自动重试及陌生部门祖先补查。新增本地组织分页、组织按 ID 回显和人员按 ID 回显，隔离 HTTP 已验证分页、真实祖先、组织范围及批量人员顺序。应急登录已接入候选 HTTP 路由，通过本机隔离库验证 HTTPS 门槛、无缓存、一小时会话和撤权后拒绝。默认应用不配置目录地址或应急账号。人员列表与目录全量同步、其余目录接口、生产密钥装配及外部票据签发仍待迁移。

角色写入已覆盖角色与资源包绑定、管理员菜单与资源转授、受众审计快照、本地和合成目录用户分配、组织批量分配与撤销。隔离 HTTP 验收覆盖冻结依赖版本、依赖停用拒绝、冲突、摘要链追加、批量回滚和审计失败回滚。目录登录使用可注入的精确查询适配器；已知部门归属和会话上的即时撤权已实测。真实 UserHub HTTP 协议、未知部门补查、完整目录管理接口以及 Java HTTP 对照仍待完成。管理员校验仅复用于角色写入口，普通用户的资源授权并集仍须在访问模块迁移。

本机隔离验收入口 `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 使用临时集群和项目现有结构、种子。首次管理员登录、注销、旧令牌拒绝、撤权后再登录及角色读取拒绝均通过。外部会话来源检查与 Java MyBatis SQL 对照 4 项通过，覆盖来源正常以及连接器、入口、身份映射分别停用。首次登录验证通过 Python HTTP 入口与数据库状态核验，未启动 Java HTTP 版本对照首次引导。

批次 A 会话读取现在按会话所属用户加载身份，并检查外部连接器、入口和用户映射是否仍有效。已用合成数据验证来源停用、会话过期和服务身份拒绝。外部签票、目录登录和真实 PostgreSQL 的外部会话对照仍待验收。下一项为隔离库上的角色写入与撤销对照。

下表按用户可以完整验收的业务链组织项目。编号对应下方的实现单元。跨链依赖可以先实现其最小可验证部分，业务链验收时再一起复跑。

| 批次 | 业务链 | 实现单元 | 交付验收 |
|---|---|---|---|
| A | 平台启动与身份访问 | 01–07、09–10 | 前端打开登录页，完成登录、刷新、退出。分别验证本机账号、目录账号、应急入口和外部票据，撤权后重新请求会被拒绝 |
| B | 资源建设、发布与分配 | 08、11–13 | 建设者创建草稿、发布版本、绑定固定依赖、分配资源包，员工能按权限使用，撤权立即生效 |
| C | 能力及文件 | 14–17 | 配置和检查模型，运行工具、脚本、Skill、MCP 和只读 HTTP 能力，验证文件上传、预览、下载与所有权 |
| D | 知识与记忆 | 18–20 | 文件入库、解析分块、向量化、检索和图谱重建；核对向量维度、索引状态、检索范围及错误路径 |
| E | 会话、聊天与流式执行 | 21–23 | 创建会话，AgentScope 调用模型和工具，Vue 原聊天页消费真实 SSE，验证顺序、事件 ID、取消及重连 |
| F | 编排与对话式建设 | 24–25 | 工作流暂停与恢复、手动和定时触发、对话创建预览与确认，核对重试与幂等 |
| G | 开放平台、治理和运维 | 26–29 | API Key 权限和审计、用量与留存、附件自动化、离线迁移及部署启停 |

批次 A 的下一项实现是 Java 错误响应与本地登录契约。先用隔离测试库核对错误码、首次登录角色、会话摘要和 Cookie，再接入 Python 登录、当前用户及注销。生产切换还须覆盖 B 至 G，以及原 Vue 前端端到端流程。

## 实现单元与对照用例

按表中顺序推进。每项先用 Java 版记录行为，再将对应代码落到 Python 的 `controller`、`service` 和 `repository`。同一组输入在两端执行，对比 HTTP 状态、响应头、JSON 和数据库结果。时间、随机标识和会话令牌采用格式及关联关系断言。涉及写入的验收使用独立测试库，前端继续使用原有代码。

| 顺序 | 待迁移单元 | Java 入口或源码范围 | 对照验收 |
|---|---|---|---|
| 01 | 健康检查、登录模式 | `IdentityController`、`TransactionMapper` | HTTP 200、实际 schema、模式与响应字段。正常路径已通过公开契约 |
| 02 | 用户与会话读取 | `IdentityData`、`IdentityMapper.xml` | 用户与会话存在性、状态过滤。基础读取已在开发库通过 |
| 03 | 错误格式、请求标识 | `core` 的异常处理及过滤器 | 参数错误、业务错误、未知异常与请求标识 |
| 04 | 本地登录与退出 | `IdentityController`、`IdentityService`、`UserHubService` | 凭证校验、首次引导、Cookie 属性、会话创建与注销 |
| 05 | 会话鉴权 | `AuthenticationFilter`、`IdentityService` | Cookie 与 Bearer、过期、停用与注销、当前用户 |
| 06 | 真实用户目录 | `UserHubService`、`UserHubClient`、`IdentityController` | 账号和 ID 查询、部门分页、同步及失败语义 |
| 07 | 角色、菜单、组织范围 | `RoleController`、`NavigationController`、`RoleData` | 角色资格、有效权限、组织继承及撤权 |
| 08 | 资源包分配与转授 | `ResourceBundleController`、`AccessService` | 角色、人员、组织赋权合并和资源撤权 |
| 09 | 应急登录 | `MaintenanceLoginController` | 安全传输要求、配置账号、失效与成功会话 |
| 10 | 外部票据与接入管理 | `identity/externalauth` | 适配器、组织链、重放防护、有效来源与独立会话 |
| 11 | 资源目录与收藏 | `ResourceController` | 分页、筛选、计数、收藏和动作可见性 |
| 12 | 草稿、版本和发布 | `ResourceService`、`ResourceController` | 修订冲突、不可变版本、冻结依赖及当前权限 |
| 13 | 智能体头像和提示词 | `AgentAvatarController`、`AgentPromptController` | 上传下载、媒体类型、优化结果和拒绝路径 |
| 14 | 模型与语音能力 | `CapabilityController`、模型和语音集成 | 模型检查、转写及合成的响应、流和用量 |
| 15 | 工具、脚本、Skill 与 MCP | `CapabilityController`、`capabilities`、对应集成 | 注册、包导入与下载、调用结果和授权 |
| 16 | 独立 HTTP 请求能力 | `HttpRequestController` | 参数映射、凭证隔离、预览、试跑、发布与引用 |
| 17 | 文件与成果 | `PersonalFileController`、存储集成 | 上传、所有权、下载、Range、HTML 水印 |
| 18 | 知识库、文档任务与策略 | `KnowledgeController`、文档解析集成 | 文档版本、解析任务、分块、策略与原文访问 |
| 19 | 向量化、向量服务与记忆 | `KnowledgeVectorCredentialController`、向量与记忆集成 | 用 LangChain 对比模型请求、向量维度、召回、错误和凭证权限 |
| 20 | 知识图谱 | `GraphController` | 图谱提取、重建、事件与访问范围 |
| 21 | 会话目录与分享 | `SessionCatalogController`、`RuntimeController` | 会话读写、分页、共享和所有权 |
| 22 | 智能体执行 | `runtime` 的 AgentScope 执行链 | 使用 Python AgentScope 对比模型调用、工具、Skill、用量和取消 |
| 23 | SSE 与 AG-UI | `RuntimeController`、`AgUiController` | 真实 HTTP 流的头、事件名称、ID、JSON、顺序、重连与取消，复跑现有前端解析验收 |
| 24 | 工作流、人工交互与自动化 | `RuntimeController`、运行编排及调度 | 节点、挂起恢复、幂等、调度和触发结果 |
| 25 | 对话式资源创建 | `CreationController` | 预览、确认、重复提交、冻结依赖与错误 |
| 26 | 开放 API Key | `ApiKeyController`、`openapi` | Key 生命周期、资源包范围、审计与真人接口拒绝 |
| 27 | 审计、计量与留存 | `OperationsQueryController`、`RetentionController` | 筛选、明细、导出、计数、权限与清理边界 |
| 28 | 附件迁移与系统自动化 | `AttachmentMigrationController`、`AttachmentAutomationController` | 目标登记、增量重试、计划回执与写入幂等 |
| 29 | 离线迁移及部署入口 | `migration`、`scripts` | 隔离数据导入、启动配置、运行恢复、停止及产物 |

01 和 02 的基础范围已验证。03 至 05 已对照验证现有本地账号的登录错误、Cookie、会话查询及注销。原 Vue 前端通过临时代理接入 Python 后，浏览器登录、刷新与退出通过；菜单、会话列表、运行列表和可用模型查询仍返回 404。07 的身份读取已加入组织角色继承，尚未用含组织分配的样本验收，角色与菜单管理接口仍待迁移。首次引导、外部会话、API Key 和其余业务仍待迁移。切换前须核对全部 Controller 路由、共享过滤器、后台任务和离线入口，再使用现有前端测试资源发布和流式聊天。

当前补充（2026-12-03）：普通员工 `GET /api/navigation` 已在 Python 接入资源包菜单读取；单元与 HTTP 契约测试共 7 项通过，真实 PostgreSQL 授权、撤权和 Vue 端到端仍待隔离环境验证。原 Java 启动方式及默认代理未变。

后续验证：在 Linux 上用一次性 PostgreSQL 16.2 及合成样本对照 Java MyBatis 与 Python SQL，6 个场景通过，覆盖个人授权、组织继承、直接组织、无组织、所有权与撤权/停用。复跑脚本为 `scripts/verification/verify_navigation_sql.py --pg-bin <PostgreSQL bin>`（前置 Python、SQLAlchemy、psycopg）。未启动原 Java 与 Vue 做完整端到端验收，也未接触现有业务数据库。

### 资源草稿、发布与不可变版本

2026-12-04，`MODEL` 已接入原路径 `POST /api/resources`、`PUT /api/resources/{id}`、`POST /api/resources/{id}/publish` 和 `GET /api/resources/{id}/versions`。沿用 PostgreSQL 的资源目录、草稿和版本、模型配置、能力、标签和依赖边表。版本列表保留无分页数组和分页对象。

`python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 通过。隔离库验证了并发版本保护、草稿不覆盖发布快照、依赖目标版本固定、共享协作者缺少转授权被拒绝、管理员发布、审计故障后发布事务回滚。尚未执行同样本 Java/Python HTTP 对照。

后续先继续类型化定义映射、配置校验与资源详情和列表，补 Java 资源定义摘要兼容性、旧历史数据和非模型依赖对照。固定附件模型由 Java 专用配置入口管理，尚未迁移。候选后端仍不能替代完整 Java。

### 资源包分发与撤权

2026-12-04，Python 已接入 `/api/resource-bundles` 的列表、创建、更新、删除，以及 `/api/resource-bundle-grants` 的单个授权、组织批量授权、授权列表和撤权。通过模型详情验证 `USE` 时隐藏草稿配置。授权继续读取现有包、角色、主体和资源关系，已发布依赖按原版本检查。

隔离 PostgreSQL 回归执行 `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin`。以已发布模型及其版本固定依赖验证菜单与 `USE` 权限前后变化、父组织继承、多个授权来源叠加、失效后的即时撤权、包版本冲突、包删除及批量失败和审计故障回滚。未执行 Java/Python 同样本 HTTP 或实际前端验收。

下一批接续非 MODEL 资源类型的定义映射、配置验证及资源列表。资源包仍需对照 Java 的数据库级分页、历史清理记录与审计字段细节，并补多组织、API Key 受众和大批量验证。

### 普通 HTTP 工具、脚本与技能发布配置

2026-12-04，原资源创建、编辑、详情、发布和版本端点已覆盖普通只读 HTTP 工具，以及引用已存在固定包的 SCRIPT、SKILL 元数据。普通工具写入 `tool_definition`，输入输出使用 Draft 2020-12 验证，仅允许文档内引用，且验证器不联网获取 Schema。SCRIPT、SKILL 发布校验固定包存在、有效且归属当前资源，原接口和 PostgreSQL 结构保持一致。

隔离 PostgreSQL 的 `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 已通过，覆盖工具草稿修改、非法 Schema、非只读发布拒绝、依赖冻结、历史读取、审计故障回滚，以及两个包型资源缺失或归属错误时的拒绝和固定版本发布。包记录为隔离库内合成元数据，未创建或执行包内文件。本轮未调用 HTTP 工具真实地址。

后续继续迁移脚本和技能包的上传、文件校验、查阅和内容哈希，再接运行入口。独立 HTTP_REQUEST、绑定脚本工具、JAVA、WEB_SEARCH 及其他资源类型的完整发布配置和执行、Java/Python 同样本 HTTP 对照仍未完成。

### 脚本与技能包文件管理

2026-12-04，Python 接入 `POST /api/scripts/{id}/versions`、`POST /api/skills/import` 和 `GET /api/skills/{id}/files|file|package`。正文沿用 Java 的 `platform_binary_content`，包和文件元数据沿用版本表。上传复用资源锁与 EDIT 权限，原文读取要求独立 VIEW。Skill 下载返回上传的原 ZIP，预览校验正文摘要及文件元数据，显式历史包仅可访问同一资源的版本。上传事务绑定草稿，发布继续使用通用资源接口。

隔离 PostgreSQL 脚本已通过，覆盖 multipart、脚本摘要与参数顺序、Skill ZIP 路径拒绝、UTF-8 与二进制预览、原包一致、仅有 USE 时拒绝原文、历史包归属、摘要不匹配、旧发布绑定不变及审计故障后整个包回滚。用合成文件测试，未执行上传内容。Java 的脚本上传响应返回固定包元数据，现有 Java Controller 没有独立脚本下载接口。

下一批从知识库相关的 `/api/files` 授权文件入口和 `/api/knowledge-spaces/{id}/documents` 的显式文件绑定开始。需对照个人原文权限、共享策略、文件版本和索引任务，本轮未实现。Java/Python 同样本 HTTP、Skill 运行加载及生产代理仍待验收。

### 普通知识库与数据库原文

2026-12-04，知识库资源支持普通草稿、发布、详情和不可变历史。沿用 `knowledge_base_definition`，校验切片与普通向量配置，模型引用加入发布依赖并冻结版本。含业务策略的库或需要自定义凭证校验的配置仍由 Java 处理。

候选 Python 已接入 `POST /api/files` 的 UTF-8 TXT、Markdown、CSV 上传，以及数据库原文下载与纯文本预览。通过 `GET /api/knowledge-spaces/{id}/documents` 和 `GET /api/knowledge-spaces/{id}/documents/{documentId}/versions` 读取现存文档和版本，保留独立 VIEW、按空间隔离、分页和关键词筛选。下载允许文件所有者或具备普通已绑定知识原文权限的主体，管理员独立访问私人文件仍受限制。

隔离 PostgreSQL 使用合成数据验证草稿发布及冻结、文档读取、预绑定合成原文下载、上传与虚拟目录、格式拒绝、数据库故障后回滚。文档绑定由测试种子形成，新增绑定、换原文版本、删除及索引代际任务尚未迁移。后续接续这三种文档写入入口和离线解析、索引、检索，再对照文件目录完整读取、二进制格式/S3、Range、策略授权与 Java/Python HTTP。

### 普通知识库文档写入与离线索引验证

2026-12-04，Python 接入向知识库新增文档、上传新原文后的显式换版和逻辑删除。新增/换版在同一事务保存来源版本和 INDEX 任务，删除撤下活动索引、隐藏元数据及切片并保存 DELETE_INDEX 任务。知识空间要求 EDIT，原文仍要求个人所有权或另有授权。管理审计依 Java 在业务事务之后追加。处理中版本拒绝换版，历史保留固定文件 ID。

隔离 PostgreSQL 从真实 `POST /api/files` 获得文件 ID，验证绑定、下载、换版、历史、删除、跨库拒绝、私人文件隔离、审计和任务写入故障回滚。专项测试显式调用离线适配器，UTF-8 文本按 GENERAL 切片，按关键词召回当前已激活代际。验证了重复处理、换版后旧代排除、新代可检索和删除后召回归零。复跑 `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin`。

FastAPI 当前持久化任务，但未装配自动任务处理和生产检索接口。后续迁移正式解析、模型向量化、索引代际与失败恢复，包括旧代补偿快照、外部索引清理、策略知识库、Java/Python HTTP 对照和历史数据兼容。

### 知识库异步任务与检索接口

2026-12-04，Python 接入 `GET /api/jobs`、任务与文档重试、`POST /api/knowledge-spaces/{id}/search`。任务列表按本人或具有 VIEW 的空间过滤，重试要求 EDIT，检索要求 USE 且空间已发布。FastAPI 支持显式注入任务处理器和检索适配器，进程生命周期内轮询，关闭前等待本批结束。默认启动不启用离线适配器，无检索服务配置时返回 503。

隔离 PostgreSQL 的 `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 通过。独立 TestClient 应用自动执行文本任务，通过合成故障验证 FAILED、稳定错误码、重试生成新任务、分页查询状态、关键词检索及删后不可见。现有换版用例继续验证旧来源不可见。离线同来源重试保留活动切片，成功激活新代后旧离线代标为 CLEANED。

仍需完成向量适配器与固定嵌入、模拟向量服务验收，补独立持久化 RUNNING 认领、租约或重启中断恢复、旧索引补偿和外部清理，再执行 Java/Python 同样本 HTTP 对照。当前处理器依赖文档事务锁和任务状态复核，未验收多进程调度。默认后端保持原配置。

### 持久化认领与模拟向量回归

2026-12-04，轮询任务在独立事务持久化 RUNNING、START 和尝试次数。处理器执行期间保留 PostgreSQL 会话锁，其他实例即使扫描到超时任务也无法并行执行。锁释放且超过超时的 RUNNING 可重新认领，执行时复核当前文档任务指针，过期版本与已删除文档不能复活。

隔离回归使用固定二维嵌入和内存向量替身，覆盖失败、重试、超时回收、RUNNING 状态可见、第二数据库连接无法重入、HTTP 向量检索和换版/删除后的可见性。向量替身仍返回旧候选时，由 PostgreSQL 按空间、来源版本及活动索引代际过滤。命令为 `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin`。

真实向量连接、跨进程压力测试、外部索引补偿、Java 同样本 HTTP 对照仍待完成。未启用默认处理器或检索适配器。聊天会话与 SSE 基础尚未迁移，本批下一模块按原会话路由、权限及事件协议切入。

### 普通文本聊天和会话历史

2026-12-04，Python 接入本人会话创建、列表、详情、消息历史、客户端请求回查、运行列表和详情，以及发起、订阅和取消运行。文本路径显式注入异步模型，从现有模型发布版本读取配置，保存本轮固定版本，并将成功历史交给适配器。沿用 PostgreSQL 会话、运行、消息和事件表以及原 SSE 帧字段。失败和取消保留已持久化增量，重复请求回放已有运行。

隔离 PostgreSQL 的 `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 验证普通文本成功、两段 SSE、序号及 Last-Event-ID 续读、幂等、历史与上下文、模拟模型失败、并发取消和跨用户拒绝。测试未连接真实模型和第三方服务。

仍需对照 Java HTTP 的完整事件字段和生命周期，补后台任务重启恢复、真实 AgentScope、附件、工作流、工具调用、会话置顶/删除及 Vue 验收。默认应用未注入文本模型，没有切换现用后台。知识库真实向量连接及外部索引补偿仍待完成。

### 会话目录、附件权限与聊天中断恢复

2026-12-04，Python 新增本人会话改名、置顶、删除并取消未结束运行。改名和置顶不刷新会话排序时间。普通文本运行保存附件 ID 与次序，提交时核对原文权限，历史读取时再次过滤失效或不可读附件。文件只保存引用和展示元数据。

仅在配置 Python 文本适配器时启用生命周期恢复。使用 PostgreSQL 实例锁避免第二个 Python 进程打断活动运行，只恢复 Python 标记的未结束运行。重启和关闭保留已保存的部分文本，追加可按游标续读的中断终态。未改生产启动配置。

`python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 已在隔离库验证改名及置顶、本人删除、附件合法绑定、跨用户拒绝、删除附件后历史过滤，以及模拟进程中断后的 SSE 恢复。附件内容解析、完整 Java HTTP 对照及浏览器验收待补。普通工作流发布及 START/END、输入映射、CONDITION 节点是后续切片，本轮未实现。

### 普通纯数据工作流

2026-12-04，Python 的原资源接口支持 WORKFLOW 草稿、修改、发布、详情与历史读取。工作流定义、节点、连线沿用类型化 PostgreSQL 表。发布校验唯一 START、END、边引用、循环及可达性。运行通过既有会话 SSE 入口，固定发布版本，支持 START、END、CONDITION 和纯数据 JOIN/PARALLEL 节点；当前按拓扑顺序执行。变量映射只访问输入、节点输出及固定配置常量，条件使用受限运算符。

隔离 PostgreSQL 的 `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 覆盖草稿编辑、版本冲突、循环拒绝、发布审计故障回滚、两个条件分支、固定版本后草稿变更、节点状态持久化、越权拒绝和发布审计。会话改名、置顶、删除、附件权限及中断续读也在同轮回归通过。

普通工作流的人工等待、真实并行调度、依赖执行、历史复杂定义兼容、独立运行节点查询和 Java/Vue 端到端对照仍待迁移或验收。WORKFLOW 的进程恢复目前沿用显式配置文本适配器时的生命周期，未对无适配器的默认工作流启动配置启用恢复。下一批可优先完善稳定运行生命周期、纯数据合流语义及节点查询。未操作默认后端或现用服务。

### 工作流节点详情、并行分支与汇合

2026-12-04，按 Java 原契约在 `GET /api/runs/{id}`、`GET /api/runs` 的 `nodes` 字段返回节点状态、输入、输出、错误及时间。列表沿用原有分页和归属检查，当前页节点批量查询。取消返回也带节点状态。

纯数据工作流按就绪批次并行推进，默认最多四个、配置上限十六个同时处理。汇合等入边节点完成或跳过后才计算活跃路径。节点状态与 SSE 事件同事务，失败、取消或中断后终结尚在运行的节点，不推进后继。

隔离 PostgreSQL 执行 `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` 通过。HTTP/SSE 验证两个分支重叠运行、汇合依赖、分页和详情、分支 Schema 失败以及并发取消。完整 Java HTTP 对照、独立进程并发压测、人工等待/审批与幂等恢复仍待完成。未启动现用服务。

### 普通工作流人工等待与审批恢复

2026-12-04，纯数据流程接入 HUMAN 节点，沿用 `POST /api/interactions/{id}/responses`、`WAITING_INPUT`、`interaction.required` 和 `interaction.responded`。交互、等待节点、运行状态与事件同事务保存。提交只允许 Java 原有的运行所有者，恢复时重新校验当前工作流 USE 权限。Java 此接口无独立审批人字段，因此未引入委托他人审批。

同一交互在运行锁下接受首个响应，重复或并发的后续请求返回 ALREADY_ACCEPTED。恢复从 PostgreSQL 读取已完成节点、响应及被冻结的发布定义；布尔批准或拒绝由后续条件边处理。取消后拒绝未处理交互提交，管理审计保留提交结果。

隔离 PostgreSQL 执行 `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin`，通过 HTTP/SSE 覆盖等待、重建应用后恢复、当前权限拒绝、重复并发、批准与拒绝分支、事件续读、取消后拒绝和审计。待补显式超时后的后台终态处理、与 Java 同样本 HTTP、实际 Vue 验收及生产多进程压力。未改变默认后端。

### 人工等待后台超时

2026-12-04，FastAPI 生命周期启用人工交互超时扫描，默认 1 秒。仅扫描 Python 标记的 WORKFLOW 运行，使用持久化到期时间和原运行事务锁。到期交互标记 TIMEOUT，运行只保存一次 FAILED / INTERACTION_TIMEOUT 及 `run.failed`，SSE 仍按原游标续读。Java 到期扫描以运行终态和事件记录结果，本次沿用此行为；审批提交继续走既有管理审计。

隔离 PostgreSQL 专项使用合成审批和 HTTP/SSE。验证未到期、重建应用后的到期扫描、同一运行多个已到期待办只产生一个终态、超时和审批/取消竞争、重复扫描与事件续读。多个待办使用合成数据库状态，Python 流程创建待办仍逐个暂停。跨 Java/Python 实例的同样本 HTTP 和真实 Vue 验收尚未完成。

### 普通工作流 Java/Python 回环 HTTP/SSE 对照

2026-12-04，从仓库根运行 `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin --workflow-java <Java 21 可执行文件>`。脚本使用临时 PostgreSQL 集群、随机回环端口、合成配置、本地缓存的 Java JAR 和独立 Python 进程。两端依次使用相同流程定义和输入，比较创建、循环校验、发布、版本查询、条件路径、并行汇合、两个同时等待的人工节点、响应重放、超时和取消。比较状态码、关键结果、节点状态及 SSE 事件类型；并行事件顺序只比较业务相关约束。

实测 Java 在人工等待超时或取消时保留节点最后的 WAITING_INPUT，运行记录保存终态。Python 与之对齐，并支持同批创建多个独立待办，锁下协调响应恢复。普通 Python 回归仍覆盖迟到审批和超时竞争。尚未逐字段比较所有时间、ID 和 SSE 载荷，未覆盖 Vue、生产调度、外部能力或多进程负载。

### API Key 管理与开放调用审计

2026-12-04，接入 Java 原有的 `/api/api-keys` 列表、创建、更新、轮换、吊销、删除和兼容 scopes 入口，以及 `/api/api-key-audits`。保留组织和资源包校验、版本冲突、有效期和墓碑。一次性明文只在创建和轮换响应返回，响应禁止缓存，数据库仅保存摘要和展示前缀。

候选运行侧目前支持对已绑定且已发布资源的详情读取，权限仅为 USE。每次使用重新检查状态与包绑定，不继承管理员或组织权限。调用审计关联已存在的请求、运行与模型用量账本，汇总保留完整筛选范围。未实现开放 Key 的其余执行入口及通用治理用量、审计详情和导出。

隔离 PostgreSQL 回归覆盖轮换、失效、跨资源和管理越权、脱敏、分页/合成用量及关系写入失败回滚。现有 `--workflow-java` 回环对照同时覆盖管理生命周期、状态码、版本与响应形状，Java/Python 的调用明细和用量尚未逐字段对照。工作流 Vue 和多进程验收仍待完成。

### API Key 普通聊天与工作流

2026-12-04，候选服务允许 Bearer API Key 使用既有会话、运行、事件和交互入口。会话与运行保持主体隔离，仅能执行当前绑定资源包内已发布且启用的入口。运行保存 API Key 与请求标识，复用已有 SSE。普通文本模型当前只提供增量，调用账本据实标记 UNKNOWN，不估算提供方 token；相同请求重放复用运行与账本。

Windows 使用仓库缓存的 PostgreSQL Python 驱动，执行 `python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin`，完整隔离回归退出码为 0。覆盖合成文本、纯数据工作流、未授权资源拒绝、用量与运行关联、请求重放、密钥过期与撤销。加 `--workflow-java <Java 21 可执行文件>` 的独立 Java/Python 回环测试也退出 0，两端比对通过 Key 工作流 SSE 终态、输出、运行审计关联及撤销后响应。普通聊天只跑了 Python 模拟模型。提供方准确用量、配额预留与结算、真实模型、工具和完整 AgentScope 执行、通用运营审计以及 Vue 和多进程验收仍待完成。

### 通用运营审计查询与 CSV

2026-12-04，迁移运营审计列表、详情、同步 CSV 下载、MCP 审计查询和只读链完整性校验。列表与导出共用筛选和主体范围，普通用户只查本人，未授权详情与缺失统一返回 404。时间下界包含、上界排除，历史时间用 UTC；普通用户详情与导出移除连带受众。CSV 保留 UTF-8 BOM、列顺序及公式前缀防护；明细投影过滤私有字段并遮蔽密钥。

隔离 PostgreSQL 完整回归通过合成审计的日期边界、排序、空结果、分页、权限、脱敏、导出范围和链校验。使用 `verify_identity_sql.py --pg-bin D:/PostgreSQL/bin --workflow-java <Java 21 可执行文件>` 的独立回环对照通过管理员和普通员工的列表、详情权限与 CSV 下载。尚未进行 Vue 浏览器验收；通用用量、运行追踪、概览和配额入口另待迁移。CSV 当前同步构建，历史全量导出的峰值内存与延迟尚未量测。

### 通用用量统计、运营概览与运行追踪

2026-12-08，核实并完成 `/api/operations/usage-records`、`/api/operations/overview` 的 Java/Python 同样本回环对照，修复 Python 侧 `usageView` 过滤全部 `None` 键导致与 Java（仅省略 `finishedAt == null`）不一致的契约差异。随后迁移运行追踪入口 `GET /api/operations/traces`，保留分页/数组双模式、主体与组织范围（有有效用量时按调用组织快照，否则按当前用户组织成员）、`action/module` 空集、时间窗口校验及 `durationMs` 计算。

Windows 下修正 `verify_identity_sql.py` 临时目录 ACL 及 `pg_ctl` 启动方式后，运行 `verify_identity_sql.py --pg-bin D:/PostgreSQL/bin --workflow-java "C:/DevTools/jdk-21.0.13.1+2/bin/java.exe"`（无代理环境），管理员与普通员工的用量账本、运营概览、运行追踪、审计及工作流回环对照全部通过。留存策略与归档（`RetentionController`）及完整前端端到端仍待后续批次验收。

### 留存策略与只读归档

2026-12-08，迁移 `RetentionController` 四个入口：`GET /api/operations/retention`、`PUT /api/operations/retention`、`POST /api/operations/retention/archive` 与 `GET /api/operations/retention/archives`。严格保持仅平台管理员可访问（普通员工返回 `403 PERMISSION_DENIED`）、五类保留天数 `0..36500` 校验、`UUID.nameUUIDFromBytes` 一致的策略与归档标识、只读归档写入 `ops_archive` 与 `platform_binary_content`（`category='archive'`，永不删除在线数据，`originalDataRetained=true`）、以及管理审计链追加。

隔离临时 PostgreSQL 下运行 `verify_identity_sql.py --pg-bin D:/PostgreSQL/bin --workflow-java "C:/DevTools/jdk-21.0.13.1+2/bin/java.exe"`，管理员与普通员工的权限拒绝、非法天数 `400`、全零策略 `DISABLED_OR_EMPTY`、启用 `auditDays: 30` 后的只读归档与 SHA-256 校验、分页归档元数据列表在 Java/Python 两端全部一致通过。

同日新增独立端口前端验收脚本 `scripts/verification/verify_frontend_retention.py`（临时 PostgreSQL + 随机回环端口 Python 后端 + 随机独立端口 Vite 开发代理，不触碰现用 Java 后端与默认端口），验证 `/login`、`/operations` SPA 路由、`/api/auth/mode`、Cookie 登录、`/api/auth/me`、`/api/navigation` 含 `operations`、留存策略读写、只读归档、归档列表分页与退出后 `401` 全链路通过。真实浏览器 DOM 交互渲染留待人工或浏览器验收。

### 附件迁移入口与权限边界

2026-12-08，接入 `POST /api/knowledge-attachment-migrations` 平台管理员权限边界（非管理员返回 `403 PERMISSION_DENIED`），默认候选实例不装配外部业务采集器（管理员调用返回 `503 ATTACHMENT_MIGRATION_UNCONFIGURED`），支持显式注入采集器并记录 `ATTACHMENT_MIGRATION_ACCEPTED` 审计。Java/Python 隔离回环对照已验证普通员工 `403` 拒绝一致。外部业务附件真实采集、内部一次性票据调度回调（`AttachmentAutomationController`）及离线历史库导入（`migration`）因依赖外部业务源或历史库，留待具备隔离替身/样本条件后继续验收。

### 附件采集业务、定时调度回调与离线导入骨架

2026-12-09，补齐 `POST /api/knowledge-attachment-migrations` 的参数校验（`kinds`、`limitPerKind`、`projectCodes`）、本地模拟业务源采集与任务审计关联（`ATTACHMENT_MIGRATION_JOB_LINKED`），以及 `POST /internal/automation/attachment-migrations/{scheduleId}` 内部调度回调与进程内一次性票据池（`ScheduleTicketStore`，消费即作废，无效或重放返回 `403 SCHEDULE_TICKET_INVALID`）。新增离线历史快照幂等导入模块 `server-python/service/offline_migration.py`（仅面向隔离库或显式离线迁移，重复导入幂等）。

验证结果：
- 单元测试 `unittest discover -s server-python/tests -v` 22/22 全部通过（含本地模拟业务源采集、一次性票据重放拒绝、离线快照幂等导入）。
- `server-python/start.ps1` PowerShell AST 语法校验通过（默认独立端口 `18082`，未部署、未切流）。
- Java/Python 隔离回环对照新增 `/internal/automation/attachment-migrations/global-docs` 无效票据 `403 SCHEDULE_TICKET_INVALID` 对照通过。
- 真实浏览器自动化验收：本机已安装 `msedge.exe`，但虚拟环境未安装 `playwright`/`selenium` 驱动，按不私自安装依赖约束标明缺条件；真实大模型/AgentScope 外部集成验收仍待具备非生产隔离凭证与真实模型环境后执行。

### 前端业务成功路径端到端验收（资源目录、流式聊天、附件入库与知识检索）

2026-12-09，补齐前端登录后最核心的缺失接口 `GET /api/resources`（[model_resources.py](service/model_resources.py)、[local_session.py](controller/local_session.py)，支持 `type`、`status`、`onlyMine`、`ids`、`excludeIds`、`excludeInternal`、`q`、权限过滤与分页/数组双模式）。

新增独立端口前端业务成功路径验收脚本 `scripts/verification/verify_frontend_e2e_success.py`（临时 PostgreSQL + 随机独立端口 Python 后端 + 随机独立端口 Vite 开发代理，注入本地模拟异步文本模型、离线索引/检索适配器与本地模拟业务附件采集器）：

| 前端功能 | 调用 API | Python 实现 | 已验证成功路径 | 未验收项 |
| --- | --- | --- | --- | --- |
| 登录与导航 | `POST /api/auth/login`、`GET /api/auth/me` | `controller/local_session.py` | Cookie 登录与身份读取 | 真实浏览器 DOM 交互 |
| 资源目录与发布 | `POST/GET /api/resources`、`GET /api/resources/facets`、`POST /api/resources/{id}/publish`、`POST /api/resources/{id}/favorite`、`POST /api/resources/{id}/disable`、`DELETE /api/resources/{id}` | `service/model_resources.py` | MODEL/KNOWLEDGE/TOOL 创建、发布、列表、分页、`facets` 汇总、收藏/取消收藏与 `onlyFavorites` 过滤、停用与逻辑删除（均重新读取数据库验证） | 真实浏览器 DOM 交互 |
| 智能体/模型流式聊天 | `POST /api/sessions`、`POST /api/sessions/{id}/runs`、`GET /api/sessions/{id}/messages` | `controller/text_chat.py`、`service/text_chat.py` | SSE 流式增量、白名单本地固定无副作用演示工具（`demo_power_summary`）调用、`run.completed`、历史消息与 `runtime_run` 持久化 | 真实 LLM 提供方、任意外部工具与完整 AgentScope 循环 |
| 附件采集与实际入库 | `POST /api/knowledge-attachment-migrations` | `service/attachment_migration.py` | 本地模拟采集器实际写入 `personal_file`、`knowledge_document`、`knowledge_job` 及审计链 | 真实 GIMS/MIMS 业务源采集 |
| 知识库索引与检索 | `GET /api/jobs`、`POST /api/knowledge-spaces/{id}/search` | `service/knowledge_worker.py`、`service/local_knowledge_index.py` | 后台 worker 索引至 `SUCCEEDED` 并成功检索召回文档切片 | 真实向量库与多模态解析 |

### 模型与向量 HTTP 协议适配及新增 Java/Python 对照

2026-12-09，新增 `server-python/service/provider_adapters.py`：
- `openai_sse_text_model(allowed_origins)`：OpenAI 兼容 `/chat/completions` SSE 流式协议适配，严格校验显式白名单端点（拒绝任意外部地址），支持 `asyncio.CancelledError` 取消中断。
- `HttpVectorBackend`：OpenAI 兼容 `/v1/embeddings` 与 Qdrant 兼容 `/collections/{name}/points`、`/points/search` HTTP 协议适配，同样受显式白名单约束。

验证与状态区分：
- **已通过（隔离回环模拟上游）**：`scripts/verification/verify_provider_loopback.py --pg-bin D:/PostgreSQL/bin` 通过，覆盖非白名单端点拒绝（`UPSTREAM_ORIGIN_DENIED`）、HTTP 嵌入/Qdrant 写入与检索召回、OpenAI-SSE 流式回复、历史持久化及并发取消（`CANCELLED`）。
- **已通过（Java/Python 同样本回环对照）**：`verify_identity_sql.py --pg-bin D:/PostgreSQL/bin --workflow-java "C:/DevTools/jdk-21.0.13.1+2/bin/java.exe"` 新增**资源管理模块**（列表、`facets`、收藏/取消收藏、停用、逻辑删除）与**导航菜单模块**（管理员与普通员工）两项 Java/Python 结果对照，共 9 项全部通过。
- **未真实联调**：真实外部 LLM 提供方、真实 Qdrant 向量集群、真实 GIMS/MIMS 业务系统及真实浏览器 DOM 交互（缺 Playwright/Selenium 驱动）仍待具备条件后执行。
- **未实现**：生产多进程外部索引补偿、完整 Python AgentScope 多步工具/Skill 调用循环、历史旧库全量离线迁移。

### 聊天两步本地只读业务工具调用

2026-12-09，在 `server-python/service/text_chat.py`（及 `controller/text_chat.py`、`controller/local_session.py`、`main.py` 显式透传参数）新增聊天本地只读业务工具调度循环：
- 支持显式注入 `local_tools` 与 `max_tool_rounds`（默认 4 轮，默认实例不启用），向后兼容既有纯文本流式 `text_model`。
- 提供两个本地只读业务工具构造器：`fixed_calculation_tool()`（无副作用发电量计算，Draft 2020-12 参数校验）和 `knowledge_search_tool(search_index)`（复用既有知识库 `USE` 权限及已发布状态校验，再调用检索适配器）。
- 执行循环按顺序发射 `run.started`、`tool.started`、`tool.completed`、`message.started`、`message.delta`、`message.completed`、`run.completed`，并在 `run.completed` 保存最终助手回复到历史消息。严格拒绝非只读/未注册工具（`TOOL_NOT_ALLOWED`）、非法参数（`TOOL_ARGUMENTS_INVALID`）、无权知识库（`PERMISSION_DENIED`）及超轮数调用（`TOOL_MAX_ROUNDS_EXCEEDED`）。

验证结果：
- 隔离单元测试 `$env:PYTHONPATH='server-python'; python -m unittest discover -s server-python/tests -v` 26/26 全部通过，其中新增 `server-python/tests/test_chat_tools.py` 4 项用例覆盖：模拟模型依次调用固定计算工具与合成知识库检索工具后的流式回复与历史保存、知识库无权拒绝、参数 Schema 校验拒绝、超过最大轮数限制拒绝。
- 本次未连外网或真实数据库、未运行任意外部脚本、未改动现用 Java 后端。真实模型多步工具调用与 AgentScope 原生循环仍待后续验收。

### 智能体资产定义、头像按版本读取与提示词优化（单元 12 补齐 + 单元 13）

2026-12-22，按迁移顺序补齐 `AGENT` 资源类型在 PostgreSQL `agent_definition` 表的草稿读写、发布冻结与 `avatarUrl` 投影，并迁移 Java `AgentAvatarController`/`AgentAvatarService` 与 `AgentPromptController`/`AgentPromptService`：
- **资源与文件底座**：`repository/model_resources.py` 新增 `AGENT_FIELDS` 及 `agent_definition` 联表读写与 `modelId` 自动依赖推导；`service/model_resources.py` 支持 `AGENT` 配置校验（`agentRole`、`maxSteps`、`timeoutSeconds`、入出参 Schema）、协作智能体绑定放行、发布前 `modelId` 校验及目录锁内头像引用校验；`service/knowledge_documents.py` 在 `/api/files` 扩展按魔数识别 PNG/JPEG/GIF/WebP 栅格图片。
- **头像接口**：新增 `controller/agent_assets.py` 与 `service/agent_assets.py`，接入 `GET /api/agents/{id}/avatar?publishedVersion=0`，严格保持草稿需 `VIEW/EDIT`、发布版需任一可见动作（`USE/VIEW/EDIT/PUBLISH/ASSIGN`），并输出 `Cache-Control: private, no-store`、`X-Content-Type-Options: nosniff`、`Content-Security-Policy: sandbox; default-src 'none'` 安全响应头；API Key 仅允许在具备发布版 `USE` 权限时读取发布版头像。
- **提示词优化接口**：接入 `POST /api/agents/optimize-prompt`，沿用 Java 原系统优化指令与脱敏载荷裁剪（`48_000` 字符上限、过滤无 `USE` 权限绑定资源、拒绝明文密钥、不修改数据库草稿），调用已注入的异步 `text_model` 返回 `{"systemPrompt": ...}`。

验证结果：
- `compileall` 字节码编译检查通过；全量单元测试 `unittest discover -s server-python/tests -v` **33/33 全部通过**（新增 `server-python/tests/test_agent_assets.py` 7 条用例覆盖头像 URL/配置校验、图片魔数探测、草稿/发布权限与安全响应头、提示词优化脱敏/越权过滤/密钥拦截/空输出 502 及无模型 503）。
- 未触碰 Java 后端及真实业务库；隔离临时 PostgreSQL 实跑与真实外部模型联调可随下一批一并回归。

### 全量能力总装整合（单元 14–25 路由统一挂载与 10 类资产闭环）

2026-12-22，完成本轮 Java→Python 并行迁移四个核心业务域的统一总装整合，补齐全部 10 类资产定义、路由挂载、权限边界与运行期执行接入：

| 迁移单元 | 模块文件 | 共享入口接入与核心能力 |
| --- | --- | --- |
| 单元 14–16：独立 HTTP 请求能力 + 能力中心 | `service/http_requests.py`、`controller/http_requests.py`、`service/capabilities.py`、`controller/capabilities.py` | 在 `repository/model_resources.py` 与 `service/model_resources.py` 补齐 `HTTP_REQUEST`、`MCP` 资产表（`http_request_definition`、`mcp_definition`、`mcp_allowed_tool`、`mcp_tool`）与 `TOOL.httpRequestId`/`scriptId` 依赖冻结；挂载 5 条 `/api/http-requests/*`（精确源白名单防 SSRF、禁重定向/重试、1-60s 超时、1 MiB 响应上限、纯 Python AES-256-GCM 凭证隔离、GIMS 管理员签名）与 6 条能力中心路由（`/api/java-tools`、`/api/tools/{id}/invoke`、`/api/models/{id}/check`、`/api/mcp-connections/{id}/discover`、`/api/voice/transcribe`、`/api/voice/synthesize`）。 |
| 单元 17–20：高级分块/Docling/多向量凭证 + 图谱 + 个人文件与记忆 | `service/knowledge_chunking.py`、`service/docling_parser.py`、`service/vector_credentials.py`、`controller/vector_credentials.py`、`service/graphs.py`、`controller/graphs.py`、`service/personal_files_and_memory.py`、`controller/personal_files_and_memory.py` | 在 `repository/model_resources.py` 与 `service/model_resources.py` 补齐 `GRAPH` 资产定义（`graph_definition`）与自定义向量凭证校验；在 `service/local_knowledge_index.py` 与 `service/knowledge_worker.py` 接入 `GENERAL/RECURSIVE/HEADING/PARENT_CHILD` 四策略分块（父子仅子块向量化）与 Docling 异步解析入口；挂载 `/api/knowledge-vector-credentials`、13 条 `/api/graphs/*`、7 条 `/api/file-folders*` 与 `/api/files*` 管理路由、6 条 `/api/memories*` 路由，并将既有 `GET /api/files/{id}/download|preview` 升级委托 `render_enhanced_file_response`（支持 HTTP Range 206/416 与 HTML 沙箱动态姓名+北京时间水印不改原件）。 |
| 单元 21–24：多步 AgentRuntime + 工作流 6 类 AI 节点 + 会话分享 + 用户定时计划 | `service/agent_runtime.py`、`service/workflow_ai_nodes.py`、`service/session_shares.py`、`controller/session_shares.py`、`service/schedules.py`、`controller/schedules.py` | 在 `service/workflows.py` 接入 `LLM/AGENT/SKILL/TOOL/KNOWLEDGE/GRAPH` 6 类 AI 节点静态 DAG 校验、依赖提取与运行期执行适配器；在 `service/text_chat.py` 接入 `AGENT` 入口运行、`thinkingEnabled` 透传、多智能体委派 `ancestors` 防环与 `UsageMeter` Token 计量/配额结算；在 `controller/local_session.py` 与 `main.py` 挂载 3 条 `/api/session-shares*` 与 8 条 `/api/schedules*` + `/api/notifications`，并支持按 `NEWPLATFORM_SCHEDULE_POLL_ENABLED=1` 启用启动恢复与定时扫描生命周期。 |
| 单元 23 & 25：AG-UI 1.0 协议适配器 + 对话式资源创建（STAR-5 / A2UI 0.8） | `service/ag_ui.py`、`controller/ag_ui.py`、`service/creation.py`、`controller/creation.py` | 挂载 `POST /api/ag-ui/sessions/{id}/runs`、`GET /api/ag-ui/runs/{id}/events` 及 3 条 `/api/creation-proposals/{id}*` 路由；在 `service/text_chat.py` 补齐 `GET /api/sessions/{id}/requests/{key}` 对 `ASSISTED_CREATION` 返回 `transport: AG_UI` 与 `POST /api/interactions/{id}/responses` 对 `CREATION` 交互的转发。 |

共享安全与装配边界：
- **API Key 白名单（`controller/local_session.py`）**：严格限定仅放行运行态接口（资源详情、会话/运行/交互、智能体头像、`POST /api/tools/{id}/invoke`、`POST /api/knowledge-spaces/{id}/search`、`POST /api/graphs/{id}/query`、`POST /api/voice/transcribe|synthesize`），严禁开放 Key 访问 `/api/ag-ui/*`、`/api/creation-proposals/*`、`/api/http-requests/*`、`/api/java-tools`、`/api/models/*/check`、`/api/mcp-connections/*/discover`、`/api/knowledge-vector-credentials`、`/api/schedules/*`、`/api/notifications`、`/api/session-shares/*`、`/api/file-folders*`、`/api/memories*`。
- **环境变量默认配置装配（`main.py`）**：支持通过 `NEWPLATFORM_HTTP_ALLOWED_ORIGINS`、`NEWPLATFORM_CREDENTIAL_ENCRYPTION_KEY`、`NEWPLATFORM_GIMS_ORIGIN/AK/SK`、`NEWPLATFORM_SCHEDULE_POLL_ENABLED` 按需装配，未显式配置时不启动外部网络访问或后台定时轮询。

验证结论：
- **静态编译**：`python -m compileall -q server-python` 退出码 `0`，零语法错误、无循环导入。
- **应用实例化与路由查重**：`main.create_app()` 成功实例化并生成完整 OpenAPI Schema，共挂载 **126 个路径 / 155 条 API 操作**，归一化路径参数后重复路由数为 **0**。
- **全量单元测试**：`python -m unittest discover -s server-python/tests -v` **84/84 全部通过**（零失败、零跳过），覆盖 4 个业务模块测试套件、总装集成回归套件（`test_integration_assembly.py`）及全部历史回归用例，已闭环修复验收提出的 6 项 DDL/死锁/GIMS 键名/上下文透传/自定义 PGVECTOR 校验缺陷及 `017` 增量表/列向后兼容探测。
- **真实隔离 PostgreSQL 回归**：`python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` **30/30 全部 PASS**（退出码 `0`），验证未应用 `017_http_request_capability.sql` 的既有库上全部资源读写、发布、工具/脚本/Skill/知识库/向量/聊天/工作流/人工等待/API Key/审计回归零破坏。
- **未真实联调边界**：真实外部 LLM/ASR/TTS 提供方、真实 Docling 服务、真实 Qdrant/Milvus/Weaviate/pgvector/ES 集群、真实 GIMS/MIMS/UserHub 上游系统及浏览器端到端渲染仍待具备非生产联调环境后验证。

### 最后 15 条历史接口补齐（Java 25 个 Controller 175/175 全覆盖总装）

2026-12-22，完成剩余 15 条历史遗留接口的并行开发与统一总装，在 `controller/local_session.py` 挂载三个扩展模块并保持 API Key 路径白名单严格收紧（绝不放行管理/凭证/配额/访问诊断/知识策略与重建入口）：

| 补全模块 | 新增文件 | 挂载路由（15 条） |
| --- | --- | --- |
| 知识库策略、统计、切片与重建（5 条） | `service/knowledge_extras.py`、`controller/knowledge_extras.py`、`tests/test_knowledge_extras.py` | `GET /api/knowledge-policies`、`GET /api/knowledge-policies/projects`、`GET /api/knowledge-spaces/{resource_id}/statistics`、`GET /api/knowledge-spaces/{resource_id}/documents/{document_id}/chunks`、`POST /api/knowledge-spaces/{resource_id}/rebuild` |
| 身份令牌、权限诊断与凭证管理（5 条） | `service/identity_resource_extras.py`、`controller/identity_resource_extras.py`、`tests/test_identity_resource_extras.py` | `POST /api/auth/tokens`、`GET /api/identity/users/{identifier}/access`、`GET /api/credentials`、`POST /api/credentials`、`GET /api/resources/{identifier}/access` |
| 运营用量、审计列表与硬配额管理（5 条） | `service/operations_extras.py`、`controller/operations_extras.py`、`tests/test_operations_extras.py` | `GET /api/operations/usage`、`GET /api/operations/audits`、`GET /api/me/usage`、`GET /api/operations/quotas`、`POST /api/operations/quotas` |

终装验证结论：
- **静态编译与路由查重**：`python -m compileall -q server-python` 退出码 `0`；`main.create_app()` 挂载 **139 个 OpenAPI 路径 / 170 条独立 API 操作**（含动态 `GET /api/admin/auth/{kind}` 覆盖 Java 6 条认证查询端点，对应 Java 全部 25 个 Controller 共 **175/175** 端点全覆盖），原始及参数归一化查重均为 **0 重复**。
- **全量单元测试**：`python -m unittest discover -s server-python/tests -v` **97/97 全部通过**（零失败、零跳过，含 17 个测试文件）。
- **真实隔离 PostgreSQL 回归**：`python scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` **30/30 全部 PASS**（退出码 `0`）。

### 2026-12-22 独立验收记录

结论为暂不通过替换验收。当前交付目录缺少 `.git`，本次以目录中的 Java 和 Python 源码为静态基准，无法确认提交版本及已有 Java JAR 对应的提交。

| 范围 | 本次结果 |
| --- | --- |
| Python 测试 | 从根目录设置 `PYTHONPATH=server-python` 后，用项目虚拟环境执行 `-B -m unittest discover -s server-python/tests`，97 项全部通过。系统 Python 缺少 `psycopg`。 |
| Vue 和 SSE | `npm --prefix web run verify:sse` 通过 243 项检查。`npm --prefix web run build` 完成类型检查及 Vite 构建，最终 ZIP 打包因本机缺少 `zip` 命令失败。 |
| 接口登记 | FastAPI OpenAPI 注入测试数据库引擎后生成 170 项操作。外部票据 GET/POST 共用处理函数时产生重复 Operation ID 警告。完整 Java/Python HTTP 契约仍待验证。 |
| 智能体与向量化 | 标准启动脚本以工厂模式调用 `create_app()`，未装配 `text_model`。纯文本聊天服务处理已授权、已发布的 MODEL 或 AGENT 时会进入 `503 MODEL_UNAVAILABLE` 分支。Python 依赖文件及源码未发现 AgentScope 或 LangChain 接入，现有代码采用项目内的运行循环与模型适配。 |
| 聊天参数 | Java 运行入口向服务传递 `debug` 和 `projectId`，Python 运行服务拒绝开启调试或包含非空项目 ID 的新请求。项目知识上下文和调试运行存在源码契约差异，HTTP 对照待补。 |
| 数据库回归 | 用项目虚拟环境执行 `-B scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin`。沙箱内 `pg_ctl` 创建 Windows 受限令牌时报 87，沙箱外使用临时库复跑退出码为 0，30 组通过。覆盖身份、撤权、权限和审计回滚、资源、知识库、模拟模型聊天 SSE 与工作流。 |
| Java/Python 工作流对照 | 同一脚本加入 `--workflow-java` 后启动测试 Java JAR，合成登录请求返回 502，脚本退出码为 1，未进入工作流比较。该现象来自 Java 测试基线，尚不能归因于 Python。 |
| Vue 代理 | 用项目虚拟环境执行 `-B scripts/verification/verify_frontend_e2e_success.py --pg-bin D:/PostgreSQL/bin`，退出码为 0。通过实际 Vite 代理请求独立 Python 进程，验证资源目录、流式聊天持久化、附件采集、后台索引及检索。模型和业务来源使用测试替身。 |
| 待验收 | 浏览器端到端、真实外部依赖、完整 HTTP 契约及接口性能。 |

### 2026-12-22 迁移阻断项修复与复验记录

针对上述独立验收提出的三项阻断问题及 Java 对照脚本 `502` 问题，按顺序完成修复并在独立临时 PostgreSQL、回环模拟上游与原 Vue Vite 代理下完成复验：

#### 1. 修复标准启动默认模型装配
- **改动位置**：`server-python/service/provider_adapters.py`（新增 `default_text_model`）、`server-python/main.py`（`create_app` 的 `text_model` 默认采用 `_UNSET` 哨兵自动装配 `default_text_model`，显式传 `text_model=None` 保留 `503 MODEL_UNAVAILABLE`，显式传函数保留测试注入）、`server-python/service/text_chat.py`（纯 `MODEL` 路径 `stream_model`/`execute` 完整兼容 `default_text_model` 产出的 `thinking`/`text`/`usage`/`tool_call` 结构化流式块）。
- **契约对齐**：按已发布（或调试草稿）模型资源配置解析 `baseUrl`、`model`、`chatPath`、自定义头、`timeoutSeconds` 与 `credentialRef`（通过 AES-256-GCM 解密 `newplatform.platform_credential` 中的 `DB:<name>` 凭证），支持可选环境变量 `NEWPLATFORM_MODEL_ALLOWED_ORIGINS` 约束出站源，默认关闭代理与重定向（`trust_env=False`、`follow_redirects=False`）。

#### 2. 对齐聊天参数 `debug` 和 `projectId`
- **改动位置**：`server-python/service/text_chat.py`、`server-python/repository/text_chat.py`、`server-python/service/agent_runtime.py`、`server-python/controller/text_chat.py`、`server-python/controller/local_session.py`、`server-python/main.py`。
- **契约对齐**：
  - `debug`（默认 `False`）：开启时校验入口资源 `EDIT` 权限，运行 `executionMode='FROZEN'`，入口读取草稿快照、下游依赖保持已发布版本并校验未停用/无循环/草稿新增依赖 `USE` 权限，对齐 Java `AccessService.diagnosticScope`；无 `EDIT` 权限拒绝返回 `403 PERMISSION_DENIED`。
  - `projectId`（默认 `""`）：对齐 Java `RunService.knowledgeAuthorization` 与 `RunKnowledgeContext.select`，支持注入 `project_authorizer` 策略适配器；无权项目返回 `403 PROJECT_PERMISSION_DENIED`，无匹配项目知识库返回 `403 PROJECT_KNOWLEDGE_UNAVAILABLE`，多个匹配返回 `409 PROJECT_KNOWLEDGE_AMBIGUOUS`，存在 `INVESTMENT_PROJECT_V1` 知识库但未配置策略服务返回 `503 KNOWLEDGE_POLICY_UNAVAILABLE`；授权通过后在 `run.accepted` 与 `GET /api/runs/{id}` 顶层返回 `projectId` 与 `projectKnowledgeResourceId`，同时从公开 `result` 中剥离 `_knowledgeContext` / `_thinkingEnabled` / `_pythonTextChat`。
  - 请求重放：同一会话相同 `clientRequestId` 重放时核对入口资源、输入、附件、`executionMode`（`debug`）、`projectId` 与 `thinkingEnabled`，一致则复用原运行，任一差异返回 `409 ACTION_CONFLICT`。

#### 3. 接入 AgentScope 2.0 与 LangChain
- **AgentScope（`agentscope==2.0.13`）调用链入口**：
  - `POST /api/sessions/{id}/runs` -> `service/text_chat.py`（`TextChat.execute`）-> `service/agent_runtime.py`（`run_agent_execution` / `AgentRuntime.execute`）-> `service/agentscope_bridge.py`（`PlatformAgentScopeModel(ChatModelBase)` + `run_with_agentscope`），基于原生 `agentscope.agent.Agent`、`ReActConfig`、`Toolkit`、`FunctionTool`、`OpenAIChatFormatter` 驱动多步对话与受控只读工具调用。
  - 平台权限冻结与执行前复查、发布版本选择、SSE 事件格式（`reasoning.delta`/`message.delta`/`tool.*`/`run.*`）、运行历史持久化、显式取消（`CANCELLED`）与计量/配额继续由既有业务层承担。
- **LangChain（`langchain-openai==1.8.11`、`langchain-core==1.9.6`）调用链入口**：
  - 文档索引与检索：`service/local_knowledge_index.py`（`process_local_job`、`vector_search_response`）与 `service/provider_adapters.py`（`HttpVectorBackend`）-> `service/langchain_embeddings.py`（`PlatformLangChainEmbeddings` / `LangChainVectorIndexAdapter` / `create_langchain_embeddings`），基于 `langchain_openai.OpenAIEmbeddings` 完成批量文档与查询文本向量化，按冻结快照解析嵌入模型配置与版本并写入 `kb_index_generation.embedding_model_id / embedding_model_version`，保持维度校验（`EMBEDDING_DIMENSION_MISMATCH`）、批处理和上游异常映射（`EMBEDDING_UPSTREAM_FAILED` / `EMBEDDING_TIMEOUT`）兼容。
- **依赖清单与 Windows 兼容**：更新 `server-python/requirements.txt`，加入 `agentscope==2.0.13`、`langchain-openai==1.8.11`、`langchain-core==1.9.6` 与 `anthropic==0.49.0`（规避 Windows 260 字符长路径安装问题）。

#### 4. Java 对照脚本 `502` 阻塞根因保留与本轮可复现对照结果
- **历史阻塞保留**：上次执行 `verify_identity_sql.py --pg-bin D:/PostgreSQL/bin --workflow-java "C:/DevTools/jdk-21.0.13.1+2/bin/java.exe"` 时在 `verify_workflow_http.py` 合成登录 `POST /api/auth/login` 收到 `AssertionError: ('login', 502)`。
- **根因查明**：本机 Windows 注册表启用了系统代理（`ProxyServer=127.0.0.1:7897`、`ProxyOverride` 使用 Windows 风格通配符 `127.*`），而 `httpx.Client` 默认 `trust_env=True` 会读取系统代理且不识别 `127.*`，导致发往 `http://127.0.0.1:<port>` 的本地回环请求被转发至代理并返回 `502`；同时 `verify_workflow_http.py` 的 `ready()` 未校验 `/api/health` 返回 `200`，放行了 `502` 响应。
- **修复与复现**：在 `scripts/verification/verify_workflow_http.py` 与 `scripts/verification/verify_frontend_e2e_success.py` 的本地回环 `httpx.Client` 显式设置 `trust_env=False`，并让 `ready()` 校验 `status_code == 200`；修改后再次复跑同一 Java/Python 对照命令，全部 9 大类同样本对照通过。

#### 5. 本轮复验命令与实测结果

| 验证项 | 可复跑命令 | 实测结果 | 使用替身 / 未联调说明 |
| --- | --- | --- | --- |
| 静态编译检查 | `& .cache/python-backend-venv/Scripts/python.exe -m compileall -q server-python` | 通过（退出码 0） | 静态字节码检查 |
| Python 全量单元测试 | `$env:PYTHONPATH='server-python'; & .cache/python-backend-venv/Scripts/python.exe -m unittest discover -s server-python/tests -v` | **104/104 全部通过**（原 97 项 + `test_migration_fixes.py` 新增 7 项） | 内存数据库、模拟 HTTP 传输与模型替身 |
| 隔离 PostgreSQL 回归 | `& .cache/python-backend-venv/Scripts/python.exe scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` | **30/30 全部 PASS**（退出码 0） | 独立临时 PostgreSQL + 合成数据 |
| Java/Python 同样本回环对照 | `& .cache/python-backend-venv/Scripts/python.exe scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin --workflow-java "C:/DevTools/jdk-21.0.13.1+2/bin/java.exe"` | **9/9 全部 PASS**（退出码 0，含资源管理、导航、留存归档、追踪、用量概览、审计 CSV、API Key 生命周期与运行、工作流/人工等待/超时/取消） | 独立临时 PostgreSQL + 本地 Java JAR + 独立 Python 进程 |
| 前端 SSE 协议检查 | `npm.cmd --prefix web run verify:sse` | **243/243 全部通过**（`SSE_VERIFICATION_PASSED checks=243`） | 未修改 `web/` 源码 |
| 原 Vue 代理回归 | `& .cache/python-backend-venv/Scripts/python.exe scripts/verification/verify_frontend_e2e_success.py --pg-bin D:/PostgreSQL/bin` | **PASS**（退出码 0） | 独立临时 PG + Vite 代理 + 模拟模型/采集器 |
| 三项修复标准启动端到端验收 | `& .cache/python-backend-venv/Scripts/python.exe scripts/verification/verify_migration_fixes_e2e.py --pg-bin D:/PostgreSQL/bin` | **3/3 全部 PASS**（退出码 0）：① 标准 `start.ps1` + 原 Vue 代理调用已发布 `MODEL`/`AGENT`、加密凭证解密、AgentScope 多步只读工具调用/取消/上游 502/非白名单拒绝、`debug` 有权/无权与重放冲突；② HTTP/SSE `projectId` 有权/无权（`403 PROJECT_PERMISSION_DENIED`）、`publicRun` 投影与重放冲突（`409 ACTION_CONFLICT`）；③ LangChain `OpenAIEmbeddings` 文档入库、索引代际记录、向量检索、换版（v2）可见性与维度/上游失败处理 | 本地回环模拟 OpenAI `/v1/chat/completions`、`/v1/embeddings` 与只读 HTTP 工具，确定性 `project_authorizer` |

- **未联调项（需非生产真实环境后续验证）**：真实外部 LLM/嵌入云厂商接口、真实 Qdrant/Milvus/Weaviate/pgvector/ES 向量集群、真实投资平台项目权限远程策略服务（`project_authorizer` 生产适配器）、真实 GIMS/MIMS/UserHub 上游、以及真实浏览器 DOM 渲染与压测性能指标。

### 2026-12-23 AgentScope 流式关闭与异步生成器资源清理修复

- **问题现象**：独立复验中 104 项 Python 单测虽全部通过，但 `asyncio.run()` 关闭期记录未处理异常 `RuntimeError: async generator ignored GeneratorExit`，堆栈经 `service/agent_runtime.py:execute()` -> `service/agentscope_bridge.py:run_with_agentscope()`。
- **定位到的多点根因**：
  1. **直接触发点（工具/委派异常早退 + AgentScope 2.0.13 并发工具生成器违背 `GeneratorExit` 协议）**：当工具或子智能体委派抛异常（如 `409 AGENT_DELEGATION_CYCLE`、`502 TOOL_FAILED`）时，旧代码在 `run_with_agentscope` 循环内直接 `raise fatal_tool_error[0]` 中断 `reply_stream`；AgentScope `_reply_impl` 未对 `_execute_concurrent_tool_calls` 与 `_reasoning` 使用 `aclosing`，导致前者停在 `yield event` 且后台 `gather_task` 未释放；随后异常退出 `asyncio.run()` 时 GC 触发 asyncgen finalizer 创建 `aclose()` 任务，在事件循环 `_cancel_all_tasks()` 取消期间命中的 `except asyncio.CancelledError` 分支执行了 `yield event`，触发 `RuntimeError: async generator ignored GeneratorExit`。
  2. **流式取消与提前关闭泄漏**：`TextChat.cancel()` 仅在 HTTP 路由侧取消任务且 `agentscope_bridge.py` 忽略 `emit(...)` 返回的终态（`status in TERMINAL`），导致仅改 DB 状态时上游流继续消费；`MeteredModel.stream` 未捕获 `GeneratorExit`（属于 `BaseException`），导致 `aclose()` 提前关闭时漏掉计量与轨迹结算；`provider_adapters.py` 中 `response.aiter_lines()` 未加 `aclosing`；`_reply_impl` 在提前关闭时会残留多达 7 个悬挂异步生成器。
- **分层修复**：
  - `server-python/service/agentscope_bridge.py`：引入 `_ManagedAgent(Agent)` 补齐 `_reasoning`、`_observe_model_stream`、`_convert_chat_response_to_event`、`_execute_sequential_tool_calls`、`_execute_concurrent_tool_calls` 的 `aclosing` 与 LIFO 倒序关闭，覆写 `_execute_concurrent_tool_calls` 在 `finally` 取消并等待 `gather_task` 且严禁在关闭/取消分支 `yield`；`PlatformAgentScopeModel` 追踪所有活跃 `_stream_responses` 并在 `run_with_agentscope` 的 `finally` 中由内到外 `aclose()`；`_emit_public` 检测到运行进入终态立即 `break` 并返回 `None`。
  - `server-python/service/agent_runtime.py`：`MeteredModel.stream` 同时捕获 `(asyncio.CancelledError, GeneratorExit)` 并幂等结算 `"CANCELLED"`；`AgentRuntime.execute` 收到 `None` 时收尾工具轨迹为 `"CANCELLED"` 并返回 `None`，不写入 `message.completed` 或 `run.completed`。
  - `server-python/service/provider_adapters.py`：`default_text_model` 与 `openai_sse_text_model` 对 `response.aiter_lines()` 加 `aclosing` 保护，确保 HTTP 响应流与连接池在任意退出路径即时关闭。
  - `server-python/service/text_chat.py`：`TextChat.cancel()` 记录 `cancelled_runs` 并线程安全触发 `task.cancel()`；`TextChat.execute()` 在用户主动取消时保持 `CANCELLED` 终态（不覆盖为 `COMPLETED`/`FAILED`/`INTERRUPTED`）；`TextChat.events()` 显式响应 `(asyncio.CancelledError, GeneratorExit)` 在客户端断开时干净退出。
- **复验结果**：
  - 新增 [test_agentscope_cleanup.py](tests/test_agentscope_cleanup.py)（6 项回归测试，覆盖正常完成、首增量后 `task.cancel` 与终态取消+后续请求、子智能体工具中途取消、SSE 客户端断开、上游 HTTP 502、工具/委派环异常，显式审计事件循环关闭期零未处理异常与零悬挂异步生成器）。
  - 全量单元测试：`unittest discover -s server-python/tests -v` **110/110 OK**（含原 104 项 + 新增 6 项），日志零 `GeneratorExit` / `unhandled exception`。
  - 隔离 PostgreSQL + 标准启动端到端：`scripts/verification/verify_migration_fixes_e2e.py --pg-bin D:/PostgreSQL/bin` **3/3 PASS**（新增首增量后取消无新增量、取消后同会话后续请求正常、SSE 客户端断开后取消及 `start-ps1.log` 零 `GeneratorExit` 断言）。

### 2026-12-24 AgentScope 流式运行中的 Uvicorn 优雅停机修复

- **问题现象与根因**：
  - Uvicorn `Server.shutdown()` 的执行顺序为：关闭监听端口 -> 在 `timeout_graceful_shutdown` 宽限期内等待 HTTP 连接与 `server_state.tasks`（含 SSE `TextChat.events` 请求协程）完成 -> **超时后先强行 `t.cancel()` 取消所有 SSE 请求协程 -> 最后才调用 `lifespan.shutdown()`**。
  - 原实现仅在 `text_chat_lifespan` 的 `finally` 中改写数据库 `INTERRUPTED / SERVICE_SHUTDOWN`，既晚于 Uvicorn 强制切断 SSE 连接（导致客户端未收到 `run.interrupted` 即被断开并产生 `timeout graceful shutdown exceeded` 错误），又未取消和等待 `chat.tasks` 中的独立后台任务 `TextChat.execute`（导致 `Application shutdown complete.` 时仍残留 3 个任务，上游直到外层 `asyncio.run()` 销毁循环时才收到 EOF）。
- **分层修复**：
  - **Uvicorn 宽限期前置协调（`server-python/service/text_chat_recovery.py`、`server-python/main.py`、`server-python/controller/local_session.py`）**：新增 `ChatShutdownRegistry` 与 `_install_uvicorn_pre_shutdown_hook`，在应用启动时自动挂接宿主 `uvicorn.Server._wait_tasks_to_complete`（早于 Uvicorn 超时取消 SSE 请求）。按 `timeout_graceful_shutdown` 预留冲刷裕量（例如 2s 宽限期分配 1.5s 自然完成窗口 + 0.5s 中断收尾与 SSE 冲刷窗口），同时在 `lifespan` `finally` 保留幂等兜底。
  - **后台任务主动排空与上游流清理（`server-python/service/text_chat.py`、`server-python/service/ag_ui.py`、`server-python/service/agent_runtime.py`）**：
    - `TextChat.shutdown_drain` 先在自然窗口内等待 `self.tasks` 自然完成；截止时将剩余未取消运行标记入 `shutdown_interrupted_runs`（封锁一切后续增量或非中断终态），主动取消后台任务并 `await asyncio.gather(...)` 等待 AgentScope 模型流、`httpx` HTTP 响应流与工具子任务彻底关闭退出、从 `self.tasks` 移除；`MeteredModel._settle` 用 `asyncio.shield` 保证单次幂等结算。
    - `TextChat.events` 引入进程内 `asyncio.Event` 实时唤醒（`_event_waiters`），在 `run.completed` 或 `run.interrupted` 落库瞬间零延迟推送给仍连接的 SSE 客户端并自然返回关闭 HTTP 响应，消除 Uvicorn 停机超时强杀。
- **实测验证结果**：
  - 新增单元测试 [test_uvicorn_graceful_shutdown.py](tests/test_uvicorn_graceful_shutdown.py)（5 项），全量单测 `unittest discover -s server-python/tests -v` **115/115 OK**。
  - 新增真实 Uvicorn 进程 + 独立临时 PostgreSQL + 回环模拟模型验收脚本 `scripts/verification/verify_uvicorn_graceful_shutdown.py --pg-bin D:/PostgreSQL/bin` **4/4 PASS**（均不使用 `taskkill /F`）：
    1. **宽限期内自然结束（`grace=2s, hold=0.45s`）**：上游 `0.422s` 关闭，最后 SSE 事件为 `run.completed`，数据库 `COMPLETED`，用量账本结算 1 次，`Application shutdown complete` 待处理任务 `0`，退出码 `0`。
    2. **超过宽限期超时中断（客户端保持连接，`grace=2s`）**：上游在 `1.672s`（早于 `Application shutdown complete`）收到 EOF 关闭，客户端在正常断开前收到唯一一次 `run.interrupted`（`SERVICE_SHUTDOWN`）且无后续增量，数据库 `INTERRUPTED / SERVICE_SHUTDOWN`（仅 1 条 `run.interrupted`），用量账本结算 1 次，待处理任务 `0`，日志无 `GeneratorExit` / 超时强杀 / 未处理异常，退出码 `0`。
    3. **超过宽限期超时中断（客户端提前断开）**：上游 `1.672s` 收到 EOF，数据库 `INTERRUPTED / SERVICE_SHUTDOWN`，用量账本结算 1 次，待处理任务 `0`，退出码 `0`。
    4. **原生 `uvicorn` CLI 工厂入口（`python -m uvicorn main:create_app --factory --timeout-graceful-shutdown 2`）**：发送系统停机信号后客户端完整收到 `run.interrupted`，上游 `1.703s` 收到 EOF，数据库 `INTERRUPTED / SERVICE_SHUTDOWN`，日志无超时强杀或未处理异常。

### 2026-12-25 生产装配补齐、接口文档与跨平台打包修复、Java/Python 生产对照与上线前复验

围绕正式替换 Java 21 基线的生产准入要求，按顺序完成生产装配补齐、OpenAPI 与 Windows 打包修复、Java/Python 全量生产对照、原版 Vue 浏览器全流程验收、存量数据备份回滚/并发/SQL 剖析/多实例/停机演练及全量回归复跑。全程仅使用独立临时 PostgreSQL 16、合成数据与本地回环模拟服务，未修改原 Vue 业务源码与代理行为，未触碰现用 Java 服务、业务库或默认流量。

#### 一、生产装配补齐（标准启动零手工注入 `main:create_app`）

1. **知识库索引与检索生产装配（已修并验证；外部向量/模型集群待非生产真实联调）**
   - 新增 `server-python/service/deployment_config.py`（统一解析 Spring/YAML/JSON/环境变量部署配置，支持 `NEWPLATFORM_CONFIG_FILE` 与 `DB:<name>` AES-256-GCM 凭证解密）与 `server-python/service/knowledge_runtime.py`（`ProductionKnowledgeService` / `ProductionKnowledgeWorker`）。
   - `main.py` 在标准启动下自动从部署配置装配知识库后台索引 worker、LangChain 嵌入与多向量检索后端（覆盖普通知识库与自定义向量连接，支持 Qdrant / PGVector / Milvus / Weaviate / Elasticsearch），完整沿用发布版本、权限校验、索引换版、失败重试与旧索引隔离规则。
   - 新增集成测试 `server-python/tests/test_production_knowledge_assembly.py`（零参数 `create_app()` 通过标准启动配置连接回环模拟服务）。
2. **投资项目授权生产装配（已修并验证；真实 GIMS 待非生产联调）**
   - 对齐 Java `InvestmentProjectAuthorizationClient`：修正 `service/knowledge_extras.py` 中 `InvestmentProjectClient` 路由至真实 GIMS 协议（`POST /gims/rest/getPermissionLogic` 与 `GET /gims/rest/getProjectCodeAll`），并在 `main.py` 自动装配 `InvestmentProjectAuthorizer`。
   - 对齐 Java `AccessService.requireUse(scope, targetId)` 与 `CapabilityService`：`service/agent_runtime.py` 新增 `require_scope_use` 与 `_live_reachable`（员工通过已授权智能体透明使用底层绑定模型/知识库，不额外要求底层模型独立 `USE`），跳过 `TOOL(kind=KNOWLEDGE_POLICY)` 注册并规范化工具 `inputSchema`；`service/model_resources.py`、`service/knowledge_configuration.py` 与 `service/knowledge_runtime.py` 贯通策略资源绑定、实时项目权限校验、撤权即时拒绝与 GIMS 故障默认拒绝（`503 PROJECT_AUTH_UNAVAILABLE`）。
   - 新增集成测试 `server-python/tests/test_production_project_auth_assembly.py`。
3. **企业目录、应急登录与三源附件采集（已修并验证；真实 UserHub / GIMS / MIMS 待非生产联调）**
   - **企业目录**：标准启动从 `platform.userhub` + `DB:` 凭证自动装配 `UserHubHttp` 与 `DirectoryService`，从 `agent.external-api` 自动装配投资外部认证适配器（覆盖目录登录、组织同步、远端人员搜索、停用撤权与目录不可用 503）。
   - **应急登录**：接入 `platform.maintenance-login`（支持 `DB:<name>` 加密凭证引用），在 `disabled` + `prod` 下验证启停边界、HTTPS 强制要求（`403 HTTPS_REQUIRED`）、错误凭证（`401 INVALID_CREDENTIALS`）、`Cache-Control: no-store`、`HttpOnly; Secure; SameSite=Lax; Max-Age=3600` Cookie、注销即失效与成功日志 `userName=%s`。
   - **附件采集**：按 Java 已有三类来源全部装配采集器——**实际覆盖：`GIMS PROJECT`、`GIMS GLOBAL`、`MIMS`**。对齐 `AttachmentMigrationController` 部分失败写 `ATTACHMENT_MIGRATION_COLLECTION_COMPLETED` 审计、`AttachmentAutomationController` 定时任务按 `system-metal-attachments` / `system-investment-attachments` 分派并以内置管理员 `star` 入库，文件下载/预览接入 `project_authorizer` 支持实时项目撤权 403。
   - 新增集成测试 `server-python/tests/test_production_directory_maintenance_attachments.py`。

#### 二、接口文档、协议边界与 Windows 跨平台 Vue 发布打包修复

4. **OpenAPI Operation ID 唯一性与协议一致性修复（已修并验证）**
   - 在 `controller/external_login.py`、`controller/local_session.py`、`controller/operations_audits.py` 为共用处理函数的路由显式声明唯一 `operation_id`（`getExternalLoginTicket`、`postExternalLoginTicket` 等）；全量 **170 条 OpenAPI 操作 0 重复、0 Duplicate Operation ID 告警**。
   - 同步修复两项协议契约差异：`service/model_resources.py` 对齐 Java `ResourceService` 的 `AGENT` 顶层 `agentRole` 与 `invocation` 投射；`main.py` 注册全局 `StarletteHTTPException` 处理器对齐 Java `AuthenticationFilter`（未登录访问非白名单 `/api/*` 未知路径先返回 `401 UNAUTHENTICATED`，登录后返回 `404 NOT_FOUND`，非法方法返回 `405 METHOD_NOT_ALLOWED`，统一 `{code, message, traceId}` 包络）。
5. **Vue 发布打包跨平台修复（已修并验证）**
   - 重写 `web/scripts/package-dist.mjs`，改用纯 Node.js 标准库（`node:fs` + `node:zlib` + IEEE CRC32）直接输出标准 ZIP，彻底消除 Windows 缺少 `zip` 命令失败及 PowerShell `.NET ZipFile` 写入反斜杠路径分隔符的问题；强制写入 POSIX 正斜杠（`dist/...`）与 UNIX 权限，原子落盘至 `web/dist.zip`。原 `web/src/` 与 `web/vite.config.ts` 未改动。
   - 新增契约测试 `server-python/tests/test_openapi_and_packaging_contracts.py`（4 项，含 ZIP 中央目录二进制字节级零反斜杠校验）。

#### 三、可追溯 Java 基线对照、原版 Vue 浏览器验收、存量回滚与运维压测

- **可追溯 Java 21 基线**：`server/target/newplatform-server-1.0.0.jar`（大小 `192,543,269` 字节，SHA-256：`3A19AB1EEC8F5F3A7F8383DBFFB398F05CD04D7492404D9F1064AC516CE587A5`）。
- **新增 7 组生产模块 Java/Python 同场对照（`scripts/verification/verify_java_python_production_parity.py`）**：同场运行 Java 21 JAR 与 Python 标准启动 `uvicorn main:create_app --factory`，**7/7 全部一致 PASS**：`protocol`、`directory`、`knowledge`、`projectAuthAndChat`（含越权建库事务回滚、动态撤权与 GIMS 故障 503）、`disableAndAudit`、`maintenanceLogin`、`attachmentMigration`（三源采集入库、检索、原件下载 SHA-256 与重复采集幂等）。
- **原版 Vue 浏览器全流程实测 + 代理 HTTP 留证**：在独立端口隔离栈通过真实浏览器走完 **登录（17 项导航完整加载）-> 知识库（文档状态与向量检索命中 75%）-> 智能体 SSE 流式聊天（工具调用与完整答复）-> 工作流（画布渲染与调试运行）-> 管理操作（资源/角色/组织/运维概览与已纳链审计）**，全程零白屏与零异常 4xx/5xx；代理 HTTP 探针与浏览器端证据分别留存。
- **存量数据兼容、备份恢复、切回 Java 与运维指标演练（`scripts/verification/verify_operations_and_rollback_drill.py`）**：
  - **存量演练**：Java 21 写入存量模型/知识库/文件/聊天与 15 组织 30 员工 -> `pg_dump -Fc`（503,927 字节）-> `pg_restore` 精确指纹一致 -> 切流 Python 无损下载历史原件、检索存量向量、写入新文档与新对话 -> Python 重启后既有会话 Cookie 仍有效 -> **回滚切回 Java 21 后，Java 可直接识别 Python 签发的 Cookie、下载 Python 新增文件、检索 Python 新增知识并读取 Python 阶段聊天记录，审计链完整通过**。
  - **SQL 剖析与 N+1 优化**：首次剖析发现 `GET /api/resources`（28 条资源）存在 `iam_user`（28 次）与 `asset_favorite`（28 次）N+1 重复查询（总 71 条 SQL，136.9 ms）；在 `server-python/service/model_resources.py` 批量化预取 `published_map`、`author_map` 与 `favorite_ids` 后，同一接口复测降至 **12 条 SQL（降幅 83.1%）、重复 SQL 0 条、耗时 93.73 ms**；其余 `navigation`（5 SQL）、`kb_documents`（9 SQL）、`audit_records`（6 SQL）、`users_page1`（7 SQL）均 0 重复 SQL。
  - **并发与多实例单活保护**：10 并发混合负载（目录+向量检索+SSE 聊天）10/10 成功（avg 10.35s）；同库多实例启动时第 2 个实例被 PostgreSQL 单活锁安全拒绝（`exitCode=3`）。
  - **Windows 原生 CLI `Ctrl+Break` 退出码 3 评估**：实测 `python -m uvicorn main:create_app --factory` 收到 `CTRL_BREAK_EVENT` 后能完整完成优雅停机（`Application shutdown complete.` 且无 Traceback、客户端收到 `run.interrupted`、上游收到 EOF），但 Windows 原生信号处理器退出码为 **`3`**。该非零退出码在 Windows 服务管理器（SCM / NSSM / WinSW）与 `start.ps1`（`exit $LASTEXITCODE`）中会被判定为异常退出，可能误触发崩溃自动重启、告警或 CI/CD 停机步骤失败；建议在 Windows 服务包装层/发布脚本将受控停机触发的退出码 `3` 识别为正常停机并映射为 `0`，或使用受控 ASGI Server 包装入口替代裸 CLI 信号停机。

#### 四、本轮全量复验结果与未联调清单

| 验收套件 | 可复跑命令 | 最新实测结果 | 状态分类 |
| --- | --- | --- | --- |
| 静态字节码编译 | `& .cache/python-backend-venv/Scripts/python.exe -m compileall -q server-python` | EXIT 0 | 已修并验证 |
| Python 全量单元与生产集成测试 | `cd server-python; & ../.cache/python-backend-venv/Scripts/python.exe -m unittest discover -s tests -p "test_*.py" -v` | **122/122 OK**（含原 115 项 + 新增 7 项生产装配/OpenAPI/打包契约测试） | 已修并验证 |
| 30 组隔离 PostgreSQL 回归 | `& .cache/python-backend-venv/Scripts/python.exe scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin` | **30/30 PASS**（EXIT 0） | 已修并验证 |
| 9 组既有 Java/Python 对照 | `& .cache/python-backend-venv/Scripts/python.exe scripts/verification/verify_identity_sql.py --pg-bin D:/PostgreSQL/bin --workflow-java "C:/DevTools/jdk-21.0.13.1+2/bin/java.exe"` | **9/9 PASS**（EXIT 0） | 已修并验证 |
| 7 组生产模块 Java/Python 对照 | `& .cache/python-backend-venv/Scripts/python.exe scripts/verification/verify_java_python_production_parity.py` | **7/7 PASS**（EXIT 0） | 已修并验证 |
| 243 项前端 SSE 协议检查 | `cd web; npm run verify:sse` | **243/243 PASSED**（EXIT 0） | 已修并验证 |
| Vue 正式跨平台构建与打包 | `cd web; npm run build` | **EXIT 0**（2122 模块 + `web/dist.zip` 零反斜杠校验通过） | 已修并验证 |
| 原 Vue 代理端到端回归 | `& .cache/python-backend-venv/Scripts/python.exe scripts/verification/verify_frontend_e2e_success.py --pg-bin D:/PostgreSQL/bin` | **PASS**（EXIT 0） | 已修并验证 |
| 3 组迁移修复专项 | `& .cache/python-backend-venv/Scripts/python.exe scripts/verification/verify_migration_fixes_e2e.py --pg-bin D:/PostgreSQL/bin` | **3/3 PASS**（EXIT 0） | 已修并验证 |
| 4 组 Uvicorn 优雅停机专项 | `& .cache/python-backend-venv/Scripts/python.exe scripts/verification/verify_uvicorn_graceful_shutdown.py --pg-bin D:/PostgreSQL/bin` | **4/4 PASS**（EXIT 0） | 已修并验证 |
| 存量回滚与运维压测演练 | `& .cache/python-backend-venv/Scripts/python.exe scripts/verification/verify_operations_and_rollback_drill.py` | **7/7 演练 PASS**（EXIT 0） | 已修并验证 |
| 原版 Vue 真实浏览器 5 大场景 | 隔离原版 Vite 代理 + 标准 Python 后端浏览器巡检 | **5/5 PASS**（登录/知识库/SSE 聊天/工作流/管理，零 4xx/5xx） | 已修并验证 |
| 非生产真实外部依赖联调 | 需已授权的企业非生产内网环境（详见下表） | 本机无授权内网环境，未执行真实外部联调 | **已实现但待外部联调** |

**待非生产授权环境联调的具体依赖与验收步骤**：
1. **企业目录（UserHub）与外部 SSO（投资/门户票据）**：配置非生产 `platform.userhub.*`、`agent.external-api.*` 与 `DB:` 凭证 -> 验证真实工号登录、全量组织/人员同步、员工停用撤权、真实一次性票据签发兑换与防重放。
2. **投资项目授权（GIMS）与业务附件采集（GIMS PROJECT/GLOBAL + MIMS）**：配置非生产 `platform.investment-permission.*`、`platform.mims.base-url` 与 `attachment-automation.*` -> 验证项目候选查询、项目知识库权限隔离与撤权、三源增量/全量采集入库与原件下载。
3. **真实大模型、嵌入与多模态（LLM / Embedding / Vision / ASR / TTS）**：接入非生产模型网关与加密凭证 -> 验证 AgentScope 多步工具调用、LangChain 批量嵌入维度与真实 Token 计量结算。
4. **真实向量集群（Qdrant / PGVector / Milvus / Weaviate / Elasticsearch）**：指向非生产目标向量库 -> 验证海量切片 upsert、换版旧代清理、过滤检索召回及异常恢复。
5. **真实 Docling 文档解析与对象存储（S3/MinIO）**：配置非生产 `platform.knowledge.docling.*` 与 `platform.files.backend=s3` -> 验证复杂 PDF/Office/扫描件解析、Range 断点下载与对象存储回滚兼容。
6. **脱敏存量生产数据副本演练**：对脱敏后的真实业务库副本执行 `pg_dump/pg_restore`、启动 Python 只读/灰度流量核验历史资产与文件、验证单活锁及一键切回 Java 21，并在目标 Windows 服务管理器（或 Linux systemd）下验证停机退出码处置与 Nginx SSE 透传。

### 2026-12-25（第二批）四线并行补齐：MIMS 补采游标、S3/MinIO 与金属图纸视觉索引、Docling PDF 超时与分段耗时、Windows 优雅停机退出码 0

承接第一批生产装配记录，本批次并行补齐 4 项生产对齐与运维能力；以下均**严格区分本地模拟验证（独立临时 PostgreSQL + 本地回环替身 + Java 21 基线 JAR）与真实非生产外部待联调项**，不覆盖任何历史验证结论。

#### 一、任务 A：MIMS 补采游标窗口隔离与防漏采（严格对齐 Java `AttachmentMigrationService` / `MimsAttachmentCollector`）
- **改动文件**：新建 `server-python/service/mims_cursor.py`、`server-python/tests/test_mims_cursor_window.py`；由共享附件模块统一接入 `server-python/service/attachment_sources.py`。
- **修复内容**：
  - 复现现状缺陷：显式传入 `mimsFrom` 手动补采时，原逻辑错误覆盖并推进共享游标 `kb_attachment_target('MIMS', '').cursor_time`，导致后续定时同步漏采早期附件。
  - 修复实现：`parse_mims_time` 入口单次校验 19 位 `yyyy-MM-dd HH:mm:ss`（非法抛 `400 MIMS_SCAN_DATE_INVALID`）；`resolve_mims_window` 保证显式 `mimsFrom` 独立扫描、不读水位不回退，定时/增量同步读取水位并回退 120 秒（下界 `1970-01-01 00:00:00`）；`MimsScanProgress` 与 `is_mims_dwg` 仅在合法空页后置 `complete=True` 并计入已跳过下载的 DWG 最大时间；`advance_mims_cursor` 仅在完整无错、无 `limitPerKind`、非显式 `mimsFrom` 且非空最大时间时在 `attachment-target:MIMS:` 锁下单调推进游标。
- **本地模拟实测结果**：
  - 命令：`cd server-python; & ../.cache/python-backend-venv/Scripts/python.exe -m unittest tests.test_attachment_migration tests.test_mims_cursor_window -v`
  - 结果：**7/7 OK**（`test_attachment_migration` 2/2 + `test_mims_cursor_window` 5/5），覆盖无水位手动补采不污染共享游标、120s 重叠回看、多页/翻页 500/重复整页/`limitPerKind` 拦截不推水位、全 DWG 批次推进游标、以及下载失败重启续跑与幂等。
- **SQL 性能检查**：SQLAlchemy `before_cursor_execute` 实测单次定时增量同步，游标读取 SQL **1 次**、游标推进 SQL **1 次**（无循环内查询/写入，符合单模板 `<= 5` 次要求）。

#### 二、任务 B：S3/MinIO 原件存储、显式重建与对账、MIMS 金属监督图纸视觉索引与 `NO_FACTS` 终态
- **改动文件**：
  - 新建：`server-python/service/file_storage.py`（纯标准库 + `httpx` 实现 AWS SigV4 `AWS4-HMAC-SHA256`、`If-None-Match: *` 条件写与 `409/412` 重试、写后回读核验长度与 SHA-256、兼容 `file_write_job` 与 `file_object` 元数据）、`server-python/service/metal_drawing.py`（加载 `prompts/mims-drawing/v1/{system,region,page}.txt` 与 Java `prompt_hash` 字节一致、七章校验与 `INVALID_OUTPUT` 覆盖重试、短事务读写 `kb_metal_page_report` 复用 `VALID` 报告与 `NO_FACTS` 判定）、`server-python/tests/test_attachment_s3_metal_rebuild.py`。
  - 修改：`server-python/service/deployment_config.py`（补齐 `platform.files.s3.*` 与 `NEWPLATFORM_FILES_S3_*`）、`server-python/service/knowledge_documents.py`、`server-python/service/personal_files_and_memory.py`、`server-python/controller/local_session.py`、`server-python/main.py`、`server-python/service/knowledge_runtime.py`、`server-python/service/local_knowledge_index.py`、`server-python/service/knowledge_worker.py`、`server-python/service/knowledge_jobs.py`、`server-python/service/attachment_sources.py`、`server-python/service/attachment_migration.py`。
- **本地模拟实测结果（含真实 Java 21 基线 JAR 回滚互通）**：
  - 命令：`cd server-python; & ../.cache/python-backend-venv/Scripts/python.exe -m unittest tests.test_attachment_s3_metal_rebuild -v` 及 6 套关联回归测试。
  - 结果：`test_attachment_s3_metal_rebuild` **3/3 OK**，关联 6 套回归 **27/27 OK**。覆盖：`platform.files.backend=s3` 上传/下载/Range `206`/`416`/HTML 水印不改 S3 原件/三源采集直写 S3/远端篡改 `502 FILE_INTEGRITY_FAILED`/GIMS 撤权 403；项目 `reconcile` 阶段缺失告警与孤立来源清理；Embedding 升级 `409 ATTACHMENT_EMBEDDING_REBUILD_REQUIRED` 与显式 `rebuild:true` 全量重建（含清单外现存文档）及向量点数对账补建；MIMS 2 页 PDF 视觉识读、`INVALID_OUTPUT` 落库与重试覆盖、`rebuild` 零次重调视觉模型复用 `VALID` 报告、空白图纸 `NO_FACTS` 终态；**Java 21 基线 JAR 回滚直连同一临时 PG 与回环 S3 成功下载 Python 写入 S3 的原件（SHA-256 一致）、读出 `INDEXED`/`NO_FACTS` 状态、命中 MIMS 事实，且 Java 触发 retry 复用 Python 写入的 `kb_metal_page_report`（视觉模型调用 0 次）**。
- **SQL 性能汇报**：单文件上传/下载/预览同模板 SQL 均 `<= 2` 次，S3 IO 全在数据库锁/事务外；批量接口 `POST /api/knowledge-attachment-migrations`（`service/attachment_sources.py` `accept()` / `_rebuild_existing()`）按件短事务执行，当单批件数 `N > 5` 时单件检查/入库模板执行 `N` 次且批量外网下载+S3 写入预计超 5 秒（后续可在 `accept()` 复用目标库快照并以调度队列分页派发）；后台 `MetalDrawingParser.parse` 按页独立短事务读写 `kb_metal_page_report`（页数 `P > 5` 时按页执行以换取中途失败续跑不重调视觉模型，不阻塞 HTTP 接口）。

#### 三、任务 C：Docling PDF 超时判定修复、6 段耗时记录与双模式验证脚本
- **改动文件**：
  - 修改：`server-python/service/docling_parser.py`（修复慢流分块响应突破 `request_timeout_seconds` 整次请求硬超时、收紧 poll/result 剩余预算超时、归类 `socket.gaierror`/`ConnectionRefusedError` 为未建连 `DOCLING_UNAVAILABLE` + `NOT_SUBMITTED`、空环境变量安全回退默认值，并补充全链路结构化分段耗时 `submitMs`/`pollMs`/`fetchMs`/`totalMs` 写入 `state["timings"]`、`last_timings`、`timings_out` 与脱敏日志）。
  - 新建：`server-python/tests/test_docling_pdf_timeouts.py`（8 项专项单测）、`scripts/verification/verify_nonprod_and_pdf_pipeline.py`（`--mode local` 本地闭环与 `--mode nonprod --config <已授权配置>` 非生产检查双模式脚本，内置私有/生产配置名安全拒绝护栏）。
- **本地模拟实测结果（非真实外部联调）**：
  - 单测：`cd server-python; & ../.cache/python-backend-venv/Scripts/python.exe -m unittest tests.test_docling_pdf_timeouts tests.test_rag_graph_memory tests.test_knowledge_extras tests.test_production_knowledge_assembly -v` -> **27/27 OK**。
  - 双模式本地闭环：`& .cache/python-backend-venv/Scripts/python.exe scripts/verification/verify_nonprod_and_pdf_pipeline.py --mode local` -> **EXIT 0（全部 PASS）**。
    - 3 份真实结构 PDF（`pypdf` 校验）6 段耗时实测（单位：ms）：

      | 样本类型 | 页数 | 切片 | submitMs | pollMs | fetchMs | embedMs | vectorWriteMs | dbCommitMs | E2E |
      | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
      | 真实文字层PDF (`text_layer_report.pdf`, 1173B) | 2 | 2 | 62 | 328 | 47 | 94 | 1656 | 47 | 3811 |
      | 纯图片扫描件PDF (`scanned_image_only.pdf`, 1477B) | 2 | 2 | 78 | 375 | 47 | 15 | 1125 | 16 | 2827 |
      | 多页大PDF (`large_multipage_spec.pdf`, 31305B) | 16 | 120 | 94 | 344 | 47 | 201 | 2470 | 141 | 4398 |

    - 4 类故障注入与恢复全部 PASS：瞬时 503 自动重试恢复（`postCount=1, queryFailures=2`）、提交慢流超时 `DOCLING_SUBMISSION_UNKNOWN` + `state=UNKNOWN` + `/retry` 拦截 `409`（`postCount=1`）、轮询超时 `DOCLING_TIMEOUT` 后显式 `/retry` 续查原 `taskId` 恢复（`postCount=1`）、取回超时 `DOCLING_TIMEOUT`（`state=success`）后显式 `/retry` 续查原 `taskId` 恢复（`postCount=1`）。
    - **Java 21 基线 JAR 回滚读取 PASS**：复用 Python 会话 Cookie、3 份真实 PDF 均 `INDEXED` 且下载 SHA-256 逐字节一致、3 份真实 PDF 与 3 份故障恢复 PDF 向量检索全命中、`/api/operations/audit-integrity` HTTP 200。
- **真实非生产联调状态（严禁以本地模拟冒充）**：
  - 命令：`& .cache/python-backend-venv/Scripts/python.exe scripts/verification/verify_nonprod_and_pdf_pipeline.py --mode nonprod` -> EXIT 0，`realNonprodVerified=false`（传入 `config/credentials.local.yml` 被护栏拒绝 EXIT 1）。
  - 7 项外部系统（`UserHub`、`SSO`、`GIMS`、`MIMS`、`ModelGateway`、`VectorStore`、`Docling`）当前本机均缺少已授权非生产地址/凭证/脱敏样本，全部如实输出 **`SKIPPED_NO_AUTHORIZED_ENV`** 及缺口清单。

#### 四、任务 D：Windows 受控优雅停机退出码 `0` 与异常非零保真
- **改动文件**：新建 `server-python/service/uvicorn_runner.py`、`server-python/tests/test_windows_graceful_exit.py`；修改 `server-python/start.ps1`（保留 UTF-8 with BOM）、`server-python/service/text_chat_recovery.py`、`scripts/verification/verify_uvicorn_graceful_shutdown.py`。
- **修复内容**：
  - 定位裸 `uvicorn` 收到 Windows `CTRL_BREAK_EVENT` 返回退出码 `3` 的根因（Uvicorn `capture_signals()` 退出时回放信号触发 Windows CRT `_exit(3)`，以及 PowerShell 5.1 默认拦截 `CTRL_BREAK_EVENT` 进入 `[DBG]:` 调试器）。
  - `ManagedUvicornServer` 接入 `start.ps1`（含外层 Win32 `SetConsoleCtrlHandler` 透传），在受控停机信号（`SIGBREAK`/`SIGINT`/`SIGTERM`）下完成 `ChatShutdownRegistry` 宽限期排空并优雅返回退出码 **`0`**，同时严格保真配置非法（`1`）、数据库不可达与端口占用（`3`）、运行期崩溃（`1`）、PostgreSQL 文本聊天单活锁拒绝（`3`）等**非零退出码**。
- **本地模拟实测结果**：
  - 单测：`cd server-python; & ../.cache/python-backend-venv/Scripts/python.exe -m unittest discover -s tests -p "test_*graceful*.py" -v` -> **19/19 OK**（既有 5 项 + 新增 14 项）。
  - 端到端：`& .cache/python-backend-venv/Scripts/python.exe scripts/verification/verify_uvicorn_graceful_shutdown.py --pg-bin D:/PostgreSQL/bin` -> **9/9 PASS**（含 `start.ps1` UTF-8 BOM 与 PowerShell 5.1 AST 0 错误、宽限期内自然完成退出码 `0`、超时在线/离线优雅中断退出码 `0` 且上游 EOF 早于停机完成零残留任务/零 `GeneratorExit`、以及非法配置 `1` / 库不可达 `3` / 运行崩溃 `1` / 双实例单活锁拒绝 `3` 全部保真）。

#### 五、本批次明确待验证项（真实非生产环境）
1. **7 大外部系统真实非生产联调**（UserHub、SSO、GIMS、MIMS、模型网关、向量集群、Docling 含真实扫描件/大 PDF）：具备已授权非生产脱敏配置后，执行 `verify_nonprod_and_pdf_pipeline.py --mode nonprod --config <已授权非生产配置>`。
2. **真实 MinIO/S3 与真实视觉大模型网关**：验证生产级对象存储桶策略、真实金属监督 CAD/扫描图纸分块识读质量（如生产 MIMS 含大量纯矢量 PDF，建议在目标环境评估补充 `pypdfium2` 或外接统一渲染服务）。
3. **目标 Windows 服务管理器宿主（SCM / NSSM / WinSW）**：在真实 Windows 服务注册环境下执行服务停止/重启实操演练，核对退出码 `0` 与异常故障自动拉起行为。

### 2026-12-25（第三批）Docling 整次 HTTP 请求硬超时缺陷彻底修复与独立回环回归

承接第二批任务 C，复现并彻底修复旧同步 `httpx.Client` 在“单段耗时未超限但跨阶段总耗时超限”场景下无法准时切断请求的硬超时缺陷（不覆盖第二批历史记录）。

- **缺陷复现与代码根因**：
  - 旧实现 `server-python/service/docling_parser.py` `_request_json` 使用同步 `httpx.Client.stream(..., timeout=httpx.Timeout(T))`，该参数仅作用于单次 socket 读写空闲而非整次请求总超时；应用层 `self._clock() > req_deadline` 仅在 `iter_bytes()` 收到 chunk 后才被执行。
  - 修复前本地回环实测（`request_timeout_seconds=1.0`）：
    - `0.62s` 发响应头 + `0.62s` 发正文：旧实现 `submitMs=1250ms`（外层耗时 `1.594s`）才在收到正文 chunk 后中断；
    - `0.62s` 发响应头 + `2.0s` 发正文：旧实现 `submitMs=1656ms`（外层耗时 `1.922s`），因发头后读空闲超时重新按 `1.0s` 计时。
- **核心改动**：
  - `server-python/service/docling_parser.py`：
    - `_compute_effective_timeout` 为整次请求建立单一 `self._clock()`（默认 `time.monotonic`）截止时间，受 `min(request_timeout_seconds, global_deadline - now)` 约束，覆盖 `submit`、`poll`、`result` 全部三阶段。
    - 默认真实网络路径与外部注入 `httpx.AsyncClient` 切换为 `httpx.AsyncClient` + `asyncio.wait_for(..., timeout=effective_timeout)`，全阶段覆盖**建连 + 上传请求体 + 等待响应头 + 分段慢流正文 + 读空闲**；到期主动取消协程并由 `async with client.stream(...)` 立即关闭底层连接，严禁以易泄露阻塞工作线程的 `ThreadPoolExecutor` 硬扛超时。
    - 通过 `httpcore` `extensions={"trace": _trace}` 精准区分建连阶段超时（`DOCLING_UNAVAILABLE` / `NOT_SUBMITTED`）与发送后超时（`DOCLING_SUBMISSION_UNKNOWN` / `UNKNOWN`），完整保留既有防盲目重发、`DOCLING_TIMEOUT` 保留 `taskId` 续查、503 重试、响应容量上限、独立权限复核与 6 段分段计时契约。
    - 兼容同步调用上下文：无运行事件循环时复用 `parse()` 级 `asyncio.Runner` + `AsyncClient`；已有运行事件循环时通过短生命周期独立事件循环线程运行 `asyncio.Runner` 并在完成或超时取消后立即 `join()` 回收（零线程泄露、零 `GeneratorExit`/`ResourceWarning`）；同时保留对外部注入同步 `httpx.Client`（如 `MockTransport` 单测）的兼容。明文 `http://`（禁重定向）跳过无关 SSL 根证书加载，`https://` 复用标准校验 `SSLContext`。
  - `server-python/tests/test_docling_pdf_timeouts.py`：新增 `0.62s+0.62s` 跨头/体硬超时、16MB 上传阻塞零线程泄露、已有事件循环内同步调用零告警及 poll/result 全局预算收敛与续查 4 项专项回归用例，并收紧慢流超时上限断言。
  - `server-python/tests/test_docling_hard_timeout_regression.py`（独立回归验收套件，10 项用例）：全面覆盖 Codex 1s submit/poll/result、正常全链路、分段慢流、短剩余全局预算、全真实时钟预算收敛、建连/响应头/读空闲超时、连续 5 次超时服务端 EOF 与零线程/资源泄漏、同 `parse()` 连接池隔离。
- **修复后实测对比与全量复跑结果（均为本地回环与临时 PostgreSQL 实测，不含真实非生产外部联调）**：
  - `.cache/python-backend-venv/Scripts/python.exe -m compileall -q server-python` -> **EXIT 0（PASS）**
  - `$env:PYTHONPATH='server-python'; .cache/python-backend-venv/Scripts/python.exe -W default -m unittest tests.test_docling_hard_timeout_regression tests.test_docling_pdf_timeouts tests.test_rag_graph_memory -v` -> **35/35 PASS**（28.317s，零 `ResourceWarning`/`RuntimeWarning`）
  - 独立回环回归实测表（`test_docling_hard_timeout_regression.py`，10/10 PASS）：

    | 场景 | 配置 / 注入延迟 | 实测耗时 | 错误码 / 状态 / 断言 |
    | --- | --- | --- | --- |
    | Codex 1s submit | `request_timeout=1.0`, 0.62s 头 + 0.62s 体 | `submitMs=1015ms`（旧实现 `1250ms`） | `502 DOCLING_SUBMISSION_UNKNOWN` / `UNKNOWN`，禁盲目重发 `409` |
    | Codex 1s poll | `request_timeout=1.0`, 0.62s 头 + 0.62s 体 | 单次 poll `1030ms`，总预算 `2000ms` | `504 DOCLING_TIMEOUT` 保留 `taskId`，续查成功（POST=0） |
    | Codex 1s result | `request_timeout=1.0`, 0.62s 头 + 0.62s 体 | 单次 result `~1031ms`，总预算 `2000ms` | `504 DOCLING_TIMEOUT` / `success` 保留 `taskId`，续查成功（POST=1） |
    | 正常全链路 | 合成 2 页 PDF, submit->poll(2)->result | 全链路走通，6 段耗时齐全 | 解析出标题与 2 页正文，`X-Api-Key` 未泄露 |
    | 分段慢流正文 | `request_timeout=1.0`, 每 0.25s 发 8B | `submitMs=1015ms` | `502 DOCLING_SUBMISSION_UNKNOWN` / `UNKNOWN` |
    | 短剩余全局预算 | `request_timeout=5.0`, 全局剩余 `0.5s` | `0.42~0.68s` 截断 | `504 DOCLING_TIMEOUT` 保留 `taskId` |
    | 全真实时钟预算收敛 | 总预算 `3.0s` (submit 1265ms + poll 1313ms) | `fetchMs=437ms`, `total=3014ms` | `504 DOCLING_TIMEOUT`，按剩余预算截断 |
    | 建连/响应头/读空闲 | 建连 `1.0s` & `0.5s` 预算 / 响应头 / 读空闲 | 建连 `1015ms`(& `~0.5s`), 响应头 `1016ms`, 读空闲 `1000ms` | 建连 `DOCLING_UNAVAILABLE`/`NOT_SUBMITTED`；后两项 `DOCLING_SUBMISSION_UNKNOWN` + 服务端及时 EOF |
    | 连续 5 次超时无泄漏 | 3 次主线程同步 + 2 次事件循环内同步 | 均 `1000~1016ms` | 5/5 服务端及时 EOF，零 `docling` 线程残留，`active_count` 不涨，零告警/未捕获异常 |
    | 同 parse 连接池隔离 | 首次 poll 跨头体硬超时 -> 第 2 次正常 | 首次 `1062ms` 取消，后续正常恢复 | 无半闭连接污染，`queryFailures=1` |

  - `.cache/python-backend-venv/Scripts/python.exe scripts/verification/verify_nonprod_and_pdf_pipeline.py --mode local` -> **EXIT 0（全项 PASSED）**：
    - 真实文字层 PDF（2 页/2 切片）：submit 94 / poll 406 / fetch 32 / embed 78 / vecWr 937 / dbCmt 32 / E2E 2300 ms
    - 纯图片扫描件 PDF（2 页/2 切片）：submit 47 / poll 344 / fetch 47 / embed 16 / vecWr 828 / dbCmt 0 / E2E 2014 ms
    - 多页大 PDF（16 页/120 切片）：submit 93 / poll 329 / fetch 31 / embed 233 / vecWr 1658 / dbCmt 78 / E2E 2939 ms
    - 4 类故障注入恢复 + Java 21 基线 JAR 回滚读取（3 样本、Session Cookie、审计完整性 200）：全项 PASSED。
- **未验证项**：真实非生产 Docling 服务集群（含真实大文件网络传输与 HTTPS 证书链）端到端超时联调仍待具备授权非生产环境后执行 `verify_nonprod_and_pdf_pipeline.py --mode nonprod --config <已授权非生产配置>`。

### 2026-12-25（第四批）补齐外部注入同步真实网络 `httpx.Client` 硬超时与消除测试全局线程计数竞态

承接第三批记录，补齐外部注入真实网络同步 `httpx.Client` 路径的整次硬超时强制断开能力，并消除超时测试套件在全套执行中依赖全局 `threading.active_count()` 引起的线程竞态（不覆盖第三批历史结论）。

- **问题复现与根因**：
  - **同步 `httpx.Client` 硬超时缺口**：第三批默认无外部客户端路径已切换 `httpx.AsyncClient` + `asyncio.wait_for`，但当调用方显式注入真实网络同步 `httpx.Client` 时，`_request_json_sync` 仍仅依赖单次 socket 读写超时与应用层 `iter_bytes()` 后置检查；复现脚本 `.cache/codex-docling-deadline.py`（配置 `timeout_seconds=1`，服务端 `0.62s` 发响应头 + `0.62s` 发正文）在修复前耗至 `1.250s` 才触发 `DOCLING_SUBMISSION_UNKNOWN` 并导致断言失败。
  - **测试线程竞态**：`server-python/tests/test_docling_pdf_timeouts.py` 中 `test_sync_parse_inside_running_event_loop_enforces_hard_timeout_cleanly` 与 `test_upload_stall_hard_timeout_cancels_and_releases_without_leaking_threads`（以及回归套件 `test_09`）原先依赖 `threading.active_count() == threads_before`，全套单测连续运行时前序测试的 daemon/handler 线程延迟退出会导致 `active_count` 下降触发偶发 `2 != 3` 误报。
- **核心改动**：
  - `server-python/service/docling_parser.py`（`_request_json_sync`）：
    - 为外部注入的真实同步 `httpx.Client`（非 `MockTransport`）建立单一 `self._clock()` 截止时间双重控制：经 `httpcore` `extensions={"trace": _trace}` 在 `connect_tcp`/`start_tls` 完成与 `http11`/`http2` 各 `.started` 阶段登记活动 `network_stream`（含通过 `transport._pool._requests` 解析复用的 keep-alive 连接），并按剩余时间收紧 `request.extensions["timeout"]`（跳过 `response_closed.started` 避免干扰连接清理）；同时启动 `docling-sync-deadline` watchdog 定时器，到期在锁保护下主动 `shutdown(SHUT_RDWR)` + `close()` 断开当前活动底层流，立即唤醒阻塞在 `recv()`/`send()`/`start_tls()` 的同步调用。
    - 退出 `with client.stream(...)` 归还 keep-alive 连接池前先加锁检查 `timed_out` 并置 `finished = True`，杜绝误关已归还连接；`finally` 中 `cancel()` + `join()` 回收定时线程（零僵尸线程）；`MockTransport` 保持零额外线程开销且兼容假时钟；完整保留建连超时 `DOCLING_UNAVAILABLE`/`NOT_SUBMITTED`、发送后超时 `DOCLING_SUBMISSION_UNKNOWN`/`UNKNOWN`、poll/result 超时 `DOCLING_TIMEOUT` 保留 `taskId` 续查等既有契约。
  - `server-python/tests/test_docling_pdf_timeouts.py`（13 用例）：全部移除全局 `threading.active_count()` 相等断言，改为 `set(threading.enumerate())` 线程身份差集 + `docling-*` 线程名硬断言 + 显式 `join()` 本测试服务端 handler/serve 线程，并新增上传超时服务端断连校验及 `test_injected_sync_client_hard_timeout_disconnects_and_reuses_client`（覆盖新连接、keep-alive 复用连接及慢流 trickle 1s 硬超时、服务端 `select` 观测断开与同一同步 `httpx.Client` 立即可复用）。
  - `server-python/tests/test_docling_hard_timeout_regression.py`（15 用例）：将 `test_09` 线程断言升级为 `set(threading.enumerate())` 差集 + 服务端 worker `join()`，新增 `test_11`~`test_15` 覆盖注入真实同步 `httpx.Client` 的 submit/poll/result 跨头体 1s 硬超时与续查、服务端断开/EOF 观测、同一客户端立即可复用、分段慢流、短剩余全局预算、TLS 建连超时及连续 4 轮超时+keep-alive 复用交替零泄漏。
- **完整复跑命令与实测结果（环境：`.cache/python-backend-venv/Scripts/python.exe`、`httpx 0.29.0`、`httpcore 1.0.9`，本地回环与临时 PostgreSQL，不含真实非生产外部联调）**：
  - `python -m compileall -q server-python`：**EXIT 0（PASS，`0.324s`）**。
  - `python .cache/codex-docling-deadline.py`（修复前 `elapsed=1.250s` FAIL -> 修复后初次核验 + 连续 3 轮共 4 次）：`elapsed=1.000s / 1.016s / 1.016s / 1.016s`，均输出 `code=DOCLING_SUBMISSION_UNKNOWN` 与 `PASS subsequent request`（wall `3.327s / 3.266s / 3.366s`）。
  - 连续 3 轮 `$env:PYTHONPATH='server-python'; python -W default -m unittest tests.test_docling_pdf_timeouts tests.test_docling_hard_timeout_regression -v`（28 用例 = 13 + 15）：
    - Round 1：**28/28 OK**（`46.846s`，wall `48.476s`，零 Warning）；
    - Round 2：**28/28 OK**（`47.316s`，wall `48.940s`，零 Warning）；
    - Round 3：**28/28 OK**（`47.399s`，wall `48.819s`，零 Warning）。
  - 全套单测 `$env:PYTHONPATH='server-python'; python -W default -m unittest discover -s tests -p "test_*.py" -v`：**172/172 OK**（`280.890s`，wall `290.990s`，退出码 `0`）；其中 `test_sync_parse_inside_running_event_loop_enforces_hard_timeout_cleanly` 在全套上下文 100% 通过（`submitMs=1016`），外部无关后台线程退出干扰验证 2/2 PASS。
  - `$env:PYTHONPATH='server-python'; python -W default -m unittest tests.test_rag_graph_memory -v`：**13/13 OK**（`0.488s`，wall `2.468s`）。
  - `python scripts/verification/verify_nonprod_and_pdf_pipeline.py --mode local`：**EXIT 0（wall `64.767s`，全项 PASSED）**：本地模拟 3 类真实结构 PDF（文字层 E2E `1880ms`、扫描件 E2E `1716ms`、16 页大 PDF E2E `2639ms`）、4 项故障注入与续查恢复及 Java 21 回滚兼容校验（`sessionCookieCompatible: true`、`recoveredFaultPdfsReadableInJava: true`、`auditIntegrityStatus: 200`）全部通过。
- **未验证项**：真实非生产 Docling 集群及外部网络 HTTPS 证书链下的同步/异步超时端到端联调仍待授权非生产环境后执行 `verify_nonprod_and_pdf_pipeline.py --mode nonprod --config <已授权非生产配置>`。
