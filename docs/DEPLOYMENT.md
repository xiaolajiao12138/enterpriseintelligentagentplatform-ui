# 部署与配置指南

本文说明当前源码和脚本的配置行为，不声明本机或云端服务正在运行。所有命令从业务仓库根目录执行。数据库写入、DDL、迁移、服务启停和真实提供商调用均有副作用，执行前确认目标和授权；纯文档维护不执行这些操作。

## 1. 部署前置条件

- 准备 JDK 21、Maven、符合前端锁文件要求的 Node.js/npm，以及脚本使用的 Bash、`lsof`、`ps` 等系统工具。
- 准备目标 PostgreSQL、独立应用身份和已核验的关系表结构。启动不会自动应用 DDL，源码存在 SQL 不等于目标库已经执行。
- 新环境必须显式配置数据库账户、密码及必要的远端地址，不依赖源码中的开发默认值；不把示例地址当成可用服务。
- 使用知识召回时准备所选 Qdrant/Milvus/Weaviate/PostgreSQL（pgvector）/Elasticsearch 服务和已发布 Embedding 模型；个人记忆仍需
  Qdrant；使用模型、MCP、HTTP、IAM 或 S3 时另行准备相应服务和凭证。
- 既有表兼容约束、增量脚本重叠和离线迁移限制见 [数据与迁移规范](standards/backend/data-migration.md)。当前旧 `MigrationCli` 未完全适配现行关系模型，`preflight` 成功不等于具备导入条件；不要对已有库直接重跑初始化 SQL、机械补跑根目录角色增量，或补建已移除授权表来迎合旧工具。

## 2. 私有配置与读取顺序

主要配置来源是 [application.yml](../server/src/main/resources/application.yml)、Spring Boot 外部配置、进程环境和本地脚本。

Spring YAML 直接填写值，空字段保留键名和冒号。`application-common.yml` 按 `SPRING_PROFILES_ACTIVE` 加载对应的环境文件。已有
`NEWPLATFORM_*`、数据库和对外接口环境变量由后端映射到原先对应的配置源，同名 Spring 属性继续按配置源优先级生效。依赖旧环境变量覆盖的部署需要同时更新后端
JAR 和环境 YAML。

| 文件或入口                            | 实际行为                                                                    |
|----------------------------------|-------------------------------------------------------------------------|
| `runtime/config/local.env`       | `scripts/start.sh` 以 shell 方式加载并导出；只放可信的环境赋值，文件本身可执行 shell 语句，不接收不可信内容  |
| `config/credentials.example.yml` | 可提交的主密钥配置模板，不包含真实部署密钥                                                   |
| `config/credentials.local.yml`   | 私有主密钥配置；Spring 分别尝试从根目录或 `server/` 相对位置导入                               |
| 调用脚本前导出的 `NEWPLATFORM_JAVA_HOME` | 覆盖构建/启动脚本自动选择的 JDK 21；构建脚本不读取 `local.env`，应在调用前设置                       |
| `scripts/java21-env.sh`          | 为当前 shell 自动选择并校验 JDK 21；直接执行 Maven 前先运行 `source scripts/java21-env.sh` |
| `NEWPLATFORM_DATA_DIR`           | 直接运行 JAR 时指定运行目录；`start.sh` 会固定为本仓库 `runtime/`                          |

首次创建主密钥配置时先确认本地文件不存在，不覆盖已有密钥：

```sh
mkdir -p runtime/config
test -e config/credentials.local.yml || cp config/credentials.example.yml config/credentials.local.yml
chmod 600 config/credentials.local.yml
```

在新环境生成一次 Base64 编码的 32 字节密钥，填入本地文件的 `platform.credentials.encryption-key`，后续启动保持同一主密钥：

```sh
openssl rand -base64 32
```

不要把输出贴入工单、聊天、提交或截图。已有数据库密文时不能随意换主密钥；备份和恢复必须同时保护数据库及对应主密钥，不承诺当前已有自动轮换方案。手动创建 `runtime/config/local.env` 后也设置权限为 `0600`。

## 3. 关键环境变量

### 3.1 数据源与监听

| 变量 | 当前含义 |
| --- | --- |
| `NEWPLATFORM_DB_URL` | 应用 JDBC URL，应包含正确数据库和 `currentSchema`；开发默认 schema 为 `newplatform` |
| `POSTGRES_USER` / `POSTGRES_PASSWORD` | **主应用当前读取的数据库账号和密码**，映射到 `spring.datasource.username/password` |
| `NEWPLATFORM_DB_USER` / `NEWPLATFORM_DB_PASSWORD` | 离线迁移入口使用的账号和密码；主应用 `application.yml` 不将这两个变量映射为数据源账号密码 |
| `NEWPLATFORM_PORT` | 后端监听端口；当前应用 YAML 为 18081，启动脚本的未设置回退提示仍为 18080，调用脚本时显式设置 18081，避免提示、探测和实际监听不一致 |
| `NEWPLATFORM_WEB_PORT` | `start.sh` 启动前端的端口，默认 15173；直接执行 `npm run dev` 时包脚本默认选择 15174，可用 `-- --port 15173` 覆盖 |
| `NEWPLATFORM_BIND_ADDRESS` | 前后端监听地址，默认 `0.0.0.0`；仅本机使用可设为 `127.0.0.1` |
| `NEWPLATFORM_JAVA_HOME` | 可选的 JDK 21 路径；未设置时 macOS 脚本通过 `/usr/libexec/java_home -v 21` 自动选择 |
| `NEWPLATFORM_KEEPALIVE` | `1` 时启动脚本持续等待子进程；不是健康检查或服务托管器 |

以下只是 `local.env` 的赋值示例，用户名和密码必须替换，勿复制成真实部署凭证：

```sh
NEWPLATFORM_DB_URL="jdbc:postgresql://127.0.0.1:5432/agent_platform?currentSchema=newplatform"
NEWPLATFORM_PORT=18081
POSTGRES_USER="请替换为独立应用账户"
POSTGRES_PASSWORD="请替换为私有密码"
NEWPLATFORM_BIND_ADDRESS=127.0.0.1
NEWPLATFORM_IDENTITY_MODE=simulated
NEWPLATFORM_KNOWLEDGE_QDRANT_URL=http://127.0.0.1:6333
```

最后两项分别是开发身份和向量服务示例，不意味着该服务已存在。不要在文档中保存真实密码或主机连接信息。

### 3.2 人员目录与临时登录

复用现有三张身份表，部署新代码前先审查 [007 用户中心增量](../db/007_userhub_identity.sql)。本轮只提交 SQL，未对业务库执行；应用启动和现有
002 执行器不会自动应用 007。全新库在既有 002、005、006 结构完成后再应用 007；已部署库只执行尚未应用且适用的增量，不改写已应用文件。

| 变量                                         | 用途                                                                       |
|--------------------------------------------|--------------------------------------------------------------------------|
| `NEWPLATFORM_IDENTITY_MODE`                | `simulated` 用于开发。`prod` profile 默认使用 `disabled`，启动环境变量可覆盖此值              |
| `NEWPLATFORM_USERHUB_BASE_URL`             | 用户中心服务根地址；客户端追加两个 `/userhub/rest/...` 固定路径，不包含查询参数或凭证                    |
| `NEWPLATFORM_USERHUB_AUTHENTICATION`       | `bearer`（默认）或经接口方确认的 `none`                                              |
| `NEWPLATFORM_USERHUB_CREDENTIAL_REF`       | Bearer 模式的 `DB:名称` 服务凭证引用；值由获授权维护者预先登记，不存明文 Token                        |
| `NEWPLATFORM_USERHUB_DEPARTMENT_SYNC_CRON` | 默认 `0 0 2 * * *`，每日凌晨 02:00 全量部门同步                                       |
| `NEWPLATFORM_USERHUB_DEPARTMENT_SYNC_ZONE` | 默认 `Asia/Shanghai`                                                       |
| `NEWPLATFORM_BOOTSTRAP_ADMIN_USER_ID`      | 当前默认 `star`，为用户指定的本地管理员例外；如需额外引导真实管理员则设置其真实人员 ID，其他账号名称或第一个登录的人不能代替真实 ID |

无筛选部门查询已由用户确认是全量。夜间与管理员手动同步使用同一流程，合法非空批次写入并标记缺席，空返回或失败保留旧目录。登录前尚缺的新部门及其祖先会按
ID 补查；已全量判定失效的部门不通过查人恢复。用户已自行补充服务地址及凭证配置，本轮保留其配置，未调用真实服务核验。

需要集中补齐人员时，真人平台管理员可以使用 `POST /api/identity/users/sync`。接口复用本节的 UserHub 地址和鉴权配置，每页 100
条并分批提交。
大目录批次可能超过普通请求超时，可在内网直接请求平台后端或为该路由提供足够的代理等待时间。用日志中的 `requestId`、`batchId`
或
`traceId` 查询批次结果。`userhub_full_sync_page` 记录累计提交和跳过数，`userhub_full_sync` 记录终态、耗时及失败码。缺少人员
ID、
本地人员已删除、依赖已删除部门或补查无匹配时，跳过受影响人员并记录 `SUCCESS_WITH_SKIPS`。校验失败时按 `failedPage`、
`committedCount`、
`skippedCount` 和 `detail` 核对批次。

投资聊天记录迁移使用既有 007、013 和 014 结构。先同步人员，再处理账号绑定和会话归属。批量绑定日志为
`investment_identity_bind`，
按 `requestId` 或 `traceId`
检索，记录新增、沿用及跳过数量。步骤见 [投资助手迁移计划](认证与单点登录/06-投资助手接入与会话迁移计划.md#导入前同步人员并预绑定投资账号)。

外部票据入口独立提供认证，见第13节；临时 `simulated` 模式要求输入真实账号或 ID 及登录密码，后端精确查询、同步真实人员，并校验密码后签发
8 小时平台会话。临时密码在 `IdentityService.login` 中写死为真实用户名加 `agent`，保留 TODO 待替换；使用用户 ID
登录时也使用资料中的用户名，区分大小写且不去除密码首尾空格。缺失或错误密码不分配角色、不签发会话，登录页不展示或自动填充密码规则。升级时前后端一起更新，原有无密码登录调用须增加
`password`，相关旧验收脚本亦须按实际用户名调整。此规则不验证企业凭证；关闭模拟入口可设
`disabled`，仅停用模拟入口，不影响外部认证或已有会话。仅保留本地管理员 `star`：输入账号或 ID `star` 都不调用用户中心，首次初始化本地资料并通过平台角色引导管理员；不恢复
`admin/alice` 等其他固定模拟账号。旧模拟行因没有真实同步时间，不进入在线人员或部门目录；唯一例外是未初始化的旧 `star`
可按用户要求初始化为可用本地管理员。关联业务数据没有被删除。

首次登录默认给予有效基础成员角色；平台管理仍由本地角色分配决定。`star` 及显式配置的真实管理员
ID，只有第一次尚无任何管理员个人分配历史时才授予管理员；撤销后的登录不会恢复分配，停用或删除管理员角色也不会恢复。已初始化
`star` 的停用或本地删除同样不因登录/刷新恢复。`star` 的资料/关系同步时间记录本地初始化时间，不代表访问过用户中心。其他用户不会因用户中心返回
`roleCodes` 等字段成为管理员。

维护用户角色时，撤销原 `auth_role_assignment` 分配并新增目标分配，保留撤销历史；`iam_user.display_name` 和 `auth_role.name`
仅表示名称。管理员按有效角色的 `system_role=PLATFORM_ADMIN` 判定。人员状态只在选定调用时刷新，不承诺外部移除即时生效；普通请求不执行旧
5/15 秒联网校验。

完整字段、触发点、接口和验收范围见[组织与人员同步方案](组织与人员对接/组织与人员同步方案.md)。原授权/关系探针中的固定模拟身份及旧
IAM 字段断言只适用于其历史代码版本，不能据其结果验收当前用户中心接入。当前无服务回归入口是
`bash scripts/verification/identity/verify-userhub.sh`。

组织页面的读取改为根/直属下级分页，默认每页13、最大100；后台按所选组织及全部有效下级统一分页查人，前端只传组织ID；这不改变夜间完整同步或授权范围。组织目录GET不再支持无参数全量数组，弹窗选择及批量组织授权的前后端应一起升级。此轮查询和授权改造不增加DDL，仍需先满足既有007结构；独立隔离验证入口见[测试规范](standards/testing.md#4-专项脚本入口与副作用)。

本地测试组织（2026-11-05）：按用户授权向本机 `agent_platform` 库的 `newplatform.iam_org` 新增根组织
`test-org-20261105`，名称“测试组织（20261105）”、编码 `TEST_ORG_20261105`。当前目录要求
`enabled=TRUE`、`directory_present=TRUE`、`synced_at IS NOT NULL`、`status_cd='VALID'` 同时成立；本条人工测试数据
明确使用 `sync_batch='LOCAL_TEST_20261105'`，同步时间仅为测试填充值，不表示已访问真实用户中心。
提交后以新只读连接核验根目录第一页（每页13条）和有效子树均包含该ID。管理员可按现有权限选择，普通用户仍受本人组织及下级范围约束；本次未分配人员、角色或资源包。
后续用户中心成功执行完整非空部门同步时，未被上游返回的测试组织会按既有规则标记为目录缺席，不保证持续可选。
本次操作与验证见[变更记录](CHANGELOG.md)，未执行服务重启或HTTP/浏览器验收。

### 3.3 模型、向量服务与凭证

模型、MCP 及旧 `TOOL.kind=HTTP` 资源中的秘密使用 `credentialRef`，当前平台凭证引用形式为 `DB:名称`。管理员保存的值使用 AES-256-GCM 加密后放入独立数据库表；不在资源配置中放明文，也不继续使用旧 `FILE:`、裸名称或 `ENV:` 平台凭证引用。独立 `HTTP_REQUEST` 使用下述专用凭证入口，不在其资源配置中填写 `credentialRef`。

| 配置或变量                                                                                      | 规则                                                                                                                         |
|--------------------------------------------------------------------------------------------|----------------------------------------------------------------------------------------------------------------------------|
| `platform.knowledge.vector.type` / `NEWPLATFORM_KNOWLEDGE_VECTOR_TYPE`                     | 默认知识后端：`QDRANT`、`MILVUS`、`WEAVIATE`、`PGVECTOR`、`ELASTICSEARCH`；默认Qdrant                                                    |
| `platform.knowledge.vector.url` / `NEWPLATFORM_KNOWLEDGE_VECTOR_URL`                       | HTTP服务地址或PG单库地址（支持 `jdbc:postgresql://` 和 `postgresql://`，仅可附加 `sslmode`）；缺省回退既有 `platform.knowledge.qdrant-url`，再回退个人记忆地址 |
| `platform.knowledge.vector.api-key` / `NEWPLATFORM_KNOWLEDGE_VECTOR_API_KEY`               | HTTP类型的默认密钥，非空时优先于凭证引用；ES为已编码API Key                                                                                       |
| `platform.knowledge.vector.credential-ref` / `NEWPLATFORM_KNOWLEDGE_VECTOR_CREDENTIAL_REF` | 默认连接的DB凭证引用；未配置直接凭证时使用，PG引用值须为含username/password的JSON字符串，缺省复用个人记忆引用                                                        |
| `platform.knowledge.vector.username` / `NEWPLATFORM_KNOWLEDGE_VECTOR_USERNAME`             | 默认PG用户名；非空时与password整体作为直接凭证优先于credential-ref，只在服务端解析                                                                      |
| `platform.knowledge.vector.password` / `NEWPLATFORM_KNOWLEDGE_VECTOR_PASSWORD`             | 默认PG密码，可空；不进入资源配置或索引快照                                                                                                     |
| `platform.knowledge.qdrant-url` / `NEWPLATFORM_KNOWLEDGE_QDRANT_URL`                       | 保留为默认地址的兼容回退，旧资源 `qdrantUrl` 仍不能覆盖默认连接                                                                                     |
| `NEWPLATFORM_MEMORY_QDRANT_URL`                                                            | 个人记忆的 Qdrant 地址，新环境显式配置                                                                                                    |
| `NEWPLATFORM_MEMORY_QDRANT_CREDENTIAL_REF`                                                 | 个人记忆向量服务的数据库凭证引用                                                                                                           |
| `NEWPLATFORM_MEMORY_EMBEDDING_MODEL_ID`                                                    | 个人记忆使用的已发布 Embedding 模型 ID，使用者须具备相应调用条件                                                                                    |

知识库新建默认读取上述配置，选择“自定义连接”后使用本库类型、地址和密钥引用，空密钥不会借用默认密钥。自定义密钥由具备创建或本库EDIT资格的维护者经专用接口加密保存；管理员全局凭证接口保持原权限。旧资源
`qdrantCredentialRef`
不再覆盖默认密钥，升级前须把共用凭证配入默认连接；独立凭证改为显式自定义。具体示例与文件密钥用于历史清理的边界见[向量连接](知识库向量连接.md)。

Qdrant HTTP 通常使用6333，Milvus v2 REST通常使用19530，Weaviate HTTP通常使用8080，PostgreSQL通常使用5432，Elasticsearch
HTTP通常使用9200；以实际服务为准。PG目标库需预先安装 `vector`
扩展，建议使用PG16及兼容pgvector版本，账户须能在public下创建、写入、查询和删除平台自有向量表；平台不会自动安装扩展。ES按8.x
dense_vector协议接入。每代文档索引使用系统生成的独立集合。类型、模型、维度或服务地址变更后按提示显式重建；已有向量不自动迁移，旧索引清理仍使用原冻结类型及地址。

附件自动化的 Embedding 和视觉模型连接由运行环境配置提供，写在实际启用 profile 的 `config/application-local.yml` 或
`config/application-prod.yml` 中。以下仅列出本功能使用的字段；请替换为本环境获准使用的地址、模型名和明文 API Key，不要提交真实配置：

```yaml
platform:
  knowledge:
    attachment-automation:
      embedding:
        url: "替换为Embedding服务地址"
        model: "替换为Embedding模型名"
        api-key: "替换为Embedding API Key"
      vision:
        url: "替换为视觉服务地址"
        model: "替换为视觉模型名"
        api-key: "替换为视觉 API Key"
        max-output-tokens: 16384
    vector:
      type: QDRANT
      url: "替换为现有向量服务地址"
      api-key: "替换为现有向量服务 API Key"
```

附件自动化的地址使用 OpenAI 兼容形式，Embedding 可填写 `https://服务/v1` 或完整 `/v1/embeddings` 端点，Vision 可填写
`https://服务/v1` 或完整 `/v1/chat/completions` 端点。服务不要求鉴权时，相应 `api-key` 可留空。`platform.knowledge.vector`
沿用平台现有向量连接配置及其明文 API Key，不另建附件专用向量连接。更换 API Key 只影响后续连接，不会自动重作已有附件；已有知识库更换
Embedding 绑定或版本时，须由管理员主动执行完整重建。固定附件任务不要求用户配置模型资源
ID；服务端会为附件创建或复用不含密钥的真实模型资源，并按正常发布依赖、权限和计量规则运行。配置细节及重建边界见[附件重建实施记录](业务知识权限/05-附件重建实施与试跑记录.md#模型连接配置与重建边界)。

### 3.4 知识文档解析

纯文本本地解码；PDF/Office/图片等复杂文件需可访问的 Docling 服务。`NEWPLATFORM_DOCLING_BASE_URL` 对应
`platform.knowledge.docling.base-url`，填写包含网关转发路径的完整基地址；客户端仅追加标准 `/v1/...`。
应用中的开发默认使用本次指定的测试入口，其他环境须显式覆盖；配置为空时只有复杂文档报依赖未配置。

`NEWPLATFORM_DOCLING_API_KEY` 可空，仅发送 `X-Api-Key`，不进入任务快照。默认单请求60秒、轮询2000毫秒、Docling
`document_timeout=900`；OCR开启、force OCR关闭、preset
auto、语言不指定、表格结构开启且模式accurate。完整属性、环境变量及标准请求见[知识文档解析](知识文档解析.md#3-配置)。

复用 `kb_job.operation_options_json` 保存任务标识及本次标准参数，无新增
DDL。服务重启仍标记平台任务中断、不自动重放；显式重试可续查原Docling任务。提交结果未确认时拒绝重复转换，地址变更前先处理原未完成任务。升级不会自动重建已有索引，聊天附件解析保持原调用链；本轮未部署或重启业务服务。

出现 `DOCLING_POLL` 长时间等待或 `DOCLING_TIMEOUT` 时，按外部任务 ID
查看排队位置、查询失败次数和最后一次失败原因。 [Docling 轮询日志](知识文档解析.md#查看轮询日志)

### 3.5 独立 HTTP 请求能力

在实际生效的私有 YAML 中登记 `platform.http-requests.allowed-origins`。它是逗号分隔的**精确源**集合：协议、主机和有效端口共同匹配；不接受路径、查询参数、通配符或主机后缀匹配。空值拒绝全部独立 HTTP 请求。允许集团内网业务源时，同时由部署环境控制 DNS、网络路由及可达目标。

以下使用合成域名展示格式，不能直接用于业务调用：

```yaml
platform:
  http-requests:
    allowed-origins: https://api.example.invalid,https://gims.example.invalid
```

`https://api.example.invalid` 不会放开 HTTP、子域或非默认端口。配置在 `HttpRequestService` 构造时读取，变更须随获授权的应用配置发布生效。该设置约束新 `HTTP_REQUEST` 的预览、凭证登记和实际执行；旧 HTTP 工具沿用原客户端契约。

`local` profile 登记本机 8088 网关源，`prod` profile 登记投资工具导入脚本使用的 HTTPS 网关源。遇到
`HTTP_ORIGIN_DENIED` 时，在能力目录打开对应草稿，按已保存的请求地址核对有效配置中的协议、主机和端口。
[本地配置](../config/application-local.yml) · [生产配置](../config/application-prod.yml) · [投资工具导入脚本](../db/seed_investment_http_tools.sql)

HEADERS 模式由具备资源 EDIT 的维护者在保存地址后经 `PUT /api/http-requests/{id}/credentials` 登记凭证头，依赖既有 `platform.credentials.encryption-key`。凭证按资源 ID、规范化源和路径模板加密存入现有凭证表，不进入资源或修订；改源、改路径后须为新绑定登记，轮换同一绑定不改变发布版本。未配置主密钥或凭证时按实际错误处理，不能把秘密放进普通 headers、body 或 Schema。

GIMS 模式还需要已有 `agent.external-api.base-url/ak/sk`，或当前出站客户端支持的 `EXTERNAL_API_AK`、`EXTERNAL_API_SK`。凭证保留在服务端私有配置。目标协议、域名和有效端口必须与 `base-url` 一致，该源也须登记到 `allowed-origins`；接口路径可更换，不限于 `/gims/rest/getPermissionLogic`，无需逐个登记签名路径。请求方法按上游接口选择，查询参数通过请求映射生成。仅真人平台管理员可以维护或执行该模式。每次发送复用现有客户端动态生成签名。此路径限制调整需要部署本版后端；前端提示同步更新，无数据库或新增配置项迁移，旧权限查询资源保持兼容。

#### 生产投资工具 Authorization

生产新平台在 `platform.http-requests.investment-tool-bearer-base-url` 登记 `https://gims.sec.com.cn/agentGateway`，
其 HTTPS 源同时登记到 `allowed-origins`。平台用现有凭证主密钥保护短时用户凭证，只对匹配此地址和固定投资工具的
`POST` 出站请求设置 `Authorization: Bearer …`。预览显示脱敏值。

投资网关的生产 `application-prod.yml` 使用
`agent.gateway.security.investment-platform-verify-url: https://gims.sec.com.cn/agentPlatform/api/auth/investment-tools/verify`。
核验走现有 `/agentPlatform/api/` 代理。网关核验后以确认的用户名和已有内部 Token 转发投资请求。两端按此配置部署后，
用已登录用户重新试跑现有 HTTP 请求草稿。部署使用现有 YAML 与平台凭证主密钥。

排障以 `traceId` 和 `requestId` 关联平台 `http_request_failed`、`investment_tool_bearer_verified`、
`investment_tool_bearer_rejected` 和网关 `investment_tool_bearer_check`、`investment_tool_bearer_denied`。
核验失败返回 `401`，核验服务不可用返回 `503`，核验超时返回 `504`。

#### 投资工具网关双向 TLS

部署时配置平台客户端证书、私钥和网关 CA。HTTPS 源须与资源 URL 的源和网关证书的主机名或 IP 匹配。
本机可将下列配置放入平台的 `runtime/investment-tool-tls.local.yml`。私钥及本机配置须由启动用户读取。

```yaml
platform:
  http-requests:
    investment-tool-origin: https://127.0.0.1:8088
    investment-tool-tls-bundle: investment-platform
spring:
  ssl:
    bundle:
      pem:
        investment-platform:
          keystore:
            certificate: file:/run/newplatform-tls/platform.pem
            private-key: file:/run/newplatform-tls/platform.key
          truststore:
            certificate: file:/run/newplatform-tls/gateway-ca.pem
```

将同一 HTTPS 源加入 `platform.http-requests.allowed-origins`。在投资网关配置服务证书、平台客户端 CA、
`agent.gateway.security.investment-tool-tls-bundle` 及平台客户端证书 SHA-256 指纹，再启动网关和平台。
连接失败检索平台 `http_request_failed` 与 `traceId`，同一 ID 可关联投资网关的 `investment_tool_proxy`。

GIMS 模式还需要已有 `agent.external-api.base-url/ak/sk`，或当前出站客户端支持的 `EXTERNAL_API_AK`、`EXTERNAL_API_SK`。凭证保留在服务端私有配置。目标必须是已配置同源的 `/gims/rest/getPermissionLogic`，该源也须登记到 `allowed-origins`。请求方法按上游接口选择，查询参数通过请求映射生成。仅真人平台管理员可以维护或执行该模式。每次发送复用现有客户端动态生成签名。

统一执行器禁止重定向和自动重试，响应读取最多 1 MiB、总超时 1 至 60 秒（默认 30 秒，连接阶段另限 10 秒）。预览不发送业务请求，试跑和调用会真实访问获准上游。迁移先后及验收边界见 [017 部署说明](#14-http-请求能力-017-增量)，配置用法见 [HTTP 请求能力指南](HTTP请求能力设计.md)。

## 4. 文件后端与保留策略

默认 `NEWPLATFORM_FILES_BACKEND=database`；需要对象存储时显式改为 `s3`，并提供：

| 变量 | 用途 |
| --- | --- |
| `NEWPLATFORM_FILES_S3_ENDPOINT` | 可访问的 S3/MinIO HTTP endpoint |
| `NEWPLATFORM_FILES_S3_REGION` / `NEWPLATFORM_FILES_S3_BUCKET` | region 和已预先创建的 bucket |
| `NEWPLATFORM_FILES_S3_PREFIX` / `NEWPLATFORM_FILES_S3_PATH_STYLE` | 对象前缀和路径风格 |
| `NEWPLATFORM_FILES_S3_ACCESS_KEY_CREDENTIAL_REF` | Access Key 的 `DB:名称`，默认引用名为 `DB:storage.s3.access` |
| `NEWPLATFORM_FILES_S3_SECRET_KEY_CREDENTIAL_REF` | Secret Key 的 `DB:名称`，默认引用名为 `DB:storage.s3.secret` |

默认引用名称存在不代表凭证值已创建。上传文件冻结写入时的存储位置和引用，回读检查长度与 SHA256；读取时产生的临时副本须释放，不能把临时目录当持久成果。若使用 `SPRING_APPLICATION_JSON`，应合并已有配置，不覆盖其他领域配置。

管理员可配置会话、文件、知识版本、用量、审计的保留天数，对应 `platform.retention.session-days/file-days/knowledge-days/usage-days/audit-days`。`0` 为永久保留；正数到期仅生成只读归档副本，**在线数据不删除、在线空间不释放**。归档正文不因管理角色而开放读取。

保留归档默认每 60 秒扫描一次，由 `platform.retention.poll-ms` 控制。「保留归档任务开始」使用 `DEBUG` 级别，常规 `INFO` 日志可按任务
ID 查看结束汇总，失败详情记录在 `WARN` 或 `ERROR` 级别。

### 操作审计与摘要链

操作明细随原 `ops_audit_event.details` 持久化，沿用既有审计表、组织快照表和链头，无需执行增量 DDL 或重签历史事件。
资源、资源包、平台角色及其分配的成功事件使用业务事务。遇到 `OPERATION_AUDIT_WRITE_FAILED` 时按响应的请求标识和
服务日志中的动作码定位，检查审计表写入、事务和 `ops_audit_chain_head`。平台管理员可用
`GET /api/operations/audit-integrity` 检查在线记录与链头。校验对既有全链取一致性锁，宜在写入低峰执行。
其他管理操作结束后使用独立事务尝试写入，异常以请求标识和动作码记服务告警。
诊断数据范围、任务状态和导出接口见 [接口契约](API.md#操作审计列表明细和导出)。

## 5. 构建、启停与就绪

```sh
source scripts/java21-env.sh
bash scripts/build.sh
SPRING_PROFILES_ACTIVE=local NEWPLATFORM_PORT=18081 NEWPLATFORM_IDENTITY_MODE=simulated NEWPLATFORM_BIND_ADDRESS=127.0.0.1 bash scripts/start.sh
```

启动脚本校验端口、已有 PID 和 JAR 核心类，把 JAR 复制到 `runtime/app/`，按时间保存上一轮日志，并启动后端与 Vite。它输出进程信息后即返回，**没有完成应用健康等待**。交付可用服务时仍需检查：

1. 上述命令的 `http://127.0.0.1:18081/api/health` 返回 `status=UP`、`application=newplatform` 及期望 `schema`、`identityMode`；Windows 可按[PowerShell 说明](DEVELOPMENT.md#windows-powershell-分别启动)启动。
2. 前端能打开，登录与同源 `/api` 请求正常，实际服务端口与配置一致。
3. 后端和前端日志无启动失败，使用者具备预期入口及资源权限。

日志为 `runtime/logs/backend.log`、`runtime/logs/frontend.log`；PID 在 `runtime/pids/`。停止使用 `bash scripts/stop.sh`。端口被其他服务占用时先定位，不用 `killall` 或按名称批量杀进程；同一运行目录不能重叠运行两轮服务。

投资项目及全局附件同步和金属监督附件同步沿用后端日志。按触发记录的 ID
可查看采集进度、目标库登记及清单失败的诊断、入库任务和本轮结果。 [附件同步日志查询](业务知识权限/05-附件重建实施与试跑记录.md#查看同步运行日志)

## 6. 生产代理与运行边界

- `start.sh` 启动的是开发用 Vite，不是生产进程管理或 TLS 方案。生产应独立静态托管 `web/dist/`，以监督器托管 JAR，私有配置由部署方注入。
- 静态托管保留 Vue history 路由回退；代理 `/api` 路径段以及 `/auth/ticket/` 认证入口，后者必须先于 SPA 回退；不能把前端 `/api-keys`、`/api-key-audits` 路由代理给后端。
- SSE 代理关闭缓冲，允许持续响应，并配置合理的连接超时；断线通过原 Run 游标恢复，不自动重发启动请求。
- 默认监听所有网卡。生产使用 `prod` profile 关闭临时模拟登录，并按部署环境设置绑定地址、TLS、访问控制和日志脱敏。麦克风录音需
  HTTPS 或
  localhost 安全上下文。
- 备份至少覆盖数据库和对应主密钥；启用S3或向量服务时，另行覆盖对应对象和向量数据。仅备份 `runtime/` 不构成完整恢复方案。
- 服务重启、真实 IAM、外部模型费用、生产代理、容量和多副本能力需各自验证，不从历史本机截图或构建结果推断。

### 6.1 `/agentPlatform` 静态入口

仓库提供可放入现有 `listen 28090` `server {}` 的 [agent-platform.conf](../scripts/nginx/agent-platform.conf)。它将生产机的
`/minio/agent/agentPlatform/dist/` 映射到唯一前缀 `/agentPlatform/`，不会新增根 `/api` 或其他全局入口；现有配置中的
`/api`、`/gims` 等路由保持原样。新平台 API 和认证入口分别使用 `/agentPlatform/api/`、`/agentPlatform/auth/ticket/`
，转发到当前生产后端
`127.0.0.1:18081`；`28090` 只是 Nginx 对外监听端口。
这里的 `18081` 对应当前生产配置的默认后端端口；若启动命令通过 `NEWPLATFORM_PORT` 改了端口，Nginx 的三个 `proxy_pass`
必须同步修改。
仓库本地 `scripts/start.sh` 的开发默认值仍是 `18080`，不能把本地默认值直接当成生产监听事实。

当前 `web/dist` 的入口资源、懒加载 JS/CSS 依赖和 API 字符串仍按根路径打包，配置通过 `sub_filter` 将 HTML、Vite 依赖表、入口
API
以及服务端返回的文件/头像 URL 改写到 `/agentPlatform/`，因此可以直接兼容这份已经打包的产物。部署主机的 Nginx 需要包含
`http_sub_module`；若后续从源码重新构建为 `/agentPlatform/` base 并让 API 使用同一前缀，可移除相应的兼容性 `sub_filter`，保留
history fallback 和代理规则。

JS 中完整 API 地址只按 `/api/` 路径段改写；公共请求封装的模板拼接单独匹配 `fetch(` 调用点。
不要使用以引号加 `/api` 为匹配项的宽泛替换，否则会把 `/api-keys`、`/api-key-audits` 的页面路由和传给 API
封装的业务路径一并改写，造成点击菜单跳到默认聊天，或请求出现重复前缀。更新已有 assets location 时移除三条旧宽泛规则，不能仅追加新规则。
应用修正配置后先执行 `nginx -t`，再按部署流程重载，
浏览器强制刷新以重新获取入口和懒加载 JS；现有根路径构建产物无需重新打包。

应用前端对外只能使用 `/agentPlatform` 前缀；不要为它额外开放根 `/api` 或 `/auth/ticket/`，否则会与附件中已有服务的路由混用。
认证入口列表按当前页面域名、Vue Router 的部署前缀和入口标识生成链接。使用此代理配置时，入口 `investment` 显示的路径为
`/agentPlatform/auth/ticket/investment`。投资系统的查人地址在「认证连接器」的「票据校验接口」中配置。
投资助手的页内兑换通过同一代理访问 `POST /agentPlatform/auth/ticket/investment/exchange`。该路径由现有
`/agentPlatform/auth/ticket/` location 转发，平台 Cookie 的 Path 改写为 `/agentPlatform/`。
部署前至少执行 `nginx -t`，再依次检查 `/agentPlatform/`、`/agentPlatform/workbench`、入口 `assets` 文件、
`/agentPlatform/api/health` 和 SSE 请求；另检查“开放 API Key”“开放调用审计”的菜单点击、页面直达及刷新，确认列表请求分别为
`/agentPlatform/api/api-keys`、`/agentPlatform/api/api-key-audits`，没有重复的 `/agentPlatform`。

#### 生产登录与管理员应急入口

生产配置使用 `platform.identity-mode: disabled`。检查启动环境中的 `NEWPLATFORM_IDENTITY_MODE` 是否覆盖了该值。
未登录用户打开公开页面时会看到「请从业务系统进入」，`POST /agentPlatform/api/auth/login` 返回 `503 LOGIN_DISABLED`。
已经签发的模拟会话按原有效期到期。

`local` 与 `prod` 分别为 `star` 和 `v_liyu` 配置应急口令。工作区的 `runtime/config/maintenance-login/` 中，`star` 口令保存在
`local.password` 和 `prod.password`，`v_liyu` 口令保存在 `local-v_liyu.password` 和 `prod-v_liyu.password`。文件权限为
`0600`。
生产口令原值通过运维凭证库管理。

- 本机使用 `local` profile 和 Vite 开发前端，可通过回环地址打开 `/maintenance/login`。`npm --prefix web run dev` 默认使用
  `http://127.0.0.1:15174/maintenance/login`。开发代理校验连接来源，HTTP 会话的 Cookie 保留 `HttpOnly` 和 `SameSite=Lax`。
- `prod` 通过 HTTPS 网关访问 `/agentPlatform/maintenance/login`，会话 Cookie 使用 `Secure`。

在应急地址后加 `?userName=v_liyu` 可指定账号。页面显示所选账号，口令在页面输入。访问没有 `userName` 参数的链接时，默认使用
`star`。
已有会话的浏览器可用带账号的应急链接验证口令并切换身份。

更换口令时用 `openssl rand -hex 32` 生成新值。对这串小写十六进制字符本身计算 SHA-256，输入末尾不加换行，
`star` 的摘要填入 `platform.maintenance-login.password-sha256`，其他账号的摘要填入相应 `accounts` 条目。

在 Bash 中输入应急口令并计算摘要时，输入不会回显。

```bash
read -rs maintenance_password
printf '%s' "$maintenance_password" | openssl dgst -sha256 -r | cut -d ' ' -f 1
unset maintenance_password
```

```yaml
platform:
  identity-mode: disabled
  maintenance-login:
    password-sha256:
    accounts:
      "[v_liyu]":
        user-id:
        password-sha256:
```

`accounts` 的键对应链接中的 `userName`，用方括号保留账号中的下划线。`user-id` 绑定该环境已同步的用户 ID。
登录成功后按该账号当前权限进入工作台，会话有效期为 1 小时。`star` 首次验证时仍按原规则初始化和引导管理员权限，撤销该账号管理员权限会阻止新应急会话。
账号停用后拒绝签发新会话。清空对应账号摘要并按发布流程重启后端可停用该账号的应急登录。

生产 HTTPS 由现有 Nginx 终止时，`/agentPlatform/api/` location 会覆盖 `X-Forwarded-Proto` 并从回环转发。
如果 TLS 在上游网关终止，需让平台收到可信的 HTTPS 状态。生产页面通过 HTTP 打开时显示 HTTPS 提示。
上线验收检查公开页、旧接口拒绝、应急入口登录后刷新工作台，以及业务系统票据登录。按 `maintenance_login`、`requestId`
或 `traceId` 检索口令校验结果、耗时和错误码，成功日志含 `userName`、`userId` 和 `https`
字段。 [接口契约](API.md#管理员应急登录)

### 6.2 当前服务日志查询

当前实例的日志查询默认关闭。部署启用时把下面的值注入后端进程环境，再按部署流程启动新 JAR。此处使用
`/data/agent/agentPlatform/newplatform-server.log` 作为当前生产部署的日志源，后端路径仅为示例。

```sh
NEWPLATFORM_LOG_QUERY_ENABLED=true
NEWPLATFORM_LOG_QUERY_FILE=/data/agent/agentPlatform/newplatform-server.log
NEWPLATFORM_LOG_QUERY_PATH=/internal/ops/logs
```

由运维通过进程环境注入自行定义的 `NEWPLATFORM_LOG_QUERY_KEY`。可使用独立的高熵随机值。路径、日志源或密钥的改变在进程重启后生效。
日志路径必须为服务账号可读的绝对路径，指向常规文件。后端请求路径按原样精确注册，可使用字母、数字、下划线和短横线组成的路径段，
`/api`、`/auth`、`/actuator`、`/error` 留给平台入口。开关、有效路径、文件配置和密钥齐全时才注册该路由。

生产网关使用 HTTPS，并将运维网络内选定的访问路径精确映射到 `NEWPLATFORM_LOG_QUERY_PATH`。部署继续使用 `/agentPlatform`
网关时，
把该入口配在同一前缀下。按实际网络配置限制来源与频率。代理访问日志可记录 `$uri`、`$status`、`$request_time`、
`$remote_addr` 和 `$upstream_http_x_request_id`。在专用入口访问日志中省略查询串、请求头和响应正文。后端端口仅向代理或运维边界开放。

同机代理示例采用仓库生产配置的默认后端端口 18081。两个 URI 均为示例，部署时把外部路径填入 `LOG_QUERY_URL`、
把后端路径填入 `NEWPLATFORM_LOG_QUERY_PATH`。以下允许回环访问，运维客户端通过代理访问时请采用该环境的运维网段。

```nginx
# 加到 http {} 内
limit_req_zone $binary_remote_addr zone=newplatform_log_query:1m rate=5r/s;
log_format newplatform_log_query '$remote_addr $uri $status $request_time $upstream_http_x_request_id';

# 加到现有 HTTPS server {} 内
location = /agentPlatform/ops/service-log {
    allow 127.0.0.1;
    deny all;
    limit_req zone=newplatform_log_query burst=5 nodelay;
    limit_req_status 429;
    access_log logs/newplatform-log-query-access.log newplatform_log_query;
    proxy_set_header Authorization "";
    proxy_set_header Cookie "";
    proxy_pass http://127.0.0.1:18081/internal/ops/logs;
}
```

调用方从环境取得实际 HTTPS 地址 `LOG_QUERY_URL` 和密钥 `LOG_QUERY_KEY`，可查最近 30 条含任务 ID 的保留归档输出。

```sh
printf 'X-Internal-Log-Key: %s\n' "$LOG_QUERY_KEY" |
  curl --get --header @- "$LOG_QUERY_URL" \
    --data-urlencode 'logger=RetentionService' \
    --data-urlencode 'q=taskId=' \
    --data-urlencode 'limit=30'
```

应用日志使用 `event=LOG_QUERY_ENABLED` 定位启动注册，用 `event=LOG_QUERY_CONFIGURATION_INVALID` 和 `field` 定位配置问题。
`LOG_QUERY_COMPLETED` 在 DEBUG 记录查询模式、命中数、扫描字节、限额及耗时。追读正常请求由代理访问记录覆盖。
`LOG_QUERY_REJECTED` 带 `requestId`、`traceId`、`status`、`code` 和 `elapsedMs`，文件不可读在 WARN 级别。
可按响应头的请求 ID 回查这些日志点。 [查询参数和游标](API.md#当前服务日志查询)

## 7. 常见排障

| 现象                | 优先核查                                                                  |
|-------------------|-----------------------------------------------------------------------|
| JDK 路径不存在或版本错误    | `scripts/java21-env.sh` 的自动选择结果，或调用脚本前的 `NEWPLATFORM_JAVA_HOME`；项目拒绝使用非 21 的 JDK             |
| 数据库认证失败           | 主应用实际读 `POSTGRES_USER/POSTGRES_PASSWORD`，而不是离线迁移的同义变量；确认目标库和 schema   |
| 缺表或旧字段错误          | 增量 SQL 是否在目标库受控执行、是否把历史快照当现行初始化、Mapper 与部署版本是否一致                      |
| 凭证解密失败            | 原主密钥、加载相对路径、数据库密文与备份是否配套；不要用重新生成密钥掩盖问题                                |
| 向量连接或索引不匹配        | 所选模式、库类型及HTTP/JDBC协议、默认/自定义地址与凭证、PG扩展与账户权限、模型维度和索引版本；不要以HTTP200代替业务成功 |
| 端口占用或 PID 仍存在     | `runtime/pids/` 与实际命令归属、上一轮是否完成停止；不停止未知进程                             |
| 页面刷新失败或 Key 页误入后端 | SPA 回退及 `/api` 路径段边界，不使用宽泛 `/api*` 代理                                 |
| SSE 不增量、重连后重复执行   | 代理缓冲、超时、事件解析、游标及稳定 `clientRequestId`，区分观察和受理                          |

配置、命令或部署边界变化时，同步本指南、根 README、相关规范和 [变更记录](CHANGELOG.md)。

## 8. 对话式创建 005/006 增量

`db/005_conversational_creation.sql` 新增 proposal/step 两张专用表及约束；已在续办新建的 PostgreSQL 9.2.4 隔离测试库中随完整 002 create/constraints 执行，未给既有业务环境部署。真实联调发现 creation 人工交互缺少合法节点关系的外键阻断，新增 `db/006_creation_interaction_relation.sql` 为其补齐显式 WORKFLOW/CREATION 互斥关系、本人提案复合外键和修订字段；原workflow节点外键保持。005原文件不重写，新Mapper需要005和006，不能将005单独执行成功视为功能可用。当前修复/升级/验证证据见 [07 联调记录](对话式资源创建/07-隔离联调记录.md)。

全新安装按完整002 create→constraints→005→006；已应用005的库仅在核实原摘要、现有关系与备份后单独增量执行006，不重建旧交互，不重跑005。旧交互默认WORKFLOW并保留原节点，CREATION必须引用本人真实提案。部署前审查目标、先决表/外键、同名对象、编号并发、版本及备份/恢复方案。`scripts/migration/schema.py` 不扫描根目录005/006，应用启动也不自动部署；由获批操作者在正确search_path和受控事务中执行并留摘要、退出码与核对记录，不修改已应用002。

详细预检、部署顺序/回退和剩余输入见 [验证与输入清单](对话式资源创建/04-验证与输入清单.md)。模板 [隔离集成.env.example](对话式资源创建/隔离集成.env.example) 仅含待替换字段，不是可直接 source 的有效配置；主应用读取 POSTGRES_USER/POSTGRES_PASSWORD，不误用离线迁移的账号变量。主密钥仍按既有私有配置流程安全提供，禁止搬其他检出密钥。

006关系正确不代表应用版本已包含全部续办修复。隔离联调另发现DR-04：Run更新行锁与执行快照advisory锁反序，和计量记录Run外键检查形成真实死锁；当前RuntimeData改为在首次Run写入前解析快照，仍保持原事务及计量规则，无额外DDL。部署核对必须同时记录实际JAR、包内Mapper和相应源码摘要，不能以旧包偶尔成功、关闭计量或自动重试代替锁序修复；修复摘要、回归及独立复审的适用范围见 [统筹续办记录](对话式资源创建/08-统筹续办验证记录.md)。这不是对既有业务环境的部署授权。

## 9. 知识库分块策略 008 增量

部署本次分块策略版本前，由获授权操作者审查并执行 [008](../db/008_knowledge_chunk_strategy.sql)。它只为知识库定义、索引代次和旧索引
checkpoint 各增加一个可空策略列，不回填旧记录、不修改已应用的 002。全新库在既有初始化完成后也须应用
008；已部署库只执行尚未应用的该增量，执行前核对目标、`search_path`、备份和应用版本。

应用启动及 `scripts/migration/schema.py` 不会自动应用 008。数据库须先于包含新 Mapper
的后端升级，前后端共同提供固定长度、递归文本和章节结构选择。保存策略后已有文档须显式重建，重建可能调用实际 Embedding
服务；本次代码交付不自动升级业务库、重启服务或重建文档。兼容和验证边界见[分块策略说明](知识库分块策略.md)。

## 10. 知识库向量连接 009 增量

部署本次默认/自定义连接版本前，由获授权操作者审查并应用 [009](../db/009_knowledge_vector_connection.sql)
，并核对008已执行。009为知识库定义、索引代次、任务和旧索引checkpoint新增七个可空列，不修改已应用002或回填历史。全新库同样在既有初始化后依次应用008、009。启动及002执行器不会自动执行这些根目录增量。

核对默认类型、地址及密钥配置后再部署新后端和前端；业务库本轮未应用增量，服务未重启。旧知识库的逐库 `qdrantCredentialRef`
不再覆盖默认密钥，需要迁入默认配置，或显式选择自定义并填写新字段。切换连接后已有文档仍须显式重建，可能调用真实Embedding服务。文件密钥与原地址清理约束见[向量连接](知识库向量连接.md)。

## 11. 知识库父子分块 010 增量

部署父子策略版本前，由获授权操作者审查并应用 [010](../db/010_knowledge_parent_child_chunking.sql)
，先核对008、009已应用。010增加五个可空列：知识库定义和索引代次的父块长度、文档旧索引checkpoint父块长度、切片角色及父ID。checkpoint仅在既有bit25之后追加bit26，不回填旧记录、不修改已应用增量；启动及002执行器不会自动执行010。数据库须先于新Mapper升级，新库在既有初始化后也需顺序核对这些增量。

表单选择“父子分块”后，原 `chunkSize/chunkOverlap` 用作子块参数，`parentChunkSize`
默认为4000字符且须大于子块长度。已有文档需显式重建才有父子关系；重建只对子块生成向量，本地保存两级正文，向量和关键词命中均回取父块，父块去重后再重排。回退旧应用不能把父子索引当成普通切片索引继续写入。

本轮仅生成增量并在任务自有隔离数据库中验证，不升级业务库、不自动调用真实模型、不部署或重启服务。使用与兼容边界见[分块策略说明](知识库分块策略.md)。

## 12. 项目知识库策略 011/012 增量

启用附件重建时，已有数据库须在 014 后执行 [015 附件迁移增量](../db/015_knowledge_attachment_migration.sql)。最新整合 DDL
已包含这五张表。GIMS 使用原客户端，MIMS 读取
`platform.mims.base-url`。启动和试跑方式见[附件重建实施记录](业务知识权限/05-附件重建实施与试跑记录.md)。

启用附件系统计划还须审阅并应用 [016 系统 HTTP 计划增量](../db/016_system_http_schedules.sql)；整合 DDL 同步包含该结构。它扩展既有
`auto_schedule` / `auto_trigger`，不由应用启动自动执行。附件 Embedding/vision
连接配置和策略资源选择见[模型连接配置](业务知识权限/05-附件重建实施与试跑记录.md#模型连接配置与重建边界)
。固定任务不要求调用方提供模型资源 ID，也不唯一匹配既有模型；投资策略使用既有 `INVESTMENT_PROJECT_V1`，多个策略匹配时可由
`policy-resource-id` 明确选择。投资与金属计划每天 01:00（`Asia/Shanghai`
）运行。
部署前应先确认新 JAR 与 016
结构匹配；本次没有在生产库执行迁移、部署或重启。自动化的回执过滤、手工处理边界和试点状态见[附件重建实施记录](业务知识权限/05-附件重建实施与试跑记录.md#4-系统自动化试点)。

计划本身不绑定任意入口资源：投资目标使用已发布的 `INVESTMENT_PROJECT_V1` 策略及配置生成的 Embedding 模型，金属目标使用配置生成的
Embedding
和视觉模型。策略和模型按资源自身的
`USE`/类型/能力规则校验，不把计划可见或管理员身份当成资源选择规则。016 在 015 后应用；整合 DDL 已含两者，新增库初始化仍需采用项目规定的整合顺序。

内部计划回调由应用进程 POST 到自身的 `http://127.0.0.1:<local.server.port>`（含配置的 WebFlux base
path），部署环境必须允许应用所在网络命名空间访问该回环端口。默认监听 `0.0.0.0` 时回环访问可达；无需经 Nginx
暴露内部路径。若环境只允许经代理访问或隔离了回环流量，计划执行会失败，应先修正应用本机网络可达性。

投资附件「立即触发」按发起人刷新当前身份及管理员角色，使用该人员的 GIMS 项目授权。首次创建目标库时归发起人。投资凌晨任务和金属计划由平台本地
管理员维护资源。投资凌晨任务的项目清单和索引校验固定读取 GIMS 账号 `v_liyu` 的权限。若 GIMS 授权查询失败，本轮项目采集记为失败，全局附件按其
独立路径处理。 [触发身份与目标库归属](业务知识权限/05-附件重建实施与试跑记录.md#4-系统自动化试点)

项目知识库策略使用 `db/011_knowledge_project_policy.sql` 和 `db/012_knowledge_policy_resource.sql`，在已核对现有
`knowledge_base_definition`、`tool_definition` 结构及前置增量后按顺序执行。011为知识库增加 `policy_resource_id`、
`policy_type` 和 `project_id`；012为 `KNOWLEDGE_POLICY` 工具资源增加固定 `policy_type`
持久化列，并用数据库检查约束限制已开放策略代码。应用启动不会自动执行，不能在未知目标库上重复运行。

知识库路径仅在配置了 `INVESTMENT_PROJECT_V1` 策略时调用投资平台权限服务；独立 HTTP 请求的受限 GIMS 签名模式见 [3.5](#35-独立-http-请求能力)。两者复用的服务端配置项如下：

| 配置                                                 | 环境变量                                                  | 说明                                                                          |
|----------------------------------------------------|-------------------------------------------------------|-----------------------------------------------------------------------------|
| `agent.external-api.base-url`                      | `NEWPLATFORM_INVESTMENT_PERMISSION_BASE_URL`          | 投资平台服务根地址，必须是 HTTP(S) 且不带查询参数或片段；默认 `https://gims.sec.com.cn`               |
| `agent.external-api.ak`                            | `EXTERNAL_API_AK`                                     | 上游要求的 `ak`，默认 `deepEnergyWisdom`                                            |
| `agent.external-api.sk`                            | `EXTERNAL_API_SK`                                     | 仅服务端本地签名使用的 `sk`；不写入请求体、请求头或日志，建议放入被 Git 忽略的 `config/credentials.local.yml` |
| `platform.investment-permission.enum-item`         | `NEWPLATFORM_INVESTMENT_PERMISSION_ENUM_ITEM`         | `getPermissionLogic` 的权限类型：`0` 境外、`1` 国内、`2` 轻资产；空值默认 `0`，请求始终显式传递          |
| `platform.investment-permission.project-code-type` | `NEWPLATFORM_INVESTMENT_PERMISSION_PROJECT_CODE_TYPE` | `getProjectCodeAll` 的 `type`，默认沿用旧客户端 `1`                                   |

新平台版 `server/src/main/java/com/shenzhenenergy/newplatform/integration/gims/AgentExternalApiClient.java` 是唯一
GIMS/用户管理出站客户端，已迁移旧客户端的全部既有方法和配套
DTO，包括项目权限、项目编码、项目信息、附件/知识文档、项目阶段、股东、资金/合同、模板、字段字典、用户及部门查询、办理指引和流式附件下载。知识策略适配器只负责把
`GetPermissionLogicResponse`、`GetProjectCodeAndNameResponse` 转成平台权限模型，不重复实现 HTTP 或签名。`ak/sk` 使用
`agent.external-api` 配置，或由 `EXTERNAL_API_AK`、`EXTERNAL_API_SK` 注入；本机验证可写入被 Git 忽略的
`config/credentials.local.yml`。

适配器以可信平台主体的 `userName` 发送 `getPermissionLogic`，在 GIMS 客户端边界把字符串形式的 `result` 解析为旧 DTO
的类型化项目列表；项目候选再调用 `getProjectCodeAll` 补齐编码和名称。普通策略不访问该地址。未配置地址或 `ak/sk`
时，只有实际使用项目策略的创建、维护或 Run 受保护操作失败，普通知识库不受影响。部署后仍需用合成人员和真实上游分别验证请求身份、错误映射和项目
A/B 隔离；本轮未执行迁移、联调、部署或重启。

续办已具体授权本任务新建且可回收的本机隔离容器/空库、测试身份及本检出临时应用，监听仅限回环随机空闲端口；允许在这个新空库通过既有领域接口发布合成
MODEL/AGENT 作为测试执行依赖。该例外不授权发布对话创建产物，不触发计划，不涉及既有业务数据、服务、凭据或外部费用。未借已有
18080/15173 服务证明效果，历史 28080/25173 也不是新的部署默认值。受控 provider
用于机制验证并随每次尝试清理，不冒充真实模型验收。当前授权、结果与边界见 [统筹续办记录](对话式资源创建/08-统筹续办验证记录.md)
，后续修复适用的结构版本必须另行核实。

回退首先关闭新入口并核对活动批次，保留真实草稿、材料、Skill版本及成功回执；禁止自动删表、自动清理业务对象或重建成功步骤。存在CREATION交互后，不能直接删006字段并恢复node_id非空约束来假装无损回退；需与应用版本协调，实际结构撤销/数据恢复由获批操作者按备份及审计要求单独执行。

## 13. 外部票据认证增量与入口

部署本次身份 Mapper 前，在已应用007的目标库审阅并受控执行 [013_external_auth.sql](../db/013_external_auth.sql)，核对既有008～012增量。新建7张外部认证配置/映射/审计/票据摘要表，扩展用户资料来源、最近登录来源、组织目录来源和会话来源列；002执行器和应用启动不会自动执行013。必须先升级结构，再部署对应前后端，不能直接对旧结构运行新Mapper。SQL仅供审阅，本轮未在业务库或真实PostgreSQL实例执行，不可据源码存在推断已迁移。

平台域名应提供 HTTPS，同源转发 `/auth/ticket/` 到后端并保留方法、正文和所需票据字段；认证入口不可回退到Vue页面。Vite仅增加开发代理，不提供生产TLS。Cookie固定Secure/HttpOnly/SameSite=Lax；目标HTTPS与浏览器需另验收。认证日志不保留查询串、请求正文、Cookie或Authorization；平台303成功后地址栏不再带票据，不能替代代理入口脱敏。

在013之后、新Mapper部署之前，受控审阅执行[014](../db/014_external_auth_business_adapters.sql)。它新增
`auth_business_system`
目录，初始化旧业务及investment，增加业务唯一关系约束，并删除旧服务鉴权、调用协议/字段映射和人工外部根字段。删除列前备份并核对历史配置；没有同名代码实现的旧业务须补代码或先停用。新旧Mapper不可同时使用删除列后的库；回退须恢复匹配的结构/数据备份和应用版本，不可仅换回旧JAR。本轮未执行014或任何业务库写入。

业务标识仅通过受审阅 SQL 登记。使用真人管理员的“认证接入管理”从尚未配置的业务中选择连接器，配置校验地址、超时和组织归属。默认新建系统顶级组织。
绑定已有组织时选择有效根节点，该根继续受既有目录状态约束。外部创建的子组织不参加用户中心全量缺席标记。映射产生后保留已有根绑定。

投资助手与平台部署在同一 HTTPS 源时，将 `investment` 连接器校验地址设为真实投资域名下的
`/rest/getTokenCode`，将登录入口 `investment` 的票据来源设为 `HEADER`、字段名设为 `Cookie`、默认目标设为
`/workbench`，并在白名单加入 `/workbench`。启用连接器和入口后，投资助手新标签页访问
`/agentPlatform/auth/ticket/investment`。投资 Cookie 的 Path 必须覆盖该入口地址。投资 Cookie 查人和标准票据校验均由
`AgentExternalApiClient` 附加 GIMS 签名，校验地址须与 `agent.external-api.base-url` 同源。

页内调用时确认投资 Cookie 也覆盖 `/agentPlatform/auth/ticket/investment/exchange`。使用投资系统已登录的浏览器同源
发起 POST，核对兑换成功返回 `204`、同页访问 `/agentPlatform/api/auth/me` 的身份，以及投资会话过期时的 `401`。
上游 HTTP 失败按既有认证错误契约处理。换号验收使用同一浏览器保留 A 的平台 Cookie，再以 B 的投资登录态兑换，核对平台返回 B。

正式环境的模拟登录开关和管理员应急入口见[生产登录说明](#生产登录与管理员应急入口)。
外部认证由连接器和入口各自的 `enabled` 控制。停用任一来源会阻断关联会话后续认证。

首次有效认证自动固定外部根；已存在根映射继续沿用。014删除的手填外部根约束在尚未形成映射时不再保留，切换前核对业务返回根。

真实投资域名、Cookie
路径和目标网关转发需在部署环境联调。详细配置、迁移及验证范围见[当前接入规范](认证与单点登录/05-业务适配器与接入规范.md)
，后续代码接入按[项目Skill](../.agents/skills/enterprise-agent-external-auth/SKILL.md)。

## 14. HTTP 请求能力 017 增量

部署本轮 HTTP 请求功能前，在已应用 016 的目标库审阅 [017_http_request_capability.sql](../db/017_http_request_capability.sql)，核实目标、备份、`misdb_gims` 角色及应用版本后，由获授权操作者执行。应用启动不执行 DDL，`scripts/migration/schema.py` 也不扫描此根目录增量。现有整合 `newplatform_ddl.sql` 是截至 016 的快照；新空库按既有初始化顺序完成后，仍须单独补 017。

017 扩展 `asset_resource` 类型检查，新增 `http_request_definition` 并紧跟 SELECT/INSERT/UPDATE 赋权，使用 `(revision_id, resource_type)` 绑定真实 HTTP_REQUEST 修订。`tool_definition` 增加带资源类型复合外键的 HTTP 能力引用，发布版本通过原 `asset_dependency` 冻结。计划与触发约束新增非内置 HTTP_REQUEST 分支，触发 `run_id` 为空；保留 RUN、固定内置 HTTP 及原计划/目标类型复合外键。

旧资源、旧 `TOOL.kind=HTTP` 和旧计划不做自动转换。结构应先于使用新 Mapper 的应用部署；未升级数据库时，新 Mapper 读取新增工具列也会失败，不能只隐藏页面。回退应用前核对是否已有新类型资源、引用工具及计划；按备份和审批恢复匹配版本，不自动删表、删除凭证或清理真实记录。

2026-11-26 本轮已在任务隔离 PostgreSQL 9.2 实跑 017，并初次确认真实 GIMS HTTP 200、业务码 200、返回 1 项，以及本地协议模型驱动的真实 AgentScope 工具 `SUCCESS`、Run `COMPLETED`。这些是隔离执行链证据，不表示既有业务库已升级或生产已部署；最终复测、浏览器验收、完整命令及限制见 [变更记录](CHANGELOG.md)。

部署后核对 [allowed-origins 与鉴权配置](#35-独立-http-请求能力)，使用获准的合成或脱敏入参依次检查草稿预览、试跑、发布、引用工具及默认停用的自动化计划。试跑及触发会实际外呼，须在授权目标和时间内执行。业务返回按能力映射交给当前调用者，不写入公开验收材料。

排障检索 `http_request_succeeded` / `http_request_failed`，按 `resourceId/version/traceId/requestId/source` 关联方法、状态、耗时和错误码。计划另按 `scheduleId/triggerId` 查触发终态，HTTP_REQUEST 成功为 `SUCCEEDED`，无关联 Run；受理记录不代表请求已执行。日志不记录完整请求、凭证或上游原始响应。错误码与合同见 [接口契约](API.md#17-独立-http-请求能力)，操作示例见 [使用指南](HTTP请求能力设计.md)。

### 14.1 默认聊天创建 HTTP 请求

在 017 后、发布本版后端前，由获授权的部署人员应用 [018 增量](../db/018_conversational_http_request.sql)。018 在原提案类型约束中加入 `HTTP_REQUEST`，保留已有类型和记录。新空库完成包含 016 的整合初始化后，顺序应用 017 和 018。内置 Skill 在 JAR 内，用当前模型的工具调用加载。

排查提案可检索 `http_request_creation_proposed` 和 `http_request_creation_failed`，使用 `runId`、`requestId`、`proposalId`、`phase`、`missingCount` 或 `errorCode` 定位。实际创建回执和 `RESOURCE_CREATED` 审计在用户确认后产生。
