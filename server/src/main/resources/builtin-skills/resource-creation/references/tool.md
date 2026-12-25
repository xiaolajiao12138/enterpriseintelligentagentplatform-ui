# 创建工具

确认工具用途和工具类型。传统工具配置支持 `HTTP`、`JAVA`、`SCRIPT`、`WEB_SEARCH`。用户要求新增可复用 HTTP 请求能力时，读取 [HTTP 请求](http-request.md)。

通过 `propose_resource_creation` 提交 `TOOL` 和 `CREATE_RESOURCE`，在 `config` 填写 `kind`、`readOnly`、`inputSchema`、`outputSchema`、`timeoutSeconds` 及该类型的专属字段。Java 从候选取得已注册处理器，脚本选择已发布固定脚本。上游鉴权需要引用时选择用户已有的 `DB:` 凭证。
