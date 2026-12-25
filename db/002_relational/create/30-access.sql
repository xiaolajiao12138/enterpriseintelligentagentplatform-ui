-- access领域：只建立表、索引与中文说明；外键在第二阶段统一创建。

CREATE TABLE auth_resource_bundle (
 id VARCHAR(240) PRIMARY KEY,
 name VARCHAR(160) NOT NULL,
 description TEXT NOT NULL,
 created_by VARCHAR(240) NOT NULL,
 business_updated_at TIMESTAMPTZ,
 status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
 row_version BIGINT NOT NULL DEFAULT 1,
 created_at TIMESTAMPTZ NOT NULL,
 updated_at TIMESTAMPTZ NOT NULL
);

COMMENT ON TABLE auth_resource_bundle IS '资源包，保留原业务ID与逻辑删除墓碑';

COMMENT ON COLUMN auth_resource_bundle.name IS '资源包字段：name';

COMMENT ON COLUMN auth_resource_bundle.description IS '资源包字段：description';

COMMENT ON COLUMN auth_resource_bundle.created_by IS '资源包字段：createdBy';

COMMENT ON COLUMN auth_resource_bundle.business_updated_at IS '资源包字段：businessUpdatedAt';










CREATE TABLE auth_bundle_grant (
 id VARCHAR(240) PRIMARY KEY,
 bundle_id VARCHAR(240) NOT NULL,
 subject_type VARCHAR(80) NOT NULL,
 subject_user_id VARCHAR(240),
 subject_org_id VARCHAR(240),
 org_scope VARCHAR(80) NOT NULL,
 granted_by VARCHAR(240) NOT NULL,
 granted_at TIMESTAMPTZ,
 status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
 row_version BIGINT NOT NULL DEFAULT 1,
 created_at TIMESTAMPTZ NOT NULL,
 updated_at TIMESTAMPTZ NOT NULL
);

COMMENT ON TABLE auth_bundle_grant IS '资源包授权，保留原业务ID与逻辑删除墓碑';

COMMENT ON COLUMN auth_bundle_grant.bundle_id IS '资源包授权字段：bundleId';

COMMENT ON COLUMN auth_bundle_grant.subject_type IS '资源包授权字段：subjectType';

COMMENT ON COLUMN auth_bundle_grant.subject_user_id IS '资源包授权字段：subjectUserId';

COMMENT ON COLUMN auth_bundle_grant.subject_org_id IS '资源包授权字段：subjectOrgId';

COMMENT ON COLUMN auth_bundle_grant.org_scope IS '资源包授权字段：orgScope';

COMMENT ON COLUMN auth_bundle_grant.granted_by IS '资源包授权字段：grantedBy';

COMMENT ON COLUMN auth_bundle_grant.granted_at IS '资源包授权字段：grantedAt';

CREATE TABLE asset_favorite (
 id VARCHAR(240) PRIMARY KEY,
 principal_id VARCHAR(240) NOT NULL,
 resource_id VARCHAR(240) NOT NULL,
 enabled BOOLEAN NOT NULL,
 status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
 row_version BIGINT NOT NULL DEFAULT 1,
 created_at TIMESTAMPTZ NOT NULL,
 updated_at TIMESTAMPTZ NOT NULL
);

COMMENT ON TABLE asset_favorite IS '资源收藏，保留原业务ID与逻辑删除墓碑';

COMMENT ON COLUMN asset_favorite.principal_id IS '资源收藏字段：principalId';

COMMENT ON COLUMN asset_favorite.resource_id IS '资源收藏字段：resourceId';

COMMENT ON COLUMN asset_favorite.enabled IS '资源收藏字段：enabled';

CREATE TABLE auth_bundle_item (
 bundle_id VARCHAR(240) NOT NULL,
 resource_id VARCHAR(240) NOT NULL,
 ordinal INTEGER NOT NULL,
 snapshot_member BOOLEAN NOT NULL,
 status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
 row_version BIGINT NOT NULL DEFAULT 1,
 created_at TIMESTAMPTZ NOT NULL,
 updated_at TIMESTAMPTZ NOT NULL,
 PRIMARY KEY (bundle_id,resource_id)
);

COMMENT ON TABLE auth_bundle_item IS '资源包成员，逐项保存多值关系';
COMMENT ON COLUMN auth_bundle_item.snapshot_member IS '是否属于父实体最后一次业务快照，供墓碑历史回显且排除更早移除项';



CREATE TABLE auth_bundle_grant_action (
 grant_id VARCHAR(240) NOT NULL,
 action_code VARCHAR(80) NOT NULL,
 ordinal INTEGER NOT NULL,
 snapshot_member BOOLEAN NOT NULL,
 status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
 row_version BIGINT NOT NULL DEFAULT 1,
 created_at TIMESTAMPTZ NOT NULL,
 updated_at TIMESTAMPTZ NOT NULL,
 PRIMARY KEY (grant_id,action_code)
);

COMMENT ON TABLE auth_bundle_grant_action IS '资源包授权动作，逐项保存多值关系';
COMMENT ON COLUMN auth_bundle_grant_action.snapshot_member IS '是否属于包授权最后一次动作快照，不包含更早移除项';
CREATE INDEX auth_bundle_item_resource_idx ON auth_bundle_item (resource_id,bundle_id);
CREATE INDEX auth_bundle_grant_user_idx ON auth_bundle_grant (subject_user_id,bundle_id);
CREATE INDEX auth_bundle_grant_org_idx ON auth_bundle_grant (subject_org_id,org_scope,bundle_id);
CREATE INDEX auth_bundle_grant_bundle_idx ON auth_bundle_grant (bundle_id);
CREATE INDEX asset_favorite_principal_idx ON asset_favorite (principal_id,enabled);
