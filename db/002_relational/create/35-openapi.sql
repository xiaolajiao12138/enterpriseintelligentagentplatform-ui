-- openapi领域：只建立表、索引与中文说明；外键在第二阶段统一创建。

CREATE TABLE open_api_key (
 id VARCHAR(240) PRIMARY KEY,
 principal_id VARCHAR(240) NOT NULL UNIQUE,
 name VARCHAR(160) NOT NULL,
 owner_org_id VARCHAR(240) NOT NULL,
 description TEXT NOT NULL,
 secret_digest CHAR(64) NOT NULL,
 secret_prefix TEXT NOT NULL,
 enabled BOOLEAN NOT NULL,
 expires_at TIMESTAMPTZ,
 revoked_at TIMESTAMPTZ,
 created_by VARCHAR(240) NOT NULL,
 business_created_at TIMESTAMPTZ,
 business_updated_at TIMESTAMPTZ,
 status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
 row_version BIGINT NOT NULL DEFAULT 1,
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

CREATE TABLE open_api_request (
 id VARCHAR(240) PRIMARY KEY,
 api_key_id VARCHAR(240) NOT NULL,
 request_id VARCHAR(240) NOT NULL,
 trace_id VARCHAR(240) NOT NULL,
 http_method VARCHAR(80) NOT NULL,
 request_path TEXT NOT NULL,
 http_status INTEGER NOT NULL,
 error_code VARCHAR(80),
 outcome VARCHAR(80) NOT NULL,
 duration_ms BIGINT NOT NULL,
 requested_at TIMESTAMPTZ NOT NULL,
 status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
 row_version BIGINT NOT NULL DEFAULT 1,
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

CREATE TABLE open_api_key_scope (
 key_id VARCHAR(240) NOT NULL,
 scope_code VARCHAR(80) NOT NULL,
 ordinal INTEGER NOT NULL,
 status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
 row_version BIGINT NOT NULL DEFAULT 1,
 created_at TIMESTAMPTZ NOT NULL,
 updated_at TIMESTAMPTZ NOT NULL,
 PRIMARY KEY (key_id,scope_code)
);

COMMENT ON TABLE open_api_key_scope IS 'Key接口范围，逐项保存多值关系';

CREATE TABLE open_api_key_bundle (
 key_id VARCHAR(240) NOT NULL,
 bundle_id VARCHAR(240) NOT NULL,
 ordinal INTEGER NOT NULL,
 status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
 row_version BIGINT NOT NULL DEFAULT 1,
 created_at TIMESTAMPTZ NOT NULL,
 updated_at TIMESTAMPTZ NOT NULL,
 PRIMARY KEY (key_id,bundle_id)
);

COMMENT ON TABLE open_api_key_bundle IS 'Key资源包绑定，逐项保存多值关系';
CREATE INDEX open_api_key_org_idx ON open_api_key (owner_org_id);
CREATE INDEX open_api_key_bundle_reverse_idx ON open_api_key_bundle (bundle_id,key_id);
CREATE INDEX open_api_request_key_time_idx ON open_api_request (api_key_id,requested_at,id);
CREATE INDEX open_api_request_request_idx ON open_api_request (request_id);
CREATE INDEX open_api_request_status_idx ON open_api_request (http_status,requested_at);
