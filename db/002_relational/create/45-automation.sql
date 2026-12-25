-- 运行关系模型：PostgreSQL 9.2.4；外键在 constraints 阶段建立。
CREATE TABLE auto_schedule (
    id VARCHAR(240) NOT NULL,
    owner_principal_id VARCHAR(240) NOT NULL,
    entry_resource_id VARCHAR(240) NOT NULL,
    name TEXT,
    trigger_kind VARCHAR(80) NOT NULL,
    at_time TIMESTAMPTZ,
    at_input TEXT,
    interval_seconds BIGINT,
    cron_expression TEXT,
    time_zone TEXT NOT NULL,
    parameters TEXT NOT NULL,
    misfire_policy VARCHAR(80) NOT NULL,
    overlap_policy VARCHAR(80) NOT NULL,
    max_queued INTEGER,
    enabled BOOLEAN NOT NULL,
    next_at TIMESTAMPTZ,
    last_scheduled_at TIMESTAMPTZ,
    published_version BIGINT,
    scheduled_created_at TIMESTAMPTZ,
    business_updated_at TIMESTAMPTZ,
    row_version BIGINT NOT NULL DEFAULT 1,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT auto_schedule_status_ck CHECK (status_cd IN ('VALID','DELETED')),
    PRIMARY KEY (id)
);
COMMENT ON TABLE auto_schedule IS 'Schedule：结构化领域实体及关系';
CREATE TABLE auto_trigger (
    id VARCHAR(240) NOT NULL,
    owner_principal_id VARCHAR(240) NOT NULL,
    schedule_id VARCHAR(240) NOT NULL,
    entry_resource_id VARCHAR(240) NOT NULL,
    scheduled_at TIMESTAMPTZ NOT NULL,
    manual BOOLEAN NOT NULL,
    trigger_status VARCHAR(80) NOT NULL,
    reason TEXT,
    parameters TEXT NOT NULL,
    run_id VARCHAR(240),
    triggered_created_at TIMESTAMPTZ,
    business_updated_at TIMESTAMPTZ,
    row_version BIGINT NOT NULL DEFAULT 1,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT auto_trigger_status_ck CHECK (status_cd IN ('VALID','DELETED')),
    PRIMARY KEY (id)
);
COMMENT ON TABLE auto_trigger IS 'ScheduleTrigger：结构化领域实体及关系';
CREATE TABLE user_notification (
    id VARCHAR(240) NOT NULL,
    recipient_principal_id VARCHAR(240) NOT NULL,
    run_id VARCHAR(240),
    execution_ref TEXT,
    title TEXT NOT NULL,
    content TEXT NOT NULL,
    is_read BOOLEAN NOT NULL,
    quota_id VARCHAR(240),
    period_key TEXT,
    notified_at TIMESTAMPTZ,
    row_version BIGINT NOT NULL DEFAULT 1,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT user_notification_status_ck CHECK (status_cd IN ('VALID','DELETED')),
    PRIMARY KEY (id)
);
COMMENT ON TABLE user_notification IS 'Notification：结构化领域实体及关系';
CREATE TABLE auto_schedule_resource (
    schedule_id VARCHAR(240) NOT NULL,
    resource_id VARCHAR(240) NOT NULL,
    revision_id VARCHAR(240) NOT NULL,
    row_version BIGINT NOT NULL DEFAULT 1,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT auto_schedule_resource_status_ck CHECK (status_cd IN ('VALID','DELETED')),
    PRIMARY KEY (schedule_id,resource_id)
);
COMMENT ON TABLE auto_schedule_resource IS 'ScheduleResource：结构化领域实体及关系';
CREATE TABLE auto_trigger_resource (
    trigger_id VARCHAR(240) NOT NULL,
    resource_id VARCHAR(240) NOT NULL,
    revision_id VARCHAR(240) NOT NULL,
    row_version BIGINT NOT NULL DEFAULT 1,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT auto_trigger_resource_status_ck CHECK (status_cd IN ('VALID','DELETED')),
    PRIMARY KEY (trigger_id,resource_id)
);
COMMENT ON TABLE auto_trigger_resource IS 'TriggerResource：结构化领域实体及关系';
