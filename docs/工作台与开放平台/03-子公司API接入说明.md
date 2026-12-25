# 子公司 API 接入说明

平台统一签发 Key。建议一个子公司应用使用一个 Key。调用按 Key 身份归属，资源权限来自绑定包，组织名称用于管理和审计。请求由所到达的业务接口按资源和主体实时校验。

## 配置与调用

1. 管理员进入「资源包与分配」，创建例如“甲公司项目管理资源”，多选所需 Agent、Skill、模型等并保存。Agent 已绑定的模型、工具、知识库等可随
   Agent 运行；要独立调用依赖资源，再加入包。
2. 进入「开放 API Key」，填写名称和所属组织，按需设置有效期，绑定所需资源包。开放调用沿用现有业务路由和资源级校验。草稿调试、管理写入和身份目录等操作仍需相应的真人身份与权限。
3. 创建后复制一次性 secret，存入调用系统的受控配置。列表只能看到展示前缀。遗失后轮换，旧 secret 随即失效；吊销不可恢复。管理员还可以删除
   API Key，删除后从管理列表隐藏，但历史审计和关系记录仍保留。
4. 调用方通过 `Authorization: Bearer <API_KEY_SECRET>` 请求现有 `/api` 接口。会话、运行、文件属于该 Key，不能读取其他 Key 或个人的数据。

下面为调用顺序，变量来自调用方配置和前一步响应。`PLATFORM_BASE_URL` 不包含 `/api`；开发环境为 `http://127.0.0.1:18080`。示例不会产生实际凭证。

```sh
# 查询该 Key 可用的发布资源，取选定资源的 id。
curl "$PLATFORM_BASE_URL/api/resources?action=USE" \
  -H "Authorization: Bearer $PLATFORM_API_KEY"

# 创建会话，将响应 id 作为 SESSION_ID。agentId 为选定资源的 id。
curl "$PLATFORM_BASE_URL/api/sessions" \
  -H "Authorization: Bearer $PLATFORM_API_KEY" \
  -H 'Content-Type: application/json' \
  --data '{"title":"子公司项目咨询","agentId":"<RESOURCE_ID>"}'

# 同一个逻辑请求的重试复用 clientRequestId；新问题使用新值。
curl -N "$PLATFORM_BASE_URL/api/sessions/$SESSION_ID/runs" \
  -H "Authorization: Bearer $PLATFORM_API_KEY" \
  -H 'Content-Type: application/json' \
  --data '{"resourceId":"<RESOURCE_ID>","input":"请介绍该应用的能力","attachmentIds":[],"clientRequestId":"<UNIQUE_REQUEST_ID>"}'
```

运行入口返回 SSE。调用方处理 `run.accepted`、`message.delta`、`run.completed` 与失败事件；HTTP 200 只表示流已建立，不能代替运行成功。需要结构化输入的 Agent 按资源公开的 `invocation.inputSchema` 组装 `input` JSON 字符串。

断开连接仅停止观察；保存 `runId` 与事件 `sequence`，用 `GET /api/runs/{id}/events?after={sequence}` 接续。显式取消为 `POST /api/runs/{id}/cancel`。请求响应头中的 `X-Request-Id`、`X-Trace-Id` 由平台生成，可用于审计定位。

## 接口与资源校验

Key 不需要勾选接口范围，`GET /api/api-keys/scopes` 仅为旧客户端保留并返回空目录。调用方可以请求现有 `/api`
业务接口，但资源入口会重新检查：资源记录存在、已发布且未停用、资源仍属于该 Key 的有效资源包，并且会话、文件和运行数据属于当前
Key 主体。组织/人员目录、同步、用户权限查询和 `GET /api/java-tools` 内部能力目录仍只接受真人会话。资源不存在、被移除或不满足
`USE` 时，后台返回明确的 `NOT_FOUND`、`PERMISSION_DENIED` 或资源状态错误。

## 查看审计

在「开放调用审计」按 Key、日期、接口路径、HTTP 方法、状态和 Request ID 筛选。请求明细包含状态、错误、耗时及关联
Run；模型汇总包含模型名称、版本、调用次数和输入/输出/总 tokens。

`SETTLED` 是提供商返回实际用量的已结算调用；`UNKNOWN` 表示提供商未报告实际用量；`RESERVED` 表示尚未结算。后两种单独计数，不当作零消耗。HTTP 200 中的 SSE 失败仍记录为失败并保留具体错误码。审计不包含 secret、Authorization、prompt 或回答正文。

资源包编辑会影响现有分配和绑定 Key；移除资源或删除包后，此来源的运行权失效。停用可重新启用，轮换保持身份和历史归属，吊销保留可见墓碑和历史审计，删除隐藏
Key 但不清除历史审计。
