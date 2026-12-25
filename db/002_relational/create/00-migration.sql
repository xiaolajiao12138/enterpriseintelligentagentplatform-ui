-- 离线迁移账本；在DDL执行器明确设置的目标search_path内建表，不修改旧platform_record。
-- 一个批次表示同一源/目标schema的完整迁移生命周期，可在kind原子事务边界恢复。
CREATE TABLE migration_batch (
 id VARCHAR(40) PRIMARY KEY,
 source_instance TEXT NOT NULL,
 source_schema VARCHAR(63) NOT NULL,
 target_schema VARCHAR(63) NOT NULL,
 batch_status VARCHAR(20) NOT NULL,
 source_hash CHAR(64) NOT NULL,
 source_counts_json TEXT NOT NULL,
 target_hash CHAR(64) NOT NULL,
 retained_fixtures_hash CHAR(64) NOT NULL,
 error_code VARCHAR(80),
 created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
 updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
 UNIQUE(source_schema,target_schema),
 CHECK(batch_status IN ('IMPORTING','IMPORTED','FAILED'))
);
COMMENT ON TABLE migration_batch IS '离线迁移批次，保存来源身份、分类计数和已提交目标摘要，不保存业务正文';
COMMENT ON COLUMN migration_batch.source_counts_json IS '只包含固定源kind的总数、有效数和墓碑数';
COMMENT ON COLUMN migration_batch.retained_fixtures_hash IS '本轮显式验收保留清单原文件SHA-256；未提供清单时为空字节SHA-256';

-- SOURCE逐记录映射；KIND记录完成边界；KIND_TARGET记录该kind产生的目标主键差分；FAILURE保留安全错误。
CREATE TABLE migration_item (
 id BIGSERIAL PRIMARY KEY,
 batch_id VARCHAR(40) NOT NULL REFERENCES migration_batch(id),
 source_kind VARCHAR(80) NOT NULL,
 source_id VARCHAR(240) NOT NULL,
 mapping_scope VARCHAR(20) NOT NULL,
 mapping_key VARCHAR(64) NOT NULL,
 source_version BIGINT,
 source_hash CHAR(64),
 source_status_cd VARCHAR(12),
 target_table VARCHAR(160),
 target_id TEXT,
 relation_key TEXT,
 target_hash VARCHAR(64),
 result VARCHAR(16) NOT NULL,
 error_code VARCHAR(80),
 error_type VARCHAR(240),
 sql_state VARCHAR(5),
 retention_reason TEXT,
 provenance TEXT,
 created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
 UNIQUE(batch_id,source_kind,source_id,mapping_scope,mapping_key),
 CHECK(mapping_scope IN ('SOURCE','KIND','KIND_TARGET','FAILURE')),
 CHECK(result IN ('APPLIED','RETAINED','RETAINED_FIXTURE','FAILED')),
 CHECK(source_status_cd IS NULL OR source_status_cd IN ('VALID','DELETED'))
);
CREATE INDEX migration_item_source_idx ON migration_item(batch_id,source_kind,source_id,result);
COMMENT ON TABLE migration_item IS '逐源映射、kind级派生目标主键和安全异常，无业务payload及凭证';
COMMENT ON COLUMN migration_item.relation_key IS '目标实际主键值的JSON数组，不保存非主键业务字段';
COMMENT ON COLUMN migration_item.target_hash IS '目标行数据库摘要；源hash使用SHA-256；不含业务原文';
COMMENT ON COLUMN migration_item.retention_reason IS '维护者明确批准的合成验收记录保留理由，不包含业务正文';
COMMENT ON COLUMN migration_item.provenance IS '逐行保留决定对应的原验收脚本或证据位置';
