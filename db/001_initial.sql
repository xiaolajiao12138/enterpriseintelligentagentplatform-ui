-- 独立 newplatform schema 已由隔离初始化脚本创建；本脚本绝不切换到原业务 schema。
SET search_path TO newplatform;
-- PostgreSQL 9.2 兼容的领域投影；payload存TEXT，所有条件和版本字段独立存储。
CREATE TABLE platform_record (
 kind VARCHAR(80) NOT NULL,
 id VARCHAR(240) NOT NULL,
 owner_id VARCHAR(120),
 resource_id VARCHAR(240),
 payload TEXT NOT NULL,
 version BIGINT NOT NULL DEFAULT 1,
 status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
 created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
 updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
 PRIMARY KEY (kind,id),
 CONSTRAINT platform_record_status CHECK (status_cd IN ('VALID','DELETED'))
);
CREATE INDEX platform_record_owner_idx ON platform_record(kind,owner_id,status_cd);
CREATE INDEX platform_record_resource_idx ON platform_record(kind,resource_id,status_cd);
-- schema迁移账本仅在本schema，防止无意重放初始建表。
CREATE TABLE schema_migration (version VARCHAR(40) PRIMARY KEY, applied_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP);
INSERT INTO schema_migration(version) VALUES ('001_initial');
