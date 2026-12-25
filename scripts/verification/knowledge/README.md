# 知识、文件、图谱和记忆验收

执行目录为`newplatform`，统一使用`/usr/bin/python3`。本机另一个`python3`入口曾退出0但未执行，不能作为验证依据。脚本不启动服务，不读出秘密值，不运行Maven，不创建Java测试类。

```sh
/usr/bin/python3 scripts/verification/knowledge/prepare_fixtures.py
/usr/bin/python3 evidence/knowledge/check_static.py > evidence/knowledge/static-check.log
/usr/bin/python3 scripts/verification/knowledge/review_regression.py > evidence/acceptance/knowledge/review-regression-static.log
/usr/bin/python3 scripts/verification/knowledge/verify_workspace_cleanup.py
PYTHONPYCACHEPREFIX=runtime/fixtures/knowledge/__pycache__ /usr/bin/python3 -m py_compile scripts/verification/knowledge/acceptance.py scripts/verification/knowledge/prepare_fixtures.py scripts/verification/knowledge/review_regression.py
```

`prepare_fixtures.py`只生成`runtime/fixtures/knowledge/`中的合成样例，文档库使用机器已安装的捆绑Python运行时。`check_static.py`更新9个Java文件清单及SHA256；`review_regression.py`记录两项review修复的14项静态控制流断言。这两个检查不等同于编译和动态测试。

`verify_workspace_cleanup.py`从当前FileService提取`cleanupWorkingDirectory`及`safeId`原方法，由Java 17 JShell执行11项真实临时目录检查，包括8线程并发清理、目录内外部链接、目标/父路径链接、非法ID、持久files和其他Run保留。只写`runtime/fixtures/knowledge/workspace-cleanup-*`及证据目录，不创建Java测试类；该验证不覆盖Spring注入和RunService调用。

只有主代理确认`http://127.0.0.1:18080`服务已启动且允许验收后运行：

```sh
/usr/bin/python3 scripts/verification/knowledge/acceptance.py --base-url http://127.0.0.1:18080
```

API验收只创建`accept-know-*`合成资源，凭证通过服务器的`FILE:`引用解析；Qdrant集合由业务程序生成且限定`newplatform_*`。报告只保存资源ID、HTTP状态和断言摘要，不保存cookie、秘密值和完整模型输出，路径为`evidence/acceptance/knowledge/result-*.json`。

真实协议核验：Spring AI 2底层OpenAI SDK的Embedding配置必须使用`https://dashscope.aliyuncs.com/compatible-mode/v1`，模型`text-embedding-v3`；不带`/v1`时实际返回404，文档任务明确失败。图谱Chat使用`https://aiapi.sec.com.cn/ms-p56hcv4q`加`chatPath: /v1/chat/completions`，模型`DeepSeek-V4-FLASH`，已真实返回增量及2实体1关系。图谱资源绑定的是发布时固定模型版本；更新MODEL后，旧GRAPH不会自动改用新版本，需要显式重新绑定发布或新建合成GRAPH，不能把旧绑定404误判为当前配置失败。

Qdrant可通过环境变量切换到主代理提供的隔离实例；非原远端地址默认不携带凭证，必要时显式设置`QDRANT_CREDENTIAL_REF`：

```sh
QDRANT_URL=http://127.0.0.1:16333 QDRANT_CREDENTIAL_REF= /usr/bin/python3 scripts/verification/knowledge/acceptance.py --base-url http://127.0.0.1:18080
```

原远端已实际返回`Too many open files`，证据为`evidence/acceptance/knowledge/qdrant-probe.json`。此次任务的远端集合按自身INDEX任务记录精确派生，再逐一GET核验，清单为`remote-collection-inventory.json`；只读核验时4个存在、15个404，没有通配删除。父代理另行治理清理，验收脚本不修改原有业务集合。

首批入库阶段失败时，可保留原失败报告，并通过`--resume-indexing-report evidence/acceptance/knowledge/result-<本轮>.json`恢复该轮合成资源：不重复上传，失败文档各显式重试一次。该参数只用于首批入库阶段；切换隔离Qdrant时应新起完整验收，避免混用资源已发布配置。

补验脚本`supplement.py`使用既有成功报告中的合成文件及Embedding模型，另建独立资源。以下合成协议已实际5项通过：PNG与扫描PDF经VISION fixture输出合成OCR文本、真实Embedding、本地Qdrant和COHERE fixture重排；报告为`evidence/acceptance/knowledge/fixture-protocol/result-20261023-193117-1ffd43.json`。这些不构成视觉效果或真实重排提供商证据。

```sh
PYTHONDONTWRITEBYTECODE=1 QDRANT_URL=http://127.0.0.1:16333 QDRANT_CREDENTIAL_REF= /usr/bin/python3 scripts/verification/knowledge/supplement.py --mode fixture-protocol --baseline-report evidence/acceptance/knowledge/result-20261023-192729-f34e4e.json
```

只有主代理确认已部署DASHSCOPE原生重排适配后，才能运行真实`gte-rerank-v2`补验；使用`FILE:model.embedding.apiKey`引用，不读取或复制秘密值：

```sh
PYTHONDONTWRITEBYTECODE=1 QDRANT_URL=http://127.0.0.1:16333 QDRANT_CREDENTIAL_REF= /usr/bin/python3 scripts/verification/knowledge/supplement.py --mode real-rerank --baseline-report evidence/acceptance/knowledge/result-20261023-192729-f34e4e.json
```

真实重排已3项通过，报告为`evidence/acceptance/knowledge/real-rerank/result-20261023-193659-fda1eb.json`；真实`gte-rerank-v2`返回分数。真实视觉已5项通过，报告为`evidence/acceptance/knowledge/real-vision/result-20261023-194102-624a7f.json`；PNG和扫描PDF经过`qwen3-vl-plus`真实OCR、Embedding、本地Qdrant及真实重排，PDF保留page1。

```sh
PYTHONDONTWRITEBYTECODE=1 QDRANT_URL=http://127.0.0.1:16333 QDRANT_CREDENTIAL_REF= /usr/bin/python3 scripts/verification/knowledge/supplement.py --mode real-vision --baseline-report evidence/acceptance/knowledge/result-20261023-192729-f34e4e.json
```

图谱回归在读到`graph.accepted`后提交文档新版本，并核对所有已生成实体/关系的旧来源快照。脚本未读取服务器内部模型状态，因此报告明确该并发边界；服务重启的pendingCollection恢复需主代理单独安排受控重启。

个人记忆的`memory_vectors.py`分为static/prepare/verify。prepare只创建独立`accept-know-memory-*` Embedding模型及Alice/Bob USE授权，不读取秘密、不修改启动配置；checkpoint已存在时拒绝重复创建。父将日志输出的`SPRING_APPLICATION_JSON`注入下一启动后才能verify。verify会重新发布这一个独立模型证明旧索引必须重建，不修改主链模型或carol。

```sh
PYTHONDONTWRITEBYTECODE=1 /usr/bin/python3 scripts/verification/knowledge/memory_vectors.py --phase static
PYTHONDONTWRITEBYTECODE=1 /usr/bin/python3 scripts/verification/knowledge/memory_vectors.py --phase prepare
# 父完成统一构建和配置注入重启后执行：
PYTHONDONTWRITEBYTECODE=1 /usr/bin/python3 scripts/verification/knowledge/memory_vectors.py --phase verify
```

记忆脚本通过`POST /api/memories/recall {query,topK}`调用与原生工具相同的服务；验证无字面匹配语义查询、排序、两用户隔离、编辑、旧hash/owner/memoryId三重过滤、发布版本变化明确报错、遗忘及真实Qdrant删除。只操作本轮精确`newplatform_memory_*`集合，Qdrant限定父维护的本地16333。向量只在进程内保留，用于临时替换本轮点payload并在finally恢复；证据不落向量。结果位于`evidence/acceptance/knowledge/memory-vectors/`。static9项、prepare2项及父统一重启后的真实verify19项均通过，verify报告为`result-verify-20261023-201601-58bd6b.json`，进程退出0。独立模型重新发布至v2，模型ID不变；合成记忆均已遗忘，本轮全部精确集合已删除。

`restart.py`将三种合成崩溃投影写入本任务精确资源：孤立pendingCollection、仍为当前活动集合、仍被previousIndex引用。prepare必须有父明确授权，之后仅由父统一重启，再运行verify；脚本自身不启停服务。此次已在PostgreSQL90204及本地Qdrant执行：三个旧INDEX均INTERRUPTED且attempts=1，不重放；孤立集合清理一次并404；当前/previous集合保留，共7项通过、退出0。报告为`evidence/acceptance/knowledge/restart/verify-20261023-201601.json`。尚未执行第二次重启的幂等复验或显式retry阶段。首次prepare因脚本函数名覆盖`http`模块而在任何合成写入前失败，已仅将函数改名为`request_json`后成功重试，保留初次失败日志。

```sh
/usr/bin/python3 scripts/verification/knowledge/restart.py --phase prepare --database postgres --execute-prepare > evidence/acceptance/knowledge/restart-prepare-retry.log 2>&1
# 父统一重启后：
/usr/bin/python3 scripts/verification/knowledge/restart.py --phase verify --database postgres > evidence/acceptance/knowledge/restart-verify.log 2>&1
```

文件句柄迁移后的定向回归使用`read_regression.py`，复用已发布合成模型，另建独立`accept-know-*`知识空间。四种来源TXT/DOCX/PNG/扫描PDF实际完成解析、真实OCR、Embedding及Qdrant入库，扫描PDF保留page1；带TXT/DOCX附件的真实模型Run完成并返回材料中的电厂和城市，覆盖`fileContext`。共11项通过、退出0，报告为`evidence/acceptance/knowledge/read-regression/result-20261023-202035-9e4dae.json`。报告记录当前JAR `ec25f5a599766f071b1c66279f1c9a847298ee9744d4f1ae5ac7305a9eee11bd`及相关源码SHA256，并确认执行期间未变化。此处运行的是默认本地存储，S3实物后端由存储负责人另验；未重复整套76项。

```sh
PYTHONDONTWRITEBYTECODE=1 /usr/bin/python3 scripts/verification/knowledge/read_regression.py --baseline-report evidence/acceptance/knowledge/result-20261023-192729-f34e4e.json --vision-report evidence/acceptance/knowledge/real-vision/result-20261023-194102-624a7f.json > evidence/acceptance/knowledge/read-regression.log 2>&1
```

`PYTHONDONTWRITEBYTECODE=1 /usr/bin/python3 scripts/verification/knowledge/verify_memory_create_atomic.py`实际4项通过。脚本从当前源码提取MemoryService.create/enqueue及RecordStore.locked，使用固定Spring7.0.6真实TransactionTemplate和内存Mapper注入任务保存异常，验证正文与任务同时提交/回滚，以及未配置仅保存文本。只生成专属`.jsh`支持fixture，无Java测试类，不访问DB。证据为`evidence/acceptance/knowledge/memory-create-atomic.log/.json`，不等同真实PG事务故障验收。首次`--execution local`执行器出现依赖类加载失败，保留`memory-create-atomic-first-failed.*`；使用默认JShell执行器和同一固定classpath后通过，生产源码未因此改变。
