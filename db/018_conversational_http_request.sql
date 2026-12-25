-- 为默认聊天的现有创建提案登记 HTTP_REQUEST。目标库先应用 017。
BEGIN;
SET LOCAL search_path TO newplatform, public;

ALTER TABLE newplatform.runtime_creation_proposal DROP CONSTRAINT creation_proposal_type_ck;
ALTER TABLE newplatform.runtime_creation_proposal
    ADD CONSTRAINT creation_proposal_type_ck
        CHECK (resource_type IN ('AGENT','TOOL','KNOWLEDGE','SKILL','SCHEDULE','HTTP_REQUEST'));

COMMIT;
