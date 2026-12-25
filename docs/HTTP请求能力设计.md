# HTTP 请求能力使用指南

2026-11-26，适用于基线 `901c57c` 之上的本轮未提交实现。本文取代原设计稿，说明当前只读 HTTP 请求能力；迁移及最终验收结果见 [部署说明](DEPLOYMENT.md#14-http-请求能力-017-增量) 和 [变更记录](CHANGELOG.md)。

## 1. 从配置到调用

在「能力目录 → HTTP 请求」新建独立的 `HTTP_REQUEST` 资源。选择请求方式、地址、参数和响应契约，保存草稿后打开「试跑」，先「预览请求」，再显式「发送请求」。发布后，新建工具选择「引用 HTTP 请求能力」，或在自动化任务中选择「HTTP 请求」目标。

```mermaid
flowchart LR
    A[HTTP_REQUEST 草稿] --> B[不可变发布版本]
    B --> C[TOOL 引用及冻结依赖]
    B --> D[自动化计划及版本快照]
    B --> E[真人直接调用]
    C --> F[统一 HTTP 执行]
    D --> F
    E --> F
    F --> G[获准的上游业务接口]
```

上游地址和鉴权由维护者配置。调用者只填写已声明的业务参数。当前支持 `GET`、只读查询 `POST`、`HEAD`、`OPTIONS`；发布和试跑要求明确 `readOnly: true`。HTTP 方法不代替业务性质确认，维护者须确认所接接口确为查询。

新资源保存允许未完成草稿；试跑和发布要求完整定义。预览及试跑读取已保存草稿，尚未保存的表单不会自动成为本次请求配置。

### 在默认聊天创建

具备资源创建权限的用户可在默认聊天说「帮我创建一个只读 HTTP 请求」，并给出接口用途、请求方式、地址和已知的入参、返参。也可提供脱敏 curl 或接口文档。智能体按对应指引追问缺少的信息，沿用前文已确认的内容。上游需要密钥时，在草稿的独立凭证入口填写。

信息齐全后，智能体生成创建预览。用户在预览中确认后，能力目录新增一条 HTTP 请求草稿。维护者可打开回执中的草稿，配置凭证并按需试跑、发布和引用。 [内置 Skill 导航](../server/src/main/resources/builtin-skills/resource-creation/SKILL.md) · [HTTP 创建指引](../server/src/main/resources/builtin-skills/resource-creation/references/http-request.md)

## 2. 配置字段

配置放在资源 `config` 中，顶层资源仍使用统一的名称、说明、维护组织、分类、标签和版本字段。

| 字段 | 当前契约 |
| --- | --- |
| `method` | `GET`、`POST`、`HEAD`、`OPTIONS`；省略默认 `GET`。 |
| `url` | HTTP(S) 地址模板；仅路径允许 `{parameter}`，查询参数通过映射定义。源必须在部署允许列表中。 |
| `timeoutSeconds` | 1 至 60 秒整数，省略默认 30 秒；覆盖本次 HTTP 请求与响应读取。 |
| `bodyEncoding` | `NONE`、`JSON`、`FORM`；只有 `POST` 支持 JSON 或表单正文。省略时 POST 默认 JSON，其余默认 NONE。 |
| `headers` / `body` | 不含秘密的固定请求头和正文对象；鉴权头、身份头与传输控制头不可通过普通请求头配置。 |
| `inputSchema` | 平台既有对象参数 Schema，支持说明、必填、默认值和枚举。调用前补缺省默认值，再校验参数；未声明参数拒绝。 |
| `parameterMapping` | 以入参名为键，值为 `{ "in": "path/query/header/body", "name": "下游字段名" }`；每条映射只选择一个位置。 |
| `responseType` | `JSON`、`TEXT`、`EMPTY`；默认 JSON，HEAD 默认且只能使用 EMPTY。 |
| `outputMapping` | 以返回字段名为键、JSON Pointer 为值，对 JSON 响应取值并重命名。未取到字段时不生成该字段，是否必填由输出 Schema 决定。 |
| `outputSchema` | 校验最终映射结果对象；空对象表示不启用输出校验。 |
| `successStatusCodes` | 可接受状态码的整数数组；省略或空数组默认接受 `2xx`。 |
| `successCondition` | 可选 JSON 业务成功条件，如 `{ "pointer": "/code", "equals": 0 }`；比较保留 JSON 类型，数字 `0` 与字符串 `"0"` 不等价。 |
| `authMode` | `NONE`、`HEADERS`、`GIMS`，见下节。 |
| `readOnly` | 发布及试跑须为 `true`。 |

未配置单个参数映射时，无正文请求默认进入同名 Query，JSON/表单请求默认进入同名 Body。Path 必须与地址占位符一一对应，只接受单个有效路径段；Header 参数必须是合法文本。Query 和表单按位置编码，标量数组以重复字段发送；JSON 正文保留数字、布尔值及数组类型。

以下是**合成配置示例**，域名和项目编号仅用于说明，不是可直接调用的服务：

```json
{
  "type": "HTTP_REQUEST",
  "name": "查询示例项目进度",
  "config": {
    "method": "GET",
    "url": "https://api.example.invalid/projects/{projectCode}",
    "timeoutSeconds": 15,
    "bodyEncoding": "NONE",
    "headers": { "Accept": "application/json" },
    "inputSchema": {
      "type": "object",
      "properties": {
        "projectCode": { "type": "string", "description": "示例项目编号" },
        "asOf": { "type": "string", "description": "查询截止时间" }
      },
      "required": ["projectCode"],
      "additionalProperties": false
    },
    "parameterMapping": {
      "projectCode": { "in": "path", "name": "projectCode" },
      "asOf": { "in": "query", "name": "asOf" }
    },
    "responseType": "JSON",
    "successCondition": { "pointer": "/code", "equals": 0 },
    "outputMapping": { "items": "/data/items" },
    "outputSchema": {
      "type": "object",
      "properties": { "items": { "type": "array" } },
      "required": ["items"]
    },
    "authMode": "NONE",
    "readOnly": true
  }
}
```

无输出映射的 JSON 响应包装为 `{ "data": <上游JSON值> }`，TEXT 包装为 `{ "data": "文本" }`，EMPTY 返回 `{}`。成功的 204 且未配置业务条件或字段映射时也返回空结果。Schema 应针对这个最终结果对象编写；合法空数组可以作为成功结果。

## 3. 鉴权与独立凭证

- `NONE`：无需上游鉴权。
- `HEADERS`：先保存资源草稿及地址，再在「独立凭证」单独保存 1 至 16 个非空凭证请求头，可用于 Bearer 或专用 API Key 头。整组提交替换同一地址绑定的凭证，页面不回显旧值。
- `GIMS` 由真人平台管理员维护或执行。根据上游接口文档选择 `GET`、`POST`、`HEAD` 或 `OPTIONS`。目标与 `agent.external-api.base-url` 同源，即协议、域名和有效端口一致，接口路径可更换，不再固定为权限查询接口。Query 通过请求参数映射生成。服务端复用 `agent.external-api.ak/sk`，每次调用生成时间戳和签名。项目名称、资金汇总、合同总额及后续同源查询接口均可配置，无需逐个登记签名路径。

HEADERS 凭证使用现有 `platform.credentials.encryption-key` 加密，独立存入凭证表，绑定**资源 ID、规范化源和路径模板**，不进入资源配置、发布快照或普通目录 DTO。改源或改路径后，须为新地址单独保存凭证；同一绑定轮换后，旧发布版本后续调用也使用当前凭证。发布版本冻结请求定义，凭证按独立绑定解析。

预览展示方法、解析后的 URL、正文编码和脱敏请求头，不发送业务请求。实际请求由服务端注入鉴权及 `X-Trace-Id` / `X-Request-Id`；调用者不能覆盖身份或签名头。GIMS 模式仍受平台管理员、精确同源及部署允许源约束；不接受不同协议、子域或不同有效端口，能力 USE 不会转化为服务签名权限。旧权限查询定义可继续使用，其他接口按上游契约配置路径及参数后保存、试跑并发布；本次代码变更需部署后生效。

编辑器只读展示系统请求头 `x-agentPlatform-user`，预览显示实际账号。平台从当前执行人的人员资料读取 `userName`。试跑、直接调用和工具使用对应执行主体，自动化取计划所有者。系统值优先于静态、映射或凭证中的同名请求头，名称忽略大小写。API Key 调用省略此真人身份头。请求体中的 `userName` 参数仍按请求映射独立传递。

## 4. 发布、工具与权限

HTTP 请求复用资源草稿、不可变发布版本、资源包和 `USE/VIEW/EDIT/PUBLISH/ASSIGN`。配置查看、编辑、发布和分配仍分别校验对应动作。仅有 USE 的用户可经安全合同接口取得已发布的输入和输出 Schema；普通目录和详情不会因 USE 返回 URL、请求头、正文或凭证。

工具使用以下引用配置，所有 ID 均为示例：

```json
{
  "type": "TOOL",
  "name": "查询示例项目进度工具",
  "config": {
    "kind": "HTTP_REQUEST",
    "httpRequestId": "示例HTTP请求资源ID",
    "readOnly": true
  }
}
```

保存及发布时校验所选能力真实类型、当前 USE 和已发布状态。工具发布时将能力版本写入冻结依赖，输入输出从该版本继承。能力发布新版后，既有工具继续使用冻结版本；维护者须重新保存、发布工具才更新依赖。向他人开放工具或给共享工具新增依赖，继续经过原发布图和转授校验。执行刷新当前身份及权限，停用或撤权影响后续调用。

智能体选择引用工具，不能把独立 HTTP_REQUEST 当作普通工具直接绑定。旧 `TOOL.config.kind=HTTP` 的独立配置方式继续保留；其配置和执行契约沿用旧路径，不自动改写成新资源。

## 5. 自动化任务

自动化页面选择 `HTTP 请求` 目标，关联已发布且有权 USE 的资源，填写参数并绑定版本。创建时目标类型固定，新 HTTP_REQUEST 任务默认停用，维护者确认参数后显式启用。支持原有的一次性、间隔、Cron、错过执行和重叠策略；既有 RUN 及系统内置 HTTP 计划继续沿用原规则。

合成请求示例：

```json
{
  "name": "每小时查询示例项目",
  "targetType": "HTTP_REQUEST",
  "resourceId": "示例HTTP请求资源ID",
  "publishedVersion": 1,
  "kind": "INTERVAL",
  "intervalSeconds": 3600,
  "timeZone": "Asia/Shanghai",
  "parameters": {
    "projectCode": "DEMO-001",
    "asOf": { "$source": "scheduledAt" }
  },
  "enabled": false
}
```

`{"$source":"scheduledAt"}` 仅可绑定到 Schema 显式声明为 `string` 的参数，执行时替换为本次触发的计划时间。其他参数保持固定值，字符串内容不作模板插值。保存或换版本时按对应 Schema 校验参数，已有任务省略 `publishedVersion` 时保留原绑定；显式更新版本后才使用新版定义。

HTTP 请求共用 `auto_schedule/auto_trigger` 的领取、队列、去重和触发历史，在领取事务提交后发送。每次领取只发起一次业务请求，不自动重试。手动触发返回受理记录，须查看 `/api/schedules/{id}/triggers` 的最终状态；HTTP_REQUEST 触发不创建 Run，`runId` 为空，成功为 `SUCCEEDED`，失败为 `FAILED`，重启后的未完成执行按 `INTERRUPTED` 保留。触发历史保存开始/结束时间及 HTTP 状态、方法、耗时摘要，不保存业务响应正文。

## 6. 部署、排障与验证边界

升级需先审阅并应用 [017 增量](../db/017_http_request_capability.sql)，前置为 016。017 新增每修订的 `http_request_definition`、工具类型化引用和用户计划目标分支，保留现有复合外键。该文件不由应用启动或 002 目录执行器自动执行，现有整合 DDL 快照未包含 017，新空库初始化后也需单独补此增量。

默认聊天创建 HTTP 请求还需在 017 后应用 [018 增量](../db/018_conversational_http_request.sql)。内置 Skill 随后端 JAR 加载，新类型指引维护在该 Skill 的 `references/` 目录并加入根导航。

部署端以 `platform.http-requests.allowed-origins` 登记逗号分隔的精确源，空列表拒绝全部请求；详见 [出站配置](DEPLOYMENT.md#35-独立-http-请求能力)。源包含协议、主机和有效端口，不使用路径、通配符或后缀匹配。HTTP 执行禁止重定向、禁止自动重试，响应读取最多 1 MiB，单次超时最多 60 秒。调用超时或连接中断后需人工核查，重新发送属于新的查询。

`424 HTTP_CREDENTIALS_MISSING` 表示来源校验已通过，平台发出请求前找不到当前资源、源和路径绑定的独立凭证。为当前地址保存凭证后可直接预览或试跑。同一资源中地址一致的草稿和发布版本使用相同凭证绑定。

成功与失败日志分别检索 `http_request_succeeded`、`http_request_failed`，字段包括 `source/resourceId/version/method/status/elapsedMs/traceId/requestId/code`；凭证保存检索 `http_request_credentials_saved`。自动化另以 `scheduleId/triggerId` 关联触发终态，工具通过原 Run 的工具事件和能力审计观察。日志不记录凭证、完整入参或上游正文。

2026-11-26 本轮已在任务隔离 PostgreSQL 9.2 执行 017。初次真实 GIMS 请求取得 HTTP 200、业务码 200、返回 1 项；真实 AgentScope 执行结合本地协议模型及该上游，工具事件为 `SUCCESS`，Run 为 `COMPLETED`。这些记录用于确认请求与工具链路，不代表真实外部模型、所有业务接口或既有生产部署已经验收；最终复测、浏览器检查和剩余限制以 [变更记录](CHANGELOG.md) 为准。

整批翻页、上传下载、OAuth 自动续期、结构化或批量接口导入、认证接入复用，以及有写入副作用的接口见 [后续规划](平台后期规划.md#3-http-请求能力的后续扩展)。

实现入口：[配置契约](../server/src/main/java/com/shenzhenenergy/newplatform/capabilities/HttpRequestDefinition.java) · [专用 API](../server/src/main/java/com/shenzhenenergy/newplatform/capabilities/HttpRequestController.java) · [统一执行](../server/src/main/java/com/shenzhenenergy/newplatform/capabilities/HttpRequestService.java) · [独立凭证](../server/src/main/java/com/shenzhenenergy/newplatform/capabilities/HttpRequestCredentials.java) · [调度](../server/src/main/java/com/shenzhenenergy/newplatform/runtime/ScheduleService.java)。

## 7. 导入投资工具配置

导入脚本在已应用 017 增量的 `newplatform` schema 建立 10 条 HTTP 请求草稿及 10 条引用工具草稿。维护人取自「深圳能源智能助手」，导入时核对该智能体的资源
ID 及已确认的维护组织。每组资源使用固定 ID，已存在同 ID 时整批回滚。 [导入 DML](../db/seed_investment_http_tools.sql)

1. 在目标库的 `psql` 或 `vsql` 中执行 `\set ON_ERROR_STOP on`，再用 `\i` 读取 SQL 文件。成功提交后末尾返回 10 组工具和
   HTTP 资源。
2. HTTP 草稿使用生产投资网关的 `/agentGateway/api/proxy/agent-service/api/internal/investment-tools/<工具名>` 路由。
   平台按部署登记的网关地址在 `Authorization` 中携带短时用户凭证。 [生产配置](DEPLOYMENT.md#生产投资工具-authorization)
3. HTTP 能力的「鉴权方式」保留 `NONE`，出站身份由平台统一处理。网关按核验出的账号转发业务头、正文和链路字段，并为投资服务
   附加内部 Token。本地直连可使用
   `https://127.0.0.1:8088/api/proxy/agent-service/api/internal/investment-tools/<工具名>`。
   查询客户商务数据的 CRM 登录链路以目标环境联调为准。 [本地双向 TLS](DEPLOYMENT.md#投资工具网关双向-tls)
4. 发布所需的只读 HTTP 能力，再编辑保存并发布对应引用工具。引用工具保存时要求目标 HTTP
   请求已发布，工具发布时会冻结该版本。在「深圳能源智能助手」编辑绑定后，再按原有权限流程发布智能体。

已导入旧配置时，用平台资源接口更新 10 条 HTTP 能力草稿的地址和鉴权方式。为已发布的 HTTP 能力、引用工具和智能体按依赖顺序发布新版本，保留历史发布修订。3
条有写入或附件发布的工具保留为草稿。

各请求均为 `POST` JSON，按以下契约传递。HTTP 成功码配置为 `200`，保留接口自身的业务状态。工具结果中 `result` 承载业务对象，
`artifacts` 保留附件元数据，`toolName`、`traceId`、`requestId`、`runId` 用于关联投资服务日志。

| 工具接口                                  | 正文参数                                                                     | `result` 主要字段                                    |
|---------------------------------------|--------------------------------------------------------------------------|--------------------------------------------------|
| `list_authorized_projects`            | 可选 `enumItem` 和 `keyword`。范围接受字符串或整数 `0` 境外、`1` 国内、`2` 轻资产，缺省为境外         | `projects` 含项目编码和名称，`hasMore` 当前为 `false`        |
| `get_project_info`                    | `projectId` 接受编码串或非空数组。兼容成对的 `projectReferenceType` 和 `projectReference` | 单项目中文明细、批量 `projects` 或候选澄清                      |
| `get_project_phase_progress`          | `project_id`、`project_name` 或 `candidate_ordinal`                        | 当前阶段、可用工作内容、全部阶段的 `stageProgress` 或候选澄清          |
| `get_template_configuration`          | 项目选择参数和必填 `project_stage_name`、`work_content`                            | `code`、`msg`、包含材料与指引的 `data`，或候选澄清               |
| `query_capital_report_data`           | `projectId`、`projectName` 或 `candidateOrdinal`。可选 `year`、`month` 成对传入    | 项目、实际年月、资金数据 `data` 和 `snapshotId`               |
| `generate_project_flow_html`          | 项目选择参数、可选 `projectStageName`、必填 `workContent`                            | `status`、`fileName`、阶段和工作内容，文件引用见 `artifacts`    |
| `query_customer_business`             | 必填 `queryType`，相应的 `customerId`、`activityId`、`filters`、`page` 和 `size`   | 查询分支数据 `data`、`sources` 和 `notes`                |
| `query_handling_guide_template_items` | 必填 `templateName`、`projectCategory`                                      | `status`、`message`、阶段与工作内容组成的 `list`             |
| `create_handling_guide`               | 仅接受已在投资表单确认的 `draftId`                                                   | `status`、`items` 及处理原回执的说明                       |
| `generate_shenneng_ppt`               | 必填 `deckJson`、`fileName`                                                 | `status`、`fileName`、`fileSize`，文件引用见 `artifacts` |

生成项目流程 HTML、创建办理指引和生成 PPT 涉及业务写入或附件发布。三组导入草稿保留请求契约，当前平台的只读校验会拒绝试跑和发布。对应工具草稿在目标
HTTP
请求发布前无法通过编辑保存校验。 [平台发布校验](../server/src/main/java/com/shenzhenenergy/newplatform/capabilities/HttpRequestDefinition.java)
