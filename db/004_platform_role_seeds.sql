-- 平台角色与菜单种子，兼容PostgreSQL 9.2；不包含人员授权或历史角色迁移。
-- 调用方核对目标schema并在同一事务中执行；已有定义、停用状态和逻辑删除记录保持原样。

INSERT INTO iam_principal (id,principal_type,created_at,updated_at)
SELECT 'system:platform','SYSTEM',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP
WHERE NOT EXISTS (SELECT 1 FROM iam_principal WHERE id='system:platform');

WITH new_bundles AS (
 INSERT INTO auth_resource_bundle
  (id,name,description,created_by,business_updated_at,created_at,updated_at)
 SELECT seed.id,seed.name,'平台预置菜单包','system:platform',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP
 FROM (VALUES
  ('platform-member-menus','成员工作空间'),
  ('platform-builder-menus','建设与分配入口'),
  ('platform-allocator-menus','资源分配入口')
 ) AS seed(id,name)
 WHERE NOT EXISTS (SELECT 1 FROM auth_resource_bundle current WHERE current.id=seed.id)
 RETURNING id
)
INSERT INTO auth_bundle_menu (bundle_id,menu_id,ordinal,created_at,updated_at)
SELECT seed.bundle_id,seed.menu_id,seed.ordinal,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP
FROM (VALUES
 ('platform-member-menus','workbench',0),
 ('platform-member-menus','agents',1),
 ('platform-member-menus','files',2),
 ('platform-member-menus','personal',3),
 ('platform-builder-menus','workbench',0),
 ('platform-builder-menus','agents',1),
 ('platform-builder-menus','files',2),
 ('platform-builder-menus','resources',3),
 ('platform-builder-menus','models',4),
 ('platform-builder-menus','knowledge',5),
 ('platform-builder-menus','graphs',6),
 ('platform-builder-menus','workflows',7),
 ('platform-builder-menus','schedules',8),
 ('platform-builder-menus','resource-bundles',9),
 ('platform-builder-menus','organization',10),
 ('platform-builder-menus','personal',11),
 ('platform-allocator-menus','workbench',0),
 ('platform-allocator-menus','agents',1),
 ('platform-allocator-menus','files',2),
 ('platform-allocator-menus','resource-bundles',3),
 ('platform-allocator-menus','organization',4),
 ('platform-allocator-menus','personal',5)
) AS seed(bundle_id,menu_id,ordinal)
JOIN new_bundles created ON created.id=seed.bundle_id;

WITH new_roles AS (
 INSERT INTO auth_role (id,code,name,description,enabled,system_role,created_by,created_at,updated_at)
 SELECT seed.id,seed.code,seed.name,'平台预置，可由管理员维护',TRUE,seed.system_role,'system:platform',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP
 FROM (VALUES
  ('platform-admin','ADMIN','平台管理员','PLATFORM_ADMIN'),
  ('platform-builder','BUILDER','资源建设与分配',''),
  ('platform-member','MEMBER','企业成员',''),
  ('platform-resource-builder','RESOURCE_BUILDER','资源建设者',''),
  ('platform-resource-allocator','RESOURCE_ALLOCATOR','资源分配员','')
 ) AS seed(id,code,name,system_role)
 WHERE NOT EXISTS (SELECT 1 FROM auth_role current WHERE current.id=seed.id)
 RETURNING id
), new_capabilities AS (
 INSERT INTO auth_role_capability (role_id,capability,created_at,updated_at)
 SELECT seed.role_id,seed.capability,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP
 FROM (VALUES
  ('platform-builder','RESOURCE_CREATE'),
  ('platform-builder','BUNDLE_MANAGE'),
  ('platform-builder','AUTHORIZATION_ASSIGN'),
  ('platform-resource-builder','RESOURCE_CREATE'),
  ('platform-resource-allocator','BUNDLE_MANAGE'),
  ('platform-resource-allocator','AUTHORIZATION_ASSIGN')
 ) AS seed(role_id,capability)
 JOIN new_roles created ON created.id=seed.role_id
 RETURNING role_id
), new_role_bundles AS (
 INSERT INTO auth_role_bundle (role_id,bundle_id,created_at,updated_at)
 SELECT seed.role_id,seed.bundle_id,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP
 FROM (VALUES
  ('platform-builder','platform-builder-menus'),
  ('platform-member','platform-member-menus'),
  ('platform-resource-builder','platform-member-menus'),
  ('platform-resource-allocator','platform-allocator-menus')
 ) AS seed(role_id,bundle_id)
 JOIN new_roles created ON created.id=seed.role_id
 RETURNING role_id,bundle_id
)
INSERT INTO auth_role_bundle_action (role_id,bundle_id,action_code,created_at,updated_at)
SELECT role_id,bundle_id,'USE',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP FROM new_role_bundles;
