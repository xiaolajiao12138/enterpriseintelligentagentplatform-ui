-- 运行关系模型：PostgreSQL 9.2.4；外键在 constraints 阶段建立。
CREATE TABLE chat_session (
    id VARCHAR(240) NOT NULL,
    owner_principal_id VARCHAR(240) NOT NULL,
    entry_resource_id VARCHAR(240),
    title TEXT NOT NULL,
    opened_at TIMESTAMPTZ,
    row_version BIGINT NOT NULL DEFAULT 1,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT chat_session_status_ck CHECK (status_cd IN ('VALID','DELETED')),
    PRIMARY KEY (id)
);
COMMENT ON TABLE chat_session IS 'Session：结构化领域实体及关系';
CREATE TABLE runtime_run (
    id VARCHAR(240) NOT NULL,
    session_id VARCHAR(240) NOT NULL,
    owner_principal_id VARCHAR(240) NOT NULL,
    entry_resource_id VARCHAR(240) NOT NULL,
    api_key_id VARCHAR(240),
    request_id VARCHAR(240),
    client_request_id TEXT,
    execution_mode VARCHAR(80) NOT NULL,
    run_status VARCHAR(80) NOT NULL,
    last_sequence BIGINT NOT NULL,
    cancel_requested BOOLEAN NOT NULL,
    input_text TEXT NOT NULL,
    result_data TEXT NOT NULL,
    accepted_at TIMESTAMPTZ NOT NULL,
    started_at TIMESTAMPTZ,
    finished_at TIMESTAMPTZ,
    error_code VARCHAR(80),
    business_updated_at TIMESTAMPTZ,
    row_version BIGINT NOT NULL DEFAULT 1,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT runtime_run_status_ck CHECK (status_cd IN ('VALID','DELETED')),
    PRIMARY KEY (id)
);
COMMENT ON TABLE runtime_run IS 'Run：结构化领域实体及关系';
CREATE TABLE chat_message (
    id VARCHAR(240) NOT NULL,
    owner_principal_id VARCHAR(240) NOT NULL,
    session_id VARCHAR(240) NOT NULL,
    run_id VARCHAR(240),
    role VARCHAR(80) NOT NULL,
    content TEXT NOT NULL,
    sent_at TIMESTAMPTZ NOT NULL,
    row_version BIGINT NOT NULL DEFAULT 1,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT chat_message_status_ck CHECK (status_cd IN ('VALID','DELETED')),
    PRIMARY KEY (id)
);
COMMENT ON TABLE chat_message IS 'Message：结构化领域实体及关系';
CREATE TABLE runtime_event (
    id VARCHAR(240) NOT NULL,
    owner_principal_id VARCHAR(240) NOT NULL,
    run_id VARCHAR(240) NOT NULL,
    session_id VARCHAR(240) NOT NULL,
    sequence BIGINT NOT NULL,
    event_type VARCHAR(80) NOT NULL,
    node_id VARCHAR(240),
    resource_id VARCHAR(240),
    occurred_at TIMESTAMPTZ NOT NULL,
    event_data TEXT NOT NULL,
    row_version BIGINT NOT NULL DEFAULT 1,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT runtime_event_status_ck CHECK (status_cd IN ('VALID','DELETED')),
    PRIMARY KEY (id)
);
COMMENT ON TABLE runtime_event IS 'Event：结构化领域实体及关系';
CREATE TABLE runtime_interaction (
    id VARCHAR(240) NOT NULL,
    owner_principal_id VARCHAR(240) NOT NULL,
    run_id VARCHAR(240) NOT NULL,
    node_id VARCHAR(240) NOT NULL,
    interaction_status VARCHAR(80) NOT NULL,
    prompt_text TEXT,
    -- 人工输入字段定义，使用 JSON 文本保留字段数组及显式 null。
    input_fields TEXT,
    input_schema TEXT,
    form_schema TEXT,
    result_schema TEXT,
    timeout_seconds BIGINT,
    expires_at TIMESTAMPTZ,
    response_data TEXT,
    response_request_id TEXT,
    responded_at TIMESTAMPTZ,
    requested_at TIMESTAMPTZ,
    row_version BIGINT NOT NULL DEFAULT 1,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT runtime_interaction_status_ck CHECK (status_cd IN ('VALID','DELETED')),
    PRIMARY KEY (id)
);
COMMENT ON TABLE runtime_interaction IS 'Interaction：结构化领域实体及关系';
CREATE TABLE native_agent_state (
    id VARCHAR(240) NOT NULL,
    principal_ref TEXT,
    -- 单独记录 userId presence，SQL NULL 不再混同匿名 null 与源字段缺失。
    principal_ref_present BOOLEAN NOT NULL,
    session_namespace TEXT NOT NULL,
    state_key TEXT NOT NULL,
    state_version BIGINT,
    serialization_version INTEGER,
    value_kind VARCHAR(80) NOT NULL,
    state_json TEXT,
    native_deleted BOOLEAN NOT NULL,
    row_version BIGINT NOT NULL DEFAULT 1,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT native_agent_state_status_ck CHECK (status_cd IN ('VALID','DELETED')),
    PRIMARY KEY (id)
);
COMMENT ON TABLE native_agent_state IS 'AgentState：结构化领域实体及关系';
CREATE TABLE native_store_entry (
    id VARCHAR(240) NOT NULL,
    namespace_json TEXT NOT NULL,
    namespace_hash CHAR(64) NOT NULL,
    item_key TEXT NOT NULL,
    store_version BIGINT,
    serialization_version INTEGER,
    value_json TEXT,
    native_deleted BOOLEAN NOT NULL,
    row_version BIGINT NOT NULL DEFAULT 1,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT native_store_entry_status_ck CHECK (status_cd IN ('VALID','DELETED')),
    PRIMARY KEY (id)
);
COMMENT ON TABLE native_store_entry IS 'NativeFile：结构化领域实体及关系';
CREATE TABLE runtime_run_attachment (
    run_id VARCHAR(240) NOT NULL,
    file_id VARCHAR(240) NOT NULL,
    ordinal INTEGER NOT NULL,
    row_version BIGINT NOT NULL DEFAULT 1,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT runtime_run_attachment_status_ck CHECK (status_cd IN ('VALID','DELETED')),
    PRIMARY KEY (run_id,file_id)
);
COMMENT ON TABLE runtime_run_attachment IS 'RunAttachment：结构化领域实体及关系';
CREATE TABLE runtime_run_resource (
    run_id VARCHAR(240) NOT NULL,
    resource_id VARCHAR(240) NOT NULL,
    revision_id VARCHAR(240) NOT NULL,
    is_entry BOOLEAN NOT NULL,
    row_version BIGINT NOT NULL DEFAULT 1,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT runtime_run_resource_status_ck CHECK (status_cd IN ('VALID','DELETED')),
    PRIMARY KEY (run_id,resource_id)
);
COMMENT ON TABLE runtime_run_resource IS 'RunResource：结构化领域实体及关系';
CREATE TABLE runtime_node_run (
    run_id VARCHAR(240) NOT NULL,
    node_id VARCHAR(240) NOT NULL,
    workflow_revision_id VARCHAR(240) NOT NULL,
    node_type VARCHAR(80) NOT NULL,
    node_status VARCHAR(80) NOT NULL,
    input_data TEXT,
    output_data TEXT,
    started_at TIMESTAMPTZ,
    finished_at TIMESTAMPTZ,
    error_code VARCHAR(80),
    error_type TEXT,
    row_version BIGINT NOT NULL DEFAULT 1,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT runtime_node_run_status_ck CHECK (status_cd IN ('VALID','DELETED')),
    PRIMARY KEY (run_id,node_id)
);
COMMENT ON TABLE runtime_node_run IS 'NodeRun：结构化领域实体及关系';
CREATE TABLE native_agent_state_item (
    state_id VARCHAR(240) NOT NULL,
    ordinal INTEGER NOT NULL,
    item_json TEXT NOT NULL,
    row_version BIGINT NOT NULL DEFAULT 1,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT native_agent_state_item_status_ck CHECK (status_cd IN ('VALID','DELETED')),
    PRIMARY KEY (state_id,ordinal)
);
COMMENT ON TABLE native_agent_state_item IS 'AgentStateItem：结构化领域实体及关系';
