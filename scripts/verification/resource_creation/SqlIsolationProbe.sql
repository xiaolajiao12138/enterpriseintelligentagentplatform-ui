SET search_path=creation_probe,public;
CREATE TEMP TABLE probe_assertions(check_name TEXT PRIMARY KEY,passed BOOLEAN NOT NULL CHECK(passed));
INSERT INTO iam_principal(id,principal_type,created_at,updated_at) VALUES('probe-owner','USER',now(),now());
INSERT INTO asset_resource(id,resource_type,owner_principal_id,lifecycle_status,published_version,created_at,updated_at) VALUES('probe-model','MODEL','probe-owner','DRAFT',0,now(),now());
INSERT INTO chat_session(id,owner_principal_id,title,created_at,updated_at) VALUES('probe-session','probe-owner','isolated SQL verification',now(),now());
INSERT INTO runtime_run(id,session_id,owner_principal_id,entry_resource_id,execution_mode,run_status,last_sequence,cancel_requested,input_text,result_data,accepted_at,created_at,updated_at)
SELECT run_id,'probe-session','probe-owner','probe-model','ASSISTED_CREATION','WAITING_INPUT',0,FALSE,'isolated fixture','{}',now(),now(),now() FROM (VALUES('probe-run-1'),('probe-run-2'),('probe-run-3')) AS probe_runs(run_id);
INSERT INTO runtime_creation_proposal(id,owner_principal_id,session_id,run_id,active_run_id,surface_id,resource_type,revision,proposal_hash,phase,proposal_data,created_at,updated_at)
VALUES('probe-proposal','probe-owner','probe-session','probe-run-1','probe-run-1','probe-surface','AGENT',1,repeat('a',64),'WAITING_CONFIRMATION','{}',now(),now());
INSERT INTO runtime_creation_step(id,proposal_id,step_key,operation_kind,resource_type,step_status,result_data,created_at,updated_at)
VALUES('probe-step','probe-proposal','create-agent','CREATE_RESOURCE','AGENT','PLANNED','{}',now(),now());
INSERT INTO probe_assertions VALUES('actual-schema-proposal-and-step-insert',TRUE);
DO $$ BEGIN
  BEGIN
    INSERT INTO runtime_creation_proposal(id,owner_principal_id,session_id,run_id,active_run_id,surface_id,resource_type,revision,proposal_hash,phase,proposal_data,created_at,updated_at)
    SELECT 'probe-duplicate',owner_principal_id,session_id,run_id,active_run_id,surface_id,resource_type,revision,proposal_hash,phase,proposal_data,created_at,updated_at FROM runtime_creation_proposal WHERE id='probe-proposal';
    RAISE EXCEPTION 'duplicate proposal run was accepted';
  EXCEPTION WHEN unique_violation THEN INSERT INTO probe_assertions VALUES('unique-proposal-business-run',TRUE); END;
  BEGIN
    INSERT INTO runtime_creation_step(id,proposal_id,step_key,operation_kind,resource_type,step_status,result_data,created_at,updated_at)
    SELECT 'probe-duplicate-step',proposal_id,step_key,operation_kind,resource_type,step_status,result_data,created_at,updated_at FROM runtime_creation_step WHERE id='probe-step';
    RAISE EXCEPTION 'duplicate proposal step was accepted';
  EXCEPTION WHEN unique_violation THEN INSERT INTO probe_assertions VALUES('unique-proposal-step-key',TRUE); END;
  BEGIN
    INSERT INTO runtime_creation_proposal(id,owner_principal_id,session_id,run_id,active_run_id,surface_id,resource_type,revision,proposal_hash,phase,proposal_data,created_at,updated_at)
    VALUES('probe-invalid-owner','missing-owner','probe-session','probe-run-2','probe-run-2','probe-surface','AGENT',1,repeat('a',64),'COLLECTING','{}',now(),now());
    RAISE EXCEPTION 'unknown owner foreign key was accepted';
  EXCEPTION WHEN foreign_key_violation THEN INSERT INTO probe_assertions VALUES('proposal-owner-foreign-key',TRUE); END;
  BEGIN
    INSERT INTO runtime_creation_step(id,proposal_id,step_key,operation_kind,resource_type,step_status,result_data,created_at,updated_at)
    VALUES('probe-invalid-parent','missing-proposal','other','CREATE_RESOURCE','AGENT','PLANNED','{}',now(),now());
    RAISE EXCEPTION 'unknown proposal foreign key was accepted';
  EXCEPTION WHEN foreign_key_violation THEN INSERT INTO probe_assertions VALUES('step-proposal-foreign-key',TRUE); END;
  BEGIN
    UPDATE runtime_creation_proposal SET phase='UNRECOGNIZED' WHERE id='probe-proposal';
    RAISE EXCEPTION 'invalid proposal phase was accepted';
  EXCEPTION WHEN check_violation THEN INSERT INTO probe_assertions VALUES('proposal-phase-enum',TRUE); END;
  BEGIN
    UPDATE runtime_creation_proposal SET revision=0 WHERE id='probe-proposal';
    RAISE EXCEPTION 'zero revision was accepted';
  EXCEPTION WHEN check_violation THEN INSERT INTO probe_assertions VALUES('proposal-positive-revision',TRUE); END;
  BEGIN
    UPDATE runtime_creation_step SET step_status='UNRECOGNIZED' WHERE id='probe-step';
    RAISE EXCEPTION 'invalid step status was accepted';
  EXCEPTION WHEN check_violation THEN INSERT INTO probe_assertions VALUES('step-state-enum',TRUE); END;
END $$;
DO $$ DECLARE affected_count INTEGER; BEGIN
  UPDATE runtime_creation_proposal SET row_version=2,updated_at=now() WHERE id='probe-proposal' AND row_version=1 AND status_cd='VALID';
  GET DIAGNOSTICS affected_count=ROW_COUNT;
  IF affected_count<>1 THEN RAISE EXCEPTION 'current proposal version did not update'; END IF;
  INSERT INTO probe_assertions VALUES('proposal-current-cas-updates-once',TRUE);
  UPDATE runtime_creation_proposal SET row_version=2,updated_at=now() WHERE id='probe-proposal' AND row_version=1 AND status_cd='VALID';
  GET DIAGNOSTICS affected_count=ROW_COUNT;
  IF affected_count<>0 THEN RAISE EXCEPTION 'stale proposal version updated'; END IF;
  INSERT INTO probe_assertions VALUES('proposal-stale-cas-rejected',TRUE);
  UPDATE runtime_creation_step SET step_status='SUCCEEDED',row_version=2,updated_at=now() WHERE id='probe-step';
  UPDATE runtime_creation_step SET step_status='FAILED',row_version=3,updated_at=now() WHERE id='probe-step' AND row_version=2 AND step_status<>'SUCCEEDED' AND status_cd='VALID';
  GET DIAGNOSTICS affected_count=ROW_COUNT;
  IF affected_count<>0 THEN RAISE EXCEPTION 'successful step receipt overwritten'; END IF;
  INSERT INTO probe_assertions VALUES('successful-step-receipt-protected',TRUE);
END $$;
BEGIN;
INSERT INTO runtime_creation_proposal(id,owner_principal_id,session_id,run_id,active_run_id,surface_id,resource_type,revision,proposal_hash,phase,proposal_data,created_at,updated_at)
VALUES('probe-rollback-proposal','probe-owner','probe-session','probe-run-3','probe-run-3','probe-surface-rollback','AGENT',1,repeat('b',64),'COLLECTING','{}',now(),now());
INSERT INTO runtime_creation_step(id,proposal_id,step_key,operation_kind,resource_type,step_status,result_data,created_at,updated_at)
VALUES('probe-rollback-step','probe-rollback-proposal','create-agent','CREATE_RESOURCE','AGENT','PLANNED','{}',now(),now());
ROLLBACK;
INSERT INTO probe_assertions SELECT 'transaction-rolls-back-proposal-and-step',NOT EXISTS(SELECT 1 FROM runtime_creation_proposal WHERE id='probe-rollback-proposal') AND NOT EXISTS(SELECT 1 FROM runtime_creation_step WHERE id='probe-rollback-step');
SELECT check_name,passed FROM probe_assertions ORDER BY check_name;
SELECT count(*) AS passed_checks FROM probe_assertions;
