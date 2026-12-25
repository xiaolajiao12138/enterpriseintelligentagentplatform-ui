-- 个人记忆、标签、审计与向量补偿；PostgreSQL 9.2.4。
CREATE TABLE personal_memory (
    id VARCHAR(240) NOT NULL,
    row_version BIGINT NOT NULL DEFAULT 1,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    owner_principal_id VARCHAR(240) NOT NULL,
    content TEXT NOT NULL,
    content_hash CHAR(64) NOT NULL,
    content_revision_token TEXT NOT NULL,
    content_updated_at TIMESTAMPTZ NOT NULL,
    memory_status VARCHAR(80) NOT NULL,
    index_status VARCHAR(80) ,
    vector_collection TEXT ,
    vector_dimension INTEGER ,
    embedding_model_id VARCHAR(240) ,
    embedding_revision_id VARCHAR(240) ,
    embedding_model_version BIGINT ,
    vector_endpoint TEXT ,
    vector_credential_ref TEXT ,
    memory_created_at_iso TEXT,
    memory_updated_at_iso TEXT,
    content_updated_at_iso TEXT,
    CONSTRAINT personal_memory_pk PRIMARY KEY (id),
    CONSTRAINT personal_memory_status_cd_ck CHECK (status_cd IN ('VALID','DELETED'))
);
COMMENT ON TABLE personal_memory IS '个人显式记忆与独立内容修订';
CREATE TABLE memory_audit (
    id VARCHAR(240) NOT NULL,
    row_version BIGINT NOT NULL DEFAULT 1,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    memory_id VARCHAR(240) ,
    source_memory_id VARCHAR(240) NOT NULL,
    owner_principal_id VARCHAR(240) NOT NULL,
    action_code VARCHAR(80) NOT NULL,
    content_hash CHAR(64) ,
    occurred_at TIMESTAMPTZ NOT NULL,
    occurred_at_iso TEXT,
    CONSTRAINT memory_audit_pk PRIMARY KEY (id),
    CONSTRAINT memory_audit_status_cd_ck CHECK (status_cd IN ('VALID','DELETED'))
);
COMMENT ON TABLE memory_audit IS '仅存动作及摘要的记忆审计';
CREATE TABLE memory_vector_job (
    id VARCHAR(240) NOT NULL,
    row_version BIGINT NOT NULL DEFAULT 1,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    memory_id VARCHAR(240) ,
    source_memory_id VARCHAR(240) NOT NULL,
    owner_principal_id VARCHAR(240) ,
    operation VARCHAR(80) NOT NULL,
    job_status VARCHAR(80) NOT NULL,
    attempts INTEGER NOT NULL,
    next_attempt_at TIMESTAMPTZ ,
    vector_collection TEXT ,
    vector_endpoint TEXT ,
    vector_credential_ref TEXT ,
    embedding_model_id VARCHAR(240) ,
    embedding_revision_id VARCHAR(240) ,
    embedding_model_version BIGINT ,
    vector_dimension INTEGER ,
    expected_content_hash CHAR(64) ,
    expected_content_revision_token TEXT ,
    error_code VARCHAR(80) ,
    error_message TEXT ,
    job_created_at_iso TEXT,
    state_updated_at_iso TEXT,
    next_attempt_at_iso TEXT,
    CONSTRAINT memory_vector_job_pk PRIMARY KEY (id),
    CONSTRAINT memory_vector_job_status_cd_ck CHECK (status_cd IN ('VALID','DELETED'))
);
COMMENT ON TABLE memory_vector_job IS '冻结向量落点与期望内容修订的补偿任务';

CREATE TABLE memory_tag (
    memory_id VARCHAR(240) NOT NULL,
    tag TEXT NOT NULL,
    ordinal INTEGER NOT NULL DEFAULT 0,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    row_version BIGINT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT memory_tag_pk PRIMARY KEY(memory_id,ordinal),
    CONSTRAINT memory_tag_status_cd_ck CHECK(status_cd IN ('VALID','DELETED'))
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
