-- 内置附件同步复用持久计划/触发账本；只扩展登记目标，保留RUN入口外键。
-- PostgreSQL 9.2兼容；已有库需先审阅并显式应用，不由应用启动执行DDL。
BEGIN;
SET LOCAL search_path TO newplatform, public;

ALTER TABLE auto_schedule
    ADD COLUMN target_type VARCHAR(80) NOT NULL DEFAULT 'RUN';
ALTER TABLE auto_schedule
    ADD COLUMN system_managed BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE auto_schedule
    ALTER COLUMN entry_resource_id DROP NOT NULL;
ALTER TABLE auto_schedule
    ADD CONSTRAINT auto_schedule_target_ck CHECK (
        (target_type = 'RUN' AND system_managed = FALSE AND entry_resource_id IS NOT NULL
            AND id NOT IN ('system-investment-attachments', 'system-metal-attachments'))
            OR (target_type = 'HTTP' AND system_managed = TRUE AND entry_resource_id IS NULL
            AND id IN ('system-investment-attachments', 'system-metal-attachments'))
        );
ALTER TABLE auto_schedule
    ADD CONSTRAINT auto_schedule_id_target_uq UNIQUE (id, target_type);
COMMENT ON COLUMN auto_schedule.target_type IS 'RUN沿用发布入口；HTTP仅允许服务端登记的固定内置目标';
COMMENT ON COLUMN auto_schedule.system_managed IS '系统管理计划仅人类平台管理员可见及触发，禁止客户端维护';

ALTER TABLE auto_trigger
    ADD COLUMN target_type VARCHAR(80) NOT NULL DEFAULT 'RUN';
ALTER TABLE auto_trigger
    ADD COLUMN summary TEXT;
ALTER TABLE auto_trigger
    ADD COLUMN started_at TIMESTAMPTZ;
ALTER TABLE auto_trigger
    ADD COLUMN finished_at TIMESTAMPTZ;
ALTER TABLE auto_trigger
    ALTER COLUMN entry_resource_id DROP NOT NULL;
ALTER TABLE auto_trigger
    ADD CONSTRAINT auto_trigger_target_ck CHECK (
        (target_type = 'RUN' AND entry_resource_id IS NOT NULL)
            OR (target_type = 'HTTP' AND entry_resource_id IS NULL AND run_id IS NULL
            AND schedule_id IN ('system-investment-attachments', 'system-metal-attachments'))
        );
ALTER TABLE auto_trigger
    ADD CONSTRAINT auto_trigger_schedule_target_fk
        FOREIGN KEY (schedule_id, target_type) REFERENCES auto_schedule (id, target_type);
COMMENT ON COLUMN auto_trigger.summary IS '可展示的简短执行摘要；不保存内部认证头或业务正文';

COMMIT;
