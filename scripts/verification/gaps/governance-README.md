# 治理补齐定向验收

所有产物限 `newplatform`。不新增 Java 测试类，不自动删除记录或改动既有用户、全局配额、主审计链。运行前等待主代理统一构建、启动并确认源码冻结。

## 已运行的隔离验证

从仓库根目录执行：

```sh
/usr/bin/python3 newplatform/scripts/verification/gaps/governance-pure.py
node newplatform/scripts/verification/gaps/governance-web.mjs
```

`governance-pure.py` 提取当前生产 `UsageService`、`AuditChainService`、`OperationsQueryService` 及其DTO源码，运行隔离 JShell：内存记录仓储、实际 Spring 事务接口配替身管理器。业务方法不是手写替身。覆盖个人/组织/全局汇总、UNKNOWN预留、跨UTC账期并发、BLOCK/WARN/停用、元数据/CSV边界、并发链序号、记录/信封/链头修改与缺失检测。此验证不证明真实 PostgreSQL advisory lock 或 REQUIRES_NEW 的提交隔离。

`governance-web.mjs` 解析/编译三个本次修改的Vue模板并验证TypeScript语法；以浏览器替身运行真实偏好模块，覆盖损坏JSON回退、系统主题跟随、显式主题、主辅色、密度、专注及持久化。此验证不是统一vue-tsc构建或视觉验收。

证据分别保存在 `evidence/gaps/governance-pure/` 与 `evidence/gaps/governance-web/`，包含源码SHA-256。

两个JShell入口通过 `-J` 与 `-R` 同时设置 `java.util.prefs.userRoot`、`java.util.prefs.systemRoot`，所有Java偏好缓存限于本轮 `evidence/gaps/governance-*/preferences/`。

## 真实PG/HTTP验证

主代理统一构建/启动后，在 `newplatform` 下执行；凭证只通过环境变量提供，不写脚本或日志：

```sh
/usr/bin/python3 scripts/verification/gaps/governance-live.py --base-url http://127.0.0.1:18080
```

需要环境变量 `GOVERNANCE_DB_URL`、`GOVERNANCE_DB_USER`、`GOVERNANCE_DB_PASSWORD`，实际连接schema固定为 `newplatform`，数据库版本必须是9.2.4，身份模式必须为mock。脚本直接将统一构建JAR中的 `BOOT-INF/classes`、完整 `BOOT-INF/lib` 安全提取到本轮证据目录，并遵循 `BOOT-INF/classpath.idx` 顺序；不再依赖Maven缓存文件名匹配。提取拒绝路径穿越、符号链接和重复覆盖。`classpath.json` 保存实际JAR摘要、类/依赖数量及完整classpath。不执行Maven或重启。

- `governance-live.jsh` 通过生产RecordStore/MyBatis XML/真实PG事务执行32路审计追加。审计与链头的kind和锁键映射到独立 `gap-governance-*` 命名空间。修改/缺失注入只对内存快照，不改数据库链。
- 真实REQUIRES_NEW故障注入检查审计失败后外层合成业务记录仍提交。
- 只创建全新合成主体、组织、限定合成模型的ORG配额、合成运行/计量。HTTP样例审计明确作为未纳链的合成历史记录，不伪装真实MCP执行。
- HTTP覆盖管理员跨用户无正文、本人范围、用户/组织/时间/资源/状态筛选、个人组织共享统计、审计动作模块筛选和CSV、MCP诊断字段、真实窗口概览与校验权限。
- 所有数据以 `gap-governance-*` 命名，保留审计证据，不自动清理。真实MCP执行由能力验收独立证明。

证据保存在 `evidence/gaps/governance-live-<random>/`。未运行时不得引用为通过。

### 本轮实际结果

从 `newplatform` 执行 `/usr/bin/python3 scripts/verification/gaps/run_suite.py governance`：退出0，PG/JShell 9项与HTTP 16项全部通过。suite记录 `sourcesAndJarsUnchanged=true`，没有构建、重启或修改生产源码。

- suite日志与退出码：`evidence/gaps/suites/governance-20261023-222101/`。
- 全部25项断言、独立JShell日志与实际classpath：`evidence/gaps/governance-live-b118dd5a/`。从实际JAR提取113个应用类与264个依赖。
- 提取边界7项检查：`evidence/gaps/governance-classpath-validation-28811583/result.json`，涵盖不依赖Maven缓存、类与索引顺序、路径穿越/符号链接/重复覆盖/嵌套依赖拒绝及无越界产物。

本轮首次依赖修复后的重跑（`governance-20261023-221924`）退出1：实际PG 9项已通过，但wrapper把预期故障注入日志中的异常类型误判为JShell失败。现已改为识别明确失败/编译诊断行，并要求PASS条数与专用成功标记完全一致；保留预期异常完整日志。该次及最终成功运行的隔离合成数据均按原规则保留，不删除。
