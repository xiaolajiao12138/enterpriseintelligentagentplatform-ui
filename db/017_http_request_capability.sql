-- 独立只读HTTP请求能力、工具类型化引用与用户HTTP计划目标。
-- PostgreSQL 9.2兼容；在016之后由获授权操作者审阅应用，不由应用启动执行。
BEGIN;
SET LOCAL search_path TO newplatform, public;

ALTER TABLE asset_resource DROP CONSTRAINT asset_resource_resource_type_check;
ALTER TABLE asset_resource
    ADD CONSTRAINT asset_resource_resource_type_check
        CHECK (resource_type IN ('AGENT', 'MODEL', 'TOOL', 'SCRIPT', 'SKILL', 'MCP', 'WORKFLOW', 'KNOWLEDGE', 'GRAPH', 'HTTP_REQUEST'));

CREATE TABLE http_request_definition (
    revision_id VARCHAR(240) NOT NULL,
    resource_type VARCHAR(80) NOT NULL DEFAULT 'HTTP_REQUEST' CHECK (resource_type = 'HTTP_REQUEST'),
    http_method VARCHAR(16),
    url TEXT,
    timeout_seconds INTEGER,
    body_encoding VARCHAR(80),
    headers TEXT,
    "body" TEXT,
    input_schema TEXT,
    parameter_mapping TEXT,
    output_mapping TEXT,
    output_schema TEXT,
    response_type VARCHAR(80),
    success_status_codes TEXT,
    success_condition TEXT,
    auth_mode VARCHAR(80),
    read_only BOOLEAN CHECK (read_only IS NULL OR read_only = TRUE),
    configured_fields TEXT,
    blank_references TEXT,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID', 'DELETED')),
    row_version BIGINT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (revision_id),
    CONSTRAINT http_request_definition_revision_fk
        FOREIGN KEY (revision_id, resource_type) REFERENCES asset_revision (id, resource_type)
);
GRANT SELECT, INSERT, UPDATE ON TABLE newplatform.http_request_definition TO misdb_gims;

COMMENT ON TABLE http_request_definition IS '每修订的独立只读HTTP请求定义；不存明文凭证或整资源配置';
COMMENT ON COLUMN http_request_definition.headers IS '普通请求头JSON；鉴权及身份头由服务端专用凭证边界注入';
COMMENT ON COLUMN http_request_definition."body" IS 'JSON或表单正文模板的专用JSON值';
COMMENT ON COLUMN http_request_definition.parameter_mapping IS 'Path、Query、Header、Body参数映射JSON';
COMMENT ON COLUMN http_request_definition.output_mapping IS '响应JSON Pointer取值与重命名映射JSON';
COMMENT ON COLUMN http_request_definition.success_condition IS '响应业务成功条件JSON；不包含请求凭证';
COMMENT ON COLUMN http_request_definition.configured_fields IS '明确配置键的存在性清单，不保存字段值';

ALTER TABLE tool_definition ADD COLUMN http_request_resource_id VARCHAR(240);
ALTER TABLE tool_definition
    ADD COLUMN http_request_resource_type VARCHAR(80) NOT NULL DEFAULT 'HTTP_REQUEST'
        CHECK (http_request_resource_type = 'HTTP_REQUEST');
ALTER TABLE tool_definition
    ADD CONSTRAINT tool_http_request_resource_fk
        FOREIGN KEY (http_request_resource_id, http_request_resource_type)
            REFERENCES asset_resource (id, resource_type);
COMMENT ON COLUMN tool_definition.http_request_resource_id IS 'HTTP_REQUEST工具引用的独立能力；发布版本通过asset_dependency冻结';

ALTER TABLE auto_schedule DROP CONSTRAINT auto_schedule_target_ck;
ALTER TABLE auto_schedule
    ADD CONSTRAINT auto_schedule_target_ck CHECK (
        (target_type = 'RUN' AND system_managed = FALSE AND entry_resource_id IS NOT NULL
            AND id NOT IN ('system-investment-attachments', 'system-metal-attachments'))
        OR (target_type = 'HTTP' AND system_managed = TRUE AND entry_resource_id IS NULL
            AND id IN ('system-investment-attachments', 'system-metal-attachments'))
        OR (target_type = 'HTTP_REQUEST' AND system_managed = FALSE AND entry_resource_id IS NOT NULL
            AND id NOT IN ('system-investment-attachments', 'system-metal-attachments'))
    );
COMMENT ON COLUMN auto_schedule.target_type IS 'RUN沿用发布入口；HTTP为固定内置目标；HTTP_REQUEST为用户发布能力';

ALTER TABLE auto_trigger DROP CONSTRAINT auto_trigger_target_ck;
ALTER TABLE auto_trigger
    ADD CONSTRAINT auto_trigger_target_ck CHECK (
        (target_type = 'RUN' AND entry_resource_id IS NOT NULL)
        OR (target_type = 'HTTP' AND entry_resource_id IS NULL AND run_id IS NULL
            AND schedule_id IN ('system-investment-attachments', 'system-metal-attachments'))
        OR (target_type = 'HTTP_REQUEST' AND entry_resource_id IS NOT NULL AND run_id IS NULL
            AND schedule_id NOT IN ('system-investment-attachments', 'system-metal-attachments'))
    );
-- 016的(id,target_type)唯一约束及(schedule_id,target_type)复合外键保持不变。

COMMIT;
