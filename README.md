# 企业级 AI 智能体平台

面向集团及子公司的独立 B/S 平台，将模型、工具、Skill、MCP、知识库和工作流组合为可发布、可授权、可追溯的智能体能力。员工使用聊天工作台完成问答、资料分析和业务任务，业务系统可通过 API Key 接入。

后端采用单个模块化 JAR，前端采用独立 Vue 应用，不依赖旧平台的 Java 模块或前端工程。本文是当前代码的项目入口；早期 V0.2 设计与专题验收记录仍保留，但不代表当前环境已经部署或再次验收。

**文档导航**：[文档索引](docs/README.md) · [系统架构](docs/ARCHITECTURE.md) · [开发指南](docs/DEVELOPMENT.md) · [部署与配置](docs/DEPLOYMENT.md) · [接口契约](docs/API.md) · [开发规范](docs/standards/README.md) · [变更记录](docs/CHANGELOG.md)

**对话式资源创建（STAR-5）**：[原实施与验证边界](docs/对话式资源创建/03-实施记录.md) · [冻结矩阵及原输入清单](docs/对话式资源创建/04-验证与输入清单.md) · [返修独立复审](docs/对话式资源创建/06-返修复审与验收记录.md) · [当前隔离联调](docs/对话式资源创建/07-隔离联调记录.md)。当前是未提交实现，未部署到既有业务环境；新空库执行完整002→005→006，新增类型化关系修复预览外键阻断，Run写入统一快照锁序修复计量死锁。正确新包已有19项真实本地HTTP/SQL、Chrome创建闭环及Run重启证据，新摘要独立锁序/事务实跑与最终验收边界见[统筹续办记录](docs/对话式资源创建/08-统筹续办验证记录.md)。真实外部模型及完整业务矩阵仍未验收，不以构建或受控提供者代替。可复跑本地检查：`bash scripts/verification/resource_creation/verify-no-services.sh`（需 JDK 21、已验证的 Node 23.11 环境及公共依赖下载条件，不启动业务服务）。

数据库层续办检查及隔离边界见[统筹续办验证记录](docs/对话式资源创建/08-统筹续办验证记录.md)。本机 Docker 已缓存适用镜像时，可运行 `bash scripts/verification/resource_creation/verify-sql-isolated.sh`；它仅新建并清理无网络临时容器，不连接既有业务库。该验证不代表应用、真实模型或浏览器已验收。

默认聊天固定使用“问答与资源创建”，可发起 HTTP 请求、智能体、工具、知识库、业务 Skill 和自动化创建。智能体页“新建智能体”旁提供“让智能体帮我创建”，各资源仍可手动新建。先描述需求，默认智能体按资源类型加载对应指引。修改并更新预览后明确确认，五类资源保存草稿，计划保存为未启用。需要有 USE 的已发布可用模型与相应创建资格。既有对话式创建部署前核对 005→006，新增 HTTP 请求对话创建依赖 018。 [内置 Skill 导航](server/src/main/resources/builtin-skills/resource-creation/SKILL.md) · [默认聊天创建 HTTP 请求](docs/HTTP请求能力设计.md#在默认聊天创建)

## 核心能力

| 能力       | 内容                                         | 关键边界                               |
|----------|--------------------------------------------|------------------------------------|
| 智能工作台    | 默认聊天、专属智能体、多轮会话、附件、历史、流式回答、运行轨迹、停止与重连      | 断开观察不等于取消运行；重连不重复执行                |
| 智能体与能力建设 | 提示词、模型、HTTP 请求能力及引用工具、Java 工具、固定脚本、原生 Skill、MCP、联网搜索 | 运行使用发布版本与冻结依赖，不执行任意模型生成脚本          |
| 知识与个人材料  | 文档解析、向量检索、图谱、个人记忆、文件与成果                    | 知识使用权、原文读取权和个人文件权分别校验              |
| 工作流与计划   | 可视化流程、人工交互、定时与手动触发                         | 人工响应和触发保持幂等，不自动重放外部副作用             |
| 企业授权     | 组织、平台角色、资源包、个人或组织分配、菜单                     | 菜单可见不代替 API 授权；当前不提供单资源直接授权        |
| 开放与治理    | API Key、业务接口全开放与资源级校验、调用审计、模型用量、配额和分类归档    | Key 仅使用绑定包中的有效已发布资源，不继承管理角色或身份目录权限 |

典型链路：配置能力 → 保存草稿 → 发布版本并冻结依赖 → 通过角色或资源包分配 → 工作台/API 执行 → 查看运行、用量和审计。具体规则见 [系统架构](docs/ARCHITECTURE.md)。

**HTTP 请求能力**：在「能力目录 → HTTP 请求」维护只读 GET/POST/HEAD/OPTIONS，保存后预览、试跑并发布；工具和自动化任务引用固定版本，新 HTTP 请求计划默认停用。独立凭证由服务端按资源及地址加密管理，GIMS 签名仅供真人平台管理员使用同源业务查询接口，接口路径可更换。部署前须在 016 后应用 [017 增量](db/017_http_request_capability.sql)，并登记 `platform.http-requests.allowed-origins` 精确源。用法见 [HTTP 请求能力指南](docs/HTTP请求能力设计.md)，权限及接口见 [接口契约](docs/API.md#17-独立-http-请求能力)，配置和迁移边界见 [部署说明](docs/DEPLOYMENT.md#14-http-请求能力-017-增量)。

## 技术栈与目录

| 目录 | 职责与技术 |
| --- | --- |
| `server/` | Java 21、Spring Boot 4.0.4、WebFlux、MyBatis；AgentScope 2.0.4 执行智能体，Spring AI 2.0.1 处理 Embedding 等能力 |
| `web/` | Vue 3、TypeScript、Vite；工作台与管理页面共用同一个应用，通过 SSE 接收运行事件 |
| `db/` | PostgreSQL 关系表 DDL、增量 SQL 和历史结构快照；保留 PostgreSQL 9.2 兼容约束 |
| `scripts/` | 构建、启动、停止、离线迁移和专项验证 |
| `business-tools/`、`business-skills/` | 固定业务计算脚本、参数 Schema 和业务 Skill 材料 |
| `config/` | 凭证主密钥配置模板；本地真实配置不提交 |
| `docs/` | 当前架构、指南、规范、变更记录及历史专题材料 |
| `evidence/` | 构建日志、接口结果、截图等本地证据，默认被 Git 忽略；交付时需单独附证据或摘要 |
| `runtime/`、`.cache/` | 私有环境、临时工作区、日志、PID 和依赖缓存，不纳入版本控制 |

默认文件正文存入 PostgreSQL，可显式选择 S3；知识向量索引支持 Qdrant、Milvus、Weaviate、PostgreSQL（pgvector）和
Elasticsearch，个人记忆继续使用
Qdrant。知识库新建默认读取服务端连接配置，也可显式选择自定义，详见[向量连接](docs/知识库向量连接.md)。模型、用户中心、HTTP/MCP
和对象存储按环境配置，不随源码自动提供。版本以 [后端 POM](server/pom.xml)、[前端清单](web/package.json) 和锁文件为准。

知识中心上传后，TXT/Markdown 等纯文本直接读取，PDF/Office/图片等复杂文档使用已部署的 Docling
标准异步接口；配置与任务重试见[知识文档解析](docs/知识文档解析.md)。

投资与金属监督附件迁移支持两项固定系统计划，每日 01:00（`Asia/Shanghai`）自动检查新来源；模型连接由实际运行 profile
的附件配置提供，固定任务不要求填写模型资源
ID。管理员权限、手工补处理边界、数据库增量及验证适用范围见[附件重建实施记录](docs/业务知识权限/05-附件重建实施与试跑记录.md)。

## 快速开始

### 1. 准备环境

- 在同时包含 `server/`、`web/`、`db/`、`scripts/` 的业务仓库根目录执行命令，不是在外层 HiFox 工作目录执行。
- 准备 JDK 21、Maven、Node.js 与 npm。当前 Vite 锁文件声明 Node.js `^18.0.0 || ^20.0.0 || >=22.0.0`；团队使用受维护且满足该约束的版本。
- 预先提供可访问的 PostgreSQL 和已审阅部署的关系表结构。构建、启动不会替你初始化数据库；不要在已有业务库重复执行历史初始化 SQL。
- 新建空 `newplatform` schema
  可按[整合文件说明](docs/standards/backend/data-migration.md#31-新空-schema-的两个整合文件2026-11-13)
  依次执行 [DDL](db/newplatform_ddl.sql) 和[运行必备 DML](db/newplatform_runtime_dml.sql)；此快照不用于已有业务库升级。
- 按 [部署指南](docs/DEPLOYMENT.md) 配置数据库、凭证主密钥和身份模式；使用知识检索时另需所选向量服务和 Embedding 模型。

脚本默认在 macOS 通过 `/usr/libexec/java_home -v 21` 自动选择 JDK 21；也可用 `NEWPLATFORM_JAVA_HOME` 覆盖。直接执行 Maven 前运行 `source scripts/java21-env.sh`，会把当前 shell 的 `JAVA_HOME` 和 `PATH` 切换到 JDK 21。

### 2. 构建与启动

```sh
source scripts/java21-env.sh
bash scripts/build.sh
SPRING_PROFILES_ACTIVE=local NEWPLATFORM_PORT=18081 NEWPLATFORM_IDENTITY_MODE=simulated NEWPLATFORM_BIND_ADDRESS=127.0.0.1 bash scripts/start.sh
```

构建产物为 `server/target/newplatform-server-1.0.0.jar`、`web/dist/` 和 `web/dist.zip`。前端 `npm run build` 成功后自动使用系统
`zip` 命令重建压缩包，解压顶层为 `dist/`，包含全部构建文件和子目录。构建脚本执行后端清理打包、前端依赖安装及类型检查/构建，*
*跳过 Maven 测试，不等于业务验收通过**。启动时将 JAR 复制到 `runtime/app/`，避免后续构建覆盖正在执行的文件。

默认入口（服务就绪后才可访问）：

| 入口 | 默认地址或路径 |
| --- | --- |
| 前端 | `http://127.0.0.1:15173` |
| 默认聊天 | `/workbench` |
| 专属智能体聊天 | `/agents/:id/chat`，ID 来自当前已授权资源目录 |
| 资源包 / 开放 Key / 调用审计 | `/resource-bundles`、`/api-keys`、`/api-key-audits` |
| 健康检查 | `http://127.0.0.1:18081/api/health` |

Windows 可按[PowerShell 分别启动说明](docs/DEVELOPMENT.md#windows-powershell-分别启动)运行；本地启动必须启用 `local` profile，数据库及表结构需预先准备。

上述开发命令通过 `NEWPLATFORM_BIND_ADDRESS=127.0.0.1` 限定仅本机访问；未设置该变量时，配置默认监听 `0.0.0.0`。开发登录由 `NEWPLATFORM_IDENTITY_MODE=simulated` 显式开启，生产仍按部署指南使用业务系统入口。

需要内网访问时先选择合适的认证与监听配置，使用实际主机 IP
。人员和部门资料来自用户中心，临时 `simulated` 登录必须提交真实账号或 ID 及密码，后端按真实用户名加 `agent`
校验后进入平台；已新增业务系统票据校验入口及管理员认证接入配置，真实投资接口尚未联调。仅按用户要求保留本地管理员
`star`
，其登录和身份刷新不调用用户中心，其他固定模拟人员不再生成。上线前按[部署指南](docs/DEPLOYMENT.md#32-人员目录与临时登录)
配置用户中心并审阅执行新增量 [007](db/007_userhub_identity.sql)。旧 `mock` / `iam` 模式及其状态刷新配置已退出当前实现。

生产默认关闭模拟登录，用户从已接入业务系统进入。应急账号通过专用 HTTPS
地址、链接账号和各自的应急口令登录。 [生产登录配置](docs/DEPLOYMENT.md#生产登录与管理员应急入口)

外部认证统一使用 `/auth/ticket/{entryCode}`
：数据库登记业务标识，管理员从尚未配置业务中选择连接器，平台按同名代码适配器校验票据与完整组织链，再签发独立会话。鉴权、上游参数和转换写在业务代码，GIMS复用已有客户端；其他系统不预设服务鉴权。默认新建系统顶级组织，也可只从有效顶级组织中选择绑定；外部用户不依赖用户中心。使用前先审阅013→[014增量](db/014_external_auth_business_adapters.sql)
及[当前接入规范](docs/认证与单点登录/05-业务适配器与接入规范.md)
，配置HTTPS和认证路径代理。后续接入按[项目Skill](.agents/skills/enterprise-agent-external-auth/SKILL.md)
执行。真实投资登录和网关 Cookie 路径在目标环境验收。

投资助手可通过同源 `POST /agentPlatform/auth/ticket/investment/exchange`
在当前页面换取平台会话。 [投资助手接入与会话迁移计划](docs/认证与单点登录/06-投资助手接入与会话迁移计划.md)

历史导入前，真人平台管理员可调用 `POST /api/identity/users/sync` 全量同步人员，再调用
`POST /api/admin/auth/investment/identities/bind`
预绑定迁移名单。 [迁移步骤](docs/认证与单点登录/06-投资助手接入与会话迁移计划.md#导入前同步人员并预绑定投资账号)

组织人员接入规则、20 个调用/查库场景和验证边界见[同步方案](docs/组织与人员对接/组织与人员同步方案.md)
。组织目录由后台默认每页13条，按根/直属下级逐层分页，授权弹窗支持多选；上级公司按本级及全部有效下级统一分页查人，范围由后台处理；夜间部门全量同步保持独立。隔离回归命令
`bash scripts/verification/identity/verify-userhub.sh` 复用已构建后端 JAR，只使用合成人员和内存
HTTP/事务替身，不连接业务库或真实用户中心。组织层级和批量授权另见[专项验证入口](docs/standards/testing.md#4-专项脚本入口与副作用)。

日志位于 `runtime/logs/backend.log`、`runtime/logs/frontend.log`。启动脚本显示 PID 仅说明已发起进程，仍须核验健康检查及日志。自动化工具回收子进程时可使用 `NEWPLATFORM_KEEPALIVE=1 bash scripts/start.sh` 保持前台会话；该命令持续等待，不是已托管的永久服务。

启用后，运维可用部署自定义地址和专用密钥查询当前后端日志。 [日志查询部署](docs/DEPLOYMENT.md#62-当前服务日志查询) · [查询参数](docs/API.md#当前服务日志查询)

### 3. 停止与验证

```sh
bash scripts/stop.sh
npm --prefix web run verify:sse
git diff --check
```

停止脚本只处理本目录记录且通过命令核验的本平台进程。不要按进程名批量停止服务，端口被其他服务占用时先定位。SSE 检查不依赖后端；其他专项验收可能写入数据、使用真实模型或重启服务，先读 [测试与证据规范](docs/standards/testing.md)。

## 必须了解的运行规则

- 草稿与发布版本分离；正式执行按已发布入口及冻结依赖版本装配，同时重新校验当前停用、撤权与 API Key 绑定资源状态。
- 权限来自创建者、平台管理员和有效资源包来源；包可经角色或个人/组织追加授权。组织范围区分直属 `SELF` 和显式子树 `SUBTREE`，多条有效来源取并集。
- `USE` 不附带独立查看配置、修改、转授或原文下载权；智能体依赖随用也不等于依赖资源的独立权限。平台管理员不自动读取他人的私人内容。
- `clientRequestId` 标识一次逻辑请求；SSE 断线使用原 Run 与事件游标恢复观察，不再次提交执行。浏览器断开不会自动停止 Run；取消须显式调用取消接口。
- 服务重启把旧活动执行标记为中断，保留 `WAITING_INPUT` 供用户响应后沿原 Run 续行，不自动重放副作用；不据此宣称多副本故障转移能力。
- 模型实际调用逐次计量。未知 token 用量或估算要保留原状态，不能宣称严格金额上限。分类保留策略 `0` 表示永久保留；正数表示到期生成只读归档副本，**不删除在线源数据、不释放在线空间**。

## 文档、开发与维护

开发前阅读 [AGENTS.md](AGENTS.md) 和 [规范索引](docs/standards/README.md)。当前指南以代码核验为基础；专题设计与历史验收的适用范围见 [文档索引](docs/README.md)，不要用旧环境中的“通过”证明本次环境可用。

**每次改动必须在同一变更集中同步相关文档，并更新 [变更记录](docs/CHANGELOG.md)**，记录改动原因、影响、文档位置、验证结果及限制。功能、修复、重构、配置、脚本和文档本身都适用，不要求每次修改全部文档。映射与交付检查见 [文档维护规范](docs/standards/documentation.md)。
