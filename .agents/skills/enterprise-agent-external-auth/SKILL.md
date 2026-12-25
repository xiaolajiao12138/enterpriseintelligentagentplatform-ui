---
name: enterprise-agent-external-auth
description: 为企业智能体平台新增或调整业务系统的外部票据认证接入，登记业务标识、实现专属适配器、转换用户和完整组织链并验证独立会话。适用于本仓库认证连接器与登录入口，不用于通用 IAM/OAuth 回调或普通业务工具接口接入。
---

# 企业平台外部认证接入

在同时含 `server/`、`web/`、`db/` 的仓库根目录工作，遵守根
AGENTS。先读 [当前接入规范](../../../docs/认证与单点登录/05-业务适配器与接入规范.md)
；外部接口字段见 [对接协议](../../../docs/认证与单点登录/02-外部认证与组织链对接协议.md)。不要从01～04历史配置推断现状。

## 确认实际协议

收集业务标识、票据校验地址、请求方法和字段、真实成功/失败响应及完整组织路径。入口票据来自
QUERY/HEADER/COOKIE/FORM/JSON，位置和字段名仍由管理员配置。普通链接不能附加自定义请求头，跨域 Cookie 不能直接读取。

区分“业务系统验证用户票据”与“平台调用接口时的服务鉴权”。每个业务是否需要服务鉴权由实际接口决定；不统一要求 Bearer、AK/SK
或平台凭证库，不为未知协议虚构签名。GIMS 复用 `integration/gims/AgentExternalApiClient.authenticateTicketRequest`
，不复制签名算法、不新增 `DB:auth.xxx` 或密钥表单。其原有 AK/SK 取用方式保持在该客户端内；不在新适配器、Skill、文档或日志中复制真实密钥。
`getUserIam(userId)` 是资料查询，不能把 userId 当票据实现登录。

## 登记业务并实现代码

- 用新的受审阅增量 SQL 向 `auth_business_system` 登记 `id/name`，标识格式 `[a-z][a-z0-9-]{0,79}`
  。前台不能新增业务标识。基线结构由013→014提供，不修改已发布历史增量。
- 在 `server/src/main/java/com/shenzhenenergy/newplatform/identity/externalauth/` 新增 Spring `BusinessAuthAdapter`。
  `businessCode()` 必须与目录 ID 完全一致，且只能有一个实现；`BusinessAuthAdapterRegistry` 自动注册，无通用或跨系统回退。
- `verify(connector, attempt, ticket)` 中按实际业务写 HTTP 方法、鉴权（若有）、参数组装和响应转换。地址和超时取连接器，普通网络运输使用
  `ExternalAuthClient.request/exchange`。GIMS 在发送前调用既有客户端的同源签名入口，禁止把签名发送到其他主机。
- 标准响应直接 `ExternalAuthResult.parse(raw)`；非标准响应在专属适配器中转换成协议 JSON 再调用 `parse`。例如把
  `data.person` 映射为 `subject`，不能在前台配置字段映射或脚本。缺失字段应由统一边界拒绝，不能伪造有效用户、有效期或组织。
- 返回 `ExternalAuthResult` 后，由既有认证编排统一建用户、组织、会话和审计。适配器不直接写表、不设置 Cookie、不授角色、不调用用户中心补查。

## 配置和组织规则

管理员从目录选择尚未配置的业务。一业务一连接器，已有连接器不可切换业务；配置停用不释放业务标识。接口通过目录校验、版本冲突以及数据库唯一键阻止重复，不只依靠前台过滤。没有代码实现的业务可以保存停用配置，启用或登录必须明确失败。

连接器只配系统名称、启停、校验地址、超时、组织接入方式及已有顶级组织。默认 `NEW_ROOT`，使用系统名称新建顶级组织。`EXISTING_ORG`
只能从管理员 `/api/admin/auth/root-organizations` 查询、搜索和选择有效顶级组织；后端保存仍校验根级。

响应必须包含稳定用户 ID、可用状态、当前组织和从根到当前组织的完整链，根 `parentId` 为字符串 `"0"`
；当前组织就是根时只返回一个节点。首次有效结果的外部根由 `auth_external_org`
映射固定，后续不允许换根。已有顶级组织保留名称，下级组织按连接器隔离。已有映射后不得随意改变组织绑定。

有效外部用户不依赖用户中心存在；按 `(connectorId, subject.id)` 独立映射，不按同名账号自动合并。保留本地用户停用、映射/来源停用、权限撤回及基础成员角色边界。

## 保持认证编排

远端 HTTP 在事务外。本地短事务统一复核配置、固定组织根、消费票据摘要、保存用户组织/映射/独立会话及成功审计；失败全回滚，再记录失败分类。已有有效平台会话只记录
REUSED，不兑换新票据、不静默换人。成功只设置平台 `NP_SESSION` 并303进入站内白名单目标，不去业务系统或 IAM 做重定向。

## 验证与交付

构建后运行 `NEWPLATFORM_JAVA_HOME=<JDK21> bash scripts/verification/identity/external-auth/verify.sh`。为新适配器增加合成
HTTP 请求和标准化结果检查，覆盖实际鉴权/无服务鉴权、参数、失败响应、目录标识、根组织和本地停用。验证脚本使用真实服务、内存事务/Mapper和回环HTTP，不代表真实数据库或上游通过。

同步当前专题、API、部署说明、文档索引和 CHANGELOG；新增 SQL 必须说明执行顺序、备份/回退与未执行项。UI
改动遵守项目设计和浏览器验收要求。真实协议未知时说明待补充项，不声称接通。数据库写入、迁移、部署和重启须核对目标及已有授权，不擅自执行。
