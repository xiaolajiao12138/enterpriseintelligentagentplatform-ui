# 开发指南

本指南面向接手开发和协作交付。先读 [AGENTS.md](../AGENTS.md)、[系统架构](ARCHITECTURE.md) 及 [规范索引](standards/README.md)，再按变更领域阅读相邻实现。本文不要求自动提交、推送或创建分支。

## 1. 核对工作区

```sh
pwd
git status --short --branch
git remote -v
```

确认当前目录有 `server/`、`web/`、`db/`、`scripts/`。不要在外层 HiFox 运行目录或作为参考的其他项目中编辑本项目。保留用户和其他成员已有改动；并行协作先划分文件归属。

## 2. 环境与依赖

| 环境           | 要求或事实                                                                                                                                     |
|--------------|-------------------------------------------------------------------------------------------------------------------------------------------|
| Java         | JDK 21；执行 Maven 前可 `source scripts/java21-env.sh` 自动选择，构建/启动脚本也会自动选择并可通过 `NEWPLATFORM_JAVA_HOME` 覆盖                                       |
| Maven        | 项目不附带 Maven Wrapper，需本机安装 `mvn`；实际依赖版本以 `server/pom.xml` 为准                                                                               |
| Node.js/npm  | 选择符合当前 Vite 锁文件引擎范围的受维护版本；使用 `npm ci`，保持锁文件一致                                                                                             |
| zip          | 前端构建成功后使用系统 `zip` 命令生成 `web/dist.zip`，构建机需提供该命令；不新增 npm 压缩依赖                                                                              |
| PostgreSQL   | 运行和集成验证需目标数据库及关系表；构建不要求连接数据库，也不会自动建表                                                                                                      |
| 向量服务/模型      | 知识按所选Qdrant/Milvus/Weaviate/PostgreSQL（pgvector）/Elasticsearch准备；PG目标库需预先安装pgvector扩展，个人记忆继续Qdrant；基础SSE解析检查不需要，默认/自定义连接见[专题](知识库向量连接.md) |
| Python/浏览器工具 | 部分专项验证使用 Python、JShell、Node 或 Playwright，逐个查看脚本前置条件                                                                                       |

不要因参考项目使用某个框架而引入本仓库不存在的依赖、测试平台或格式化工具。私有配置规则见 [部署指南](DEPLOYMENT.md)。

更新代码后若 Vite 报 `Failed to resolve import "@ag-ui/client"`、`@ag-ui/core/schemas` 或 `zod/v4`，先对照 `web/package.json`、`web/package-lock.json` 与本机已安装依赖。清单和锁文件已声明这些包但本机缺失时，在仓库根目录执行 `npm --prefix web ci --cache "$PWD/.cache/npm" --no-audit --no-fund` 恢复锁定依赖，再执行前端构建；不通过修改导入路径或升级依赖掩盖安装状态不一致。

## 3. 选择最小构建命令

以下命令均在仓库根目录执行。

| 目标     | 命令                                                                                                                               | 含义                                                 |
|--------|----------------------------------------------------------------------------------------------------------------------------------|----------------------------------------------------|
| 完整构建   | `bash scripts/build.sh`                                                                                                          | 后端 `clean package`、前端 `npm ci`、类型检查与打包；Maven 测试被跳过 |
| 后端构建   | `source scripts/java21-env.sh && mvn -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -Dmaven.test.skip=true clean package` | 只检查后端可打包，不是业务或数据库验收                                |
| 安装前端   | `npm --prefix web ci`                                                                                                            | 安装锁文件中声明的依赖，不随意改依赖版本                               |
| 前端构建   | `npm --prefix web run build`                                                                                                     | `vue-tsc --noEmit`、Vite 构建及自动生成 `web/dist.zip`     |
| SSE 回归 | `npm --prefix web run verify:sse`                                                                                                | 纯 Node 检查，不创建平台数据                                  |
| 差异检查   | `git diff --check`                                                                                                               | 检查空白问题，不代表链接或事实正确                                  |

完整构建脚本将缓存限定在 `.cache/`，日志写入 `evidence/build/`，成功标识为 `NEWPLATFORM_BUILD_PASSED`。后端产物为
`server/target/newplatform-server-1.0.0.jar`，前端产物为 `web/dist/` 和 `web/dist.zip`。压缩包解压顶层只有 `dist/`
；每次成功构建重新归档，避免残留旧文件，压缩失败时整个构建命令返回失败。

本仓库当前没有 `server/src/test/` 测试体系、`npm test`、ESLint 或统一格式化脚本。不得把跳过测试的构建称为测试全通过，也不要为纯文档任务额外搭建测试框架。

## 4. 本地联调

先按 [部署与配置](DEPLOYMENT.md) 准备数据库、主密钥和身份，再选择需要的运行方式：

```sh
SPRING_PROFILES_ACTIVE=local NEWPLATFORM_PORT=18081 NEWPLATFORM_IDENTITY_MODE=simulated NEWPLATFORM_BIND_ADDRESS=127.0.0.1 bash scripts/start.sh
```

该脚本启动后端和 Vite 开发服务，不是生产静态托管方案。独立启动前端可用 `npm --prefix web run dev`；它仍需可用的后端和同源代理。Vite preview 用于预览构建产物；按 Vite 6 的默认规则，`preview.proxy` 继承 `server.proxy`，因此当前配置中的 `/api` 代理可沿用，但预览不会替你启动后端，也不能替代生产静态托管、TLS 和进程管理。默认行为依据 Vite 6 官方 Preview Options：`https://v6.vite.dev/config/preview-options#preview-proxy`。

上述联调命令使用前端 15173、后端 18081；直接运行 `npm --prefix web run dev` 时，包脚本默认选择 15174。请显式指定端口，确保前端代理和后端监听一致。浏览器页面 `/api-keys` 与 `/api-key-audits` 不是后端 `/api` 路径；修改代理必须保留路径段边界。前端刷新和路由直达需由静态服务回退到 SPA 入口。

### Windows PowerShell 分别启动

在仓库根目录打开两个 PowerShell 窗口。前置条件是 JDK 21、Maven、Node.js/npm 已可用，后端已打包、前端依赖已安装，且 `config/application-local.yml` 指向的开发数据库及表结构已准备好。新空库初始化顺序见[数据与迁移规范](standards/backend/data-migration.md#31-新空-schema-的两个整合文件2026-11-22)，执行前确认目标及授权，不对已有业务库重放初始化。

第一个窗口启动后端：

```powershell
$env:SPRING_PROFILES_ACTIVE = "local"
$env:NEWPLATFORM_DATA_DIR = "$PWD/runtime"
$env:NEWPLATFORM_IDENTITY_MODE = "simulated"
$env:NEWPLATFORM_BIND_ADDRESS = "127.0.0.1"
java -jar server/target/newplatform-server-1.0.0.jar --server.port=18081
```

第二个窗口启动前端：

```powershell
$env:NEWPLATFORM_PORT = "18081"
$env:NEWPLATFORM_BIND_ADDRESS = "127.0.0.1"
npm --prefix web run dev -- --port 15173
```

访问 `http://localhost:15173`，检查 `http://localhost:18081/api/health` 以及经前端代理的 `http://localhost:15173/api/health`。运行窗口保持打开，前台启动的服务分别按 `Ctrl+C` 停止。

`local` profile 通过 `config/application-common.yml` 加载本地数据库配置；它不会自动创建数据库或表，也不等于开启模拟登录。上面的本机开发命令显式启用 `simulated` 并仅监听回环地址；保留的本地管理员账号为 `star`，校验规则沿用现有身份实现，不在文档保存明文口令。其他账号仍需真实用户中心支持。生产及业务系统票据接入使用 `disabled`，不要照搬本机开发身份设置。

出现“请从业务系统进入”时，检查 `/api/auth/mode`：`disabled` 表示普通登录已关闭；本机命令生效后应为 `simulated`。出现数据源 URL 缺失且日志提示没有活动 profile 时，先确认 `local` 已启用。安装工具后，已打开的 VS Code 可能仍保留旧环境变量，需要完全退出并重新打开 VS Code。

生产将前端挂载到 `/agentPlatform/` 时，将 [Nginx location 片段](../scripts/nginx/agent-platform.conf) 放入现有
`listen 28090` 的
`server {}`；它只开放 `/agentPlatform`，并把 API、认证、SSE 和 history 路由继续放在该前缀下。

需要停止时使用 `bash scripts/stop.sh`。自动化会话中需观察服务时可用 `NEWPLATFORM_KEEPALIVE=1 bash scripts/start.sh`，但必须在结束前明确服务生命周期，不能把临时父进程存活解释为持久托管。

## 5. 开发与评审步骤

后端替换或调整运行框架前，可用 `python scripts/verification/verify_backend_public_contract.py` 在运行中的本地实例上核验健康检查和登录模式。该脚本可用 `--base-url` 指向候选后端，默认检查 `newplatform` schema 和 `simulated` 模式。它只发送两个 GET 请求，覆盖公开启动契约。

1. 明确用户目标、范围、验收标准和有副作用操作的授权。简单文档修改不机械增加设计、任务、分支和提交。
2. 读取当前实现与相关规范，核对旧专题是否已被后续改造替代，列出需要同步的文档。
3. 最小化改动，复用既有协议、权限和持久化入口，不做无关重构；跨成员工作明确文件和接口归属。
4. 按风险选择验证：先差异与局部检查，再有前置条件的专项/端到端验证。脚本若会写库、重启或调用收费模型，先确认隔离目标及授权。
5. 同一变更集中更新相关指南、专题说明、规范索引和 [变更记录](CHANGELOG.md)。文档变更同样记录，不以“代码未改”为由省略。
6. 交付说明修改内容、适用代码版本或工作区状态、命令与退出码、证据位置、失败/受阻/未执行项，不只写“完成”。

## 6. 如何定位模块

- 资源/发布/依赖：`assets/` 与 `identity/AccessService`，并检查前端编辑器及资源类型。
- 角色/资源包/组织/菜单：`identity/`、`assets/ResourceBundleService`、领域 access/role Mapper。
- 会话/事件/重连/取消：`runtime/`、`web/src/lib/api.ts`、`web/src/lib/sse.mjs`、工作台与历史组件。
- 知识/文件/记忆：`knowledge/`、对应 persistence 领域、存储配置和索引任务。
- API Key/审计：`openapi/`、`AuthenticationFilter`，核对 Key 当前状态、资源绑定校验和请求关联。
- 数据结构/迁移：`db/`、`scripts/migration/`、领域 Mapper/XML，先读 [迁移规范](standards/backend/data-migration.md)。

上面的 Java 领域均位于 `server/src/main/java/com/shenzhenenergy/newplatform/`。这些是定位提示，不是修改清单；只改任务实际涉及的文件。

## 7. 对话式创建的本地验证

固定四项前端依赖为 @ag-ui/core/@ag-ui/client 1.0.3、rxjs 7.8.1、zod 3.25.76，后端实际 Schema validator 为 networknt 2.0.0。完整来源/许可证/hash和锁包检查见 [实施记录](对话式资源创建/03-实施记录.md)，不升级为 latest。当前脚本直接加载可擦除 TypeScript，已验证 Node 23.11.0/npm 11.6.2，其他 Node 版本需单独验证，不只依据 Vite 引擎范围推断兼容。

在本检出根目录运行（脚本会自动使用 JDK 21）：

```sh
bash scripts/verification/resource_creation/verify-no-services.sh
```

该命令在前台完成 npm ci、Maven package（跳过 Maven 测试）、SDK/真实 Schema、Java 服务分支/loopback provider、Vue SSR/生产适配器夹具、类型检查/构建、原 SSE 和空白检查，输出每条命令/退出码至 `evidence/resource-creation/dev-handoff-01/final/commands.tsv`。缓存限于 `.cache/`，不启动业务服务、不连数据库、不读私有运行配置；loopback 合成 provider 在 finally 停止。

单独运行 Java 夹具前须先编译 server；`verify-local.sh` 自行生成真实 Maven classpath，不依赖交付者机器上的旧绝对路径。Schema 检查先运行 `node web/scripts/verify-resource-creation.mjs --suite protocol` 生成夹具，再执行 `bash scripts/verification/resource_creation/verify-schema.sh`。Vue renderer 依赖 Java probe 当次生成的服务端消息/事件。

SSR/fake fetch/内存 Mapper不等于浏览器/SQL/真实 provider；按 [逐项矩阵](对话式资源创建/04-验证与输入清单.md) 补齐实际集成。真实数据库、DDL、业务服务启停、数据写入及收费调用必须有明确隔离目标与授权，不能因本地检查通过直接运行旧全量验收脚本。
