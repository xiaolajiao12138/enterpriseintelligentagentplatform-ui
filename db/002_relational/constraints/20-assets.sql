-- 外键独立执行，先完成所有领域表和两阶段历史导入。禁止物理级联删除。

ALTER TABLE asset_resource ADD FOREIGN KEY (owner_principal_id) REFERENCES iam_principal(id);

ALTER TABLE asset_resource ADD FOREIGN KEY (owner_org_id) REFERENCES iam_org(id);

ALTER TABLE asset_resource ADD FOREIGN KEY (id,published_revision_id) REFERENCES asset_revision(resource_id,id) DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE asset_revision ADD FOREIGN KEY (resource_id) REFERENCES asset_resource(id);

ALTER TABLE asset_revision ADD FOREIGN KEY (resource_id,resource_type) REFERENCES asset_resource(id,resource_type);

ALTER TABLE asset_revision ADD FOREIGN KEY (owner_org_id) REFERENCES iam_org(id);

ALTER TABLE asset_revision_tag ADD FOREIGN KEY (revision_id) REFERENCES asset_revision(id);

ALTER TABLE asset_dependency ADD FOREIGN KEY (revision_id) REFERENCES asset_revision(id);

ALTER TABLE asset_dependency ADD FOREIGN KEY (target_resource_id) REFERENCES asset_resource(id);

ALTER TABLE asset_dependency ADD FOREIGN KEY (target_resource_id,target_revision_id) REFERENCES asset_revision(resource_id,id) DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE agent_definition ADD FOREIGN KEY (revision_id,resource_type) REFERENCES asset_revision(id,resource_type);

ALTER TABLE model_definition ADD FOREIGN KEY (revision_id,resource_type) REFERENCES asset_revision(id,resource_type);

ALTER TABLE tool_definition ADD FOREIGN KEY (revision_id,resource_type) REFERENCES asset_revision(id,resource_type);

ALTER TABLE script_definition ADD FOREIGN KEY (revision_id,resource_type) REFERENCES asset_revision(id,resource_type);

ALTER TABLE skill_definition ADD FOREIGN KEY (revision_id,resource_type) REFERENCES asset_revision(id,resource_type);

ALTER TABLE mcp_definition ADD FOREIGN KEY (revision_id,resource_type) REFERENCES asset_revision(id,resource_type);

ALTER TABLE workflow_definition ADD FOREIGN KEY (revision_id,resource_type) REFERENCES asset_revision(id,resource_type);

ALTER TABLE knowledge_base_definition ADD FOREIGN KEY (revision_id,resource_type) REFERENCES asset_revision(id,resource_type);

ALTER TABLE graph_definition ADD FOREIGN KEY (revision_id,resource_type) REFERENCES asset_revision(id,resource_type);

ALTER TABLE script_package ADD FOREIGN KEY (resource_id) REFERENCES asset_resource(id);

ALTER TABLE script_package ADD FOREIGN KEY (uploaded_by) REFERENCES iam_principal(id);

ALTER TABLE skill_package ADD FOREIGN KEY (resource_id) REFERENCES asset_resource(id);

ALTER TABLE skill_package ADD FOREIGN KEY (uploaded_by) REFERENCES iam_principal(id);

ALTER TABLE script_argument ADD FOREIGN KEY (package_id) REFERENCES script_package(id);

ALTER TABLE skill_package_file ADD FOREIGN KEY (package_id) REFERENCES skill_package(id);

ALTER TABLE script_definition ADD FOREIGN KEY (package_id) REFERENCES script_package(id);

ALTER TABLE skill_definition ADD FOREIGN KEY (package_id) REFERENCES skill_package(id);

ALTER TABLE mcp_definition ADD FOREIGN KEY (script_package_id) REFERENCES script_package(id);

ALTER TABLE model_capability ADD FOREIGN KEY (revision_id) REFERENCES model_definition(revision_id);

ALTER TABLE mcp_tool ADD FOREIGN KEY (revision_id) REFERENCES mcp_definition(revision_id);

ALTER TABLE mcp_allowed_tool ADD FOREIGN KEY (revision_id) REFERENCES mcp_definition(revision_id);

ALTER TABLE workflow_node ADD FOREIGN KEY (revision_id) REFERENCES workflow_definition(revision_id);

ALTER TABLE workflow_edge ADD FOREIGN KEY (revision_id) REFERENCES workflow_definition(revision_id);

ALTER TABLE workflow_edge ADD FOREIGN KEY (revision_id,source_node_id) REFERENCES workflow_node(revision_id,node_id);

ALTER TABLE workflow_edge ADD FOREIGN KEY (revision_id,target_node_id) REFERENCES workflow_node(revision_id,node_id);

ALTER TABLE agent_definition ADD FOREIGN KEY (model_resource_id) REFERENCES asset_resource(id);

ALTER TABLE tool_definition ADD FOREIGN KEY (script_resource_id) REFERENCES asset_resource(id);

ALTER TABLE workflow_node ADD FOREIGN KEY (target_resource_id) REFERENCES asset_resource(id);

ALTER TABLE workflow_node ADD FOREIGN KEY (override_model_id) REFERENCES asset_resource(id);

ALTER TABLE knowledge_base_definition ADD FOREIGN KEY (embedding_model_id) REFERENCES asset_resource(id);

ALTER TABLE knowledge_base_definition ADD FOREIGN KEY (rerank_model_id) REFERENCES asset_resource(id);

ALTER TABLE knowledge_base_definition ADD FOREIGN KEY (vision_model_id) REFERENCES asset_resource(id);

ALTER TABLE knowledge_base_definition ADD FOREIGN KEY (ocr_model_id) REFERENCES asset_resource(id);

ALTER TABLE graph_definition ADD FOREIGN KEY (model_resource_id) REFERENCES asset_resource(id);

ALTER TABLE graph_definition ADD FOREIGN KEY (extraction_model_id) REFERENCES asset_resource(id);

ALTER TABLE graph_definition ADD FOREIGN KEY (knowledge_resource_id) REFERENCES asset_resource(id);
