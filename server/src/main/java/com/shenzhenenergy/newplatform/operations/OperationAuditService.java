package com.shenzhenenergy.newplatform.operations;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 将类型化审计与既有存储信封、摘要链连接。
 */
@Service
public final class OperationAuditService {
    private static final Logger LOG = LoggerFactory.getLogger(OperationAuditService.class);
    private final AuditChainService chain;
    private final PersistenceSupport support;

    public OperationAuditService(AuditChainService chain, PersistenceSupport support) {
        this.chain = chain;
        this.support = support;
    }

    public void success(Actor actor, String action, OperationAudit operation) {
        success(actor, List.of(new Event(action, operation)));
    }

    public void success(Actor actor, String action, List<OperationAudit> operations) {
        success(actor, operations.stream().map(operation -> new Event(action, operation)).toList());
    }

    /**
     * 明细在业务锁内定稿，外层事务完成领域写入后才取得链锁。
     */
    public void success(Actor actor, List<Event> events) {
        if (events.isEmpty()) return;
        var entries = events.stream().map(event -> entry(actor, event, "")).toList();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void beforeCommit(boolean readOnly) {
                append(actor, events.getFirst().action(), entries);
            }
        });
    }

    private void append(Actor actor, String action, List<AuditChainService.Entry> entries) {
        try {
            chain.appendInTransaction(entries);
        } catch (RuntimeException error) {
            LOG.error("操作审计写入失败 requestId={} action={} errorType={}", actor.requestId(),
                    action, error.getClass().getSimpleName());
            throw new ApiException(503, "OPERATION_AUDIT_WRITE_FAILED", "操作审计写入失败，本次操作已回滚");
        }
    }

    void afterBusiness(Actor actor, String action, OperationAudit operation, String executionId) {
        var event = entry(actor, new Event(action, operation), executionId);
        chain.append(event.id(), event.owner(), event.resource(), event.body());
    }

    private AuditChainService.Entry entry(Actor actor, Event event, String executionId) {
        var operation = event.operation();
        var target = operation.target();
        String objectId = Objects.toString(target.id(), "");
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("operation", support.map(operation));
        // 保持旧诊断查询仍可按已建模字段对账。
        details.put("resourceType", target.type());
        if (target.recordVersion() != null) details.put("version", target.recordVersion());
        if (target.publishedVersion() != null) details.put("publishedVersion", target.publishedVersion());
        if (operation.dependencies() != null)
            details.put("bindingIds", operation.dependencies().stream().map(OperationAudit.Dependency::id).toList());
        if (operation.errorCode() != null) details.put("errorCode", operation.errorCode());
        if (operation.assignment() != null) {
            var assignment = operation.assignment();
            details.put("subjectType", assignment.subject().type());
            details.put("subjectId", assignment.subject().id());
            details.put("orgScope", assignment.orgScope());
            if ("DIRECT_BUNDLE".equals(assignment.source())) {
                details.put("grantId", assignment.relationshipId());
                details.put("actions", assignment.bundles().getFirst().actions());
            } else if ("PLATFORM_ROLE".equals(assignment.source())) {
                details.put("assignmentId", assignment.relationshipId());
            }
        }
        var body = new LinkedHashMap<String, Object>();
        body.put("orgIds", actor.orgIds());
        body.put("runId", executionId);
        body.put("apiKeyId", actor.apiKeyId());
        body.put("requestId", actor.requestId());
        body.put("module", target.type());
        body.put("action", event.action());
        body.put("timestamp", Instant.now().toString());
        body.put("details", details);
        return new AuditChainService.Entry(Values.id(), actor.userId(), objectId, body);
    }

    public record Event(String action, OperationAudit operation) {
    }
}
