-- 增量约束使用PostgreSQL9.2系统目录检查，不改变旧迁移文件摘要。
DO $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname='auth_bundle_menu_bundle_fk' AND conrelid='auth_bundle_menu'::regclass) THEN
    ALTER TABLE auth_bundle_menu ADD CONSTRAINT auth_bundle_menu_bundle_fk FOREIGN KEY (bundle_id) REFERENCES auth_resource_bundle(id);
  END IF;
END;
$$;
