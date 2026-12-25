# Python 后端迁移

本地模拟登录时，可在前端登录表单上方查看演示账号和密码。

模块拆分、迁移顺序及对照场景见[分模块迁移与验收](MIGRATION.md)。

本地人员列表和回显、组织列表和回显已可用。组织全量同步仅在注入目录适配器的候选实例中可用，默认启动仍不装配外部服务。部署配置预留 Java 的变量名，无秘密环境变量示例仅用于说明外部环境注入方式（勿在代码或配置中写入真实密钥）：

```powershell
$env:NEWPLATFORM_DB_URL = 'jdbc:postgresql://db.example.invalid:5432/agent_platform?currentSchema=newplatform&sslmode=verify-full'
$env:POSTGRES_USER = '<数据库账号占位符>'
$env:POSTGRES_PASSWORD = '<由运行环境或密钥管理器注入>'
$env:NEWPLATFORM_IDENTITY_MODE = 'disabled'
# 凭证加解密主密钥（Base64 编码的 32 字节密钥，用于解密 DB:<name> 模型/HTTP 凭证引用）
$env:NEWPLATFORM_CREDENTIAL_ENCRYPTION_KEY = '<32字节Base64主密钥占位符>'
# 可选：限制默认文本模型适配器允许访问的上游源（逗号分隔）；未设置时按已发布模型配置地址调用
$env:NEWPLATFORM_MODEL_ALLOWED_ORIGINS = 'https://llm.example.invalid'
# 可选：限制受控 HTTP 请求/工具允许访问的精确源白名单（逗号分隔）
$env:NEWPLATFORM_HTTP_ALLOWED_ORIGINS = 'https://api.example.invalid'
# 生产部署配置文件路径（支持 Spring YAML/JSON 格式，自动装配知识库索引/检索、项目授权、UserHub、应急登录与三源附件采集）
$env:NEWPLATFORM_PROFILE = 'prod'
$env:NEWPLATFORM_CONFIG_FILE = 'C:\path\to\application-prod.yml'
```

无秘密生产部署配置文件示例（`application-prod.example.yml`；严格遵循仓库 YAML 规范：直接书写普通值，空字段保留键名和冒号，不使用 `${...}` 插值或单引号包裹；敏感账号、密码、主密钥与外部 AK/SK 均通过进程环境变量或 `DB:<name>` 加密凭证注入，严禁在文件或代码中保存明文密钥）：

```yaml
spring:
  datasource:
    url: jdbc:postgresql://db.example.invalid:5432/agent_platform?currentSchema=newplatform&sslmode=verify-full
    username:
    password:
platform:
  runtime-directory: /var/lib/newplatform/runtime
  identity-mode: disabled
  credentials:
    encryption-key:
  files:
    backend: database # 可选 database 或 s3（按非生产对象存储配置）
    s3:
      endpoint: https://minio.example.invalid
      region: us-east-1
      bucket: agent-platform-nonprod
      prefix: newplatform
      path-style: true
      access-key-credential-ref: DB:storage.s3.access
      secret-key-credential-ref: DB:storage.s3.secret
  userhub:
    base-url: https://userhub.example.invalid
    authentication: bearer
    credential-ref: DB:userhub.token
  maintenance-login:
    # 客户端输入密码的二次 SHA-256 摘要，亦支持 DB:<name> 加密凭证引用
    password-sha256: DB:maintenance.passwordSha256
  investment-permission:
    enum-item: "0"
    project-code-type: 1
  mims:
    base-url: https://mims.example.invalid
  knowledge:
    docling:
      base-url: https://docling.example.invalid
      request-timeout-seconds: 60
      poll-interval-millis: 2000
      document-timeout: 900
    vector:
      type: QDRANT # 支持 QDRANT / PGVECTOR / MILVUS / WEAVIATE / ELASTICSEARCH
      url: https://qdrant.example.invalid
    attachment-automation:
      enabled: true
      policy-resource-id: <已发布投资项目策略资源ID>
      global-resource-id: <已发布全局附件知识库ID>
      mims-resource-id: <已发布MIMS附件知识库ID>
agent:
  external-api:
    base-url: https://gims.example.invalid
    ak:
    sk:
```

对象存储启用 `platform.files.backend: s3` 时，除上述 YAML 字段外也可通过对应环境变量覆盖：`NEWPLATFORM_FILES_BACKEND`、`NEWPLATFORM_FILES_S3_ENDPOINT`、`NEWPLATFORM_FILES_S3_REGION`、`NEWPLATFORM_FILES_S3_BUCKET`、`NEWPLATFORM_FILES_S3_PREFIX`、`NEWPLATFORM_FILES_S3_PATH_STYLE`、`NEWPLATFORM_FILES_S3_ACCESS_KEY_CREDENTIAL_REF`、`NEWPLATFORM_FILES_S3_SECRET_KEY_CREDENTIAL_REF`。

### Windows 受控优雅停机与退出码说明

标准启动脚本 `server-python/start.ps1`（保持 UTF-8 with BOM 以兼容 Windows PowerShell 5.1）已接入受控 ASGI 停机入口 `server-python/service/uvicorn_runner.py`（`ManagedUvicornServer`），并在外层 PowerShell 通过 Win32 `SetConsoleCtrlHandler` 透传控制台信号：

- **受控停机返回退出码 `0`**：收到 `CTRL_BREAK_EVENT` / `SIGBREAK` / `SIGINT` / `SIGTERM` 后，自动触发 `ChatShutdownRegistry` 宽限期排空（流式运行完成或落库 `INTERRUPTED / SERVICE_SHUTDOWN` 并向在线 SSE 客户端发送 `run.interrupted`、关闭上游流）并优雅退出，最终返回退出码 **`0`**，不再因裸 Uvicorn CLI 回放信号返回退出码 `3` 而触发 SCM / NSSM / WinSW 误报异常重启。
- **异常退出严格保真非零退出码**：配置非法返回 `1`、数据库连接失败/端口被占用/PostgreSQL 文本聊天单活锁拒绝返回 `3`、运行期未捕获崩溃或 `lifespan.shutdown()` 失败返回 `1`、连续两次强退信号返回 `130`，绝不吞掉真实启动或运行故障。
- **实测范围与待验证项**：已通过真实 `powershell.exe -File server-python/start.ps1` + 独立临时 PostgreSQL 9 项端到端实测（`scripts/verification/verify_uvicorn_graceful_shutdown.py --pg-bin D:/PostgreSQL/bin`）；在真实 Windows 服务管理器（SCM / NSSM / WinSW）中注册托管后的启停演练留待目标环境执行。

`POSTGRES_PASSWORD` 与 `NEWPLATFORM_CREDENTIAL_ENCRYPTION_KEY` 必须从运行环境或密钥管理服务注入。标准启动入口 `server-python/start.ps1` 以 Uvicorn 工厂模式调用 `main:create_app`，自动装配默认文本模型适配器 `service.provider_adapters.default_text_model`（按已发布资源配置解析模型版本、`baseUrl`、`model`、`chatPath`、自定义头、超时及 `DB:<name>` 加密凭证引用）；单测或自定义装配仍可通过 `create_app(text_model=...)` 注入模拟替身或显式传入 `text_model=None` 触发 `503 MODEL_UNAVAILABLE`。

框架调用链入口：
- **AgentScope（`agentscope==2.0.13`）**：由 `service/agent_runtime.py`（`AgentRuntime.execute`）委托 `service/agentscope_bridge.py`（`PlatformAgentScopeModel` + `run_with_agentscope`），使用 `agentscope.agent.Agent`、`ReActConfig`、`Toolkit`、`FunctionTool` 承担已发布智能体的多步对话与受控只读工具循环；权限冻结、草稿/发布版本选择、SSE 协议、历史持久化、取消与计量仍由 `service/text_chat.py` 与 `service/agent_runtime.py` 业务层负责。
- **LangChain（`langchain-openai==1.8.11` / `langchain-core==1.9.6`）**：由 `service/langchain_embeddings.py`（`PlatformLangChainEmbeddings` / `LangChainVectorIndexAdapter`）与 `service/provider_adapters.py`（`HttpVectorBackend`）接入 `langchain_openai.OpenAIEmbeddings`，在 `service/local_knowledge_index.py` 的文档索引与向量检索中按冻结快照解析嵌入模型配置与版本，保持维度校验、批处理和失败错误码契约兼容。

外部票据候选入口由 `create_app(external_adapters={...})` 显式注入按业务标识注册的校验适配器，默认注册表为空。投资适配器也可通过 `PYTHON_INVESTMENT_AUTH_ENABLED=1` 显式启用，`PYTHON_INVESTMENT_AUTH_ORIGIN` 填已核验的业务源（示例 `https://gims.example.invalid`），`PYTHON_INVESTMENT_AUTH_AK` 和 `PYTHON_INVESTMENT_AUTH_SK` 由运行环境注入。未启用时不读取这些值，启用但未配置时拒绝认证。测试使用合成密钥和回环服务。启动脚本关闭 Uvicorn 访问日志；部署代理也须避免记录认证路由的原始查询串。

本目录是独立的 FastAPI 后端，使用 SQLAlchemy 和 psycopg 访问 PostgreSQL。除健康检查和登录模式外，支持 `star` 本地开发账号登录、会话查询和注销。首次管理员引导与撤权历史已通过隔离 PostgreSQL 的 Python HTTP 验收。角色写入、外部登录和其他业务仍待迁移。

```text
server-python/
├── main.py                           应用工厂装配（默认文本模型、路由与生命周期）
├── controller/                       FastAPI 路由层（身份、资源、聊天、工作流、能力、运营等）
├── service/
│   ├── text_chat.py                  会话、运行受理（含 debug/projectId 与重放）、SSE 调度
│   ├── agent_runtime.py              执行范围冻结、权限复核、计量、追踪与工具路由
│   ├── agentscope_bridge.py          AgentScope 2.0 桥接层（Agent/ReAct/Toolkit）
│   ├── langchain_embeddings.py       LangChain OpenAIEmbeddings 向量化适配层
│   ├── provider_adapters.py          标准启动默认文本模型适配器与 HTTP 向量后端
│   └── local_knowledge_index.py      知识库索引代际管理与检索入口
├── repository/                       PostgreSQL ORM 与 SQL 数据访问层
├── tests/                            单元测试与迁移修复回归套件
├── requirements.txt                  Python 依赖清单（含 AgentScope 与 LangChain）
└── start.ps1                         PowerShell 标准启动入口（Uvicorn --factory）
```

身份仓库映射现有 `newplatform.iam_user` 和 `newplatform.iam_login_session`。本地会话检查记录状态、到期时间和用户状态，并按直接授予、直属组织及上级组织子树范围读取有效角色。组织继承分支尚未用含组织分配的样本对照验收。

`GET /api/navigation` 已实现本地会话下的管理员菜单及普通员工可见菜单计算：读取有效的个人和组织资源包授权，并合并资源所有权、创建资格和默认知识中心。采用一条 SQL 读取普通员工菜单输入。已通过隔离于真实数据库的单元与 HTTP 契约测试；真实 PostgreSQL 授权及撤权、原 Vue 页面仍需联调。

`GET /api/roles` 和 `GET /api/role-assignments` 支持本地管理员读取和筛选。候选写接口支持角色资源包绑定、管理员资源和菜单转授、现有本地用户及组织分配、组织批量分配与撤销。企业目录人员分配仍待迁移。

在项目根目录的 PowerShell 中执行，使用现有本地 PostgreSQL 配置：

`start.ps1` 使用带 BOM 的 UTF-8 编码，以便 Windows PowerShell 5.1 正确读取中文提示。编辑该脚本时请保留此编码。

```powershell
python -m venv .cache/python-backend-venv
& .cache/python-backend-venv/Scripts/python.exe -m pip install -r server-python/requirements.txt
$env:NEWPLATFORM_IDENTITY_MODE = 'simulated'
& ./server-python/start.ps1
```

在另一个终端验证：

```powershell
python scripts/verification/verify_backend_public_contract.py --base-url http://127.0.0.1:18082
```

已有 `star` 开发账号的环境可执行 `& .cache/python-backend-venv/Scripts/python.exe server-python/verify_identity.py`。脚本在只读事务中核验用户和会话映射。缺少相应状态的会话样本时，会标明跳过项。

设置 `NEWPLATFORM_IDENTITY_MODE=simulated` 并保持 Java 开发服务在 `18081` 运行后，可执行 `& .cache/python-backend-venv/Scripts/python.exe server-python/verify_local_session.py`，对照两端本地登录、当前用户及注销。脚本会创建并注销验证会话。

后续验证：在 Linux 上用一次性 PostgreSQL 16.2 及合成样本对照 Java MyBatis 与 Python SQL，6 个场景通过，覆盖个人授权、组织继承、直接组织、无组织、所有权与撤权/停用。复跑脚本为 `scripts/verification/verify_navigation_sql.py --pg-bin <PostgreSQL bin>`（前置 Python、SQLAlchemy、psycopg）。未启动原 Java 与 Vue 做完整端到端验收，也未接触现有业务数据库。
