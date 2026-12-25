-- 菜单资源只保存稳定菜单标识，与Agent等功能资源的成员关系分表维护。
CREATE TABLE auth_bundle_menu (
  bundle_id VARCHAR(240) NOT NULL,
  menu_id VARCHAR(80) NOT NULL,
  ordinal INTEGER NOT NULL,
  status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
  row_version BIGINT NOT NULL DEFAULT 1,
  created_at TIMESTAMPTZ NOT NULL,
  updated_at TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (bundle_id,menu_id)
);
COMMENT ON TABLE auth_bundle_menu IS '资源包菜单成员，包授权主体与组织范围沿用auth_bundle_grant';
COMMENT ON COLUMN auth_bundle_menu.menu_id IS 'NavigationService定义的稳定侧栏菜单标识，不是URL或功能资源ID';
COMMENT ON COLUMN auth_bundle_menu.ordinal IS '资源包内菜单选择顺序';
