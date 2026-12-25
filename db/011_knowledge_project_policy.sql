-- 知识库固定策略与不可变投资项目归属；兼容 PostgreSQL 9.2。
-- 先核验目标库、search_path、备份及008/009/010已应用；启动不会自动执行本文件。
BEGIN;

ALTER TABLE knowledge_base_definition
    ADD COLUMN policy_resource_id VARCHAR(240);
ALTER TABLE knowledge_base_definition
    ADD COLUMN policy_type VARCHAR(64);
ALTER TABLE knowledge_base_definition
    ADD COLUMN project_id VARCHAR(240);

ALTER TABLE knowledge_base_definition
    ADD CONSTRAINT knowledge_policy_type_check
        CHECK (policy_type IS NULL OR policy_type IN ('PLATFORM_ONLY', 'INVESTMENT_PROJECT_V1'));
ALTER TABLE knowledge_base_definition
    ADD CONSTRAINT knowledge_policy_project_check
        CHECK (policy_type IS NULL
            OR (policy_type = 'PLATFORM_ONLY' AND project_id IS NULL)
            OR (policy_type = 'INVESTMENT_PROJECT_V1' AND project_id IS NOT NULL AND length(btrim(project_id)) > 0));
ALTER TABLE knowledge_base_definition
    ADD CONSTRAINT knowledge_policy_resource_check
        CHECK (policy_type IS NULL OR (policy_resource_id IS NOT NULL AND length(btrim(policy_resource_id)) > 0));

COMMENT ON COLUMN knowledge_base_definition.policy_type IS '平台固定知识权限策略；NULL/空白历史值按PLATFORM_ONLY解释';
COMMENT ON COLUMN knowledge_base_definition.policy_resource_id IS '已发布KNOWLEDGE_POLICY工具资源；仅用于创建/配置授权门禁，不接受模型输入';
COMMENT ON COLUMN knowledge_base_definition.project_id IS 'INVESTMENT_PROJECT_V1绑定的单个投资项目稳定编号；创建后不更新';

COMMIT;
