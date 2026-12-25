-- 知识库默认/自定义向量连接；兼容 PostgreSQL 9.2。
-- 先核验目标库、search_path、备份与008已应用；启动不会自动执行本文件。
BEGIN;

ALTER TABLE knowledge_base_definition
    ADD COLUMN vector_mode VARCHAR(32);
ALTER TABLE knowledge_base_definition
    ADD COLUMN vector_type VARCHAR(32);
ALTER TABLE knowledge_base_definition
    ADD COLUMN custom_vector_endpoint TEXT;
ALTER TABLE knowledge_base_definition
    ADD COLUMN custom_vector_credential_ref VARCHAR(160);
ALTER TABLE kb_index_generation
    ADD COLUMN vector_type VARCHAR(32);
ALTER TABLE kb_job
    ADD COLUMN vector_type VARCHAR(32);
ALTER TABLE kb_document
    ADD COLUMN previous_vector_type VARCHAR(32);

COMMENT ON COLUMN knowledge_base_definition.vector_mode IS 'DEFAULT使用部署配置；CUSTOM使用本资源连接；NULL/空白按DEFAULT解释';
COMMENT ON COLUMN knowledge_base_definition.vector_type IS '自定义向量库类型QDRANT/MILVUS/WEAVIATE；不代表实际默认后端';
COMMENT ON COLUMN knowledge_base_definition.custom_vector_endpoint IS '自定义向量库HTTP(S)地址；DEFAULT模式不使用';
COMMENT ON COLUMN knowledge_base_definition.custom_vector_credential_ref IS '自定义向量库DB凭证引用；不保存明文密钥';
COMMENT ON COLUMN kb_index_generation.vector_type IS '本代实际向量后端类型；历史NULL按QDRANT解释';
COMMENT ON COLUMN kb_job.vector_type IS '待写入或清理索引冻结的向量后端类型；历史NULL按QDRANT解释';
COMMENT ON COLUMN kb_document.previous_vector_type IS 'previousIndex.indexConfig.vectorType的类型化checkpoint；位图仅末尾新增bit25';

COMMIT;
