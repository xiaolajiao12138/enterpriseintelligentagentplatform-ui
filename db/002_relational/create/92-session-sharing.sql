-- 会话目录及只读分享增量：由现有 schema.py 按文件摘要登记，兼容 PostgreSQL 9.2.4。
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema=current_schema() AND table_name='chat_session' AND column_name='pinned'
    ) THEN
        ALTER TABLE chat_session ADD COLUMN pinned BOOLEAN NOT NULL DEFAULT FALSE;
    END IF;
END;
$$;
COMMENT ON COLUMN chat_session.pinned IS '本人会话置顶状态，不改变会话创建或最近聊天时间';

CREATE TABLE np_session_share (
    id VARCHAR(240) NOT NULL PRIMARY KEY,
    session_id VARCHAR(240) NOT NULL REFERENCES chat_session(id),
    owner_principal_id VARCHAR(240) NOT NULL REFERENCES iam_principal(id),
    title TEXT NOT NULL,
    revoked_at TIMESTAMPTZ,
    row_version BIGINT NOT NULL DEFAULT 1,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT np_session_share_status_ck CHECK (status_cd IN ('VALID','DELETED'))
);
COMMENT ON TABLE np_session_share IS '已登录链接持有者可读的会话分享元数据，来源删除后立即不可读';
COMMENT ON COLUMN np_session_share.id IS 'Values.id生成的随机UUID分享标识，撤销后永不恢复';
COMMENT ON COLUMN np_session_share.title IS '创建分享时的标题快照，不随源会话改名变化';
COMMENT ON COLUMN np_session_share.revoked_at IS '撤销时间，配合逻辑删除墓碑保留审计线索';
-- 同会话事务锁串行替换，唯一部分索引额外保持一个有效分享的存储一致性。
CREATE UNIQUE INDEX np_session_share_active_uq ON np_session_share(session_id) WHERE status_cd='VALID';

CREATE TABLE np_session_share_message (
    share_id VARCHAR(240) NOT NULL REFERENCES np_session_share(id),
    ordinal INTEGER NOT NULL,
    role VARCHAR(80) NOT NULL,
    content TEXT NOT NULL,
    sent_at TIMESTAMPTZ NOT NULL,
    row_version BIGINT NOT NULL DEFAULT 1,
    status_cd VARCHAR(12) NOT NULL DEFAULT 'VALID',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (share_id,ordinal),
    CONSTRAINT np_session_share_message_role_ck CHECK (role IN ('user','assistant')),
    CONSTRAINT np_session_share_message_status_ck CHECK (status_cd IN ('VALID','DELETED'))
);
COMMENT ON TABLE np_session_share_message IS '分享时冻结的逐条用户/助手文本，不包含工具事件、系统prompt或附件授权';
COMMENT ON COLUMN np_session_share_message.ordinal IS '按原消息时间和ID确定的冻结显示顺序，从1开始';
COMMENT ON COLUMN np_session_share_message.sent_at IS '原消息发送时间，独立于分享快照创建时间';
