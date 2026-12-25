# AGENTS.md

始终使用简体中文沟通、编写项目说明和交付记录。本文件约束本仓库内的人工与智能体协作；更深层目录如有 `AGENTS.md`，同时遵守其适用范围内的要求。

1、防过度防御：几乎不会发生边界/并发问题，讲清概率并经用户确认后再加，严禁为 “理论上更稳”私自膨胀代码。
2、入口单次校验：外部数据只在边界校验一次，内部靠类型系统流转，禁止层层重复判断。
3、拒绝提前抽象：单次使用逻辑就近内联，不随意提前拆分无意义 helper。
4、控制复杂度：非必要不用try/catch，能单函数清晰搞定的别硬拆。

## 1. 项目概况与工作目录

本项目是面向集团及子公司的企业级 AI 智能体平台。建设者配置模型、工具、Skill、MCP、知识库和工作流，发布后通过平台角色及资源包向员工或 API Key 开放。员工通过工作台执行任务，平台统一处理权限、版本、计量和审计。

后端是 Java 21 / Spring Boot 4 的单模块化 JAR，前端是 Vue 3 / TypeScript / Vite 的单应用。不要照搬其他项目的 Maven 多模块、React、MySQL、Flyway、Higress 或 Nacos 规范。

开始前核实 `pwd`、`git status --short --branch`、`git remote -v`，以同时含有本文件、`server/`、`web/`、`db/`、`scripts/` 的目录为仓库根目录。外层 HiFox 运行目录不是业务仓库；平台自动生成的运行说明不得当作本文件替换或修改。

| 范围 | 路径 | 主要职责 |
| --- | --- | --- |
| 资源与发布 | `server/src/main/java/com/shenzhenenergy/newplatform/assets/` | 资源目录、发布版本、依赖绑定、资源包 |
| 身份与权限 | `server/src/main/java/com/shenzhenenergy/newplatform/identity/` | 认证、平台角色、组织范围、有效动作、菜单 |
| 运行与编排 | `server/src/main/java/com/shenzhenenergy/newplatform/runtime/` | AgentScope 执行、会话、事件、人工交互、工作流、计划、计量 |
| 能力、知识与开放接口 | `server/src/main/java/com/shenzhenenergy/newplatform/` | `capabilities/`、`knowledge/`、`openapi/`、`operations/` 各自的领域逻辑 |
| 数据访问 | `server/src/main/java/com/shenzhenenergy/newplatform/persistence/` | 类型化领域行、Mapper 和短事务 |
| SQL 映射 | `server/src/main/resources/mapper/` | MyBatis XML 与领域查询 |
| 前端 | `web/src/` | `views/` 页面、`components/` 组件、`lib/` 协议与状态、`router.ts` 路由 |
| 数据与脚本 | `db/`、`scripts/` | 结构、增量 SQL、构建、启停和专项验证 |
| 业务材料 | `business-tools/`、`business-skills/` | 固定计算脚本、参数 Schema 和业务 Skill 材料 |
| 文档与证据 | `docs/`、`evidence/` | 当前指南、历史设计、变更记录、验证材料；证据目录默认被 Git 忽略 |
| 私有配置与产物 | `config/`、`runtime/`、`.cache/` | 只提交配置模板；私有配置、运行数据和缓存不入库 |

## 2. 必读文档

修改前先读 [README](README.md)、[文档索引](docs/README.md) 和相关规范。陌生模块先读架构，再查相邻实现，不从旧设计快照推断当前行为。

| 文档 | 用途 |
| --- | --- |
| [系统架构](docs/ARCHITECTURE.md) | 模块职责、执行链、发布及权限不变量 |
| [开发指南](docs/DEVELOPMENT.md) | 环境、命令、开发与交付流程 |
| [部署与配置](docs/DEPLOYMENT.md) | 数据源、密钥、IAM、Qdrant、存储、启停与排障 |
| [接口与运行契约](docs/API.md) | JSON、SSE、幂等、取消、API Key 边界 |
| [规范索引](docs/standards/README.md) | 按变更范围选择规范 |
| [后端规范](docs/standards/backend/README.md) | WebFlux、领域服务、错误、事务与安全 |
| [数据与迁移规范](docs/standards/backend/data-migration.md) | MyBatis、DDL、离线迁移与历史模型边界 |
| [前端规范](docs/standards/frontend/README.md) | Vue、API、分页、权限、流式 UI |
| [测试与证据规范](docs/standards/testing.md) | 最小验证集、集成验证前置条件及结果分类 |
| [文档维护规范](docs/standards/documentation.md) | 变更到文档的映射及完成检查清单 |
| [变更记录](docs/CHANGELOG.md) | 每次改动的范围、文档同步、验证和限制 |

## 3. 保留的实现原则

以下四条沿用仓库原有要求：

1、防过度防御：几乎不会发生边界/并发问题，讲清概率并经用户确认后再加，严禁为 “理论上更稳”私自膨胀代码。
2、入口单次校验：外部数据只在边界校验一次，内部靠类型系统流转，禁止层层重复判断。
3、拒绝提前抽象：单次使用逻辑就近内联，不随意提前拆分无意义 helper。
4、控制复杂度：非必要不用try/catch，能单函数清晰搞定的别硬拆。

同时遵守：

- 只改任务相关文件，不进行顺手重构；不覆盖、回滚用户或其他成员未提交的改动。
- 先读代码和最新专题说明。发现矛盾时，依据当前代码核实行为，修正当前指南并指出历史材料的适用范围。
- AgentScope 负责唯一智能体执行循环及原生 Skill；Spring AI 用于 Embedding 等能力，不额外搭建另一套 Agent 循环。
- 维持草稿、不可变发布版本、冻结依赖版本与当前权限校验的区别；不能因版本冻结而绕过撤权、停用或 API Key 范围校验。
- 当前授权通过平台角色绑定资源包、个人或组织追加资源包等来源取并集；不恢复已移除的单资源直接授权入口。
- `USE` 不等于 `VIEW`、`EDIT`、`PUBLISH` 或 `ASSIGN`；入口依赖随用不等于可独立查看依赖配置或下载原文。管理员也不自动读取他人会话和私人文件。
- 继承既有认证、事务和幂等边界，不以减少代码为由移除真实安全校验；不要为理论场景额外膨胀实现。

### 接口性能汇报

新增接口或改造旧接口时，主动检查查询次数和耗时，发现以下问题必须向用户汇报。

- 任一方法单次调用中，同一 SQL 查询执行超过 5 次。按 SQL 模板累计，参数不同也合并计数，计入循环和下游方法触发的查询。
- 识别到可能明显拖慢接口的操作。普通接口在正常业务数据量下，单次请求端到端耗时实测或预计超过 5 秒时必须汇报。预计耗时须注明判断依据。

汇报须写明接口、触发位置和条件、查询次数或耗时依据，并同时给出可执行的解决方案。

## 4. 常用命令

应用 YAML 直接填写具体值。普通值直接书写，空字段保留键名和冒号。配置文件禁止 `${...}` 插值和用单引号包裹值。已有进程环境变量通过后端启动映射覆盖对应
Spring 属性。
部署和排查命令直接写出已核实的地址、端口和路径。普通 Shell 变量写成 `$变量`
，需要引用时用双引号。凭证取自部署环境或终端不回显的输入，命令正文禁止写入真实凭证。Qdrant
示例见[知识库向量连接](docs/知识库向量连接.md#qdrant-鉴权检查)。

下面的命令均从业务仓库根目录执行。JDK 路径通过 `NEWPLATFORM_JAVA_HOME` 设置，数据库等前置条件见部署指南。

| 命令 | 用途与边界 |
| --- | --- |
| `bash scripts/build.sh` | 后端清理打包及前端类型检查/构建；跳过 Maven 测试，不代表业务验收 |
| `mvn -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true clean package` | 只构建后端；终端 `JAVA_HOME` 须为 JDK 21 |
| `npm --prefix web ci` | 按锁文件安装前端依赖 |
| `npm --prefix web run build` | Vue TypeScript 检查及 Vite 构建 |
| `npm --prefix web run verify:sse` | 无需后端的 SSE 解析边界检查 |
| `bash scripts/start.sh` | 启动本平台开发进程；会写入运行目录，执行前确认环境和用户授权 |
| `bash scripts/stop.sh` | 仅停止经过 PID/命令核验的本平台进程；不要用于其他仓库 |
| `git diff --check` | 差异空白检查；不能代替链接、内容或业务验证 |

本仓库没有 `make compile`、`scripts/run.sh`、`scripts/code-check.sh`、ESLint 或统一格式化命令，不在交付中虚构这些命令已执行。专项验收脚本可能创建数据、调用真实模型、产生费用或重启服务，先查其说明再决定是否执行。

## 5. 每次变更必须同步文档

**文档是交付物，不是可选后续工作。任何有效变更（功能、修复、重构、接口、权限、数据库、配置、脚本或文档本身）都必须在同一变更集中更新对应文档，并更新 `docs/CHANGELOG.md`。文档未同步，不得声明交付完成。**

具体要求：

1. 开始时说明影响范围、关联需求、预期更新的文档和验证方式；发现范围变化及时同步。
2. 根据 [变更映射表](docs/standards/documentation.md) 更新当前指南、规范或专题文档。新增文档必须加入 `docs/README.md` 或对应规范索引；入口和常用命令变化还需更新根 README。
3. 变更记录至少写清日期、改了什么、为什么改、影响模块、关联文档、兼容或迁移影响、验证命令与实际结果、未验证项。无外部行为变化也要说明，不得写“无需更新文档”后省略记录。
4. 文档改动也写一条变更记录；同一变更集一次记录即可，更新日志本身不递归生成额外记录。不要求每次都改全部文档。
5. 不覆盖历史验证结论，不把设计计划改写成已实现能力。新结论注明适用代码版本、环境和证据；历史文档通过索引或醒目说明标注边界。
6. 交付前检查相对链接、源码路径、命令、配置名称和状态一致性；通过、失败、受阻、未执行分别标注，不用旧证据替代本次验证。
7. 最终交付列出改动位置、同步文档、实际验证和已知限制；只有通过相应验证的部分才能报告完成。

## 6. 安全与操作边界

- 不把密码、主密钥、Token、Cookie、Authorization、完整敏感连接信息或个人正文写入代码、文档、截图和日志。
- 不读取或传播与任务无关的私有配置。示例使用占位值；`runtime/config/local.env`、`config/credentials.local.yml` 保持私有，权限为 `0600`。
- 数据库写入、DDL、数据迁移、删除、重启、外部收费调用等有副作用的操作，先确认目标及授权；文档编写任务默认不执行这些操作。
- 每条新增的 `CREATE TABLE` 语句后必须紧跟同一张表的 `GRANT ... ON TABLE ... TO misdb_gims`，按应用对该表的实际操作授予权限。
- 不按进程名批量终止服务；端口占用先定位，不擅自停止未知进程。不自动执行 Git 提交、推送、强推或分支切换。
- 不以后台运行代替结果收集；启动脚本输出 PID 不等于就绪。需要服务交付时另行核验健康、生命周期和停止方式。

## 7. UI 变更必须先使用设计技能

- 每次涉及 UI 变更，包括页面、组件、布局、样式、表单、交互、响应式和界面文案，都必须在修改 UI
  代码前读取并使用 [ui-ux-pro-max](.agents/skills/ui-ux-pro-max/SKILL.md) 技能；局部或小改动也不得跳过，并在进度说明中声明使用。
- 先结合该技能和项目现有设计规范确定布局、信息层级、间距、控件及交互方案，优先复用现有组件与语义样式，保持视觉一致。
- 交付前按改动范围检查实际渲染效果、桌面与窄屏布局，以及涉及的禁用、加载、保存和错误状态；无法验证的项目必须如实说明，不能仅凭构建或功能检查通过就认定
  UI 质量合格。

## 8. 项目接入技能

-
新增或调整业务系统的外部票据认证时，读取并使用 [enterprise-agent-external-auth](.agents/skills/enterprise-agent-external-auth/SKILL.md)
。按数据库业务目录选择同名代码适配器，鉴权/协议在代码实现；当前接入规范见 [05](docs/认证与单点登录/05-业务适配器与接入规范.md)。
