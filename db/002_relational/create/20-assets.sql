-- 资源域22张表；asset_favorite由权限域维护。仅PostgreSQL9.2已有语法。

CREATE TABLE asset_resource (
  id VARCHAR(240) NOT NULL,
  record_resource_id VARCHAR(240),
  resource_type TEXT,
  owner_principal_id VARCHAR(240),
  owner_org_id VARCHAR(240),
  lifecycle_status TEXT,
  published_revision_id VARCHAR(240),
  published_version BIGINT,
  status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
  row_version BIGINT NOT NULL DEFAULT 1,
  created_at TIMESTAMPTZ NOT NULL,
  updated_at TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (id)
);

COMMENT ON COLUMN asset_resource.record_resource_id IS '记录外层资源关联标识，保留历史空串或空值，不替代目录主键';

CREATE TABLE asset_revision (
  id VARCHAR(240) NOT NULL,
  resource_id VARCHAR(240),
  resource_type TEXT,
  owner_principal_id VARCHAR(240),
  diagnostic BOOLEAN,
  revision_kind TEXT,
  published_version BIGINT,
  source_status TEXT,
  name TEXT,
  description TEXT,
  category TEXT,
  emoji TEXT,
  version_notes TEXT,
  owner_org_id VARCHAR(240),
  owner_org_field_state VARCHAR(8) NOT NULL CHECK (owner_org_field_state IN ('ABSENT','NULL','EMPTY','VALUE')),
  owner_org_literal TEXT,
  definition_hash CHAR(64),
  published_at TIMESTAMPTZ,
  published_at_value TEXT,
  status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
  row_version BIGINT NOT NULL DEFAULT 1,
  created_at TIMESTAMPTZ NOT NULL,
  updated_at TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (id)
);

COMMENT ON COLUMN asset_revision.owner_org_field_state IS '组织字段输入形态：缺失、显式空值、空串或非空值，保留编辑缺省语义';

COMMENT ON COLUMN asset_revision.owner_org_literal IS '仅保存业务接受的纯空白组织原串；真实组织标识写入owner_org_id外键';

CREATE TABLE asset_revision_tag (
  revision_id VARCHAR(240) NOT NULL,
  tag TEXT NOT NULL,
  ordinal INTEGER,
  status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
  row_version BIGINT NOT NULL DEFAULT 1,
  created_at TIMESTAMPTZ NOT NULL,
  updated_at TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (revision_id,tag)
);

CREATE TABLE asset_dependency (
  id VARCHAR(240) NOT NULL,
  revision_id VARCHAR(240),
  target_resource_id VARCHAR(240),
  target_revision_id VARCHAR(240),
  target_published_version BIGINT,
  binding_role TEXT,
  binding_key TEXT,
  binding_source TEXT,
  ordinal INTEGER,
  status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
  row_version BIGINT NOT NULL DEFAULT 1,
  created_at TIMESTAMPTZ NOT NULL,
  updated_at TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (id)
);

CREATE TABLE script_package (
  id VARCHAR(240) NOT NULL,
  resource_id VARCHAR(240),
  relative_path TEXT,
  sha256 CHAR(64),
  interpreter TEXT,
  arguments_schema TEXT,
  uploaded_by VARCHAR(240),
  content_created_at TEXT,
  status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
  row_version BIGINT NOT NULL DEFAULT 1,
  created_at TIMESTAMPTZ NOT NULL,
  updated_at TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (id)
);

CREATE TABLE script_argument (
  package_id VARCHAR(240) NOT NULL,
  ordinal INTEGER NOT NULL,
  argument_name TEXT,
  status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
  row_version BIGINT NOT NULL DEFAULT 1,
  created_at TIMESTAMPTZ NOT NULL,
  updated_at TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (package_id,ordinal)
);

CREATE TABLE skill_package (
  id VARCHAR(240) NOT NULL,
  resource_id VARCHAR(240),
  native_skill_id TEXT,
  skill_name TEXT,
  description TEXT,
  relative_root TEXT,
  zip_sha256 CHAR(64),
  uploaded_by VARCHAR(240),
  status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
  row_version BIGINT NOT NULL DEFAULT 1,
  created_at TIMESTAMPTZ NOT NULL,
  updated_at TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (id)
);

CREATE TABLE skill_package_file (
  package_id VARCHAR(240) NOT NULL,
  relative_path TEXT NOT NULL,
  sha256 CHAR(64),
  size_bytes BIGINT,
  status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
  row_version BIGINT NOT NULL DEFAULT 1,
  created_at TIMESTAMPTZ NOT NULL,
  updated_at TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (package_id,relative_path)
);

CREATE TABLE model_capability (
  revision_id VARCHAR(240) NOT NULL,
  capability TEXT NOT NULL,
  ordinal INTEGER,
  status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
  row_version BIGINT NOT NULL DEFAULT 1,
  created_at TIMESTAMPTZ NOT NULL,
  updated_at TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (revision_id,capability)
);

CREATE TABLE mcp_tool (
  revision_id VARCHAR(240) NOT NULL,
  tool_name TEXT NOT NULL,
  description TEXT,
  title TEXT,
  input_schema TEXT,
  output_schema TEXT,
  annotations TEXT,
  metadata TEXT,
  ordinal INTEGER,
  status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
  row_version BIGINT NOT NULL DEFAULT 1,
  created_at TIMESTAMPTZ NOT NULL,
  updated_at TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (revision_id,tool_name)
);

CREATE TABLE mcp_allowed_tool (
  revision_id VARCHAR(240) NOT NULL,
  tool_name TEXT NOT NULL,
  ordinal INTEGER,
  status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
  row_version BIGINT NOT NULL DEFAULT 1,
  created_at TIMESTAMPTZ NOT NULL,
  updated_at TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (revision_id,tool_name)
);

CREATE TABLE workflow_node (
  revision_id VARCHAR(240) NOT NULL,
  node_id VARCHAR(240) NOT NULL,
  node_type TEXT,
  name TEXT,
  ordinal INTEGER,
  target_resource_id VARCHAR(240),
  target_binding_key TEXT,
  override_model_id VARCHAR(240),
  prompt_template TEXT,
  timeout_seconds INTEGER,
  input_schema TEXT,
  output_schema TEXT,
  result_schema TEXT,
  input_mapping TEXT,
  argument_mapping TEXT,
  condition_expression TEXT,
  form_schema TEXT,
  layout TEXT,
  query_expression TEXT,
  input_expression TEXT,
  top_k_expression TEXT,
  start_id_expression TEXT,
  end_id_expression TEXT,
  max_depth_expression TEXT,
  resource_parameter_id VARCHAR(240),
  agent_resource_id VARCHAR(240),
  skill_resource_id VARCHAR(240),
  tool_resource_id VARCHAR(240),
  knowledge_resource_id VARCHAR(240),
  graph_resource_id VARCHAR(240),
  human_prompt TEXT,
  human_fields TEXT,
  human_options TEXT,
  human_expires_at TEXT,
  human_timeout_seconds INTEGER,
  human_schema TEXT,
  strategy TEXT,
  expression_left TEXT,
  expression_right TEXT,
  expression_op TEXT,
  node_fields TEXT,
  config_fields TEXT,
  blank_config_references TEXT,
  status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
  row_version BIGINT NOT NULL DEFAULT 1,
  created_at TIMESTAMPTZ NOT NULL,
  updated_at TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (revision_id,node_id)
);

CREATE TABLE workflow_edge (
  revision_id VARCHAR(240) NOT NULL,
  edge_id VARCHAR(240) NOT NULL,
  source_node_id VARCHAR(240),
  target_node_id VARCHAR(240),
  ordinal INTEGER,
  condition_expression TEXT,
  layout TEXT,
  edge_fields TEXT,
  status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
  row_version BIGINT NOT NULL DEFAULT 1,
  created_at TIMESTAMPTZ NOT NULL,
  updated_at TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (revision_id,edge_id)
);

CREATE TABLE agent_definition (
  revision_id VARCHAR(240) NOT NULL,
  model_resource_id VARCHAR(240),
  system_prompt TEXT,
  max_steps INTEGER,
  reply_style TEXT,
  reasoning_effort TEXT,
  input_schema TEXT,
  output_schema TEXT,
  prompt_variables TEXT,
  timeout_seconds INTEGER,
  configured_fields TEXT,
  blank_references TEXT,
  status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
  row_version BIGINT NOT NULL DEFAULT 1,
  created_at TIMESTAMPTZ NOT NULL,
  updated_at TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (revision_id)
);

CREATE TABLE model_definition (
  revision_id VARCHAR(240) NOT NULL,
  provider TEXT,
  protocol TEXT,
  base_url TEXT,
  provider_model TEXT,
  credential_ref TEXT,
  max_tokens BIGINT,
  context_window BIGINT,
  temperature DOUBLE PRECISION,
  dimension INTEGER,
  timeout_seconds INTEGER,
  rerank_protocol TEXT,
  asr_protocol TEXT,
  tts_protocol TEXT,
  price_version TEXT,
  provider_options TEXT,
  supported_reasoning_efforts TEXT,
  headers TEXT,
  credential_prefix TEXT,
  rerank_path TEXT,
  asr_path TEXT,
  tts_path TEXT,
  vision_path TEXT,
  chat_path TEXT,
  voice TEXT,
  language TEXT,
  system_prompt TEXT,
  max_steps INTEGER,
  reply_style TEXT,
  reasoning_effort TEXT,
  input_schema TEXT,
  output_schema TEXT,
  prompt_variables TEXT,
  configured_fields TEXT,
  blank_references TEXT,
  status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
  row_version BIGINT NOT NULL DEFAULT 1,
  created_at TIMESTAMPTZ NOT NULL,
  updated_at TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (revision_id)
);

CREATE TABLE tool_definition (
  revision_id VARCHAR(240) NOT NULL,
  tool_kind TEXT,
  url TEXT,
  http_method TEXT,
  credential_ref TEXT,
  timeout_seconds INTEGER,
  read_only BOOLEAN,
  script_resource_id VARCHAR(240),
  java_tool_name TEXT,
  headers TEXT,
  input_schema TEXT,
  output_schema TEXT,
  output_mapping TEXT,
  arguments_schema TEXT,
  identity_mapping TEXT,
  parameter_mapping TEXT,
  body TEXT,
  credential_prefix TEXT,
  policy_type VARCHAR(64),
  configured_fields TEXT,
  blank_references TEXT,
  status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
  row_version BIGINT NOT NULL DEFAULT 1,
  created_at TIMESTAMPTZ NOT NULL,
  updated_at TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (revision_id)
);

CREATE TABLE script_definition (
  revision_id VARCHAR(240) NOT NULL,
  package_id VARCHAR(240),
  arguments_schema TEXT,
  timeout_seconds INTEGER,
  script_id TEXT,
  kind TEXT,
  read_only BOOLEAN,
  configured_fields TEXT,
  blank_references TEXT,
  status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
  row_version BIGINT NOT NULL DEFAULT 1,
  created_at TIMESTAMPTZ NOT NULL,
  updated_at TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (revision_id)
);

CREATE TABLE skill_definition (
  revision_id VARCHAR(240) NOT NULL,
  package_id VARCHAR(240),
  native_skill_id TEXT,
  description TEXT,
  configured_fields TEXT,
  blank_references TEXT,
  status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
  row_version BIGINT NOT NULL DEFAULT 1,
  created_at TIMESTAMPTZ NOT NULL,
  updated_at TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (revision_id)
);

CREATE TABLE mcp_definition (
  revision_id VARCHAR(240) NOT NULL,
  transport TEXT,
  endpoint_url TEXT,
  credential_ref TEXT,
  read_only BOOLEAN,
  timeout_seconds INTEGER,
  script_package_id VARCHAR(240),
  headers TEXT,
  identity_mapping TEXT,
  credential_prefix TEXT,
  arguments TEXT,
  environment_refs TEXT,
  protocol_versions TEXT,
  configured_fields TEXT,
  blank_references TEXT,
  status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
  row_version BIGINT NOT NULL DEFAULT 1,
  created_at TIMESTAMPTZ NOT NULL,
  updated_at TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (revision_id)
);

CREATE TABLE workflow_definition (
  revision_id VARCHAR(240) NOT NULL,
  input_schema TEXT,
  context_variables TEXT,
  max_parallel INTEGER,
  viewport TEXT,
  configured_fields TEXT,
  blank_references TEXT,
  status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
  row_version BIGINT NOT NULL DEFAULT 1,
  created_at TIMESTAMPTZ NOT NULL,
  updated_at TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (revision_id)
);

CREATE TABLE knowledge_base_definition (
  revision_id VARCHAR(240) NOT NULL,
  embedding_model_id VARCHAR(240),
  rerank_model_id VARCHAR(240),
  vision_model_id VARCHAR(240),
  ocr_model_id VARCHAR(240),
  chunk_size INTEGER,
  chunk_overlap INTEGER,
  vector_endpoint TEXT,
  vector_credential_ref TEXT,
  retrieval_mode TEXT,
  parser_options TEXT,
  keyword_fallback BOOLEAN,
  ocr_max_pages INTEGER,
  configured_fields TEXT,
  blank_references TEXT,
  status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
  row_version BIGINT NOT NULL DEFAULT 1,
  created_at TIMESTAMPTZ NOT NULL,
  updated_at TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (revision_id)
);

CREATE TABLE graph_definition (
  revision_id VARCHAR(240) NOT NULL,
  model_resource_id VARCHAR(240),
  extraction_model_id VARCHAR(240),
  knowledge_resource_id VARCHAR(240),
  configured_fields TEXT,
  blank_references TEXT,
  status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
  row_version BIGINT NOT NULL DEFAULT 1,
  created_at TIMESTAMPTZ NOT NULL,
  updated_at TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (revision_id)
);

ALTER TABLE asset_resource ADD CHECK (resource_type IN ('AGENT','MODEL','TOOL','SCRIPT','SKILL','MCP','WORKFLOW','KNOWLEDGE','GRAPH'));

ALTER TABLE asset_revision ADD CHECK (revision_kind IN ('DRAFT','PUBLISHED','EXECUTION_SNAPSHOT'));

ALTER TABLE asset_resource ADD UNIQUE(id,resource_type);

ALTER TABLE asset_revision ADD UNIQUE(resource_id,id);

ALTER TABLE asset_revision ADD UNIQUE(id,resource_type);

CREATE UNIQUE INDEX asset_one_draft ON asset_revision(resource_id) WHERE revision_kind='DRAFT' AND status_cd='VALID';

CREATE UNIQUE INDEX asset_published_number ON asset_revision(resource_id,published_version) WHERE revision_kind='PUBLISHED';

CREATE INDEX asset_catalog ON asset_resource(resource_type,owner_org_id,lifecycle_status,id);

CREATE INDEX asset_owner ON asset_resource(owner_principal_id,resource_type,id);

CREATE INDEX asset_dependency_target ON asset_dependency(target_resource_id,revision_id);

CREATE UNIQUE INDEX asset_dependency_key ON asset_dependency(revision_id,binding_source,binding_role,binding_key,target_resource_id) WHERE status_cd='VALID';

ALTER TABLE asset_dependency ADD CHECK(binding_source IN ('EXPLICIT','CONFIG'));

CREATE INDEX asset_revision_resource ON asset_revision(resource_id,revision_kind);

ALTER TABLE agent_definition ADD COLUMN resource_type VARCHAR(80) NOT NULL DEFAULT 'AGENT' CHECK(resource_type='AGENT');

ALTER TABLE model_definition ADD COLUMN resource_type VARCHAR(80) NOT NULL DEFAULT 'MODEL' CHECK(resource_type='MODEL');

ALTER TABLE tool_definition ADD COLUMN resource_type VARCHAR(80) NOT NULL DEFAULT 'TOOL' CHECK(resource_type='TOOL');

ALTER TABLE script_definition ADD COLUMN resource_type VARCHAR(80) NOT NULL DEFAULT 'SCRIPT' CHECK(resource_type='SCRIPT');

ALTER TABLE skill_definition ADD COLUMN resource_type VARCHAR(80) NOT NULL DEFAULT 'SKILL' CHECK(resource_type='SKILL');

ALTER TABLE mcp_definition ADD COLUMN resource_type VARCHAR(80) NOT NULL DEFAULT 'MCP' CHECK(resource_type='MCP');

ALTER TABLE workflow_definition ADD COLUMN resource_type VARCHAR(80) NOT NULL DEFAULT 'WORKFLOW' CHECK(resource_type='WORKFLOW');

ALTER TABLE knowledge_base_definition ADD COLUMN resource_type VARCHAR(80) NOT NULL DEFAULT 'KNOWLEDGE' CHECK(resource_type='KNOWLEDGE');

ALTER TABLE graph_definition ADD COLUMN resource_type VARCHAR(80) NOT NULL DEFAULT 'GRAPH' CHECK(resource_type='GRAPH');

ALTER TABLE asset_resource ALTER COLUMN resource_type SET NOT NULL;

ALTER TABLE asset_resource ALTER COLUMN owner_principal_id SET NOT NULL;

ALTER TABLE asset_resource ALTER COLUMN lifecycle_status SET NOT NULL;

ALTER TABLE asset_resource ALTER COLUMN published_version SET NOT NULL;

ALTER TABLE asset_revision ALTER COLUMN resource_id SET NOT NULL;

ALTER TABLE asset_revision ALTER COLUMN resource_type SET NOT NULL;

ALTER TABLE asset_revision ALTER COLUMN revision_kind SET NOT NULL;

ALTER TABLE asset_revision ALTER COLUMN source_status SET NOT NULL;

ALTER TABLE asset_revision ALTER COLUMN name SET NOT NULL;

ALTER TABLE asset_revision ALTER COLUMN description SET NOT NULL;

ALTER TABLE asset_revision ALTER COLUMN category SET NOT NULL;

ALTER TABLE asset_revision ALTER COLUMN emoji SET NOT NULL;

ALTER TABLE asset_revision ALTER COLUMN version_notes SET NOT NULL;

ALTER TABLE asset_revision ALTER COLUMN definition_hash SET NOT NULL;

ALTER TABLE asset_revision_tag ALTER COLUMN ordinal SET NOT NULL;

ALTER TABLE asset_dependency ALTER COLUMN revision_id SET NOT NULL;

ALTER TABLE asset_dependency ALTER COLUMN target_resource_id SET NOT NULL;

ALTER TABLE asset_dependency ALTER COLUMN binding_role SET NOT NULL;

ALTER TABLE asset_dependency ALTER COLUMN binding_key SET NOT NULL;

ALTER TABLE asset_dependency ALTER COLUMN binding_source SET NOT NULL;

ALTER TABLE asset_dependency ALTER COLUMN ordinal SET NOT NULL;

ALTER TABLE script_package ALTER COLUMN resource_id SET NOT NULL;

ALTER TABLE script_package ALTER COLUMN relative_path SET NOT NULL;

ALTER TABLE script_package ALTER COLUMN sha256 SET NOT NULL;

ALTER TABLE script_package ALTER COLUMN interpreter SET NOT NULL;

ALTER TABLE script_package ALTER COLUMN arguments_schema SET NOT NULL;

ALTER TABLE script_argument ALTER COLUMN argument_name SET NOT NULL;

ALTER TABLE skill_package ALTER COLUMN resource_id SET NOT NULL;

ALTER TABLE skill_package ALTER COLUMN skill_name SET NOT NULL;

ALTER TABLE skill_package ALTER COLUMN description SET NOT NULL;

ALTER TABLE skill_package ALTER COLUMN relative_root SET NOT NULL;

ALTER TABLE model_capability ALTER COLUMN ordinal SET NOT NULL;

ALTER TABLE mcp_tool ALTER COLUMN ordinal SET NOT NULL;

ALTER TABLE mcp_allowed_tool ALTER COLUMN ordinal SET NOT NULL;

ALTER TABLE workflow_node ALTER COLUMN node_type SET NOT NULL;

ALTER TABLE workflow_node ALTER COLUMN ordinal SET NOT NULL;

ALTER TABLE workflow_edge ALTER COLUMN source_node_id SET NOT NULL;

ALTER TABLE workflow_edge ALTER COLUMN target_node_id SET NOT NULL;

ALTER TABLE workflow_edge ALTER COLUMN ordinal SET NOT NULL;

COMMENT ON COLUMN agent_definition.configured_fields IS '仅保存已映射配置字段的键名，用于还原缺省与null；不保存任何字段值';

COMMENT ON COLUMN agent_definition.blank_references IS '仅保存空字符串字段的键名，关系ID落NULL且接口空值原样还原';

COMMENT ON COLUMN model_definition.configured_fields IS '仅保存已映射配置字段的键名，用于还原缺省与null；不保存任何字段值';

COMMENT ON COLUMN model_definition.blank_references IS '仅保存空字符串字段的键名，关系ID落NULL且接口空值原样还原';

COMMENT ON COLUMN tool_definition.configured_fields IS '仅保存已映射配置字段的键名，用于还原缺省与null；不保存任何字段值';

COMMENT ON COLUMN tool_definition.blank_references IS '仅保存空字符串字段的键名，关系ID落NULL且接口空值原样还原';

COMMENT ON COLUMN script_definition.configured_fields IS '仅保存已映射配置字段的键名，用于还原缺省与null；不保存任何字段值';

COMMENT ON COLUMN script_definition.blank_references IS '仅保存空字符串字段的键名，关系ID落NULL且接口空值原样还原';

COMMENT ON COLUMN skill_definition.configured_fields IS '仅保存已映射配置字段的键名，用于还原缺省与null；不保存任何字段值';

COMMENT ON COLUMN skill_definition.blank_references IS '仅保存空字符串字段的键名，关系ID落NULL且接口空值原样还原';

COMMENT ON COLUMN mcp_definition.configured_fields IS '仅保存已映射配置字段的键名，用于还原缺省与null；不保存任何字段值';

COMMENT ON COLUMN mcp_definition.blank_references IS '仅保存空字符串字段的键名，关系ID落NULL且接口空值原样还原';

COMMENT ON COLUMN workflow_definition.configured_fields IS '仅保存已映射配置字段的键名，用于还原缺省与null；不保存任何字段值';

COMMENT ON COLUMN workflow_definition.blank_references IS '仅保存空字符串字段的键名，关系ID落NULL且接口空值原样还原';

COMMENT ON COLUMN knowledge_base_definition.configured_fields IS '仅保存已映射配置字段的键名，用于还原缺省与null；不保存任何字段值';

COMMENT ON COLUMN knowledge_base_definition.blank_references IS '仅保存空字符串字段的键名，关系ID落NULL且接口空值原样还原';

COMMENT ON COLUMN graph_definition.configured_fields IS '仅保存已映射配置字段的键名，用于还原缺省与null；不保存任何字段值';

COMMENT ON COLUMN graph_definition.blank_references IS '仅保存空字符串字段的键名，关系ID落NULL且接口空值原样还原';

COMMENT ON COLUMN asset_revision.published_at_value IS '原始ISO发布时间字符串，保留纳秒文本；published_at用于类型化时间查询';

COMMENT ON COLUMN asset_dependency.target_published_version IS '源bindingVersions编号；两遍导入后绑定实际target_revision_id，不猜造版本ID';
