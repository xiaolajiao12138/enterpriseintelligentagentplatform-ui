BEGIN;
SET LOCAL search_path TO newplatform;
DO $$ BEGIN
  IF (SELECT count(*) FROM information_schema.columns WHERE table_schema=current_schema() AND table_name='runtime_interaction' AND column_name IN ('interaction_kind','creation_proposal_id','creation_revision'))<>3 THEN
    RAISE EXCEPTION 'DR03: creation interaction typed relation is missing';
  END IF;
END $$;
CREATE TEMP TABLE relation_checks(name TEXT PRIMARY KEY,passed BOOLEAN NOT NULL CHECK(passed));
INSERT INTO iam_principal(id,principal_type,created_at,updated_at) VALUES('relation-owner','USER',now(),now()),('relation-other','USER',now(),now());
INSERT INTO asset_resource(id,resource_type,owner_principal_id,lifecycle_status,published_version,created_at,updated_at) VALUES('relation-model','MODEL','relation-owner','DRAFT',0,now(),now()),('relation-workflow','WORKFLOW','relation-owner','DRAFT',0,now(),now());
INSERT INTO asset_revision(id,resource_id,resource_type,owner_principal_id,revision_kind,source_status,name,description,category,emoji,version_notes,definition_hash,owner_org_field_state,created_at,updated_at) VALUES('relation-workflow-draft','relation-workflow','WORKFLOW','relation-owner','DRAFT','DRAFT','合成关系工作流','','','','',repeat('b',64),'ABSENT',now(),now());
INSERT INTO workflow_definition(revision_id,created_at,updated_at) VALUES('relation-workflow-draft',now(),now());
INSERT INTO workflow_node(revision_id,node_id,node_type,ordinal,created_at,updated_at) VALUES('relation-workflow-draft','human','HUMAN_INPUT',0,now(),now());
INSERT INTO chat_session(id,owner_principal_id,title,created_at,updated_at) VALUES('relation-session','relation-owner','relation regression',now(),now());
INSERT INTO runtime_run(id,session_id,owner_principal_id,entry_resource_id,execution_mode,run_status,last_sequence,cancel_requested,input_text,result_data,accepted_at,created_at,updated_at) VALUES('relation-run','relation-session','relation-owner','relation-model','ASSISTED_CREATION','WAITING_INPUT',0,false,'synthetic','{}',now(),now(),now());
INSERT INTO runtime_node_run(run_id,node_id,workflow_revision_id,node_type,node_status,created_at,updated_at) VALUES('relation-run','human','relation-workflow-draft','HUMAN_INPUT','WAITING_INPUT',now(),now());
INSERT INTO runtime_interaction(id,owner_principal_id,run_id,node_id,interaction_status,created_at,updated_at) VALUES('relation-workflow-interaction','relation-owner','relation-run','human','WAITING',now(),now());
INSERT INTO relation_checks SELECT 'legacy-workflow-default-and-original-fk',interaction_kind='WORKFLOW' AND node_id='human' AND creation_proposal_id IS NULL FROM runtime_interaction WHERE id='relation-workflow-interaction';
INSERT INTO runtime_creation_proposal(id,owner_principal_id,session_id,run_id,active_run_id,surface_id,resource_type,revision,proposal_hash,phase,proposal_data,created_at,updated_at) VALUES('relation-proposal','relation-owner','relation-session','relation-run','relation-run','relation-surface','TOOL',1,repeat('a',64),'WAITING_CONFIRMATION','{}',now(),now());
INSERT INTO runtime_interaction(id,owner_principal_id,run_id,node_id,interaction_kind,creation_proposal_id,creation_revision,interaction_status,created_at,updated_at) VALUES('relation-creation','relation-owner','relation-run',NULL,'CREATION','relation-proposal',1,'WAITING',now(),now());
INSERT INTO relation_checks VALUES('creation-with-real-proposal-without-workflow-node',true);
DO $$ BEGIN
  BEGIN
    UPDATE runtime_interaction SET node_id='missing-workflow-node' WHERE id='relation-workflow-interaction';
    RAISE EXCEPTION 'workflow missing node was accepted';
  EXCEPTION WHEN foreign_key_violation THEN INSERT INTO relation_checks VALUES('workflow-original-node-fk-still-enforced',true); END;
  BEGIN
    UPDATE runtime_interaction SET node_id=NULL WHERE id='relation-workflow-interaction';
    RAISE EXCEPTION 'workflow null node was accepted';
  EXCEPTION WHEN check_violation THEN INSERT INTO relation_checks VALUES('workflow-node-remains-required',true); END;
  BEGIN
    UPDATE runtime_interaction SET node_id='human' WHERE id='relation-creation';
    RAISE EXCEPTION 'mixed relation was accepted';
  EXCEPTION WHEN check_violation THEN INSERT INTO relation_checks VALUES('creation-workflow-branches-exclusive',true); END;
  BEGIN
    UPDATE runtime_interaction SET creation_revision=NULL WHERE id='relation-creation';
    RAISE EXCEPTION 'null creation revision was accepted';
  EXCEPTION WHEN check_violation THEN INSERT INTO relation_checks VALUES('creation-revision-required',true); END;
  BEGIN
    UPDATE runtime_interaction SET creation_revision=0 WHERE id='relation-creation';
    RAISE EXCEPTION 'zero creation revision was accepted';
  EXCEPTION WHEN check_violation THEN INSERT INTO relation_checks VALUES('creation-revision-positive',true); END;
  BEGIN
    UPDATE runtime_interaction SET creation_proposal_id='missing-proposal' WHERE id='relation-creation';
    RAISE EXCEPTION 'missing creation proposal was accepted';
  EXCEPTION WHEN foreign_key_violation THEN INSERT INTO relation_checks VALUES('creation-proposal-fk-enforced',true); END;
  BEGIN
    UPDATE runtime_interaction SET owner_principal_id='relation-other' WHERE id='relation-creation';
    RAISE EXCEPTION 'another owner proposal was accepted';
  EXCEPTION WHEN foreign_key_violation THEN INSERT INTO relation_checks VALUES('creation-proposal-owner-fk-enforced',true); END;
  BEGIN
    UPDATE runtime_interaction SET interaction_kind='OTHER' WHERE id='relation-creation';
    RAISE EXCEPTION 'unknown interaction kind was accepted';
  EXCEPTION WHEN check_violation THEN INSERT INTO relation_checks VALUES('interaction-kind-closed',true); END;
  BEGIN
    INSERT INTO asset_resource(id,resource_type,owner_principal_id,lifecycle_status,published_version,created_at,updated_at) VALUES('relation-rollback-resource','TOOL','relation-owner','DRAFT',0,now(),now());
    UPDATE runtime_interaction SET creation_proposal_id='missing-proposal' WHERE id='relation-creation';
  EXCEPTION WHEN foreign_key_violation THEN
    IF EXISTS(SELECT 1 FROM asset_resource WHERE id='relation-rollback-resource') THEN RAISE EXCEPTION 'failed relation left resource'; END IF;
    INSERT INTO relation_checks VALUES('failed-relation-subtransaction-rolls-back-side-write',true);
  END;
END $$;
SELECT name,passed FROM relation_checks ORDER BY name;
SELECT 'checks',count(*) FROM relation_checks;
ROLLBACK;
