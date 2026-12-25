-- newplatform 模式结构 DDL
-- 来源：127.0.0.1:55432/postgres，PostgreSQL 9.2.4
-- 包含：94 张表、1 个序列，以及索引、约束、默认值和注释
-- 仅导出结构；不含表数据、序列当前值、角色所有权和授权
-- 生成时间：2026-10-27T09:30:42+08:00

--
-- PostgreSQL database dump
--

SET statement_timeout = 0;
SET client_encoding = 'UTF8';
SET standard_conforming_strings = on;
SET check_function_bodies = false;
SET client_min_messages = warning;

--
-- Name: newplatform; Type: SCHEMA; Schema: -; Owner: -
--

CREATE SCHEMA newplatform;


SET search_path = newplatform, pg_catalog;

SET default_tablespace = '';

SET default_with_oids = false;

--
-- Name: agent_definition; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE agent_definition (
    revision_id character varying(240) NOT NULL,
    model_resource_id character varying(240),
    system_prompt text,
    max_steps integer,
    reply_style text,
    reasoning_effort text,
    input_schema text,
    output_schema text,
    prompt_variables text,
    timeout_seconds integer,
    configured_fields text,
    blank_references text,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    resource_type character varying(80) DEFAULT 'AGENT'::character varying NOT NULL,
    agent_role character varying(8),
    avatar_file_id character varying(240),
    CONSTRAINT agent_definition_agent_role_ck CHECK (((agent_role IS NULL) OR ((agent_role)::text = ANY ((ARRAY['MAIN'::character varying, 'SUB'::character varying])::text[])))),
    CONSTRAINT agent_definition_resource_type_check CHECK (((resource_type)::text = 'AGENT'::text)),
    CONSTRAINT agent_definition_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: COLUMN agent_definition.configured_fields; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN agent_definition.configured_fields IS '仅保存已映射配置字段的键名，用于还原缺省与null；不保存任何字段值';


--
-- Name: COLUMN agent_definition.blank_references; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN agent_definition.blank_references IS '仅保存空字符串字段的键名，关系ID落NULL且接口空值原样还原';


--
-- Name: COLUMN agent_definition.agent_role; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN agent_definition.agent_role IS 'Agent角色：MAIN主Agent、SUB子Agent；NULL表示历史记录未设置';


--
-- Name: COLUMN agent_definition.avatar_file_id; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN agent_definition.avatar_file_id IS 'Agent头像文件标识，不保存文件内容';


--
-- Name: asset_dependency; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE asset_dependency (
    id character varying(240) NOT NULL,
    revision_id character varying(240) NOT NULL,
    target_resource_id character varying(240) NOT NULL,
    target_revision_id character varying(240),
    target_published_version bigint,
    binding_role text NOT NULL,
    binding_key text NOT NULL,
    binding_source text NOT NULL,
    ordinal integer NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT asset_dependency_binding_source_check CHECK ((binding_source = ANY (ARRAY['EXPLICIT'::text, 'CONFIG'::text]))),
    CONSTRAINT asset_dependency_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: COLUMN asset_dependency.target_published_version; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN asset_dependency.target_published_version IS '源bindingVersions编号；两遍导入后绑定实际target_revision_id，不猜造版本ID';


--
-- Name: asset_favorite; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE asset_favorite (
    id character varying(240) NOT NULL,
    principal_id character varying(240) NOT NULL,
    resource_id character varying(240) NOT NULL,
    enabled boolean NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT asset_favorite_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE asset_favorite; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE asset_favorite IS '资源收藏，保留原业务ID与逻辑删除墓碑';


--
-- Name: COLUMN asset_favorite.principal_id; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN asset_favorite.principal_id IS '资源收藏字段：principalId';


--
-- Name: COLUMN asset_favorite.resource_id; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN asset_favorite.resource_id IS '资源收藏字段：resourceId';


--
-- Name: COLUMN asset_favorite.enabled; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN asset_favorite.enabled IS '资源收藏字段：enabled';


--
-- Name: asset_resource; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE asset_resource (
    id character varying(240) NOT NULL,
    record_resource_id character varying(240),
    resource_type text NOT NULL,
    owner_principal_id character varying(240) NOT NULL,
    owner_org_id character varying(240),
    lifecycle_status text NOT NULL,
    published_revision_id character varying(240),
    published_version bigint NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT asset_resource_resource_type_check CHECK ((resource_type = ANY (ARRAY['AGENT'::text, 'MODEL'::text, 'TOOL'::text, 'SCRIPT'::text, 'SKILL'::text, 'MCP'::text, 'WORKFLOW'::text, 'KNOWLEDGE'::text, 'GRAPH'::text]))),
    CONSTRAINT asset_resource_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: COLUMN asset_resource.record_resource_id; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN asset_resource.record_resource_id IS '记录外层资源关联标识，保留历史空串或空值，不替代目录主键';


--
-- Name: asset_revision; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE asset_revision (
    id character varying(240) NOT NULL,
    resource_id character varying(240) NOT NULL,
    resource_type text NOT NULL,
    owner_principal_id character varying(240),
    diagnostic boolean,
    revision_kind text NOT NULL,
    published_version bigint,
    source_status text NOT NULL,
    name text NOT NULL,
    description text NOT NULL,
    category text NOT NULL,
    emoji text NOT NULL,
    version_notes text NOT NULL,
    owner_org_id character varying(240),
    owner_org_field_state character varying(8) NOT NULL,
    owner_org_literal text,
    definition_hash character(64) NOT NULL,
    published_at timestamp with time zone,
    published_at_value text,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT asset_revision_owner_org_field_state_check CHECK (((owner_org_field_state)::text = ANY ((ARRAY['ABSENT'::character varying, 'NULL'::character varying, 'EMPTY'::character varying, 'VALUE'::character varying])::text[]))),
    CONSTRAINT asset_revision_revision_kind_check CHECK ((revision_kind = ANY (ARRAY['DRAFT'::text, 'PUBLISHED'::text, 'EXECUTION_SNAPSHOT'::text]))),
    CONSTRAINT asset_revision_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: COLUMN asset_revision.owner_org_field_state; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN asset_revision.owner_org_field_state IS '组织字段输入形态：缺失、显式空值、空串或非空值，保留编辑缺省语义';


--
-- Name: COLUMN asset_revision.owner_org_literal; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN asset_revision.owner_org_literal IS '仅保存业务接受的纯空白组织原串；真实组织标识写入owner_org_id外键';


--
-- Name: COLUMN asset_revision.published_at_value; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN asset_revision.published_at_value IS '原始ISO发布时间字符串，保留纳秒文本；published_at用于类型化时间查询';


--
-- Name: asset_revision_tag; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE asset_revision_tag (
    revision_id character varying(240) NOT NULL,
    tag text NOT NULL,
    ordinal integer NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT asset_revision_tag_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: auth_bundle_grant; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE auth_bundle_grant (
    id character varying(240) NOT NULL,
    bundle_id character varying(240) NOT NULL,
    subject_type character varying(80) NOT NULL,
    subject_user_id character varying(240),
    subject_org_id character varying(240),
    org_scope character varying(80) NOT NULL,
    granted_by character varying(240) NOT NULL,
    granted_at timestamp with time zone,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT auth_bundle_grant_scope_ck CHECK (((org_scope)::text = ANY ((ARRAY['SELF'::character varying, 'SUBTREE'::character varying])::text[]))),
    CONSTRAINT auth_bundle_grant_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[]))),
    CONSTRAINT auth_bundle_grant_subject_ck CHECK ((((((subject_type)::text = 'USER'::text) AND (subject_user_id IS NOT NULL)) AND (subject_org_id IS NULL)) OR ((((subject_type)::text = 'ORG'::text) AND (subject_org_id IS NOT NULL)) AND (subject_user_id IS NULL))))
);


--
-- Name: TABLE auth_bundle_grant; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE auth_bundle_grant IS '资源包授权，保留原业务ID与逻辑删除墓碑';


--
-- Name: COLUMN auth_bundle_grant.bundle_id; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN auth_bundle_grant.bundle_id IS '资源包授权字段：bundleId';


--
-- Name: COLUMN auth_bundle_grant.subject_type; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN auth_bundle_grant.subject_type IS '资源包授权字段：subjectType';


--
-- Name: COLUMN auth_bundle_grant.subject_user_id; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN auth_bundle_grant.subject_user_id IS '资源包授权字段：subjectUserId';


--
-- Name: COLUMN auth_bundle_grant.subject_org_id; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN auth_bundle_grant.subject_org_id IS '资源包授权字段：subjectOrgId';


--
-- Name: COLUMN auth_bundle_grant.org_scope; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN auth_bundle_grant.org_scope IS '资源包授权字段：orgScope';


--
-- Name: COLUMN auth_bundle_grant.granted_by; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN auth_bundle_grant.granted_by IS '资源包授权字段：grantedBy';


--
-- Name: COLUMN auth_bundle_grant.granted_at; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN auth_bundle_grant.granted_at IS '资源包授权字段：grantedAt';


--
-- Name: auth_bundle_grant_action; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE auth_bundle_grant_action (
    grant_id character varying(240) NOT NULL,
    action_code character varying(80) NOT NULL,
    ordinal integer NOT NULL,
    snapshot_member boolean NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT auth_bundle_grant_action_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE auth_bundle_grant_action; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE auth_bundle_grant_action IS '资源包授权动作，逐项保存多值关系';


--
-- Name: COLUMN auth_bundle_grant_action.snapshot_member; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN auth_bundle_grant_action.snapshot_member IS '是否属于包授权最后一次动作快照，不包含更早移除项';


--
-- Name: auth_bundle_item; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE auth_bundle_item (
    bundle_id character varying(240) NOT NULL,
    resource_id character varying(240) NOT NULL,
    ordinal integer NOT NULL,
    snapshot_member boolean NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT auth_bundle_item_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE auth_bundle_item; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE auth_bundle_item IS '资源包成员，逐项保存多值关系';


--
-- Name: COLUMN auth_bundle_item.snapshot_member; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN auth_bundle_item.snapshot_member IS '是否属于父实体最后一次业务快照，供墓碑历史回显且排除更早移除项';


--
-- Name: auth_bundle_menu; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE auth_bundle_menu (
    bundle_id character varying(240) NOT NULL,
    menu_id character varying(80) NOT NULL,
    ordinal integer NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT auth_bundle_menu_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE auth_bundle_menu; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE auth_bundle_menu IS '资源包菜单成员，包授权主体与组织范围沿用auth_bundle_grant';


--
-- Name: COLUMN auth_bundle_menu.menu_id; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN auth_bundle_menu.menu_id IS 'NavigationService定义的稳定侧栏菜单标识，不是URL或功能资源ID';


--
-- Name: COLUMN auth_bundle_menu.ordinal; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN auth_bundle_menu.ordinal IS '资源包内菜单选择顺序';


--
-- Name: auth_resource_bundle; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE auth_resource_bundle (
    id character varying(240) NOT NULL,
    name character varying(160) NOT NULL,
    description text NOT NULL,
    created_by character varying(240) NOT NULL,
    business_updated_at timestamp with time zone,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT auth_resource_bundle_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE auth_resource_bundle; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE auth_resource_bundle IS '资源包，保留原业务ID与逻辑删除墓碑';


--
-- Name: COLUMN auth_resource_bundle.name; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN auth_resource_bundle.name IS '资源包字段：name';


--
-- Name: COLUMN auth_resource_bundle.description; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN auth_resource_bundle.description IS '资源包字段：description';


--
-- Name: COLUMN auth_resource_bundle.created_by; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN auth_resource_bundle.created_by IS '资源包字段：createdBy';


--
-- Name: COLUMN auth_resource_bundle.business_updated_at; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN auth_resource_bundle.business_updated_at IS '资源包字段：businessUpdatedAt';


--
-- Name: auth_resource_grant; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE auth_resource_grant (
    id character varying(240) NOT NULL,
    resource_id character varying(240) NOT NULL,
    subject_type character varying(80) NOT NULL,
    subject_user_id character varying(240),
    subject_org_id character varying(240),
    org_scope character varying(80) NOT NULL,
    granted_by character varying(240) NOT NULL,
    granted_at timestamp with time zone,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT auth_resource_grant_scope_ck CHECK (((org_scope)::text = ANY ((ARRAY['SELF'::character varying, 'SUBTREE'::character varying])::text[]))),
    CONSTRAINT auth_resource_grant_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[]))),
    CONSTRAINT auth_resource_grant_subject_ck CHECK ((((((subject_type)::text = 'USER'::text) AND (subject_user_id IS NOT NULL)) AND (subject_org_id IS NULL)) OR ((((subject_type)::text = 'ORG'::text) AND (subject_org_id IS NOT NULL)) AND (subject_user_id IS NULL))))
);


--
-- Name: TABLE auth_resource_grant; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE auth_resource_grant IS '直接资源授权，保留原业务ID与逻辑删除墓碑';


--
-- Name: COLUMN auth_resource_grant.resource_id; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN auth_resource_grant.resource_id IS '直接资源授权字段：resourceId';


--
-- Name: COLUMN auth_resource_grant.subject_type; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN auth_resource_grant.subject_type IS '直接资源授权字段：subjectType';


--
-- Name: COLUMN auth_resource_grant.subject_user_id; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN auth_resource_grant.subject_user_id IS '直接资源授权字段：subjectUserId';


--
-- Name: COLUMN auth_resource_grant.subject_org_id; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN auth_resource_grant.subject_org_id IS '直接资源授权字段：subjectOrgId';


--
-- Name: COLUMN auth_resource_grant.org_scope; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN auth_resource_grant.org_scope IS '直接资源授权字段：orgScope';


--
-- Name: COLUMN auth_resource_grant.granted_by; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN auth_resource_grant.granted_by IS '直接资源授权字段：grantedBy';


--
-- Name: COLUMN auth_resource_grant.granted_at; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN auth_resource_grant.granted_at IS '直接资源授权字段：grantedAt';


--
-- Name: auth_resource_grant_action; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE auth_resource_grant_action (
    grant_id character varying(240) NOT NULL,
    action_code character varying(80) NOT NULL,
    ordinal integer NOT NULL,
    snapshot_member boolean NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT auth_resource_grant_action_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE auth_resource_grant_action; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE auth_resource_grant_action IS '直接授权动作，逐项保存多值关系';


--
-- Name: COLUMN auth_resource_grant_action.snapshot_member; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN auth_resource_grant_action.snapshot_member IS '是否属于直接授权最后一次动作快照，不替代status_cd权限过滤';


--
-- Name: auto_schedule; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE auto_schedule (
    id character varying(240) NOT NULL,
    owner_principal_id character varying(240) NOT NULL,
    entry_resource_id character varying(240) NOT NULL,
    name text,
    trigger_kind character varying(80) NOT NULL,
    at_time timestamp with time zone,
    at_input text,
    interval_seconds bigint,
    cron_expression text,
    time_zone text NOT NULL,
    parameters text NOT NULL,
    misfire_policy character varying(80) NOT NULL,
    overlap_policy character varying(80) NOT NULL,
    max_queued integer,
    enabled boolean NOT NULL,
    next_at timestamp with time zone,
    last_scheduled_at timestamp with time zone,
    published_version bigint,
    scheduled_created_at timestamp with time zone,
    business_updated_at timestamp with time zone,
    row_version bigint DEFAULT 1 NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT auto_schedule_status_ck CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE auto_schedule; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE auto_schedule IS 'Schedule：结构化领域实体及关系';


--
-- Name: auto_schedule_resource; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE auto_schedule_resource (
    schedule_id character varying(240) NOT NULL,
    resource_id character varying(240) NOT NULL,
    revision_id character varying(240) NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT auto_schedule_resource_status_ck CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE auto_schedule_resource; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE auto_schedule_resource IS 'ScheduleResource：结构化领域实体及关系';


--
-- Name: auto_trigger; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE auto_trigger (
    id character varying(240) NOT NULL,
    owner_principal_id character varying(240) NOT NULL,
    schedule_id character varying(240) NOT NULL,
    entry_resource_id character varying(240) NOT NULL,
    scheduled_at timestamp with time zone NOT NULL,
    manual boolean NOT NULL,
    trigger_status character varying(80) NOT NULL,
    reason text,
    parameters text NOT NULL,
    run_id character varying(240),
    triggered_created_at timestamp with time zone,
    business_updated_at timestamp with time zone,
    row_version bigint DEFAULT 1 NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT auto_trigger_status_ck CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE auto_trigger; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE auto_trigger IS 'ScheduleTrigger：结构化领域实体及关系';


--
-- Name: auto_trigger_resource; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE auto_trigger_resource (
    trigger_id character varying(240) NOT NULL,
    resource_id character varying(240) NOT NULL,
    revision_id character varying(240) NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT auto_trigger_resource_status_ck CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE auto_trigger_resource; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE auto_trigger_resource IS 'TriggerResource：结构化领域实体及关系';


--
-- Name: chat_message; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE chat_message (
    id character varying(240) NOT NULL,
    owner_principal_id character varying(240) NOT NULL,
    session_id character varying(240) NOT NULL,
    run_id character varying(240),
    role character varying(80) NOT NULL,
    content text NOT NULL,
    sent_at timestamp with time zone NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT chat_message_status_ck CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE chat_message; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE chat_message IS 'Message：结构化领域实体及关系';


--
-- Name: chat_session; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE chat_session (
    id character varying(240) NOT NULL,
    owner_principal_id character varying(240) NOT NULL,
    entry_resource_id character varying(240),
    title text NOT NULL,
    opened_at timestamp with time zone,
    row_version bigint DEFAULT 1 NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    pinned boolean DEFAULT false NOT NULL,
    CONSTRAINT chat_session_status_ck CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE chat_session; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE chat_session IS 'Session：结构化领域实体及关系';


--
-- Name: COLUMN chat_session.pinned; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN chat_session.pinned IS '本人会话置顶状态，不改变会话创建或最近聊天时间';


--
-- Name: file_folder; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE file_folder (
    id character varying(240) NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    owner_principal_id character varying(240) NOT NULL,
    parent_folder_id character varying(240),
    name text NOT NULL,
    CONSTRAINT file_folder_status_cd_ck CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE file_folder; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE file_folder IS '按主体隔离的虚拟目录树';


--
-- Name: file_object; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE file_object (
    id character varying(240) NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    owner_principal_id character varying(240) NOT NULL,
    run_id character varying(240),
    execution_ref text,
    name text NOT NULL,
    size_bytes bigint NOT NULL,
    mime_type text NOT NULL,
    sha256 character(64) NOT NULL,
    category character varying(80) NOT NULL,
    storage_backend character varying(80) NOT NULL,
    endpoint text,
    region text,
    bucket text,
    object_key text NOT NULL,
    path_style boolean,
    access_key_credential_ref text,
    secret_key_credential_ref text,
    file_created_at_iso text,
    CONSTRAINT file_object_execution_ck CHECK (((run_id IS NULL) OR (execution_ref IS NULL))),
    CONSTRAINT file_object_status_cd_ck CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE file_object; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE file_object IS '冻结地址与双凭证引用的文件元数据';


--
-- Name: COLUMN file_object.file_created_at_iso; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN file_object.file_created_at_iso IS '文件原始创建ISO时间，独立于行created_at';


--
-- Name: file_personal_entry; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE file_personal_entry (
    id character varying(240) NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    file_id character varying(240) NOT NULL,
    owner_principal_id character varying(240) NOT NULL,
    folder_id character varying(240),
    display_name text NOT NULL,
    placement_lifecycle text,
    placement_updated_at_iso text,
    CONSTRAINT file_personal_entry_status_cd_ck CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE file_personal_entry; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE file_personal_entry IS '文件个人入口及显示名称';


--
-- Name: COLUMN file_personal_entry.placement_lifecycle; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN file_personal_entry.placement_lifecycle IS '原始入口业务生命周期，独立于status_cd逻辑删除状态';


--
-- Name: COLUMN file_personal_entry.placement_updated_at_iso; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN file_personal_entry.placement_updated_at_iso IS '个人入口业务更新时间，独立于行updated_at';


--
-- Name: file_write_job; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE file_write_job (
    id character varying(240) NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    file_id character varying(240),
    target_file_id character varying(240) NOT NULL,
    owner_principal_id character varying(240) NOT NULL,
    run_id character varying(240),
    execution_ref text,
    file_name text NOT NULL,
    mime_type text NOT NULL,
    file_category character varying(80) NOT NULL,
    file_created_at timestamp with time zone NOT NULL,
    relative_upload_path text,
    job_status character varying(80) NOT NULL,
    stage character varying(80),
    attempts integer,
    expected_sha256 character(64) NOT NULL,
    expected_size bigint NOT NULL,
    storage_backend character varying(80) NOT NULL,
    endpoint text,
    region text,
    bucket text,
    object_key text NOT NULL,
    path_style boolean,
    access_key_credential_ref text,
    secret_key_credential_ref text,
    error_code character varying(80),
    error_message text,
    file_created_at_iso text,
    state_updated_at_iso text,
    CONSTRAINT file_write_job_execution_ck CHECK (((run_id IS NULL) OR (execution_ref IS NULL))),
    CONSTRAINT file_write_job_status_cd_ck CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[]))),
    CONSTRAINT file_write_job_target_ck CHECK (((file_id IS NULL) OR ((file_id)::text = (target_file_id)::text)))
);


--
-- Name: TABLE file_write_job; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE file_write_job IS '无文件行时也可完整恢复的写入任务';


--
-- Name: COLUMN file_write_job.file_created_at_iso; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN file_write_job.file_created_at_iso IS '待提交文件的原始创建ISO时间，不受数据库时间精度影响';


--
-- Name: COLUMN file_write_job.state_updated_at_iso; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN file_write_job.state_updated_at_iso IS '写入任务原始状态更新时间，未更新时可为空';


--
-- Name: graph_definition; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE graph_definition (
    revision_id character varying(240) NOT NULL,
    model_resource_id character varying(240),
    extraction_model_id character varying(240),
    knowledge_resource_id character varying(240),
    configured_fields text,
    blank_references text,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    resource_type character varying(80) DEFAULT 'GRAPH'::character varying NOT NULL,
    CONSTRAINT graph_definition_resource_type_check CHECK (((resource_type)::text = 'GRAPH'::text)),
    CONSTRAINT graph_definition_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: COLUMN graph_definition.configured_fields; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN graph_definition.configured_fields IS '仅保存已映射配置字段的键名，用于还原缺省与null；不保存任何字段值';


--
-- Name: COLUMN graph_definition.blank_references; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN graph_definition.blank_references IS '仅保存空字符串字段的键名，关系ID落NULL且接口空值原样还原';


--
-- Name: graph_entity; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE graph_entity (
    id character varying(240) NOT NULL,
    graph_resource_id character varying(240) NOT NULL,
    owner_principal_id character varying(240),
    name text,
    entity_type character varying(80),
    properties_json text,
    extraction_id character varying(240),
    entity_version bigint NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT graph_entity_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE graph_entity; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE graph_entity IS 'Entity领域实体及原记录版本、时间、逻辑墓碑';


--
-- Name: graph_entity_source; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE graph_entity_source (
    id character varying(240) NOT NULL,
    entity_id character varying(240) NOT NULL,
    entity_version bigint NOT NULL,
    source_snapshot_id character varying(240) NOT NULL,
    graph_resource_id character varying(240) NOT NULL,
    ordinal integer NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT graph_entity_source_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE graph_entity_source; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE graph_entity_source IS 'EntitySource领域实体及原记录版本、时间、逻辑墓碑';


--
-- Name: graph_entity_version; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE graph_entity_version (
    id character varying(240) NOT NULL,
    entity_id character varying(240) NOT NULL,
    graph_resource_id character varying(240) NOT NULL,
    owner_principal_id character varying(240),
    version_no bigint NOT NULL,
    name text,
    entity_type character varying(80),
    properties_json text,
    extraction_id character varying(240),
    archived boolean DEFAULT false NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT graph_entity_version_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE graph_entity_version; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE graph_entity_version IS 'EntityVersion领域实体及原记录版本、时间、逻辑墓碑';


--
-- Name: graph_extraction; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE graph_extraction (
    id character varying(240) NOT NULL,
    graph_resource_id character varying(240) NOT NULL,
    owner_principal_id character varying(240),
    extraction_status character varying(80) NOT NULL,
    model_resource_id character varying(240),
    model_revision_id character varying(240),
    model_version bigint,
    execution_ref text,
    source_hash character varying(64),
    started_at timestamp with time zone,
    completed_at timestamp with time zone,
    error_code character varying(80),
    error_message text,
    legacy_failure_shape boolean DEFAULT false NOT NULL,
    projection_fields bigint DEFAULT 0 NOT NULL,
    source_created_at_text text,
    source_completed_at_text text,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT graph_extraction_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE graph_extraction; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE graph_extraction IS 'Extraction领域实体及原记录版本、时间、逻辑墓碑';


--
-- Name: graph_extraction_source; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE graph_extraction_source (
    id character varying(240) NOT NULL,
    extraction_id character varying(240) NOT NULL,
    source_snapshot_id character varying(240) NOT NULL,
    graph_resource_id character varying(240) NOT NULL,
    ordinal integer NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT graph_extraction_source_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE graph_extraction_source; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE graph_extraction_source IS 'ExtractionSource领域实体及原记录版本、时间、逻辑墓碑';


--
-- Name: graph_relation; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE graph_relation (
    id character varying(240) NOT NULL,
    graph_resource_id character varying(240) NOT NULL,
    owner_principal_id character varying(240),
    from_entity_id character varying(240) NOT NULL,
    to_entity_id character varying(240) NOT NULL,
    name text,
    relation_type character varying(80),
    properties_json text,
    extraction_id character varying(240),
    relation_version bigint NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT graph_relation_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE graph_relation; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE graph_relation IS 'Relation领域实体及原记录版本、时间、逻辑墓碑';


--
-- Name: graph_relation_source; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE graph_relation_source (
    id character varying(240) NOT NULL,
    relation_id character varying(240) NOT NULL,
    relation_version bigint NOT NULL,
    source_snapshot_id character varying(240) NOT NULL,
    graph_resource_id character varying(240) NOT NULL,
    ordinal integer NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT graph_relation_source_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE graph_relation_source; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE graph_relation_source IS 'RelationSource领域实体及原记录版本、时间、逻辑墓碑';


--
-- Name: graph_relation_version; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE graph_relation_version (
    id character varying(240) NOT NULL,
    relation_id character varying(240) NOT NULL,
    graph_resource_id character varying(240) NOT NULL,
    owner_principal_id character varying(240),
    version_no bigint NOT NULL,
    from_entity_id character varying(240) NOT NULL,
    to_entity_id character varying(240) NOT NULL,
    name text,
    relation_type character varying(80),
    properties_json text,
    extraction_id character varying(240),
    archived boolean DEFAULT false NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT graph_relation_version_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE graph_relation_version; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE graph_relation_version IS 'RelationVersion领域实体及原记录版本、时间、逻辑墓碑';


--
-- Name: graph_source; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE graph_source (
    id character varying(240) NOT NULL,
    graph_resource_id character varying(240) NOT NULL,
    owner_principal_id character varying(240),
    source_kind character varying(80) NOT NULL,
    origin_id character varying(240) NOT NULL,
    document_id character varying(240),
    origin_resource_id character varying(240),
    content_text text,
    content_hash character varying(64),
    source_version bigint,
    source_created_at timestamp with time zone,
    source_created_at_iso text,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT ck_graph_source_document_kind CHECK (((((source_kind)::text = 'TEXT'::text) AND (document_id IS NULL)) OR (((source_kind)::text = 'DOCUMENT'::text) AND (document_id IS NOT NULL)))),
    CONSTRAINT ck_graph_source_kind CHECK (((source_kind)::text = ANY ((ARRAY['TEXT'::character varying, 'DOCUMENT'::character varying])::text[]))),
    CONSTRAINT graph_source_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE graph_source; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE graph_source IS 'Source领域实体及原记录版本、时间、逻辑墓碑';


--
-- Name: COLUMN graph_source.source_created_at_iso; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN graph_source.source_created_at_iso IS '业务创建时间原String，保留纳秒和时区表达；缺失不补造';


--
-- Name: graph_source_snapshot; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE graph_source_snapshot (
    id character varying(240) NOT NULL,
    document_id character varying(240),
    source_id character varying(240) NOT NULL,
    graph_resource_id character varying(240) NOT NULL,
    source_version bigint,
    file_id character varying(240),
    generation_id character varying(240),
    original_generation_id character varying(240),
    content_hash character varying(64),
    snapshot_state character varying(80) NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT graph_source_snapshot_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE graph_source_snapshot; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE graph_source_snapshot IS 'Snapshot领域实体及原记录版本、时间、逻辑墓碑';


--
-- Name: iam_login_session; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE iam_login_session (
    id character varying(240) NOT NULL,
    user_id character varying(240) NOT NULL,
    session_kind character varying(80) NOT NULL,
    name text,
    expires_at timestamp with time zone NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT iam_login_session_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE iam_login_session; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE iam_login_session IS '登录会话，保留原业务ID与逻辑删除墓碑';


--
-- Name: COLUMN iam_login_session.user_id; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN iam_login_session.user_id IS '登录会话字段：userId';


--
-- Name: COLUMN iam_login_session.session_kind; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN iam_login_session.session_kind IS '登录会话字段：sessionKind';


--
-- Name: COLUMN iam_login_session.name; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN iam_login_session.name IS '登录会话字段：name';


--
-- Name: COLUMN iam_login_session.expires_at; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN iam_login_session.expires_at IS '登录会话字段：expiresAt';


--
-- Name: iam_org; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE iam_org (
    id character varying(240) NOT NULL,
    parent_id character varying(240),
    name character varying(160) NOT NULL,
    org_type character varying(80) NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT iam_org_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE iam_org; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE iam_org IS '组织，保留原业务ID与逻辑删除墓碑';


--
-- Name: COLUMN iam_org.parent_id; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN iam_org.parent_id IS '组织字段：parentId';


--
-- Name: COLUMN iam_org.name; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN iam_org.name IS '组织字段：name';


--
-- Name: COLUMN iam_org.org_type; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN iam_org.org_type IS '组织字段：orgType';


--
-- Name: iam_principal; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE iam_principal (
    id character varying(240) NOT NULL,
    principal_type character varying(80) NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT iam_principal_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[]))),
    CONSTRAINT iam_principal_type_ck CHECK (((principal_type)::text = ANY ((ARRAY['USER'::character varying, 'API_KEY'::character varying, 'SYSTEM'::character varying])::text[])))
);


--
-- Name: TABLE iam_principal; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE iam_principal IS '主体，保留原业务ID与逻辑删除墓碑';


--
-- Name: COLUMN iam_principal.principal_type; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN iam_principal.principal_type IS '主体字段：principalType';


--
-- Name: iam_user; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE iam_user (
    id character varying(240) NOT NULL,
    display_name character varying(160) NOT NULL,
    enabled boolean NOT NULL,
    identity_source character varying(80),
    source_present boolean NOT NULL,
    last_verified_at timestamp with time zone,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT iam_user_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE iam_user; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE iam_user IS '人员，保留原业务ID与逻辑删除墓碑';


--
-- Name: COLUMN iam_user.display_name; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN iam_user.display_name IS '人员字段：displayName';


--
-- Name: COLUMN iam_user.enabled; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN iam_user.enabled IS '人员字段：enabled';


--
-- Name: COLUMN iam_user.identity_source; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN iam_user.identity_source IS '人员字段：identitySource';


--
-- Name: COLUMN iam_user.source_present; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN iam_user.source_present IS '旧source字段是否显式存在；缺省保留MOCK语义且回显不补字段';


--
-- Name: COLUMN iam_user.last_verified_at; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN iam_user.last_verified_at IS '人员字段：lastVerifiedAt';


--
-- Name: iam_user_org; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE iam_user_org (
    user_id character varying(240) NOT NULL,
    org_id character varying(240) NOT NULL,
    ordinal integer NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT iam_user_org_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE iam_user_org; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE iam_user_org IS '人员组织成员，逐项保存多值关系';


--
-- Name: iam_user_role; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE iam_user_role (
    user_id character varying(240) NOT NULL,
    role_code character varying(80) NOT NULL,
    ordinal integer NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT iam_user_role_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE iam_user_role; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE iam_user_role IS '人员角色，逐项保存多值关系';


--
-- Name: kb_chunk; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE kb_chunk (
    id character varying(240) NOT NULL,
    knowledge_resource_id character varying(240) NOT NULL,
    owner_principal_id character varying(240),
    document_id character varying(240) NOT NULL,
    document_version bigint NOT NULL,
    generation_id character varying(240) NOT NULL,
    file_id character varying(240) NOT NULL,
    ordinal integer NOT NULL,
    page_number integer,
    source_location text,
    content text,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT kb_chunk_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE kb_chunk; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE kb_chunk IS 'Chunk领域实体及原记录版本、时间、逻辑墓碑';


--
-- Name: kb_document; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE kb_document (
    id character varying(240) NOT NULL,
    knowledge_resource_id character varying(240) NOT NULL,
    owner_principal_id character varying(240),
    name text,
    source_version bigint NOT NULL,
    document_status character varying(80) NOT NULL,
    active_generation_id character varying(240),
    latest_job_id character varying(240),
    error_code character varying(80),
    error_message text,
    source_created_at timestamp with time zone,
    current_index_active boolean DEFAULT false NOT NULL,
    document_embedding_model_id character varying(240),
    document_chunk_count integer,
    previous_index_fields bigint,
    previous_id character varying(240),
    previous_resource_id character varying(240),
    previous_file_id character varying(240),
    previous_name text,
    previous_source_version bigint,
    previous_status character varying(80),
    previous_job_id character varying(240),
    previous_collection text,
    previous_embedding_model_id character varying(240),
    previous_chunk_count integer,
    previous_error_code character varying(80),
    previous_error_message text,
    previous_created_at text,
    previous_active_generation character varying(240),
    previous_embedding_model_version bigint,
    previous_vector_endpoint text,
    previous_vector_credential_ref text,
    previous_chunk_size integer,
    previous_chunk_overlap integer,
    previous_ocr_model_id character varying(240),
    source_created_at_text text,
    document_index_settings_present boolean DEFAULT false NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT kb_document_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE kb_document; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE kb_document IS 'Document领域实体及原记录版本、时间、逻辑墓碑';


--
-- Name: COLUMN kb_document.previous_index_fields; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN kb_document.previous_index_fields IS 'previousIndex固定字段存在位图；业务值分列保存，不存整快照JSON';


--
-- Name: COLUMN kb_document.previous_created_at; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN kb_document.previous_created_at IS 'checkpoint原始时间文本，保留旧投影的精度和格式';


--
-- Name: kb_document_version; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE kb_document_version (
    id character varying(240) NOT NULL,
    document_id character varying(240) NOT NULL,
    knowledge_resource_id character varying(240) NOT NULL,
    owner_principal_id character varying(240),
    source_version bigint NOT NULL,
    file_id character varying(240) NOT NULL,
    name text,
    source_status character varying(80),
    source_job_id character varying(240),
    source_collection text,
    source_embedding_model_id character varying(240),
    source_chunk_count integer,
    source_error_code character varying(80),
    source_error_message text,
    source_created_at timestamp with time zone,
    source_generation_id character varying(240),
    source_created_at_text text,
    source_index_settings_present boolean DEFAULT false NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT kb_document_version_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE kb_document_version; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE kb_document_version IS 'DocumentVersion领域实体及原记录版本、时间、逻辑墓碑';


--
-- Name: kb_index_generation; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE kb_index_generation (
    id character varying(240) NOT NULL,
    document_id character varying(240) NOT NULL,
    source_version bigint NOT NULL,
    job_id character varying(240),
    collection_name text,
    generation_status character varying(80) NOT NULL,
    embedding_model_id character varying(240),
    embedding_revision_id character varying(240),
    embedding_model_version bigint,
    vector_dimension integer,
    vector_endpoint text,
    vector_credential_ref text,
    chunk_size integer,
    chunk_overlap integer,
    parser_options_json text,
    chunk_count integer DEFAULT 0 NOT NULL,
    activated_at timestamp with time zone,
    original_generation_id character varying(240),
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT kb_index_generation_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE kb_index_generation; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE kb_index_generation IS 'Generation领域实体及原记录版本、时间、逻辑墓碑';


--
-- Name: kb_job; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE kb_job (
    id character varying(240) NOT NULL,
    knowledge_resource_id character varying(240),
    document_id character varying(240),
    source_document_id character varying(240),
    source_file_id character varying(240),
    owner_principal_id character varying(240),
    operation character varying(80) NOT NULL,
    job_status character varying(80) NOT NULL,
    stage character varying(80),
    attempts integer DEFAULT 0 NOT NULL,
    generation_id character varying(240),
    cleanup_collection text,
    vector_endpoint text,
    vector_credential_ref text,
    embedding_revision_id character varying(240),
    error_code character varying(80),
    error_message text,
    updated_stage_at timestamp with time zone,
    source_created_at timestamp with time zone,
    operation_options_json text,
    source_created_at_text text,
    source_updated_at_text text,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT kb_job_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE kb_job; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE kb_job IS 'Job领域实体及原记录版本、时间、逻辑墓碑';


--
-- Name: knowledge_base_definition; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE knowledge_base_definition (
    revision_id character varying(240) NOT NULL,
    embedding_model_id character varying(240),
    rerank_model_id character varying(240),
    vision_model_id character varying(240),
    ocr_model_id character varying(240),
    chunk_size integer,
    chunk_overlap integer,
    vector_endpoint text,
    vector_credential_ref text,
    retrieval_mode text,
    parser_options text,
    keyword_fallback boolean,
    ocr_max_pages integer,
    configured_fields text,
    blank_references text,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    resource_type character varying(80) DEFAULT 'KNOWLEDGE'::character varying NOT NULL,
    CONSTRAINT knowledge_base_definition_resource_type_check CHECK (((resource_type)::text = 'KNOWLEDGE'::text)),
    CONSTRAINT knowledge_base_definition_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: COLUMN knowledge_base_definition.configured_fields; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN knowledge_base_definition.configured_fields IS '仅保存已映射配置字段的键名，用于还原缺省与null；不保存任何字段值';


--
-- Name: COLUMN knowledge_base_definition.blank_references; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN knowledge_base_definition.blank_references IS '仅保存空字符串字段的键名，关系ID落NULL且接口空值原样还原';


--
-- Name: mcp_allowed_tool; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE mcp_allowed_tool (
    revision_id character varying(240) NOT NULL,
    tool_name text NOT NULL,
    ordinal integer NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT mcp_allowed_tool_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: mcp_definition; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE mcp_definition (
    revision_id character varying(240) NOT NULL,
    transport text,
    endpoint_url text,
    credential_ref text,
    read_only boolean,
    timeout_seconds integer,
    script_package_id character varying(240),
    headers text,
    identity_mapping text,
    credential_prefix text,
    arguments text,
    environment_refs text,
    protocol_versions text,
    configured_fields text,
    blank_references text,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    resource_type character varying(80) DEFAULT 'MCP'::character varying NOT NULL,
    CONSTRAINT mcp_definition_resource_type_check CHECK (((resource_type)::text = 'MCP'::text)),
    CONSTRAINT mcp_definition_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: COLUMN mcp_definition.configured_fields; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN mcp_definition.configured_fields IS '仅保存已映射配置字段的键名，用于还原缺省与null；不保存任何字段值';


--
-- Name: COLUMN mcp_definition.blank_references; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN mcp_definition.blank_references IS '仅保存空字符串字段的键名，关系ID落NULL且接口空值原样还原';


--
-- Name: mcp_tool; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE mcp_tool (
    revision_id character varying(240) NOT NULL,
    tool_name text NOT NULL,
    description text,
    title text,
    input_schema text,
    output_schema text,
    annotations text,
    metadata text,
    ordinal integer NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT mcp_tool_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: memory_audit; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE memory_audit (
    id character varying(240) NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    memory_id character varying(240),
    source_memory_id character varying(240) NOT NULL,
    owner_principal_id character varying(240) NOT NULL,
    action_code character varying(80) NOT NULL,
    content_hash character(64),
    occurred_at timestamp with time zone NOT NULL,
    occurred_at_iso text,
    CONSTRAINT memory_audit_source_ck CHECK (((memory_id IS NULL) OR ((memory_id)::text = (source_memory_id)::text))),
    CONSTRAINT memory_audit_status_cd_ck CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE memory_audit; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE memory_audit IS '仅存动作及摘要的记忆审计';


--
-- Name: COLUMN memory_audit.occurred_at_iso; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN memory_audit.occurred_at_iso IS '原始审计发生ISO时间；occurred_at仅用于查询';


--
-- Name: memory_tag; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE memory_tag (
    memory_id character varying(240) NOT NULL,
    tag text NOT NULL,
    ordinal integer DEFAULT 0 NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT memory_tag_status_cd_ck CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE memory_tag; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE memory_tag IS '记忆标签；显式遗忘时擦除所有标签正文';


--
-- Name: COLUMN memory_tag.ordinal; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN memory_tag.ordinal IS '原始标签数组位置；作为关系键保留顺序与重复标签';


--
-- Name: memory_vector_job; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE memory_vector_job (
    id character varying(240) NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    memory_id character varying(240),
    source_memory_id character varying(240) NOT NULL,
    owner_principal_id character varying(240),
    operation character varying(80) NOT NULL,
    job_status character varying(80) NOT NULL,
    attempts integer NOT NULL,
    next_attempt_at timestamp with time zone,
    vector_collection text,
    vector_endpoint text,
    vector_credential_ref text,
    embedding_model_id character varying(240),
    embedding_revision_id character varying(240),
    embedding_model_version bigint,
    vector_dimension integer,
    expected_content_hash character(64),
    expected_content_revision_token text,
    error_code character varying(80),
    error_message text,
    job_created_at_iso text,
    state_updated_at_iso text,
    next_attempt_at_iso text,
    CONSTRAINT memory_vector_job_source_ck CHECK (((memory_id IS NULL) OR ((memory_id)::text = (source_memory_id)::text))),
    CONSTRAINT memory_vector_job_status_cd_ck CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE memory_vector_job; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE memory_vector_job IS '冻结向量落点与期望内容修订的补偿任务';


--
-- Name: COLUMN memory_vector_job.job_created_at_iso; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN memory_vector_job.job_created_at_iso IS '向量任务业务创建ISO时间，独立于行created_at';


--
-- Name: COLUMN memory_vector_job.state_updated_at_iso; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN memory_vector_job.state_updated_at_iso IS '向量任务业务状态更新时间，独立于行updated_at';


--
-- Name: COLUMN memory_vector_job.next_attempt_at_iso; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN memory_vector_job.next_attempt_at_iso IS '来源以ISO表达退避时间时保留原值，数值毫秒仍由next_attempt_at表达';


--
-- Name: meter_call_org; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE meter_call_org (
    call_id character varying(240) NOT NULL,
    org_id character varying(240) NOT NULL,
    ordinal integer NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT meter_call_org_status_ck CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE meter_call_org; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE meter_call_org IS 'CallOrg：结构化领域实体及关系';


--
-- Name: meter_call_quota; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE meter_call_quota (
    call_id character varying(240) NOT NULL,
    quota_id character varying(240) NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT meter_call_quota_status_ck CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE meter_call_quota; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE meter_call_quota IS 'CallQuota：结构化领域实体及关系';


--
-- Name: meter_model_call; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE meter_model_call (
    id character varying(240) NOT NULL,
    call_id character varying(240) NOT NULL,
    principal_id character varying(240) NOT NULL,
    run_id character varying(240),
    execution_ref text,
    api_key_id character varying(240),
    request_id character varying(240),
    model_resource_id character varying(240) NOT NULL,
    model_revision_id character varying(240),
    model_version bigint,
    model_name text NOT NULL,
    provider_model text NOT NULL,
    capability character varying(80) NOT NULL,
    price_version text,
    accounting_status character varying(80) NOT NULL,
    outcome character varying(80),
    started_at timestamp with time zone NOT NULL,
    finished_at timestamp with time zone,
    duration_ms bigint,
    input_tokens bigint,
    output_tokens bigint,
    total_tokens bigint,
    reserved_tokens bigint NOT NULL,
    input_upper_bound bigint,
    output_upper_bound bigint,
    token_bound_verified boolean NOT NULL,
    token_enforcement character varying(80) NOT NULL,
    raw_usage text,
    error_code character varying(80),
    row_version bigint DEFAULT 1 NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT meter_model_call_input_tokens_ck CHECK (((input_tokens IS NULL) OR (input_tokens >= 0))),
    CONSTRAINT meter_model_call_output_tokens_ck CHECK (((output_tokens IS NULL) OR (output_tokens >= 0))),
    CONSTRAINT meter_model_call_status_ck CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[]))),
    CONSTRAINT meter_model_call_total_tokens_ck CHECK (((total_tokens IS NULL) OR (total_tokens >= 0)))
);


--
-- Name: TABLE meter_model_call; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE meter_model_call IS 'Usage：结构化领域实体及关系';


--
-- Name: meter_quota_rule; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE meter_quota_rule (
    id character varying(240) NOT NULL,
    created_by character varying(240),
    subject_type character varying(80) NOT NULL,
    subject_principal_id character varying(240),
    subject_org_id character varying(240),
    org_scope character varying(80) NOT NULL,
    period_code character varying(80) NOT NULL,
    model_resource_id character varying(240),
    capability character varying(80),
    max_calls bigint,
    max_concurrent bigint,
    max_tokens bigint,
    enabled boolean NOT NULL,
    enforcement character varying(80) NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT meter_quota_rule_status_ck CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[]))),
    CONSTRAINT meter_quota_subject_ck CHECK (((((((subject_type)::text = 'GLOBAL'::text) AND (subject_principal_id IS NULL)) AND (subject_org_id IS NULL)) OR ((((subject_type)::text = 'USER'::text) AND (subject_principal_id IS NOT NULL)) AND (subject_org_id IS NULL))) OR ((((subject_type)::text = 'ORG'::text) AND (subject_principal_id IS NULL)) AND (subject_org_id IS NOT NULL))))
);


--
-- Name: TABLE meter_quota_rule; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE meter_quota_rule IS 'Quota：结构化领域实体及关系';


--
-- Name: migration_batch; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE migration_batch (
    id character varying(40) NOT NULL,
    source_instance text NOT NULL,
    source_schema character varying(63) NOT NULL,
    target_schema character varying(63) NOT NULL,
    batch_status character varying(20) NOT NULL,
    source_hash character(64) NOT NULL,
    source_counts_json text NOT NULL,
    target_hash character(64) NOT NULL,
    retained_fixtures_hash character(64) NOT NULL,
    error_code character varying(80),
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT migration_batch_batch_status_check CHECK (((batch_status)::text = ANY ((ARRAY['IMPORTING'::character varying, 'IMPORTED'::character varying, 'FAILED'::character varying])::text[])))
);


--
-- Name: TABLE migration_batch; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE migration_batch IS '离线迁移批次，保存来源身份、分类计数和已提交目标摘要，不保存业务正文';


--
-- Name: COLUMN migration_batch.source_counts_json; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN migration_batch.source_counts_json IS '只包含固定源kind的总数、有效数和墓碑数';


--
-- Name: COLUMN migration_batch.retained_fixtures_hash; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN migration_batch.retained_fixtures_hash IS '本轮显式验收保留清单原文件SHA-256；未提供清单时为空字节SHA-256';


--
-- Name: migration_item; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE migration_item (
    id bigint NOT NULL,
    batch_id character varying(40) NOT NULL,
    source_kind character varying(80) NOT NULL,
    source_id character varying(240) NOT NULL,
    mapping_scope character varying(20) NOT NULL,
    mapping_key character varying(64) NOT NULL,
    source_version bigint,
    source_hash character(64),
    source_status_cd character varying(12),
    target_table character varying(160),
    target_id text,
    relation_key text,
    target_hash character varying(64),
    result character varying(16) NOT NULL,
    error_code character varying(80),
    error_type character varying(240),
    sql_state character varying(5),
    retention_reason text,
    provenance text,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT migration_item_mapping_scope_check CHECK (((mapping_scope)::text = ANY ((ARRAY['SOURCE'::character varying, 'KIND'::character varying, 'KIND_TARGET'::character varying, 'FAILURE'::character varying])::text[]))),
    CONSTRAINT migration_item_result_check CHECK (((result)::text = ANY ((ARRAY['APPLIED'::character varying, 'RETAINED'::character varying, 'RETAINED_FIXTURE'::character varying, 'FAILED'::character varying])::text[]))),
    CONSTRAINT migration_item_source_status_cd_check CHECK (((source_status_cd IS NULL) OR ((source_status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[]))))
);


--
-- Name: TABLE migration_item; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE migration_item IS '逐源映射、kind级派生目标主键和安全异常，无业务payload及凭证';


--
-- Name: COLUMN migration_item.relation_key; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN migration_item.relation_key IS '目标实际主键值的JSON数组，不保存非主键业务字段';


--
-- Name: COLUMN migration_item.target_hash; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN migration_item.target_hash IS '目标行数据库摘要；源hash使用SHA-256；不含业务原文';


--
-- Name: COLUMN migration_item.retention_reason; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN migration_item.retention_reason IS '维护者明确批准的合成验收记录保留理由，不包含业务正文';


--
-- Name: COLUMN migration_item.provenance; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN migration_item.provenance IS '逐行保留决定对应的原验收脚本或证据位置';


--
-- Name: migration_item_id_seq; Type: SEQUENCE; Schema: newplatform; Owner: -
--

CREATE SEQUENCE migration_item_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;


--
-- Name: migration_item_id_seq; Type: SEQUENCE OWNED BY; Schema: newplatform; Owner: -
--

ALTER SEQUENCE migration_item_id_seq OWNED BY migration_item.id;


--
-- Name: model_capability; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE model_capability (
    revision_id character varying(240) NOT NULL,
    capability text NOT NULL,
    ordinal integer NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT model_capability_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: model_definition; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE model_definition (
    revision_id character varying(240) NOT NULL,
    provider text,
    protocol text,
    base_url text,
    provider_model text,
    credential_ref text,
    max_tokens bigint,
    context_window bigint,
    temperature double precision,
    dimension integer,
    timeout_seconds integer,
    rerank_protocol text,
    asr_protocol text,
    tts_protocol text,
    price_version text,
    provider_options text,
    supported_reasoning_efforts text,
    headers text,
    credential_prefix text,
    rerank_path text,
    asr_path text,
    tts_path text,
    vision_path text,
    chat_path text,
    voice text,
    language text,
    system_prompt text,
    max_steps integer,
    reply_style text,
    reasoning_effort text,
    input_schema text,
    output_schema text,
    prompt_variables text,
    configured_fields text,
    blank_references text,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    resource_type character varying(80) DEFAULT 'MODEL'::character varying NOT NULL,
    CONSTRAINT model_definition_resource_type_check CHECK (((resource_type)::text = 'MODEL'::text)),
    CONSTRAINT model_definition_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: COLUMN model_definition.configured_fields; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN model_definition.configured_fields IS '仅保存已映射配置字段的键名，用于还原缺省与null；不保存任何字段值';


--
-- Name: COLUMN model_definition.blank_references; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN model_definition.blank_references IS '仅保存空字符串字段的键名，关系ID落NULL且接口空值原样还原';


--
-- Name: native_agent_state; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE native_agent_state (
    id character varying(240) NOT NULL,
    principal_ref text,
    principal_ref_present boolean NOT NULL,
    session_namespace text NOT NULL,
    state_key text NOT NULL,
    state_version bigint,
    serialization_version integer,
    value_kind character varying(80) NOT NULL,
    state_json text,
    native_deleted boolean NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT native_agent_state_status_ck CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE native_agent_state; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE native_agent_state IS 'AgentState：结构化领域实体及关系';


--
-- Name: native_agent_state_item; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE native_agent_state_item (
    state_id character varying(240) NOT NULL,
    ordinal integer NOT NULL,
    item_json text NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT native_agent_state_item_status_ck CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE native_agent_state_item; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE native_agent_state_item IS 'AgentStateItem：结构化领域实体及关系';


--
-- Name: native_store_entry; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE native_store_entry (
    id character varying(240) NOT NULL,
    namespace_json text NOT NULL,
    namespace_hash character(64) NOT NULL,
    item_key text NOT NULL,
    store_version bigint,
    serialization_version integer,
    value_json text,
    native_deleted boolean NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT native_store_entry_status_ck CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE native_store_entry; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE native_store_entry IS 'NativeFile：结构化领域实体及关系';


--
-- Name: np_session_share; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE np_session_share (
    id character varying(240) NOT NULL,
    session_id character varying(240) NOT NULL,
    owner_principal_id character varying(240) NOT NULL,
    title text NOT NULL,
    revoked_at timestamp with time zone,
    row_version bigint DEFAULT 1 NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT np_session_share_status_ck CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE np_session_share; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE np_session_share IS '已登录链接持有者可读的会话分享元数据，来源删除后立即不可读';


--
-- Name: COLUMN np_session_share.id; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN np_session_share.id IS 'Values.id生成的随机UUID分享标识，撤销后永不恢复';


--
-- Name: COLUMN np_session_share.title; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN np_session_share.title IS '创建分享时的标题快照，不随源会话改名变化';


--
-- Name: COLUMN np_session_share.revoked_at; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN np_session_share.revoked_at IS '撤销时间，配合逻辑删除墓碑保留审计线索';


--
-- Name: np_session_share_message; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE np_session_share_message (
    share_id character varying(240) NOT NULL,
    ordinal integer NOT NULL,
    role character varying(80) NOT NULL,
    content text NOT NULL,
    sent_at timestamp with time zone NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT np_session_share_message_role_ck CHECK (((role)::text = ANY ((ARRAY['user'::character varying, 'assistant'::character varying])::text[]))),
    CONSTRAINT np_session_share_message_status_ck CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE np_session_share_message; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE np_session_share_message IS '分享时冻结的逐条用户/助手文本，不包含工具事件、系统prompt或附件授权';


--
-- Name: COLUMN np_session_share_message.ordinal; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN np_session_share_message.ordinal IS '按原消息时间和ID确定的冻结显示顺序，从1开始';


--
-- Name: COLUMN np_session_share_message.sent_at; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN np_session_share_message.sent_at IS '原消息发送时间，独立于分享快照创建时间';


--
-- Name: open_api_key; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE open_api_key (
    id character varying(240) NOT NULL,
    principal_id character varying(240) NOT NULL,
    name character varying(160) NOT NULL,
    owner_org_id character varying(240) NOT NULL,
    description text NOT NULL,
    secret_digest character(64) NOT NULL,
    secret_prefix text NOT NULL,
    enabled boolean NOT NULL,
    expires_at timestamp with time zone,
    revoked_at timestamp with time zone,
    created_by character varying(240) NOT NULL,
    business_created_at timestamp with time zone,
    business_updated_at timestamp with time zone,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT open_api_key_principal_ck CHECK (((principal_id)::text = ('api-key:'::text || (id)::text))),
    CONSTRAINT open_api_key_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE open_api_key; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE open_api_key IS '平台API Key，保留原业务ID与逻辑删除墓碑';


--
-- Name: COLUMN open_api_key.principal_id; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN open_api_key.principal_id IS '平台API Key字段：principalId';


--
-- Name: COLUMN open_api_key.name; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN open_api_key.name IS '平台API Key字段：name';


--
-- Name: COLUMN open_api_key.owner_org_id; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN open_api_key.owner_org_id IS '平台API Key字段：ownerOrgId';


--
-- Name: COLUMN open_api_key.description; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN open_api_key.description IS '平台API Key字段：description';


--
-- Name: COLUMN open_api_key.secret_digest; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN open_api_key.secret_digest IS '平台API Key字段：secretDigest';


--
-- Name: COLUMN open_api_key.secret_prefix; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN open_api_key.secret_prefix IS '平台API Key字段：secretPrefix';


--
-- Name: COLUMN open_api_key.enabled; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN open_api_key.enabled IS '平台API Key字段：enabled';


--
-- Name: COLUMN open_api_key.expires_at; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN open_api_key.expires_at IS '平台API Key字段：expiresAt';


--
-- Name: COLUMN open_api_key.revoked_at; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN open_api_key.revoked_at IS '平台API Key字段：revokedAt';


--
-- Name: COLUMN open_api_key.created_by; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN open_api_key.created_by IS '平台API Key字段：createdBy';


--
-- Name: COLUMN open_api_key.business_created_at; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN open_api_key.business_created_at IS '平台API Key字段：businessCreatedAt';


--
-- Name: COLUMN open_api_key.business_updated_at; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN open_api_key.business_updated_at IS '平台API Key字段：businessUpdatedAt';


--
-- Name: open_api_key_bundle; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE open_api_key_bundle (
    key_id character varying(240) NOT NULL,
    bundle_id character varying(240) NOT NULL,
    ordinal integer NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT open_api_key_bundle_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE open_api_key_bundle; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE open_api_key_bundle IS 'Key资源包绑定，逐项保存多值关系';


--
-- Name: open_api_key_scope; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE open_api_key_scope (
    key_id character varying(240) NOT NULL,
    scope_code character varying(80) NOT NULL,
    ordinal integer NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT open_api_key_scope_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE open_api_key_scope; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE open_api_key_scope IS 'Key接口范围，逐项保存多值关系';


--
-- Name: open_api_request; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE open_api_request (
    id character varying(240) NOT NULL,
    api_key_id character varying(240) NOT NULL,
    request_id character varying(240) NOT NULL,
    trace_id character varying(240) NOT NULL,
    http_method character varying(80) NOT NULL,
    request_path text NOT NULL,
    http_status integer NOT NULL,
    error_code character varying(80),
    outcome character varying(80) NOT NULL,
    duration_ms bigint NOT NULL,
    requested_at timestamp with time zone NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT open_api_request_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE open_api_request; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE open_api_request IS 'Key请求审计，保留原业务ID与逻辑删除墓碑';


--
-- Name: COLUMN open_api_request.api_key_id; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN open_api_request.api_key_id IS 'Key请求审计字段：apiKeyId';


--
-- Name: COLUMN open_api_request.request_id; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN open_api_request.request_id IS 'Key请求审计字段：requestId';


--
-- Name: COLUMN open_api_request.trace_id; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN open_api_request.trace_id IS 'Key请求审计字段：traceId';


--
-- Name: COLUMN open_api_request.http_method; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN open_api_request.http_method IS 'Key请求审计字段：httpMethod';


--
-- Name: COLUMN open_api_request.request_path; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN open_api_request.request_path IS 'Key请求审计字段：requestPath';


--
-- Name: COLUMN open_api_request.http_status; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN open_api_request.http_status IS 'Key请求审计字段：httpStatus';


--
-- Name: COLUMN open_api_request.error_code; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN open_api_request.error_code IS 'Key请求审计字段：errorCode';


--
-- Name: COLUMN open_api_request.outcome; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN open_api_request.outcome IS 'Key请求审计字段：outcome';


--
-- Name: COLUMN open_api_request.duration_ms; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN open_api_request.duration_ms IS 'Key请求审计字段：durationMs';


--
-- Name: COLUMN open_api_request.requested_at; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN open_api_request.requested_at IS 'Key请求审计字段：requestedAt';


--
-- Name: ops_archive; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE ops_archive (
    id character varying(240) NOT NULL,
    source_domain character varying(80) NOT NULL,
    source_kind character varying(80) NOT NULL,
    source_id character varying(240) NOT NULL,
    source_version bigint NOT NULL,
    owner_ref text,
    resource_ref text,
    anchor_at timestamp with time zone,
    archived_at timestamp with time zone,
    content_hash character varying(64) NOT NULL,
    archive_path text NOT NULL,
    archive_status character varying(80) NOT NULL,
    error_code character varying(80),
    original_data_retained boolean NOT NULL,
    source_format character varying(80) NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT ops_archive_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE ops_archive; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE ops_archive IS '治理领域明确实体：Archive，保留原标识版本时间和墓碑';


--
-- Name: COLUMN ops_archive.source_domain; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_archive.source_domain IS '治理字段：sourceDomain';


--
-- Name: COLUMN ops_archive.source_kind; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_archive.source_kind IS '明确的源实体类别，不作为动态表名';


--
-- Name: COLUMN ops_archive.source_id; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_archive.source_id IS '治理字段：sourceId';


--
-- Name: COLUMN ops_archive.source_version; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_archive.source_version IS '治理字段：sourceVersion';


--
-- Name: COLUMN ops_archive.owner_ref; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_archive.owner_ref IS '治理字段：ownerRef';


--
-- Name: COLUMN ops_archive.resource_ref; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_archive.resource_ref IS '治理字段：resourceRef';


--
-- Name: COLUMN ops_archive.anchor_at; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_archive.anchor_at IS '治理字段：anchorAt';


--
-- Name: COLUMN ops_archive.archived_at; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_archive.archived_at IS '原归档完成时间，不以通用更新时间替代';


--
-- Name: COLUMN ops_archive.content_hash; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_archive.content_hash IS '治理字段：contentHash';


--
-- Name: COLUMN ops_archive.archive_path; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_archive.archive_path IS '治理字段：archivePath';


--
-- Name: COLUMN ops_archive.archive_status; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_archive.archive_status IS '治理字段：archiveStatus';


--
-- Name: COLUMN ops_archive.error_code; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_archive.error_code IS '治理字段：errorCode';


--
-- Name: COLUMN ops_archive.original_data_retained; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_archive.original_data_retained IS '治理字段：originalDataRetained';


--
-- Name: COLUMN ops_archive.source_format; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_archive.source_format IS '治理字段：sourceFormat';


--
-- Name: ops_audit_chain_head; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE ops_audit_chain_head (
    id character varying(240) NOT NULL,
    sequence bigint NOT NULL,
    hash text NOT NULL,
    audit_event_id character varying(240) NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT ops_audit_chain_head_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE ops_audit_chain_head; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE ops_audit_chain_head IS '治理领域明确实体：AuditHead，保留原标识版本时间和墓碑';


--
-- Name: COLUMN ops_audit_chain_head.sequence; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_audit_chain_head.sequence IS '治理字段：sequence';


--
-- Name: COLUMN ops_audit_chain_head.hash; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_audit_chain_head.hash IS '治理字段：hash';


--
-- Name: COLUMN ops_audit_chain_head.audit_event_id; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_audit_chain_head.audit_event_id IS '治理字段：auditEventId';


--
-- Name: ops_audit_event; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE ops_audit_event (
    id character varying(240) NOT NULL,
    actor_ref text NOT NULL,
    run_id character varying(240),
    execution_ref text,
    resource_ref text,
    api_key_id character varying(240),
    request_id character varying(240),
    module character varying(80) NOT NULL,
    action_code character varying(80) NOT NULL,
    occurred_at timestamp with time zone NOT NULL,
    duration_ms bigint,
    error_code character varying(80),
    error_type text,
    tool_name text,
    details text NOT NULL,
    body_field_mask integer NOT NULL,
    chain_sequence bigint,
    previous_hash text,
    event_hash character(64),
    hash_format_version integer,
    hash_body_json text,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT ops_audit_chain_fields_ck CHECK (((((((chain_sequence IS NULL) AND (previous_hash IS NULL)) AND (event_hash IS NULL)) AND (hash_format_version IS NULL)) AND (hash_body_json IS NULL)) OR (((((chain_sequence IS NOT NULL) AND (previous_hash IS NOT NULL)) AND (event_hash IS NOT NULL)) AND (hash_format_version IS NOT NULL)) AND (hash_body_json IS NOT NULL)))),
    CONSTRAINT ops_audit_event_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE ops_audit_event; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE ops_audit_event IS '治理领域明确实体：Audit，保留原标识版本时间和墓碑';


--
-- Name: COLUMN ops_audit_event.actor_ref; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_audit_event.actor_ref IS '治理字段：actorRef';


--
-- Name: COLUMN ops_audit_event.run_id; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_audit_event.run_id IS '治理字段：runId';


--
-- Name: COLUMN ops_audit_event.execution_ref; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_audit_event.execution_ref IS '治理字段：executionRef';


--
-- Name: COLUMN ops_audit_event.resource_ref; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_audit_event.resource_ref IS '治理字段：resourceRef';


--
-- Name: COLUMN ops_audit_event.api_key_id; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_audit_event.api_key_id IS '治理字段：apiKeyId';


--
-- Name: COLUMN ops_audit_event.request_id; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_audit_event.request_id IS '治理字段：requestId';


--
-- Name: COLUMN ops_audit_event.module; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_audit_event.module IS '治理字段：module';


--
-- Name: COLUMN ops_audit_event.action_code; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_audit_event.action_code IS '治理字段：actionCode';


--
-- Name: COLUMN ops_audit_event.occurred_at; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_audit_event.occurred_at IS '治理字段：occurredAt';


--
-- Name: COLUMN ops_audit_event.duration_ms; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_audit_event.duration_ms IS '治理字段：durationMs';


--
-- Name: COLUMN ops_audit_event.error_code; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_audit_event.error_code IS '治理字段：errorCode';


--
-- Name: COLUMN ops_audit_event.error_type; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_audit_event.error_type IS '治理字段：errorType';


--
-- Name: COLUMN ops_audit_event.tool_name; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_audit_event.tool_name IS '治理字段：toolName';


--
-- Name: COLUMN ops_audit_event.details; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_audit_event.details IS '治理字段：details';


--
-- Name: COLUMN ops_audit_event.body_field_mask; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_audit_event.body_field_mask IS '正文存在位0至10依次为id,userId,orgIds,runId,resourceId,apiKeyId,requestId,module,action,timestamp,details；缺失字段不补造';


--
-- Name: COLUMN ops_audit_event.chain_sequence; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_audit_event.chain_sequence IS '治理字段：chainSequence';


--
-- Name: COLUMN ops_audit_event.previous_hash; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_audit_event.previous_hash IS '治理字段：previousHash';


--
-- Name: COLUMN ops_audit_event.event_hash; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_audit_event.event_hash IS '治理字段：eventHash';


--
-- Name: COLUMN ops_audit_event.hash_format_version; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_audit_event.hash_format_version IS '治理字段：hashFormatVersion';


--
-- Name: COLUMN ops_audit_event.hash_body_json; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_audit_event.hash_body_json IS '原脱敏摘要对象和精确时间字符串，禁止重签旧链';


--
-- Name: ops_audit_org; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE ops_audit_org (
    audit_id character varying(240) NOT NULL,
    org_id character varying(240) NOT NULL,
    ordinal integer NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT ops_audit_org_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE ops_audit_org; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE ops_audit_org IS '审计发生时组织事实，保留组织原值及数组顺序';


--
-- Name: ops_retention_policy; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE ops_retention_policy (
    id character varying(240) NOT NULL,
    maintained_by_ref text,
    session_days integer NOT NULL,
    file_days integer NOT NULL,
    knowledge_days integer NOT NULL,
    usage_days integer NOT NULL,
    audit_days integer NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT ops_retention_policy_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE ops_retention_policy; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE ops_retention_policy IS '治理领域明确实体：RetentionPolicy，保留原标识版本时间和墓碑';


--
-- Name: COLUMN ops_retention_policy.maintained_by_ref; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_retention_policy.maintained_by_ref IS '原策略owner，保存维护者历史归属';


--
-- Name: COLUMN ops_retention_policy.session_days; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_retention_policy.session_days IS '治理字段：sessionDays';


--
-- Name: COLUMN ops_retention_policy.file_days; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_retention_policy.file_days IS '治理字段：fileDays';


--
-- Name: COLUMN ops_retention_policy.knowledge_days; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_retention_policy.knowledge_days IS '治理字段：knowledgeDays';


--
-- Name: COLUMN ops_retention_policy.usage_days; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_retention_policy.usage_days IS '治理字段：usageDays';


--
-- Name: COLUMN ops_retention_policy.audit_days; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN ops_retention_policy.audit_days IS '治理字段：auditDays';


--
-- Name: personal_memory; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE personal_memory (
    id character varying(240) NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    owner_principal_id character varying(240) NOT NULL,
    content text NOT NULL,
    content_hash character(64) NOT NULL,
    content_revision_token text NOT NULL,
    content_updated_at timestamp with time zone NOT NULL,
    memory_status character varying(80) NOT NULL,
    index_status character varying(80),
    vector_collection text,
    vector_dimension integer,
    embedding_model_id character varying(240),
    embedding_revision_id character varying(240),
    embedding_model_version bigint,
    vector_endpoint text,
    vector_credential_ref text,
    memory_created_at_iso text,
    memory_updated_at_iso text,
    content_updated_at_iso text,
    CONSTRAINT personal_memory_status_cd_ck CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE personal_memory; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE personal_memory IS '个人显式记忆与独立内容修订';


--
-- Name: COLUMN personal_memory.memory_created_at_iso; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN personal_memory.memory_created_at_iso IS '记忆原始创建ISO时间，独立于行created_at';


--
-- Name: COLUMN personal_memory.memory_updated_at_iso; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN personal_memory.memory_updated_at_iso IS '记忆接口原始更新时间，不从内容token或行时间推导';


--
-- Name: COLUMN personal_memory.content_updated_at_iso; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN personal_memory.content_updated_at_iso IS '内容时间原始ISO值；content_updated_at仅用于查询';


--
-- Name: platform_record; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE platform_record (
    kind character varying(80) NOT NULL,
    id character varying(240) NOT NULL,
    owner_id character varying(120),
    resource_id character varying(240),
    payload text NOT NULL,
    version bigint DEFAULT 1 NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT platform_record_status CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: runtime_event; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE runtime_event (
    id character varying(240) NOT NULL,
    owner_principal_id character varying(240) NOT NULL,
    run_id character varying(240) NOT NULL,
    session_id character varying(240) NOT NULL,
    sequence bigint NOT NULL,
    event_type character varying(80) NOT NULL,
    node_id character varying(240),
    resource_id character varying(240),
    occurred_at timestamp with time zone NOT NULL,
    event_data text NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT runtime_event_status_ck CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE runtime_event; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE runtime_event IS 'Event：结构化领域实体及关系';


--
-- Name: runtime_interaction; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE runtime_interaction (
    id character varying(240) NOT NULL,
    owner_principal_id character varying(240) NOT NULL,
    run_id character varying(240) NOT NULL,
    node_id character varying(240) NOT NULL,
    interaction_status character varying(80) NOT NULL,
    prompt_text text,
    input_fields text,
    input_schema text,
    form_schema text,
    result_schema text,
    timeout_seconds bigint,
    expires_at timestamp with time zone,
    response_data text,
    response_request_id text,
    responded_at timestamp with time zone,
    requested_at timestamp with time zone,
    row_version bigint DEFAULT 1 NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT runtime_interaction_status_ck CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE runtime_interaction; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE runtime_interaction IS 'Interaction：结构化领域实体及关系';


--
-- Name: runtime_node_run; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE runtime_node_run (
    run_id character varying(240) NOT NULL,
    node_id character varying(240) NOT NULL,
    workflow_revision_id character varying(240) NOT NULL,
    node_type character varying(80) NOT NULL,
    node_status character varying(80) NOT NULL,
    input_data text,
    output_data text,
    started_at timestamp with time zone,
    finished_at timestamp with time zone,
    error_code character varying(80),
    error_type text,
    row_version bigint DEFAULT 1 NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT runtime_node_run_status_ck CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE runtime_node_run; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE runtime_node_run IS 'NodeRun：结构化领域实体及关系';


--
-- Name: runtime_run; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE runtime_run (
    id character varying(240) NOT NULL,
    session_id character varying(240) NOT NULL,
    owner_principal_id character varying(240) NOT NULL,
    entry_resource_id character varying(240) NOT NULL,
    api_key_id character varying(240),
    request_id character varying(240),
    client_request_id text,
    execution_mode character varying(80) NOT NULL,
    run_status character varying(80) NOT NULL,
    last_sequence bigint NOT NULL,
    cancel_requested boolean NOT NULL,
    input_text text NOT NULL,
    result_data text NOT NULL,
    accepted_at timestamp with time zone NOT NULL,
    started_at timestamp with time zone,
    finished_at timestamp with time zone,
    error_code character varying(80),
    business_updated_at timestamp with time zone,
    row_version bigint DEFAULT 1 NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT runtime_run_status_ck CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE runtime_run; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE runtime_run IS 'Run：结构化领域实体及关系';


--
-- Name: runtime_run_attachment; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE runtime_run_attachment (
    run_id character varying(240) NOT NULL,
    file_id character varying(240) NOT NULL,
    ordinal integer NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT runtime_run_attachment_status_ck CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE runtime_run_attachment; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE runtime_run_attachment IS 'RunAttachment：结构化领域实体及关系';


--
-- Name: runtime_run_resource; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE runtime_run_resource (
    run_id character varying(240) NOT NULL,
    resource_id character varying(240) NOT NULL,
    revision_id character varying(240) NOT NULL,
    is_entry boolean NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT runtime_run_resource_status_ck CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE runtime_run_resource; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE runtime_run_resource IS 'RunResource：结构化领域实体及关系';


--
-- Name: schema_migration; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE schema_migration (
    version character varying(40) NOT NULL,
    applied_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: script_argument; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE script_argument (
    package_id character varying(240) NOT NULL,
    ordinal integer NOT NULL,
    argument_name text NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT script_argument_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: script_definition; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE script_definition (
    revision_id character varying(240) NOT NULL,
    package_id character varying(240),
    arguments_schema text,
    timeout_seconds integer,
    script_id text,
    kind text,
    read_only boolean,
    configured_fields text,
    blank_references text,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    resource_type character varying(80) DEFAULT 'SCRIPT'::character varying NOT NULL,
    CONSTRAINT script_definition_resource_type_check CHECK (((resource_type)::text = 'SCRIPT'::text)),
    CONSTRAINT script_definition_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: COLUMN script_definition.configured_fields; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN script_definition.configured_fields IS '仅保存已映射配置字段的键名，用于还原缺省与null；不保存任何字段值';


--
-- Name: COLUMN script_definition.blank_references; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN script_definition.blank_references IS '仅保存空字符串字段的键名，关系ID落NULL且接口空值原样还原';


--
-- Name: script_package; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE script_package (
    id character varying(240) NOT NULL,
    resource_id character varying(240) NOT NULL,
    relative_path text NOT NULL,
    sha256 character(64) NOT NULL,
    interpreter text NOT NULL,
    arguments_schema text NOT NULL,
    uploaded_by character varying(240),
    content_created_at text,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT script_package_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: skill_definition; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE skill_definition (
    revision_id character varying(240) NOT NULL,
    package_id character varying(240),
    native_skill_id text,
    description text,
    configured_fields text,
    blank_references text,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    resource_type character varying(80) DEFAULT 'SKILL'::character varying NOT NULL,
    CONSTRAINT skill_definition_resource_type_check CHECK (((resource_type)::text = 'SKILL'::text)),
    CONSTRAINT skill_definition_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: COLUMN skill_definition.configured_fields; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN skill_definition.configured_fields IS '仅保存已映射配置字段的键名，用于还原缺省与null；不保存任何字段值';


--
-- Name: COLUMN skill_definition.blank_references; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN skill_definition.blank_references IS '仅保存空字符串字段的键名，关系ID落NULL且接口空值原样还原';


--
-- Name: skill_package; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE skill_package (
    id character varying(240) NOT NULL,
    resource_id character varying(240) NOT NULL,
    native_skill_id text,
    skill_name text NOT NULL,
    description text NOT NULL,
    relative_root text NOT NULL,
    zip_sha256 character(64),
    uploaded_by character varying(240),
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT skill_package_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: skill_package_file; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE skill_package_file (
    package_id character varying(240) NOT NULL,
    relative_path text NOT NULL,
    sha256 character(64),
    size_bytes bigint,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT skill_package_file_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: tool_definition; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE tool_definition (
    revision_id character varying(240) NOT NULL,
    tool_kind text,
    url text,
    http_method text,
    credential_ref text,
    timeout_seconds integer,
    read_only boolean,
    script_resource_id character varying(240),
    java_tool_name text,
    headers text,
    input_schema text,
    output_schema text,
    output_mapping text,
    arguments_schema text,
    identity_mapping text,
    parameter_mapping text,
    body text,
    credential_prefix text,
    configured_fields text,
    blank_references text,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    resource_type character varying(80) DEFAULT 'TOOL'::character varying NOT NULL,
    CONSTRAINT tool_definition_resource_type_check CHECK (((resource_type)::text = 'TOOL'::text)),
    CONSTRAINT tool_definition_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: COLUMN tool_definition.configured_fields; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN tool_definition.configured_fields IS '仅保存已映射配置字段的键名，用于还原缺省与null；不保存任何字段值';


--
-- Name: COLUMN tool_definition.blank_references; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN tool_definition.blank_references IS '仅保存空字符串字段的键名，关系ID落NULL且接口空值原样还原';


--
-- Name: user_notification; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE user_notification (
    id character varying(240) NOT NULL,
    recipient_principal_id character varying(240) NOT NULL,
    run_id character varying(240),
    execution_ref text,
    title text NOT NULL,
    content text NOT NULL,
    is_read boolean NOT NULL,
    quota_id character varying(240),
    period_key text,
    notified_at timestamp with time zone,
    row_version bigint DEFAULT 1 NOT NULL,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT user_notification_status_ck CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: TABLE user_notification; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON TABLE user_notification IS 'Notification：结构化领域实体及关系';


--
-- Name: workflow_definition; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE workflow_definition (
    revision_id character varying(240) NOT NULL,
    input_schema text,
    context_variables text,
    max_parallel integer,
    viewport text,
    configured_fields text,
    blank_references text,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    resource_type character varying(80) DEFAULT 'WORKFLOW'::character varying NOT NULL,
    CONSTRAINT workflow_definition_resource_type_check CHECK (((resource_type)::text = 'WORKFLOW'::text)),
    CONSTRAINT workflow_definition_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: COLUMN workflow_definition.configured_fields; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN workflow_definition.configured_fields IS '仅保存已映射配置字段的键名，用于还原缺省与null；不保存任何字段值';


--
-- Name: COLUMN workflow_definition.blank_references; Type: COMMENT; Schema: newplatform; Owner: -
--

COMMENT ON COLUMN workflow_definition.blank_references IS '仅保存空字符串字段的键名，关系ID落NULL且接口空值原样还原';


--
-- Name: workflow_edge; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE workflow_edge (
    revision_id character varying(240) NOT NULL,
    edge_id character varying(240) NOT NULL,
    source_node_id character varying(240) NOT NULL,
    target_node_id character varying(240) NOT NULL,
    ordinal integer NOT NULL,
    condition_expression text,
    layout text,
    edge_fields text,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT workflow_edge_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: workflow_node; Type: TABLE; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE TABLE workflow_node (
    revision_id character varying(240) NOT NULL,
    node_id character varying(240) NOT NULL,
    node_type text NOT NULL,
    name text,
    ordinal integer NOT NULL,
    target_resource_id character varying(240),
    target_binding_key text,
    override_model_id character varying(240),
    prompt_template text,
    timeout_seconds integer,
    input_schema text,
    output_schema text,
    result_schema text,
    input_mapping text,
    argument_mapping text,
    condition_expression text,
    form_schema text,
    layout text,
    query_expression text,
    input_expression text,
    top_k_expression text,
    start_id_expression text,
    end_id_expression text,
    max_depth_expression text,
    resource_parameter_id character varying(240),
    agent_resource_id character varying(240),
    skill_resource_id character varying(240),
    tool_resource_id character varying(240),
    knowledge_resource_id character varying(240),
    graph_resource_id character varying(240),
    human_prompt text,
    human_fields text,
    human_options text,
    human_expires_at text,
    human_timeout_seconds integer,
    human_schema text,
    strategy text,
    expression_left text,
    expression_right text,
    expression_op text,
    node_fields text,
    config_fields text,
    blank_config_references text,
    status_cd character varying(12) DEFAULT 'VALID'::character varying NOT NULL,
    row_version bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT workflow_node_status_cd_check CHECK (((status_cd)::text = ANY ((ARRAY['VALID'::character varying, 'DELETED'::character varying])::text[])))
);


--
-- Name: id; Type: DEFAULT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY migration_item ALTER COLUMN id SET DEFAULT nextval('migration_item_id_seq'::regclass);


--
-- Name: agent_definition_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY agent_definition
    ADD CONSTRAINT agent_definition_pkey PRIMARY KEY (revision_id);


--
-- Name: asset_dependency_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY asset_dependency
    ADD CONSTRAINT asset_dependency_pkey PRIMARY KEY (id);


--
-- Name: asset_favorite_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY asset_favorite
    ADD CONSTRAINT asset_favorite_pkey PRIMARY KEY (id);


--
-- Name: asset_favorite_principal_resource_uk; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY asset_favorite
    ADD CONSTRAINT asset_favorite_principal_resource_uk UNIQUE (principal_id, resource_id);


--
-- Name: asset_resource_id_resource_type_key; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY asset_resource
    ADD CONSTRAINT asset_resource_id_resource_type_key UNIQUE (id, resource_type);


--
-- Name: asset_resource_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY asset_resource
    ADD CONSTRAINT asset_resource_pkey PRIMARY KEY (id);


--
-- Name: asset_revision_id_resource_type_key; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY asset_revision
    ADD CONSTRAINT asset_revision_id_resource_type_key UNIQUE (id, resource_type);


--
-- Name: asset_revision_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY asset_revision
    ADD CONSTRAINT asset_revision_pkey PRIMARY KEY (id);


--
-- Name: asset_revision_resource_id_id_key; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY asset_revision
    ADD CONSTRAINT asset_revision_resource_id_id_key UNIQUE (resource_id, id);


--
-- Name: asset_revision_tag_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY asset_revision_tag
    ADD CONSTRAINT asset_revision_tag_pkey PRIMARY KEY (revision_id, tag);


--
-- Name: auth_bundle_grant_action_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY auth_bundle_grant_action
    ADD CONSTRAINT auth_bundle_grant_action_pkey PRIMARY KEY (grant_id, action_code);


--
-- Name: auth_bundle_grant_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY auth_bundle_grant
    ADD CONSTRAINT auth_bundle_grant_pkey PRIMARY KEY (id);


--
-- Name: auth_bundle_item_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY auth_bundle_item
    ADD CONSTRAINT auth_bundle_item_pkey PRIMARY KEY (bundle_id, resource_id);


--
-- Name: auth_bundle_menu_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY auth_bundle_menu
    ADD CONSTRAINT auth_bundle_menu_pkey PRIMARY KEY (bundle_id, menu_id);


--
-- Name: auth_resource_bundle_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY auth_resource_bundle
    ADD CONSTRAINT auth_resource_bundle_pkey PRIMARY KEY (id);


--
-- Name: auth_resource_grant_action_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY auth_resource_grant_action
    ADD CONSTRAINT auth_resource_grant_action_pkey PRIMARY KEY (grant_id, action_code);


--
-- Name: auth_resource_grant_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY auth_resource_grant
    ADD CONSTRAINT auth_resource_grant_pkey PRIMARY KEY (id);


--
-- Name: auto_schedule_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY auto_schedule
    ADD CONSTRAINT auto_schedule_pkey PRIMARY KEY (id);


--
-- Name: auto_schedule_resource_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY auto_schedule_resource
    ADD CONSTRAINT auto_schedule_resource_pkey PRIMARY KEY (schedule_id, resource_id);


--
-- Name: auto_trigger_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY auto_trigger
    ADD CONSTRAINT auto_trigger_pkey PRIMARY KEY (id);


--
-- Name: auto_trigger_resource_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY auto_trigger_resource
    ADD CONSTRAINT auto_trigger_resource_pkey PRIMARY KEY (trigger_id, resource_id);


--
-- Name: chat_message_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY chat_message
    ADD CONSTRAINT chat_message_pkey PRIMARY KEY (id);


--
-- Name: chat_session_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY chat_session
    ADD CONSTRAINT chat_session_pkey PRIMARY KEY (id);


--
-- Name: file_folder_owner_id_uk; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY file_folder
    ADD CONSTRAINT file_folder_owner_id_uk UNIQUE (owner_principal_id, id);


--
-- Name: file_folder_pk; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY file_folder
    ADD CONSTRAINT file_folder_pk PRIMARY KEY (id);


--
-- Name: file_object_owner_id_uk; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY file_object
    ADD CONSTRAINT file_object_owner_id_uk UNIQUE (owner_principal_id, id);


--
-- Name: file_object_pk; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY file_object
    ADD CONSTRAINT file_object_pk PRIMARY KEY (id);


--
-- Name: file_personal_entry_pk; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY file_personal_entry
    ADD CONSTRAINT file_personal_entry_pk PRIMARY KEY (id);


--
-- Name: file_write_job_pk; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY file_write_job
    ADD CONSTRAINT file_write_job_pk PRIMARY KEY (id);


--
-- Name: graph_definition_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY graph_definition
    ADD CONSTRAINT graph_definition_pkey PRIMARY KEY (revision_id);


--
-- Name: graph_entity_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY graph_entity
    ADD CONSTRAINT graph_entity_pkey PRIMARY KEY (id);


--
-- Name: graph_entity_source_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY graph_entity_source
    ADD CONSTRAINT graph_entity_source_pkey PRIMARY KEY (id);


--
-- Name: graph_entity_version_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY graph_entity_version
    ADD CONSTRAINT graph_entity_version_pkey PRIMARY KEY (id);


--
-- Name: graph_extraction_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY graph_extraction
    ADD CONSTRAINT graph_extraction_pkey PRIMARY KEY (id);


--
-- Name: graph_extraction_source_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY graph_extraction_source
    ADD CONSTRAINT graph_extraction_source_pkey PRIMARY KEY (id);


--
-- Name: graph_relation_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY graph_relation
    ADD CONSTRAINT graph_relation_pkey PRIMARY KEY (id);


--
-- Name: graph_relation_source_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY graph_relation_source
    ADD CONSTRAINT graph_relation_source_pkey PRIMARY KEY (id);


--
-- Name: graph_relation_version_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY graph_relation_version
    ADD CONSTRAINT graph_relation_version_pkey PRIMARY KEY (id);


--
-- Name: graph_source_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY graph_source
    ADD CONSTRAINT graph_source_pkey PRIMARY KEY (id);


--
-- Name: graph_source_snapshot_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY graph_source_snapshot
    ADD CONSTRAINT graph_source_snapshot_pkey PRIMARY KEY (id);


--
-- Name: iam_login_session_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY iam_login_session
    ADD CONSTRAINT iam_login_session_pkey PRIMARY KEY (id);


--
-- Name: iam_org_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY iam_org
    ADD CONSTRAINT iam_org_pkey PRIMARY KEY (id);


--
-- Name: iam_principal_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY iam_principal
    ADD CONSTRAINT iam_principal_pkey PRIMARY KEY (id);


--
-- Name: iam_user_org_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY iam_user_org
    ADD CONSTRAINT iam_user_org_pkey PRIMARY KEY (user_id, org_id);


--
-- Name: iam_user_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY iam_user
    ADD CONSTRAINT iam_user_pkey PRIMARY KEY (id);


--
-- Name: iam_user_role_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY iam_user_role
    ADD CONSTRAINT iam_user_role_pkey PRIMARY KEY (user_id, role_code);


--
-- Name: kb_chunk_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY kb_chunk
    ADD CONSTRAINT kb_chunk_pkey PRIMARY KEY (id);


--
-- Name: kb_document_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY kb_document
    ADD CONSTRAINT kb_document_pkey PRIMARY KEY (id);


--
-- Name: kb_document_version_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY kb_document_version
    ADD CONSTRAINT kb_document_version_pkey PRIMARY KEY (id);


--
-- Name: kb_index_generation_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY kb_index_generation
    ADD CONSTRAINT kb_index_generation_pkey PRIMARY KEY (id);


--
-- Name: kb_job_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY kb_job
    ADD CONSTRAINT kb_job_pkey PRIMARY KEY (id);


--
-- Name: knowledge_base_definition_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY knowledge_base_definition
    ADD CONSTRAINT knowledge_base_definition_pkey PRIMARY KEY (revision_id);


--
-- Name: mcp_allowed_tool_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY mcp_allowed_tool
    ADD CONSTRAINT mcp_allowed_tool_pkey PRIMARY KEY (revision_id, tool_name);


--
-- Name: mcp_definition_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY mcp_definition
    ADD CONSTRAINT mcp_definition_pkey PRIMARY KEY (revision_id);


--
-- Name: mcp_tool_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY mcp_tool
    ADD CONSTRAINT mcp_tool_pkey PRIMARY KEY (revision_id, tool_name);


--
-- Name: memory_audit_pk; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY memory_audit
    ADD CONSTRAINT memory_audit_pk PRIMARY KEY (id);


--
-- Name: memory_tag_pk; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY memory_tag
    ADD CONSTRAINT memory_tag_pk PRIMARY KEY (memory_id, ordinal);


--
-- Name: memory_vector_job_pk; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY memory_vector_job
    ADD CONSTRAINT memory_vector_job_pk PRIMARY KEY (id);


--
-- Name: meter_call_org_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY meter_call_org
    ADD CONSTRAINT meter_call_org_pkey PRIMARY KEY (call_id, org_id);


--
-- Name: meter_call_quota_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY meter_call_quota
    ADD CONSTRAINT meter_call_quota_pkey PRIMARY KEY (call_id, quota_id);


--
-- Name: meter_model_call_call_uq; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY meter_model_call
    ADD CONSTRAINT meter_model_call_call_uq UNIQUE (call_id);


--
-- Name: meter_model_call_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY meter_model_call
    ADD CONSTRAINT meter_model_call_pkey PRIMARY KEY (id);


--
-- Name: meter_quota_rule_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY meter_quota_rule
    ADD CONSTRAINT meter_quota_rule_pkey PRIMARY KEY (id);


--
-- Name: migration_batch_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY migration_batch
    ADD CONSTRAINT migration_batch_pkey PRIMARY KEY (id);


--
-- Name: migration_batch_source_schema_target_schema_key; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY migration_batch
    ADD CONSTRAINT migration_batch_source_schema_target_schema_key UNIQUE (source_schema, target_schema);


--
-- Name: migration_item_batch_id_source_kind_source_id_mapping_scope_key; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY migration_item
    ADD CONSTRAINT migration_item_batch_id_source_kind_source_id_mapping_scope_key UNIQUE (batch_id, source_kind, source_id, mapping_scope, mapping_key);


--
-- Name: migration_item_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY migration_item
    ADD CONSTRAINT migration_item_pkey PRIMARY KEY (id);


--
-- Name: model_capability_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY model_capability
    ADD CONSTRAINT model_capability_pkey PRIMARY KEY (revision_id, capability);


--
-- Name: model_definition_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY model_definition
    ADD CONSTRAINT model_definition_pkey PRIMARY KEY (revision_id);


--
-- Name: native_agent_state_item_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY native_agent_state_item
    ADD CONSTRAINT native_agent_state_item_pkey PRIMARY KEY (state_id, ordinal);


--
-- Name: native_agent_state_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY native_agent_state
    ADD CONSTRAINT native_agent_state_pkey PRIMARY KEY (id);


--
-- Name: native_store_entry_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY native_store_entry
    ADD CONSTRAINT native_store_entry_pkey PRIMARY KEY (id);


--
-- Name: np_session_share_message_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY np_session_share_message
    ADD CONSTRAINT np_session_share_message_pkey PRIMARY KEY (share_id, ordinal);


--
-- Name: np_session_share_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY np_session_share
    ADD CONSTRAINT np_session_share_pkey PRIMARY KEY (id);


--
-- Name: open_api_key_bundle_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY open_api_key_bundle
    ADD CONSTRAINT open_api_key_bundle_pkey PRIMARY KEY (key_id, bundle_id);


--
-- Name: open_api_key_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY open_api_key
    ADD CONSTRAINT open_api_key_pkey PRIMARY KEY (id);


--
-- Name: open_api_key_principal_id_key; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY open_api_key
    ADD CONSTRAINT open_api_key_principal_id_key UNIQUE (principal_id);


--
-- Name: open_api_key_scope_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY open_api_key_scope
    ADD CONSTRAINT open_api_key_scope_pkey PRIMARY KEY (key_id, scope_code);


--
-- Name: open_api_request_key_request_uk; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY open_api_request
    ADD CONSTRAINT open_api_request_key_request_uk UNIQUE (api_key_id, request_id);


--
-- Name: open_api_request_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY open_api_request
    ADD CONSTRAINT open_api_request_pkey PRIMARY KEY (id);


--
-- Name: ops_archive_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY ops_archive
    ADD CONSTRAINT ops_archive_pkey PRIMARY KEY (id);


--
-- Name: ops_audit_chain_head_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY ops_audit_chain_head
    ADD CONSTRAINT ops_audit_chain_head_pkey PRIMARY KEY (id);


--
-- Name: ops_audit_event_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY ops_audit_event
    ADD CONSTRAINT ops_audit_event_pkey PRIMARY KEY (id);


--
-- Name: ops_audit_org_audit_id_ordinal_key; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY ops_audit_org
    ADD CONSTRAINT ops_audit_org_audit_id_ordinal_key UNIQUE (audit_id, ordinal);


--
-- Name: ops_audit_org_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY ops_audit_org
    ADD CONSTRAINT ops_audit_org_pkey PRIMARY KEY (audit_id, org_id);


--
-- Name: ops_retention_policy_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY ops_retention_policy
    ADD CONSTRAINT ops_retention_policy_pkey PRIMARY KEY (id);


--
-- Name: personal_memory_pk; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY personal_memory
    ADD CONSTRAINT personal_memory_pk PRIMARY KEY (id);


--
-- Name: platform_record_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY platform_record
    ADD CONSTRAINT platform_record_pkey PRIMARY KEY (kind, id);


--
-- Name: runtime_event_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY runtime_event
    ADD CONSTRAINT runtime_event_pkey PRIMARY KEY (id);


--
-- Name: runtime_event_run_sequence_uq; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY runtime_event
    ADD CONSTRAINT runtime_event_run_sequence_uq UNIQUE (run_id, sequence);


--
-- Name: runtime_interaction_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY runtime_interaction
    ADD CONSTRAINT runtime_interaction_pkey PRIMARY KEY (id);


--
-- Name: runtime_node_run_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY runtime_node_run
    ADD CONSTRAINT runtime_node_run_pkey PRIMARY KEY (run_id, node_id);


--
-- Name: runtime_run_attachment_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY runtime_run_attachment
    ADD CONSTRAINT runtime_run_attachment_pkey PRIMARY KEY (run_id, file_id);


--
-- Name: runtime_run_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY runtime_run
    ADD CONSTRAINT runtime_run_pkey PRIMARY KEY (id);


--
-- Name: runtime_run_resource_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY runtime_run_resource
    ADD CONSTRAINT runtime_run_resource_pkey PRIMARY KEY (run_id, resource_id);


--
-- Name: schema_migration_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY schema_migration
    ADD CONSTRAINT schema_migration_pkey PRIMARY KEY (version);


--
-- Name: script_argument_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY script_argument
    ADD CONSTRAINT script_argument_pkey PRIMARY KEY (package_id, ordinal);


--
-- Name: script_definition_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY script_definition
    ADD CONSTRAINT script_definition_pkey PRIMARY KEY (revision_id);


--
-- Name: script_package_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY script_package
    ADD CONSTRAINT script_package_pkey PRIMARY KEY (id);


--
-- Name: skill_definition_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY skill_definition
    ADD CONSTRAINT skill_definition_pkey PRIMARY KEY (revision_id);


--
-- Name: skill_package_file_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY skill_package_file
    ADD CONSTRAINT skill_package_file_pkey PRIMARY KEY (package_id, relative_path);


--
-- Name: skill_package_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY skill_package
    ADD CONSTRAINT skill_package_pkey PRIMARY KEY (id);


--
-- Name: tool_definition_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY tool_definition
    ADD CONSTRAINT tool_definition_pkey PRIMARY KEY (revision_id);


--
-- Name: uq_graph_entity_graph; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY graph_entity
    ADD CONSTRAINT uq_graph_entity_graph UNIQUE (graph_resource_id, id);


--
-- Name: uq_graph_entity_source; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY graph_entity_source
    ADD CONSTRAINT uq_graph_entity_source UNIQUE (entity_id, entity_version, source_snapshot_id);


--
-- Name: uq_graph_entity_version; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY graph_entity_version
    ADD CONSTRAINT uq_graph_entity_version UNIQUE (entity_id, version_no);


--
-- Name: uq_graph_entity_version_graph; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY graph_entity_version
    ADD CONSTRAINT uq_graph_entity_version_graph UNIQUE (graph_resource_id, entity_id, version_no);


--
-- Name: uq_graph_extraction_graph; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY graph_extraction
    ADD CONSTRAINT uq_graph_extraction_graph UNIQUE (graph_resource_id, id);


--
-- Name: uq_graph_extraction_source; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY graph_extraction_source
    ADD CONSTRAINT uq_graph_extraction_source UNIQUE (extraction_id, source_snapshot_id);


--
-- Name: uq_graph_relation_graph; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY graph_relation
    ADD CONSTRAINT uq_graph_relation_graph UNIQUE (graph_resource_id, id);


--
-- Name: uq_graph_relation_source; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY graph_relation_source
    ADD CONSTRAINT uq_graph_relation_source UNIQUE (relation_id, relation_version, source_snapshot_id);


--
-- Name: uq_graph_relation_version; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY graph_relation_version
    ADD CONSTRAINT uq_graph_relation_version UNIQUE (relation_id, version_no);


--
-- Name: uq_graph_relation_version_graph; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY graph_relation_version
    ADD CONSTRAINT uq_graph_relation_version_graph UNIQUE (graph_resource_id, relation_id, version_no);


--
-- Name: uq_graph_snapshot_graph; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY graph_source_snapshot
    ADD CONSTRAINT uq_graph_snapshot_graph UNIQUE (graph_resource_id, id);


--
-- Name: uq_graph_source_graph; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY graph_source
    ADD CONSTRAINT uq_graph_source_graph UNIQUE (graph_resource_id, id);


--
-- Name: uq_graph_source_origin; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY graph_source
    ADD CONSTRAINT uq_graph_source_origin UNIQUE (graph_resource_id, source_kind, origin_id);


--
-- Name: uq_kb_document_resource; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY kb_document
    ADD CONSTRAINT uq_kb_document_resource UNIQUE (id, knowledge_resource_id);


--
-- Name: uq_kb_document_source; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY kb_document_version
    ADD CONSTRAINT uq_kb_document_source UNIQUE (document_id, source_version);


--
-- Name: uq_kb_generation_document; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY kb_index_generation
    ADD CONSTRAINT uq_kb_generation_document UNIQUE (document_id, id);


--
-- Name: uq_kb_generation_ordinal; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY kb_chunk
    ADD CONSTRAINT uq_kb_generation_ordinal UNIQUE (generation_id, ordinal);


--
-- Name: uq_kb_generation_origin; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY kb_index_generation
    ADD CONSTRAINT uq_kb_generation_origin UNIQUE (document_id, original_generation_id);


--
-- Name: uq_kb_generation_source; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY kb_index_generation
    ADD CONSTRAINT uq_kb_generation_source UNIQUE (document_id, source_version, id);


--
-- Name: uq_kb_version_file; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY kb_document_version
    ADD CONSTRAINT uq_kb_version_file UNIQUE (document_id, source_version, file_id);


--
-- Name: user_notification_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY user_notification
    ADD CONSTRAINT user_notification_pkey PRIMARY KEY (id);


--
-- Name: workflow_definition_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY workflow_definition
    ADD CONSTRAINT workflow_definition_pkey PRIMARY KEY (revision_id);


--
-- Name: workflow_edge_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY workflow_edge
    ADD CONSTRAINT workflow_edge_pkey PRIMARY KEY (revision_id, edge_id);


--
-- Name: workflow_node_pkey; Type: CONSTRAINT; Schema: newplatform; Owner: -; Tablespace: 
--

ALTER TABLE ONLY workflow_node
    ADD CONSTRAINT workflow_node_pkey PRIMARY KEY (revision_id, node_id);


--
-- Name: asset_catalog; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX asset_catalog ON asset_resource USING btree (resource_type, owner_org_id, lifecycle_status, id);


--
-- Name: asset_dependency_key; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE UNIQUE INDEX asset_dependency_key ON asset_dependency USING btree (revision_id, binding_source, binding_role, binding_key, target_resource_id) WHERE ((status_cd)::text = 'VALID'::text);


--
-- Name: asset_dependency_target; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX asset_dependency_target ON asset_dependency USING btree (target_resource_id, revision_id);


--
-- Name: asset_favorite_principal_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX asset_favorite_principal_idx ON asset_favorite USING btree (principal_id, enabled);


--
-- Name: asset_one_draft; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE UNIQUE INDEX asset_one_draft ON asset_revision USING btree (resource_id) WHERE ((revision_kind = 'DRAFT'::text) AND ((status_cd)::text = 'VALID'::text));


--
-- Name: asset_owner; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX asset_owner ON asset_resource USING btree (owner_principal_id, resource_type, id);


--
-- Name: asset_published_number; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE UNIQUE INDEX asset_published_number ON asset_revision USING btree (resource_id, published_version) WHERE (revision_kind = 'PUBLISHED'::text);


--
-- Name: asset_revision_resource; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX asset_revision_resource ON asset_revision USING btree (resource_id, revision_kind);


--
-- Name: auth_bundle_grant_bundle_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX auth_bundle_grant_bundle_idx ON auth_bundle_grant USING btree (bundle_id);


--
-- Name: auth_bundle_grant_org_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX auth_bundle_grant_org_idx ON auth_bundle_grant USING btree (subject_org_id, org_scope, bundle_id);


--
-- Name: auth_bundle_grant_user_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX auth_bundle_grant_user_idx ON auth_bundle_grant USING btree (subject_user_id, bundle_id);


--
-- Name: auth_bundle_item_resource_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX auth_bundle_item_resource_idx ON auth_bundle_item USING btree (resource_id, bundle_id);


--
-- Name: auth_resource_grant_org_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX auth_resource_grant_org_idx ON auth_resource_grant USING btree (subject_org_id, org_scope, resource_id);


--
-- Name: auth_resource_grant_user_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX auth_resource_grant_user_idx ON auth_resource_grant USING btree (subject_user_id, resource_id);


--
-- Name: auto_schedule_next_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX auto_schedule_next_idx ON auto_schedule USING btree (enabled, next_at, id);


--
-- Name: auto_schedule_owner_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX auto_schedule_owner_idx ON auto_schedule USING btree (owner_principal_id, created_at, id);


--
-- Name: auto_trigger_automatic_uq; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE UNIQUE INDEX auto_trigger_automatic_uq ON auto_trigger USING btree (schedule_id, scheduled_at) WHERE (manual = false);


--
-- Name: auto_trigger_schedule_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX auto_trigger_schedule_idx ON auto_trigger USING btree (schedule_id, scheduled_at, id);


--
-- Name: auto_trigger_status_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX auto_trigger_status_idx ON auto_trigger USING btree (trigger_status, created_at, id);


--
-- Name: chat_message_session_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX chat_message_session_idx ON chat_message USING btree (session_id, sent_at, id);


--
-- Name: chat_session_owner_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX chat_session_owner_idx ON chat_session USING btree (owner_principal_id, updated_at, id);


--
-- Name: file_folder_child_name_uk; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE UNIQUE INDEX file_folder_child_name_uk ON file_folder USING btree (owner_principal_id, parent_folder_id, name) WHERE ((parent_folder_id IS NOT NULL) AND ((status_cd)::text = 'VALID'::text));


--
-- Name: file_folder_root_name_uk; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE UNIQUE INDEX file_folder_root_name_uk ON file_folder USING btree (owner_principal_id, name) WHERE ((parent_folder_id IS NULL) AND ((status_cd)::text = 'VALID'::text));


--
-- Name: file_folder_tree_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX file_folder_tree_idx ON file_folder USING btree (owner_principal_id, parent_folder_id, status_cd, id);


--
-- Name: file_object_owner_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX file_object_owner_idx ON file_object USING btree (owner_principal_id, status_cd, created_at, id);


--
-- Name: file_object_run_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX file_object_run_idx ON file_object USING btree (run_id);


--
-- Name: file_personal_entry_file_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX file_personal_entry_file_idx ON file_personal_entry USING btree (file_id);


--
-- Name: file_personal_entry_folder_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX file_personal_entry_folder_idx ON file_personal_entry USING btree (owner_principal_id, folder_id, status_cd, file_id);


--
-- Name: file_write_job_file_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX file_write_job_file_idx ON file_write_job USING btree (file_id);


--
-- Name: file_write_job_owner_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX file_write_job_owner_idx ON file_write_job USING btree (owner_principal_id, job_status, created_at, id);


--
-- Name: file_write_job_pending_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX file_write_job_pending_idx ON file_write_job USING btree (job_status, created_at, id) WHERE ((status_cd)::text = 'VALID'::text);


--
-- Name: file_write_job_run_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX file_write_job_run_idx ON file_write_job USING btree (run_id);


--
-- Name: iam_login_session_user_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX iam_login_session_user_idx ON iam_login_session USING btree (user_id, expires_at);


--
-- Name: iam_org_parent_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX iam_org_parent_idx ON iam_org USING btree (parent_id);


--
-- Name: iam_user_org_org_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX iam_user_org_org_idx ON iam_user_org USING btree (org_id, user_id);


--
-- Name: ix_graph_entity_name; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX ix_graph_entity_name ON graph_entity USING btree (graph_resource_id, entity_type, status_cd, id);


--
-- Name: ix_graph_entity_source_snapshot; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX ix_graph_entity_source_snapshot ON graph_entity_source USING btree (source_snapshot_id);


--
-- Name: ix_graph_extraction_source_snapshot; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX ix_graph_extraction_source_snapshot ON graph_extraction_source USING btree (source_snapshot_id);


--
-- Name: ix_graph_extraction_status; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX ix_graph_extraction_status ON graph_extraction USING btree (graph_resource_id, extraction_status, id);


--
-- Name: ix_graph_relation_from; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX ix_graph_relation_from ON graph_relation USING btree (graph_resource_id, from_entity_id);


--
-- Name: ix_graph_relation_source_snapshot; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX ix_graph_relation_source_snapshot ON graph_relation_source USING btree (source_snapshot_id);


--
-- Name: ix_graph_relation_to; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX ix_graph_relation_to ON graph_relation USING btree (graph_resource_id, to_entity_id);


--
-- Name: ix_graph_source_hash; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX ix_graph_source_hash ON graph_source USING btree (graph_resource_id, source_kind, content_hash);


--
-- Name: ix_kb_chunk_document_source; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX ix_kb_chunk_document_source ON kb_chunk USING btree (document_id, document_version);


--
-- Name: ix_kb_chunk_resource; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX ix_kb_chunk_resource ON kb_chunk USING btree (knowledge_resource_id, generation_id);


--
-- Name: ix_kb_document_resource_status; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX ix_kb_document_resource_status ON kb_document USING btree (knowledge_resource_id, document_status, id);


--
-- Name: ix_kb_generation_collection; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX ix_kb_generation_collection ON kb_index_generation USING btree (collection_name, vector_endpoint);


--
-- Name: ix_kb_job_owner; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX ix_kb_job_owner ON kb_job USING btree (owner_principal_id, status_cd, created_at);


--
-- Name: ix_kb_job_resource; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX ix_kb_job_resource ON kb_job USING btree (knowledge_resource_id, status_cd, created_at);


--
-- Name: ix_kb_job_status; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX ix_kb_job_status ON kb_job USING btree (job_status, id);


--
-- Name: ix_kb_version_file; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX ix_kb_version_file ON kb_document_version USING btree (file_id, status_cd, document_id);


--
-- Name: memory_audit_memory_fk_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX memory_audit_memory_fk_idx ON memory_audit USING btree (memory_id);


--
-- Name: memory_audit_memory_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX memory_audit_memory_idx ON memory_audit USING btree (source_memory_id, status_cd, occurred_at, id);


--
-- Name: memory_audit_owner_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX memory_audit_owner_idx ON memory_audit USING btree (owner_principal_id, occurred_at, id);


--
-- Name: memory_vector_job_due_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX memory_vector_job_due_idx ON memory_vector_job USING btree (job_status, next_attempt_at, created_at, id) WHERE ((status_cd)::text = 'VALID'::text);


--
-- Name: memory_vector_job_memory_fk_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX memory_vector_job_memory_fk_idx ON memory_vector_job USING btree (memory_id);


--
-- Name: memory_vector_job_memory_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX memory_vector_job_memory_idx ON memory_vector_job USING btree (source_memory_id, status_cd, job_status);


--
-- Name: memory_vector_job_model_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX memory_vector_job_model_idx ON memory_vector_job USING btree (embedding_model_id, embedding_revision_id);


--
-- Name: memory_vector_job_owner_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX memory_vector_job_owner_idx ON memory_vector_job USING btree (owner_principal_id, status_cd, created_at, id);


--
-- Name: meter_call_api_request_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX meter_call_api_request_idx ON meter_model_call USING btree (api_key_id, request_id);


--
-- Name: meter_call_api_time_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX meter_call_api_time_idx ON meter_model_call USING btree (api_key_id, started_at, id);


--
-- Name: meter_call_model_time_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX meter_call_model_time_idx ON meter_model_call USING btree (model_resource_id, capability, started_at);


--
-- Name: meter_call_org_reverse_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX meter_call_org_reverse_idx ON meter_call_org USING btree (org_id, call_id);


--
-- Name: meter_call_principal_time_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX meter_call_principal_time_idx ON meter_model_call USING btree (principal_id, started_at, id);


--
-- Name: meter_call_run_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX meter_call_run_idx ON meter_model_call USING btree (run_id);


--
-- Name: meter_quota_subject_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX meter_quota_subject_idx ON meter_quota_rule USING btree (subject_type, subject_principal_id, subject_org_id);


--
-- Name: migration_item_source_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX migration_item_source_idx ON migration_item USING btree (batch_id, source_kind, source_id, result);


--
-- Name: native_agent_state_ns_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX native_agent_state_ns_idx ON native_agent_state USING btree (principal_ref, session_namespace, state_key);


--
-- Name: native_store_namespace_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX native_store_namespace_idx ON native_store_entry USING btree (namespace_hash, item_key);


--
-- Name: np_session_share_active_uq; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE UNIQUE INDEX np_session_share_active_uq ON np_session_share USING btree (session_id) WHERE ((status_cd)::text = 'VALID'::text);


--
-- Name: open_api_key_bundle_reverse_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX open_api_key_bundle_reverse_idx ON open_api_key_bundle USING btree (bundle_id, key_id);


--
-- Name: open_api_key_org_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX open_api_key_org_idx ON open_api_key USING btree (owner_org_id);


--
-- Name: open_api_request_key_time_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX open_api_request_key_time_idx ON open_api_request USING btree (api_key_id, requested_at, id);


--
-- Name: open_api_request_request_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX open_api_request_request_idx ON open_api_request USING btree (request_id);


--
-- Name: open_api_request_status_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX open_api_request_status_idx ON open_api_request USING btree (http_status, requested_at);


--
-- Name: ops_archive_source_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX ops_archive_source_idx ON ops_archive USING btree (source_domain, source_kind, source_id, source_version);


--
-- Name: ops_audit_chain_sequence_uq; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE UNIQUE INDEX ops_audit_chain_sequence_uq ON ops_audit_event USING btree (chain_sequence) WHERE (chain_sequence IS NOT NULL);


--
-- Name: ops_audit_event_action_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX ops_audit_event_action_idx ON ops_audit_event USING btree (module, action_code, occurred_at);


--
-- Name: ops_audit_event_actor_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX ops_audit_event_actor_idx ON ops_audit_event USING btree (actor_ref, occurred_at);


--
-- Name: ops_audit_event_request_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX ops_audit_event_request_idx ON ops_audit_event USING btree (request_id);


--
-- Name: ops_audit_event_run_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX ops_audit_event_run_idx ON ops_audit_event USING btree (run_id);


--
-- Name: ops_audit_event_time_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX ops_audit_event_time_idx ON ops_audit_event USING btree (occurred_at, id);


--
-- Name: ops_audit_org_org_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX ops_audit_org_org_idx ON ops_audit_org USING btree (org_id, audit_id);


--
-- Name: personal_memory_content_time_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX personal_memory_content_time_idx ON personal_memory USING btree (owner_principal_id, content_updated_at, id);


--
-- Name: personal_memory_model_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX personal_memory_model_idx ON personal_memory USING btree (embedding_model_id, embedding_revision_id);


--
-- Name: personal_memory_owner_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX personal_memory_owner_idx ON personal_memory USING btree (owner_principal_id, status_cd, memory_status, index_status, created_at, id);


--
-- Name: platform_record_owner_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX platform_record_owner_idx ON platform_record USING btree (kind, owner_id, status_cd);


--
-- Name: platform_record_resource_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX platform_record_resource_idx ON platform_record USING btree (kind, resource_id, status_cd);


--
-- Name: runtime_interaction_run_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX runtime_interaction_run_idx ON runtime_interaction USING btree (run_id, interaction_status);


--
-- Name: runtime_interaction_status_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX runtime_interaction_status_idx ON runtime_interaction USING btree (interaction_status, expires_at);


--
-- Name: runtime_run_api_request_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX runtime_run_api_request_idx ON runtime_run USING btree (api_key_id, request_id);


--
-- Name: runtime_run_attachment_file_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX runtime_run_attachment_file_idx ON runtime_run_attachment USING btree (file_id, run_id);


--
-- Name: runtime_run_client_request_uq; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE UNIQUE INDEX runtime_run_client_request_uq ON runtime_run USING btree (session_id, client_request_id) WHERE (client_request_id IS NOT NULL);


--
-- Name: runtime_run_owner_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX runtime_run_owner_idx ON runtime_run USING btree (owner_principal_id, accepted_at, id);


--
-- Name: runtime_run_session_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX runtime_run_session_idx ON runtime_run USING btree (session_id, accepted_at, id);


--
-- Name: runtime_run_status_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX runtime_run_status_idx ON runtime_run USING btree (run_status, accepted_at);


--
-- Name: user_notification_owner_idx; Type: INDEX; Schema: newplatform; Owner: -; Tablespace: 
--

CREATE INDEX user_notification_owner_idx ON user_notification USING btree (recipient_principal_id, created_at, id);


--
-- Name: agent_definition_avatar_file_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY agent_definition
    ADD CONSTRAINT agent_definition_avatar_file_fk FOREIGN KEY (avatar_file_id) REFERENCES file_object(id);


--
-- Name: agent_definition_model_resource_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY agent_definition
    ADD CONSTRAINT agent_definition_model_resource_id_fkey FOREIGN KEY (model_resource_id) REFERENCES asset_resource(id);


--
-- Name: agent_definition_revision_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY agent_definition
    ADD CONSTRAINT agent_definition_revision_id_fkey FOREIGN KEY (revision_id, resource_type) REFERENCES asset_revision(id, resource_type);


--
-- Name: asset_dependency_revision_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY asset_dependency
    ADD CONSTRAINT asset_dependency_revision_id_fkey FOREIGN KEY (revision_id) REFERENCES asset_revision(id);


--
-- Name: asset_dependency_target_resource_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY asset_dependency
    ADD CONSTRAINT asset_dependency_target_resource_id_fkey FOREIGN KEY (target_resource_id) REFERENCES asset_resource(id);


--
-- Name: asset_dependency_target_resource_id_fkey1; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY asset_dependency
    ADD CONSTRAINT asset_dependency_target_resource_id_fkey1 FOREIGN KEY (target_resource_id, target_revision_id) REFERENCES asset_revision(resource_id, id) DEFERRABLE INITIALLY DEFERRED;


--
-- Name: asset_favorite_principal_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY asset_favorite
    ADD CONSTRAINT asset_favorite_principal_id_fk FOREIGN KEY (principal_id) REFERENCES iam_principal(id);


--
-- Name: asset_favorite_resource_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY asset_favorite
    ADD CONSTRAINT asset_favorite_resource_id_fk FOREIGN KEY (resource_id) REFERENCES asset_resource(id);


--
-- Name: asset_resource_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY asset_resource
    ADD CONSTRAINT asset_resource_id_fkey FOREIGN KEY (id, published_revision_id) REFERENCES asset_revision(resource_id, id) DEFERRABLE INITIALLY DEFERRED;


--
-- Name: asset_resource_owner_org_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY asset_resource
    ADD CONSTRAINT asset_resource_owner_org_id_fkey FOREIGN KEY (owner_org_id) REFERENCES iam_org(id);


--
-- Name: asset_resource_owner_principal_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY asset_resource
    ADD CONSTRAINT asset_resource_owner_principal_id_fkey FOREIGN KEY (owner_principal_id) REFERENCES iam_principal(id);


--
-- Name: asset_revision_owner_org_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY asset_revision
    ADD CONSTRAINT asset_revision_owner_org_id_fkey FOREIGN KEY (owner_org_id) REFERENCES iam_org(id);


--
-- Name: asset_revision_resource_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY asset_revision
    ADD CONSTRAINT asset_revision_resource_id_fkey FOREIGN KEY (resource_id) REFERENCES asset_resource(id);


--
-- Name: asset_revision_resource_id_fkey1; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY asset_revision
    ADD CONSTRAINT asset_revision_resource_id_fkey1 FOREIGN KEY (resource_id, resource_type) REFERENCES asset_resource(id, resource_type);


--
-- Name: asset_revision_tag_revision_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY asset_revision_tag
    ADD CONSTRAINT asset_revision_tag_revision_id_fkey FOREIGN KEY (revision_id) REFERENCES asset_revision(id);


--
-- Name: auth_bundle_grant_action_grant_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY auth_bundle_grant_action
    ADD CONSTRAINT auth_bundle_grant_action_grant_id_fk FOREIGN KEY (grant_id) REFERENCES auth_bundle_grant(id);


--
-- Name: auth_bundle_grant_bundle_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY auth_bundle_grant
    ADD CONSTRAINT auth_bundle_grant_bundle_id_fk FOREIGN KEY (bundle_id) REFERENCES auth_resource_bundle(id);


--
-- Name: auth_bundle_grant_granted_by_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY auth_bundle_grant
    ADD CONSTRAINT auth_bundle_grant_granted_by_fk FOREIGN KEY (granted_by) REFERENCES iam_principal(id);


--
-- Name: auth_bundle_grant_subject_org_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY auth_bundle_grant
    ADD CONSTRAINT auth_bundle_grant_subject_org_id_fk FOREIGN KEY (subject_org_id) REFERENCES iam_org(id);


--
-- Name: auth_bundle_grant_subject_user_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY auth_bundle_grant
    ADD CONSTRAINT auth_bundle_grant_subject_user_id_fk FOREIGN KEY (subject_user_id) REFERENCES iam_user(id);


--
-- Name: auth_bundle_item_bundle_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY auth_bundle_item
    ADD CONSTRAINT auth_bundle_item_bundle_id_fk FOREIGN KEY (bundle_id) REFERENCES auth_resource_bundle(id);


--
-- Name: auth_bundle_item_resource_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY auth_bundle_item
    ADD CONSTRAINT auth_bundle_item_resource_id_fk FOREIGN KEY (resource_id) REFERENCES asset_resource(id);


--
-- Name: auth_bundle_menu_bundle_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY auth_bundle_menu
    ADD CONSTRAINT auth_bundle_menu_bundle_fk FOREIGN KEY (bundle_id) REFERENCES auth_resource_bundle(id);


--
-- Name: auth_resource_bundle_created_by_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY auth_resource_bundle
    ADD CONSTRAINT auth_resource_bundle_created_by_fk FOREIGN KEY (created_by) REFERENCES iam_principal(id);


--
-- Name: auth_resource_grant_action_grant_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY auth_resource_grant_action
    ADD CONSTRAINT auth_resource_grant_action_grant_id_fk FOREIGN KEY (grant_id) REFERENCES auth_resource_grant(id);


--
-- Name: auth_resource_grant_granted_by_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY auth_resource_grant
    ADD CONSTRAINT auth_resource_grant_granted_by_fk FOREIGN KEY (granted_by) REFERENCES iam_principal(id);


--
-- Name: auth_resource_grant_resource_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY auth_resource_grant
    ADD CONSTRAINT auth_resource_grant_resource_id_fk FOREIGN KEY (resource_id) REFERENCES asset_resource(id);


--
-- Name: auth_resource_grant_subject_org_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY auth_resource_grant
    ADD CONSTRAINT auth_resource_grant_subject_org_id_fk FOREIGN KEY (subject_org_id) REFERENCES iam_org(id);


--
-- Name: auth_resource_grant_subject_user_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY auth_resource_grant
    ADD CONSTRAINT auth_resource_grant_subject_user_id_fk FOREIGN KEY (subject_user_id) REFERENCES iam_user(id);


--
-- Name: auto_schedule_entry_resource_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY auto_schedule
    ADD CONSTRAINT auto_schedule_entry_resource_id_fk FOREIGN KEY (entry_resource_id) REFERENCES asset_resource(id);


--
-- Name: auto_schedule_owner_principal_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY auto_schedule
    ADD CONSTRAINT auto_schedule_owner_principal_id_fk FOREIGN KEY (owner_principal_id) REFERENCES iam_principal(id);


--
-- Name: auto_schedule_resource_resource_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY auto_schedule_resource
    ADD CONSTRAINT auto_schedule_resource_resource_id_fk FOREIGN KEY (resource_id) REFERENCES asset_resource(id);


--
-- Name: auto_schedule_resource_resource_id_revision_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY auto_schedule_resource
    ADD CONSTRAINT auto_schedule_resource_resource_id_revision_id_fk FOREIGN KEY (resource_id, revision_id) REFERENCES asset_revision(resource_id, id);


--
-- Name: auto_schedule_resource_schedule_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY auto_schedule_resource
    ADD CONSTRAINT auto_schedule_resource_schedule_id_fk FOREIGN KEY (schedule_id) REFERENCES auto_schedule(id);


--
-- Name: auto_trigger_entry_resource_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY auto_trigger
    ADD CONSTRAINT auto_trigger_entry_resource_id_fk FOREIGN KEY (entry_resource_id) REFERENCES asset_resource(id);


--
-- Name: auto_trigger_owner_principal_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY auto_trigger
    ADD CONSTRAINT auto_trigger_owner_principal_id_fk FOREIGN KEY (owner_principal_id) REFERENCES iam_principal(id);


--
-- Name: auto_trigger_resource_resource_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY auto_trigger_resource
    ADD CONSTRAINT auto_trigger_resource_resource_id_fk FOREIGN KEY (resource_id) REFERENCES asset_resource(id);


--
-- Name: auto_trigger_resource_resource_id_revision_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY auto_trigger_resource
    ADD CONSTRAINT auto_trigger_resource_resource_id_revision_id_fk FOREIGN KEY (resource_id, revision_id) REFERENCES asset_revision(resource_id, id);


--
-- Name: auto_trigger_resource_trigger_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY auto_trigger_resource
    ADD CONSTRAINT auto_trigger_resource_trigger_id_fk FOREIGN KEY (trigger_id) REFERENCES auto_trigger(id);


--
-- Name: auto_trigger_run_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY auto_trigger
    ADD CONSTRAINT auto_trigger_run_id_fk FOREIGN KEY (run_id) REFERENCES runtime_run(id);


--
-- Name: auto_trigger_schedule_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY auto_trigger
    ADD CONSTRAINT auto_trigger_schedule_id_fk FOREIGN KEY (schedule_id) REFERENCES auto_schedule(id);


--
-- Name: chat_message_owner_principal_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY chat_message
    ADD CONSTRAINT chat_message_owner_principal_id_fk FOREIGN KEY (owner_principal_id) REFERENCES iam_principal(id);


--
-- Name: chat_message_run_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY chat_message
    ADD CONSTRAINT chat_message_run_id_fk FOREIGN KEY (run_id) REFERENCES runtime_run(id);


--
-- Name: chat_message_session_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY chat_message
    ADD CONSTRAINT chat_message_session_id_fk FOREIGN KEY (session_id) REFERENCES chat_session(id);


--
-- Name: chat_session_entry_resource_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY chat_session
    ADD CONSTRAINT chat_session_entry_resource_id_fk FOREIGN KEY (entry_resource_id) REFERENCES asset_resource(id);


--
-- Name: chat_session_owner_principal_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY chat_session
    ADD CONSTRAINT chat_session_owner_principal_id_fk FOREIGN KEY (owner_principal_id) REFERENCES iam_principal(id);


--
-- Name: file_folder_owner_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY file_folder
    ADD CONSTRAINT file_folder_owner_fk FOREIGN KEY (owner_principal_id) REFERENCES iam_principal(id);


--
-- Name: file_folder_parent_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY file_folder
    ADD CONSTRAINT file_folder_parent_fk FOREIGN KEY (owner_principal_id, parent_folder_id) REFERENCES file_folder(owner_principal_id, id);


--
-- Name: file_object_owner_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY file_object
    ADD CONSTRAINT file_object_owner_fk FOREIGN KEY (owner_principal_id) REFERENCES iam_principal(id);


--
-- Name: file_object_run_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY file_object
    ADD CONSTRAINT file_object_run_fk FOREIGN KEY (run_id) REFERENCES runtime_run(id);


--
-- Name: file_personal_entry_file_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY file_personal_entry
    ADD CONSTRAINT file_personal_entry_file_fk FOREIGN KEY (owner_principal_id, file_id) REFERENCES file_object(owner_principal_id, id);


--
-- Name: file_personal_entry_folder_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY file_personal_entry
    ADD CONSTRAINT file_personal_entry_folder_fk FOREIGN KEY (owner_principal_id, folder_id) REFERENCES file_folder(owner_principal_id, id);


--
-- Name: file_personal_entry_owner_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY file_personal_entry
    ADD CONSTRAINT file_personal_entry_owner_fk FOREIGN KEY (owner_principal_id) REFERENCES iam_principal(id);


--
-- Name: file_write_job_file_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY file_write_job
    ADD CONSTRAINT file_write_job_file_fk FOREIGN KEY (owner_principal_id, file_id) REFERENCES file_object(owner_principal_id, id);


--
-- Name: file_write_job_owner_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY file_write_job
    ADD CONSTRAINT file_write_job_owner_fk FOREIGN KEY (owner_principal_id) REFERENCES iam_principal(id);


--
-- Name: file_write_job_run_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY file_write_job
    ADD CONSTRAINT file_write_job_run_fk FOREIGN KEY (run_id) REFERENCES runtime_run(id);


--
-- Name: fk_graph_entity_extraction; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY graph_entity
    ADD CONSTRAINT fk_graph_entity_extraction FOREIGN KEY (graph_resource_id, extraction_id) REFERENCES graph_extraction(graph_resource_id, id) DEFERRABLE INITIALLY DEFERRED;


--
-- Name: fk_graph_entity_resource; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY graph_entity
    ADD CONSTRAINT fk_graph_entity_resource FOREIGN KEY (graph_resource_id) REFERENCES asset_resource(id);


--
-- Name: fk_graph_entity_source_snapshot; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY graph_entity_source
    ADD CONSTRAINT fk_graph_entity_source_snapshot FOREIGN KEY (graph_resource_id, source_snapshot_id) REFERENCES graph_source_snapshot(graph_resource_id, id);


--
-- Name: fk_graph_entity_source_version; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY graph_entity_source
    ADD CONSTRAINT fk_graph_entity_source_version FOREIGN KEY (graph_resource_id, entity_id, entity_version) REFERENCES graph_entity_version(graph_resource_id, entity_id, version_no);


--
-- Name: fk_graph_entity_version_extraction; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY graph_entity_version
    ADD CONSTRAINT fk_graph_entity_version_extraction FOREIGN KEY (graph_resource_id, extraction_id) REFERENCES graph_extraction(graph_resource_id, id) DEFERRABLE INITIALLY DEFERRED;


--
-- Name: fk_graph_entity_version_parent; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY graph_entity_version
    ADD CONSTRAINT fk_graph_entity_version_parent FOREIGN KEY (graph_resource_id, entity_id) REFERENCES graph_entity(graph_resource_id, id);


--
-- Name: fk_graph_extraction_model; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY graph_extraction
    ADD CONSTRAINT fk_graph_extraction_model FOREIGN KEY (model_resource_id) REFERENCES asset_resource(id);


--
-- Name: fk_graph_extraction_owner; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY graph_extraction
    ADD CONSTRAINT fk_graph_extraction_owner FOREIGN KEY (owner_principal_id) REFERENCES iam_principal(id);


--
-- Name: fk_graph_extraction_resource; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY graph_extraction
    ADD CONSTRAINT fk_graph_extraction_resource FOREIGN KEY (graph_resource_id) REFERENCES asset_resource(id);


--
-- Name: fk_graph_extraction_revision; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY graph_extraction
    ADD CONSTRAINT fk_graph_extraction_revision FOREIGN KEY (model_revision_id) REFERENCES asset_revision(id);


--
-- Name: fk_graph_extraction_source_parent; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY graph_extraction_source
    ADD CONSTRAINT fk_graph_extraction_source_parent FOREIGN KEY (graph_resource_id, extraction_id) REFERENCES graph_extraction(graph_resource_id, id);


--
-- Name: fk_graph_extraction_source_snapshot; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY graph_extraction_source
    ADD CONSTRAINT fk_graph_extraction_source_snapshot FOREIGN KEY (graph_resource_id, source_snapshot_id) REFERENCES graph_source_snapshot(graph_resource_id, id);


--
-- Name: fk_graph_relation_extraction; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY graph_relation
    ADD CONSTRAINT fk_graph_relation_extraction FOREIGN KEY (graph_resource_id, extraction_id) REFERENCES graph_extraction(graph_resource_id, id) DEFERRABLE INITIALLY DEFERRED;


--
-- Name: fk_graph_relation_from; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY graph_relation
    ADD CONSTRAINT fk_graph_relation_from FOREIGN KEY (graph_resource_id, from_entity_id) REFERENCES graph_entity(graph_resource_id, id);


--
-- Name: fk_graph_relation_resource; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY graph_relation
    ADD CONSTRAINT fk_graph_relation_resource FOREIGN KEY (graph_resource_id) REFERENCES asset_resource(id);


--
-- Name: fk_graph_relation_source_snapshot; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY graph_relation_source
    ADD CONSTRAINT fk_graph_relation_source_snapshot FOREIGN KEY (graph_resource_id, source_snapshot_id) REFERENCES graph_source_snapshot(graph_resource_id, id);


--
-- Name: fk_graph_relation_source_version; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY graph_relation_source
    ADD CONSTRAINT fk_graph_relation_source_version FOREIGN KEY (graph_resource_id, relation_id, relation_version) REFERENCES graph_relation_version(graph_resource_id, relation_id, version_no);


--
-- Name: fk_graph_relation_to; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY graph_relation
    ADD CONSTRAINT fk_graph_relation_to FOREIGN KEY (graph_resource_id, to_entity_id) REFERENCES graph_entity(graph_resource_id, id);


--
-- Name: fk_graph_relation_version_extraction; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY graph_relation_version
    ADD CONSTRAINT fk_graph_relation_version_extraction FOREIGN KEY (graph_resource_id, extraction_id) REFERENCES graph_extraction(graph_resource_id, id) DEFERRABLE INITIALLY DEFERRED;


--
-- Name: fk_graph_relation_version_from; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY graph_relation_version
    ADD CONSTRAINT fk_graph_relation_version_from FOREIGN KEY (graph_resource_id, from_entity_id) REFERENCES graph_entity(graph_resource_id, id);


--
-- Name: fk_graph_relation_version_parent; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY graph_relation_version
    ADD CONSTRAINT fk_graph_relation_version_parent FOREIGN KEY (graph_resource_id, relation_id) REFERENCES graph_relation(graph_resource_id, id);


--
-- Name: fk_graph_relation_version_to; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY graph_relation_version
    ADD CONSTRAINT fk_graph_relation_version_to FOREIGN KEY (graph_resource_id, to_entity_id) REFERENCES graph_entity(graph_resource_id, id);


--
-- Name: fk_graph_snapshot_document_file; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY graph_source_snapshot
    ADD CONSTRAINT fk_graph_snapshot_document_file FOREIGN KEY (document_id, source_version, file_id) REFERENCES kb_document_version(document_id, source_version, file_id);


--
-- Name: fk_graph_snapshot_document_source; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY graph_source_snapshot
    ADD CONSTRAINT fk_graph_snapshot_document_source FOREIGN KEY (document_id, source_version) REFERENCES kb_document_version(document_id, source_version);


--
-- Name: fk_graph_snapshot_file; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY graph_source_snapshot
    ADD CONSTRAINT fk_graph_snapshot_file FOREIGN KEY (file_id) REFERENCES file_object(id);


--
-- Name: fk_graph_snapshot_generation; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY graph_source_snapshot
    ADD CONSTRAINT fk_graph_snapshot_generation FOREIGN KEY (document_id, generation_id) REFERENCES kb_index_generation(document_id, id);


--
-- Name: fk_graph_snapshot_source; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY graph_source_snapshot
    ADD CONSTRAINT fk_graph_snapshot_source FOREIGN KEY (graph_resource_id, source_id) REFERENCES graph_source(graph_resource_id, id);


--
-- Name: fk_graph_snapshot_source_generation; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY graph_source_snapshot
    ADD CONSTRAINT fk_graph_snapshot_source_generation FOREIGN KEY (document_id, source_version, generation_id) REFERENCES kb_index_generation(document_id, source_version, id);


--
-- Name: fk_graph_source_document; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY graph_source
    ADD CONSTRAINT fk_graph_source_document FOREIGN KEY (document_id) REFERENCES kb_document(id);


--
-- Name: fk_graph_source_resource; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY graph_source
    ADD CONSTRAINT fk_graph_source_resource FOREIGN KEY (graph_resource_id) REFERENCES asset_resource(id);


--
-- Name: fk_kb_chunk_document_resource; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY kb_chunk
    ADD CONSTRAINT fk_kb_chunk_document_resource FOREIGN KEY (document_id, knowledge_resource_id) REFERENCES kb_document(id, knowledge_resource_id);


--
-- Name: fk_kb_chunk_file; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY kb_chunk
    ADD CONSTRAINT fk_kb_chunk_file FOREIGN KEY (file_id) REFERENCES file_object(id);


--
-- Name: fk_kb_chunk_generation; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY kb_chunk
    ADD CONSTRAINT fk_kb_chunk_generation FOREIGN KEY (document_id, generation_id) REFERENCES kb_index_generation(document_id, id) DEFERRABLE INITIALLY DEFERRED;


--
-- Name: fk_kb_chunk_resource; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY kb_chunk
    ADD CONSTRAINT fk_kb_chunk_resource FOREIGN KEY (knowledge_resource_id) REFERENCES asset_resource(id);


--
-- Name: fk_kb_chunk_source; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY kb_chunk
    ADD CONSTRAINT fk_kb_chunk_source FOREIGN KEY (document_id, document_version) REFERENCES kb_document_version(document_id, source_version) DEFERRABLE INITIALLY DEFERRED;


--
-- Name: fk_kb_chunk_source_file; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY kb_chunk
    ADD CONSTRAINT fk_kb_chunk_source_file FOREIGN KEY (document_id, document_version, file_id) REFERENCES kb_document_version(document_id, source_version, file_id);


--
-- Name: fk_kb_document_active_generation; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY kb_document
    ADD CONSTRAINT fk_kb_document_active_generation FOREIGN KEY (id, active_generation_id) REFERENCES kb_index_generation(document_id, id) DEFERRABLE INITIALLY DEFERRED;


--
-- Name: fk_kb_document_current_source; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY kb_document
    ADD CONSTRAINT fk_kb_document_current_source FOREIGN KEY (id, source_version) REFERENCES kb_document_version(document_id, source_version) DEFERRABLE INITIALLY DEFERRED;


--
-- Name: fk_kb_document_job; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY kb_document
    ADD CONSTRAINT fk_kb_document_job FOREIGN KEY (latest_job_id) REFERENCES kb_job(id) DEFERRABLE INITIALLY DEFERRED;


--
-- Name: fk_kb_document_owner; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY kb_document
    ADD CONSTRAINT fk_kb_document_owner FOREIGN KEY (owner_principal_id) REFERENCES iam_principal(id);


--
-- Name: fk_kb_document_previous_source; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY kb_document
    ADD CONSTRAINT fk_kb_document_previous_source FOREIGN KEY (id, previous_source_version) REFERENCES kb_document_version(document_id, source_version) DEFERRABLE INITIALLY DEFERRED;


--
-- Name: fk_kb_document_previous_source_file; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY kb_document
    ADD CONSTRAINT fk_kb_document_previous_source_file FOREIGN KEY (id, previous_source_version, previous_file_id) REFERENCES kb_document_version(document_id, source_version, file_id) DEFERRABLE INITIALLY DEFERRED;


--
-- Name: fk_kb_document_resource; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY kb_document
    ADD CONSTRAINT fk_kb_document_resource FOREIGN KEY (knowledge_resource_id) REFERENCES asset_resource(id);


--
-- Name: fk_kb_generation_job; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY kb_index_generation
    ADD CONSTRAINT fk_kb_generation_job FOREIGN KEY (job_id) REFERENCES kb_job(id) DEFERRABLE INITIALLY DEFERRED;


--
-- Name: fk_kb_generation_model; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY kb_index_generation
    ADD CONSTRAINT fk_kb_generation_model FOREIGN KEY (embedding_model_id) REFERENCES asset_resource(id);


--
-- Name: fk_kb_generation_revision; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY kb_index_generation
    ADD CONSTRAINT fk_kb_generation_revision FOREIGN KEY (embedding_revision_id) REFERENCES asset_revision(id);


--
-- Name: fk_kb_generation_source; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY kb_index_generation
    ADD CONSTRAINT fk_kb_generation_source FOREIGN KEY (document_id, source_version) REFERENCES kb_document_version(document_id, source_version) DEFERRABLE INITIALLY DEFERRED;


--
-- Name: fk_kb_job_document; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY kb_job
    ADD CONSTRAINT fk_kb_job_document FOREIGN KEY (document_id) REFERENCES kb_document(id);


--
-- Name: fk_kb_job_document_resource; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY kb_job
    ADD CONSTRAINT fk_kb_job_document_resource FOREIGN KEY (document_id, knowledge_resource_id) REFERENCES kb_document(id, knowledge_resource_id);


--
-- Name: fk_kb_job_generation; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY kb_job
    ADD CONSTRAINT fk_kb_job_generation FOREIGN KEY (generation_id) REFERENCES kb_index_generation(id) DEFERRABLE INITIALLY DEFERRED;


--
-- Name: fk_kb_job_owner; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY kb_job
    ADD CONSTRAINT fk_kb_job_owner FOREIGN KEY (owner_principal_id) REFERENCES iam_principal(id);


--
-- Name: fk_kb_job_resource; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY kb_job
    ADD CONSTRAINT fk_kb_job_resource FOREIGN KEY (knowledge_resource_id) REFERENCES asset_resource(id);


--
-- Name: fk_kb_job_revision; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY kb_job
    ADD CONSTRAINT fk_kb_job_revision FOREIGN KEY (embedding_revision_id) REFERENCES asset_revision(id);


--
-- Name: fk_kb_version_document; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY kb_document_version
    ADD CONSTRAINT fk_kb_version_document FOREIGN KEY (document_id) REFERENCES kb_document(id) DEFERRABLE INITIALLY DEFERRED;


--
-- Name: fk_kb_version_document_resource; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY kb_document_version
    ADD CONSTRAINT fk_kb_version_document_resource FOREIGN KEY (document_id, knowledge_resource_id) REFERENCES kb_document(id, knowledge_resource_id) DEFERRABLE INITIALLY DEFERRED;


--
-- Name: fk_kb_version_file; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY kb_document_version
    ADD CONSTRAINT fk_kb_version_file FOREIGN KEY (file_id) REFERENCES file_object(id);


--
-- Name: fk_kb_version_resource; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY kb_document_version
    ADD CONSTRAINT fk_kb_version_resource FOREIGN KEY (knowledge_resource_id) REFERENCES asset_resource(id);


--
-- Name: graph_definition_extraction_model_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY graph_definition
    ADD CONSTRAINT graph_definition_extraction_model_id_fkey FOREIGN KEY (extraction_model_id) REFERENCES asset_resource(id);


--
-- Name: graph_definition_knowledge_resource_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY graph_definition
    ADD CONSTRAINT graph_definition_knowledge_resource_id_fkey FOREIGN KEY (knowledge_resource_id) REFERENCES asset_resource(id);


--
-- Name: graph_definition_model_resource_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY graph_definition
    ADD CONSTRAINT graph_definition_model_resource_id_fkey FOREIGN KEY (model_resource_id) REFERENCES asset_resource(id);


--
-- Name: graph_definition_revision_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY graph_definition
    ADD CONSTRAINT graph_definition_revision_id_fkey FOREIGN KEY (revision_id, resource_type) REFERENCES asset_revision(id, resource_type);


--
-- Name: iam_login_session_user_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY iam_login_session
    ADD CONSTRAINT iam_login_session_user_id_fk FOREIGN KEY (user_id) REFERENCES iam_user(id);


--
-- Name: iam_org_parent_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY iam_org
    ADD CONSTRAINT iam_org_parent_id_fk FOREIGN KEY (parent_id) REFERENCES iam_org(id) DEFERRABLE INITIALLY DEFERRED;


--
-- Name: iam_user_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY iam_user
    ADD CONSTRAINT iam_user_id_fk FOREIGN KEY (id) REFERENCES iam_principal(id);


--
-- Name: iam_user_org_org_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY iam_user_org
    ADD CONSTRAINT iam_user_org_org_id_fk FOREIGN KEY (org_id) REFERENCES iam_org(id);


--
-- Name: iam_user_org_user_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY iam_user_org
    ADD CONSTRAINT iam_user_org_user_id_fk FOREIGN KEY (user_id) REFERENCES iam_user(id);


--
-- Name: iam_user_role_user_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY iam_user_role
    ADD CONSTRAINT iam_user_role_user_id_fk FOREIGN KEY (user_id) REFERENCES iam_user(id);


--
-- Name: knowledge_base_definition_embedding_model_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY knowledge_base_definition
    ADD CONSTRAINT knowledge_base_definition_embedding_model_id_fkey FOREIGN KEY (embedding_model_id) REFERENCES asset_resource(id);


--
-- Name: knowledge_base_definition_ocr_model_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY knowledge_base_definition
    ADD CONSTRAINT knowledge_base_definition_ocr_model_id_fkey FOREIGN KEY (ocr_model_id) REFERENCES asset_resource(id);


--
-- Name: knowledge_base_definition_rerank_model_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY knowledge_base_definition
    ADD CONSTRAINT knowledge_base_definition_rerank_model_id_fkey FOREIGN KEY (rerank_model_id) REFERENCES asset_resource(id);


--
-- Name: knowledge_base_definition_revision_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY knowledge_base_definition
    ADD CONSTRAINT knowledge_base_definition_revision_id_fkey FOREIGN KEY (revision_id, resource_type) REFERENCES asset_revision(id, resource_type);


--
-- Name: knowledge_base_definition_vision_model_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY knowledge_base_definition
    ADD CONSTRAINT knowledge_base_definition_vision_model_id_fkey FOREIGN KEY (vision_model_id) REFERENCES asset_resource(id);


--
-- Name: mcp_allowed_tool_revision_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY mcp_allowed_tool
    ADD CONSTRAINT mcp_allowed_tool_revision_id_fkey FOREIGN KEY (revision_id) REFERENCES mcp_definition(revision_id);


--
-- Name: mcp_definition_revision_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY mcp_definition
    ADD CONSTRAINT mcp_definition_revision_id_fkey FOREIGN KEY (revision_id, resource_type) REFERENCES asset_revision(id, resource_type);


--
-- Name: mcp_definition_script_package_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY mcp_definition
    ADD CONSTRAINT mcp_definition_script_package_id_fkey FOREIGN KEY (script_package_id) REFERENCES script_package(id);


--
-- Name: mcp_tool_revision_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY mcp_tool
    ADD CONSTRAINT mcp_tool_revision_id_fkey FOREIGN KEY (revision_id) REFERENCES mcp_definition(revision_id);


--
-- Name: memory_audit_memory_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY memory_audit
    ADD CONSTRAINT memory_audit_memory_fk FOREIGN KEY (memory_id) REFERENCES personal_memory(id);


--
-- Name: memory_audit_owner_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY memory_audit
    ADD CONSTRAINT memory_audit_owner_fk FOREIGN KEY (owner_principal_id) REFERENCES iam_principal(id);


--
-- Name: memory_tag_memory_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY memory_tag
    ADD CONSTRAINT memory_tag_memory_fk FOREIGN KEY (memory_id) REFERENCES personal_memory(id);


--
-- Name: memory_vector_job_memory_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY memory_vector_job
    ADD CONSTRAINT memory_vector_job_memory_fk FOREIGN KEY (memory_id) REFERENCES personal_memory(id);


--
-- Name: memory_vector_job_model_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY memory_vector_job
    ADD CONSTRAINT memory_vector_job_model_fk FOREIGN KEY (embedding_model_id) REFERENCES asset_resource(id);


--
-- Name: memory_vector_job_owner_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY memory_vector_job
    ADD CONSTRAINT memory_vector_job_owner_fk FOREIGN KEY (owner_principal_id) REFERENCES iam_principal(id);


--
-- Name: memory_vector_job_revision_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY memory_vector_job
    ADD CONSTRAINT memory_vector_job_revision_fk FOREIGN KEY (embedding_model_id, embedding_revision_id) REFERENCES asset_revision(resource_id, id);


--
-- Name: meter_call_org_call_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY meter_call_org
    ADD CONSTRAINT meter_call_org_call_id_fk FOREIGN KEY (call_id) REFERENCES meter_model_call(id);


--
-- Name: meter_call_quota_call_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY meter_call_quota
    ADD CONSTRAINT meter_call_quota_call_id_fk FOREIGN KEY (call_id) REFERENCES meter_model_call(id);


--
-- Name: meter_call_quota_quota_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY meter_call_quota
    ADD CONSTRAINT meter_call_quota_quota_id_fk FOREIGN KEY (quota_id) REFERENCES meter_quota_rule(id);


--
-- Name: meter_model_call_api_key_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY meter_model_call
    ADD CONSTRAINT meter_model_call_api_key_id_fk FOREIGN KEY (api_key_id) REFERENCES open_api_key(id);


--
-- Name: meter_model_call_model_resource_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY meter_model_call
    ADD CONSTRAINT meter_model_call_model_resource_id_fk FOREIGN KEY (model_resource_id) REFERENCES asset_resource(id);


--
-- Name: meter_model_call_model_resource_id_model_revision_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY meter_model_call
    ADD CONSTRAINT meter_model_call_model_resource_id_model_revision_id_fk FOREIGN KEY (model_resource_id, model_revision_id) REFERENCES asset_revision(resource_id, id);


--
-- Name: meter_model_call_principal_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY meter_model_call
    ADD CONSTRAINT meter_model_call_principal_id_fk FOREIGN KEY (principal_id) REFERENCES iam_principal(id);


--
-- Name: meter_model_call_run_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY meter_model_call
    ADD CONSTRAINT meter_model_call_run_id_fk FOREIGN KEY (run_id) REFERENCES runtime_run(id);


--
-- Name: meter_quota_rule_created_by_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY meter_quota_rule
    ADD CONSTRAINT meter_quota_rule_created_by_fk FOREIGN KEY (created_by) REFERENCES iam_principal(id);


--
-- Name: meter_quota_rule_model_resource_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY meter_quota_rule
    ADD CONSTRAINT meter_quota_rule_model_resource_id_fk FOREIGN KEY (model_resource_id) REFERENCES asset_resource(id);


--
-- Name: meter_quota_rule_subject_org_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY meter_quota_rule
    ADD CONSTRAINT meter_quota_rule_subject_org_id_fk FOREIGN KEY (subject_org_id) REFERENCES iam_org(id);


--
-- Name: meter_quota_rule_subject_principal_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY meter_quota_rule
    ADD CONSTRAINT meter_quota_rule_subject_principal_id_fk FOREIGN KEY (subject_principal_id) REFERENCES iam_principal(id);


--
-- Name: migration_item_batch_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY migration_item
    ADD CONSTRAINT migration_item_batch_id_fkey FOREIGN KEY (batch_id) REFERENCES migration_batch(id);


--
-- Name: model_capability_revision_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY model_capability
    ADD CONSTRAINT model_capability_revision_id_fkey FOREIGN KEY (revision_id) REFERENCES model_definition(revision_id);


--
-- Name: model_definition_revision_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY model_definition
    ADD CONSTRAINT model_definition_revision_id_fkey FOREIGN KEY (revision_id, resource_type) REFERENCES asset_revision(id, resource_type);


--
-- Name: native_agent_state_item_state_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY native_agent_state_item
    ADD CONSTRAINT native_agent_state_item_state_id_fk FOREIGN KEY (state_id) REFERENCES native_agent_state(id);


--
-- Name: np_session_share_message_share_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY np_session_share_message
    ADD CONSTRAINT np_session_share_message_share_id_fkey FOREIGN KEY (share_id) REFERENCES np_session_share(id);


--
-- Name: np_session_share_owner_principal_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY np_session_share
    ADD CONSTRAINT np_session_share_owner_principal_id_fkey FOREIGN KEY (owner_principal_id) REFERENCES iam_principal(id);


--
-- Name: np_session_share_session_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY np_session_share
    ADD CONSTRAINT np_session_share_session_id_fkey FOREIGN KEY (session_id) REFERENCES chat_session(id);


--
-- Name: open_api_key_bundle_bundle_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY open_api_key_bundle
    ADD CONSTRAINT open_api_key_bundle_bundle_id_fk FOREIGN KEY (bundle_id) REFERENCES auth_resource_bundle(id);


--
-- Name: open_api_key_bundle_key_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY open_api_key_bundle
    ADD CONSTRAINT open_api_key_bundle_key_id_fk FOREIGN KEY (key_id) REFERENCES open_api_key(id);


--
-- Name: open_api_key_created_by_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY open_api_key
    ADD CONSTRAINT open_api_key_created_by_fk FOREIGN KEY (created_by) REFERENCES iam_principal(id);


--
-- Name: open_api_key_owner_org_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY open_api_key
    ADD CONSTRAINT open_api_key_owner_org_id_fk FOREIGN KEY (owner_org_id) REFERENCES iam_org(id);


--
-- Name: open_api_key_principal_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY open_api_key
    ADD CONSTRAINT open_api_key_principal_id_fk FOREIGN KEY (principal_id) REFERENCES iam_principal(id);


--
-- Name: open_api_key_scope_key_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY open_api_key_scope
    ADD CONSTRAINT open_api_key_scope_key_id_fk FOREIGN KEY (key_id) REFERENCES open_api_key(id);


--
-- Name: open_api_request_api_key_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY open_api_request
    ADD CONSTRAINT open_api_request_api_key_id_fk FOREIGN KEY (api_key_id) REFERENCES open_api_key(id);


--
-- Name: ops_audit_event_run_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY ops_audit_event
    ADD CONSTRAINT ops_audit_event_run_fk FOREIGN KEY (run_id) REFERENCES runtime_run(id);


--
-- Name: ops_audit_head_event_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY ops_audit_chain_head
    ADD CONSTRAINT ops_audit_head_event_fk FOREIGN KEY (audit_event_id) REFERENCES ops_audit_event(id);


--
-- Name: ops_audit_org_event_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY ops_audit_org
    ADD CONSTRAINT ops_audit_org_event_fk FOREIGN KEY (audit_id) REFERENCES ops_audit_event(id);


--
-- Name: personal_memory_model_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY personal_memory
    ADD CONSTRAINT personal_memory_model_fk FOREIGN KEY (embedding_model_id) REFERENCES asset_resource(id);


--
-- Name: personal_memory_owner_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY personal_memory
    ADD CONSTRAINT personal_memory_owner_fk FOREIGN KEY (owner_principal_id) REFERENCES iam_principal(id);


--
-- Name: personal_memory_revision_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY personal_memory
    ADD CONSTRAINT personal_memory_revision_fk FOREIGN KEY (embedding_model_id, embedding_revision_id) REFERENCES asset_revision(resource_id, id);


--
-- Name: runtime_event_owner_principal_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY runtime_event
    ADD CONSTRAINT runtime_event_owner_principal_id_fk FOREIGN KEY (owner_principal_id) REFERENCES iam_principal(id);


--
-- Name: runtime_event_resource_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY runtime_event
    ADD CONSTRAINT runtime_event_resource_id_fk FOREIGN KEY (resource_id) REFERENCES asset_resource(id);


--
-- Name: runtime_event_run_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY runtime_event
    ADD CONSTRAINT runtime_event_run_id_fk FOREIGN KEY (run_id) REFERENCES runtime_run(id);


--
-- Name: runtime_event_session_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY runtime_event
    ADD CONSTRAINT runtime_event_session_id_fk FOREIGN KEY (session_id) REFERENCES chat_session(id);


--
-- Name: runtime_interaction_owner_principal_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY runtime_interaction
    ADD CONSTRAINT runtime_interaction_owner_principal_id_fk FOREIGN KEY (owner_principal_id) REFERENCES iam_principal(id);


--
-- Name: runtime_interaction_run_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY runtime_interaction
    ADD CONSTRAINT runtime_interaction_run_id_fk FOREIGN KEY (run_id) REFERENCES runtime_run(id);


--
-- Name: runtime_interaction_run_id_node_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY runtime_interaction
    ADD CONSTRAINT runtime_interaction_run_id_node_id_fk FOREIGN KEY (run_id, node_id) REFERENCES runtime_node_run(run_id, node_id);


--
-- Name: runtime_node_run_run_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY runtime_node_run
    ADD CONSTRAINT runtime_node_run_run_id_fk FOREIGN KEY (run_id) REFERENCES runtime_run(id);


--
-- Name: runtime_node_run_workflow_revision_id_node_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY runtime_node_run
    ADD CONSTRAINT runtime_node_run_workflow_revision_id_node_id_fk FOREIGN KEY (workflow_revision_id, node_id) REFERENCES workflow_node(revision_id, node_id);


--
-- Name: runtime_run_api_key_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY runtime_run
    ADD CONSTRAINT runtime_run_api_key_id_fk FOREIGN KEY (api_key_id) REFERENCES open_api_key(id);


--
-- Name: runtime_run_attachment_file_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY runtime_run_attachment
    ADD CONSTRAINT runtime_run_attachment_file_id_fk FOREIGN KEY (file_id) REFERENCES file_object(id);


--
-- Name: runtime_run_attachment_run_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY runtime_run_attachment
    ADD CONSTRAINT runtime_run_attachment_run_id_fk FOREIGN KEY (run_id) REFERENCES runtime_run(id);


--
-- Name: runtime_run_entry_resource_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY runtime_run
    ADD CONSTRAINT runtime_run_entry_resource_id_fk FOREIGN KEY (entry_resource_id) REFERENCES asset_resource(id);


--
-- Name: runtime_run_owner_principal_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY runtime_run
    ADD CONSTRAINT runtime_run_owner_principal_id_fk FOREIGN KEY (owner_principal_id) REFERENCES iam_principal(id);


--
-- Name: runtime_run_resource_resource_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY runtime_run_resource
    ADD CONSTRAINT runtime_run_resource_resource_id_fk FOREIGN KEY (resource_id) REFERENCES asset_resource(id);


--
-- Name: runtime_run_resource_resource_id_revision_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY runtime_run_resource
    ADD CONSTRAINT runtime_run_resource_resource_id_revision_id_fk FOREIGN KEY (resource_id, revision_id) REFERENCES asset_revision(resource_id, id);


--
-- Name: runtime_run_resource_run_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY runtime_run_resource
    ADD CONSTRAINT runtime_run_resource_run_id_fk FOREIGN KEY (run_id) REFERENCES runtime_run(id);


--
-- Name: runtime_run_session_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY runtime_run
    ADD CONSTRAINT runtime_run_session_id_fk FOREIGN KEY (session_id) REFERENCES chat_session(id);


--
-- Name: script_argument_package_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY script_argument
    ADD CONSTRAINT script_argument_package_id_fkey FOREIGN KEY (package_id) REFERENCES script_package(id);


--
-- Name: script_definition_package_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY script_definition
    ADD CONSTRAINT script_definition_package_id_fkey FOREIGN KEY (package_id) REFERENCES script_package(id);


--
-- Name: script_definition_revision_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY script_definition
    ADD CONSTRAINT script_definition_revision_id_fkey FOREIGN KEY (revision_id, resource_type) REFERENCES asset_revision(id, resource_type);


--
-- Name: script_package_resource_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY script_package
    ADD CONSTRAINT script_package_resource_id_fkey FOREIGN KEY (resource_id) REFERENCES asset_resource(id);


--
-- Name: script_package_uploaded_by_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY script_package
    ADD CONSTRAINT script_package_uploaded_by_fkey FOREIGN KEY (uploaded_by) REFERENCES iam_principal(id);


--
-- Name: skill_definition_package_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY skill_definition
    ADD CONSTRAINT skill_definition_package_id_fkey FOREIGN KEY (package_id) REFERENCES skill_package(id);


--
-- Name: skill_definition_revision_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY skill_definition
    ADD CONSTRAINT skill_definition_revision_id_fkey FOREIGN KEY (revision_id, resource_type) REFERENCES asset_revision(id, resource_type);


--
-- Name: skill_package_file_package_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY skill_package_file
    ADD CONSTRAINT skill_package_file_package_id_fkey FOREIGN KEY (package_id) REFERENCES skill_package(id);


--
-- Name: skill_package_resource_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY skill_package
    ADD CONSTRAINT skill_package_resource_id_fkey FOREIGN KEY (resource_id) REFERENCES asset_resource(id);


--
-- Name: skill_package_uploaded_by_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY skill_package
    ADD CONSTRAINT skill_package_uploaded_by_fkey FOREIGN KEY (uploaded_by) REFERENCES iam_principal(id);


--
-- Name: tool_definition_revision_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY tool_definition
    ADD CONSTRAINT tool_definition_revision_id_fkey FOREIGN KEY (revision_id, resource_type) REFERENCES asset_revision(id, resource_type);


--
-- Name: tool_definition_script_resource_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY tool_definition
    ADD CONSTRAINT tool_definition_script_resource_id_fkey FOREIGN KEY (script_resource_id) REFERENCES asset_resource(id);


--
-- Name: user_notification_quota_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY user_notification
    ADD CONSTRAINT user_notification_quota_id_fk FOREIGN KEY (quota_id) REFERENCES meter_quota_rule(id);


--
-- Name: user_notification_recipient_principal_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY user_notification
    ADD CONSTRAINT user_notification_recipient_principal_id_fk FOREIGN KEY (recipient_principal_id) REFERENCES iam_principal(id);


--
-- Name: user_notification_run_id_fk; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY user_notification
    ADD CONSTRAINT user_notification_run_id_fk FOREIGN KEY (run_id) REFERENCES runtime_run(id);


--
-- Name: workflow_definition_revision_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY workflow_definition
    ADD CONSTRAINT workflow_definition_revision_id_fkey FOREIGN KEY (revision_id, resource_type) REFERENCES asset_revision(id, resource_type);


--
-- Name: workflow_edge_revision_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY workflow_edge
    ADD CONSTRAINT workflow_edge_revision_id_fkey FOREIGN KEY (revision_id) REFERENCES workflow_definition(revision_id);


--
-- Name: workflow_edge_revision_id_fkey1; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY workflow_edge
    ADD CONSTRAINT workflow_edge_revision_id_fkey1 FOREIGN KEY (revision_id, source_node_id) REFERENCES workflow_node(revision_id, node_id);


--
-- Name: workflow_edge_revision_id_fkey2; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY workflow_edge
    ADD CONSTRAINT workflow_edge_revision_id_fkey2 FOREIGN KEY (revision_id, target_node_id) REFERENCES workflow_node(revision_id, node_id);


--
-- Name: workflow_node_override_model_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY workflow_node
    ADD CONSTRAINT workflow_node_override_model_id_fkey FOREIGN KEY (override_model_id) REFERENCES asset_resource(id);


--
-- Name: workflow_node_revision_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY workflow_node
    ADD CONSTRAINT workflow_node_revision_id_fkey FOREIGN KEY (revision_id) REFERENCES workflow_definition(revision_id);


--
-- Name: workflow_node_target_resource_id_fkey; Type: FK CONSTRAINT; Schema: newplatform; Owner: -
--

ALTER TABLE ONLY workflow_node
    ADD CONSTRAINT workflow_node_target_resource_id_fkey FOREIGN KEY (target_resource_id) REFERENCES asset_resource(id);


--
-- PostgreSQL database dump complete
--

