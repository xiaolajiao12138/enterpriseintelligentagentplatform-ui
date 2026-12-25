-- 文件对象、写入恢复任务与个人虚拟目录；PostgreSQL 9.2.4。
CREATE TABLE file_object (
    id VARCHAR(240) NOT NULL,
    row_version BIGINT NOT NULL DEFAULT 1,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    owner_principal_id VARCHAR(240) NOT NULL,
    run_id VARCHAR(240) ,
    execution_ref TEXT ,
    name TEXT NOT NULL,
    size_bytes BIGINT NOT NULL,
    mime_type TEXT NOT NULL,
    sha256 CHAR(64) NOT NULL,
    category VARCHAR(80) NOT NULL,
    storage_backend VARCHAR(80) NOT NULL,
    endpoint TEXT ,
    region TEXT ,
    bucket TEXT ,
    object_key TEXT NOT NULL,
    path_style BOOLEAN ,
    access_key_credential_ref TEXT ,
    secret_key_credential_ref TEXT ,
    file_created_at_iso TEXT,
    CONSTRAINT file_object_pk PRIMARY KEY (id),
    CONSTRAINT file_object_status_cd_ck CHECK (status_cd IN ('VALID','DELETED'))
);
COMMENT ON TABLE file_object IS '冻结地址与双凭证引用的文件元数据';
CREATE TABLE file_write_job (
    id VARCHAR(240) NOT NULL,
    row_version BIGINT NOT NULL DEFAULT 1,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    file_id VARCHAR(240) ,
    target_file_id VARCHAR(240) NOT NULL,
    owner_principal_id VARCHAR(240) NOT NULL,
    run_id VARCHAR(240) ,
    execution_ref TEXT ,
    file_name TEXT NOT NULL,
    mime_type TEXT NOT NULL,
    file_category VARCHAR(80) NOT NULL,
    file_created_at TIMESTAMPTZ NOT NULL,
    relative_upload_path TEXT ,
    job_status VARCHAR(80) NOT NULL,
    stage VARCHAR(80) ,
    attempts INTEGER ,
    expected_sha256 CHAR(64) NOT NULL,
    expected_size BIGINT NOT NULL,
    storage_backend VARCHAR(80) NOT NULL,
    endpoint TEXT ,
    region TEXT ,
    bucket TEXT ,
    object_key TEXT NOT NULL,
    path_style BOOLEAN ,
    access_key_credential_ref TEXT ,
    secret_key_credential_ref TEXT ,
    error_code VARCHAR(80) ,
    error_message TEXT ,
    file_created_at_iso TEXT,
    state_updated_at_iso TEXT,
    CONSTRAINT file_write_job_pk PRIMARY KEY (id),
    CONSTRAINT file_write_job_status_cd_ck CHECK (status_cd IN ('VALID','DELETED'))
);
COMMENT ON TABLE file_write_job IS '无文件行时也可完整恢复的写入任务';
CREATE TABLE file_folder (
    id VARCHAR(240) NOT NULL,
    row_version BIGINT NOT NULL DEFAULT 1,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    owner_principal_id VARCHAR(240) NOT NULL,
    parent_folder_id VARCHAR(240) ,
    name TEXT NOT NULL,
    CONSTRAINT file_folder_pk PRIMARY KEY (id),
    CONSTRAINT file_folder_status_cd_ck CHECK (status_cd IN ('VALID','DELETED'))
);
COMMENT ON TABLE file_folder IS '按主体隔离的虚拟目录树';
CREATE TABLE file_personal_entry (
    id VARCHAR(240) NOT NULL,
    row_version BIGINT NOT NULL DEFAULT 1,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    file_id VARCHAR(240) NOT NULL,
    owner_principal_id VARCHAR(240) NOT NULL,
    folder_id VARCHAR(240) ,
    display_name TEXT NOT NULL,
    placement_lifecycle TEXT,
    placement_updated_at_iso TEXT,
    CONSTRAINT file_personal_entry_pk PRIMARY KEY (id),
    CONSTRAINT file_personal_entry_status_cd_ck CHECK (status_cd IN ('VALID','DELETED'))
);
COMMENT ON TABLE file_personal_entry IS '文件个人入口及显示名称';

COMMENT ON COLUMN file_object.file_created_at_iso IS '文件原始创建ISO时间，独立于行created_at';

COMMENT ON COLUMN file_write_job.file_created_at_iso IS '待提交文件的原始创建ISO时间，不受数据库时间精度影响';
COMMENT ON COLUMN file_write_job.state_updated_at_iso IS '写入任务原始状态更新时间，未更新时可为空';

COMMENT ON COLUMN file_personal_entry.placement_updated_at_iso IS '个人入口业务更新时间，独立于行updated_at';
COMMENT ON COLUMN file_personal_entry.placement_lifecycle IS '原始入口业务生命周期，独立于status_cd逻辑删除状态';
