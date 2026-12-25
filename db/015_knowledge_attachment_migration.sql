-- 015：附件重建的稳定目标、按库原件、业务来源及版本台账。
-- PostgreSQL 9.2；在014之后、部署附件迁移Mapper之前审阅执行。
-- 本文件不在schema.py的002扫描范围；不导入旧向量、业务附件或迁移目标实例。
BEGIN;
SET LOCAL search_path TO newplatform;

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

COMMIT;
