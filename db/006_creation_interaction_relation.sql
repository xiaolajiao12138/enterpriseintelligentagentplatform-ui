ALTER TABLE runtime_creation_proposal
    ADD CONSTRAINT creation_proposal_owner_uq UNIQUE(id,owner_principal_id);

ALTER TABLE runtime_interaction
    ADD COLUMN interaction_kind VARCHAR(20) NOT NULL DEFAULT 'WORKFLOW';
ALTER TABLE runtime_interaction ADD COLUMN creation_proposal_id VARCHAR(240);
ALTER TABLE runtime_interaction ADD COLUMN creation_revision BIGINT;
ALTER TABLE runtime_interaction ALTER COLUMN node_id DROP NOT NULL;

ALTER TABLE runtime_interaction ADD CONSTRAINT interaction_relation_kind_ck CHECK (
    (interaction_kind='WORKFLOW' AND node_id IS NOT NULL
        AND creation_proposal_id IS NULL AND creation_revision IS NULL)
    OR
    (interaction_kind='CREATION' AND node_id IS NULL
        AND creation_proposal_id IS NOT NULL AND creation_revision IS NOT NULL AND creation_revision>0)
);
ALTER TABLE runtime_interaction ADD CONSTRAINT interaction_creation_proposal_owner_fk
    FOREIGN KEY(creation_proposal_id,owner_principal_id)
    REFERENCES runtime_creation_proposal(id,owner_principal_id);
CREATE INDEX interaction_creation_proposal_request_ix
    ON runtime_interaction(creation_proposal_id,response_request_id)
    WHERE interaction_kind='CREATION' AND status_cd='VALID';
