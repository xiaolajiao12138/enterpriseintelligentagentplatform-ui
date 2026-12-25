-- 第二阶段：全部领域表建立后添加关系约束；不级联物理删除。
-- IAM同批组织允许child在parent之前到达；外层同步事务结束时仍严格校验真实父组织。
ALTER TABLE iam_org ADD CONSTRAINT iam_org_parent_id_fk FOREIGN KEY (parent_id) REFERENCES iam_org (id) DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE iam_user ADD CONSTRAINT iam_user_id_fk FOREIGN KEY (id) REFERENCES iam_principal (id);
ALTER TABLE iam_user_org ADD CONSTRAINT iam_user_org_user_id_fk FOREIGN KEY (user_id) REFERENCES iam_user (id);
ALTER TABLE iam_user_org ADD CONSTRAINT iam_user_org_org_id_fk FOREIGN KEY (org_id) REFERENCES iam_org (id);
ALTER TABLE iam_login_session ADD CONSTRAINT iam_login_session_user_id_fk FOREIGN KEY (user_id) REFERENCES iam_user (id);
ALTER TABLE iam_principal ADD CONSTRAINT iam_principal_type_ck CHECK (principal_type IN ('USER','API_KEY','SYSTEM'));
