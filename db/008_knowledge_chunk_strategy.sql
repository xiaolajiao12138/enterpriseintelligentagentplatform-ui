-- 知识库分块策略增量；兼容 PostgreSQL 9.2。
-- 先核验目标库、应用版本和 search_path；002 执行器及应用启动不自动应用本文件。
-- 新库执行既有初始化后仍需本增量；不修改已应用的002材料。
BEGIN;

ALTER TABLE knowledge_base_definition
    ADD COLUMN chunk_strategy VARCHAR(32);
ALTER TABLE kb_index_generation
    ADD COLUMN chunk_strategy VARCHAR(32);
ALTER TABLE kb_document
    ADD COLUMN previous_chunk_strategy VARCHAR(32);

COMMENT ON COLUMN knowledge_base_definition.chunk_strategy IS '分块策略：GENERAL固定长度、RECURSIVE递归文本、HEADING章节结构；NULL保留历史缺省GENERAL';
COMMENT ON COLUMN kb_index_generation.chunk_strategy IS '本代实际执行的分块策略快照；历史NULL按GENERAL解释，不回填或改写旧代';
COMMENT ON COLUMN kb_document.previous_chunk_strategy IS 'previousIndex.indexSettings.chunkStrategy的类型化checkpoint；存在性使用原位图末尾新增位';

COMMIT;
