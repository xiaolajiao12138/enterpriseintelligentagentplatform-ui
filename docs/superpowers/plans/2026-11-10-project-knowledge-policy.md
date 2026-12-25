# 项目知识库策略权限实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans or superpowers:
> subagent-driven-development to implement this plan task-by-task. 本次已由主代理在当前会话内按任务执行并逐项验证。

**Goal:** 为知识库增加固定策略和不可变项目归属，在创建、维护和 Run 检索时按当前可信用户的投资项目权限隔离项目知识，并把模型可见的知识检索工具收敛为一个
`search_knowledge(query, topK)`。

**Architecture:** `PLATFORM_ONLY` 与 `INVESTMENT_PROJECT_V1` 是服务端固定策略，但策略选择本身通过已发布的 `TOOL` 子类型
`KNOWLEDGE_POLICY` 资源受平台 `USE` 权限控制；用户只能选择有权使用的策略资源，不能填写策略协议。投资权限客户端在外部边界把
`getPermissionLogic` 响应的字符串 `result` 解析为类型化项目集合；创建/保存使用维护者身份复核，Run 初始化为当前查询主体生成一次
`KnowledgeAuthorization`，统一检索工具只接受问题和数量，后台根据 Run 范围筛选知识库并在取数前再次经过本地授权门禁。普通知识库不调用投资接口。

**Tech Stack:** Java 21、Spring Boot 4 WebFlux、MyBatis、PostgreSQL 9.2 兼容 SQL、Vue 3/TypeScript、AgentScope 2.0.4。

**Spec:** `docs/业务知识权限/03-项目知识库策略权限设计.md`；总体约束见
`docs/业务知识权限/02-统一知识检索与业务权限最终方案.md`。

## Global Constraints

- 一个 `INVESTMENT_PROJECT_V1` 知识库只能绑定一个项目编号，创建完成后不可变更。
- 策略资源必须已存在、已发布且当前维护者有 `USE`；`KNOWLEDGE_POLICY` 资源只能由平台固定代码校验，不能变成任意业务工具。
- 外部权限响应只在适配器边界解析一次；内部只传 `Set<String>`/类型化授权对象。
- 既有知识库无策略配置按 `PLATFORM_ONLY` 兼容解释，普通智能体不被投资策略拦截。
- 权限接口失败、空结果和格式错误对项目策略均失败关闭，不能降级成全库查询。
- 不新增用户自定义 DSL、脚本策略、跨文档项目元数据、理论性并发锁或多级缓存。
- 不执行数据库迁移、部署、重启、Git 提交或推送；只新增可审阅 SQL 和代码，验证使用隔离探针/构建命令。
- 所有有效代码、SQL、配置和文档改动同步 `docs/CHANGELOG.md`，并保留已有未提交修改。

### Task 1: 固定策略与类型化持久化

**Files:**

- Create: `server/src/main/java/com/shenzhenenergy/newplatform/knowledge/KnowledgePolicy.java`
- Create: `server/src/main/java/com/shenzhenenergy/newplatform/knowledge/KnowledgePolicyService.java`
- Modify: `server/src/main/java/com/shenzhenenergy/newplatform/persistence/assets/AssetRows.java`
- Modify: `server/src/main/java/com/shenzhenenergy/newplatform/persistence/assets/AssetDefinitionCodec.java`
- Modify: `server/src/main/java/com/shenzhenenergy/newplatform/persistence/assets/KnowledgeBaseDefinitionMapper.java`
- Modify: `server/src/main/resources/mapper/assets/KnowledgeBaseDefinitionMapper.xml`
- Create: `db/011_knowledge_project_policy.sql`

**Interfaces:**

- `KnowledgePolicy` 提供固定代码、配置归一化和创建/更新不变量校验。
- `KnowledgePolicyService` 从已授权、已发布的 `TOOL`/`KNOWLEDGE_POLICY` 资源生成策略选项，并校验
  `policyResourceId -> policyType` 映射。
- `AssetRows.KnowledgeBaseDefinition` 增加 `policyResourceId`、`policyType`、`projectId` 三个类型化列。
- codec/Mapper 读写同名配置字段，数据库只保存策略和稳定项目编号，不保存外部授权列表。

- [ ] 增加 `PLATFORM_ONLY` 与 `INVESTMENT_PROJECT_V1` 常量；缺省/空白策略按 `PLATFORM_ONLY` 处理，项目策略必须有非空项目编号，普通策略清除项目编号。
- [ ] 在 codec 和 XML 的 `SELECT/INSERT/UPDATE/resultMap` 中加入两个字段，保持 `configured_fields`/`blank_references` 语义。
- [ ] 新增 PostgreSQL 9.2 兼容增量 SQL：为 `knowledge_base_definition` 增加 `policy_type`、`project_id`，加入固定策略 CHECK
  和项目策略项目编号 CHECK，写明未自动执行。
- [ ] 策略资源沿用封闭的九种资源类型，不新增 `POLICY` 类型；`TOOL.config.kind=KNOWLEDGE_POLICY` 只允许固定策略资源目录使用，禁止被
  Agent 当作普通能力调用。
- [ ] 运行 `git diff --check` 和静态 SQL 语法/字段检查；不执行迁移。

### Task 2: 投资项目权限适配器与创建接口

**Files:**

- Create: `server/src/main/java/com/shenzhenenergy/newplatform/knowledge/ProjectAuthorization.java`
- Create: `server/src/main/java/com/shenzhenenergy/newplatform/knowledge/InvestmentProjectAuthorizationClient.java`
- Modify: `server/src/main/java/com/shenzhenenergy/newplatform/knowledge/KnowledgeService.java`
- Modify: `server/src/main/java/com/shenzhenenergy/newplatform/knowledge/KnowledgeController.java`
- Modify: `server/src/main/resources/application.yml`
- Modify: `server/src/main/java/com/shenzhenenergy/newplatform/assets/ResourceService.java`
- Modify: `docs/DEPLOYMENT.md`
- Modify: `docs/API.md`

**Interfaces:**

- `ProjectAuthorization` 是不可变类型化结果，至少包含 `allowedProjectIds` 与 `evaluatedAt`。
- `InvestmentProjectAuthorizationClient.list(Actor, ExecutionScope)` 调用已确认的 `/gims/rest/getPermissionLogic`，请求
  `{enumItem:"0",userName:<trusted actor.userId>}`，校验 `code=200`，在适配器边界解析字符串数组并去重。
- `KnowledgeController` 提供 `GET /api/knowledge-policies/projects`，仅返回当前维护者的项目候选编号；普通策略不调用此接口。

- [ ] 复用现有外部业务接口的 `ak/timestamp/signature` 配置模式，但新平台不硬编码密钥；配置缺失、HTTP 失败、超时、非 200 或
  result 格式错误统一返回授权不可用。
- [ ] `KnowledgeService` 增加创建候选查询/绑定校验入口，保存时用当前 Actor 再查一次；只在创建分支接收
  `policyType/projectId`，更新分支从历史配置恢复并拒绝改变项目归属。
- [ ] 对项目知识库的 `addDocument/deleteDocument/retry/rebuild/publish` 等维护入口加入“平台动作 + 绑定项目授权”门禁；
  `PLATFORM_ONLY` 维持当前行为。
- [ ] 添加配置和接口契约说明，标注真实投资平台联调尚未执行。

### Task 3: Run 授权范围与统一检索工具

**Files:**

- Create: `server/src/main/java/com/shenzhenenergy/newplatform/identity/KnowledgeAuthorization.java`
- Modify: `server/src/main/java/com/shenzhenenergy/newplatform/identity/ExecutionScope.java`
- Modify: `server/src/main/java/com/shenzhenenergy/newplatform/runtime/RunService.java`
- Modify: `server/src/main/java/com/shenzhenenergy/newplatform/runtime/ScheduleService.java`
- Modify: `server/src/main/java/com/shenzhenenergy/newplatform/runtime/AgentExecution.java`
- Modify: `server/src/main/java/com/shenzhenenergy/newplatform/knowledge/KnowledgeService.java`

**Interfaces:**

- `ExecutionScope` 保留四参数兼容构造，并增加 `KnowledgeAuthorization` 字段；普通/旧调用默认空授权对象。
- Run 受理时按当前 Actor 对已绑定知识库查询一次投资权限，保存 `knowledgeAuthorization` 快照；执行恢复时只反序列化该类型化快照，不重新解析上游字符串。
- AgentScope 只登记一个 `search_knowledge` 工具；其参数仅 `query`、`topK`，工具从 Run 范围筛选允许的 KNOWLEDGE
  资源，不接收用户/项目/知识库过滤字段。

- [ ] 在标准和计划触发路径建立授权快照，确保重新执行、工作流节点和子 Agent 复用同一 Run 范围。
- [ ] 将每个资源的 `retrieve_<id>` 注册逻辑替换为单个工具；工具调用按已授权知识库逐一检索并合并结果，图谱检索继续沿现有专用能力路径，不被项目工具改写。
- [ ] 在 `KnowledgeService.search` 的 Run 入口使用后台范围；项目策略知识库仅当其 `projectId` 在允许集合中才访问，普通策略只走平台
  `USE`；空范围返回安全无结果或授权不可用。
- [ ] 保持模型和前端不能指定 `projectId/knowledgeId/userId/filter` 的契约，补充工具参数拒绝分支。

### Task 4: 知识库创建页和只读绑定展示

**Files:**

- Modify: `web/src/components/KnowledgeEditor.vue`
- Modify: `web/src/lib/api.ts`（如需新增只读项目候选调用）
- Modify: `web/src/lib/types.ts`（如需补充 Resource 类型字段）
- Modify: `docs/业务知识权限/03-项目知识库策略权限设计.md`

**Interfaces:**

- 创建时选择策略；选择 `INVESTMENT_PROJECT_V1` 后调用 `GET /api/knowledge-policies/projects` 一次，提交一个项目编号。
- 编辑已创建资源时只显示策略与绑定项目，隐藏选择控件；提交配置不携带 `projectId/policyType` 的可变字段，由后端保留历史归属。

- [ ] 修改前先读取 `.agents/skills/ui-ux-pro-max/SKILL.md`，复用当前知识库表单的控件和状态样式。
- [ ] 增加加载、空列表、查询失败、未选择项目和保存中状态；创建普通知识库不触发项目候选请求。
- [ ] 只读详情显示项目编号和策略代码，不展示完整授权列表或投资平台凭证。
- [ ] 运行前端类型检查/构建与现有无后端编辑器专项检查。

### Task 5: 定向验证、文档和变更记录

**Files:**

- Create: `scripts/verification/knowledge/project-policy/verify-policy.sh`（或仓库现有验证目录中的等价隔离探针）
- Modify: `docs/README.md`
- Modify: `docs/ARCHITECTURE.md`
- Modify: `docs/DEPLOYMENT.md`
- Modify: `docs/API.md`
- Modify: `docs/CHANGELOG.md`

- [ ] 验证策略字段编解码、创建时双重授权、更新不可变项目、普通策略不调用投资接口、项目用户 A/B 隔离、单一工具参数和失败关闭。
- [ ] 执行
  `NEWPLATFORM_JAVA_HOME=... mvn -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true clean package`
  （如环境满足）和 `npm --prefix web run build`，记录真实退出码。
- [ ] 执行 `git diff --check`、SQL 兼容静态检查和 Mermaid/链接检查；不把构建通过当作真实上游联调或数据库迁移通过。
- [ ] 在变更记录中列出未执行的数据库迁移、投资平台联调、部署、重启、提交和推送。
