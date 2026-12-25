# 测试与证据规范

验证深度随变更风险选择：先定向检查，再按需要扩大范围；有副作用的操作先确认环境和授权。通过结论必须对应实际命令、当前改动和证据，不把“应该通过”当结果。

## 1. 当前验证能力

- 前端 `build` 执行 `vue-tsc --noEmit` 与 Vite；`verify:sse` 使用 Node 内置断言验证流解析边界。
- 后端构建脚本使用 `-Dmaven.test.skip=true`，当前没有 `server/src/test/` 测试体系；后端打包成功不是单元或业务测试通过。
- 专项验证位于 `scripts/verification/`，包含 Python、JShell、Node、浏览器和直接数据库探针；脚本的目标、版本、依赖和副作用各不相同。
- 部分脚本固定旧端口、容器、数据库、JDK、模型 fixture 或开发身份，不可将其当作对任意环境安全的统一测试套件。
- 不虚构 `npm test`、pytest、ESLint 或不存在的全量测试命令；不要为纯文档工作增加一套测试平台。

## 2. 验证分层

| 层次 | 例子 | 可证明什么 | 不能据此证明 |
| --- | --- | --- | --- |
| 文档与静态检查 | `git diff --check`、链接/源码路径检查、`bash -n` | 对应文件格式、路径或 shell 语法 | 编译、服务可用、权限或模型效果 |
| 纯逻辑检查 | `npm --prefix web run verify:sse` | SSE 解析中的分片、中文、多行及 CRLF 等断言 | 真实代理、登录、运行取消或重启恢复 |
| 构建 | 后端清理打包、`npm --prefix web run build` | 编译、前端类型与产物构建 | 被跳过的测试、目标数据库部署或端到端行为 |
| 集成/HTTP | 专项 API、数据库和运行脚本 | 明确代码版本和目标环境下覆盖的行为 | 未执行的边界或另一环境 |
| 浏览器 | 专项浏览器脚本或人工操作 | 实际页面、交互、路由与展示 | 不在链路内的外部系统或生产容量 |
| 外部联调 | 真实 IAM、模型、Qdrant、S3 或业务工具 | 当次真实提供商和协议范围 | fixture 之外的所有协议、生产 SLA 或多副本能力 |

构建可能联网下载依赖并写入缓存/日志，不是零副作用；但不应因此擅自扩展为数据库或服务操作。

## 3. 按改动选择检查

| 改动          | 最小相关检查                             | 视风险补充                                        |
|-------------|------------------------------------|----------------------------------------------|
| 纯文档         | 差异、中文可读性、相对链接、源码路径、命令/变量对照、索引与变更记录 | 针对已有命令的无服务检查，不自动构建或启动环境                      |
| 前端展示/类型     | 前端构建                               | 正常/加载/空态/失败、路由直达、账号或会话切换                     |
| SSE 或聊天流    | SSE 解析检查、前端构建                      | 断流/游标/重复事件、取消与观察分离、中文、人工等待和重连                |
| 后端业务/API    | 后端清理构建及对应专项验证                      | 正常、非法输入、真实错误码、权限拒绝和重复请求                      |
| 角色/包/发布/Key | 相关前后端构建及专项用例                       | SELF/SUBTREE、来源并集、撤销、停用、冻结依赖、Key 绑定资源状态、私人内容 |
| 数据/持久化      | Mapper 与结构对照、受控目标预检、增量审查           | 数据对账、兼容语法、CAS/事务和恢复边界；不能只靠建表成功               |
| 启停/配置       | shell 语法、消费变量与输出路径核对               | 有授权的实际启停、健康、进程归属、日志和代理；不重启无关服务               |

这里只定义检查方向，不要求每个改动都执行全表。实际未执行的项必须标注原因。

## 4. 专项脚本入口与副作用

当前服务日志查询可从仓库根目录执行 `bash scripts/verification/operations/verify-service-log-query.sh`。使用 JDK 21
和已构建的后端
JAR，覆盖实际 WebFlux 路由、临时日志文件、回环 HTTP 和应用 Logger。可用 `SERVICE_LOG_QUERY_JAR` 指向隔离构建的候选包。

HTML 预览与水印验证：先运行 `bash scripts/verification/knowledge/verify-file-preview.sh`，再运行 `node scripts/verification/knowledge/verify-file-preview-browser.mjs`。前者要求 JDK 21、unzip 和已构建的后端 JAR，使用真实控制器、文件归属规则、合成元数据与临时文件；覆盖预览/下载姓名时间水印、编码、正文保留、响应长度、Range及访问拒绝，不连接数据库，认证过滤器和审计持久化不在其验收范围。后者要求前端依赖、Playwright 与 Chrome，使用真实 FilesView/ArtifactFiles 及前者记录的 HTML/CSP，检查桌面、窄屏、页内交互、水印滚动覆盖、下载后离线禁用脚本显示、源隔离与错误响应。两者仅启动各自回环 HTTP 服务并在结束时关闭，不调用模型或业务接口。证据默认写入 `evidence/html-watermark-20261201/`，可用绝对路径 `FILE_PREVIEW_EVIDENCE_DIR` 覆盖；原预览验证历史证据仍保留在 `evidence/html-preview-20261201/`。

| 入口                                                                                  | 注意事项                                                                                                                                                                                                     |
|-------------------------------------------------------------------------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `web/scripts/verify-sse.mjs`                                                        | 不依赖后端，不创建平台业务数据，可用于定向解析回归                                                                                                                                                                                |
| `scripts/verification/assets/verify-agent-collaboration-browser.mjs`                | 实际 AgentEditor、ResourceBinding、ResourcesView 与合成只读 API，验证同级协作候选、旧分类保存、绑定保留、取消/移除、错误/空态/只读、目录及窄屏深浅主题；需现有前端依赖、Playwright/Chrome，`AGENT_COLLABORATION_EVIDENCE_DIR` 隔离证据和 Vite 缓存，结束关闭自身回环服务和浏览器，不调用业务后端或模型 |
| `web/scripts/verify-run-trace.mjs`                                                  | 需支持 TypeScript 擦除的 Node（本轮 23.11.0）及现有前端依赖；合成事件经过实际 AG-UI 适配及轨迹投影，覆盖100段回答合并、实时/历史一致、分组隔离、原生思考回归和长正文；仅写 `web/node_modules/.cache/run-trace/`，不监听业务端口或连接业务服务                                              |
| `scripts/verification/identity/verify-login-browser.mjs`                            | 使用合成 API 检查模拟登录表单、停用模式提示、响应式布局、本机 HTTP 链接选取应急账号、已有会话时切换、错误重试和登录后刷新。需本机 Playwright/Chrome，可用 `LOGIN_BROWSER_EVIDENCE_DIR` 隔离截图和 Vite 缓存                                                                   |
| `scripts/verification/operations/verify-organization-scope-sql.sh`                  | 需 JDK21、已构建后端 JAR 和本机已缓存 PG9.2.4 镜像；当前 Mapper 生成真实 BoundSql，在任务自建无网络、无端口、无挂载容器中验证组织子树、去重、快照、本人边界及分页，结束清理自身容器；可用 `NEWPLATFORM_OPERATIONS_SQL_EVIDENCE_DIR` 隔离证据，不接触业务库                                    |
| `scripts/verification/runtime/README.md`                                            | 运行/工作流/调度等检查包含合成数据、协议 fixture 和分阶段重启；先读前置条件，不自动执行所有阶段                                                                                                                                                    |
| `scripts/verification/knowledge/README.md`                                          | 知识、索引与记忆依赖目标数据、模型及向量服务，按具体脚本核实                                                                                                                                                                           |
| `scripts/verification/knowledge/vector/`                                            | 默认/自定义向量连接的配置、凭证、持久化、隔离SQL与浏览器/HTTP协议夹具；仅使用合成数据及自有临时资源，具体命令和边界见[向量连接](../知识库向量连接.md)                                                                                                                     |
| `scripts/verification/knowledge/docling/verify.sh`                                  | JDK21和已构建后端JAR；offline仅自有loopback协议夹具，persistence为内存Mapper；live须显式指定测试服务，向外提交自动生成的DOCX/PDF/PNG并保存合成结果，不连接业务库、Embedding或向量服务；`DOCLING_EVIDENCE_DIR`隔离输出，见[解析说明](../知识文档解析.md)                             |
| `scripts/verification/knowledge/chunking/verify-chunking.sh`                        | JDK21、已有后端依赖；合成DOCX/HTML/PDF解析及既有分块回归，支持`legacy`基线；仅写专属证据，不连接业务服务或模型                                                                                                                                     |
| `scripts/verification/knowledge/chunking/verify-parent-child-chunking.sh`           | 父子两级正文覆盖、长度、归属、位置、页码、UTF16和旧策略一致性；`KNOWLEDGE_PARENT_CHILD_EVIDENCE_DIR`指定隔离输出，不访问数据库、模型或网络                                                                                                               |
| `scripts/verification/knowledge/chunking/verify-parent-child-retrieval.sh`          | 调用真实知识服务及内存/协议替身验证子块索引与父块返回、去重、重排、关键词回退及无效关联，并覆盖Docling任务续查/终态重试/未知提交/撤权留存；`KNOWLEDGE_PARENT_CHILD_RETRIEVAL_EVIDENCE_DIR`隔离输出，仅合成输入，不连接业务服务，见[分块策略](../知识库分块策略.md)及[解析说明](../知识文档解析.md)                 |
| `scripts/verification/knowledge/chunking/verify-persistence.sh`                     | 真实配置编解码、代次/previousIndex快照与策略漂移，使用内存Mapper，不代表数据库事务；`CHUNKING_PERSISTENCE_EVIDENCE_DIR`可隔离输出                                                                                                             |
| `scripts/verification/knowledge/chunking/verify-sql.sh`                             | 当前MyBatis BoundSql及008/009/010，在本机缓存PG9.2.4的自有无网络、无端口、无挂载容器中验证配置/代次/checkpoint和父子切片类型列及CAS并清理；`KNOWLEDGE_CHUNK_SQL_EVIDENCE_DIR`可隔离输出                                                                    |
| `scripts/verification/knowledge/chunking/verify-editor.mjs`                         | 当前编辑器策略、旧缺省保留、参数联动与保存约束；可用 `KNOWLEDGE_CHUNKING_EDITOR_EVIDENCE_DIR` 隔离回归证据，不覆盖历史结果；合成输入运行组件逻辑，不连接业务后端；结果见[分块说明](../知识库分块策略.md)和当次日志                                                                      |
| `scripts/verification/storage/README.md`                                            | 数据库/S3 场景可能创建对象、读取凭证或准备 MinIO，先确认目标和授权                                                                                                                                                                   |
| `scripts/verification/authorization/`                                               | 角色、组织、授权相关探针可能写库或创建资源，先核验当前契约和脚本覆盖                                                                                                                                                                       |
| `scripts/verification/resource_bundles/verify-deleted-member-transfer.sh`           | JDK21及已构建后端JAR，重新编译当前资源包、授权、角色和Key相关源码；真实服务与合成内存Mapper验证已清理成员分配、菜单/空包及拒绝路径，无业务数据库或上游调用；输出可由 `BUNDLE_VERIFY_EVIDENCE_DIR` 指定                                                                              |
| `scripts/verification/resource_bundles/verify-sql.sh`                               | 当前MyBatis BoundSql在本机缓存 `newplatform-pg924:9.2.4` 镜像创建的任务自有无网络容器执行；仅合成最小关系表、无端口和挂载，结束清理，不连接业务库；输出由 `BUNDLE_SQL_EVIDENCE_DIR` 指定                                                                          |
| [操作审计 HTTP 验收](../../scripts/verification/operations/verify-audit-http-isolated.sh) | JDK 21、已构建后端 JAR、本机缓存 PostgreSQL 9.2 镜像。启动任务自己的临时容器和回环实例，使用合成数据验证快照、授权、权限、CSV、链连续性和故障回滚。结束清理该实例和容器，输出由 `OPERATIONS_AUDIT_HTTP_EVIDENCE_DIR` 指定。                                                          |
| `scripts/verification/resource_bundles/verify-browser.mjs`                          | 已构建前端、`PLAYWRIGHT_MODULE` 和本机Chrome；仅合成API及自有loopback静态服务，覆盖清理展示、权限、菜单/空包及编辑历史保留，结束关闭浏览器和服务；输出由 `BUNDLE_BROWSER_EVIDENCE_DIR` 指定                                                                         |
| `scripts/verification/identity/external-auth/verify.sh`                             | 构建后验证真实认证领域服务、业务目录/唯一配置、默认新根、顶级组织API及动态SQL、代码响应转换、GIMS签名的合成回环HTTP、停用/审计/回滚；使用内存Mapper/事务，不连接业务库，不证明真实上游联调或014迁移；`EXTERNAL_AUTH_EVIDENCE_DIR` 指定证据目录                                                      |
| `scripts/verification/identity/verify-userhub.sh`                                   | 当前用户中心客户端、同步和身份隔离回归：Java21、合成人员、内存HTTP/Mapper与可回滚事务替身，无数据库/真实上游调用；部分断言为MyBatis静态契约，不等于SQL实跑；可用 `IDENTITY_VERIFY_EVIDENCE_DIR` 隔离本次证据                                                                     |
| `scripts/verification/identity/verify-platform-admin.sh`                            | 平台管理员角色定义保护及既有管理员授权的无服务回归；需 JDK21 和已构建后端 JAR，重新编译相关当前源码，使用合成身份和内存 Mapper/事务替身；不连接数据库、上游或业务服务，实际入口参数与证据见[实施记录](../组织与授权重构/04-管理员保护实施与验证记录.md)                                                             |
| `scripts/verification/identity/verify-organization-scope.sh`                        | 当前Controller/领域服务与Mapper BoundSql回归；管理员无限制、本人组织及有效下级、空范围，以及未传组织的本地/UserHub默认范围与显式越界拒绝；无业务服务/DB/远端请求，`ORGANIZATION_SCOPE_EVIDENCE_DIR` 指定独立输出                                                             |
| `scripts/verification/identity/verify-organization-scope-sql.sh`                    | 固定本机Docker Desktop endpoint及已缓存PG9.2.4镜像摘要，创建无网络/端口/业务挂载的任务容器，实跑当前Mapper的38个场景（20组织目录、18人员默认范围/子树/分页/count/去重）并清理自身容器；同用 `ORGANIZATION_SCOPE_EVIDENCE_DIR`，不连接业务库                                        |
| `scripts/verification/identity/verify-platform-admin-browser.mjs`                   | 当前前端构建的管理员卡片、普通角色及成员管理浏览器回归；仅用任务自有静态服务和合成 API，记录请求、错误和桌面/窄屏截图，结束关闭自身服务与浏览器；不代表真实后端权限验收                                                                                                                   |
| `scripts/verification/identity/verify-organization-scope-browser.mjs`               | 组织范围与Skill导入、运营、管理员授权/Key的合成API浏览器回归；`ORGANIZATION_SCOPE_PHASE=green` 验证选择，`readonly-labels` 验证范围外名称403保留合法记录及500错误；`ORGANIZATION_SCOPE_BROWSER_EVIDENCE_DIR` 指定输出，需本机Playwright，结束清理自有静态服务和浏览器，不连接业务服务  |
| `scripts/verification/identity/verify-browser.mjs`                                  | 组织人员页面与各选人入口的合成API浏览器回归，包含先筛组织、两种人员来源、切换/清除及旧响应、嵌套弹窗和治理外部条件复用；仅使用任务自身静态服务，不连接现有业务后端；可用 `IDENTITY_BROWSER_EVIDENCE_DIR` 隔离本次证据                                                                            |
| `scripts/verification/identity/verify-organizations.sh`                             | 组织默认13条、根/直属层分页、路径与lookup、后台人员子树的无服务定向验证；MyBatis BoundSql检查与真实SQL结果分别报告；可用 `NEWPLATFORM_ORGANIZATION_EVIDENCE_DIR` 指定本次证据目录                                                                              |
| `scripts/verification/identity/verify-organizations-sql.sh`                         | 仅使用本机已缓存的PostgreSQL9.2镜像，新建无网络临时容器和合成组织数据，执行当前Mapper生成的组织目录和人员子树分页/计数SQL；不连接业务库，结束清理自己的容器；复用 `NEWPLATFORM_ORGANIZATION_EVIDENCE_DIR`                                                                     |
| `scripts/verification/identity/verify-organization-batch.sh`                        | 批量组织角色/包授权的权限、输入和事务回滚探针；使用真实领域服务及内存Mapper/事务替身，不代表业务库实跑；`ORGANIZATION_BATCH_EVIDENCE_DIR` 可指定独立证据目录                                                                                                      |
| `scripts/verification/relational/`                                                  | 迁移与数据库探针可能直接修改隔离目标，不能误指生产库或源业务库                                                                                                                                                                          |
| `scripts/verification/runtime_database/`                                            | 运行内容数据库化专项入口，具体编译、数据和配置条件以脚本为准                                                                                                                                                                           |

脚本本身是仓库材料，不是“已经执行”的证据。旧脚本与新契约不一致时，记录具体缺口或按已授权范围更新，不能擅自降低验收标准、绕过目标保护或顺手操作数据。

真实组织人员实现自2026-11-04起替换旧固定模拟人员与IAM状态字段。原 `authorization/verify.jsh`、
`authorization/database.jsh`、`relational/identity_live.*`
及其浏览器脚本包含旧构造器、source/lastVerifiedAt或固定模拟账号断言，仅适用于各自历史版本；不能以它们的旧PASS或构建结果证明当前接入可用。当前入口及实际范围见[同步方案](../组织与人员对接/组织与人员同步方案.md)
和[变更记录](../CHANGELOG.md)。

## 5. 证据记录格式

至少保留：日期、Git 基线/工作区改动范围、环境与依赖、完整命令、工作目录、退出码、关键输出、预期/实际、证据位置和限制。数据或服务操作另写目标与授权边界。

结果分为：

- **通过**：前置条件成立、命令实际执行、断言与退出码相符，且覆盖当前版本对应范围。
- **失败**：实际执行发现不符合预期；记录复现、影响、错误和修复/复测状态。
- **受阻**：依赖、权限或目标环境不满足，无法完成相关验证；不是通过。
- **未执行**：本轮不需要或不在授权范围内；说明原因及仍缺少的证据，不暗示后续会自动补测。

`evidence/` 默认被 Git 忽略。需要他人复核时，在变更或专题记录中保留脱敏摘要，并通过已授权渠道提供实际证据，不能仅写本机路径后假定团队可访问。所有证据不包含真实密码、Token、Cookie、主密钥或私人正文。

## 6. 复测与完成条件

修复后复测原失败路径，确认没有引入相关范围回归。源码、环境或关键配置变化后，旧证据不足时须重新执行相应检查。交付时列出同步文档和 [变更记录](../CHANGELOG.md)，明确哪些结论来自本轮、哪些只是历史背景。
