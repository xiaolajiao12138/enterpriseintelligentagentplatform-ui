-- 013：统一外部票据认证。兼容 PostgreSQL 9.2；在007之后，核对既有008至012增量，启用新版本前审阅执行。
-- 不在002执行器扫描范围。所有凭证原文仍由平台凭证库管理。
BEGIN;
ALTER TABLE iam_user ADD COLUMN profile_source VARCHAR(20) NOT NULL DEFAULT 'USERHUB';
ALTER TABLE iam_user ADD COLUMN last_login_connector_code VARCHAR(80);
ALTER TABLE iam_user ADD COLUMN last_login_entry_code VARCHAR(80);
ALTER TABLE iam_user ADD COLUMN last_login_at TIMESTAMPTZ;
UPDATE iam_user SET profile_source='LOCAL' WHERE id='star';
ALTER TABLE iam_user ADD CONSTRAINT iam_user_profile_source_ck CHECK (profile_source IN ('USERHUB','LOCAL','AUTH_CONNECTOR'));
ALTER TABLE iam_org ADD COLUMN directory_source VARCHAR(20) NOT NULL DEFAULT 'USERHUB';
ALTER TABLE iam_org ADD CONSTRAINT iam_org_directory_source_ck CHECK (directory_source IN ('USERHUB','AUTH_CONNECTOR'));
COMMENT ON COLUMN iam_user.profile_source IS '主要资料来源；外部用户不伪造用户中心同步时间';
COMMENT ON COLUMN iam_org.directory_source IS '目录维护来源；用户中心全量同步不标记外部目录缺席';

CREATE TABLE auth_connector (
 id VARCHAR(240) PRIMARY KEY,
 code VARCHAR(80) NOT NULL UNIQUE,
 name VARCHAR(160) NOT NULL,
 enabled BOOLEAN NOT NULL,
 verify_url TEXT NOT NULL,
 http_method VARCHAR(8) NOT NULL CHECK (http_method IN ('GET','POST')),
 service_auth VARCHAR(12) NOT NULL CHECK (service_auth IN ('NONE','HEADER')),
 credential_ref VARCHAR(160),
 auth_header VARCHAR(80),
 auth_prefix VARCHAR(80),
 adapter_type VARCHAR(80) NOT NULL,
 request_location VARCHAR(12) NOT NULL CHECK (request_location IN ('JSON','FORM','QUERY','HEADER','COOKIE')),
 ticket_field VARCHAR(80) NOT NULL,
 request_fields_json TEXT NOT NULL DEFAULT '{}',
 response_mapping_json TEXT NOT NULL DEFAULT '{}',
 timeout_seconds INTEGER NOT NULL CHECK (timeout_seconds BETWEEN 1 AND 30),
 organization_binding_mode VARCHAR(20) NOT NULL CHECK (organization_binding_mode IN ('NEW_ROOT','EXISTING_ORG')),
 bound_external_org_id VARCHAR(240) NOT NULL,
 root_org_id VARCHAR(240) NOT NULL REFERENCES iam_org(id),
 status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
 row_version BIGINT NOT NULL DEFAULT 1,
 created_at TIMESTAMPTZ NOT NULL,
 updated_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE auth_entry (
 id VARCHAR(240) PRIMARY KEY,
 connector_id VARCHAR(240) NOT NULL REFERENCES auth_connector(id),
 enabled BOOLEAN NOT NULL,
 credential_location VARCHAR(12) NOT NULL CHECK (credential_location IN ('QUERY','HEADER','COOKIE','FORM','JSON')),
 credential_name VARCHAR(80) NOT NULL,
 default_target VARCHAR(500) NOT NULL,
 target_allowlist_json TEXT NOT NULL,
 status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
 row_version BIGINT NOT NULL DEFAULT 1,
 created_at TIMESTAMPTZ NOT NULL,
 updated_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE auth_external_identity (
 id VARCHAR(240) PRIMARY KEY,
 connector_id VARCHAR(240) NOT NULL REFERENCES auth_connector(id),
 external_subject_id VARCHAR(240) NOT NULL,
 platform_user_id VARCHAR(240) NOT NULL REFERENCES iam_user(id),
 enabled BOOLEAN NOT NULL,
 last_login_at TIMESTAMPTZ NOT NULL,
 status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
 row_version BIGINT NOT NULL DEFAULT 1,
 created_at TIMESTAMPTZ NOT NULL,
 updated_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE auth_external_org (
 id VARCHAR(240) PRIMARY KEY,
 connector_id VARCHAR(240) NOT NULL REFERENCES auth_connector(id),
 external_org_id VARCHAR(240) NOT NULL,
 platform_org_id VARCHAR(240) NOT NULL REFERENCES iam_org(id),
 status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
 row_version BIGINT NOT NULL DEFAULT 1,
 created_at TIMESTAMPTZ NOT NULL,
 updated_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE auth_login_event (
 id VARCHAR(240) PRIMARY KEY,
 connector_id VARCHAR(240),
 entry_code VARCHAR(80) NOT NULL,
 user_id VARCHAR(240),
 session_id VARCHAR(240),
 outcome VARCHAR(16) NOT NULL CHECK (outcome IN ('SUCCESS','FAILED','REUSED')),
 error_code VARCHAR(80) NOT NULL,
 request_id VARCHAR(80) NOT NULL,
 trace_id VARCHAR(80) NOT NULL,
 duration_ms BIGINT NOT NULL,
 status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
 row_version BIGINT NOT NULL DEFAULT 1,
 created_at TIMESTAMPTZ NOT NULL,
 updated_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE auth_config_event (
 id VARCHAR(240) PRIMARY KEY,
 actor_id VARCHAR(240) NOT NULL REFERENCES iam_principal(id),
 entity_type VARCHAR(40) NOT NULL,
 entity_id VARCHAR(240) NOT NULL,
 before_json TEXT NOT NULL,
 after_json TEXT NOT NULL,
 status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
 row_version BIGINT NOT NULL DEFAULT 1,
 created_at TIMESTAMPTZ NOT NULL,
 updated_at TIMESTAMPTZ NOT NULL
);

CREATE UNIQUE INDEX auth_connector_root_uq ON auth_connector(root_org_id) WHERE enabled AND status_cd='VALID';
CREATE UNIQUE INDEX auth_external_identity_subject_uq ON auth_external_identity(connector_id,external_subject_id);
CREATE UNIQUE INDEX auth_external_org_subject_uq ON auth_external_org(connector_id,external_org_id);
CREATE INDEX auth_external_identity_user_ix ON auth_external_identity(platform_user_id);
CREATE INDEX auth_login_event_time_ix ON auth_login_event(created_at DESC,id);
CREATE INDEX auth_login_event_source_ix ON auth_login_event(connector_id,entry_code,created_at);
CREATE TABLE auth_ticket_use (
 connector_id VARCHAR(240) NOT NULL REFERENCES auth_connector(id),
 ticket_digest VARCHAR(64) NOT NULL,
 expires_at TIMESTAMPTZ NOT NULL,
 PRIMARY KEY (connector_id,ticket_digest)
);
COMMENT ON TABLE auth_ticket_use IS '仅保存已消费票据SHA256摘要，防止本地重复签发；无票据原文';
ALTER TABLE iam_login_session ADD COLUMN auth_connector_id VARCHAR(240) REFERENCES auth_connector(id);
ALTER TABLE iam_login_session ADD COLUMN auth_entry_id VARCHAR(240) REFERENCES auth_entry(id);
ALTER TABLE iam_login_session ADD COLUMN external_identity_id VARCHAR(240) REFERENCES auth_external_identity(id);
COMMIT;
