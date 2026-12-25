-- newplatform 当前关系模型整合 DDL
-- 生成日期：2026-11-13；源码基线：e60ff17；2026-11-22追加015附件重建结构。
-- 目标：已创建且为空的 PostgreSQL schema newplatform；保留 PostgreSQL 9.2 兼容语法。
-- 当前快照共 113 张表（包含旧投影与迁移账本）；执行完成后再运行 newplatform_runtime_dml.sql。
-- 来源：db/001_initial.sql、db/002_relational/{create,constraints}、db/005～015 当前增量。
-- db/003_platform_roles.sql 与 002_relational/create/93-platform-roles.sql 重复，已按当前 002 结构去重。
-- 本文件只定义结构，不导入业务数据、测试夹具、人员组织、凭证、API Key 或资源实例。
-- 不自动建库、建 schema 或配置数据库权限；不伪造 schema_migration 的执行记录。
-- 执行前确认目标 schema；不要在已有业务 schema 上直接重放，也不要与增量执行器重复执行。

BEGIN;
SET LOCAL search_path TO newplatform;

-- ===== 001 兼容保留结构（不含账本数据） =====
-- 独立 newplatform schema 已由隔离初始化脚本创建；本脚本绝不切换到原业务 schema。
-- PostgreSQL 9.2 兼容的领域投影；payload存TEXT，所有条件和版本字段独立存储。
CREATE TABLE platform_record
(
    kind        VARCHAR(80)  NOT NULL,
    id          VARCHAR(240) NOT NULL,
    owner_id    VARCHAR(120),
    resource_id VARCHAR(240),
    payload     TEXT         NOT NULL,
    version     BIGINT       NOT NULL DEFAULT 1,
    status_cd   VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    created_at  TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at  TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (kind, id),
    CONSTRAINT platform_record_status CHECK (status_cd IN ('VALID', 'DELETED'))
);
CREATE INDEX platform_record_owner_idx ON platform_record (kind, owner_id, status_cd);
CREATE INDEX platform_record_resource_idx ON platform_record (kind, resource_id, status_cd);
-- schema迁移账本仅在本schema，防止无意重放初始建表。
CREATE TABLE schema_migration
(
    version    VARCHAR(40) PRIMARY KEY,
    applied_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- ===== 002 create/00-migration.sql =====
-- 离线迁移账本；在DDL执行器明确设置的目标search_path内建表，不修改旧platform_record。
-- 一个批次表示同一源/目标schema的完整迁移生命周期，可在kind原子事务边界恢复。
CREATE TABLE migration_batch
(
    id                     VARCHAR(40) PRIMARY KEY,
    source_instance        TEXT        NOT NULL,
    source_schema          VARCHAR(63) NOT NULL,
    target_schema          VARCHAR(63) NOT NULL,
    batch_status           VARCHAR(20) NOT NULL,
    source_hash            CHAR(64)    NOT NULL,
    source_counts_json     TEXT        NOT NULL,
    target_hash            CHAR(64)    NOT NULL,
    retained_fixtures_hash CHAR(64)    NOT NULL,
    error_code             VARCHAR(80),
    created_at             TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at             TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (source_schema, target_schema),
    CHECK (batch_status IN ('IMPORTING', 'IMPORTED', 'FAILED'))
);
COMMENT ON TABLE migration_batch IS '离线迁移批次，保存来源身份、分类计数和已提交目标摘要，不保存业务正文';
COMMENT ON COLUMN migration_batch.source_counts_json IS '只包含固定源kind的总数、有效数和墓碑数';
COMMENT ON COLUMN migration_batch.retained_fixtures_hash IS '本轮显式验收保留清单原文件SHA-256；未提供清单时为空字节SHA-256';

-- SOURCE逐记录映射；KIND记录完成边界；KIND_TARGET记录该kind产生的目标主键差分；FAILURE保留安全错误。
CREATE TABLE migration_item
(
    id BIGSERIAL PRIMARY KEY,
    batch_id         VARCHAR(40)  NOT NULL REFERENCES migration_batch (id),
    source_kind      VARCHAR(80)  NOT NULL,
    source_id        VARCHAR(240) NOT NULL,
    mapping_scope    VARCHAR(20)  NOT NULL,
    mapping_key      VARCHAR(64)  NOT NULL,
    source_version   BIGINT,
    source_hash      CHAR(64),
    source_status_cd VARCHAR(12),
    target_table     VARCHAR(160),
    target_id        TEXT,
    relation_key     TEXT,
    target_hash      VARCHAR(64),
    result           VARCHAR(16)  NOT NULL,
    error_code       VARCHAR(80),
    error_type       VARCHAR(240),
    sql_state        VARCHAR(5),
    retention_reason TEXT,
    provenance       TEXT,
    created_at       TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (batch_id, source_kind, source_id, mapping_scope, mapping_key),
    CHECK (mapping_scope IN ('SOURCE', 'KIND', 'KIND_TARGET', 'FAILURE')),
    CHECK (result IN ('APPLIED', 'RETAINED', 'RETAINED_FIXTURE', 'FAILED')),
    CHECK (source_status_cd IS NULL OR source_status_cd IN ('VALID', 'DELETED'))
);
CREATE INDEX migration_item_source_idx ON migration_item (batch_id, source_kind, source_id, result);
COMMENT ON TABLE migration_item IS '逐源映射、kind级派生目标主键和安全异常，无业务payload及凭证';
COMMENT ON COLUMN migration_item.relation_key IS '目标实际主键值的JSON数组，不保存非主键业务字段';
COMMENT ON COLUMN migration_item.target_hash IS '目标行数据库摘要；源hash使用SHA-256；不含业务原文';
COMMENT ON COLUMN migration_item.retention_reason IS '维护者明确批准的合成验收记录保留理由，不包含业务正文';
COMMENT ON COLUMN migration_item.provenance IS '逐行保留决定对应的原验收脚本或证据位置';

-- ===== 002 create/10-identity.sql =====
-- identity领域：只建立表、索引与中文说明；外键在第二阶段统一创建。

CREATE TABLE iam_principal
(
    id             VARCHAR(240) PRIMARY KEY,
    principal_type VARCHAR(80) NOT NULL,
    status_cd      VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version    BIGINT      NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

COMMENT ON TABLE iam_principal IS '主体，保留原业务ID与逻辑删除墓碑';

COMMENT ON COLUMN iam_principal.principal_type IS '主体字段：principalType';

CREATE TABLE iam_org
(
    id          VARCHAR(240) PRIMARY KEY,
    parent_id   VARCHAR(240),
    name        VARCHAR(160) NOT NULL,
    org_type    VARCHAR(80)  NOT NULL,
    status_cd   VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

COMMENT ON TABLE iam_org IS '组织，保留原业务ID与逻辑删除墓碑';

COMMENT ON COLUMN iam_org.parent_id IS '组织字段：parentId';

COMMENT ON COLUMN iam_org.name IS '组织字段：name';

COMMENT ON COLUMN iam_org.org_type IS '组织字段：orgType';

CREATE TABLE iam_user
(
    id              VARCHAR(240) PRIMARY KEY,
    display_name    VARCHAR(160) NOT NULL,
    enabled         BOOLEAN      NOT NULL,
    identity_source VARCHAR(80),
    source_present  BOOLEAN      NOT NULL,
    last_verified_at TIMESTAMPTZ,
    status_cd       VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version     BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

COMMENT ON TABLE iam_user IS '人员，保留原业务ID与逻辑删除墓碑';

COMMENT ON COLUMN iam_user.display_name IS '人员字段：displayName';

COMMENT ON COLUMN iam_user.enabled IS '人员字段：enabled';

COMMENT ON COLUMN iam_user.identity_source IS '人员字段：identitySource';

COMMENT ON COLUMN iam_user.source_present IS '旧source字段是否显式存在；缺省保留MOCK语义且回显不补字段';

COMMENT ON COLUMN iam_user.last_verified_at IS '人员字段：lastVerifiedAt';

CREATE TABLE iam_login_session
(
    id           VARCHAR(240) PRIMARY KEY,
    user_id      VARCHAR(240) NOT NULL,
    session_kind VARCHAR(80)  NOT NULL,
    name         TEXT,
    expires_at TIMESTAMPTZ NOT NULL,
    status_cd    VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version  BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

COMMENT ON TABLE iam_login_session IS '登录会话，保留原业务ID与逻辑删除墓碑';

COMMENT ON COLUMN iam_login_session.user_id IS '登录会话字段：userId';

COMMENT ON COLUMN iam_login_session.session_kind IS '登录会话字段：sessionKind';

COMMENT ON COLUMN iam_login_session.name IS '登录会话字段：name';

COMMENT ON COLUMN iam_login_session.expires_at IS '登录会话字段：expiresAt';

CREATE TABLE iam_user_org
(
    user_id     VARCHAR(240) NOT NULL,
    org_id      VARCHAR(240) NOT NULL,
    ordinal     INTEGER      NOT NULL,
    status_cd   VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (user_id, org_id)
);

COMMENT ON TABLE iam_user_org IS '人员组织成员，逐项保存多值关系';


CREATE INDEX iam_org_parent_idx ON iam_org (parent_id);
CREATE INDEX iam_user_org_org_idx ON iam_user_org (org_id, user_id);
CREATE INDEX iam_login_session_user_idx ON iam_login_session (user_id, expires_at);

-- ===== 002 create/20-assets.sql =====
-- 资源域22张表；asset_favorite由权限域维护。仅PostgreSQL9.2已有语法。

CREATE TABLE asset_resource
(
    id                    VARCHAR(240) NOT NULL,
    record_resource_id    VARCHAR(240),
    resource_type         TEXT,
    owner_principal_id    VARCHAR(240),
    owner_org_id          VARCHAR(240),
    lifecycle_status      TEXT,
    published_revision_id VARCHAR(240),
    published_version     BIGINT,
    status_cd             VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version           BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (id)
);

COMMENT ON COLUMN asset_resource.record_resource_id IS '记录外层资源关联标识，保留历史空串或空值，不替代目录主键';

CREATE TABLE asset_revision
(
    id                    VARCHAR(240) NOT NULL,
    resource_id           VARCHAR(240),
    resource_type         TEXT,
    owner_principal_id    VARCHAR(240),
    diagnostic            BOOLEAN,
    revision_kind         TEXT,
    published_version     BIGINT,
    source_status         TEXT,
    name                  TEXT,
    description           TEXT,
    category              TEXT,
    emoji                 TEXT,
    version_notes         TEXT,
    owner_org_id          VARCHAR(240),
    owner_org_field_state VARCHAR(8)   NOT NULL CHECK (owner_org_field_state IN ('ABSENT', 'NULL', 'EMPTY', 'VALUE')),
    owner_org_literal     TEXT,
    definition_hash       CHAR(64),
    published_at TIMESTAMPTZ,
    published_at_value    TEXT,
    status_cd             VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version           BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (id)
);

COMMENT ON COLUMN asset_revision.owner_org_field_state IS '组织字段输入形态：缺失、显式空值、空串或非空值，保留编辑缺省语义';

COMMENT ON COLUMN asset_revision.owner_org_literal IS '仅保存业务接受的纯空白组织原串；真实组织标识写入owner_org_id外键';

CREATE TABLE asset_revision_tag
(
    revision_id VARCHAR(240) NOT NULL,
    tag         TEXT         NOT NULL,
    ordinal     INTEGER,
    status_cd   VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (revision_id, tag)
);

CREATE TABLE asset_dependency
(
    id                       VARCHAR(240) NOT NULL,
    revision_id              VARCHAR(240),
    target_resource_id       VARCHAR(240),
    target_revision_id       VARCHAR(240),
    target_published_version BIGINT,
    binding_role             TEXT,
    binding_key              TEXT,
    binding_source           TEXT,
    ordinal                  INTEGER,
    status_cd                VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version              BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (id)
);

CREATE TABLE script_package
(
    id                 VARCHAR(240) NOT NULL,
    resource_id        VARCHAR(240),
    relative_path      TEXT,
    sha256             CHAR(64),
    interpreter        TEXT,
    arguments_schema   TEXT,
    uploaded_by        VARCHAR(240),
    content_created_at TEXT,
    status_cd          VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version        BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (id)
);

CREATE TABLE script_argument
(
    package_id    VARCHAR(240) NOT NULL,
    ordinal       INTEGER      NOT NULL,
    argument_name TEXT,
    status_cd     VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version   BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (package_id, ordinal)
);

CREATE TABLE skill_package
(
    id              VARCHAR(240) NOT NULL,
    resource_id     VARCHAR(240),
    native_skill_id TEXT,
    skill_name      TEXT,
    description     TEXT,
    relative_root   TEXT,
    zip_sha256      CHAR(64),
    uploaded_by     VARCHAR(240),
    status_cd       VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version     BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (id)
);

CREATE TABLE skill_package_file
(
    package_id    VARCHAR(240) NOT NULL,
    relative_path TEXT         NOT NULL,
    sha256        CHAR(64),
    size_bytes    BIGINT,
    status_cd     VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version   BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (package_id, relative_path)
);

CREATE TABLE model_capability
(
    revision_id VARCHAR(240) NOT NULL,
    capability  TEXT         NOT NULL,
    ordinal     INTEGER,
    status_cd   VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (revision_id, capability)
);

CREATE TABLE mcp_tool
(
    revision_id   VARCHAR(240) NOT NULL,
    tool_name     TEXT         NOT NULL,
    description   TEXT,
    title         TEXT,
    input_schema  TEXT,
    output_schema TEXT,
    annotations   TEXT,
    metadata      TEXT,
    ordinal       INTEGER,
    status_cd     VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version   BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (revision_id, tool_name)
);

CREATE TABLE mcp_allowed_tool
(
    revision_id VARCHAR(240) NOT NULL,
    tool_name   TEXT         NOT NULL,
    ordinal     INTEGER,
    status_cd   VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (revision_id, tool_name)
);

CREATE TABLE workflow_node
(
    revision_id             VARCHAR(240) NOT NULL,
    node_id                 VARCHAR(240) NOT NULL,
    node_type               TEXT,
    name                    TEXT,
    ordinal                 INTEGER,
    target_resource_id      VARCHAR(240),
    target_binding_key      TEXT,
    override_model_id       VARCHAR(240),
    prompt_template         TEXT,
    timeout_seconds         INTEGER,
    input_schema            TEXT,
    output_schema           TEXT,
    result_schema           TEXT,
    input_mapping           TEXT,
    argument_mapping        TEXT,
    condition_expression    TEXT,
    form_schema             TEXT,
    layout                  TEXT,
    query_expression        TEXT,
    input_expression        TEXT,
    top_k_expression        TEXT,
    start_id_expression     TEXT,
    end_id_expression       TEXT,
    max_depth_expression    TEXT,
    resource_parameter_id   VARCHAR(240),
    agent_resource_id       VARCHAR(240),
    skill_resource_id       VARCHAR(240),
    tool_resource_id        VARCHAR(240),
    knowledge_resource_id   VARCHAR(240),
    graph_resource_id       VARCHAR(240),
    human_prompt            TEXT,
    human_fields            TEXT,
    human_options           TEXT,
    human_expires_at        TEXT,
    human_timeout_seconds   INTEGER,
    human_schema            TEXT,
    strategy                TEXT,
    expression_left         TEXT,
    expression_right        TEXT,
    expression_op           TEXT,
    node_fields             TEXT,
    config_fields           TEXT,
    blank_config_references TEXT,
    status_cd               VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version             BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (revision_id, node_id)
);

CREATE TABLE workflow_edge
(
    revision_id          VARCHAR(240) NOT NULL,
    edge_id              VARCHAR(240) NOT NULL,
    source_node_id       VARCHAR(240),
    target_node_id       VARCHAR(240),
    ordinal              INTEGER,
    condition_expression TEXT,
    layout               TEXT,
    edge_fields          TEXT,
    status_cd            VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version          BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (revision_id, edge_id)
);

CREATE TABLE agent_definition
(
    revision_id       VARCHAR(240) NOT NULL,
    model_resource_id VARCHAR(240),
    system_prompt     TEXT,
    max_steps         INTEGER,
    reply_style       TEXT,
    reasoning_effort  TEXT,
    input_schema      TEXT,
    output_schema     TEXT,
    prompt_variables  TEXT,
    timeout_seconds   INTEGER,
    configured_fields TEXT,
    blank_references  TEXT,
    status_cd         VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version       BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (revision_id)
);

CREATE TABLE model_definition
(
    revision_id                 VARCHAR(240) NOT NULL,
    provider                    TEXT,
    protocol                    TEXT,
    base_url                    TEXT,
    provider_model              TEXT,
    credential_ref              TEXT,
    max_tokens                  BIGINT,
    context_window              BIGINT,
    temperature                 DOUBLE PRECISION,
    dimension                   INTEGER,
    timeout_seconds             INTEGER,
    rerank_protocol             TEXT,
    asr_protocol                TEXT,
    tts_protocol                TEXT,
    price_version               TEXT,
    provider_options            TEXT,
    supported_reasoning_efforts TEXT,
    headers                     TEXT,
    credential_prefix           TEXT,
    rerank_path                 TEXT,
    asr_path                    TEXT,
    tts_path                    TEXT,
    vision_path                 TEXT,
    chat_path                   TEXT,
    voice                       TEXT,
    language                    TEXT,
    system_prompt               TEXT,
    max_steps                   INTEGER,
    reply_style                 TEXT,
    reasoning_effort            TEXT,
    input_schema                TEXT,
    output_schema               TEXT,
    prompt_variables            TEXT,
    configured_fields           TEXT,
    blank_references            TEXT,
    status_cd                   VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version                 BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (revision_id)
);

CREATE TABLE tool_definition
(
    revision_id        VARCHAR(240) NOT NULL,
    tool_kind          TEXT,
    url                TEXT,
    http_method        TEXT,
    credential_ref     TEXT,
    timeout_seconds    INTEGER,
    read_only          BOOLEAN,
    script_resource_id VARCHAR(240),
    java_tool_name     TEXT,
    headers            TEXT,
    input_schema       TEXT,
    output_schema      TEXT,
    output_mapping     TEXT,
    arguments_schema   TEXT,
    identity_mapping   TEXT,
    parameter_mapping  TEXT,
    "body" TEXT,
    credential_prefix  TEXT,
    policy_type        VARCHAR(64),
    configured_fields  TEXT,
    blank_references   TEXT,
    status_cd          VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version        BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (revision_id)
);

CREATE TABLE script_definition
(
    revision_id       VARCHAR(240) NOT NULL,
    package_id        VARCHAR(240),
    arguments_schema  TEXT,
    timeout_seconds   INTEGER,
    script_id         TEXT,
    kind              TEXT,
    read_only         BOOLEAN,
    configured_fields TEXT,
    blank_references  TEXT,
    status_cd         VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version       BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (revision_id)
);

CREATE TABLE skill_definition
(
    revision_id       VARCHAR(240) NOT NULL,
    package_id        VARCHAR(240),
    native_skill_id   TEXT,
    description       TEXT,
    configured_fields TEXT,
    blank_references  TEXT,
    status_cd         VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version       BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (revision_id)
);

CREATE TABLE mcp_definition
(
    revision_id       VARCHAR(240) NOT NULL,
    transport         TEXT,
    endpoint_url      TEXT,
    credential_ref    TEXT,
    read_only         BOOLEAN,
    timeout_seconds   INTEGER,
    script_package_id VARCHAR(240),
    headers           TEXT,
    identity_mapping  TEXT,
    credential_prefix TEXT,
    arguments         TEXT,
    environment_refs  TEXT,
    protocol_versions TEXT,
    configured_fields TEXT,
    blank_references  TEXT,
    status_cd         VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version       BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (revision_id)
);

CREATE TABLE workflow_definition
(
    revision_id       VARCHAR(240) NOT NULL,
    input_schema      TEXT,
    context_variables TEXT,
    max_parallel      INTEGER,
    viewport          TEXT,
    configured_fields TEXT,
    blank_references  TEXT,
    status_cd         VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version       BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (revision_id)
);

CREATE TABLE knowledge_base_definition
(
    revision_id           VARCHAR(240) NOT NULL,
    embedding_model_id    VARCHAR(240),
    rerank_model_id       VARCHAR(240),
    vision_model_id       VARCHAR(240),
    ocr_model_id          VARCHAR(240),
    chunk_size            INTEGER,
    chunk_overlap         INTEGER,
    vector_endpoint       TEXT,
    vector_credential_ref TEXT,
    retrieval_mode        TEXT,
    parser_options        TEXT,
    keyword_fallback      BOOLEAN,
    ocr_max_pages         INTEGER,
    configured_fields     TEXT,
    blank_references      TEXT,
    status_cd             VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version           BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (revision_id)
);

CREATE TABLE graph_definition
(
    revision_id           VARCHAR(240) NOT NULL,
    model_resource_id     VARCHAR(240),
    extraction_model_id   VARCHAR(240),
    knowledge_resource_id VARCHAR(240),
    configured_fields     TEXT,
    blank_references      TEXT,
    status_cd             VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version           BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (revision_id)
);

ALTER TABLE asset_resource
    ADD CHECK (resource_type IN ('AGENT', 'MODEL', 'TOOL', 'SCRIPT', 'SKILL', 'MCP', 'WORKFLOW', 'KNOWLEDGE', 'GRAPH'));

ALTER TABLE asset_revision
    ADD CHECK (revision_kind IN ('DRAFT', 'PUBLISHED', 'EXECUTION_SNAPSHOT'));

ALTER TABLE asset_resource
    ADD UNIQUE (id, resource_type);

ALTER TABLE asset_revision
    ADD UNIQUE (resource_id, id);

ALTER TABLE asset_revision
    ADD UNIQUE (id, resource_type);

CREATE UNIQUE INDEX asset_one_draft ON asset_revision (resource_id) WHERE revision_kind='DRAFT' AND status_cd='VALID';

CREATE UNIQUE INDEX asset_published_number ON asset_revision (resource_id, published_version) WHERE revision_kind='PUBLISHED';

CREATE INDEX asset_catalog ON asset_resource (resource_type, owner_org_id, lifecycle_status, id);

CREATE INDEX asset_owner ON asset_resource (owner_principal_id, resource_type, id);

CREATE INDEX asset_dependency_target ON asset_dependency (target_resource_id, revision_id);

CREATE UNIQUE INDEX asset_dependency_key ON asset_dependency (revision_id, binding_source, binding_role, binding_key,
                                                              target_resource_id) WHERE status_cd='VALID';

ALTER TABLE asset_dependency
    ADD CHECK (binding_source IN ('EXPLICIT', 'CONFIG'));

CREATE INDEX asset_revision_resource ON asset_revision (resource_id, revision_kind);

ALTER TABLE agent_definition
    ADD COLUMN resource_type VARCHAR(80) NOT NULL DEFAULT 'AGENT' CHECK (resource_type = 'AGENT');

ALTER TABLE model_definition
    ADD COLUMN resource_type VARCHAR(80) NOT NULL DEFAULT 'MODEL' CHECK (resource_type = 'MODEL');

ALTER TABLE tool_definition
    ADD COLUMN resource_type VARCHAR(80) NOT NULL DEFAULT 'TOOL' CHECK (resource_type = 'TOOL');

ALTER TABLE script_definition
    ADD COLUMN resource_type VARCHAR(80) NOT NULL DEFAULT 'SCRIPT' CHECK (resource_type = 'SCRIPT');

ALTER TABLE skill_definition
    ADD COLUMN resource_type VARCHAR(80) NOT NULL DEFAULT 'SKILL' CHECK (resource_type = 'SKILL');

ALTER TABLE mcp_definition
    ADD COLUMN resource_type VARCHAR(80) NOT NULL DEFAULT 'MCP' CHECK (resource_type = 'MCP');

ALTER TABLE workflow_definition
    ADD COLUMN resource_type VARCHAR(80) NOT NULL DEFAULT 'WORKFLOW' CHECK (resource_type = 'WORKFLOW');

ALTER TABLE knowledge_base_definition
    ADD COLUMN resource_type VARCHAR(80) NOT NULL DEFAULT 'KNOWLEDGE' CHECK (resource_type = 'KNOWLEDGE');

ALTER TABLE graph_definition
    ADD COLUMN resource_type VARCHAR(80) NOT NULL DEFAULT 'GRAPH' CHECK (resource_type = 'GRAPH');

ALTER TABLE asset_resource
    ALTER COLUMN resource_type SET NOT NULL;

ALTER TABLE asset_resource
    ALTER COLUMN owner_principal_id SET NOT NULL;

ALTER TABLE asset_resource
    ALTER COLUMN lifecycle_status SET NOT NULL;

ALTER TABLE asset_resource
    ALTER COLUMN published_version SET NOT NULL;

ALTER TABLE asset_revision
    ALTER COLUMN resource_id SET NOT NULL;

ALTER TABLE asset_revision
    ALTER COLUMN resource_type SET NOT NULL;

ALTER TABLE asset_revision
    ALTER COLUMN revision_kind SET NOT NULL;

ALTER TABLE asset_revision
    ALTER COLUMN source_status SET NOT NULL;

ALTER TABLE asset_revision
    ALTER COLUMN name SET NOT NULL;

ALTER TABLE asset_revision
    ALTER COLUMN description SET NOT NULL;

ALTER TABLE asset_revision
    ALTER COLUMN category SET NOT NULL;

ALTER TABLE asset_revision
    ALTER COLUMN emoji SET NOT NULL;

ALTER TABLE asset_revision
    ALTER COLUMN version_notes SET NOT NULL;

ALTER TABLE asset_revision
    ALTER COLUMN definition_hash SET NOT NULL;

ALTER TABLE asset_revision_tag
    ALTER COLUMN ordinal SET NOT NULL;

ALTER TABLE asset_dependency
    ALTER COLUMN revision_id SET NOT NULL;

ALTER TABLE asset_dependency
    ALTER COLUMN target_resource_id SET NOT NULL;

ALTER TABLE asset_dependency
    ALTER COLUMN binding_role SET NOT NULL;

ALTER TABLE asset_dependency
    ALTER COLUMN binding_key SET NOT NULL;

ALTER TABLE asset_dependency
    ALTER COLUMN binding_source SET NOT NULL;

ALTER TABLE asset_dependency
    ALTER COLUMN ordinal SET NOT NULL;

ALTER TABLE script_package
    ALTER COLUMN resource_id SET NOT NULL;

ALTER TABLE script_package
    ALTER COLUMN relative_path SET NOT NULL;

ALTER TABLE script_package
    ALTER COLUMN sha256 SET NOT NULL;

ALTER TABLE script_package
    ALTER COLUMN interpreter SET NOT NULL;

ALTER TABLE script_package
    ALTER COLUMN arguments_schema SET NOT NULL;

ALTER TABLE script_argument
    ALTER COLUMN argument_name SET NOT NULL;

ALTER TABLE skill_package
    ALTER COLUMN resource_id SET NOT NULL;

ALTER TABLE skill_package
    ALTER COLUMN skill_name SET NOT NULL;

ALTER TABLE skill_package
    ALTER COLUMN description SET NOT NULL;

ALTER TABLE skill_package
    ALTER COLUMN relative_root SET NOT NULL;

ALTER TABLE model_capability
    ALTER COLUMN ordinal SET NOT NULL;

ALTER TABLE mcp_tool
    ALTER COLUMN ordinal SET NOT NULL;

ALTER TABLE mcp_allowed_tool
    ALTER COLUMN ordinal SET NOT NULL;

ALTER TABLE workflow_node
    ALTER COLUMN node_type SET NOT NULL;

ALTER TABLE workflow_node
    ALTER COLUMN ordinal SET NOT NULL;

ALTER TABLE workflow_edge
    ALTER COLUMN source_node_id SET NOT NULL;

ALTER TABLE workflow_edge
    ALTER COLUMN target_node_id SET NOT NULL;

ALTER TABLE workflow_edge
    ALTER COLUMN ordinal SET NOT NULL;

COMMENT ON COLUMN agent_definition.configured_fields IS '仅保存已映射配置字段的键名，用于还原缺省与null；不保存任何字段值';

COMMENT ON COLUMN agent_definition.blank_references IS '仅保存空字符串字段的键名，关系ID落NULL且接口空值原样还原';

COMMENT ON COLUMN model_definition.configured_fields IS '仅保存已映射配置字段的键名，用于还原缺省与null；不保存任何字段值';

COMMENT ON COLUMN model_definition.blank_references IS '仅保存空字符串字段的键名，关系ID落NULL且接口空值原样还原';

COMMENT ON COLUMN tool_definition.configured_fields IS '仅保存已映射配置字段的键名，用于还原缺省与null；不保存任何字段值';

COMMENT ON COLUMN tool_definition.blank_references IS '仅保存空字符串字段的键名，关系ID落NULL且接口空值原样还原';

COMMENT ON COLUMN script_definition.configured_fields IS '仅保存已映射配置字段的键名，用于还原缺省与null；不保存任何字段值';

COMMENT ON COLUMN script_definition.blank_references IS '仅保存空字符串字段的键名，关系ID落NULL且接口空值原样还原';

COMMENT ON COLUMN skill_definition.configured_fields IS '仅保存已映射配置字段的键名，用于还原缺省与null；不保存任何字段值';

COMMENT ON COLUMN skill_definition.blank_references IS '仅保存空字符串字段的键名，关系ID落NULL且接口空值原样还原';

COMMENT ON COLUMN mcp_definition.configured_fields IS '仅保存已映射配置字段的键名，用于还原缺省与null；不保存任何字段值';

COMMENT ON COLUMN mcp_definition.blank_references IS '仅保存空字符串字段的键名，关系ID落NULL且接口空值原样还原';

COMMENT ON COLUMN workflow_definition.configured_fields IS '仅保存已映射配置字段的键名，用于还原缺省与null；不保存任何字段值';

COMMENT ON COLUMN workflow_definition.blank_references IS '仅保存空字符串字段的键名，关系ID落NULL且接口空值原样还原';

COMMENT ON COLUMN knowledge_base_definition.configured_fields IS '仅保存已映射配置字段的键名，用于还原缺省与null；不保存任何字段值';

COMMENT ON COLUMN knowledge_base_definition.blank_references IS '仅保存空字符串字段的键名，关系ID落NULL且接口空值原样还原';

COMMENT ON COLUMN graph_definition.configured_fields IS '仅保存已映射配置字段的键名，用于还原缺省与null；不保存任何字段值';

COMMENT ON COLUMN graph_definition.blank_references IS '仅保存空字符串字段的键名，关系ID落NULL且接口空值原样还原';

COMMENT ON COLUMN asset_revision.published_at_value IS '原始ISO发布时间字符串，保留纳秒文本；published_at用于类型化时间查询';

COMMENT ON COLUMN asset_dependency.target_published_version IS '源bindingVersions编号；两遍导入后绑定实际target_revision_id，不猜造版本ID';

-- ===== 002 create/30-access.sql =====
-- access领域：只建立表、索引与中文说明；外键在第二阶段统一创建。

CREATE TABLE auth_resource_bundle
(
    id          VARCHAR(240) PRIMARY KEY,
    name        VARCHAR(160) NOT NULL,
    description TEXT         NOT NULL,
    created_by  VARCHAR(240) NOT NULL,
    business_updated_at TIMESTAMPTZ,
    status_cd   VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

COMMENT ON TABLE auth_resource_bundle IS '资源包，保留原业务ID与逻辑删除墓碑';

COMMENT ON COLUMN auth_resource_bundle.name IS '资源包字段：name';

COMMENT ON COLUMN auth_resource_bundle.description IS '资源包字段：description';

COMMENT ON COLUMN auth_resource_bundle.created_by IS '资源包字段：createdBy';

COMMENT ON COLUMN auth_resource_bundle.business_updated_at IS '资源包字段：businessUpdatedAt';



CREATE TABLE auth_bundle_grant
(
    id              VARCHAR(240) PRIMARY KEY,
    bundle_id       VARCHAR(240) NOT NULL,
    subject_type    VARCHAR(80)  NOT NULL,
    subject_user_id VARCHAR(240),
    subject_org_id  VARCHAR(240),
    org_scope       VARCHAR(80)  NOT NULL,
    granted_by      VARCHAR(240) NOT NULL,
    granted_at TIMESTAMPTZ,
    status_cd       VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version     BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

COMMENT ON TABLE auth_bundle_grant IS '资源包授权，保留原业务ID与逻辑删除墓碑';

COMMENT ON COLUMN auth_bundle_grant.bundle_id IS '资源包授权字段：bundleId';

COMMENT ON COLUMN auth_bundle_grant.subject_type IS '资源包授权字段：subjectType';

COMMENT ON COLUMN auth_bundle_grant.subject_user_id IS '资源包授权字段：subjectUserId';

COMMENT ON COLUMN auth_bundle_grant.subject_org_id IS '资源包授权字段：subjectOrgId';

COMMENT ON COLUMN auth_bundle_grant.org_scope IS '资源包授权字段：orgScope';

COMMENT ON COLUMN auth_bundle_grant.granted_by IS '资源包授权字段：grantedBy';

COMMENT ON COLUMN auth_bundle_grant.granted_at IS '资源包授权字段：grantedAt';

CREATE TABLE asset_favorite
(
    id           VARCHAR(240) PRIMARY KEY,
    principal_id VARCHAR(240) NOT NULL,
    resource_id  VARCHAR(240) NOT NULL,
    enabled      BOOLEAN      NOT NULL,
    status_cd    VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version  BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

COMMENT ON TABLE asset_favorite IS '资源收藏，保留原业务ID与逻辑删除墓碑';

COMMENT ON COLUMN asset_favorite.principal_id IS '资源收藏字段：principalId';

COMMENT ON COLUMN asset_favorite.resource_id IS '资源收藏字段：resourceId';

COMMENT ON COLUMN asset_favorite.enabled IS '资源收藏字段：enabled';

CREATE TABLE auth_bundle_item
(
    bundle_id       VARCHAR(240) NOT NULL,
    resource_id     VARCHAR(240) NOT NULL,
    ordinal         INTEGER      NOT NULL,
    snapshot_member BOOLEAN      NOT NULL,
    status_cd       VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version     BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (bundle_id, resource_id)
);

COMMENT ON TABLE auth_bundle_item IS '资源包成员，逐项保存多值关系';
COMMENT ON COLUMN auth_bundle_item.snapshot_member IS '是否属于父实体最后一次业务快照，供墓碑历史回显且排除更早移除项';



CREATE TABLE auth_bundle_grant_action
(
    grant_id        VARCHAR(240) NOT NULL,
    action_code     VARCHAR(80)  NOT NULL,
    ordinal         INTEGER      NOT NULL,
    snapshot_member BOOLEAN      NOT NULL,
    status_cd       VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version     BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (grant_id, action_code)
);

COMMENT ON TABLE auth_bundle_grant_action IS '资源包授权动作，逐项保存多值关系';
COMMENT ON COLUMN auth_bundle_grant_action.snapshot_member IS '是否属于包授权最后一次动作快照，不包含更早移除项';
CREATE INDEX auth_bundle_item_resource_idx ON auth_bundle_item (resource_id, bundle_id);
CREATE INDEX auth_bundle_grant_user_idx ON auth_bundle_grant (subject_user_id, bundle_id);
CREATE INDEX auth_bundle_grant_org_idx ON auth_bundle_grant (subject_org_id, org_scope, bundle_id);
CREATE INDEX auth_bundle_grant_bundle_idx ON auth_bundle_grant (bundle_id);
CREATE INDEX asset_favorite_principal_idx ON asset_favorite (principal_id, enabled);

-- ===== 002 create/35-openapi.sql =====
-- openapi领域：只建立表、索引与中文说明；外键在第二阶段统一创建。

CREATE TABLE open_api_key
(
    id            VARCHAR(240) PRIMARY KEY,
    principal_id  VARCHAR(240) NOT NULL UNIQUE,
    name          VARCHAR(160) NOT NULL,
    owner_org_id  VARCHAR(240) NOT NULL,
    description   TEXT         NOT NULL,
    secret_digest CHAR(64)     NOT NULL,
    secret_prefix TEXT         NOT NULL,
    enabled       BOOLEAN      NOT NULL,
    expires_at TIMESTAMPTZ,
    revoked_at TIMESTAMPTZ,
    created_by    VARCHAR(240) NOT NULL,
    business_created_at TIMESTAMPTZ,
    business_updated_at TIMESTAMPTZ,
    status_cd     VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version   BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

COMMENT ON TABLE open_api_key IS '平台API Key，保留原业务ID与逻辑删除墓碑';

COMMENT ON COLUMN open_api_key.principal_id IS '平台API Key字段：principalId';

COMMENT ON COLUMN open_api_key.name IS '平台API Key字段：name';

COMMENT ON COLUMN open_api_key.owner_org_id IS '平台API Key字段：ownerOrgId';

COMMENT ON COLUMN open_api_key.description IS '平台API Key字段：description';

COMMENT ON COLUMN open_api_key.secret_digest IS '平台API Key字段：secretDigest';

COMMENT ON COLUMN open_api_key.secret_prefix IS '平台API Key字段：secretPrefix';

COMMENT ON COLUMN open_api_key.enabled IS '平台API Key字段：enabled';

COMMENT ON COLUMN open_api_key.expires_at IS '平台API Key字段：expiresAt';

COMMENT ON COLUMN open_api_key.revoked_at IS '平台API Key字段：revokedAt';

COMMENT ON COLUMN open_api_key.created_by IS '平台API Key字段：createdBy';

COMMENT ON COLUMN open_api_key.business_created_at IS '平台API Key字段：businessCreatedAt';

COMMENT ON COLUMN open_api_key.business_updated_at IS '平台API Key字段：businessUpdatedAt';

CREATE TABLE open_api_request
(
    id           VARCHAR(240) PRIMARY KEY,
    api_key_id   VARCHAR(240) NOT NULL,
    request_id   VARCHAR(240) NOT NULL,
    trace_id     VARCHAR(240) NOT NULL,
    http_method  VARCHAR(80)  NOT NULL,
    request_path TEXT         NOT NULL,
    http_status  INTEGER      NOT NULL,
    error_code   VARCHAR(80),
    outcome      VARCHAR(80)  NOT NULL,
    duration_ms  BIGINT       NOT NULL,
    requested_at TIMESTAMPTZ NOT NULL,
    status_cd    VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version  BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

COMMENT ON TABLE open_api_request IS 'Key请求审计，保留原业务ID与逻辑删除墓碑';

COMMENT ON COLUMN open_api_request.api_key_id IS 'Key请求审计字段：apiKeyId';

COMMENT ON COLUMN open_api_request.request_id IS 'Key请求审计字段：requestId';

COMMENT ON COLUMN open_api_request.trace_id IS 'Key请求审计字段：traceId';

COMMENT ON COLUMN open_api_request.http_method IS 'Key请求审计字段：httpMethod';

COMMENT ON COLUMN open_api_request.request_path IS 'Key请求审计字段：requestPath';

COMMENT ON COLUMN open_api_request.http_status IS 'Key请求审计字段：httpStatus';

COMMENT ON COLUMN open_api_request.error_code IS 'Key请求审计字段：errorCode';

COMMENT ON COLUMN open_api_request.outcome IS 'Key请求审计字段：outcome';

COMMENT ON COLUMN open_api_request.duration_ms IS 'Key请求审计字段：durationMs';

COMMENT ON COLUMN open_api_request.requested_at IS 'Key请求审计字段：requestedAt';

CREATE TABLE open_api_key_scope
(
    key_id      VARCHAR(240) NOT NULL,
    scope_code  VARCHAR(80)  NOT NULL,
    ordinal     INTEGER      NOT NULL,
    status_cd   VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (key_id, scope_code)
);

COMMENT ON TABLE open_api_key_scope IS 'Key接口范围，逐项保存多值关系';

CREATE TABLE open_api_key_bundle
(
    key_id      VARCHAR(240) NOT NULL,
    bundle_id   VARCHAR(240) NOT NULL,
    ordinal     INTEGER      NOT NULL,
    status_cd   VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (key_id, bundle_id)
);

COMMENT ON TABLE open_api_key_bundle IS 'Key资源包绑定，逐项保存多值关系';
CREATE INDEX open_api_key_org_idx ON open_api_key (owner_org_id);
CREATE INDEX open_api_key_bundle_reverse_idx ON open_api_key_bundle (bundle_id, key_id);
CREATE INDEX open_api_request_key_time_idx ON open_api_request (api_key_id, requested_at, id);
CREATE INDEX open_api_request_request_idx ON open_api_request (request_id);
CREATE INDEX open_api_request_status_idx ON open_api_request (http_status, requested_at);

-- ===== 002 create/40-runtime.sql =====
-- 运行关系模型：PostgreSQL 9.2.4；外键在 constraints 阶段建立。
CREATE TABLE chat_session
(
    id                 VARCHAR(240) NOT NULL,
    owner_principal_id VARCHAR(240) NOT NULL,
    entry_resource_id  VARCHAR(240),
    title              TEXT         NOT NULL,
    opened_at TIMESTAMPTZ,
    row_version        BIGINT       NOT NULL DEFAULT 1,
    status_cd          VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT chat_session_status_ck CHECK (status_cd IN ('VALID', 'DELETED')),
    PRIMARY KEY (id)
);
COMMENT ON TABLE chat_session IS 'Session：结构化领域实体及关系';
CREATE TABLE runtime_run
(
    id                 VARCHAR(240) NOT NULL,
    session_id         VARCHAR(240) NOT NULL,
    owner_principal_id VARCHAR(240) NOT NULL,
    entry_resource_id  VARCHAR(240) NOT NULL,
    api_key_id         VARCHAR(240),
    request_id         VARCHAR(240),
    client_request_id  TEXT,
    execution_mode     VARCHAR(80)  NOT NULL,
    run_status         VARCHAR(80)  NOT NULL,
    last_sequence      BIGINT       NOT NULL,
    cancel_requested   BOOLEAN      NOT NULL,
    input_text         TEXT         NOT NULL,
    result_data        TEXT         NOT NULL,
    accepted_at TIMESTAMPTZ NOT NULL,
    started_at TIMESTAMPTZ,
    finished_at TIMESTAMPTZ,
    error_code         VARCHAR(80),
    business_updated_at TIMESTAMPTZ,
    row_version        BIGINT       NOT NULL DEFAULT 1,
    status_cd          VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT runtime_run_status_ck CHECK (status_cd IN ('VALID', 'DELETED')),
    PRIMARY KEY (id)
);
COMMENT ON TABLE runtime_run IS 'Run：结构化领域实体及关系';
CREATE TABLE chat_message
(
    id                 VARCHAR(240) NOT NULL,
    owner_principal_id VARCHAR(240) NOT NULL,
    session_id         VARCHAR(240) NOT NULL,
    run_id             VARCHAR(240),
    role               VARCHAR(80)  NOT NULL,
    content            TEXT         NOT NULL,
    sent_at TIMESTAMPTZ NOT NULL,
    row_version        BIGINT       NOT NULL DEFAULT 1,
    status_cd          VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT chat_message_status_ck CHECK (status_cd IN ('VALID', 'DELETED')),
    PRIMARY KEY (id)
);
COMMENT ON TABLE chat_message IS 'Message：结构化领域实体及关系';
CREATE TABLE runtime_event
(
    id                 VARCHAR(240) NOT NULL,
    owner_principal_id VARCHAR(240) NOT NULL,
    run_id             VARCHAR(240) NOT NULL,
    session_id         VARCHAR(240) NOT NULL,
    sequence           BIGINT       NOT NULL,
    event_type         VARCHAR(80)  NOT NULL,
    node_id            VARCHAR(240),
    resource_id        VARCHAR(240),
    occurred_at TIMESTAMPTZ NOT NULL,
    event_data         TEXT         NOT NULL,
    row_version        BIGINT       NOT NULL DEFAULT 1,
    status_cd          VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT runtime_event_status_ck CHECK (status_cd IN ('VALID', 'DELETED')),
    PRIMARY KEY (id)
);
COMMENT ON TABLE runtime_event IS 'Event：结构化领域实体及关系';
CREATE TABLE runtime_interaction
(
    id                  VARCHAR(240) NOT NULL,
    owner_principal_id  VARCHAR(240) NOT NULL,
    run_id              VARCHAR(240) NOT NULL,
    node_id             VARCHAR(240) NOT NULL,
    interaction_status  VARCHAR(80)  NOT NULL,
    prompt_text         TEXT,
    -- 人工输入字段定义，使用 JSON 文本保留字段数组及显式 null。
    input_fields        TEXT,
    input_schema        TEXT,
    form_schema         TEXT,
    result_schema       TEXT,
    timeout_seconds     BIGINT,
    expires_at TIMESTAMPTZ,
    response_data       TEXT,
    response_request_id TEXT,
    responded_at TIMESTAMPTZ,
    requested_at TIMESTAMPTZ,
    row_version         BIGINT       NOT NULL DEFAULT 1,
    status_cd           VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT runtime_interaction_status_ck CHECK (status_cd IN ('VALID', 'DELETED')),
    PRIMARY KEY (id)
);
COMMENT ON TABLE runtime_interaction IS 'Interaction：结构化领域实体及关系';
CREATE TABLE native_agent_state
(
    id                    VARCHAR(240) NOT NULL,
    principal_ref         TEXT,
    -- 单独记录 userId presence，SQL NULL 不再混同匿名 null 与源字段缺失。
    principal_ref_present BOOLEAN      NOT NULL,
    session_namespace     TEXT         NOT NULL,
    state_key             TEXT         NOT NULL,
    state_version         BIGINT,
    serialization_version INTEGER,
    value_kind            VARCHAR(80)  NOT NULL,
    state_json            TEXT,
    native_deleted        BOOLEAN      NOT NULL,
    row_version           BIGINT       NOT NULL DEFAULT 1,
    status_cd             VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT native_agent_state_status_ck CHECK (status_cd IN ('VALID', 'DELETED')),
    PRIMARY KEY (id)
);
COMMENT ON TABLE native_agent_state IS 'AgentState：结构化领域实体及关系';
CREATE TABLE native_store_entry
(
    id                    VARCHAR(240) NOT NULL,
    namespace_json        TEXT         NOT NULL,
    namespace_hash        CHAR(64)     NOT NULL,
    item_key              TEXT         NOT NULL,
    store_version         BIGINT,
    serialization_version INTEGER,
    value_json            TEXT,
    native_deleted        BOOLEAN      NOT NULL,
    row_version           BIGINT       NOT NULL DEFAULT 1,
    status_cd             VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT native_store_entry_status_ck CHECK (status_cd IN ('VALID', 'DELETED')),
    PRIMARY KEY (id)
);
COMMENT ON TABLE native_store_entry IS 'NativeFile：结构化领域实体及关系';
CREATE TABLE runtime_run_attachment
(
    run_id      VARCHAR(240) NOT NULL,
    file_id     VARCHAR(240) NOT NULL,
    ordinal     INTEGER      NOT NULL,
    row_version BIGINT       NOT NULL DEFAULT 1,
    status_cd   VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT runtime_run_attachment_status_ck CHECK (status_cd IN ('VALID', 'DELETED')),
    PRIMARY KEY (run_id, file_id)
);
COMMENT ON TABLE runtime_run_attachment IS 'RunAttachment：结构化领域实体及关系';
CREATE TABLE runtime_run_resource
(
    run_id      VARCHAR(240) NOT NULL,
    resource_id VARCHAR(240) NOT NULL,
    revision_id VARCHAR(240) NOT NULL,
    is_entry    BOOLEAN      NOT NULL,
    row_version BIGINT       NOT NULL DEFAULT 1,
    status_cd   VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT runtime_run_resource_status_ck CHECK (status_cd IN ('VALID', 'DELETED')),
    PRIMARY KEY (run_id, resource_id)
);
COMMENT ON TABLE runtime_run_resource IS 'RunResource：结构化领域实体及关系';
CREATE TABLE runtime_node_run
(
    run_id               VARCHAR(240) NOT NULL,
    node_id              VARCHAR(240) NOT NULL,
    workflow_revision_id VARCHAR(240) NOT NULL,
    node_type            VARCHAR(80)  NOT NULL,
    node_status          VARCHAR(80)  NOT NULL,
    input_data           TEXT,
    output_data          TEXT,
    started_at TIMESTAMPTZ,
    finished_at TIMESTAMPTZ,
    error_code           VARCHAR(80),
    error_type           TEXT,
    row_version          BIGINT       NOT NULL DEFAULT 1,
    status_cd            VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT runtime_node_run_status_ck CHECK (status_cd IN ('VALID', 'DELETED')),
    PRIMARY KEY (run_id, node_id)
);
COMMENT ON TABLE runtime_node_run IS 'NodeRun：结构化领域实体及关系';
CREATE TABLE native_agent_state_item
(
    state_id    VARCHAR(240) NOT NULL,
    ordinal     INTEGER      NOT NULL,
    item_json   TEXT         NOT NULL,
    row_version BIGINT       NOT NULL DEFAULT 1,
    status_cd   VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT native_agent_state_item_status_ck CHECK (status_cd IN ('VALID', 'DELETED')),
    PRIMARY KEY (state_id, ordinal)
);
COMMENT ON TABLE native_agent_state_item IS 'AgentStateItem：结构化领域实体及关系';

-- ===== 002 create/45-automation.sql =====
-- 运行关系模型：PostgreSQL 9.2.4；外键在 constraints 阶段建立。
CREATE TABLE auto_schedule
(
    id                 VARCHAR(240) NOT NULL,
    owner_principal_id VARCHAR(240) NOT NULL,
    entry_resource_id  VARCHAR(240) NOT NULL,
    name               TEXT,
    trigger_kind       VARCHAR(80)  NOT NULL,
    at_time TIMESTAMPTZ,
    at_input           TEXT,
    interval_seconds   BIGINT,
    cron_expression    TEXT,
    time_zone          TEXT         NOT NULL,
    parameters         TEXT         NOT NULL,
    misfire_policy     VARCHAR(80)  NOT NULL,
    overlap_policy     VARCHAR(80)  NOT NULL,
    max_queued         INTEGER,
    enabled            BOOLEAN      NOT NULL,
    next_at TIMESTAMPTZ,
    last_scheduled_at TIMESTAMPTZ,
    published_version  BIGINT,
    scheduled_created_at TIMESTAMPTZ,
    business_updated_at TIMESTAMPTZ,
    row_version        BIGINT       NOT NULL DEFAULT 1,
    status_cd          VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT auto_schedule_status_ck CHECK (status_cd IN ('VALID', 'DELETED')),
    PRIMARY KEY (id)
);
COMMENT ON TABLE auto_schedule IS 'Schedule：结构化领域实体及关系';
CREATE TABLE auto_trigger
(
    id                 VARCHAR(240) NOT NULL,
    owner_principal_id VARCHAR(240) NOT NULL,
    schedule_id        VARCHAR(240) NOT NULL,
    entry_resource_id  VARCHAR(240) NOT NULL,
    scheduled_at TIMESTAMPTZ NOT NULL,
    manual             BOOLEAN      NOT NULL,
    trigger_status     VARCHAR(80)  NOT NULL,
    reason             TEXT,
    parameters         TEXT         NOT NULL,
    run_id             VARCHAR(240),
    triggered_created_at TIMESTAMPTZ,
    business_updated_at TIMESTAMPTZ,
    row_version        BIGINT       NOT NULL DEFAULT 1,
    status_cd          VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT auto_trigger_status_ck CHECK (status_cd IN ('VALID', 'DELETED')),
    PRIMARY KEY (id)
);
COMMENT ON TABLE auto_trigger IS 'ScheduleTrigger：结构化领域实体及关系';
CREATE TABLE user_notification
(
    id                     VARCHAR(240) NOT NULL,
    recipient_principal_id VARCHAR(240) NOT NULL,
    run_id                 VARCHAR(240),
    execution_ref          TEXT,
    title                  TEXT         NOT NULL,
    content                TEXT         NOT NULL,
    is_read                BOOLEAN      NOT NULL,
    quota_id               VARCHAR(240),
    period_key             TEXT,
    notified_at TIMESTAMPTZ,
    row_version            BIGINT       NOT NULL DEFAULT 1,
    status_cd              VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT user_notification_status_ck CHECK (status_cd IN ('VALID', 'DELETED')),
    PRIMARY KEY (id)
);
COMMENT ON TABLE user_notification IS 'Notification：结构化领域实体及关系';
CREATE TABLE auto_schedule_resource
(
    schedule_id VARCHAR(240) NOT NULL,
    resource_id VARCHAR(240) NOT NULL,
    revision_id VARCHAR(240) NOT NULL,
    row_version BIGINT       NOT NULL DEFAULT 1,
    status_cd   VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT auto_schedule_resource_status_ck CHECK (status_cd IN ('VALID', 'DELETED')),
    PRIMARY KEY (schedule_id, resource_id)
);
COMMENT ON TABLE auto_schedule_resource IS 'ScheduleResource：结构化领域实体及关系';
CREATE TABLE auto_trigger_resource
(
    trigger_id  VARCHAR(240) NOT NULL,
    resource_id VARCHAR(240) NOT NULL,
    revision_id VARCHAR(240) NOT NULL,
    row_version BIGINT       NOT NULL DEFAULT 1,
    status_cd   VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT auto_trigger_resource_status_ck CHECK (status_cd IN ('VALID', 'DELETED')),
    PRIMARY KEY (trigger_id, resource_id)
);
COMMENT ON TABLE auto_trigger_resource IS 'TriggerResource：结构化领域实体及关系';

-- ===== 002 create/50-files.sql =====
-- 文件对象、写入恢复任务与个人虚拟目录；PostgreSQL 9.2.4。
CREATE TABLE file_object
(
    id                        VARCHAR(240) NOT NULL,
    row_version               BIGINT       NOT NULL DEFAULT 1,
    status_cd                 VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    owner_principal_id        VARCHAR(240) NOT NULL,
    run_id                    VARCHAR(240),
    execution_ref             TEXT,
    name                      TEXT         NOT NULL,
    size_bytes                BIGINT       NOT NULL,
    mime_type                 TEXT         NOT NULL,
    sha256                    CHAR(64)     NOT NULL,
    category                  VARCHAR(80)  NOT NULL,
    storage_backend           VARCHAR(80)  NOT NULL,
    endpoint                  TEXT,
    region                    TEXT,
    bucket                    TEXT,
    object_key                TEXT         NOT NULL,
    path_style                BOOLEAN,
    access_key_credential_ref TEXT,
    secret_key_credential_ref TEXT,
    file_created_at_iso       TEXT,
    CONSTRAINT file_object_pk PRIMARY KEY (id),
    CONSTRAINT file_object_status_cd_ck CHECK (status_cd IN ('VALID', 'DELETED'))
);
COMMENT ON TABLE file_object IS '冻结地址与双凭证引用的文件元数据';
CREATE TABLE file_write_job
(
    id                        VARCHAR(240) NOT NULL,
    row_version               BIGINT       NOT NULL DEFAULT 1,
    status_cd                 VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    file_id                   VARCHAR(240),
    target_file_id            VARCHAR(240) NOT NULL,
    owner_principal_id        VARCHAR(240) NOT NULL,
    run_id                    VARCHAR(240),
    execution_ref             TEXT,
    file_name                 TEXT         NOT NULL,
    mime_type                 TEXT         NOT NULL,
    file_category             VARCHAR(80)  NOT NULL,
    file_created_at TIMESTAMPTZ NOT NULL,
    relative_upload_path      TEXT,
    job_status                VARCHAR(80)  NOT NULL,
    stage                     VARCHAR(80),
    attempts                  INTEGER,
    expected_sha256           CHAR(64)     NOT NULL,
    expected_size             BIGINT       NOT NULL,
    storage_backend           VARCHAR(80)  NOT NULL,
    endpoint                  TEXT,
    region                    TEXT,
    bucket                    TEXT,
    object_key                TEXT         NOT NULL,
    path_style                BOOLEAN,
    access_key_credential_ref TEXT,
    secret_key_credential_ref TEXT,
    error_code                VARCHAR(80),
    error_message             TEXT,
    file_created_at_iso       TEXT,
    state_updated_at_iso      TEXT,
    CONSTRAINT file_write_job_pk PRIMARY KEY (id),
    CONSTRAINT file_write_job_status_cd_ck CHECK (status_cd IN ('VALID', 'DELETED'))
);
COMMENT ON TABLE file_write_job IS '无文件行时也可完整恢复的写入任务';
CREATE TABLE file_folder
(
    id                 VARCHAR(240) NOT NULL,
    row_version        BIGINT       NOT NULL DEFAULT 1,
    status_cd          VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    owner_principal_id VARCHAR(240) NOT NULL,
    parent_folder_id   VARCHAR(240),
    name               TEXT         NOT NULL,
    CONSTRAINT file_folder_pk PRIMARY KEY (id),
    CONSTRAINT file_folder_status_cd_ck CHECK (status_cd IN ('VALID', 'DELETED'))
);
COMMENT ON TABLE file_folder IS '按主体隔离的虚拟目录树';
CREATE TABLE file_personal_entry
(
    id                       VARCHAR(240) NOT NULL,
    row_version              BIGINT       NOT NULL DEFAULT 1,
    status_cd                VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    file_id                  VARCHAR(240) NOT NULL,
    owner_principal_id       VARCHAR(240) NOT NULL,
    folder_id                VARCHAR(240),
    display_name             TEXT         NOT NULL,
    placement_lifecycle      TEXT,
    placement_updated_at_iso TEXT,
    CONSTRAINT file_personal_entry_pk PRIMARY KEY (id),
    CONSTRAINT file_personal_entry_status_cd_ck CHECK (status_cd IN ('VALID', 'DELETED'))
);
COMMENT ON TABLE file_personal_entry IS '文件个人入口及显示名称';

COMMENT ON COLUMN file_object.file_created_at_iso IS '文件原始创建ISO时间，独立于行created_at';

COMMENT ON COLUMN file_write_job.file_created_at_iso IS '待提交文件的原始创建ISO时间，不受数据库时间精度影响';
COMMENT ON COLUMN file_write_job.state_updated_at_iso IS '写入任务原始状态更新时间，未更新时可为空';

COMMENT ON COLUMN file_personal_entry.placement_updated_at_iso IS '个人入口业务更新时间，独立于行updated_at';
COMMENT ON COLUMN file_personal_entry.placement_lifecycle IS '原始入口业务生命周期，独立于status_cd逻辑删除状态';

-- ===== 002 create/55-knowledge.sql =====
-- 知识文档、来源版本、索引代次、切片和可恢复任务。 PostgreSQL 9.2.4。

CREATE TABLE kb_document
(
    id                               VARCHAR(240) PRIMARY KEY,
    knowledge_resource_id            VARCHAR(240) NOT NULL,
    owner_principal_id               VARCHAR(240),
    name                             TEXT,
    source_version                   BIGINT       NOT NULL,
    document_status                  VARCHAR(80)  NOT NULL,
    active_generation_id             VARCHAR(240),
    latest_job_id                    VARCHAR(240),
    error_code                       VARCHAR(80),
    error_message                    TEXT,
    source_created_at TIMESTAMPTZ,
    current_index_active             BOOLEAN      NOT NULL DEFAULT FALSE,
    document_embedding_model_id      VARCHAR(240),
    document_chunk_count             INTEGER,
    previous_index_fields            BIGINT,
    previous_id                      VARCHAR(240),
    previous_resource_id             VARCHAR(240),
    previous_file_id                 VARCHAR(240),
    previous_name                    TEXT,
    previous_source_version          BIGINT,
    previous_status                  VARCHAR(80),
    previous_job_id                  VARCHAR(240),
    previous_collection              TEXT,
    previous_embedding_model_id      VARCHAR(240),
    previous_chunk_count             INTEGER,
    previous_error_code              VARCHAR(80),
    previous_error_message           TEXT,
    previous_created_at              TEXT,
    previous_active_generation       VARCHAR(240),
    previous_embedding_model_version BIGINT,
    previous_vector_endpoint         TEXT,
    previous_vector_credential_ref   TEXT,
    previous_chunk_size              INTEGER,
    previous_chunk_overlap           INTEGER,
    previous_ocr_model_id            VARCHAR(240),
    source_created_at_text           TEXT,
    document_index_settings_present  BOOLEAN      NOT NULL DEFAULT FALSE,
    status_cd                        VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    row_version                      BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CHECK (status_cd IN ('VALID', 'DELETED'))
);
COMMENT ON TABLE kb_document IS 'Document领域实体及原记录版本、时间、逻辑墓碑';
COMMENT ON COLUMN kb_document.previous_index_fields IS 'previousIndex固定字段存在位图；业务值分列保存，不存整快照JSON';
COMMENT ON COLUMN kb_document.previous_created_at IS 'checkpoint原始时间文本，保留旧投影的精度和格式';

CREATE TABLE kb_document_version
(
    id                            VARCHAR(240) PRIMARY KEY,
    document_id                   VARCHAR(240) NOT NULL,
    knowledge_resource_id         VARCHAR(240) NOT NULL,
    owner_principal_id            VARCHAR(240),
    source_version                BIGINT       NOT NULL,
    file_id                       VARCHAR(240) NOT NULL,
    name                          TEXT,
    source_status                 VARCHAR(80),
    source_job_id                 VARCHAR(240),
    source_collection             TEXT,
    source_embedding_model_id     VARCHAR(240),
    source_chunk_count            INTEGER,
    source_error_code             VARCHAR(80),
    source_error_message          TEXT,
    source_created_at TIMESTAMPTZ,
    source_generation_id          VARCHAR(240),
    source_created_at_text        TEXT,
    source_index_settings_present BOOLEAN      NOT NULL DEFAULT FALSE,
    status_cd                     VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    row_version                   BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CHECK (status_cd IN ('VALID', 'DELETED'))
);
COMMENT ON TABLE kb_document_version IS 'DocumentVersion领域实体及原记录版本、时间、逻辑墓碑';

CREATE TABLE kb_index_generation
(
    id                      VARCHAR(240) PRIMARY KEY,
    document_id             VARCHAR(240) NOT NULL,
    source_version          BIGINT       NOT NULL,
    job_id                  VARCHAR(240),
    collection_name         TEXT,
    generation_status       VARCHAR(80)  NOT NULL,
    embedding_model_id      VARCHAR(240),
    embedding_revision_id   VARCHAR(240),
    embedding_model_version BIGINT,
    vector_dimension        INTEGER,
    vector_endpoint         TEXT,
    vector_credential_ref   TEXT,
    chunk_size              INTEGER,
    chunk_overlap           INTEGER,
    parser_options_json     TEXT,
    chunk_count             INTEGER      NOT NULL DEFAULT 0,
    activated_at TIMESTAMPTZ,
    original_generation_id  VARCHAR(240),
    status_cd               VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    row_version             BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CHECK (status_cd IN ('VALID', 'DELETED'))
);
COMMENT ON TABLE kb_index_generation IS 'Generation领域实体及原记录版本、时间、逻辑墓碑';

CREATE TABLE kb_chunk
(
    id                    VARCHAR(240) PRIMARY KEY,
    knowledge_resource_id VARCHAR(240) NOT NULL,
    owner_principal_id    VARCHAR(240),
    document_id           VARCHAR(240) NOT NULL,
    document_version      BIGINT       NOT NULL,
    generation_id         VARCHAR(240) NOT NULL,
    file_id               VARCHAR(240) NOT NULL,
    ordinal               INTEGER      NOT NULL,
    page_number           INTEGER,
    source_location       TEXT,
    content               TEXT,
    status_cd             VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    row_version           BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CHECK (status_cd IN ('VALID', 'DELETED'))
);
COMMENT ON TABLE kb_chunk IS 'Chunk领域实体及原记录版本、时间、逻辑墓碑';

CREATE TABLE kb_job
(
    id                     VARCHAR(240) PRIMARY KEY,
    knowledge_resource_id  VARCHAR(240),
    document_id            VARCHAR(240),
    source_document_id     VARCHAR(240),
    source_file_id         VARCHAR(240),
    owner_principal_id     VARCHAR(240),
    operation              VARCHAR(80) NOT NULL,
    job_status             VARCHAR(80) NOT NULL,
    stage                  VARCHAR(80),
    attempts               INTEGER     NOT NULL DEFAULT 0,
    generation_id          VARCHAR(240),
    cleanup_collection     TEXT,
    vector_endpoint        TEXT,
    vector_credential_ref  TEXT,
    embedding_revision_id  VARCHAR(240),
    error_code             VARCHAR(80),
    error_message          TEXT,
    updated_stage_at TIMESTAMPTZ,
    source_created_at TIMESTAMPTZ,
    operation_options_json TEXT,
    source_created_at_text TEXT,
    source_updated_at_text TEXT,
    status_cd              VARCHAR(12) NOT NULL DEFAULT 'VALID',
    row_version            BIGINT      NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CHECK (status_cd IN ('VALID', 'DELETED'))
);
COMMENT ON TABLE kb_job IS 'Job领域实体及原记录版本、时间、逻辑墓碑';

-- ===== 002 create/60-graph.sql =====
-- 图谱来源、固定快照、实体关系及各自版本和来源关联。 PostgreSQL 9.2.4。

CREATE TABLE graph_source
(
    id                    VARCHAR(240) PRIMARY KEY,
    graph_resource_id     VARCHAR(240) NOT NULL,
    owner_principal_id    VARCHAR(240),
    source_kind           VARCHAR(80)  NOT NULL,
    origin_id             VARCHAR(240) NOT NULL,
    document_id           VARCHAR(240),
    origin_resource_id    VARCHAR(240),
    content_text          TEXT,
    content_hash          VARCHAR(64),
    source_version        BIGINT,
    source_created_at TIMESTAMPTZ,
    source_created_at_iso TEXT,
    status_cd             VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    row_version           BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CHECK (status_cd IN ('VALID', 'DELETED'))
);
COMMENT ON TABLE graph_source IS 'Source领域实体及原记录版本、时间、逻辑墓碑';
COMMENT ON COLUMN graph_source.source_created_at_iso IS '业务创建时间原String，保留纳秒和时区表达；缺失不补造';

CREATE TABLE graph_source_snapshot
(
    id                     VARCHAR(240) PRIMARY KEY,
    document_id            VARCHAR(240),
    source_id              VARCHAR(240) NOT NULL,
    graph_resource_id      VARCHAR(240) NOT NULL,
    source_version         BIGINT,
    file_id                VARCHAR(240),
    generation_id          VARCHAR(240),
    original_generation_id VARCHAR(240),
    content_hash           VARCHAR(64),
    snapshot_state         VARCHAR(80)  NOT NULL,
    status_cd              VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    row_version            BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CHECK (status_cd IN ('VALID', 'DELETED'))
);
COMMENT ON TABLE graph_source_snapshot IS 'Snapshot领域实体及原记录版本、时间、逻辑墓碑';

CREATE TABLE graph_extraction
(
    id                       VARCHAR(240) PRIMARY KEY,
    graph_resource_id        VARCHAR(240) NOT NULL,
    owner_principal_id       VARCHAR(240),
    extraction_status        VARCHAR(80)  NOT NULL,
    model_resource_id        VARCHAR(240),
    model_revision_id        VARCHAR(240),
    model_version            BIGINT,
    execution_ref            TEXT,
    source_hash              VARCHAR(64),
    started_at TIMESTAMPTZ,
    completed_at TIMESTAMPTZ,
    error_code               VARCHAR(80),
    error_message            TEXT,
    legacy_failure_shape     BOOLEAN      NOT NULL DEFAULT FALSE,
    projection_fields        BIGINT       NOT NULL DEFAULT 0,
    source_created_at_text   TEXT,
    source_completed_at_text TEXT,
    status_cd                VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    row_version              BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CHECK (status_cd IN ('VALID', 'DELETED'))
);
COMMENT ON TABLE graph_extraction IS 'Extraction领域实体及原记录版本、时间、逻辑墓碑';

CREATE TABLE graph_entity
(
    id                 VARCHAR(240) PRIMARY KEY,
    graph_resource_id  VARCHAR(240) NOT NULL,
    owner_principal_id VARCHAR(240),
    name               TEXT,
    entity_type        VARCHAR(80),
    properties_json    TEXT,
    extraction_id      VARCHAR(240),
    entity_version     BIGINT       NOT NULL,
    status_cd          VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    row_version        BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CHECK (status_cd IN ('VALID', 'DELETED'))
);
COMMENT ON TABLE graph_entity IS 'Entity领域实体及原记录版本、时间、逻辑墓碑';

CREATE TABLE graph_entity_version
(
    id                 VARCHAR(240) PRIMARY KEY,
    entity_id          VARCHAR(240) NOT NULL,
    graph_resource_id  VARCHAR(240) NOT NULL,
    owner_principal_id VARCHAR(240),
    version_no         BIGINT       NOT NULL,
    name               TEXT,
    entity_type        VARCHAR(80),
    properties_json    TEXT,
    extraction_id      VARCHAR(240),
    archived           BOOLEAN      NOT NULL DEFAULT FALSE,
    status_cd          VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    row_version        BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CHECK (status_cd IN ('VALID', 'DELETED'))
);
COMMENT ON TABLE graph_entity_version IS 'EntityVersion领域实体及原记录版本、时间、逻辑墓碑';

CREATE TABLE graph_relation
(
    id                 VARCHAR(240) PRIMARY KEY,
    graph_resource_id  VARCHAR(240) NOT NULL,
    owner_principal_id VARCHAR(240),
    from_entity_id     VARCHAR(240) NOT NULL,
    to_entity_id       VARCHAR(240) NOT NULL,
    name               TEXT,
    relation_type      VARCHAR(80),
    properties_json    TEXT,
    extraction_id      VARCHAR(240),
    relation_version   BIGINT       NOT NULL,
    status_cd          VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    row_version        BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CHECK (status_cd IN ('VALID', 'DELETED'))
);
COMMENT ON TABLE graph_relation IS 'Relation领域实体及原记录版本、时间、逻辑墓碑';

CREATE TABLE graph_relation_version
(
    id                 VARCHAR(240) PRIMARY KEY,
    relation_id        VARCHAR(240) NOT NULL,
    graph_resource_id  VARCHAR(240) NOT NULL,
    owner_principal_id VARCHAR(240),
    version_no         BIGINT       NOT NULL,
    from_entity_id     VARCHAR(240) NOT NULL,
    to_entity_id       VARCHAR(240) NOT NULL,
    name               TEXT,
    relation_type      VARCHAR(80),
    properties_json    TEXT,
    extraction_id      VARCHAR(240),
    archived           BOOLEAN      NOT NULL DEFAULT FALSE,
    status_cd          VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    row_version        BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CHECK (status_cd IN ('VALID', 'DELETED'))
);
COMMENT ON TABLE graph_relation_version IS 'RelationVersion领域实体及原记录版本、时间、逻辑墓碑';

CREATE TABLE graph_entity_source
(
    id                 VARCHAR(240) PRIMARY KEY,
    entity_id          VARCHAR(240) NOT NULL,
    entity_version     BIGINT       NOT NULL,
    source_snapshot_id VARCHAR(240) NOT NULL,
    graph_resource_id  VARCHAR(240) NOT NULL,
    ordinal            INTEGER      NOT NULL,
    status_cd          VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    row_version        BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CHECK (status_cd IN ('VALID', 'DELETED'))
);
COMMENT ON TABLE graph_entity_source IS 'EntitySource领域实体及原记录版本、时间、逻辑墓碑';

CREATE TABLE graph_relation_source
(
    id                 VARCHAR(240) PRIMARY KEY,
    relation_id        VARCHAR(240) NOT NULL,
    relation_version   BIGINT       NOT NULL,
    source_snapshot_id VARCHAR(240) NOT NULL,
    graph_resource_id  VARCHAR(240) NOT NULL,
    ordinal            INTEGER      NOT NULL,
    status_cd          VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    row_version        BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CHECK (status_cd IN ('VALID', 'DELETED'))
);
COMMENT ON TABLE graph_relation_source IS 'RelationSource领域实体及原记录版本、时间、逻辑墓碑';

CREATE TABLE graph_extraction_source
(
    id                 VARCHAR(240) PRIMARY KEY,
    extraction_id      VARCHAR(240) NOT NULL,
    source_snapshot_id VARCHAR(240) NOT NULL,
    graph_resource_id  VARCHAR(240) NOT NULL,
    ordinal            INTEGER      NOT NULL,
    status_cd          VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    row_version        BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CHECK (status_cd IN ('VALID', 'DELETED'))
);
COMMENT ON TABLE graph_extraction_source IS 'ExtractionSource领域实体及原记录版本、时间、逻辑墓碑';

-- ===== 002 create/65-memory.sql =====
-- 个人记忆、标签、审计与向量补偿；PostgreSQL 9.2.4。
CREATE TABLE personal_memory
(
    id                      VARCHAR(240) NOT NULL,
    row_version             BIGINT       NOT NULL DEFAULT 1,
    status_cd               VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    owner_principal_id      VARCHAR(240) NOT NULL,
    content                 TEXT         NOT NULL,
    content_hash            CHAR(64)     NOT NULL,
    content_revision_token  TEXT         NOT NULL,
    content_updated_at TIMESTAMPTZ NOT NULL,
    memory_status           VARCHAR(80)  NOT NULL,
    index_status            VARCHAR(80),
    vector_collection       TEXT,
    vector_dimension        INTEGER,
    embedding_model_id      VARCHAR(240),
    embedding_revision_id   VARCHAR(240),
    embedding_model_version BIGINT,
    vector_endpoint         TEXT,
    vector_credential_ref   TEXT,
    memory_created_at_iso   TEXT,
    memory_updated_at_iso   TEXT,
    content_updated_at_iso  TEXT,
    CONSTRAINT personal_memory_pk PRIMARY KEY (id),
    CONSTRAINT personal_memory_status_cd_ck CHECK (status_cd IN ('VALID', 'DELETED'))
);
COMMENT ON TABLE personal_memory IS '个人显式记忆与独立内容修订';
CREATE TABLE memory_audit
(
    id                 VARCHAR(240) NOT NULL,
    row_version        BIGINT       NOT NULL DEFAULT 1,
    status_cd          VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    memory_id          VARCHAR(240),
    source_memory_id   VARCHAR(240) NOT NULL,
    owner_principal_id VARCHAR(240) NOT NULL,
    action_code        VARCHAR(80)  NOT NULL,
    content_hash       CHAR(64),
    occurred_at TIMESTAMPTZ NOT NULL,
    occurred_at_iso    TEXT,
    CONSTRAINT memory_audit_pk PRIMARY KEY (id),
    CONSTRAINT memory_audit_status_cd_ck CHECK (status_cd IN ('VALID', 'DELETED'))
);
COMMENT ON TABLE memory_audit IS '仅存动作及摘要的记忆审计';
CREATE TABLE memory_vector_job
(
    id                              VARCHAR(240) NOT NULL,
    row_version                     BIGINT       NOT NULL DEFAULT 1,
    status_cd                       VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    memory_id                       VARCHAR(240),
    source_memory_id                VARCHAR(240) NOT NULL,
    owner_principal_id              VARCHAR(240),
    operation                       VARCHAR(80)  NOT NULL,
    job_status                      VARCHAR(80)  NOT NULL,
    attempts                        INTEGER      NOT NULL,
    next_attempt_at TIMESTAMPTZ,
    vector_collection               TEXT,
    vector_endpoint                 TEXT,
    vector_credential_ref           TEXT,
    embedding_model_id              VARCHAR(240),
    embedding_revision_id           VARCHAR(240),
    embedding_model_version         BIGINT,
    vector_dimension                INTEGER,
    expected_content_hash           CHAR(64),
    expected_content_revision_token TEXT,
    error_code                      VARCHAR(80),
    error_message                   TEXT,
    job_created_at_iso              TEXT,
    state_updated_at_iso            TEXT,
    next_attempt_at_iso             TEXT,
    CONSTRAINT memory_vector_job_pk PRIMARY KEY (id),
    CONSTRAINT memory_vector_job_status_cd_ck CHECK (status_cd IN ('VALID', 'DELETED'))
);
COMMENT ON TABLE memory_vector_job IS '冻结向量落点与期望内容修订的补偿任务';

CREATE TABLE memory_tag
(
    memory_id   VARCHAR(240) NOT NULL,
    tag         TEXT         NOT NULL,
    ordinal     INTEGER      NOT NULL DEFAULT 0,
    status_cd   VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    row_version BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT memory_tag_pk PRIMARY KEY (memory_id, ordinal),
    CONSTRAINT memory_tag_status_cd_ck CHECK (status_cd IN ('VALID', 'DELETED'))
);
COMMENT ON TABLE memory_tag IS '记忆标签；显式遗忘时擦除所有标签正文';
COMMENT ON COLUMN memory_tag.ordinal IS '原始标签数组位置；作为关系键保留顺序与重复标签';

COMMENT ON COLUMN personal_memory.memory_created_at_iso IS '记忆原始创建ISO时间，独立于行created_at';
COMMENT ON COLUMN personal_memory.memory_updated_at_iso IS '记忆接口原始更新时间，不从内容token或行时间推导';
COMMENT ON COLUMN personal_memory.content_updated_at_iso IS '内容时间原始ISO值；content_updated_at仅用于查询';

COMMENT ON COLUMN memory_audit.occurred_at_iso IS '原始审计发生ISO时间；occurred_at仅用于查询';

COMMENT ON COLUMN memory_vector_job.job_created_at_iso IS '向量任务业务创建ISO时间，独立于行created_at';
COMMENT ON COLUMN memory_vector_job.state_updated_at_iso IS '向量任务业务状态更新时间，独立于行updated_at';
COMMENT ON COLUMN memory_vector_job.next_attempt_at_iso IS '来源以ISO表达退避时间时保留原值，数值毫秒仍由next_attempt_at表达';

-- ===== 002 create/70-metering.sql =====
-- 运行关系模型：PostgreSQL 9.2.4；外键在 constraints 阶段建立。
CREATE TABLE meter_model_call
(
    id                   VARCHAR(240) NOT NULL,
    call_id              VARCHAR(240) NOT NULL,
    principal_id         VARCHAR(240) NOT NULL,
    run_id               VARCHAR(240),
    execution_ref        TEXT,
    api_key_id           VARCHAR(240),
    request_id           VARCHAR(240),
    model_resource_id    VARCHAR(240) NOT NULL,
    model_revision_id    VARCHAR(240),
    model_version        BIGINT,
    model_name           TEXT         NOT NULL,
    provider_model       TEXT         NOT NULL,
    capability           VARCHAR(80)  NOT NULL,
    price_version        TEXT,
    accounting_status    VARCHAR(80)  NOT NULL,
    outcome              VARCHAR(80),
    started_at TIMESTAMPTZ NOT NULL,
    finished_at TIMESTAMPTZ,
    duration_ms          BIGINT,
    input_tokens         BIGINT,
    output_tokens        BIGINT,
    total_tokens         BIGINT,
    reserved_tokens      BIGINT       NOT NULL,
    input_upper_bound    BIGINT,
    output_upper_bound   BIGINT,
    token_bound_verified BOOLEAN      NOT NULL,
    token_enforcement    VARCHAR(80)  NOT NULL,
    raw_usage            TEXT,
    error_code           VARCHAR(80),
    row_version          BIGINT       NOT NULL DEFAULT 1,
    status_cd            VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT meter_model_call_status_ck CHECK (status_cd IN ('VALID', 'DELETED')),
    PRIMARY KEY (id)
);
COMMENT ON TABLE meter_model_call IS 'Usage：结构化领域实体及关系';
CREATE TABLE meter_quota_rule
(
    id                   VARCHAR(240) NOT NULL,
    created_by           VARCHAR(240),
    subject_type         VARCHAR(80)  NOT NULL,
    subject_principal_id VARCHAR(240),
    subject_org_id       VARCHAR(240),
    org_scope            VARCHAR(80)  NOT NULL,
    period_code          VARCHAR(80)  NOT NULL,
    model_resource_id    VARCHAR(240),
    capability           VARCHAR(80),
    max_calls            BIGINT,
    max_concurrent       BIGINT,
    max_tokens           BIGINT,
    enabled              BOOLEAN      NOT NULL,
    enforcement          VARCHAR(80)  NOT NULL,
    row_version          BIGINT       NOT NULL DEFAULT 1,
    status_cd            VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT meter_quota_rule_status_ck CHECK (status_cd IN ('VALID', 'DELETED')),
    PRIMARY KEY (id)
);
COMMENT ON TABLE meter_quota_rule IS 'Quota：结构化领域实体及关系';
CREATE TABLE meter_call_org
(
    call_id     VARCHAR(240) NOT NULL,
    org_id      VARCHAR(240) NOT NULL,
    ordinal     INTEGER      NOT NULL,
    row_version BIGINT       NOT NULL DEFAULT 1,
    status_cd   VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT meter_call_org_status_ck CHECK (status_cd IN ('VALID', 'DELETED')),
    PRIMARY KEY (call_id, org_id)
);
COMMENT ON TABLE meter_call_org IS 'CallOrg：结构化领域实体及关系';
CREATE TABLE meter_call_quota
(
    call_id     VARCHAR(240) NOT NULL,
    quota_id    VARCHAR(240) NOT NULL,
    row_version BIGINT       NOT NULL DEFAULT 1,
    status_cd   VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT meter_call_quota_status_ck CHECK (status_cd IN ('VALID', 'DELETED')),
    PRIMARY KEY (call_id, quota_id)
);
COMMENT ON TABLE meter_call_quota IS 'CallQuota：结构化领域实体及关系';

-- ===== 002 create/80-operations.sql =====
-- 治理域第一阶段：确定实体、组织事实和索引；外键在constraints阶段执行。

CREATE TABLE ops_audit_event
(
    id                  VARCHAR(240) PRIMARY KEY,
    actor_ref           TEXT        NOT NULL,
    run_id              VARCHAR(240),
    execution_ref       TEXT,
    resource_ref        TEXT,
    api_key_id          VARCHAR(240),
    request_id          VARCHAR(240),
    module              VARCHAR(80) NOT NULL,
    action_code         VARCHAR(80) NOT NULL,
    occurred_at TIMESTAMPTZ NOT NULL,
    duration_ms         BIGINT,
    error_code          VARCHAR(80),
    error_type          TEXT,
    tool_name           TEXT,
    details             TEXT        NOT NULL,
    body_field_mask     INTEGER     NOT NULL,
    chain_sequence      BIGINT,
    previous_hash       TEXT,
    event_hash          CHAR(64),
    hash_format_version INTEGER,
    hash_body_json      TEXT,
    status_cd           VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version         BIGINT      NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT ops_audit_chain_fields_ck CHECK (
        (chain_sequence IS NULL AND previous_hash IS NULL AND event_hash IS NULL AND hash_format_version IS NULL AND
         hash_body_json IS NULL)
            OR (chain_sequence IS NOT NULL AND previous_hash IS NOT NULL AND event_hash IS NOT NULL AND
                hash_format_version IS NOT NULL AND hash_body_json IS NOT NULL)
        )
);

COMMENT ON TABLE ops_audit_event IS '治理领域明确实体：Audit，保留原标识版本时间和墓碑';

COMMENT ON COLUMN ops_audit_event.actor_ref IS '治理字段：actorRef';

COMMENT ON COLUMN ops_audit_event.run_id IS '治理字段：runId';

COMMENT ON COLUMN ops_audit_event.execution_ref IS '治理字段：executionRef';

COMMENT ON COLUMN ops_audit_event.resource_ref IS '治理字段：resourceRef';

COMMENT ON COLUMN ops_audit_event.api_key_id IS '治理字段：apiKeyId';

COMMENT ON COLUMN ops_audit_event.request_id IS '治理字段：requestId';

COMMENT ON COLUMN ops_audit_event.module IS '治理字段：module';

COMMENT ON COLUMN ops_audit_event.action_code IS '治理字段：actionCode';

COMMENT ON COLUMN ops_audit_event.occurred_at IS '治理字段：occurredAt';

COMMENT ON COLUMN ops_audit_event.duration_ms IS '治理字段：durationMs';

COMMENT ON COLUMN ops_audit_event.error_code IS '治理字段：errorCode';

COMMENT ON COLUMN ops_audit_event.error_type IS '治理字段：errorType';

COMMENT ON COLUMN ops_audit_event.tool_name IS '治理字段：toolName';

COMMENT ON COLUMN ops_audit_event.details IS '治理字段：details';

COMMENT ON COLUMN ops_audit_event.body_field_mask IS '正文存在位0至10依次为id,userId,orgIds,runId,resourceId,apiKeyId,requestId,module,action,timestamp,details；缺失字段不补造';

COMMENT ON COLUMN ops_audit_event.chain_sequence IS '治理字段：chainSequence';

COMMENT ON COLUMN ops_audit_event.previous_hash IS '治理字段：previousHash';

COMMENT ON COLUMN ops_audit_event.event_hash IS '治理字段：eventHash';

COMMENT ON COLUMN ops_audit_event.hash_format_version IS '治理字段：hashFormatVersion';

COMMENT ON COLUMN ops_audit_event.hash_body_json IS '治理字段：hashBodyJson';

CREATE TABLE ops_audit_chain_head
(
    id             VARCHAR(240) PRIMARY KEY,
    sequence       BIGINT       NOT NULL,
    hash           TEXT         NOT NULL,
    audit_event_id VARCHAR(240) NOT NULL,
    status_cd      VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version    BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

COMMENT ON TABLE ops_audit_chain_head IS '治理领域明确实体：AuditHead，保留原标识版本时间和墓碑';

COMMENT ON COLUMN ops_audit_chain_head.sequence IS '治理字段：sequence';

COMMENT ON COLUMN ops_audit_chain_head.hash IS '治理字段：hash';

COMMENT ON COLUMN ops_audit_chain_head.audit_event_id IS '治理字段：auditEventId';

CREATE TABLE ops_retention_policy
(
    id                VARCHAR(240) PRIMARY KEY,
    maintained_by_ref TEXT,
    session_days      INTEGER     NOT NULL,
    file_days         INTEGER     NOT NULL,
    knowledge_days    INTEGER     NOT NULL,
    usage_days        INTEGER     NOT NULL,
    audit_days        INTEGER     NOT NULL,
    status_cd         VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version       BIGINT      NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

COMMENT ON TABLE ops_retention_policy IS '治理领域明确实体：RetentionPolicy，保留原标识版本时间和墓碑';

COMMENT ON COLUMN ops_retention_policy.maintained_by_ref IS '治理字段：maintainedByRef';

COMMENT ON COLUMN ops_retention_policy.session_days IS '治理字段：sessionDays';

COMMENT ON COLUMN ops_retention_policy.file_days IS '治理字段：fileDays';

COMMENT ON COLUMN ops_retention_policy.knowledge_days IS '治理字段：knowledgeDays';

COMMENT ON COLUMN ops_retention_policy.usage_days IS '治理字段：usageDays';

COMMENT ON COLUMN ops_retention_policy.audit_days IS '治理字段：auditDays';

CREATE TABLE ops_archive
(
    id                     VARCHAR(240) PRIMARY KEY,
    source_domain          VARCHAR(80)  NOT NULL,
    source_kind            VARCHAR(80)  NOT NULL,
    source_id              VARCHAR(240) NOT NULL,
    source_version         BIGINT       NOT NULL,
    owner_ref              TEXT,
    resource_ref           TEXT,
    anchor_at TIMESTAMPTZ,
    archived_at TIMESTAMPTZ,
    content_hash           VARCHAR(64)  NOT NULL,
    archive_path           TEXT         NOT NULL,
    archive_status         VARCHAR(80)  NOT NULL,
    error_code             VARCHAR(80),
    original_data_retained BOOLEAN      NOT NULL,
    source_format          VARCHAR(80)  NOT NULL,
    status_cd              VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version            BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

COMMENT ON TABLE ops_archive IS '治理领域明确实体：Archive，保留原标识版本时间和墓碑';

COMMENT ON COLUMN ops_archive.source_domain IS '治理字段：sourceDomain';

COMMENT ON COLUMN ops_archive.source_kind IS '治理字段：sourceKind';

COMMENT ON COLUMN ops_archive.source_id IS '治理字段：sourceId';

COMMENT ON COLUMN ops_archive.source_version IS '治理字段：sourceVersion';

COMMENT ON COLUMN ops_archive.owner_ref IS '治理字段：ownerRef';

COMMENT ON COLUMN ops_archive.resource_ref IS '治理字段：resourceRef';

COMMENT ON COLUMN ops_archive.anchor_at IS '治理字段：anchorAt';

COMMENT ON COLUMN ops_archive.archived_at IS '治理字段：archivedAt';

COMMENT ON COLUMN ops_archive.content_hash IS '治理字段：contentHash';

COMMENT ON COLUMN ops_archive.archive_path IS '治理字段：archivePath';

COMMENT ON COLUMN ops_archive.archive_status IS '治理字段：archiveStatus';

COMMENT ON COLUMN ops_archive.error_code IS '治理字段：errorCode';

COMMENT ON COLUMN ops_archive.original_data_retained IS '治理字段：originalDataRetained';

COMMENT ON COLUMN ops_archive.source_format IS '治理字段：sourceFormat';

CREATE TABLE ops_audit_org
(
    audit_id    VARCHAR(240) NOT NULL,
    org_id      VARCHAR(240) NOT NULL,
    ordinal     INTEGER      NOT NULL,
    status_cd   VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (audit_id, org_id),
    UNIQUE (audit_id, ordinal)
);

COMMENT ON TABLE ops_audit_org IS '审计发生时组织事实，保留组织原值及数组顺序';

COMMENT ON COLUMN ops_audit_event.hash_body_json IS '原脱敏摘要对象和精确时间字符串，禁止重签旧链';

COMMENT ON COLUMN ops_archive.source_kind IS '明确的源实体类别，不作为动态表名';

COMMENT ON COLUMN ops_archive.archived_at IS '原归档完成时间，不以通用更新时间替代';

COMMENT ON COLUMN ops_retention_policy.maintained_by_ref IS '原策略owner，保存维护者历史归属';

CREATE INDEX ops_audit_event_time_idx ON ops_audit_event (occurred_at, id);

CREATE INDEX ops_audit_event_action_idx ON ops_audit_event (module, action_code, occurred_at);

CREATE INDEX ops_audit_event_actor_idx ON ops_audit_event (actor_ref, occurred_at);

CREATE INDEX ops_audit_event_request_idx ON ops_audit_event (request_id);

CREATE INDEX ops_audit_event_run_idx ON ops_audit_event (run_id);

CREATE UNIQUE INDEX ops_audit_chain_sequence_uq ON ops_audit_event (chain_sequence) WHERE chain_sequence IS NOT NULL;

CREATE INDEX ops_audit_org_org_idx ON ops_audit_org (org_id, audit_id);

CREATE INDEX ops_archive_source_idx ON ops_archive (source_domain, source_kind, source_id, source_version);

-- ===== 002 create/90-agent-metadata.sql =====
-- Agent角色与头像标识跟随类型定义revision保存，不存储头像二进制内容。
DO $$
BEGIN IF NOT EXISTS (
    SELECT 1 FROM information_schema.columns
    WHERE table_schema = current_schema()
      AND table_name = 'agent_definition'
      AND column_name = 'agent_role'
  ) THEN
ALTER TABLE agent_definition
    ADD COLUMN agent_role VARCHAR(8);
END IF;
IF NOT EXISTS (
    SELECT 1 FROM information_schema.columns
    WHERE table_schema = current_schema()
      AND table_name = 'agent_definition'
      AND column_name = 'avatar_file_id'
  ) THEN
ALTER TABLE agent_definition
    ADD COLUMN avatar_file_id VARCHAR(240);
END IF;
END;
$$;

COMMENT ON COLUMN agent_definition.agent_role IS 'Agent角色：MAIN主Agent、SUB子Agent；NULL表示历史记录未设置';
COMMENT ON COLUMN agent_definition.avatar_file_id IS 'Agent头像文件标识，不保存文件内容';

-- ===== 002 create/90-content.sql =====
-- 领域表保留权限和版本；本表只保存不可变正文。
CREATE TABLE platform_binary_content
(
    category    VARCHAR(16) NOT NULL CHECK (category IN ('file', 'skill', 'script', 'archive')),
    content_key TEXT        NOT NULL CHECK (octet_length(content_key) BETWEEN 1 AND 2048),
    content BYTEA NOT NULL,
    size_bytes  BIGINT      NOT NULL CHECK (size_bytes >= 0),
    sha256      VARCHAR(64) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (category, content_key),
    CHECK (octet_length(content) = size_bytes)
);

CREATE TABLE platform_credential
(
    name            VARCHAR(120) PRIMARY KEY,
    encrypted_value TEXT   NOT NULL,
    row_version     BIGINT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- ===== 002 create/91-bundle-menus.sql =====
-- 菜单资源只保存稳定菜单标识，与Agent等功能资源的成员关系分表维护。
CREATE TABLE auth_bundle_menu
(
    bundle_id   VARCHAR(240) NOT NULL,
    menu_id     VARCHAR(80)  NOT NULL,
    ordinal     INTEGER      NOT NULL,
    status_cd   VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (bundle_id, menu_id)
);
COMMENT ON TABLE auth_bundle_menu IS '资源包菜单成员，包授权主体与组织范围沿用auth_bundle_grant';
COMMENT ON COLUMN auth_bundle_menu.menu_id IS 'NavigationService定义的稳定侧栏菜单标识，不是URL或功能资源ID';
COMMENT ON COLUMN auth_bundle_menu.ordinal IS '资源包内菜单选择顺序';

-- ===== 002 create/92-session-sharing.sql =====
-- 会话目录及只读分享增量：由现有 schema.py 按文件摘要登记，兼容 PostgreSQL 9.2.4。
DO $$
BEGIN IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema=current_schema() AND table_name='chat_session' AND column_name='pinned'
    ) THEN
ALTER TABLE chat_session
    ADD COLUMN pinned BOOLEAN NOT NULL DEFAULT FALSE;
END IF;
END;
$$;
COMMENT ON COLUMN chat_session.pinned IS '本人会话置顶状态，不改变会话创建或最近聊天时间';

CREATE TABLE np_session_share
(
    id                 VARCHAR(240) NOT NULL PRIMARY KEY,
    session_id         VARCHAR(240) NOT NULL REFERENCES chat_session (id),
    owner_principal_id VARCHAR(240) NOT NULL REFERENCES iam_principal (id),
    title              TEXT         NOT NULL,
    revoked_at TIMESTAMPTZ,
    row_version        BIGINT       NOT NULL DEFAULT 1,
    status_cd          VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT np_session_share_status_ck CHECK (status_cd IN ('VALID', 'DELETED'))
);
COMMENT ON TABLE np_session_share IS '已登录链接持有者可读的会话分享元数据，来源删除后立即不可读';
COMMENT ON COLUMN np_session_share.id IS 'Values.id生成的随机UUID分享标识，撤销后永不恢复';
COMMENT ON COLUMN np_session_share.title IS '创建分享时的标题快照，不随源会话改名变化';
COMMENT ON COLUMN np_session_share.revoked_at IS '撤销时间，配合逻辑删除墓碑保留审计线索';
-- 同会话事务锁串行替换，唯一部分索引额外保持一个有效分享的存储一致性。
CREATE UNIQUE INDEX np_session_share_active_uq ON np_session_share (session_id) WHERE status_cd='VALID';

CREATE TABLE np_session_share_message
(
    share_id    VARCHAR(240) NOT NULL REFERENCES np_session_share (id),
    ordinal     INTEGER      NOT NULL,
    role        VARCHAR(80)  NOT NULL,
    content     TEXT         NOT NULL,
    sent_at TIMESTAMPTZ NOT NULL,
    row_version BIGINT       NOT NULL DEFAULT 1,
    status_cd   VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (share_id, ordinal),
    CONSTRAINT np_session_share_message_role_ck CHECK (role IN ('user', 'assistant')),
    CONSTRAINT np_session_share_message_status_ck CHECK (status_cd IN ('VALID', 'DELETED'))
);
COMMENT ON TABLE np_session_share_message IS '分享时冻结的逐条用户/助手文本，不包含工具事件、系统prompt或附件授权';
COMMENT ON COLUMN np_session_share_message.ordinal IS '按原消息时间和ID确定的冻结显示顺序，从1开始';
COMMENT ON COLUMN np_session_share_message.sent_at IS '原消息发送时间，独立于分享快照创建时间';

-- ===== 002 create/93-platform-roles.sql =====
-- 平台角色独立于IAM；仅新模型建表，不迁移历史角色或单资源授权。PostgreSQL 9.2兼容。
CREATE TABLE auth_role
(
    id          VARCHAR(240) PRIMARY KEY,
    code        VARCHAR(80)  NOT NULL UNIQUE,
    name        VARCHAR(160) NOT NULL,
    description TEXT         NOT NULL DEFAULT '',
    enabled     BOOLEAN      NOT NULL DEFAULT TRUE,
    system_role VARCHAR(80)  NOT NULL DEFAULT '' CHECK (system_role IN ('', 'PLATFORM_ADMIN')),
    created_by  VARCHAR(240) NOT NULL,
    status_cd   VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);
CREATE UNIQUE INDEX auth_role_system_unique ON auth_role (system_role) WHERE system_role != '';
COMMENT ON TABLE auth_role IS '平台维护的角色定义，系统标记只由服务端预置';
CREATE TABLE auth_role_assignment
(
    id              VARCHAR(240) PRIMARY KEY,
    role_id         VARCHAR(240) NOT NULL,
    subject_type    VARCHAR(80)  NOT NULL,
    subject_user_id VARCHAR(240),
    subject_org_id  VARCHAR(240),
    org_scope       VARCHAR(80)  NOT NULL CHECK (org_scope IN ('SELF', 'SUBTREE')),
    granted_by      VARCHAR(240) NOT NULL,
    status_cd       VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version     BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CHECK ((subject_type = 'USER' AND subject_user_id IS NOT NULL AND subject_org_id IS NULL AND org_scope = 'SELF') OR
           (subject_type = 'ORG' AND subject_org_id IS NOT NULL AND subject_user_id IS NULL))
);
CREATE UNIQUE INDEX auth_role_assignment_subject_unique ON auth_role_assignment (role_id, subject_type, COALESCE(subject_user_id, subject_org_id),org_scope) WHERE status_cd='VALID';
CREATE INDEX auth_role_assignment_user_idx ON auth_role_assignment (subject_user_id, role_id);
CREATE INDEX auth_role_assignment_org_idx ON auth_role_assignment (subject_org_id, org_scope, role_id);
COMMENT ON TABLE auth_role_assignment IS '平台角色个人或组织分配，SELF直属及SUBTREE继承';
CREATE TABLE auth_role_capability
(
    role_id     VARCHAR(240) NOT NULL,
    capability  VARCHAR(80)  NOT NULL CHECK (capability IN
                                             ('RESOURCE_CREATE', 'BUNDLE_MANAGE', 'AUTHORIZATION_ASSIGN')),
    status_cd   VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (role_id, capability)
);
COMMENT ON TABLE auth_role_capability IS '角色功能资格，与已有资源动作分开';
CREATE TABLE auth_role_bundle
(
    role_id     VARCHAR(240) NOT NULL,
    bundle_id   VARCHAR(240) NOT NULL,
    status_cd   VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (role_id, bundle_id)
);
COMMENT ON TABLE auth_role_bundle IS '角色绑定资源包';
CREATE TABLE auth_role_bundle_action
(
    role_id     VARCHAR(240) NOT NULL,
    bundle_id   VARCHAR(240) NOT NULL,
    action_code VARCHAR(80)  NOT NULL CHECK (action_code IN ('USE', 'VIEW', 'EDIT', 'PUBLISH', 'ASSIGN')),
    status_cd   VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (role_id, bundle_id, action_code)
);
COMMENT ON TABLE auth_role_bundle_action IS '角色逐包允许操作';
CREATE INDEX auth_role_bundle_bundle_idx ON auth_role_bundle (bundle_id, role_id);

-- ===== 002 constraints/10-identity.sql =====
-- 第二阶段：全部领域表建立后添加关系约束；不级联物理删除。
-- IAM同批组织允许child在parent之前到达；外层同步事务结束时仍严格校验真实父组织。
ALTER TABLE iam_org
    ADD CONSTRAINT iam_org_parent_id_fk FOREIGN KEY (parent_id) REFERENCES iam_org (id) DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE iam_user
    ADD CONSTRAINT iam_user_id_fk FOREIGN KEY (id) REFERENCES iam_principal (id);
ALTER TABLE iam_user_org
    ADD CONSTRAINT iam_user_org_user_id_fk FOREIGN KEY (user_id) REFERENCES iam_user (id);
ALTER TABLE iam_user_org
    ADD CONSTRAINT iam_user_org_org_id_fk FOREIGN KEY (org_id) REFERENCES iam_org (id);
ALTER TABLE iam_login_session
    ADD CONSTRAINT iam_login_session_user_id_fk FOREIGN KEY (user_id) REFERENCES iam_user (id);
ALTER TABLE iam_principal
    ADD CONSTRAINT iam_principal_type_ck CHECK (principal_type IN ('USER', 'API_KEY', 'SYSTEM'));

-- ===== 002 constraints/20-assets.sql =====
-- 外键独立执行，先完成所有领域表和两阶段历史导入。禁止物理级联删除。

ALTER TABLE asset_resource
    ADD FOREIGN KEY (owner_principal_id) REFERENCES iam_principal (id);

ALTER TABLE asset_resource
    ADD FOREIGN KEY (owner_org_id) REFERENCES iam_org (id);

ALTER TABLE asset_resource
    ADD FOREIGN KEY (id, published_revision_id) REFERENCES asset_revision (resource_id, id) DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE asset_revision
    ADD FOREIGN KEY (resource_id) REFERENCES asset_resource (id);

ALTER TABLE asset_revision
    ADD FOREIGN KEY (resource_id, resource_type) REFERENCES asset_resource (id, resource_type);

ALTER TABLE asset_revision
    ADD FOREIGN KEY (owner_org_id) REFERENCES iam_org (id);

ALTER TABLE asset_revision_tag
    ADD FOREIGN KEY (revision_id) REFERENCES asset_revision (id);

ALTER TABLE asset_dependency
    ADD FOREIGN KEY (revision_id) REFERENCES asset_revision (id);

ALTER TABLE asset_dependency
    ADD FOREIGN KEY (target_resource_id) REFERENCES asset_resource (id);

ALTER TABLE asset_dependency
    ADD FOREIGN KEY (target_resource_id, target_revision_id) REFERENCES asset_revision (resource_id, id) DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE agent_definition
    ADD FOREIGN KEY (revision_id, resource_type) REFERENCES asset_revision (id, resource_type);

ALTER TABLE model_definition
    ADD FOREIGN KEY (revision_id, resource_type) REFERENCES asset_revision (id, resource_type);

ALTER TABLE tool_definition
    ADD FOREIGN KEY (revision_id, resource_type) REFERENCES asset_revision (id, resource_type);

ALTER TABLE script_definition
    ADD FOREIGN KEY (revision_id, resource_type) REFERENCES asset_revision (id, resource_type);

ALTER TABLE skill_definition
    ADD FOREIGN KEY (revision_id, resource_type) REFERENCES asset_revision (id, resource_type);

ALTER TABLE mcp_definition
    ADD FOREIGN KEY (revision_id, resource_type) REFERENCES asset_revision (id, resource_type);

ALTER TABLE workflow_definition
    ADD FOREIGN KEY (revision_id, resource_type) REFERENCES asset_revision (id, resource_type);

ALTER TABLE knowledge_base_definition
    ADD FOREIGN KEY (revision_id, resource_type) REFERENCES asset_revision (id, resource_type);

ALTER TABLE graph_definition
    ADD FOREIGN KEY (revision_id, resource_type) REFERENCES asset_revision (id, resource_type);

ALTER TABLE script_package
    ADD FOREIGN KEY (resource_id) REFERENCES asset_resource (id);

ALTER TABLE script_package
    ADD FOREIGN KEY (uploaded_by) REFERENCES iam_principal (id);

ALTER TABLE skill_package
    ADD FOREIGN KEY (resource_id) REFERENCES asset_resource (id);

ALTER TABLE skill_package
    ADD FOREIGN KEY (uploaded_by) REFERENCES iam_principal (id);

ALTER TABLE script_argument
    ADD FOREIGN KEY (package_id) REFERENCES script_package (id);

ALTER TABLE skill_package_file
    ADD FOREIGN KEY (package_id) REFERENCES skill_package (id);

ALTER TABLE script_definition
    ADD FOREIGN KEY (package_id) REFERENCES script_package (id);

ALTER TABLE skill_definition
    ADD FOREIGN KEY (package_id) REFERENCES skill_package (id);

ALTER TABLE mcp_definition
    ADD FOREIGN KEY (script_package_id) REFERENCES script_package (id);

ALTER TABLE model_capability
    ADD FOREIGN KEY (revision_id) REFERENCES model_definition (revision_id);

ALTER TABLE mcp_tool
    ADD FOREIGN KEY (revision_id) REFERENCES mcp_definition (revision_id);

ALTER TABLE mcp_allowed_tool
    ADD FOREIGN KEY (revision_id) REFERENCES mcp_definition (revision_id);

ALTER TABLE workflow_node
    ADD FOREIGN KEY (revision_id) REFERENCES workflow_definition (revision_id);

ALTER TABLE workflow_edge
    ADD FOREIGN KEY (revision_id) REFERENCES workflow_definition (revision_id);

ALTER TABLE workflow_edge
    ADD FOREIGN KEY (revision_id, source_node_id) REFERENCES workflow_node (revision_id, node_id);

ALTER TABLE workflow_edge
    ADD FOREIGN KEY (revision_id, target_node_id) REFERENCES workflow_node (revision_id, node_id);

ALTER TABLE agent_definition
    ADD FOREIGN KEY (model_resource_id) REFERENCES asset_resource (id);

ALTER TABLE tool_definition
    ADD FOREIGN KEY (script_resource_id) REFERENCES asset_resource (id);

ALTER TABLE workflow_node
    ADD FOREIGN KEY (target_resource_id) REFERENCES asset_resource (id);

ALTER TABLE workflow_node
    ADD FOREIGN KEY (override_model_id) REFERENCES asset_resource (id);

ALTER TABLE knowledge_base_definition
    ADD FOREIGN KEY (embedding_model_id) REFERENCES asset_resource (id);

ALTER TABLE knowledge_base_definition
    ADD FOREIGN KEY (rerank_model_id) REFERENCES asset_resource (id);

ALTER TABLE knowledge_base_definition
    ADD FOREIGN KEY (vision_model_id) REFERENCES asset_resource (id);

ALTER TABLE knowledge_base_definition
    ADD FOREIGN KEY (ocr_model_id) REFERENCES asset_resource (id);

ALTER TABLE graph_definition
    ADD FOREIGN KEY (model_resource_id) REFERENCES asset_resource (id);

ALTER TABLE graph_definition
    ADD FOREIGN KEY (extraction_model_id) REFERENCES asset_resource (id);

ALTER TABLE graph_definition
    ADD FOREIGN KEY (knowledge_resource_id) REFERENCES asset_resource (id);

-- ===== 002 constraints/30-access.sql =====
-- 第二阶段：全部领域表建立后添加关系约束；不级联物理删除。
ALTER TABLE auth_resource_bundle
    ADD CONSTRAINT auth_resource_bundle_created_by_fk FOREIGN KEY (created_by) REFERENCES iam_principal (id);
ALTER TABLE auth_bundle_item
    ADD CONSTRAINT auth_bundle_item_bundle_id_fk FOREIGN KEY (bundle_id) REFERENCES auth_resource_bundle (id);
ALTER TABLE auth_bundle_item
    ADD CONSTRAINT auth_bundle_item_resource_id_fk FOREIGN KEY (resource_id) REFERENCES asset_resource (id);
ALTER TABLE auth_bundle_grant
    ADD CONSTRAINT auth_bundle_grant_bundle_id_fk FOREIGN KEY (bundle_id) REFERENCES auth_resource_bundle (id);
ALTER TABLE auth_bundle_grant
    ADD CONSTRAINT auth_bundle_grant_subject_user_id_fk FOREIGN KEY (subject_user_id) REFERENCES iam_user (id);
ALTER TABLE auth_bundle_grant
    ADD CONSTRAINT auth_bundle_grant_subject_org_id_fk FOREIGN KEY (subject_org_id) REFERENCES iam_org (id);
ALTER TABLE auth_bundle_grant
    ADD CONSTRAINT auth_bundle_grant_granted_by_fk FOREIGN KEY (granted_by) REFERENCES iam_principal (id);
ALTER TABLE auth_bundle_grant_action
    ADD CONSTRAINT auth_bundle_grant_action_grant_id_fk FOREIGN KEY (grant_id) REFERENCES auth_bundle_grant (id);
ALTER TABLE asset_favorite
    ADD CONSTRAINT asset_favorite_principal_id_fk FOREIGN KEY (principal_id) REFERENCES iam_principal (id);
ALTER TABLE asset_favorite
    ADD CONSTRAINT asset_favorite_resource_id_fk FOREIGN KEY (resource_id) REFERENCES asset_resource (id);
ALTER TABLE auth_bundle_grant
    ADD CONSTRAINT auth_bundle_grant_subject_ck CHECK ((subject_type = 'USER' AND subject_user_id IS NOT NULL AND
                                                        subject_org_id IS NULL) OR
                                                       (subject_type = 'ORG' AND subject_org_id IS NOT NULL AND
                                                        subject_user_id IS NULL));
ALTER TABLE auth_bundle_grant
    ADD CONSTRAINT auth_bundle_grant_scope_ck CHECK (org_scope IN ('SELF', 'SUBTREE'));
ALTER TABLE asset_favorite
    ADD CONSTRAINT asset_favorite_principal_resource_uk UNIQUE (principal_id, resource_id);

-- ===== 002 constraints/35-openapi.sql =====
-- 第二阶段：全部领域表建立后添加关系约束；不级联物理删除。
ALTER TABLE open_api_key
    ADD CONSTRAINT open_api_key_principal_id_fk FOREIGN KEY (principal_id) REFERENCES iam_principal (id);
ALTER TABLE open_api_key
    ADD CONSTRAINT open_api_key_owner_org_id_fk FOREIGN KEY (owner_org_id) REFERENCES iam_org (id);
ALTER TABLE open_api_key
    ADD CONSTRAINT open_api_key_created_by_fk FOREIGN KEY (created_by) REFERENCES iam_principal (id);
ALTER TABLE open_api_key_scope
    ADD CONSTRAINT open_api_key_scope_key_id_fk FOREIGN KEY (key_id) REFERENCES open_api_key (id);
ALTER TABLE open_api_key_bundle
    ADD CONSTRAINT open_api_key_bundle_key_id_fk FOREIGN KEY (key_id) REFERENCES open_api_key (id);
ALTER TABLE open_api_key_bundle
    ADD CONSTRAINT open_api_key_bundle_bundle_id_fk FOREIGN KEY (bundle_id) REFERENCES auth_resource_bundle (id);
ALTER TABLE open_api_request
    ADD CONSTRAINT open_api_request_api_key_id_fk FOREIGN KEY (api_key_id) REFERENCES open_api_key (id);
ALTER TABLE open_api_key
    ADD CONSTRAINT open_api_key_principal_ck CHECK (principal_id = 'api-key:' || id);
ALTER TABLE open_api_request
    ADD CONSTRAINT open_api_request_key_request_uk UNIQUE (api_key_id, request_id);

-- ===== 002 constraints/40-runtime.sql =====
-- 第二阶段建立跨域外键；先完成全部 create 和历史数据预检。
ALTER TABLE chat_session
    ADD CONSTRAINT chat_session_owner_principal_id_fk FOREIGN KEY (owner_principal_id) REFERENCES iam_principal (id);
ALTER TABLE chat_session
    ADD CONSTRAINT chat_session_entry_resource_id_fk FOREIGN KEY (entry_resource_id) REFERENCES asset_resource (id);
ALTER TABLE chat_message
    ADD CONSTRAINT chat_message_owner_principal_id_fk FOREIGN KEY (owner_principal_id) REFERENCES iam_principal (id);
ALTER TABLE chat_message
    ADD CONSTRAINT chat_message_session_id_fk FOREIGN KEY (session_id) REFERENCES chat_session (id);
ALTER TABLE chat_message
    ADD CONSTRAINT chat_message_run_id_fk FOREIGN KEY (run_id) REFERENCES runtime_run (id);
ALTER TABLE runtime_run
    ADD CONSTRAINT runtime_run_session_id_fk FOREIGN KEY (session_id) REFERENCES chat_session (id);
ALTER TABLE runtime_run
    ADD CONSTRAINT runtime_run_owner_principal_id_fk FOREIGN KEY (owner_principal_id) REFERENCES iam_principal (id);
ALTER TABLE runtime_run
    ADD CONSTRAINT runtime_run_entry_resource_id_fk FOREIGN KEY (entry_resource_id) REFERENCES asset_resource (id);
ALTER TABLE runtime_run
    ADD CONSTRAINT runtime_run_api_key_id_fk FOREIGN KEY (api_key_id) REFERENCES open_api_key (id);
ALTER TABLE runtime_run_attachment
    ADD CONSTRAINT runtime_run_attachment_run_id_fk FOREIGN KEY (run_id) REFERENCES runtime_run (id);
ALTER TABLE runtime_run_attachment
    ADD CONSTRAINT runtime_run_attachment_file_id_fk FOREIGN KEY (file_id) REFERENCES file_object (id);
ALTER TABLE runtime_run_resource
    ADD CONSTRAINT runtime_run_resource_run_id_fk FOREIGN KEY (run_id) REFERENCES runtime_run (id);
ALTER TABLE runtime_run_resource
    ADD CONSTRAINT runtime_run_resource_resource_id_fk FOREIGN KEY (resource_id) REFERENCES asset_resource (id);
ALTER TABLE runtime_node_run
    ADD CONSTRAINT runtime_node_run_run_id_fk FOREIGN KEY (run_id) REFERENCES runtime_run (id);
ALTER TABLE runtime_event
    ADD CONSTRAINT runtime_event_owner_principal_id_fk FOREIGN KEY (owner_principal_id) REFERENCES iam_principal (id);
ALTER TABLE runtime_event
    ADD CONSTRAINT runtime_event_run_id_fk FOREIGN KEY (run_id) REFERENCES runtime_run (id);
ALTER TABLE runtime_event
    ADD CONSTRAINT runtime_event_session_id_fk FOREIGN KEY (session_id) REFERENCES chat_session (id);
ALTER TABLE runtime_event
    ADD CONSTRAINT runtime_event_resource_id_fk FOREIGN KEY (resource_id) REFERENCES asset_resource (id);
ALTER TABLE runtime_interaction
    ADD CONSTRAINT runtime_interaction_owner_principal_id_fk FOREIGN KEY (owner_principal_id) REFERENCES iam_principal (id);
ALTER TABLE runtime_interaction
    ADD CONSTRAINT runtime_interaction_run_id_fk FOREIGN KEY (run_id) REFERENCES runtime_run (id);
ALTER TABLE native_agent_state_item
    ADD CONSTRAINT native_agent_state_item_state_id_fk FOREIGN KEY (state_id) REFERENCES native_agent_state (id);
ALTER TABLE runtime_run_resource
    ADD CONSTRAINT runtime_run_resource_resource_id_revision_id_fk FOREIGN KEY (resource_id, revision_id) REFERENCES asset_revision (resource_id, id);
ALTER TABLE runtime_node_run
    ADD CONSTRAINT runtime_node_run_workflow_revision_id_node_id_fk FOREIGN KEY (workflow_revision_id, node_id) REFERENCES workflow_node (revision_id, node_id);
ALTER TABLE runtime_interaction
    ADD CONSTRAINT runtime_interaction_run_id_node_id_fk FOREIGN KEY (run_id, node_id) REFERENCES runtime_node_run (run_id, node_id);
CREATE UNIQUE INDEX runtime_run_client_request_uq ON runtime_run (session_id, client_request_id) WHERE client_request_id IS NOT NULL;
ALTER TABLE runtime_event
    ADD CONSTRAINT runtime_event_run_sequence_uq UNIQUE (run_id, sequence);
CREATE INDEX chat_session_owner_idx ON chat_session (owner_principal_id, updated_at, id);
CREATE INDEX chat_message_session_idx ON chat_message (session_id, sent_at, id);
CREATE INDEX runtime_run_owner_idx ON runtime_run (owner_principal_id, accepted_at, id);
CREATE INDEX runtime_run_session_idx ON runtime_run (session_id, accepted_at, id);
CREATE INDEX runtime_run_api_request_idx ON runtime_run (api_key_id, request_id);
CREATE INDEX runtime_run_status_idx ON runtime_run (run_status, accepted_at);
CREATE INDEX runtime_run_attachment_file_idx ON runtime_run_attachment (file_id, run_id);
CREATE INDEX runtime_interaction_status_idx ON runtime_interaction (interaction_status, expires_at);
CREATE INDEX runtime_interaction_run_idx ON runtime_interaction (run_id, interaction_status);
CREATE INDEX native_agent_state_ns_idx ON native_agent_state (principal_ref, session_namespace, state_key);
CREATE INDEX native_store_namespace_idx ON native_store_entry (namespace_hash, item_key);

-- ===== 002 constraints/45-automation.sql =====
-- 第二阶段建立跨域外键；先完成全部 create 和历史数据预检。
ALTER TABLE auto_schedule
    ADD CONSTRAINT auto_schedule_owner_principal_id_fk FOREIGN KEY (owner_principal_id) REFERENCES iam_principal (id);
ALTER TABLE auto_schedule
    ADD CONSTRAINT auto_schedule_entry_resource_id_fk FOREIGN KEY (entry_resource_id) REFERENCES asset_resource (id);
ALTER TABLE auto_schedule_resource
    ADD CONSTRAINT auto_schedule_resource_schedule_id_fk FOREIGN KEY (schedule_id) REFERENCES auto_schedule (id);
ALTER TABLE auto_schedule_resource
    ADD CONSTRAINT auto_schedule_resource_resource_id_fk FOREIGN KEY (resource_id) REFERENCES asset_resource (id);
ALTER TABLE auto_trigger
    ADD CONSTRAINT auto_trigger_owner_principal_id_fk FOREIGN KEY (owner_principal_id) REFERENCES iam_principal (id);
ALTER TABLE auto_trigger
    ADD CONSTRAINT auto_trigger_schedule_id_fk FOREIGN KEY (schedule_id) REFERENCES auto_schedule (id);
ALTER TABLE auto_trigger
    ADD CONSTRAINT auto_trigger_entry_resource_id_fk FOREIGN KEY (entry_resource_id) REFERENCES asset_resource (id);
ALTER TABLE auto_trigger
    ADD CONSTRAINT auto_trigger_run_id_fk FOREIGN KEY (run_id) REFERENCES runtime_run (id);
ALTER TABLE auto_trigger_resource
    ADD CONSTRAINT auto_trigger_resource_trigger_id_fk FOREIGN KEY (trigger_id) REFERENCES auto_trigger (id);
ALTER TABLE auto_trigger_resource
    ADD CONSTRAINT auto_trigger_resource_resource_id_fk FOREIGN KEY (resource_id) REFERENCES asset_resource (id);
ALTER TABLE user_notification
    ADD CONSTRAINT user_notification_recipient_principal_id_fk FOREIGN KEY (recipient_principal_id) REFERENCES iam_principal (id);
ALTER TABLE user_notification
    ADD CONSTRAINT user_notification_run_id_fk FOREIGN KEY (run_id) REFERENCES runtime_run (id);
ALTER TABLE user_notification
    ADD CONSTRAINT user_notification_quota_id_fk FOREIGN KEY (quota_id) REFERENCES meter_quota_rule (id);
ALTER TABLE auto_schedule_resource
    ADD CONSTRAINT auto_schedule_resource_resource_id_revision_id_fk FOREIGN KEY (resource_id, revision_id) REFERENCES asset_revision (resource_id, id);
ALTER TABLE auto_trigger_resource
    ADD CONSTRAINT auto_trigger_resource_resource_id_revision_id_fk FOREIGN KEY (resource_id, revision_id) REFERENCES asset_revision (resource_id, id);
CREATE INDEX auto_schedule_next_idx ON auto_schedule (enabled, next_at, id);
CREATE INDEX auto_schedule_owner_idx ON auto_schedule (owner_principal_id, created_at, id);
CREATE INDEX auto_trigger_schedule_idx ON auto_trigger (schedule_id, scheduled_at, id);
CREATE INDEX auto_trigger_status_idx ON auto_trigger (trigger_status, created_at, id);
CREATE INDEX user_notification_owner_idx ON user_notification (recipient_principal_id, created_at, id);
CREATE UNIQUE INDEX auto_trigger_automatic_uq ON auto_trigger (schedule_id, scheduled_at) WHERE manual=FALSE;

-- ===== 002 constraints/50-files.sql =====
-- 文件外键和业务查询索引；所有领域表创建后执行，不使用物理级联删除。
ALTER TABLE file_object
    ADD CONSTRAINT file_object_owner_fk FOREIGN KEY (owner_principal_id) REFERENCES iam_principal (id);
ALTER TABLE file_object
    ADD CONSTRAINT file_object_run_fk FOREIGN KEY (run_id) REFERENCES runtime_run (id);
ALTER TABLE file_object
    ADD CONSTRAINT file_object_owner_id_uk UNIQUE (owner_principal_id, id);
ALTER TABLE file_object
    ADD CONSTRAINT file_object_execution_ck CHECK (run_id IS NULL OR execution_ref IS NULL);
ALTER TABLE file_write_job
    ADD CONSTRAINT file_write_job_owner_fk FOREIGN KEY (owner_principal_id) REFERENCES iam_principal (id);
ALTER TABLE file_write_job
    ADD CONSTRAINT file_write_job_run_fk FOREIGN KEY (run_id) REFERENCES runtime_run (id);
ALTER TABLE file_write_job
    ADD CONSTRAINT file_write_job_file_fk FOREIGN KEY (owner_principal_id, file_id) REFERENCES file_object (owner_principal_id, id);
ALTER TABLE file_write_job
    ADD CONSTRAINT file_write_job_target_ck CHECK (file_id IS NULL OR file_id = target_file_id);
ALTER TABLE file_write_job
    ADD CONSTRAINT file_write_job_execution_ck CHECK (run_id IS NULL OR execution_ref IS NULL);
ALTER TABLE file_folder
    ADD CONSTRAINT file_folder_owner_fk FOREIGN KEY (owner_principal_id) REFERENCES iam_principal (id);
ALTER TABLE file_folder
    ADD CONSTRAINT file_folder_owner_id_uk UNIQUE (owner_principal_id, id);
ALTER TABLE file_folder
    ADD CONSTRAINT file_folder_parent_fk FOREIGN KEY (owner_principal_id, parent_folder_id) REFERENCES file_folder (owner_principal_id, id);
ALTER TABLE file_personal_entry
    ADD CONSTRAINT file_personal_entry_owner_fk FOREIGN KEY (owner_principal_id) REFERENCES iam_principal (id);
ALTER TABLE file_personal_entry
    ADD CONSTRAINT file_personal_entry_file_fk FOREIGN KEY (owner_principal_id, file_id) REFERENCES file_object (owner_principal_id, id);
ALTER TABLE file_personal_entry
    ADD CONSTRAINT file_personal_entry_folder_fk FOREIGN KEY (owner_principal_id, folder_id) REFERENCES file_folder (owner_principal_id, id);
CREATE UNIQUE INDEX file_folder_root_name_uk ON file_folder (owner_principal_id, name) WHERE parent_folder_id IS NULL AND status_cd='VALID';
CREATE UNIQUE INDEX file_folder_child_name_uk ON file_folder (owner_principal_id, parent_folder_id, name) WHERE parent_folder_id IS NOT NULL AND status_cd='VALID';
CREATE INDEX file_object_owner_idx ON file_object (owner_principal_id, status_cd, created_at, id);
CREATE INDEX file_object_run_idx ON file_object (run_id);
CREATE INDEX file_write_job_pending_idx ON file_write_job (job_status, created_at, id) WHERE status_cd='VALID';
CREATE INDEX file_write_job_owner_idx ON file_write_job (owner_principal_id, job_status, created_at, id);
CREATE INDEX file_write_job_file_idx ON file_write_job (file_id);
CREATE INDEX file_write_job_run_idx ON file_write_job (run_id);
CREATE INDEX file_folder_tree_idx ON file_folder (owner_principal_id, parent_folder_id, status_cd, id);
CREATE INDEX file_personal_entry_folder_idx ON file_personal_entry (owner_principal_id, folder_id, status_cd, file_id);
CREATE INDEX file_personal_entry_file_idx ON file_personal_entry (file_id);

-- ===== 002 constraints/55-knowledge.sql =====
-- 先完成所有实体建表及导入，再安装知识领域外键；循环引用延迟到短事务提交检查。
ALTER TABLE kb_document_version
    ADD CONSTRAINT uq_kb_document_source UNIQUE (document_id, source_version);
ALTER TABLE kb_index_generation
    ADD CONSTRAINT uq_kb_generation_document UNIQUE (document_id, id);
ALTER TABLE kb_chunk
    ADD CONSTRAINT uq_kb_generation_ordinal UNIQUE (generation_id, ordinal);
ALTER TABLE kb_document
    ADD CONSTRAINT fk_kb_document_resource FOREIGN KEY (knowledge_resource_id) REFERENCES asset_resource (id);
ALTER TABLE kb_document
    ADD CONSTRAINT fk_kb_document_owner FOREIGN KEY (owner_principal_id) REFERENCES iam_principal (id);
ALTER TABLE kb_document_version
    ADD CONSTRAINT fk_kb_version_document FOREIGN KEY (document_id) REFERENCES kb_document (id) DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE kb_document_version
    ADD CONSTRAINT fk_kb_version_file FOREIGN KEY (file_id) REFERENCES file_object (id);
ALTER TABLE kb_document_version
    ADD CONSTRAINT fk_kb_version_resource FOREIGN KEY (knowledge_resource_id) REFERENCES asset_resource (id);
ALTER TABLE kb_document
    ADD CONSTRAINT fk_kb_document_current_source FOREIGN KEY (id, source_version) REFERENCES kb_document_version (document_id, source_version) DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE kb_document
    ADD CONSTRAINT fk_kb_document_active_generation FOREIGN KEY (id, active_generation_id) REFERENCES kb_index_generation (document_id, id) DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE kb_index_generation
    ADD CONSTRAINT fk_kb_generation_source FOREIGN KEY (document_id, source_version) REFERENCES kb_document_version (document_id, source_version) DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE kb_index_generation
    ADD CONSTRAINT fk_kb_generation_model FOREIGN KEY (embedding_model_id) REFERENCES asset_resource (id);
ALTER TABLE kb_index_generation
    ADD CONSTRAINT fk_kb_generation_revision FOREIGN KEY (embedding_revision_id) REFERENCES asset_revision (id);
ALTER TABLE kb_chunk
    ADD CONSTRAINT fk_kb_chunk_resource FOREIGN KEY (knowledge_resource_id) REFERENCES asset_resource (id);
ALTER TABLE kb_chunk
    ADD CONSTRAINT fk_kb_chunk_source FOREIGN KEY (document_id, document_version) REFERENCES kb_document_version (document_id, source_version) DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE kb_chunk
    ADD CONSTRAINT fk_kb_chunk_generation FOREIGN KEY (document_id, generation_id) REFERENCES kb_index_generation (document_id, id) DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE kb_chunk
    ADD CONSTRAINT fk_kb_chunk_file FOREIGN KEY (file_id) REFERENCES file_object (id);
ALTER TABLE kb_job
    ADD CONSTRAINT fk_kb_job_resource FOREIGN KEY (knowledge_resource_id) REFERENCES asset_resource (id);
ALTER TABLE kb_job
    ADD CONSTRAINT fk_kb_job_document FOREIGN KEY (document_id) REFERENCES kb_document (id);
ALTER TABLE kb_job
    ADD CONSTRAINT fk_kb_job_owner FOREIGN KEY (owner_principal_id) REFERENCES iam_principal (id);
ALTER TABLE kb_job
    ADD CONSTRAINT fk_kb_job_generation FOREIGN KEY (generation_id) REFERENCES kb_index_generation (id) DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE kb_job
    ADD CONSTRAINT fk_kb_job_revision FOREIGN KEY (embedding_revision_id) REFERENCES asset_revision (id);
ALTER TABLE kb_index_generation
    ADD CONSTRAINT fk_kb_generation_job FOREIGN KEY (job_id) REFERENCES kb_job (id) DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE kb_document
    ADD CONSTRAINT fk_kb_document_job FOREIGN KEY (latest_job_id) REFERENCES kb_job (id) DEFERRABLE INITIALLY DEFERRED;
CREATE INDEX ix_kb_document_resource_status ON kb_document (knowledge_resource_id, document_status, id);
CREATE INDEX ix_kb_version_file ON kb_document_version (file_id, status_cd, document_id);
CREATE INDEX ix_kb_chunk_document_source ON kb_chunk (document_id, document_version);
CREATE INDEX ix_kb_chunk_resource ON kb_chunk (knowledge_resource_id, generation_id);
CREATE INDEX ix_kb_job_status ON kb_job (job_status, id);
CREATE INDEX ix_kb_job_resource ON kb_job (knowledge_resource_id, status_cd, created_at);
CREATE INDEX ix_kb_job_owner ON kb_job (owner_principal_id, status_cd, created_at);
CREATE INDEX ix_kb_generation_collection ON kb_index_generation (collection_name, vector_endpoint);
ALTER TABLE kb_document
    ADD CONSTRAINT uq_kb_document_resource UNIQUE (id, knowledge_resource_id);
ALTER TABLE kb_document_version
    ADD CONSTRAINT fk_kb_version_document_resource FOREIGN KEY (document_id, knowledge_resource_id) REFERENCES kb_document (id, knowledge_resource_id) DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE kb_chunk
    ADD CONSTRAINT fk_kb_chunk_document_resource FOREIGN KEY (document_id, knowledge_resource_id) REFERENCES kb_document (id, knowledge_resource_id);
ALTER TABLE kb_job
    ADD CONSTRAINT fk_kb_job_document_resource FOREIGN KEY (document_id, knowledge_resource_id) REFERENCES kb_document (id, knowledge_resource_id);
ALTER TABLE kb_document_version
    ADD CONSTRAINT uq_kb_version_file UNIQUE (document_id, source_version, file_id);
ALTER TABLE kb_chunk
    ADD CONSTRAINT fk_kb_chunk_source_file FOREIGN KEY (document_id, document_version, file_id) REFERENCES kb_document_version (document_id, source_version, file_id);
ALTER TABLE kb_index_generation
    ADD CONSTRAINT uq_kb_generation_origin UNIQUE (document_id, original_generation_id);
ALTER TABLE kb_index_generation
    ADD CONSTRAINT uq_kb_generation_source UNIQUE (document_id, source_version, id);

-- checkpoint只引用真实导入的来源版本，不以previousIndex字段补造文档历史。
ALTER TABLE kb_document
    ADD CONSTRAINT fk_kb_document_previous_source FOREIGN KEY (id, previous_source_version) REFERENCES kb_document_version (document_id, source_version) DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE kb_document
    ADD CONSTRAINT fk_kb_document_previous_source_file FOREIGN KEY (id, previous_source_version, previous_file_id) REFERENCES kb_document_version (document_id, source_version, file_id) DEFERRABLE INITIALLY DEFERRED;

-- ===== 002 constraints/60-graph.sql =====
-- 图谱的端点、历史版本和来源均通过同图复合键约束；无物理删除级联。
ALTER TABLE graph_source
    ADD CONSTRAINT ck_graph_source_kind CHECK (source_kind IN ('TEXT', 'DOCUMENT'));
ALTER TABLE graph_source
    ADD CONSTRAINT uq_graph_source_origin UNIQUE (graph_resource_id, source_kind, origin_id);
ALTER TABLE graph_source
    ADD CONSTRAINT uq_graph_source_graph UNIQUE (graph_resource_id, id);
ALTER TABLE graph_source_snapshot
    ADD CONSTRAINT uq_graph_snapshot_graph UNIQUE (graph_resource_id, id);
ALTER TABLE graph_extraction
    ADD CONSTRAINT uq_graph_extraction_graph UNIQUE (graph_resource_id, id);
ALTER TABLE graph_entity
    ADD CONSTRAINT uq_graph_entity_graph UNIQUE (graph_resource_id, id);
ALTER TABLE graph_relation
    ADD CONSTRAINT uq_graph_relation_graph UNIQUE (graph_resource_id, id);
ALTER TABLE graph_entity_version
    ADD CONSTRAINT uq_graph_entity_version UNIQUE (entity_id, version_no);
ALTER TABLE graph_entity_version
    ADD CONSTRAINT uq_graph_entity_version_graph UNIQUE (graph_resource_id, entity_id, version_no);
ALTER TABLE graph_relation_version
    ADD CONSTRAINT uq_graph_relation_version UNIQUE (relation_id, version_no);
ALTER TABLE graph_relation_version
    ADD CONSTRAINT uq_graph_relation_version_graph UNIQUE (graph_resource_id, relation_id, version_no);
ALTER TABLE graph_entity_source
    ADD CONSTRAINT uq_graph_entity_source UNIQUE (entity_id, entity_version, source_snapshot_id);
ALTER TABLE graph_relation_source
    ADD CONSTRAINT uq_graph_relation_source UNIQUE (relation_id, relation_version, source_snapshot_id);
ALTER TABLE graph_extraction_source
    ADD CONSTRAINT uq_graph_extraction_source UNIQUE (extraction_id, source_snapshot_id);
ALTER TABLE graph_source
    ADD CONSTRAINT fk_graph_source_resource FOREIGN KEY (graph_resource_id) REFERENCES asset_resource (id);
ALTER TABLE graph_source
    ADD CONSTRAINT fk_graph_source_document FOREIGN KEY (document_id) REFERENCES kb_document (id);
ALTER TABLE graph_source_snapshot
    ADD CONSTRAINT fk_graph_snapshot_source FOREIGN KEY (graph_resource_id, source_id) REFERENCES graph_source (graph_resource_id, id);
ALTER TABLE graph_source_snapshot
    ADD CONSTRAINT fk_graph_snapshot_file FOREIGN KEY (file_id) REFERENCES file_object (id);
ALTER TABLE graph_source_snapshot
    ADD CONSTRAINT fk_graph_snapshot_document_source FOREIGN KEY (document_id, source_version) REFERENCES kb_document_version (document_id, source_version);
ALTER TABLE graph_source_snapshot
    ADD CONSTRAINT fk_graph_snapshot_generation FOREIGN KEY (document_id, generation_id) REFERENCES kb_index_generation (document_id, id);
ALTER TABLE graph_extraction
    ADD CONSTRAINT fk_graph_extraction_resource FOREIGN KEY (graph_resource_id) REFERENCES asset_resource (id);
ALTER TABLE graph_extraction
    ADD CONSTRAINT fk_graph_extraction_owner FOREIGN KEY (owner_principal_id) REFERENCES iam_principal (id);
ALTER TABLE graph_extraction
    ADD CONSTRAINT fk_graph_extraction_model FOREIGN KEY (model_resource_id) REFERENCES asset_resource (id);
ALTER TABLE graph_extraction
    ADD CONSTRAINT fk_graph_extraction_revision FOREIGN KEY (model_revision_id) REFERENCES asset_revision (id);
ALTER TABLE graph_entity
    ADD CONSTRAINT fk_graph_entity_resource FOREIGN KEY (graph_resource_id) REFERENCES asset_resource (id);
ALTER TABLE graph_entity
    ADD CONSTRAINT fk_graph_entity_extraction FOREIGN KEY (graph_resource_id, extraction_id) REFERENCES graph_extraction (graph_resource_id, id) DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE graph_relation
    ADD CONSTRAINT fk_graph_relation_resource FOREIGN KEY (graph_resource_id) REFERENCES asset_resource (id);
ALTER TABLE graph_relation
    ADD CONSTRAINT fk_graph_relation_from FOREIGN KEY (graph_resource_id, from_entity_id) REFERENCES graph_entity (graph_resource_id, id);
ALTER TABLE graph_relation
    ADD CONSTRAINT fk_graph_relation_to FOREIGN KEY (graph_resource_id, to_entity_id) REFERENCES graph_entity (graph_resource_id, id);
ALTER TABLE graph_relation
    ADD CONSTRAINT fk_graph_relation_extraction FOREIGN KEY (graph_resource_id, extraction_id) REFERENCES graph_extraction (graph_resource_id, id) DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE graph_entity_version
    ADD CONSTRAINT fk_graph_entity_version_parent FOREIGN KEY (graph_resource_id, entity_id) REFERENCES graph_entity (graph_resource_id, id);
ALTER TABLE graph_relation_version
    ADD CONSTRAINT fk_graph_relation_version_parent FOREIGN KEY (graph_resource_id, relation_id) REFERENCES graph_relation (graph_resource_id, id);
ALTER TABLE graph_relation_version
    ADD CONSTRAINT fk_graph_relation_version_from FOREIGN KEY (graph_resource_id, from_entity_id) REFERENCES graph_entity (graph_resource_id, id);
ALTER TABLE graph_relation_version
    ADD CONSTRAINT fk_graph_relation_version_to FOREIGN KEY (graph_resource_id, to_entity_id) REFERENCES graph_entity (graph_resource_id, id);
ALTER TABLE graph_entity_source
    ADD CONSTRAINT fk_graph_entity_source_version FOREIGN KEY (graph_resource_id, entity_id, entity_version) REFERENCES graph_entity_version (graph_resource_id, entity_id, version_no);
ALTER TABLE graph_entity_source
    ADD CONSTRAINT fk_graph_entity_source_snapshot FOREIGN KEY (graph_resource_id, source_snapshot_id) REFERENCES graph_source_snapshot (graph_resource_id, id);
ALTER TABLE graph_relation_source
    ADD CONSTRAINT fk_graph_relation_source_version FOREIGN KEY (graph_resource_id, relation_id, relation_version) REFERENCES graph_relation_version (graph_resource_id, relation_id, version_no);
ALTER TABLE graph_relation_source
    ADD CONSTRAINT fk_graph_relation_source_snapshot FOREIGN KEY (graph_resource_id, source_snapshot_id) REFERENCES graph_source_snapshot (graph_resource_id, id);
ALTER TABLE graph_extraction_source
    ADD CONSTRAINT fk_graph_extraction_source_parent FOREIGN KEY (graph_resource_id, extraction_id) REFERENCES graph_extraction (graph_resource_id, id);
ALTER TABLE graph_extraction_source
    ADD CONSTRAINT fk_graph_extraction_source_snapshot FOREIGN KEY (graph_resource_id, source_snapshot_id) REFERENCES graph_source_snapshot (graph_resource_id, id);
CREATE INDEX ix_graph_entity_name ON graph_entity (graph_resource_id, entity_type, status_cd, id);
CREATE INDEX ix_graph_relation_from ON graph_relation (graph_resource_id, from_entity_id);
CREATE INDEX ix_graph_relation_to ON graph_relation (graph_resource_id, to_entity_id);
CREATE INDEX ix_graph_source_hash ON graph_source (graph_resource_id, source_kind, content_hash);
CREATE INDEX ix_graph_entity_source_snapshot ON graph_entity_source (source_snapshot_id);
CREATE INDEX ix_graph_relation_source_snapshot ON graph_relation_source (source_snapshot_id);
CREATE INDEX ix_graph_extraction_source_snapshot ON graph_extraction_source (source_snapshot_id);
CREATE INDEX ix_graph_extraction_status ON graph_extraction (graph_resource_id, extraction_status, id);
ALTER TABLE graph_entity_version
    ADD CONSTRAINT fk_graph_entity_version_extraction FOREIGN KEY (graph_resource_id, extraction_id) REFERENCES graph_extraction (graph_resource_id, id) DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE graph_relation_version
    ADD CONSTRAINT fk_graph_relation_version_extraction FOREIGN KEY (graph_resource_id, extraction_id) REFERENCES graph_extraction (graph_resource_id, id) DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE graph_source_snapshot
    ADD CONSTRAINT fk_graph_snapshot_document_file FOREIGN KEY (document_id, source_version, file_id) REFERENCES kb_document_version (document_id, source_version, file_id);
ALTER TABLE graph_source
    ADD CONSTRAINT ck_graph_source_document_kind CHECK ((source_kind = 'TEXT' AND document_id IS NULL) OR
                                                        (source_kind = 'DOCUMENT' AND document_id IS NOT NULL));
ALTER TABLE graph_source_snapshot
    ADD CONSTRAINT fk_graph_snapshot_source_generation FOREIGN KEY (document_id, source_version, generation_id) REFERENCES kb_index_generation (document_id, source_version, id);

-- ===== 002 constraints/65-memory.sql =====
-- 个人记忆关系和补偿队列索引；遗忘后的源ID及真实向量清理位置继续保留。
ALTER TABLE personal_memory
    ADD CONSTRAINT personal_memory_owner_fk FOREIGN KEY (owner_principal_id) REFERENCES iam_principal (id);
ALTER TABLE personal_memory
    ADD CONSTRAINT personal_memory_model_fk FOREIGN KEY (embedding_model_id) REFERENCES asset_resource (id);
ALTER TABLE personal_memory
    ADD CONSTRAINT personal_memory_revision_fk FOREIGN KEY (embedding_model_id, embedding_revision_id) REFERENCES asset_revision (resource_id, id);
ALTER TABLE memory_tag
    ADD CONSTRAINT memory_tag_memory_fk FOREIGN KEY (memory_id) REFERENCES personal_memory (id);
ALTER TABLE memory_audit
    ADD CONSTRAINT memory_audit_memory_fk FOREIGN KEY (memory_id) REFERENCES personal_memory (id);
ALTER TABLE memory_audit
    ADD CONSTRAINT memory_audit_owner_fk FOREIGN KEY (owner_principal_id) REFERENCES iam_principal (id);
ALTER TABLE memory_audit
    ADD CONSTRAINT memory_audit_source_ck CHECK (memory_id IS NULL OR memory_id = source_memory_id);
ALTER TABLE memory_vector_job
    ADD CONSTRAINT memory_vector_job_memory_fk FOREIGN KEY (memory_id) REFERENCES personal_memory (id);
ALTER TABLE memory_vector_job
    ADD CONSTRAINT memory_vector_job_owner_fk FOREIGN KEY (owner_principal_id) REFERENCES iam_principal (id);
ALTER TABLE memory_vector_job
    ADD CONSTRAINT memory_vector_job_model_fk FOREIGN KEY (embedding_model_id) REFERENCES asset_resource (id);
ALTER TABLE memory_vector_job
    ADD CONSTRAINT memory_vector_job_revision_fk FOREIGN KEY (embedding_model_id, embedding_revision_id) REFERENCES asset_revision (resource_id, id);
ALTER TABLE memory_vector_job
    ADD CONSTRAINT memory_vector_job_source_ck CHECK (memory_id IS NULL OR memory_id = source_memory_id);
CREATE INDEX personal_memory_owner_idx ON personal_memory (owner_principal_id, status_cd, memory_status, index_status,
                                                           created_at, id);
CREATE INDEX personal_memory_model_idx ON personal_memory (embedding_model_id, embedding_revision_id);
CREATE INDEX personal_memory_content_time_idx ON personal_memory (owner_principal_id, content_updated_at, id);
CREATE INDEX memory_vector_job_due_idx ON memory_vector_job (job_status, next_attempt_at, created_at, id) WHERE status_cd='VALID';
CREATE INDEX memory_vector_job_owner_idx ON memory_vector_job (owner_principal_id, status_cd, created_at, id);
CREATE INDEX memory_vector_job_memory_idx ON memory_vector_job (source_memory_id, status_cd, job_status);
CREATE INDEX memory_vector_job_memory_fk_idx ON memory_vector_job (memory_id);
CREATE INDEX memory_vector_job_model_idx ON memory_vector_job (embedding_model_id, embedding_revision_id);
CREATE INDEX memory_audit_memory_idx ON memory_audit (source_memory_id, status_cd, occurred_at, id);
CREATE INDEX memory_audit_memory_fk_idx ON memory_audit (memory_id);
CREATE INDEX memory_audit_owner_idx ON memory_audit (owner_principal_id, occurred_at, id);

-- ===== 002 constraints/70-metering.sql =====
-- 第二阶段建立跨域外键；先完成全部 create 和历史数据预检。
ALTER TABLE meter_model_call
    ADD CONSTRAINT meter_model_call_run_id_fk FOREIGN KEY (run_id) REFERENCES runtime_run (id);
ALTER TABLE meter_model_call
    ADD CONSTRAINT meter_model_call_principal_id_fk FOREIGN KEY (principal_id) REFERENCES iam_principal (id);
ALTER TABLE meter_model_call
    ADD CONSTRAINT meter_model_call_api_key_id_fk FOREIGN KEY (api_key_id) REFERENCES open_api_key (id);
ALTER TABLE meter_model_call
    ADD CONSTRAINT meter_model_call_model_resource_id_fk FOREIGN KEY (model_resource_id) REFERENCES asset_resource (id);
ALTER TABLE meter_call_org
    ADD CONSTRAINT meter_call_org_call_id_fk FOREIGN KEY (call_id) REFERENCES meter_model_call (id);
ALTER TABLE meter_call_quota
    ADD CONSTRAINT meter_call_quota_call_id_fk FOREIGN KEY (call_id) REFERENCES meter_model_call (id);
ALTER TABLE meter_call_quota
    ADD CONSTRAINT meter_call_quota_quota_id_fk FOREIGN KEY (quota_id) REFERENCES meter_quota_rule (id);
ALTER TABLE meter_quota_rule
    ADD CONSTRAINT meter_quota_rule_subject_principal_id_fk FOREIGN KEY (subject_principal_id) REFERENCES iam_principal (id);
ALTER TABLE meter_quota_rule
    ADD CONSTRAINT meter_quota_rule_subject_org_id_fk FOREIGN KEY (subject_org_id) REFERENCES iam_org (id);
ALTER TABLE meter_quota_rule
    ADD CONSTRAINT meter_quota_rule_model_resource_id_fk FOREIGN KEY (model_resource_id) REFERENCES asset_resource (id);
ALTER TABLE meter_quota_rule
    ADD CONSTRAINT meter_quota_rule_created_by_fk FOREIGN KEY (created_by) REFERENCES iam_principal (id);
ALTER TABLE meter_model_call
    ADD CONSTRAINT meter_model_call_model_resource_id_model_revision_id_fk FOREIGN KEY (model_resource_id, model_revision_id) REFERENCES asset_revision (resource_id, id);
ALTER TABLE meter_model_call
    ADD CONSTRAINT meter_model_call_call_uq UNIQUE (call_id);
ALTER TABLE meter_quota_rule
    ADD CONSTRAINT meter_quota_subject_ck CHECK ((subject_type = 'GLOBAL' AND subject_principal_id IS NULL AND
                                                  subject_org_id IS NULL) OR
                                                 (subject_type = 'USER' AND subject_principal_id IS NOT NULL AND
                                                  subject_org_id IS NULL) OR
                                                 (subject_type = 'ORG' AND subject_principal_id IS NULL AND
                                                  subject_org_id IS NOT NULL));
ALTER TABLE meter_model_call
    ADD CONSTRAINT meter_model_call_input_tokens_ck CHECK (input_tokens IS NULL OR input_tokens >= 0);
ALTER TABLE meter_model_call
    ADD CONSTRAINT meter_model_call_output_tokens_ck CHECK (output_tokens IS NULL OR output_tokens >= 0);
ALTER TABLE meter_model_call
    ADD CONSTRAINT meter_model_call_total_tokens_ck CHECK (total_tokens IS NULL OR total_tokens >= 0);
CREATE INDEX meter_call_api_time_idx ON meter_model_call (api_key_id, started_at, id);
CREATE INDEX meter_call_principal_time_idx ON meter_model_call (principal_id, started_at, id);
CREATE INDEX meter_call_model_time_idx ON meter_model_call (model_resource_id, capability, started_at);
CREATE INDEX meter_call_api_request_idx ON meter_model_call (api_key_id, request_id);
CREATE INDEX meter_call_run_idx ON meter_model_call (run_id);
CREATE INDEX meter_call_org_reverse_idx ON meter_call_org (org_id, call_id);
CREATE INDEX meter_quota_subject_idx ON meter_quota_rule (subject_type, subject_principal_id, subject_org_id);

-- ===== 002 constraints/80-operations.sql =====
-- 治理域第二阶段：目标实体建立并完成引用预检后执行，不删除任何源表。
ALTER TABLE ops_audit_org
    ADD CONSTRAINT ops_audit_org_event_fk FOREIGN KEY (audit_id) REFERENCES ops_audit_event (id);
ALTER TABLE ops_audit_chain_head
    ADD CONSTRAINT ops_audit_head_event_fk FOREIGN KEY (audit_event_id) REFERENCES ops_audit_event (id);
ALTER TABLE ops_audit_event
    ADD CONSTRAINT ops_audit_event_run_fk FOREIGN KEY (run_id) REFERENCES runtime_run (id);
-- actor_ref、resource_ref和org_id是历史原值，不补造当前用户、资源和组织。
-- request_id不强制引用旁路HTTP审计，避免影响成功业务。

-- ===== 002 constraints/90-agent-metadata.sql =====
-- Agent角色仅允许主Agent、子Agent或历史空值；头像引用文件元数据主键。
DO $$
BEGIN IF NOT EXISTS (
    SELECT 1 FROM pg_constraint
    WHERE conname = 'agent_definition_agent_role_ck'
      AND conrelid = 'agent_definition'::regclass
  ) THEN
ALTER TABLE agent_definition
    ADD CONSTRAINT agent_definition_agent_role_ck
        CHECK (agent_role IS NULL OR agent_role IN ('MAIN', 'SUB'));
END IF;
IF NOT EXISTS (
    SELECT 1 FROM pg_constraint
    WHERE conname = 'agent_definition_avatar_file_fk'
      AND conrelid = 'agent_definition'::regclass
  ) THEN
ALTER TABLE agent_definition
    ADD CONSTRAINT agent_definition_avatar_file_fk
        FOREIGN KEY (avatar_file_id) REFERENCES file_object (id);
END IF;
END;
$$;

-- ===== 002 constraints/91-bundle-menus.sql =====
-- 增量约束使用PostgreSQL9.2系统目录检查，不改变旧迁移文件摘要。
DO $$
BEGIN IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname='auth_bundle_menu_bundle_fk' AND conrelid='auth_bundle_menu'::regclass) THEN
ALTER TABLE auth_bundle_menu
    ADD CONSTRAINT auth_bundle_menu_bundle_fk FOREIGN KEY (bundle_id) REFERENCES auth_resource_bundle (id);
END IF;
END;
$$;

-- ===== 002 constraints/93-platform-roles.sql =====
-- 平台角色关系约束，所有领域建表后执行。
ALTER TABLE auth_role
    ADD CONSTRAINT auth_role_created_by_fk FOREIGN KEY (created_by) REFERENCES iam_principal (id);
ALTER TABLE auth_role_assignment
    ADD CONSTRAINT auth_role_assignment_role_id_fk FOREIGN KEY (role_id) REFERENCES auth_role (id);
ALTER TABLE auth_role_assignment
    ADD CONSTRAINT auth_role_assignment_subject_user_id_fk FOREIGN KEY (subject_user_id) REFERENCES iam_user (id);
ALTER TABLE auth_role_assignment
    ADD CONSTRAINT auth_role_assignment_subject_org_id_fk FOREIGN KEY (subject_org_id) REFERENCES iam_org (id);
ALTER TABLE auth_role_assignment
    ADD CONSTRAINT auth_role_assignment_granted_by_fk FOREIGN KEY (granted_by) REFERENCES iam_principal (id);
ALTER TABLE auth_role_capability
    ADD CONSTRAINT auth_role_capability_role_id_fk FOREIGN KEY (role_id) REFERENCES auth_role (id);
ALTER TABLE auth_role_bundle
    ADD CONSTRAINT auth_role_bundle_role_id_fk FOREIGN KEY (role_id) REFERENCES auth_role (id);
ALTER TABLE auth_role_bundle
    ADD CONSTRAINT auth_role_bundle_bundle_id_fk FOREIGN KEY (bundle_id) REFERENCES auth_resource_bundle (id);
ALTER TABLE auth_role_bundle_action
    ADD CONSTRAINT auth_role_bundle_action_parent_fk FOREIGN KEY (role_id, bundle_id) REFERENCES auth_role_bundle (role_id, bundle_id);

-- ===== 当前增量 005_conversational_creation.sql（仅结构） =====
CREATE TABLE runtime_creation_proposal
(
    id                      VARCHAR(240) PRIMARY KEY,
    owner_principal_id      VARCHAR(240) NOT NULL REFERENCES iam_principal (id),
    session_id              VARCHAR(240) NOT NULL REFERENCES chat_session (id),
    run_id                  VARCHAR(240) NOT NULL UNIQUE REFERENCES runtime_run (id),
    active_run_id           VARCHAR(240) NOT NULL UNIQUE REFERENCES runtime_run (id),
    interaction_id          VARCHAR(240) REFERENCES runtime_interaction (id),
    surface_id              VARCHAR(240) NOT NULL,
    resource_type           VARCHAR(40)  NOT NULL,
    revision                BIGINT       NOT NULL,
    proposal_hash           VARCHAR(64)  NOT NULL,
    phase                   VARCHAR(80)  NOT NULL,
    proposal_data           TEXT         NOT NULL,
    confirmed_revision      BIGINT,
    confirmation_request_id TEXT,
    row_version             BIGINT       NOT NULL DEFAULT 1,
    status_cd               VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT creation_proposal_type_ck CHECK (resource_type IN ('AGENT', 'TOOL', 'KNOWLEDGE', 'SKILL', 'SCHEDULE')),
    CONSTRAINT creation_proposal_phase_ck CHECK (phase IN
                                                 ('COLLECTING', 'WAITING_CONFIRMATION', 'EXECUTING', 'COMPLETED',
                                                  'PARTIAL', 'FAILED', 'INTERRUPTED', 'CANCELLED')),
    CONSTRAINT creation_proposal_revision_ck CHECK (revision > 0),
    CONSTRAINT creation_proposal_status_ck CHECK (status_cd IN ('VALID', 'DELETED'))
);
CREATE INDEX creation_proposal_owner_session_ix ON runtime_creation_proposal (owner_principal_id, session_id);
CREATE TABLE runtime_creation_step
(
    id                   VARCHAR(240) PRIMARY KEY,
    proposal_id          VARCHAR(240) NOT NULL REFERENCES runtime_creation_proposal (id),
    step_key             VARCHAR(240) NOT NULL,
    confirmed_revision   BIGINT,
    payload_hash         VARCHAR(64),
    last_business_run_id VARCHAR(240) REFERENCES runtime_run (id),
    operation_kind       VARCHAR(40)  NOT NULL,
    resource_type        VARCHAR(40)  NOT NULL,
    step_status          VARCHAR(80)  NOT NULL,
    target_id            VARCHAR(240),
    target_version_id    VARCHAR(240),
    document_id          VARCHAR(240),
    job_id               VARCHAR(240),
    error_code           VARCHAR(80),
    result_data          TEXT         NOT NULL,
    row_version          BIGINT       NOT NULL DEFAULT 1,
    status_cd            VARCHAR(12)  NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT creation_step_key_uq UNIQUE (proposal_id, step_key),
    CONSTRAINT creation_step_operation_ck CHECK (operation_kind IN
                                                 ('CREATE_RESOURCE', 'IMPORT_SKILL', 'ATTACH_KNOWLEDGE',
                                                  'SAVE_SCHEDULE')),
    CONSTRAINT creation_step_state_ck CHECK (step_status IN
                                             ('PLANNED', 'RUNNING', 'SUCCEEDED', 'FAILED', 'SKIPPED', 'CANCELLED')),
    CONSTRAINT creation_step_status_ck CHECK (status_cd IN ('VALID', 'DELETED'))
);

-- ===== 当前增量 006_creation_interaction_relation.sql（仅结构） =====
ALTER TABLE runtime_creation_proposal
    ADD CONSTRAINT creation_proposal_owner_uq UNIQUE (id, owner_principal_id);

ALTER TABLE runtime_interaction
    ADD COLUMN interaction_kind VARCHAR(20) NOT NULL DEFAULT 'WORKFLOW';
ALTER TABLE runtime_interaction
    ADD COLUMN creation_proposal_id VARCHAR(240);
ALTER TABLE runtime_interaction
    ADD COLUMN creation_revision BIGINT;
ALTER TABLE runtime_interaction
    ALTER COLUMN node_id DROP NOT NULL;

ALTER TABLE runtime_interaction
    ADD CONSTRAINT interaction_relation_kind_ck CHECK (
        (interaction_kind = 'WORKFLOW' AND node_id IS NOT NULL
            AND creation_proposal_id IS NULL AND creation_revision IS NULL)
            OR
        (interaction_kind = 'CREATION' AND node_id IS NULL
            AND creation_proposal_id IS NOT NULL AND creation_revision IS NOT NULL AND creation_revision > 0)
        );
ALTER TABLE runtime_interaction
    ADD CONSTRAINT interaction_creation_proposal_owner_fk
        FOREIGN KEY (creation_proposal_id, owner_principal_id)
            REFERENCES runtime_creation_proposal (id, owner_principal_id);
CREATE INDEX interaction_creation_proposal_request_ix
    ON runtime_interaction (creation_proposal_id, response_request_id) WHERE interaction_kind='CREATION' AND status_cd='VALID';

-- ===== 当前增量 007_userhub_identity.sql（仅结构） =====
-- 用户中心真实人员与部门资料增量；兼容 PostgreSQL 9.2。
-- 部署方须先核验目标库并设置正确 search_path；本文件不在现有002执行器的扫描范围。
-- 保留现有主键、外键、iam_user_org组合键及墓碑；不迁移模拟ID，不分配平台角色或资源权限。
-- 旧行新增同步时间保持NULL，须经真实同步后才能进入在线人员或有效部门目录。
ALTER TABLE iam_user
    ADD COLUMN user_name      TEXT,
    ADD COLUMN work_no        TEXT,
    ADD COLUMN phone          TEXT,
    ADD COLUMN email          TEXT,
    ADD COLUMN tel_phone      TEXT,
    ADD COLUMN sex            TEXT,
    ADD COLUMN state          TEXT,
    ADD COLUMN deleted        INTEGER,
    ADD COLUMN company_ids    TEXT,
    ADD COLUMN company_names  TEXT,
    ADD COLUMN position_ids   TEXT,
    ADD COLUMN position_names TEXT,
    ADD COLUMN profile_synced_at TIMESTAMPTZ,
    ADD COLUMN membership_synced_at TIMESTAMPTZ,
ALTER
COLUMN enabled
SET DEFAULT FALSE,
    DROP COLUMN identity_source,
DROP
COLUMN source_present,
    DROP
COLUMN last_verified_at;

COMMENT ON COLUMN iam_user.user_name IS '用户中心账号原值';
COMMENT ON COLUMN iam_user.work_no IS '用户中心工号原值';
COMMENT ON COLUMN iam_user.phone IS '用户中心手机号码';
COMMENT ON COLUMN iam_user.email IS '用户中心电子邮箱';
COMMENT ON COLUMN iam_user.tel_phone IS '用户中心固定电话';
COMMENT ON COLUMN iam_user.sex IS '用户中心性别原值';
COMMENT ON COLUMN iam_user.state IS '用户中心人员状态原值，不直接推导平台权限';
COMMENT ON COLUMN iam_user.deleted IS '用户中心人员删除标记原值，允许空值；不同于本地status_cd墓碑';
COMMENT ON COLUMN iam_user.company_ids IS '用户中心公司ID原始元资料，不自动建立组织关系';
COMMENT ON COLUMN iam_user.company_names IS '用户中心公司名称原始元资料';
COMMENT ON COLUMN iam_user.position_ids IS '用户中心岗位ID原始元资料，不映射平台角色';
COMMENT ON COLUMN iam_user.position_names IS '用户中心岗位名称原始元资料';
COMMENT ON COLUMN iam_user.profile_synced_at IS '最后一次成功回写真实人员资料的时间；NULL表示尚未真实同步';
COMMENT ON COLUMN iam_user.membership_synced_at IS '最后一次明确替换真实部门成员关系的时间；缺失部门信息时保留';
COMMENT ON COLUMN iam_user.enabled IS '平台人员启用状态；本次用户中心接口只返回有效人员，成功查到后由同步入口显式启用';

ALTER TABLE iam_org
    ADD COLUMN code              TEXT,
    ADD COLUMN company_id        TEXT,
    ADD COLUMN company_name      TEXT,
    ADD COLUMN parent_name       TEXT,
    ADD COLUMN description       TEXT,
    ADD COLUMN full_name         TEXT,
    ADD COLUMN state             TEXT,
    ADD COLUMN level             BIGINT,
    ADD COLUMN is_leaf           INTEGER,
    ADD COLUMN deleted           INTEGER,
    ADD COLUMN enabled           BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN directory_present BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN synced_at TIMESTAMPTZ,
    ADD COLUMN sync_batch VARCHAR (240);

COMMENT ON COLUMN iam_org.code IS '用户中心部门编码原值';
COMMENT ON COLUMN iam_org.company_id IS '用户中心所属公司ID原始元资料，不自造组织或父节点';
COMMENT ON COLUMN iam_org.company_name IS '用户中心所属公司名称原始元资料';
COMMENT ON COLUMN iam_org.parent_name IS '用户中心父部门名称原值，父子关系仍由parent_id外键维护';
COMMENT ON COLUMN iam_org.description IS '用户中心部门说明';
COMMENT ON COLUMN iam_org.full_name IS '用户中心部门全称';
COMMENT ON COLUMN iam_org.state IS '用户中心部门状态原值';
COMMENT ON COLUMN iam_org.level IS '用户中心部门层级原值，允许空值';
COMMENT ON COLUMN iam_org.is_leaf IS '用户中心叶节点标记原值，允许空值';
COMMENT ON COLUMN iam_org.deleted IS '用户中心部门删除标记原值，允许空值；不同于本地status_cd墓碑';
COMMENT ON COLUMN iam_org.enabled IS '部门启用状态，仅由成功同步显式设置；新增及历史部门默认停用';
COMMENT ON COLUMN iam_org.directory_present IS '部门是否仍在可信目录中；完整非空批次未返回时设为FALSE';
COMMENT ON COLUMN iam_org.synced_at IS '部门真实资料最后成功同步时间；NULL表示尚未真实同步';
COMMENT ON COLUMN iam_org.sync_batch IS '部门最后成功写入的完整目录批次或补查批次标识';
COMMENT ON TABLE iam_user_org IS '真实人员部门成员关系；沿用组合主键、外键与逻辑墓碑，当前每位人员按一个部门ID同步';

-- 与本地目录稳定分页一致；不为未经真实同步的历史模拟行建立在线目录索引项。
CREATE INDEX iam_user_synced_directory_idx ON iam_user (created_at, id) WHERE status_cd = 'VALID' AND profile_synced_at IS NOT NULL;
CREATE INDEX iam_org_synced_directory_idx ON iam_org (created_at, id) WHERE status_cd = 'VALID' AND enabled AND directory_present AND synced_at IS NOT NULL;

-- ===== 当前增量 008_knowledge_chunk_strategy.sql（仅结构） =====
-- 知识库分块策略增量；兼容 PostgreSQL 9.2。
-- 先核验目标库、应用版本和 search_path；002 执行器及应用启动不自动应用本文件。
-- 新库执行既有初始化后仍需本增量；不修改已应用的002材料。
ALTER TABLE knowledge_base_definition
    ADD COLUMN chunk_strategy VARCHAR(32);
ALTER TABLE kb_index_generation
    ADD COLUMN chunk_strategy VARCHAR(32);
ALTER TABLE kb_document
    ADD COLUMN previous_chunk_strategy VARCHAR(32);

COMMENT ON COLUMN knowledge_base_definition.chunk_strategy IS '分块策略：GENERAL固定长度、RECURSIVE递归文本、HEADING章节结构；NULL保留历史缺省GENERAL';
COMMENT ON COLUMN kb_index_generation.chunk_strategy IS '本代实际执行的分块策略快照；历史NULL按GENERAL解释，不回填或改写旧代';
COMMENT ON COLUMN kb_document.previous_chunk_strategy IS 'previousIndex.indexSettings.chunkStrategy的类型化checkpoint；存在性使用原位图末尾新增位';

-- ===== 当前增量 009_knowledge_vector_connection.sql（仅结构） =====
-- 知识库默认/自定义向量连接；兼容 PostgreSQL 9.2。
-- 先核验目标库、search_path、备份与008已应用；启动不会自动执行本文件。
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

-- ===== 当前增量 010_knowledge_parent_child_chunking.sql（仅结构） =====
-- 父子分块的类型化配置、索引代次快照及chunk关系；兼容 PostgreSQL 9.2。
-- 先核验目标库、search_path、备份与前序增量；应用启动不会自动执行本文件。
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

-- ===== 当前增量 011_knowledge_project_policy.sql（仅结构） =====
-- 知识库固定策略与不可变投资项目归属；兼容 PostgreSQL 9.2。
-- 先核验目标库、search_path、备份及008/009/010已应用；启动不会自动执行本文件。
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

-- ===== 当前增量 012_knowledge_policy_resource.sql（仅结构） =====
-- 知识策略资源固定代码持久化增量；兼容 PostgreSQL 9.2。
-- 先核验目标库、search_path、备份及前置策略增量已应用；启动不会自动执行本文件。
-- policy_type 已在当前 002 create/20-assets.sql 的 tool_definition 中声明，此处只补约束和说明。

ALTER TABLE tool_definition
    ADD CONSTRAINT tool_policy_type_check
        CHECK (policy_type IS NULL OR policy_type IN ('PLATFORM_ONLY', 'INVESTMENT_PROJECT_V1'));

COMMENT ON COLUMN tool_definition.policy_type IS 'KNOWLEDGE_POLICY资源的服务端固定策略代码；普通工具保持NULL';

-- ===== 当前增量 013_external_auth.sql（仅结构） =====
-- 013：统一外部票据认证（本文件已将兼容性 UPDATE 移至运行 DML）。兼容 PostgreSQL 9.2；在007之后，核对既有008至012增量，启用新版本前审阅执行。
-- 不在002执行器扫描范围。所有凭证原文仍由平台凭证库管理。
ALTER TABLE iam_user
    ADD COLUMN profile_source VARCHAR(20) NOT NULL DEFAULT 'USERHUB';
ALTER TABLE iam_user
    ADD COLUMN last_login_connector_code VARCHAR(80);
ALTER TABLE iam_user
    ADD COLUMN last_login_entry_code VARCHAR(80);
ALTER TABLE iam_user
    ADD COLUMN last_login_at TIMESTAMPTZ;
ALTER TABLE iam_user
    ADD CONSTRAINT iam_user_profile_source_ck CHECK (profile_source IN ('USERHUB', 'LOCAL', 'AUTH_CONNECTOR'));
ALTER TABLE iam_org
    ADD COLUMN directory_source VARCHAR(20) NOT NULL DEFAULT 'USERHUB';
ALTER TABLE iam_org
    ADD CONSTRAINT iam_org_directory_source_ck CHECK (directory_source IN ('USERHUB', 'AUTH_CONNECTOR'));
COMMENT ON COLUMN iam_user.profile_source IS '主要资料来源；外部用户不伪造用户中心同步时间';
COMMENT ON COLUMN iam_org.directory_source IS '目录维护来源；用户中心全量同步不标记外部目录缺席';

CREATE TABLE auth_connector
(
    id                        VARCHAR(240) PRIMARY KEY,
    code                      VARCHAR(80)  NOT NULL UNIQUE,
    name                      VARCHAR(160) NOT NULL,
    enabled                   BOOLEAN      NOT NULL,
    verify_url                TEXT         NOT NULL,
    http_method               VARCHAR(8)   NOT NULL CHECK (http_method IN ('GET', 'POST')),
    service_auth              VARCHAR(12)  NOT NULL CHECK (service_auth IN ('NONE', 'HEADER')),
    credential_ref            VARCHAR(160),
    auth_header               VARCHAR(80),
    auth_prefix               VARCHAR(80),
    adapter_type              VARCHAR(80)  NOT NULL,
    request_location          VARCHAR(12)  NOT NULL CHECK (request_location IN ('JSON', 'FORM', 'QUERY', 'HEADER', 'COOKIE')),
    ticket_field              VARCHAR(80)  NOT NULL,
    request_fields_json       TEXT         NOT NULL DEFAULT '{}',
    response_mapping_json     TEXT         NOT NULL DEFAULT '{}',
    timeout_seconds           INTEGER      NOT NULL CHECK (timeout_seconds BETWEEN 1 AND 30),
    organization_binding_mode VARCHAR(20)  NOT NULL CHECK (organization_binding_mode IN ('NEW_ROOT', 'EXISTING_ORG')),
    bound_external_org_id     VARCHAR(240) NOT NULL,
    root_org_id               VARCHAR(240) NOT NULL REFERENCES iam_org (id),
    status_cd                 VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version               BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE auth_entry
(
    id                    VARCHAR(240) PRIMARY KEY,
    connector_id          VARCHAR(240) NOT NULL REFERENCES auth_connector (id),
    enabled               BOOLEAN      NOT NULL,
    credential_location   VARCHAR(12)  NOT NULL CHECK (credential_location IN ('QUERY', 'HEADER', 'COOKIE', 'FORM', 'JSON')),
    credential_name       VARCHAR(80)  NOT NULL,
    default_target        VARCHAR(500) NOT NULL,
    target_allowlist_json TEXT         NOT NULL,
    status_cd             VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version           BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE auth_external_identity
(
    id                  VARCHAR(240) PRIMARY KEY,
    connector_id        VARCHAR(240) NOT NULL REFERENCES auth_connector (id),
    external_subject_id VARCHAR(240) NOT NULL,
    platform_user_id    VARCHAR(240) NOT NULL REFERENCES iam_user (id),
    enabled             BOOLEAN      NOT NULL,
    last_login_at TIMESTAMPTZ NOT NULL,
    status_cd           VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version         BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE auth_external_org
(
    id              VARCHAR(240) PRIMARY KEY,
    connector_id    VARCHAR(240) NOT NULL REFERENCES auth_connector (id),
    external_org_id VARCHAR(240) NOT NULL,
    platform_org_id VARCHAR(240) NOT NULL REFERENCES iam_org (id),
    status_cd       VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version     BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE auth_login_event
(
    id           VARCHAR(240) PRIMARY KEY,
    connector_id VARCHAR(240),
    entry_code   VARCHAR(80) NOT NULL,
    user_id      VARCHAR(240),
    session_id   VARCHAR(240),
    outcome      VARCHAR(16) NOT NULL CHECK (outcome IN ('SUCCESS', 'FAILED', 'REUSED')),
    error_code   VARCHAR(80) NOT NULL,
    request_id   VARCHAR(80) NOT NULL,
    trace_id     VARCHAR(80) NOT NULL,
    duration_ms  BIGINT      NOT NULL,
    status_cd    VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version  BIGINT      NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE auth_config_event
(
    id          VARCHAR(240) PRIMARY KEY,
    actor_id    VARCHAR(240) NOT NULL REFERENCES iam_principal (id),
    entity_type VARCHAR(40)  NOT NULL,
    entity_id   VARCHAR(240) NOT NULL,
    before_json TEXT         NOT NULL,
    after_json  TEXT         NOT NULL,
    status_cd   VARCHAR(12)  NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version BIGINT       NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE UNIQUE INDEX auth_connector_root_uq ON auth_connector (root_org_id) WHERE enabled AND status_cd='VALID';
CREATE UNIQUE INDEX auth_external_identity_subject_uq ON auth_external_identity (connector_id, external_subject_id);
CREATE UNIQUE INDEX auth_external_org_subject_uq ON auth_external_org (connector_id, external_org_id);
CREATE INDEX auth_external_identity_user_ix ON auth_external_identity (platform_user_id);
CREATE INDEX auth_login_event_time_ix ON auth_login_event (created_at DESC, id);
CREATE INDEX auth_login_event_source_ix ON auth_login_event (connector_id, entry_code, created_at);
CREATE TABLE auth_ticket_use
(
    connector_id  VARCHAR(240) NOT NULL REFERENCES auth_connector (id),
    ticket_digest VARCHAR(64)  NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (connector_id, ticket_digest)
);
COMMENT ON TABLE auth_ticket_use IS '仅保存已消费票据SHA256摘要，防止本地重复签发；无票据原文';
ALTER TABLE iam_login_session
    ADD COLUMN auth_connector_id VARCHAR(240) REFERENCES auth_connector (id);
ALTER TABLE iam_login_session
    ADD COLUMN auth_entry_id VARCHAR(240) REFERENCES auth_entry (id);
ALTER TABLE iam_login_session
    ADD COLUMN external_identity_id VARCHAR(240) REFERENCES auth_external_identity (id);

-- ===== 当前增量 014_external_auth_business_adapters.sql（仅结构） =====
-- 014：业务标识由数据库登记，鉴权和协议由业务适配器代码负责。
-- 在013之后、部署新Mapper之前审阅执行；不在002自动扫描范围。
-- 删除的旧鉴权/映射配置不再由平台读取，执行前备份；历史配置审计不改写。
CREATE TABLE auth_business_system
(
    id VARCHAR(80) PRIMARY KEY CHECK (id ~ '^[a-z][a-z0-9-]{0,79}$'
) ,
 name VARCHAR(160) NOT NULL,
 status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
 row_version BIGINT NOT NULL DEFAULT 1,
 created_at TIMESTAMPTZ NOT NULL,
 updated_at TIMESTAMPTZ NOT NULL
);
COMMENT
ON TABLE auth_business_system IS '业务认证接入目录；通过受审阅SQL登记，无前台新增接口；id须对应同名代码适配器';
-- 业务目录初始化 INSERT 已移至 newplatform_runtime_dml.sql。
ALTER TABLE auth_connector
    ADD CONSTRAINT auth_connector_business_fk FOREIGN KEY (code) REFERENCES auth_business_system (id);
ALTER TABLE auth_connector
    ADD CONSTRAINT auth_connector_business_id_ck CHECK (id = code);
ALTER TABLE auth_connector
    ALTER COLUMN organization_binding_mode SET DEFAULT 'NEW_ROOT';
ALTER TABLE auth_connector
    DROP
        COLUMN http_method,
    DROP
        COLUMN service_auth,
    DROP
        COLUMN credential_ref,
    DROP
        COLUMN auth_header,
    DROP
        COLUMN auth_prefix,
    DROP
        COLUMN adapter_type,
    DROP
        COLUMN request_location,
    DROP
        COLUMN ticket_field,
    DROP
        COLUMN request_fields_json,
    DROP
        COLUMN response_mapping_json,
    DROP
        COLUMN bound_external_org_id;
COMMENT
ON TABLE auth_connector IS '业务连接配置；鉴权与协议参数按code分发代码适配器，首次有效组织根由auth_external_org固定';

-- ===== 015 附件迁移台账与金属逐页报告 =====
CREATE TABLE kb_attachment_target
(
    source_kind           VARCHAR(12)  NOT NULL CHECK (source_kind IN ('PROJECT', 'GLOBAL', 'MIMS')),
    target_key            VARCHAR(240) NOT NULL,
    knowledge_resource_id VARCHAR(240) NOT NULL REFERENCES asset_resource (id),
    cursor_time           VARCHAR(19),
    created_at            TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (source_kind, target_key)
);
COMMENT ON TABLE kb_attachment_target IS '附件重建稳定目标；项目用编码，不按展示名重复建库';

CREATE TABLE kb_attachment_original
(
    id                    VARCHAR(240) PRIMARY KEY,
    knowledge_resource_id VARCHAR(240) NOT NULL REFERENCES asset_resource (id),
    sha256                VARCHAR(64)  NOT NULL CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    size_bytes            BIGINT       NOT NULL CHECK (size_bytes > 0),
    file_id               VARCHAR(240) NOT NULL UNIQUE,
    document_id           VARCHAR(240),
    created_at            TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (knowledge_resource_id, sha256, size_bytes),
    UNIQUE (id, knowledge_resource_id, file_id)
);
COMMENT ON TABLE kb_attachment_original IS '目标库内按SHA-256及大小唯一预留原件；先存file_id再写原件，document_id仅用于全局同内容共索引';
COMMENT ON COLUMN kb_attachment_original.file_id IS '预留时文件元数据尚未存在；不设即时外键，后续版本行校验真实file_object';

CREATE TABLE kb_attachment_source
(
    id                    VARCHAR(240) PRIMARY KEY,
    knowledge_resource_id VARCHAR(240) NOT NULL REFERENCES asset_resource (id),
    source_key            VARCHAR(64)  NOT NULL CHECK (source_key ~ '^[0-9a-f]{64}$'),
    source_kind           VARCHAR(12)  NOT NULL CHECK (source_kind IN ('PROJECT', 'GLOBAL', 'MIMS')),
    current_revision      BIGINT       NOT NULL DEFAULT 0 CHECK (current_revision >= 0),
    active                BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at            TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at            TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (knowledge_resource_id, source_key),
    UNIQUE (id, knowledge_resource_id, source_kind)
);
COMMENT ON TABLE kb_attachment_source IS '按库唯一的来源键；项目含项目阶段完整节点路径，全局含类别及ID或完整URL，金属用外部字符串ID';

CREATE TABLE kb_attachment_source_version
(
    source_id             VARCHAR(240) NOT NULL,
    revision              BIGINT       NOT NULL CHECK (revision > 0),
    knowledge_resource_id VARCHAR(240) NOT NULL,
    source_kind           VARCHAR(12)  NOT NULL,
    original_id           VARCHAR(240) NOT NULL,
    file_id               VARCHAR(240) NOT NULL REFERENCES file_object (id),
    document_id           VARCHAR(240) NOT NULL,
    source_version        BIGINT       NOT NULL CHECK (source_version > 0),
    job_id                VARCHAR(240) NOT NULL REFERENCES kb_job (id),
    sha256                VARCHAR(64)  NOT NULL,
    size_bytes            BIGINT       NOT NULL CHECK (size_bytes > 0),
    etag                  TEXT         NOT NULL DEFAULT '',
    project_id            TEXT,
    project_name          TEXT,
    stage_code            INTEGER,
    stage_name            TEXT,
    node_name             TEXT,
    external_id           TEXT,
    source_path           TEXT,
    category              TEXT,
    file_name             TEXT,
    source_updated_at     TEXT,
    created_at            TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (source_id, revision),
    FOREIGN KEY (source_id, knowledge_resource_id, source_kind) REFERENCES kb_attachment_source (id, knowledge_resource_id, source_kind),
    FOREIGN KEY (original_id, knowledge_resource_id, file_id) REFERENCES kb_attachment_original (id, knowledge_resource_id, file_id),
    FOREIGN KEY (document_id, knowledge_resource_id) REFERENCES kb_document (id, knowledge_resource_id),
    FOREIGN KEY (document_id, source_version, file_id) REFERENCES kb_document_version (document_id, source_version, file_id)
);
COMMENT ON TABLE kb_attachment_source_version IS '来源属性及知识文档版本同事务冻结；来源修订与文档source_version分开，重复取件不递增文档版本';
CREATE INDEX kb_attachment_source_version_document_idx ON kb_attachment_source_version (knowledge_resource_id, document_id, source_version);
ALTER TABLE kb_attachment_source
    ADD CONSTRAINT kb_attachment_source_current_fk
        FOREIGN KEY (id, current_revision) REFERENCES kb_attachment_source_version (source_id, revision) DEFERRABLE INITIALLY DEFERRED;

CREATE TABLE kb_metal_page_report
(
    document_id           VARCHAR(160)     NOT NULL,
    source_version        BIGINT           NOT NULL,
    page_number           INTEGER          NOT NULL,
    vision_model_id       VARCHAR(160)     NOT NULL,
    model_version         VARCHAR(80)      NOT NULL,
    prompt_hash           VARCHAR(64)      NOT NULL,
    knowledge_resource_id VARCHAR(160)     NOT NULL,
    file_id               VARCHAR(160)     NOT NULL,
    source_hash           VARCHAR(64)      NOT NULL,
    original_filename     TEXT             NOT NULL,
    page_count            INTEGER          NOT NULL,
    provider_model        TEXT             NOT NULL,
    pipeline_version      VARCHAR(80)      NOT NULL,
    prompt_version        VARCHAR(80)      NOT NULL,
    overview_max_edge     INTEGER          NOT NULL,
    region_dpi            INTEGER          NOT NULL,
    region_max_edge       INTEGER          NOT NULL,
    overlap_ratio         DOUBLE PRECISION NOT NULL,
    images_per_request    INTEGER          NOT NULL,
    direct_text           BOOLEAN          NOT NULL,
    report_markdown       TEXT             NOT NULL,
    report_hash           VARCHAR(64)      NOT NULL,
    validation_status     VARCHAR(80)      NOT NULL,
    manifest_json         TEXT             NOT NULL,
    created_at            TIMESTAMPTZ      NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (document_id, source_version, page_number, vision_model_id, model_version, prompt_hash),
    FOREIGN KEY (document_id, knowledge_resource_id) REFERENCES kb_document (id, knowledge_resource_id),
    FOREIGN KEY (document_id, source_version, file_id) REFERENCES kb_document_version (document_id, source_version, file_id)
);
COMMENT ON TABLE kb_metal_page_report IS '金属原件逐页识读报告及模型提示词版本；固定字段类型化，manifest_json仅保存区域证据和图片动态清单';

-- 016_system_http_schedules.sql：内置HTTP计划及执行回执。
ALTER TABLE auto_schedule
    ADD COLUMN target_type VARCHAR(80) NOT NULL DEFAULT 'RUN';
ALTER TABLE auto_schedule
    ADD COLUMN system_managed BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE auto_schedule
    ALTER COLUMN entry_resource_id DROP NOT NULL;
ALTER TABLE auto_schedule
    ADD CONSTRAINT auto_schedule_target_ck CHECK (
        (target_type = 'RUN' AND system_managed = FALSE AND entry_resource_id IS NOT NULL
            AND id NOT IN ('system-investment-attachments', 'system-metal-attachments'))
            OR (target_type = 'HTTP' AND system_managed = TRUE AND entry_resource_id IS NULL
            AND id IN ('system-investment-attachments', 'system-metal-attachments'))
        );
ALTER TABLE auto_schedule
    ADD CONSTRAINT auto_schedule_id_target_uq UNIQUE (id, target_type);
COMMENT ON COLUMN auto_schedule.target_type IS 'RUN沿用发布入口；HTTP仅允许服务端登记的固定内置目标';
COMMENT ON COLUMN auto_schedule.system_managed IS '系统管理计划仅人类平台管理员可见及触发，禁止客户端维护';

ALTER TABLE auto_trigger
    ADD COLUMN target_type VARCHAR(80) NOT NULL DEFAULT 'RUN';
ALTER TABLE auto_trigger
    ADD COLUMN summary TEXT;
ALTER TABLE auto_trigger
    ADD COLUMN started_at TIMESTAMPTZ;
ALTER TABLE auto_trigger
    ADD COLUMN finished_at TIMESTAMPTZ;
ALTER TABLE auto_trigger
    ALTER COLUMN entry_resource_id DROP NOT NULL;
ALTER TABLE auto_trigger
    ADD CONSTRAINT auto_trigger_target_ck CHECK (
        (target_type = 'RUN' AND entry_resource_id IS NOT NULL)
            OR (target_type = 'HTTP' AND entry_resource_id IS NULL AND run_id IS NULL
            AND schedule_id IN ('system-investment-attachments', 'system-metal-attachments'))
        );
ALTER TABLE auto_trigger
    ADD CONSTRAINT auto_trigger_schedule_target_fk
        FOREIGN KEY (schedule_id, target_type) REFERENCES auto_schedule (id, target_type);
COMMENT ON COLUMN auto_trigger.summary IS '可展示的简短执行摘要；不保存内部认证头或业务正文';


COMMIT;
