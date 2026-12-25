-- 014：业务标识由数据库登记，鉴权和协议由业务适配器代码负责。
-- 在013之后、部署新Mapper之前审阅执行；不在002自动扫描范围。
-- 删除的旧鉴权/映射配置不再由平台读取，执行前备份；历史配置审计不改写。
BEGIN;
CREATE TABLE auth_business_system
(
    id VARCHAR(80) PRIMARY KEY CHECK (id ~ '^[a-z][a-z0-9-]{0,79}$'
) ,
 name VARCHAR(160) NOT NULL,
 status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID' CHECK (status_cd IN ('VALID','DELETED')),
 row_version BIGINT NOT NULL DEFAULT 1,
 created_at TIMESTAMPTZ NOT NULL,
 updated_at TIMESTAMPTZ NOT NULL
);
COMMENT
ON TABLE auth_business_system IS '业务认证接入目录；通过受审阅SQL登记，无前台新增接口；id须对应同名代码适配器';
-- 保留旧连接器的业务标识，不覆盖其名称、组织或身份映射。
INSERT INTO auth_business_system (id, name, status_cd, row_version, created_at, updated_at)
SELECT code, name, 'VALID', 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
FROM auth_connector;
INSERT INTO auth_business_system (id, name, status_cd, row_version, created_at, updated_at)
SELECT 'investment',
       '投资管理系统',
       'VALID',
       1,
       CURRENT_TIMESTAMP,
       CURRENT_TIMESTAMP WHERE NOT EXISTS (SELECT 1 FROM auth_business_system WHERE id='investment');
ALTER TABLE auth_connector
    ADD CONSTRAINT auth_connector_business_fk FOREIGN KEY (code) REFERENCES auth_business_system (id);
ALTER TABLE auth_connector
    ADD CONSTRAINT auth_connector_business_id_ck CHECK (id = code);
ALTER TABLE auth_connector
    ALTER COLUMN organization_binding_mode SET DEFAULT 'NEW_ROOT';
ALTER TABLE auth_connector
DROP
COLUMN http_method,
 DROP
COLUMN service_auth,
 DROP
COLUMN credential_ref,
 DROP
COLUMN auth_header,
 DROP
COLUMN auth_prefix,
 DROP
COLUMN adapter_type,
 DROP
COLUMN request_location,
 DROP
COLUMN ticket_field,
 DROP
COLUMN request_fields_json,
 DROP
COLUMN response_mapping_json,
 DROP
COLUMN bound_external_org_id;
COMMENT
ON TABLE auth_connector IS '业务连接配置；鉴权与协议参数按code分发代码适配器，首次有效组织根由auth_external_org固定';
COMMIT;
