package com.shenzhenenergy.newplatform.persistence.runtime;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.persistence.runtime.CreationRows.*;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;

@Component
public final class CreationData {
    private final CreationMapper mapper;
    private final PersistenceSupport support;

    public CreationData(CreationMapper mapper, PersistenceSupport support) {
        this.mapper = mapper;
        this.support = support;
    }

    public <T> T locked(String proposal, Supplier<T> work) { return support.locked("creation:" + proposal, work); }
    public String json(Object value) { return support.json(value); }
    public Map<String, Object> object(String value) { return support.object(value); }
    public Optional<ProposalRow> find(String id) { return Optional.ofNullable(mapper.findProposal(id)).filter(row -> "VALID".equals(row.statusCd)); }
    public Optional<ProposalRow> activeRun(String run) { return Optional.ofNullable(mapper.findActiveRun(run)); }
    public ProposalRow get(String id) { return find(id).orElseThrow(() -> new ApiException(404, "NOT_FOUND", "创建提案不存在")); }
    public List<StepRow> steps(String proposal) { return mapper.listSteps(proposal); }
    public boolean usedActionKey(String proposal,String key){return mapper.usedActionKey(proposal,key)>0;}

    public void insert(ProposalRow row) { support.initialize(row); support.changed(mapper.insertProposal(row)); }
    public void save(ProposalRow row) {
        long expected = row.version;
        row.version++;
        row.updatedAt = Timestamp.from(Instant.now());
        support.changed(mapper.updateProposal(row, expected));
    }
    public void insertStep(StepRow row) { support.initialize(row); support.changed(mapper.insertStep(row)); }
    public void saveStep(StepRow row) {
        long expected = row.version;
        row.version++;
        row.updatedAt = Timestamp.from(Instant.now());
        support.changed(mapper.updateStep(row, expected));
    }
}
