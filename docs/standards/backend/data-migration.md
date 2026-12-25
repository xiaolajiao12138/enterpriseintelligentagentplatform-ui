# 数据、MyBatis 与迁移规范

本项目使用 PostgreSQL 类型化领域表与 MyBatis XML，不是 JPA/Flyway 工程。本文说明当前开发和部署边界；真实数据库状态必须对照目标实例、已执行记录和代码版本核验。

## 1. 当前持久化模型

- Mapper 接口与领域行位于 `server/src/main/java/com/shenzhenenergy/newplatform/persistence/`，SQL 位于 `server/src/main/resources/mapper/`，由 `PersistenceConfiguration` 加载。
- 领域 Data 负责关系装配和服务投影；`RecordDocument` 是服务层投影，不意味着可以把整个 `data` 写回一张万能表。
- 在线服务不加载旧数据迁移 Mapper，不把旧 `platform_record` 当在线读写模型。旧源数据只在显式离线迁移范围内处理。
- 资源、发布修订、依赖、包、角色、会话、运行、知识、文件和审计各有领域表及关系。不要把跨域字段堆入任意 JSON 来绕过结构设计。
- Schema、工具输入、框架状态等确有动态语义的专用字段可以保留 JSON 形式，但须遵守所属领域的类型和范围约束。

## 2. 查询与更新

1. 读写通过本领域 Mapper，SQL 参数使用既有绑定方式，不拼接用户提交的字段名、排序或条件；动态列/排序必须来自明确白名单。
2. 权限、组织、状态、关键字和分页使用一致过滤条件，页数据和 total 含义一致；不要查询全库后在 Java 或浏览器中过滤。
3. 保持 `status_cd` 墓碑、`row_version`、创建和更新时间、CAS 影响行数及稳定排序的既有语义。业务归档、文件入口移除与行墓碑不能混为一个状态。
4. 组合修改使用所属领域短事务，远端调用不放入长事务；不得跨领域绕过校验直接修改另一领域的底表。
5. 只读排障优先使用限定条件与只读事务；管理权限不等于读取所有私人正文的授权。
6. 在线 Mapper 中的固定业务表引用统一写成 `newplatform.<table>`，不依赖连接会话的 `search_path`；`information_schema`
   系统表、同一语句内的 CTE 名称以及经迁移入口校验的动态源/目标 schema 属于各自语义的例外。

## 3. SQL 文件的不同用途

| 路径                                            | 用途与限制                                                                                                                                   |
|-----------------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------|
| `db/001_initial.sql`                          | 历史投影表初始化材料，不是当前关系模型部署入口，不在现有业务 schema 上重跑                                                                                               |
| `db/002_relational/create/`                   | 关系模型分组建表 SQL，按当前文件内容和部署记录核验                                                                                                             |
| `db/002_relational/constraints/`              | 关系模型约束阶段 SQL，建表与数据准备条件满足后再执行                                                                                                            |
| `db/003_platform_roles.sql`                   | 历史独立角色增量；五张角色表的建表与 002 阶段内文件重叠，其他内容需逐对象对照，不能整份机械补跑                                                                                      |
| `db/004_platform_role_seeds.sql`              | 平台角色、成员包等初始化材料；按目标库、部署记录及启动初始化行为核验状态，不重复执行                                                                                              |
| `db/005_conversational_creation.sql`          | STAR-5 待审 proposal/step 增量，未执行；不在002扫描范围，先审查隔离目标、外键和部署/回退记录，不能以源码存在推断已部署                                                                |
| `db/007_userhub_identity.sql`                 | 真实人员/部门资料字段、同步时间及索引增量，删除旧身份来源三列；保留既有三表及其键。未在业务库执行，不在002执行器扫描范围，部署前审阅目标、备份和应用版本                                                          |
| `db/008_knowledge_chunk_strategy.sql`         | 知识库配置、索引代次及旧索引 checkpoint 的三个可空策略列；不修改已应用 002，不回填历史策略，新库亦需在初始化后应用；业务库未执行，先于新 Mapper 部署                                                  |
| `db/009_knowledge_vector_connection.sql`      | 默认/自定义向量连接七个可空类型列；定义四列、代次/任务及旧checkpoint各一列，bit25追加；旧无类型按Qdrant，不回填，先于新Mapper部署；业务库未执行                                                  |
| `db/010_knowledge_parent_child_chunking.sql`  | 父子策略五个可空类型列：定义/代次/旧checkpoint各一个父长度，切片角色及父ID；checkpoint仅追加bit26，旧普通切片不回填；先核对008/009，再于新Mapper前应用；业务库未执行                                 |
| `db/013_external_auth.sql`                    | 统一外部认证7张专用表，用户资料/登录来源、组织目录来源及会话来源列；在007身份结构后应用并核对008～012，不在002扫描范围；先于新Mapper部署。仅提交增量，业务库及真实PG执行未验证，见[实施记录](../../认证与单点登录/04-实施与验证记录.md) |
| `db/014_external_auth_business_adapters.sql`  | 013之后的新业务目录、目录外键/ID约束；默认新根，删除旧鉴权/协议映射及外部根字段。先备份核对再执行，新旧Mapper切换和回退须匹配结构；本轮未执行业务库DDL，见[当前规范](../../认证与单点登录/05-业务适配器与接入规范.md)             |
| `db/015_knowledge_attachment_migration.sql`   | 附件迁移目标、原件、业务来源及其版本、金属逐页报告，共五张表                                                                                                          |
| `db/016_system_http_schedules.sql`            | 扩展 `auto_schedule` / `auto_trigger` 以支持固定系统 HTTP 计划及触发摘要；旧 `RUN` 行以默认值兼容，不新增表，不由应用启动执行；部署新 Mapper 前须审阅并应用                               |
| `db/017_http_request_capability.sql`          | 新增 HTTP 请求类型化修订与工具引用，扩展用户计划及触发目标。在 016 后应用，见 [017 部署说明](../../DEPLOYMENT.md#14-http-请求能力-017-增量) |
| `db/018_conversational_http_request.sql`      | 在已有提案类型检查中登记 `HTTP_REQUEST`。在 017 后应用，见 [默认聊天创建部署说明](../../DEPLOYMENT.md#141-默认聊天创建-http-请求) |
| `db/cloud-agent-platform-20261027/` 及带日期的 DDL | 当次迁移或结构快照，不是自动跟随当前代码的通用初始化脚本                                                                                                            |

### 3.1 新空 schema 的两个整合文件（2026-11-22）

整合文件基于 `e60ff17` 整理，2026-11-22 在 `2c648610` 工作区增加附件迁移结构。已创建的空 `newplatform` schema 按以下顺序初始化。

1. [newplatform_ddl.sql](../../../db/newplatform_ddl.sql) 合并 001 的兼容结构、002 的 create/constraints 与 005～016
   的结构语句，共 113 张表（含旧投影及迁移账本）。保留索引、外键、检查约束、默认值和注释。003 角色结构已由 002 覆盖，012 重复添加的
   `tool_definition.policy_type` 已去重。
2. [newplatform_runtime_dml.sql](../../../db/newplatform_runtime_dml.sql)：预置 1 个系统主体、3 个菜单包、22 个菜单成员、5
   个角色、6 项能力、4 个角色包关系及 4 个 `USE` 动作、`investment` 业务标识。菜单和角色关系只随新父记录建立，重复执行保留已有配置、停用及墓碑；013
   的既有 `star` 来源修正和 014 的既有连接器业务目录登记单独保留。
3. 按顺序执行 [017 增量](../../../db/017_http_request_capability.sql) 和 [018 增量](../../../db/018_conversational_http_request.sql)。部署账户须先准备 `misdb_gims` 权限角色，整合快照包含 016。

两文件各有一个事务，使用 `SET LOCAL search_path TO newplatform`；不会自动创建数据库、schema、数据库角色或权限，也不写入
`schema_migration` 的历史执行记录。它们是空库整合快照，**不是既有业务库的升级脚本，不要与原增量或 `schema.py --apply` 混用
**。已有库仍须按对象和实际部署记录选择增量；014 原有数据导入与外键建立的先后顺序不得由本快照替代。

种子不包含真实人员/部门、角色人员分配、模型/工具/智能体等资源、认证连接器、API Key、凭证、会话、文件或运行数据；本地 `star`
首次登录、真实目录同步和管理员引导仍走现有代码。模型、Embedding、向量服务、用户中心及密钥等环境配置仍需部署方提供，因此种子初始化成功不等于智能体已能实际调用模型。

本轮在任务自有、无网络/端口/业务挂载的 PostgreSQL 9.2.4
临时容器中验证；原始增量及现有业务数据库均未修改。当前整合文件、运行种子和验证边界详见[本次变更记录](../../CHANGELOG.md#整合平台ddl与运行必备dml)
。此快照不会自动跟随后续源码变更，后续更新须重新核对源 SQL 和启动初始化逻辑。

不要在当前指南写死某一历史表数量、主机或端口作为部署事实。旧表字典中单资源授权表等内容可能已经移除，当前模型以 SQL、Mapper 和目标库受控部署记录共同核验。

### 3.2 生产客户端报错与 `body` 列兼容（2026-11-13）

生产 `vsql` 输出在 `CREATE TABLE tool_definition` 的 `body TEXT` 处报 `42601 syntax error`。整合 DDL 将该列写成
`"body" TEXT`，对应 `ToolDefinitionMapper.xml` 的查询、插入及更新也引用 `"body"`；保留小写列名、Java 属性及 JSON
字段，不改为大写或重命名。历史已应用增量及结构快照不改写。原生 PostgreSQL 9.2 的验证不能替代 Vastbase 当前兼容模式下的完整部署验收。

在 `psql`/`vsql` 中使用 `\set ON_ERROR_STOP on` 后通过 `\i /实际路径/newplatform_ddl.sql` 执行，保留首条错误及文件行号。整份
DDL 只有一个 `BEGIN`/`COMMIT`，不要把完整内容重复追加到文件。发生错误后先执行 `ROLLBACK;` 结束当前失败事务；后续重复脚本失败不会撤销此前已完成的
`COMMIT`。

如果输出为 `COMMIT` 后再次 `BEGIN`，并提示 `platform_record already exists`，应先检查文件是否重复，核对 `newplatform`
下的表和种子状态，不能通过删除模式或重跑初始化来处理。第一份 DDL 已提交且表数与本快照一致后，才继续执行独立的运行 DML；
`current transaction is aborted` 只是后续连带错误，应向前寻找首条错误。

## 4. 结构执行器的真实范围

[schema.py](../../../scripts/migration/schema.py) 遍历 `db/002_relational/` 下指定 `create` 或 `constraints` 阶段目录内的全部 `*.sql`，校验 SQL 与摘要，使用 `schema_migration` 记录执行文件。**它不扫描根目录的 003/004 等文件，但“文件路径未被扫描”不等于“相应 DDL 内容完全未覆盖”。**

当前 `db/002_relational/create/93-platform-roles.sql` 已在扫描范围内，包含 `auth_role`、`auth_role_assignment`、`auth_role_capability`、`auth_role_bundle`、`auth_role_bundle_action` 五张角色表，与根目录 003 的部分建表重叠；两文件的其他内容不完全等价。角色种子、额外约束和历史角色数据的处理须分别核验实际对象、摘要及部署记录，不能把 003/004 无条件作为“下一步”重复执行，也不能据角色表存在推断历史数据已迁移。

当前脚本绑定 Docker 容器 `agentcode-postgres92`，数据库名/schema 有白名单，并核验 PostgreSQL 9.2.4 或 9.2.23。它不是面向任意云库的通用部署命令。默认不带 `--apply` 只做预检，仍连接指定数据库，向标准输出打印摘要，但不自动生成本地证据文件；带 `--apply` 才执行写入并保存本地日志和 JSON 证据。需要留存预检结果时另行脱敏采集输出。前置容器或版本不满足时应报告受阻，不私自改目标绕过限制。

受控环境下的预检形式如下，仅作为命令说明，不应在文档任务中直接执行：

```sh
python3 scripts/migration/schema.py --database agent_platform --schema newplatform --phase create
python3 scripts/migration/schema.py --database agent_platform --schema newplatform --phase constraints
```

实际写入另需显式 `--apply`、目标确认及授权。生产或其他版本的 PostgreSQL 部署必须由维护者选择并验证适用流程，不能因为代码在旧环境通过就宣称新环境已兼容。

## 5. 增量变更要求

附件重建使用 [015 增量](../../../db/015_knowledge_attachment_migration.sql)
；系统计划在其后使用 [016 增量](../../../db/016_system_http_schedules.sql)。015
建立目标库、原件、来源、来源快照和金属报告领域表，采集进度跟随新知识库。016 扩展原有计划和触发关系以登记两项固定 HTTP
动作及终态摘要，`RUN` 类型经默认值兼容；复合外键和检查约束限定系统计划 ID 与目标类型。全量 DDL 同步包含
015/016。两项增量均须由获授权操作者审阅执行，应用启动不会自动执行。字段用途、计划边界及试点对账见[实施记录](../../业务知识权限/05-附件重建实施与试跑记录.md)。

- 已执行文件的摘要是审计依据，不能重写已应用 SQL 假装“尚未执行”。新增结构变更采用新的、可审阅的增量文件，并说明现有执行器是否覆盖它。
- 在同一个 SQL 文件中，每条新增的 `CREATE TABLE` 后必须紧跟同一张表的赋权语句，按应用实际操作向 `misdb_gims`
  授权。例如应用需要查询、插入和更新时，使用 `GRANT SELECT, INSERT, UPDATE ON TABLE newplatform.table_name TO misdb_gims`。
- 保持已要求的 PostgreSQL 9.2 兼容边界，不直接引入 `JSONB`、`ON CONFLICT`、`SKIP LOCKED`、`LATERAL`、新版本条件建索引/加列等语法；需要改变兼容目标时先明确范围及验收。
- 表、索引、唯一约束、外键、默认值和已有数据影响一起审阅；新增约束前查清历史数据条件，不靠静默截断或跳过记录解决冲突。
- 结构部署与数据导入是不同动作。执行前准备备份、目标识别和受控恢复方案，涉及写入须有授权；不承诺所有数据迁移都可通过一条自动回滚命令恢复。
- 同步代码、Mapper/XML、必要的字段字典/部署说明、验证记录及 [变更记录](../../CHANGELOG.md)，保留具体适用版本与证据。

## 6. 离线旧数据迁移

**历史受限工具警告：当前 MigrationCli 并未完全适配现行关系模型，不是通用导入工具。** 按本轮核查基线 `c1ae4d2`，`MigrationCatalog.TABLES` 仍要求 `iam_user_role`、`auth_resource_grant`、`auth_resource_grant_action` 三张当前 create DDL 不再声明的旧表；新增的平台角色、正文、凭证、包菜单和会话分享等领域也未完整进入该旧白名单。只按当前 create 结构准备的新目标库不能据此推断已满足旧工具条件；迁移适配方案和导入验收需另行完成。

[migrate.sh](../../../scripts/migration/migrate.sh) 使用已构建 JAR 的 `MigrationCli`，不会自动构建、建表、启停服务或读取秘密配置文件。它使用 `NEWPLATFORM_DB_URL`、`NEWPLATFORM_DB_USER`、`NEWPLATFORM_DB_PASSWORD`，与主应用当前账号变量 `POSTGRES_USER/POSTGRES_PASSWORD` 不同。

脚本默认 `preflight` 为只读预检；`import` 写目标类型表和迁移账本；`verify` 只读对账。**预检的 `ok=true` 或退出码 0 不等于可导入**：现有缺表分支可同时返回 `ok=true`、`targetReady=false`、`canImport=false`。必须检查 `targetReady`、`canImport`，以及报告中实际返回的 `missingTargetTables`、`issues` 等明细；缺表或问题未解决不得进入导入。不能为了通过预检而恢复已移除的单资源授权表/接口，或放宽保护条件。

入口对实例地址、数据库、schema 和旧版本还有既有约束，必须先看帮助及当前代码；不要拿它自动导入任意云实例或旧 runtime 业务文件。上述限制由静态表集合和控制流核对得出，不代表本轮连接数据库复现了故障，也不代表该迁移代码已经修复。

迁移期间记录源、目标、阶段、批次、映射、摘要、异常、对账与恢复边界。`migration_batch`、`migration_item` 的离线账本与 `schema_migration` 的 DDL 执行记录各有用途，不能混用。

## 7. 数据验证与历史资料

结构检查、数据对账、应用构建、HTTP、浏览器、外部联调是不同结论。历史 PostgreSQL 9.2 或云端切换材料只能按其实际版本和证据引用。旧查询背景见 [表模型专题](../../表模型重设计/README.md)，当前配置以 [部署指南](../../DEPLOYMENT.md) 为入口。
