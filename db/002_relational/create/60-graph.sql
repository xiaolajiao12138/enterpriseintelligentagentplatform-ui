-- 图谱来源、固定快照、实体关系及各自版本和来源关联。 PostgreSQL 9.2.4。

CREATE TABLE graph_source (
    id VARCHAR(240) PRIMARY KEY,
    graph_resource_id VARCHAR(240) NOT NULL,
    owner_principal_id VARCHAR(240),
    source_kind VARCHAR(80) NOT NULL,
    origin_id VARCHAR(240) NOT NULL,
    document_id VARCHAR(240),
    origin_resource_id VARCHAR(240),
    content_text TEXT,
    content_hash VARCHAR(64),
    source_version BIGINT,
    source_created_at TIMESTAMPTZ,
    source_created_at_iso TEXT,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    row_version BIGINT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CHECK (status_cd IN ('VALID','DELETED'))
);
COMMENT ON TABLE graph_source IS 'Source领域实体及原记录版本、时间、逻辑墓碑';
COMMENT ON COLUMN graph_source.source_created_at_iso IS '业务创建时间原String，保留纳秒和时区表达；缺失不补造';

CREATE TABLE graph_source_snapshot (
    id VARCHAR(240) PRIMARY KEY,
    document_id VARCHAR(240),
    source_id VARCHAR(240) NOT NULL,
    graph_resource_id VARCHAR(240) NOT NULL,
    source_version BIGINT,
    file_id VARCHAR(240),
    generation_id VARCHAR(240),
    original_generation_id VARCHAR(240),
    content_hash VARCHAR(64),
    snapshot_state VARCHAR(80) NOT NULL,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    row_version BIGINT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CHECK (status_cd IN ('VALID','DELETED'))
);
COMMENT ON TABLE graph_source_snapshot IS 'Snapshot领域实体及原记录版本、时间、逻辑墓碑';

CREATE TABLE graph_extraction (
    id VARCHAR(240) PRIMARY KEY,
    graph_resource_id VARCHAR(240) NOT NULL,
    owner_principal_id VARCHAR(240),
    extraction_status VARCHAR(80) NOT NULL,
    model_resource_id VARCHAR(240),
    model_revision_id VARCHAR(240),
    model_version BIGINT,
    execution_ref TEXT,
    source_hash VARCHAR(64),
    started_at TIMESTAMPTZ,
    completed_at TIMESTAMPTZ,
    error_code VARCHAR(80),
    error_message TEXT,
    legacy_failure_shape BOOLEAN NOT NULL DEFAULT FALSE,
    projection_fields BIGINT NOT NULL DEFAULT 0,
    source_created_at_text TEXT,
    source_completed_at_text TEXT,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    row_version BIGINT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CHECK (status_cd IN ('VALID','DELETED'))
);
COMMENT ON TABLE graph_extraction IS 'Extraction领域实体及原记录版本、时间、逻辑墓碑';

CREATE TABLE graph_entity (
    id VARCHAR(240) PRIMARY KEY,
    graph_resource_id VARCHAR(240) NOT NULL,
    owner_principal_id VARCHAR(240),
    name TEXT,
    entity_type VARCHAR(80),
    properties_json TEXT,
    extraction_id VARCHAR(240),
    entity_version BIGINT NOT NULL,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    row_version BIGINT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CHECK (status_cd IN ('VALID','DELETED'))
);
COMMENT ON TABLE graph_entity IS 'Entity领域实体及原记录版本、时间、逻辑墓碑';

CREATE TABLE graph_entity_version (
    id VARCHAR(240) PRIMARY KEY,
    entity_id VARCHAR(240) NOT NULL,
    graph_resource_id VARCHAR(240) NOT NULL,
    owner_principal_id VARCHAR(240),
    version_no BIGINT NOT NULL,
    name TEXT,
    entity_type VARCHAR(80),
    properties_json TEXT,
    extraction_id VARCHAR(240),
    archived BOOLEAN NOT NULL DEFAULT FALSE,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    row_version BIGINT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CHECK (status_cd IN ('VALID','DELETED'))
);
COMMENT ON TABLE graph_entity_version IS 'EntityVersion领域实体及原记录版本、时间、逻辑墓碑';

CREATE TABLE graph_relation (
    id VARCHAR(240) PRIMARY KEY,
    graph_resource_id VARCHAR(240) NOT NULL,
    owner_principal_id VARCHAR(240),
    from_entity_id VARCHAR(240) NOT NULL,
    to_entity_id VARCHAR(240) NOT NULL,
    name TEXT,
    relation_type VARCHAR(80),
    properties_json TEXT,
    extraction_id VARCHAR(240),
    relation_version BIGINT NOT NULL,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    row_version BIGINT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CHECK (status_cd IN ('VALID','DELETED'))
);
COMMENT ON TABLE graph_relation IS 'Relation领域实体及原记录版本、时间、逻辑墓碑';

CREATE TABLE graph_relation_version (
    id VARCHAR(240) PRIMARY KEY,
    relation_id VARCHAR(240) NOT NULL,
    graph_resource_id VARCHAR(240) NOT NULL,
    owner_principal_id VARCHAR(240),
    version_no BIGINT NOT NULL,
    from_entity_id VARCHAR(240) NOT NULL,
    to_entity_id VARCHAR(240) NOT NULL,
    name TEXT,
    relation_type VARCHAR(80),
    properties_json TEXT,
    extraction_id VARCHAR(240),
    archived BOOLEAN NOT NULL DEFAULT FALSE,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    row_version BIGINT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CHECK (status_cd IN ('VALID','DELETED'))
);
COMMENT ON TABLE graph_relation_version IS 'RelationVersion领域实体及原记录版本、时间、逻辑墓碑';

CREATE TABLE graph_entity_source (
    id VARCHAR(240) PRIMARY KEY,
    entity_id VARCHAR(240) NOT NULL,
    entity_version BIGINT NOT NULL,
    source_snapshot_id VARCHAR(240) NOT NULL,
    graph_resource_id VARCHAR(240) NOT NULL,
    ordinal INTEGER NOT NULL,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    row_version BIGINT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CHECK (status_cd IN ('VALID','DELETED'))
);
COMMENT ON TABLE graph_entity_source IS 'EntitySource领域实体及原记录版本、时间、逻辑墓碑';

CREATE TABLE graph_relation_source (
    id VARCHAR(240) PRIMARY KEY,
    relation_id VARCHAR(240) NOT NULL,
    relation_version BIGINT NOT NULL,
    source_snapshot_id VARCHAR(240) NOT NULL,
    graph_resource_id VARCHAR(240) NOT NULL,
    ordinal INTEGER NOT NULL,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    row_version BIGINT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CHECK (status_cd IN ('VALID','DELETED'))
);
COMMENT ON TABLE graph_relation_source IS 'RelationSource领域实体及原记录版本、时间、逻辑墓碑';

CREATE TABLE graph_extraction_source (
    id VARCHAR(240) PRIMARY KEY,
    extraction_id VARCHAR(240) NOT NULL,
    source_snapshot_id VARCHAR(240) NOT NULL,
    graph_resource_id VARCHAR(240) NOT NULL,
    ordinal INTEGER NOT NULL,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    row_version BIGINT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CHECK (status_cd IN ('VALID','DELETED'))
);
COMMENT ON TABLE graph_extraction_source IS 'ExtractionSource领域实体及原记录版本、时间、逻辑墓碑';
