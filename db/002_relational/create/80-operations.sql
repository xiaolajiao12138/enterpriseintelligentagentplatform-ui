-- 治理域第一阶段：确定实体、组织事实和索引；外键在constraints阶段执行。

CREATE TABLE ops_audit_event (
    id VARCHAR(240) PRIMARY KEY,
    actor_ref TEXT NOT NULL,
    run_id VARCHAR(240),
    execution_ref TEXT,
    resource_ref TEXT,
    api_key_id VARCHAR(240),
    request_id VARCHAR(240),
    module VARCHAR(80) NOT NULL,
    action_code VARCHAR(80) NOT NULL,
    occurred_at TIMESTAMPTZ NOT NULL,
    duration_ms BIGINT,
    error_code VARCHAR(80),
    error_type TEXT,
    tool_name TEXT,
    details TEXT NOT NULL,
    body_field_mask INTEGER NOT NULL,
    chain_sequence BIGINT,
    previous_hash TEXT,
    event_hash CHAR(64),
    hash_format_version INTEGER,
    hash_body_json TEXT,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
    row_version BIGINT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT ops_audit_chain_fields_ck CHECK (
        (chain_sequence IS NULL AND previous_hash IS NULL AND event_hash IS NULL AND hash_format_version IS NULL AND hash_body_json IS NULL)
        OR (chain_sequence IS NOT NULL AND previous_hash IS NOT NULL AND event_hash IS NOT NULL AND hash_format_version IS NOT NULL AND hash_body_json IS NOT NULL)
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

CREATE TABLE ops_audit_chain_head (
    id VARCHAR(240) PRIMARY KEY,
    sequence BIGINT NOT NULL,
    hash TEXT NOT NULL,
    audit_event_id VARCHAR(240) NOT NULL,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
    row_version BIGINT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

COMMENT ON TABLE ops_audit_chain_head IS '治理领域明确实体：AuditHead，保留原标识版本时间和墓碑';

COMMENT ON COLUMN ops_audit_chain_head.sequence IS '治理字段：sequence';

COMMENT ON COLUMN ops_audit_chain_head.hash IS '治理字段：hash';

COMMENT ON COLUMN ops_audit_chain_head.audit_event_id IS '治理字段：auditEventId';

CREATE TABLE ops_retention_policy (
    id VARCHAR(240) PRIMARY KEY,
    maintained_by_ref TEXT,
    session_days INTEGER NOT NULL,
    file_days INTEGER NOT NULL,
    knowledge_days INTEGER NOT NULL,
    usage_days INTEGER NOT NULL,
    audit_days INTEGER NOT NULL,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
    row_version BIGINT NOT NULL DEFAULT 1,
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

CREATE TABLE ops_archive (
    id VARCHAR(240) PRIMARY KEY,
    source_domain VARCHAR(80) NOT NULL,
    source_kind VARCHAR(80) NOT NULL,
    source_id VARCHAR(240) NOT NULL,
    source_version BIGINT NOT NULL,
    owner_ref TEXT,
    resource_ref TEXT,
    anchor_at TIMESTAMPTZ,
    archived_at TIMESTAMPTZ,
    content_hash VARCHAR(64) NOT NULL,
    archive_path TEXT NOT NULL,
    archive_status VARCHAR(80) NOT NULL,
    error_code VARCHAR(80),
    original_data_retained BOOLEAN NOT NULL,
    source_format VARCHAR(80) NOT NULL,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
    row_version BIGINT NOT NULL DEFAULT 1,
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

CREATE TABLE ops_audit_org (
    audit_id VARCHAR(240) NOT NULL,
    org_id VARCHAR(240) NOT NULL,
    ordinal INTEGER NOT NULL,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
    row_version BIGINT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (audit_id,org_id),
    UNIQUE (audit_id,ordinal)
);

COMMENT ON TABLE ops_audit_org IS '审计发生时组织事实，保留组织原值及数组顺序';

COMMENT ON COLUMN ops_audit_event.hash_body_json IS '原脱敏摘要对象和精确时间字符串，禁止重签旧链';

COMMENT ON COLUMN ops_archive.source_kind IS '明确的源实体类别，不作为动态表名';

COMMENT ON COLUMN ops_archive.archived_at IS '原归档完成时间，不以通用更新时间替代';

COMMENT ON COLUMN ops_retention_policy.maintained_by_ref IS '原策略owner，保存维护者历史归属';

CREATE INDEX ops_audit_event_time_idx ON ops_audit_event (occurred_at,id);

CREATE INDEX ops_audit_event_action_idx ON ops_audit_event (module,action_code,occurred_at);

CREATE INDEX ops_audit_event_actor_idx ON ops_audit_event (actor_ref,occurred_at);

CREATE INDEX ops_audit_event_request_idx ON ops_audit_event (request_id);

CREATE INDEX ops_audit_event_run_idx ON ops_audit_event (run_id);

CREATE UNIQUE INDEX ops_audit_chain_sequence_uq ON ops_audit_event (chain_sequence) WHERE chain_sequence IS NOT NULL;

CREATE INDEX ops_audit_org_org_idx ON ops_audit_org (org_id,audit_id);

CREATE INDEX ops_archive_source_idx ON ops_archive (source_domain,source_kind,source_id,source_version);
