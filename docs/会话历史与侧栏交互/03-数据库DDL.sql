-- 会话置顶和分享快照DDL审阅入口；使用psql的相对include定位唯一维护源。
-- 实际迁移通过 scripts/migration/schema.py 的版本账本执行，不应在已迁移库重复运行。
-- 适用 PostgreSQL 9.2.4，目标schema为本平台独立的newplatform。
\ir ../../db/002_relational/create/92-session-sharing.sql
