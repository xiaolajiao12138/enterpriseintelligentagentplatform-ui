-- 第二阶段：全部领域表建立后添加关系约束；不级联物理删除。
ALTER TABLE auth_resource_bundle ADD CONSTRAINT auth_resource_bundle_created_by_fk FOREIGN KEY (created_by) REFERENCES iam_principal (id);
ALTER TABLE auth_bundle_item ADD CONSTRAINT auth_bundle_item_bundle_id_fk FOREIGN KEY (bundle_id) REFERENCES auth_resource_bundle (id);
ALTER TABLE auth_bundle_item ADD CONSTRAINT auth_bundle_item_resource_id_fk FOREIGN KEY (resource_id) REFERENCES asset_resource (id);
ALTER TABLE auth_bundle_grant ADD CONSTRAINT auth_bundle_grant_bundle_id_fk FOREIGN KEY (bundle_id) REFERENCES auth_resource_bundle (id);
ALTER TABLE auth_bundle_grant ADD CONSTRAINT auth_bundle_grant_subject_user_id_fk FOREIGN KEY (subject_user_id) REFERENCES iam_user (id);
ALTER TABLE auth_bundle_grant ADD CONSTRAINT auth_bundle_grant_subject_org_id_fk FOREIGN KEY (subject_org_id) REFERENCES iam_org (id);
ALTER TABLE auth_bundle_grant ADD CONSTRAINT auth_bundle_grant_granted_by_fk FOREIGN KEY (granted_by) REFERENCES iam_principal (id);
ALTER TABLE auth_bundle_grant_action ADD CONSTRAINT auth_bundle_grant_action_grant_id_fk FOREIGN KEY (grant_id) REFERENCES auth_bundle_grant (id);
ALTER TABLE asset_favorite ADD CONSTRAINT asset_favorite_principal_id_fk FOREIGN KEY (principal_id) REFERENCES iam_principal (id);
ALTER TABLE asset_favorite ADD CONSTRAINT asset_favorite_resource_id_fk FOREIGN KEY (resource_id) REFERENCES asset_resource (id);
ALTER TABLE auth_bundle_grant ADD CONSTRAINT auth_bundle_grant_subject_ck CHECK ((subject_type='USER' AND subject_user_id IS NOT NULL AND subject_org_id IS NULL) OR (subject_type='ORG' AND subject_org_id IS NOT NULL AND subject_user_id IS NULL));
ALTER TABLE auth_bundle_grant ADD CONSTRAINT auth_bundle_grant_scope_ck CHECK (org_scope IN ('SELF','SUBTREE'));
ALTER TABLE asset_favorite ADD CONSTRAINT asset_favorite_principal_resource_uk UNIQUE (principal_id,resource_id);
