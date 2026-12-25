-- 在已经设置到本任务 schema 的 psql 会话执行，正式执行仍使用带账本的 schema.py。
-- 从本文件所在目录相对引用，规范运行位置仍在 db/002_relational/。
\ir ../../db/002_relational/create/90-agent-metadata.sql
\ir ../../db/002_relational/constraints/90-agent-metadata.sql
