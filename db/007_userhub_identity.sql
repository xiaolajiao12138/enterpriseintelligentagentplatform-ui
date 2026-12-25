-- 用户中心真实人员与部门资料增量；兼容 PostgreSQL 9.2。
-- 部署方须先核验目标库并设置正确 search_path；本文件不在现有002执行器的扫描范围。
-- 保留现有主键、外键、iam_user_org组合键及墓碑；不迁移模拟ID，不分配平台角色或资源权限。
-- 旧行新增同步时间保持NULL，须经真实同步后才能进入在线人员或有效部门目录。
BEGIN;

ALTER TABLE iam_user
    ADD COLUMN user_name            TEXT,
    ADD COLUMN work_no              TEXT,
    ADD COLUMN phone                TEXT,
    ADD COLUMN email                TEXT,
    ADD COLUMN tel_phone            TEXT,
    ADD COLUMN sex                  TEXT,
    ADD COLUMN state                TEXT,
    ADD COLUMN deleted              INTEGER,
    ADD COLUMN company_ids          TEXT,
    ADD COLUMN company_names        TEXT,
    ADD COLUMN position_ids         TEXT,
    ADD COLUMN position_names       TEXT,
    ADD COLUMN profile_synced_at    TIMESTAMPTZ,
    ADD COLUMN membership_synced_at TIMESTAMPTZ,
    ALTER COLUMN enabled SET DEFAULT FALSE,
    DROP COLUMN identity_source,
    DROP COLUMN source_present,
    DROP COLUMN last_verified_at;

COMMENT ON COLUMN iam_user.user_name IS '用户中心账号原值';
COMMENT ON COLUMN iam_user.work_no IS '用户中心工号原值';
COMMENT ON COLUMN iam_user.phone IS '用户中心手机号码';
COMMENT ON COLUMN iam_user.email IS '用户中心电子邮箱';
COMMENT ON COLUMN iam_user.tel_phone IS '用户中心固定电话';
COMMENT ON COLUMN iam_user.sex IS '用户中心性别原值';
COMMENT ON COLUMN iam_user.state IS '用户中心人员状态原值，不直接推导平台权限';
COMMENT ON COLUMN iam_user.deleted IS '用户中心人员删除标记原值，允许空值；不同于本地status_cd墓碑';
COMMENT ON COLUMN iam_user.company_ids IS '用户中心公司ID原始元资料，不自动建立组织关系';
COMMENT ON COLUMN iam_user.company_names IS '用户中心公司名称原始元资料';
COMMENT ON COLUMN iam_user.position_ids IS '用户中心岗位ID原始元资料，不映射平台角色';
COMMENT ON COLUMN iam_user.position_names IS '用户中心岗位名称原始元资料';
COMMENT ON COLUMN iam_user.profile_synced_at IS '最后一次成功回写真实人员资料的时间；NULL表示尚未真实同步';
COMMENT ON COLUMN iam_user.membership_synced_at IS '最后一次明确替换真实部门成员关系的时间；缺失部门信息时保留';
COMMENT ON COLUMN iam_user.enabled IS '平台人员启用状态；本次用户中心接口只返回有效人员，成功查到后由同步入口显式启用';

ALTER TABLE iam_org
    ADD COLUMN code              TEXT,
    ADD COLUMN company_id        TEXT,
    ADD COLUMN company_name      TEXT,
    ADD COLUMN parent_name       TEXT,
    ADD COLUMN description       TEXT,
    ADD COLUMN full_name         TEXT,
    ADD COLUMN state             TEXT,
    ADD COLUMN level             BIGINT,
    ADD COLUMN is_leaf           INTEGER,
    ADD COLUMN deleted           INTEGER,
    ADD COLUMN enabled           BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN directory_present BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN synced_at         TIMESTAMPTZ,
    ADD COLUMN sync_batch        VARCHAR(240);

COMMENT ON COLUMN iam_org.code IS '用户中心部门编码原值';
COMMENT ON COLUMN iam_org.company_id IS '用户中心所属公司ID原始元资料，不自造组织或父节点';
COMMENT ON COLUMN iam_org.company_name IS '用户中心所属公司名称原始元资料';
COMMENT ON COLUMN iam_org.parent_name IS '用户中心父部门名称原值，父子关系仍由parent_id外键维护';
COMMENT ON COLUMN iam_org.description IS '用户中心部门说明';
COMMENT ON COLUMN iam_org.full_name IS '用户中心部门全称';
COMMENT ON COLUMN iam_org.state IS '用户中心部门状态原值';
COMMENT ON COLUMN iam_org.level IS '用户中心部门层级原值，允许空值';
COMMENT ON COLUMN iam_org.is_leaf IS '用户中心叶节点标记原值，允许空值';
COMMENT ON COLUMN iam_org.deleted IS '用户中心部门删除标记原值，允许空值；不同于本地status_cd墓碑';
COMMENT ON COLUMN iam_org.enabled IS '部门启用状态，仅由成功同步显式设置；新增及历史部门默认停用';
COMMENT ON COLUMN iam_org.directory_present IS '部门是否仍在可信目录中；完整非空批次未返回时设为FALSE';
COMMENT ON COLUMN iam_org.synced_at IS '部门真实资料最后成功同步时间；NULL表示尚未真实同步';
COMMENT ON COLUMN iam_org.sync_batch IS '部门最后成功写入的完整目录批次或补查批次标识';
COMMENT ON TABLE iam_user_org IS '真实人员部门成员关系；沿用组合主键、外键与逻辑墓碑，当前每位人员按一个部门ID同步';

-- 与本地目录稳定分页一致；不为未经真实同步的历史模拟行建立在线目录索引项。
CREATE INDEX iam_user_synced_directory_idx ON iam_user (created_at, id)
    WHERE status_cd = 'VALID' AND profile_synced_at IS NOT NULL;
CREATE INDEX iam_org_synced_directory_idx ON iam_org (created_at, id)
    WHERE status_cd = 'VALID' AND enabled AND directory_present AND synced_at IS NOT NULL;

COMMIT;
