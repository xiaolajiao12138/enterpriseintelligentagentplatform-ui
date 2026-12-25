# 附件迁移 HTTP 试点

本目录只准备和执行隔离试点，不启动平台 JAR、不建库、不连接真实 GIMS/MIMS、不读取生产私有配置。HTTP
试点通过平台公开路由创建资源、发布并通过资源包授权，向量点从主代理提供的真实回环 Qdrant 读回。普通员工使用独立登录会话，不能以管理员查询替代普通员工验收。

`pilot_fixture.py` 仅绑定 `127.0.0.1`，提供 GIMS、MIMS、UserHub 与 OpenAI 兼容协议。资料为合成内容：同名双项目、A
的五阶段（立项与决策原件相同）、跨全局类别同正文、MIMS 的 TXT/PDF/PNG 和仅含 DWG 的首个非空页。模型响应是确定性协议夹具，不能证明真实
Embedding 语义或视觉识读质量。当前固定任务通过运行配置的附件 Embedding/vision 连接创建或复用模型资源；HTTP
试点仍使用受控合成协议响应，并不因此证明真实模型效果。

```sh
# 使用带 Pillow 的已安装 Python；本机普通 python3 曾退出 0 但没有执行。
PYTHONDONTWRITEBYTECODE=1 "$PILOT_PYTHON" scripts/verification/attachment_migration/verify-pilot-fixture.py --output evidence/attachment-migration/试点/fixture-selfcheck
PYTHONDONTWRITEBYTECODE=1 "$PILOT_PYTHON" scripts/verification/attachment_migration/pilot_fixture.py --output evidence/attachment-migration/试点/controlled-source --port 0
```

启动后读取输出的 `fixtureUrl`。应用由主代理独立启动，测试配置须将 `agent.external-api.base-url`、MIMS 地址、
`platform.userhub.base-url` 指向它；UserHub 使用 `platform.userhub.authentication=none`。GIMS 使用合成 AK/SK。fixture 人员
`pilot_reader` / `pilot_outsider` 经现行 UserHub 登录，ID 分别为 `pilot-reader` / `pilot-outsider`
，密码由当前平台临时登录规则生成。不得把这些合成人员用于生产环境。

主代理在 `/tmp` 专属目录生成权限 `0600` 的 settings JSON，提供 `isolated:true`、`baseUrl`、`fixtureUrl`、`qdrantUrl`，以及
`admin`、`reader`、`outsider` 三份登录请求（各含 `userName` 或 `userId` 之一和 `password`）。可选提供 `policyResourceId`
、模型证据名称
`embeddingEvidence` / `visionEvidence`、额外入库参数 `migrationOptions`、
`indexTimeoutSeconds`。脚本不复制 settings、Cookie、Authorization 或密码到证据。主代理另行授权隔离库 SELECT 时，可提供不含秘密的参数数组
`sqlCommand`（例如任务专属 `docker exec -i ... psql -X -qAt ...`）；脚本只提交固定的 `READ ONLY`
计数事务，对比文件、二进制正文、原件/来源台账、文档、版本、任务及页报告件数，实际命令与退出码另存证据。

```sh
PYTHONDONTWRITEBYTECODE=1 "$PILOT_PYTHON" scripts/verification/attachment_migration/pilot_http.py --settings "$PILOT_SETTINGS" --output evidence/attachment-migration/试点/http
```

`pilot_http.py` 要求主代理确认 `POST /api/knowledge-attachment-migrations` 契约与实现已就绪。它按
`targets/items/failures` 接收回执、轮询 INDEXED/SUCCEEDED、读回每个活动代实际向量点，核对分块数、重复执行稳定性、全局真实
304、DWG 无下载、同原件跨阶段引用、同正文跨项目独立原件、项目隔离、包 USE 不含原文 VIEW 和立即撤权，再测试阶段/清单故障后的保留与恢复、仅更新
A 投资决策附件时沿用文档新增版本且其他资料保持不变。默认预期 A/B/全局/MIMS 文档数分别为 5/2/3/3。最后保留夹具
`projectVersion=2`，使后续续办读取同一份新正文。

产物包括 `http-transcript.json`、每轮迁移回执、前后快照、`vector-readback.json`、`results.json` 和 `summary.json`；失败时保留
`failure.json`。`state.json` 保存本轮资源 ID；重复使用该输出目录会复用策略和模型，但验收包仍另建，整轮重验应使用新的隔离数据库或由主代理确认的干净场景。脚本只撤销自己创建的精确授权
ID，不删除资源、文件、集合或证据；测试数据和服务生命周期由主代理统一管理。

夹具 `/control` 可设置 `stageFailures`、`missingCodeStages`、`mimsFailPage`、`downloadErrors`、`visionMode`（`facts`、`blank`、
`invalid`、`length`、`missing-stop`）、`globalWithdrawIds`（清单缺席）、`globalTombstoneIds`（明确 `isDeleted=1`）、
`projectVersion`。`mimsScenario` 默认 `default`，另有 `invalid`、`length`、`missing-stop` 三个独立合成 PNG 来源；
`agentToolMode` / `agentToolQuery` 仅用于原生知识工具回合。默认回归仅注入范围内的清单/阶段故障；崩溃、并发、真实业务源和真实模型效果必须另行验收。

主代理确认包含最终实现的应用已就绪后，独立补验以下分支，不把新增样本后的计数与首轮混算：

```sh
PYTHONDONTWRITEBYTECODE=1 "$PILOT_PYTHON" scripts/verification/attachment_migration/pilot_edges.py --settings "$PILOT_SETTINGS" --baseline evidence/attachment-migration/试点/http/state.json --output evidence/attachment-migration/试点/edges
```

`pilot_edges.py` 仅通过公开 API 验证全局两别名依次撤回及恢复、错误七章/真实 length/缺 stop 的失败与原文版本不变的重试、同一普通员工同时获
A/B 权限时 Agent 工具按选定项目检索，以及指向 B 的工作流在选择 A 时拒绝、选择 B 时成功。它创建自己的
Agent、工作流和临时包授权，结束撤销该精确授权并恢复夹具默认来源和正常视觉响应；新建样本、资源和历史证据保留给主代理统一管理。

`pilot_vector_repair.py` 具有明确向量写入副作用，必须由主代理另行授权，且不与同一代次的其他检查并行。它只识别上一脚本新建的
`独立分支-missing-stop.png` 文档，核验点 payload 的文档/库/代次后删除其中一个精确点，再经正常 MIMS
重扫验证只重建索引、原件与文档版本不增长。若应用未修复且旧代仍活动，脚本从内存恢复刚删除的精确点；不会删除整个集合，也不保存向量正文到证据。

```sh
PYTHONDONTWRITEBYTECODE=1 "$PILOT_PYTHON" scripts/verification/attachment_migration/pilot_vector_repair.py --settings "$PILOT_SETTINGS" --baseline evidence/attachment-migration/试点/edges/state.json --output evidence/attachment-migration/试点/vector-repair
```

## 系统计划隔离试跑

`system_schedule_pilot.py` 单独覆盖 `system-investment-attachments` 与 `system-metal-attachments` 两个系统计划。它需要
JDK 21
已构建 JAR、Docker、独立 Qdrant 二进制及本机可用的 Python 依赖；不读取仓库私有配置或既有试点数据。`prepare` 会创建新
PostgreSQL 9.2
容器和 schema，载入包含 016 的整合 DDL/DML，启动独立 Qdrant 与合成 HTTP fixture，并生成受限临时配置。应用及夹具只监听回环地址。
新空试点按下列顺序执行；不要再单独启动 fixture 或重复应用 016。

调用前先确认自己拥有隔离目录、Docker 容器和空闲回环端口。所有命令从仓库根目录执行；`$TRIAL_DIR` 应是本轮新建的私有临时目录，
`$PILOT_OUTPUT`
为证据输出目录，`$QDRANT_BINARY` 和 `$BUILT_JAR` 分别指向已存在的本地可执行 Qdrant 与当前代码构建产物。

```sh
PYTHONDONTWRITEBYTECODE=1 "$PILOT_PYTHON" scripts/verification/attachment_migration/system_schedule_pilot.py prepare --trial "$TRIAL_DIR" --output "$PILOT_OUTPUT" --qdrant-binary "$QDRANT_BINARY"
PYTHONDONTWRITEBYTECODE=1 "$PILOT_PYTHON" scripts/verification/attachment_migration/system_schedule_pilot.py start --trial "$TRIAL_DIR" --output "$PILOT_OUTPUT" --jar "$BUILT_JAR"
PYTHONDONTWRITEBYTECODE=1 "$PILOT_PYTHON" scripts/verification/attachment_migration/system_schedule_pilot.py provision --trial "$TRIAL_DIR" --output "$PILOT_OUTPUT"
PYTHONDONTWRITEBYTECODE=1 "$PILOT_PYTHON" scripts/verification/attachment_migration/system_schedule_pilot.py run --trial "$TRIAL_DIR" --output "$PILOT_OUTPUT"
PYTHONDONTWRITEBYTECODE=1 "$PILOT_PYTHON" scripts/verification/attachment_migration/system_schedule_pilot.py cleanup --trial "$TRIAL_DIR" --output "$PILOT_OUTPUT"
```

`provision` 使用试点合成模型及策略资源设置自动化配置并重启自己的应用；`run` 通过公开 HTTP
验证管理员/员工权限、两项固定计划、完整回执跳过（含旧失败回执）、来源版本变化触发新处理、稳定来源 ID
与同版本标记的下载地址轮换只更新地址并复用回执、新任务索引、相同请求幂等、到点触发、重叠跳过和启动重复初始化。`cleanup`
先校验进程归属和容器标签，再停止并移除本脚本自有的应用、fixture、Qdrant 和 PostgreSQL 容器；不删除 `$TRIAL_DIR`、配置或证据。

`apply-sql` 仅用于旧的、由试点负责人确认且确实缺少 016 的隔离基线；目标仍须是脚本专属的空数据库。不得在 `prepare`
创建的新库重复执行。
`auto-resources` 的唯一模型资源匹配仅对应旧实现历史分支，不作为当前固定任务的验收要求。当前应验证文件配置产生的真实模型资源及发布依赖、模型
ID
不再由固定任务调用方提供、正常权限和计量，以及显式旧模型 ID 的手动接口兼容。产物写入 `$PILOT_OUTPUT`，私有配置和进程日志留在
`$TRIAL_DIR`；不得把临时认证材料复制到版本库或证据。

以下是旧候选、旧实现的历史结果，不作为当前模型配置变更的验收。旧候选 JAR SHA-256 为
`f02560f6c8a0f3fe71a802010c779247c558527103ef5dc20929fb80d8598eac`。在独立应用、PostgreSQL 9.2 与
Qdrant、合成上游及模型下，公开 HTTP 试跑79项全部通过，进程退出码0；旧版后端 JDK 21 Maven package、前端构建均通过。完整结果在
`evidence/attachment-automation/pilot/release-verified/http/summary.json`，逐项回执在同目录 `results.json`，命令记录在
`../commands.jsonl`。九个定向 Java 探针由 `bash scripts/verification/knowledge/verify-attachment-migration.sh`
执行，合计732项通过；两个回环 HTTP 同时等待期间，普通 `RUN` 请求1ms内进入实际调度入口。4个隔离环境已清理，16个回环端口均关闭，汇总见
`evidence/attachment-automation/pilot/cleanup/summary.json`。未调用真实 GIMS/MIMS、生产模型或生产数据库；到期调度通过调整隔离库
`next_at` 验证，未等自然凌晨。

本轮候选 JAR SHA-256 为 `a4684b3a99edc52a7fcb4fc8a77eecbea6c0f818cb7a44a07417712b2d15d525`。主代理在仓库根目录使用 JDK 21
执行
`mvn -o -f server/pom.xml -Dmaven.repo.local="$PWD/.cache/m2" -DskipTests clean package` 成功；
`bash scripts/verification/knowledge/verify-attachment-migration.sh`
11 项专项的 1,010 个断言全绿；`bash scripts/verification/capabilities/attachment-models/verify.sh` 文件协议 649 项与原
SSE 回归 50 项通过。新候选的隔离 HTTP 试跑结果待补充；以上本地构建和定向专项不代表生产部署、真实模型或真实 GIMS/MIMS 验证。
