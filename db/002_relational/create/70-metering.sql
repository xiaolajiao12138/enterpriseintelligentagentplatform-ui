-- 运行关系模型：PostgreSQL 9.2.4；外键在 constraints 阶段建立。
CREATE TABLE meter_model_call (
    id VARCHAR(240) NOT NULL,
    call_id VARCHAR(240) NOT NULL,
    principal_id VARCHAR(240) NOT NULL,
    run_id VARCHAR(240),
    execution_ref TEXT,
    api_key_id VARCHAR(240),
    request_id VARCHAR(240),
    model_resource_id VARCHAR(240) NOT NULL,
    model_revision_id VARCHAR(240),
    model_version BIGINT,
    model_name TEXT NOT NULL,
    provider_model TEXT NOT NULL,
    capability VARCHAR(80) NOT NULL,
    price_version TEXT,
    accounting_status VARCHAR(80) NOT NULL,
    outcome VARCHAR(80),
    started_at TIMESTAMPTZ NOT NULL,
    finished_at TIMESTAMPTZ,
    duration_ms BIGINT,
    input_tokens BIGINT,
    output_tokens BIGINT,
    total_tokens BIGINT,
    reserved_tokens BIGINT NOT NULL,
    input_upper_bound BIGINT,
    output_upper_bound BIGINT,
    token_bound_verified BOOLEAN NOT NULL,
    token_enforcement VARCHAR(80) NOT NULL,
    raw_usage TEXT,
    error_code VARCHAR(80),
    row_version BIGINT NOT NULL DEFAULT 1,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT meter_model_call_status_ck CHECK (status_cd IN ('VALID','DELETED')),
    PRIMARY KEY (id)
);
COMMENT ON TABLE meter_model_call IS 'Usage：结构化领域实体及关系';
CREATE TABLE meter_quota_rule (
    id VARCHAR(240) NOT NULL,
    created_by VARCHAR(240),
    subject_type VARCHAR(80) NOT NULL,
    subject_principal_id VARCHAR(240),
    subject_org_id VARCHAR(240),
    org_scope VARCHAR(80) NOT NULL,
    period_code VARCHAR(80) NOT NULL,
    model_resource_id VARCHAR(240),
    capability VARCHAR(80),
    max_calls BIGINT,
    max_concurrent BIGINT,
    max_tokens BIGINT,
    enabled BOOLEAN NOT NULL,
    enforcement VARCHAR(80) NOT NULL,
    row_version BIGINT NOT NULL DEFAULT 1,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT meter_quota_rule_status_ck CHECK (status_cd IN ('VALID','DELETED')),
    PRIMARY KEY (id)
);
COMMENT ON TABLE meter_quota_rule IS 'Quota：结构化领域实体及关系';
CREATE TABLE meter_call_org (
    call_id VARCHAR(240) NOT NULL,
    org_id VARCHAR(240) NOT NULL,
    ordinal INTEGER NOT NULL,
    row_version BIGINT NOT NULL DEFAULT 1,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT meter_call_org_status_ck CHECK (status_cd IN ('VALID','DELETED')),
    PRIMARY KEY (call_id,org_id)
);
COMMENT ON TABLE meter_call_org IS 'CallOrg：结构化领域实体及关系';
CREATE TABLE meter_call_quota (
    call_id VARCHAR(240) NOT NULL,
    quota_id VARCHAR(240) NOT NULL,
    row_version BIGINT NOT NULL DEFAULT 1,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT meter_call_quota_status_ck CHECK (status_cd IN ('VALID','DELETED')),
    PRIMARY KEY (call_id,quota_id)
);
COMMENT ON TABLE meter_call_quota IS 'CallQuota：结构化领域实体及关系';
