package com.shenzhenenergy.newplatform.persistence.runtime;

import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;

public final class CreationRows {
    private CreationRows() {}

    public static final class ProposalRow extends DomainRow {
        public String ownerPrincipalId, sessionId, runId, activeRunId, interactionId, surfaceId;
        public String resourceType, proposalHash, phase, proposalData, confirmationRequestId;
        public Long revision, confirmedRevision;
    }

    public static final class StepRow extends DomainRow {
        public String proposalId, stepKey, payloadHash, lastBusinessRunId, operationKind, resourceType;
        public String stepStatus, targetId, targetVersionId, documentId, jobId, errorCode, resultData;
        public Long confirmedRevision;
    }
}
