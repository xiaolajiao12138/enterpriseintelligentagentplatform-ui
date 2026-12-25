-- 父子分块的类型化配置、索引代次快照及chunk关系；兼容 PostgreSQL 9.2。
-- 先核验目标库、search_path、备份与前序增量；应用启动不会自动执行本文件。
BEGIN;

ALTER TABLE knowledge_base_definition
    ADD COLUMN parent_chunk_size INTEGER;
ALTER TABLE kb_index_generation
    ADD COLUMN parent_chunk_size INTEGER;
ALTER TABLE kb_document
    ADD COLUMN previous_parent_chunk_size INTEGER;
ALTER TABLE kb_chunk
    ADD COLUMN chunk_role VARCHAR(16);
ALTER TABLE kb_chunk
    ADD COLUMN parent_chunk_id VARCHAR(240);

COMMENT ON COLUMN knowledge_base_definition.parent_chunk_size IS '父块字符长度配置；仅PARENT_CHILD策略生效';
COMMENT ON COLUMN kb_index_generation.parent_chunk_size IS '本索引代次实际父块字符长度；历史及非父子策略为空';
COMMENT ON COLUMN kb_document.previous_parent_chunk_size IS 'previousIndex.indexSettings.parentChunkSize类型化checkpoint，使用末尾bit26';
COMMENT ON COLUMN kb_chunk.chunk_role IS '父子分块角色：PARENT或CHILD；旧切片为空';
COMMENT ON COLUMN kb_chunk.parent_chunk_id IS 'CHILD切片所属父切片ID；父块及旧切片为空';

COMMIT;
