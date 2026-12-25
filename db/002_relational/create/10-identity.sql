-- identity领域：只建立表、索引与中文说明；外键在第二阶段统一创建。

CREATE TABLE iam_principal (
 id VARCHAR(240) PRIMARY KEY,
 principal_type VARCHAR(80) NOT NULL,
 status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
 row_version BIGINT NOT NULL DEFAULT 1,
 created_at TIMESTAMPTZ NOT NULL,
 updated_at TIMESTAMPTZ NOT NULL
);

COMMENT ON TABLE iam_principal IS '主体，保留原业务ID与逻辑删除墓碑';

COMMENT ON COLUMN iam_principal.principal_type IS '主体字段：principalType';

CREATE TABLE iam_org (
 id VARCHAR(240) PRIMARY KEY,
 parent_id VARCHAR(240),
 name VARCHAR(160) NOT NULL,
 org_type VARCHAR(80) NOT NULL,
 status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
 row_version BIGINT NOT NULL DEFAULT 1,
 created_at TIMESTAMPTZ NOT NULL,
 updated_at TIMESTAMPTZ NOT NULL
);

COMMENT ON TABLE iam_org IS '组织，保留原业务ID与逻辑删除墓碑';

COMMENT ON COLUMN iam_org.parent_id IS '组织字段：parentId';

COMMENT ON COLUMN iam_org.name IS '组织字段：name';

COMMENT ON COLUMN iam_org.org_type IS '组织字段：orgType';

CREATE TABLE iam_user (
 id VARCHAR(240) PRIMARY KEY,
 display_name VARCHAR(160) NOT NULL,
 enabled BOOLEAN NOT NULL,
 identity_source VARCHAR(80),
 source_present BOOLEAN NOT NULL,
 last_verified_at TIMESTAMPTZ,
 status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
 row_version BIGINT NOT NULL DEFAULT 1,
 created_at TIMESTAMPTZ NOT NULL,
 updated_at TIMESTAMPTZ NOT NULL
);

COMMENT ON TABLE iam_user IS '人员，保留原业务ID与逻辑删除墓碑';

COMMENT ON COLUMN iam_user.display_name IS '人员字段：displayName';

COMMENT ON COLUMN iam_user.enabled IS '人员字段：enabled';

COMMENT ON COLUMN iam_user.identity_source IS '人员字段：identitySource';

COMMENT ON COLUMN iam_user.source_present IS '旧source字段是否显式存在；缺省保留MOCK语义且回显不补字段';

COMMENT ON COLUMN iam_user.last_verified_at IS '人员字段：lastVerifiedAt';

CREATE TABLE iam_login_session (
 id VARCHAR(240) PRIMARY KEY,
 user_id VARCHAR(240) NOT NULL,
 session_kind VARCHAR(80) NOT NULL,
 name TEXT,
 expires_at TIMESTAMPTZ NOT NULL,
 status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
 row_version BIGINT NOT NULL DEFAULT 1,
 created_at TIMESTAMPTZ NOT NULL,
 updated_at TIMESTAMPTZ NOT NULL
);

COMMENT ON TABLE iam_login_session IS '登录会话，保留原业务ID与逻辑删除墓碑';

COMMENT ON COLUMN iam_login_session.user_id IS '登录会话字段：userId';

COMMENT ON COLUMN iam_login_session.session_kind IS '登录会话字段：sessionKind';

COMMENT ON COLUMN iam_login_session.name IS '登录会话字段：name';

COMMENT ON COLUMN iam_login_session.expires_at IS '登录会话字段：expiresAt';

CREATE TABLE iam_user_org (
 user_id VARCHAR(240) NOT NULL,
 org_id VARCHAR(240) NOT NULL,
 ordinal INTEGER NOT NULL,
 status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
 row_version BIGINT NOT NULL DEFAULT 1,
 created_at TIMESTAMPTZ NOT NULL,
 updated_at TIMESTAMPTZ NOT NULL,
 PRIMARY KEY (user_id,org_id)
);

COMMENT ON TABLE iam_user_org IS '人员组织成员，逐项保存多值关系';


CREATE INDEX iam_org_parent_idx ON iam_org (parent_id);
CREATE INDEX iam_user_org_org_idx ON iam_user_org (org_id,user_id);
CREATE INDEX iam_login_session_user_idx ON iam_login_session (user_id,expires_at);
