-- 独立可审阅增量：在现有关系模型之上新增角色表；不读取/迁移/删除旧授权。
-- 执行前由运维核对目标schema；执行状态及已执行文件摘要以部署记录为准。
-- 平台角色独立于IAM；仅新模型建表，不迁移历史角色或单资源授权。PostgreSQL 9.2兼容。
CREATE TABLE auth_role (
 id VARCHAR(240) PRIMARY KEY,
 code VARCHAR(80) NOT NULL UNIQUE,
 name VARCHAR(160) NOT NULL,
 description TEXT NOT NULL DEFAULT '',
 enabled BOOLEAN NOT NULL DEFAULT TRUE,
 system_role VARCHAR(80) NOT NULL DEFAULT '' CHECK (system_role IN ('','PLATFORM_ADMIN')),
 created_by VARCHAR(240) NOT NULL,
 status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
 row_version BIGINT NOT NULL DEFAULT 1,
 created_at TIMESTAMPTZ NOT NULL,
 updated_at TIMESTAMPTZ NOT NULL
);
CREATE UNIQUE INDEX auth_role_system_unique ON auth_role(system_role) WHERE system_role != '';
COMMENT ON TABLE auth_role IS '平台维护的角色定义，系统标记只由服务端预置';
CREATE TABLE auth_role_assignment (
 id VARCHAR(240) PRIMARY KEY,
 role_id VARCHAR(240) NOT NULL,
 subject_type VARCHAR(80) NOT NULL,
 subject_user_id VARCHAR(240),
 subject_org_id VARCHAR(240),
 org_scope VARCHAR(80) NOT NULL CHECK (org_scope IN ('SELF','SUBTREE')),
 granted_by VARCHAR(240) NOT NULL,
 status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
 row_version BIGINT NOT NULL DEFAULT 1,
 created_at TIMESTAMPTZ NOT NULL,
 updated_at TIMESTAMPTZ NOT NULL,
 CHECK ((subject_type='USER' AND subject_user_id IS NOT NULL AND subject_org_id IS NULL AND org_scope='SELF') OR (subject_type='ORG' AND subject_org_id IS NOT NULL AND subject_user_id IS NULL))
);
CREATE UNIQUE INDEX auth_role_assignment_subject_unique ON auth_role_assignment(role_id,subject_type,COALESCE(subject_user_id,subject_org_id),org_scope) WHERE status_cd='VALID';
CREATE INDEX auth_role_assignment_user_idx ON auth_role_assignment(subject_user_id,role_id);
CREATE INDEX auth_role_assignment_org_idx ON auth_role_assignment(subject_org_id,org_scope,role_id);
COMMENT ON TABLE auth_role_assignment IS '平台角色个人或组织分配，SELF直属及SUBTREE继承';
CREATE TABLE auth_role_capability (
 role_id VARCHAR(240) NOT NULL,
 capability VARCHAR(80) NOT NULL CHECK (capability IN ('RESOURCE_CREATE','BUNDLE_MANAGE','AUTHORIZATION_ASSIGN')),
 status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
 row_version BIGINT NOT NULL DEFAULT 1,
 created_at TIMESTAMPTZ NOT NULL,
 updated_at TIMESTAMPTZ NOT NULL,
 PRIMARY KEY (role_id,capability)
);
COMMENT ON TABLE auth_role_capability IS '角色功能资格，与已有资源动作分开';
CREATE TABLE auth_role_bundle (
 role_id VARCHAR(240) NOT NULL,
 bundle_id VARCHAR(240) NOT NULL,
 status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
 row_version BIGINT NOT NULL DEFAULT 1,
 created_at TIMESTAMPTZ NOT NULL,
 updated_at TIMESTAMPTZ NOT NULL,
 PRIMARY KEY (role_id,bundle_id)
);
COMMENT ON TABLE auth_role_bundle IS '角色绑定资源包';
CREATE TABLE auth_role_bundle_action (
 role_id VARCHAR(240) NOT NULL,
 bundle_id VARCHAR(240) NOT NULL,
 action_code VARCHAR(80) NOT NULL CHECK (action_code IN ('USE','VIEW','EDIT','PUBLISH','ASSIGN')),
 status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
 row_version BIGINT NOT NULL DEFAULT 1,
 created_at TIMESTAMPTZ NOT NULL,
 updated_at TIMESTAMPTZ NOT NULL,
 PRIMARY KEY (role_id,bundle_id,action_code)
);
COMMENT ON TABLE auth_role_bundle_action IS '角色逐包允许操作';
CREATE INDEX auth_role_bundle_bundle_idx ON auth_role_bundle(bundle_id,role_id);

-- 平台角色关系约束，所有领域建表后执行。
ALTER TABLE auth_role ADD CONSTRAINT auth_role_created_by_fk FOREIGN KEY (created_by) REFERENCES iam_principal(id);
ALTER TABLE auth_role_assignment ADD CONSTRAINT auth_role_assignment_role_id_fk FOREIGN KEY (role_id) REFERENCES auth_role(id);
ALTER TABLE auth_role_assignment ADD CONSTRAINT auth_role_assignment_subject_user_id_fk FOREIGN KEY (subject_user_id) REFERENCES iam_user(id);
ALTER TABLE auth_role_assignment ADD CONSTRAINT auth_role_assignment_subject_org_id_fk FOREIGN KEY (subject_org_id) REFERENCES iam_org(id);
ALTER TABLE auth_role_assignment ADD CONSTRAINT auth_role_assignment_granted_by_fk FOREIGN KEY (granted_by) REFERENCES iam_principal(id);
ALTER TABLE auth_role_capability ADD CONSTRAINT auth_role_capability_role_id_fk FOREIGN KEY (role_id) REFERENCES auth_role(id);
ALTER TABLE auth_role_bundle ADD CONSTRAINT auth_role_bundle_role_id_fk FOREIGN KEY (role_id) REFERENCES auth_role(id);
ALTER TABLE auth_role_bundle ADD CONSTRAINT auth_role_bundle_bundle_id_fk FOREIGN KEY (bundle_id) REFERENCES auth_resource_bundle(id);
ALTER TABLE auth_role_bundle_action ADD CONSTRAINT auth_role_bundle_action_parent_fk FOREIGN KEY (role_id,bundle_id) REFERENCES auth_role_bundle(role_id,bundle_id);
