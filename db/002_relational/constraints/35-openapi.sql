-- 第二阶段：全部领域表建立后添加关系约束；不级联物理删除。
ALTER TABLE open_api_key ADD CONSTRAINT open_api_key_principal_id_fk FOREIGN KEY (principal_id) REFERENCES iam_principal (id);
ALTER TABLE open_api_key ADD CONSTRAINT open_api_key_owner_org_id_fk FOREIGN KEY (owner_org_id) REFERENCES iam_org (id);
ALTER TABLE open_api_key ADD CONSTRAINT open_api_key_created_by_fk FOREIGN KEY (created_by) REFERENCES iam_principal (id);
ALTER TABLE open_api_key_scope ADD CONSTRAINT open_api_key_scope_key_id_fk FOREIGN KEY (key_id) REFERENCES open_api_key (id);
ALTER TABLE open_api_key_bundle ADD CONSTRAINT open_api_key_bundle_key_id_fk FOREIGN KEY (key_id) REFERENCES open_api_key (id);
ALTER TABLE open_api_key_bundle ADD CONSTRAINT open_api_key_bundle_bundle_id_fk FOREIGN KEY (bundle_id) REFERENCES auth_resource_bundle (id);
ALTER TABLE open_api_request ADD CONSTRAINT open_api_request_api_key_id_fk FOREIGN KEY (api_key_id) REFERENCES open_api_key (id);
ALTER TABLE open_api_key ADD CONSTRAINT open_api_key_principal_ck CHECK (principal_id='api-key:' || id);
ALTER TABLE open_api_request ADD CONSTRAINT open_api_request_key_request_uk UNIQUE (api_key_id,request_id);
