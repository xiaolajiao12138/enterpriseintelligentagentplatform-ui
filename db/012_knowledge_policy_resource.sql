-- 知识策略资源固定代码持久化增量；兼容 PostgreSQL 9.2。
-- 先核验目标库、search_path、备份及前置策略增量已应用；启动不会自动执行本文件。
BEGIN;

ALTER TABLE tool_definition
    ADD COLUMN policy_type VARCHAR(64);

ALTER TABLE tool_definition
    ADD CONSTRAINT tool_policy_type_check
        CHECK (policy_type IS NULL OR policy_type IN ('PLATFORM_ONLY', 'INVESTMENT_PROJECT_V1'));

COMMENT ON COLUMN tool_definition.policy_type IS 'KNOWLEDGE_POLICY资源的服务端固定策略代码；普通工具保持NULL';

COMMIT;
