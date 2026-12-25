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
