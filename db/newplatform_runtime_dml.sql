-- newplatform 运行必备 DML（整合种子）
-- 生成日期：2026-11-13；源码基线：e60ff17。
-- 执行顺序：先 newplatform_ddl.sql，再本文件；目标为已创建的空 schema newplatform。
-- 来源：004 平台角色种子、当前 IdentityBootstrap/RoleData、013/014 兼容与业务目录种子。
-- 内容：1 个系统主体、3 个菜单包、22 个菜单、5 个角色、6 项能力、4 个角色包绑定及 4 个 USE 动作、investment 业务目录。
-- 菜单、能力与角色包关系只随新父记录创建；已有父记录及其自定义、停用和墓碑保持原样。
-- 不导出真实人员、组织、角色分配、模型/资源、API Key、凭证、运行历史或 platform_record 数据。
-- schema_migration 账本保持空，不伪造旧增量的执行记录；勿混用旧 schema.py 初始化器。
-- 此文件不能替代部署配置；star 由首次登录流程创建，真实人员/组织由可信接入同步。

BEGIN;
SET LOCAL search_path TO newplatform;

INSERT INTO iam_principal (id, principal_type, created_at, updated_at)
SELECT 'system:platform', 'SYSTEM', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
WHERE NOT EXISTS (SELECT 1 FROM iam_principal WHERE id = 'system:platform');

WITH new_bundles AS (
INSERT INTO auth_resource_bundle
(id, name, description, created_by, business_updated_at, created_at, updated_at)
    SELECT seed.id,
           seed.name,
           '平台预置菜单包',
           'system:platform',
           CURRENT_TIMESTAMP,
           CURRENT_TIMESTAMP,
           CURRENT_TIMESTAMP
    FROM (VALUES ('platform-member-menus', '成员工作空间'),
                 ('platform-builder-menus', '建设与分配入口'),
                 ('platform-allocator-menus', '资源分配入口')) AS seed(id, name)
    WHERE NOT EXISTS (SELECT 1 FROM auth_resource_bundle current WHERE current.id = seed.id)
        RETURNING id
)
INSERT INTO auth_bundle_menu (bundle_id, menu_id, ordinal, created_at, updated_at)
SELECT seed.bundle_id, seed.menu_id, seed.ordinal, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
FROM (VALUES ('platform-member-menus', 'workbench', 0),
             ('platform-member-menus', 'agents', 1),
             ('platform-member-menus', 'files', 2),
             ('platform-member-menus', 'personal', 3),
             ('platform-builder-menus', 'workbench', 0),
             ('platform-builder-menus', 'agents', 1),
             ('platform-builder-menus', 'files', 2),
             ('platform-builder-menus', 'resources', 3),
             ('platform-builder-menus', 'models', 4),
             ('platform-builder-menus', 'knowledge', 5),
             ('platform-builder-menus', 'graphs', 6),
             ('platform-builder-menus', 'workflows', 7),
             ('platform-builder-menus', 'schedules', 8),
             ('platform-builder-menus', 'resource-bundles', 9),
             ('platform-builder-menus', 'organization', 10),
             ('platform-builder-menus', 'personal', 11),
             ('platform-allocator-menus', 'workbench', 0),
             ('platform-allocator-menus', 'agents', 1),
             ('platform-allocator-menus', 'files', 2),
             ('platform-allocator-menus', 'resource-bundles', 3),
             ('platform-allocator-menus', 'organization', 4),
             ('platform-allocator-menus', 'personal', 5)) AS seed(bundle_id, menu_id, ordinal)
         JOIN new_bundles created ON created.id = seed.bundle_id;

WITH new_roles AS (
INSERT INTO auth_role (id, code, name, description, enabled, system_role, created_by, created_at, updated_at)
    SELECT seed.id,
           seed.code,
           seed.name,
           CASE
               WHEN seed.system_role = 'PLATFORM_ADMIN' THEN '系统预置，不可编辑，无需资源包'
               ELSE '平台预置，可由管理员维护' END,
           TRUE,
           seed.system_role,
           'system:platform',
           CURRENT_TIMESTAMP,
           CURRENT_TIMESTAMP
    FROM (VALUES ('platform-admin', 'ADMIN', '平台管理员', 'PLATFORM_ADMIN'),
                 ('platform-builder', 'BUILDER', '资源建设与分配', ''),
                 ('platform-member', 'MEMBER', '企业成员', ''),
                 ('platform-resource-builder', 'RESOURCE_BUILDER', '资源建设者', ''),
                 ('platform-resource-allocator', 'RESOURCE_ALLOCATOR', '资源分配员',
                  '')) AS seed(id, code, name, system_role)
    WHERE NOT EXISTS (SELECT 1 FROM auth_role current WHERE current.id = seed.id)
        RETURNING id
), new_capabilities AS (
INSERT INTO auth_role_capability (role_id, capability, created_at, updated_at)
SELECT seed.role_id, seed.capability, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
FROM (VALUES
    ('platform-builder', 'RESOURCE_CREATE'), ('platform-builder', 'BUNDLE_MANAGE'), ('platform-builder', 'AUTHORIZATION_ASSIGN'), ('platform-resource-builder', 'RESOURCE_CREATE'), ('platform-resource-allocator', 'BUNDLE_MANAGE'), ('platform-resource-allocator', 'AUTHORIZATION_ASSIGN')
    ) AS seed(role_id, capability)
    JOIN new_roles created
ON created.id=seed.role_id
    RETURNING role_id
    ), new_role_bundles AS (
INSERT INTO auth_role_bundle (role_id, bundle_id, created_at, updated_at)
SELECT seed.role_id, seed.bundle_id, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
FROM (VALUES
    ('platform-builder', 'platform-builder-menus'), ('platform-member', 'platform-member-menus'), ('platform-resource-builder', 'platform-member-menus'), ('platform-resource-allocator', 'platform-allocator-menus')
    ) AS seed(role_id, bundle_id)
    JOIN new_roles created
ON created.id=seed.role_id
    RETURNING role_id,bundle_id
    )
INSERT INTO auth_role_bundle_action (role_id, bundle_id, action_code, created_at, updated_at)
SELECT role_id, bundle_id, 'USE', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
FROM new_role_bundles;

-- 014 原有连接器业务目录兼容导入；新空库无连接器，此语句影响 0 行。
INSERT INTO auth_business_system (id, name, status_cd, row_version, created_at, updated_at)
SELECT connector.code, connector.name, 'VALID', 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
FROM auth_connector connector
WHERE NOT EXISTS (SELECT 1 FROM auth_business_system current WHERE current.id = connector.code);

-- 已提供同名代码适配器的业务标识；此处不创建认证连接器或登录入口。
INSERT INTO auth_business_system (id, name, status_cd, row_version, created_at, updated_at)
SELECT 'investment', '投资管理系统', 'VALID', 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
WHERE NOT EXISTS (SELECT 1 FROM auth_business_system WHERE id = 'investment');

-- 013 原有兼容修正：只调整已有 star 的资料来源，不创建人员或赋予管理员权限。
UPDATE iam_user
SET profile_source='LOCAL'
WHERE id = 'star'
  AND profile_source IS DISTINCT
FROM 'LOCAL';

COMMIT;
