# 创建 HTTP 请求能力

适用于用户要在「能力目录 → HTTP 请求」新增可复用的只读查询。收集齐全后用 `propose_http_request_creation`，用户确认预览后生成草稿。已发布的 HTTP 能力可以在工具页面选择引用。

## 收集当前缺项

1. 确认完整接口 URL 和请求方法。可从接口文档或脱敏 curl 提取，方法支持 `GET`、`POST`、`HEAD`、`OPTIONS`。用途不明确时询问是否只读，尤其是 POST。名称可沿用用户指定名称或根据已确认的用途拟定。
2. 确认可变入参的名称、类型、是否必填和传递位置。明确哪些字段是固定值，哪些由调用方每次填写。样例存在未知字段含义或无法判断必填时，只询问这些字段。
3. 确认鉴权方式。无鉴权用 `NONE`，上游要求凭证头用 `HEADERS`，提示去草稿的「独立凭证」填写。指定使用既有 GIMS 服务端签名时用 `GIMS`，适用平台管理员和已配置同源业务查询接口；协议、域名和有效端口须一致，接口路径可更换，按上游接口选择请求方式。只向用户收集鉴权方式、必要的请求头名称和脱敏示例。
4. 有返回字段或业务成功规则要求时，提取响应类型、需要的字段及成功条件。缺少结构信息时，请用户给脱敏响应示例。可以保留整段 JSON 或文本。默认超时 30 秒，默认接受 HTTP 2xx。

## 生成配置

- 工具参数为 `{ name, description?, ownerOrgId?, config }`。配置包含已确认的 `method`、`url`、`authMode` 和 `readOnly: true`。
- URL 保留协议、主机、端口和路径。将原 URL 上的查询参数定义到 Query 映射。Path 模板用 `{parameter}`，并提供对应映射。
- `inputSchema` 使用对象 Schema，把每个动态参数放在 `properties`，必填字段放在 `required`。每个 `parameterMapping` 的键必须是声明的参数名，值形如 `{ "in": "query", "name": "projectCode" }`。可选位置为 `path`、`query`、`header` 和 `body`。
- 固定普通请求头用 `headers`，固定正文用 `body`。POST 正文支持 `JSON` 或 `FORM`，其他请求使用 `NONE`。平台在调用时生成 `x-agentPlatform-user`。
- `responseType` 支持 `JSON`、`TEXT`、`EMPTY`，HEAD 采用 `EMPTY`。按需用 `outputMapping` 把返回字段名映射到 JSON Pointer，例如 `{ "projects": "/result" }`。业务成功条件按需写成 `{ "pointer": "/code", "equals": 200 }`，保留样例数据类型。

收到校验错误或缺项时，根据回执询问用户需要补齐或修正的具体字段。收到 `WAITING_CONFIRMATION` 时，请用户确认预览。试跑、发布和引用工具属于草稿创建之后的操作。试跑须满足后端的目标源登记和鉴权配置。
