-- 治理域第二阶段：目标实体建立并完成引用预检后执行，不删除任何源表。
ALTER TABLE ops_audit_org ADD CONSTRAINT ops_audit_org_event_fk FOREIGN KEY (audit_id) REFERENCES ops_audit_event(id);
ALTER TABLE ops_audit_chain_head ADD CONSTRAINT ops_audit_head_event_fk FOREIGN KEY (audit_event_id) REFERENCES ops_audit_event(id);
ALTER TABLE ops_audit_event ADD CONSTRAINT ops_audit_event_run_fk FOREIGN KEY (run_id) REFERENCES runtime_run(id);
-- actor_ref、resource_ref和org_id是历史原值，不补造当前用户、资源和组织。
-- request_id不强制引用旁路HTTP审计，避免影响成功业务。
