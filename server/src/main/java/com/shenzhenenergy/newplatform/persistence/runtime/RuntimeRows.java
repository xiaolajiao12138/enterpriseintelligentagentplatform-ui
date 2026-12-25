package com.shenzhenenergy.newplatform.persistence.runtime;

import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;

import java.sql.Timestamp;
/** 运行、原生框架、自动化和计量专用行；每个字段对应明确业务列。 */
public final class RuntimeRows {
    private RuntimeRows() {}
    /** 页面列表的固定筛选条件；主体来自认证身份，分页参数只影响读取范围。 */
    public static final class ListQuery {
        public String owner, q, resourceId, sessionId, status, kind, scheduleId;
        public java.util.List<String> orgs=java.util.List.of();
        public boolean admin, pinnedFirst=true;
        public boolean includeSystemSchedules;
        public Integer limit;
        public int offset;
        /** 列表统计的半开时间区间，由服务端固定业务时区计算。 */
        public Timestamp from,to;
        /** 绑定已认证主体与可选页码；未启用分页时保持既有完整数组契约。 */
        public ListQuery(String owner,String q,com.shenzhenenergy.newplatform.core.PageRequest page){
            this.owner=owner;this.q=q==null?"":q.trim();
            if(page!=null){limit=page.pageSize();offset=page.offset();}
        }
    }
    /** 调度统计专用投影；统计覆盖全部匹配计划，不能使用当前页记录数代替。 */
    public static final class ScheduleSummaryRow {
        public long total,enabled,disabled,todayTotal,todaySucceeded,todayFailed;
    }
    /** chat_session 专用实体列。 */
    public static final class SessionRow extends DomainRow {
        public String ownerPrincipalId;
        public String entryResourceId;
        public String title;
        /** 会话置顶独立于聊天时间与运行状态。 */
        public Boolean pinned;
        public Timestamp openedAt;
        /** 仅目录查询投影：最近实际入口与聊天活动时间，不参与会话写入。 */
        public String latestResourceId;
        public Timestamp lastActivityAt;
    }
    /** runtime_run 专用实体列。 */
    public static final class RunRow extends DomainRow {
        public String sessionId;
        public String ownerPrincipalId;
        public String entryResourceId;
        public String apiKeyId;
        public String requestId;
        public String clientRequestId;
        public String executionMode;
        public String runStatus;
        public Long lastSequence;
        public Boolean cancelRequested;
        public String inputText;
        public String resultData;
        public Timestamp acceptedAt;
        public Timestamp startedAt;
        public Timestamp finishedAt;
        public String errorCode;
        public Timestamp businessUpdatedAt;
    }
    /** chat_message 专用实体列。 */
    public static final class MessageRow extends DomainRow {
        public String ownerPrincipalId;
        public String sessionId;
        public String runId;
        public String role;
        public String content;
        public Timestamp sentAt;
    }
    /** 历史会话仅需的运行摘要，不装配资源、节点或完整事件图。 */
    public static final class ChatRunRow {
        public String id, sessionId, resourceId, resourceType, executionMode, status, input, resultData, errorCode;
        public Timestamp acceptedAt, startedAt, finishedAt;
        public Long lastSequence;
    }
    /** 历史附件的公开元数据；存储位置及凭证不进入投影。 */
    public static final class ChatAttachmentRow {
        public String runId, id, owner, name, mimeType;
        public Long size;
    }
    /** runtime_event 专用实体列。 */
    public static final class EventRow extends DomainRow {
        public String ownerPrincipalId;
        public String runId;
        public String sessionId;
        public Long sequence;
        public String eventType;
        public String nodeId;
        public String resourceId;
        public Timestamp occurredAt;
        public String eventData;
    }
    /** runtime_interaction 专用实体列。 */
    public static final class InteractionRow extends DomainRow {
        public String ownerPrincipalId;
        public String runId;
        public String nodeId;
        public String interactionKind;
        public String creationProposalId;
        public Long creationRevision;
        public String interactionStatus;
        public String promptText;
        /** 人工输入字段定义的专用 JSON 列，SQL NULL 表示源字段缺失。 */
        public String inputFields;
        public String inputSchema;
        public String formSchema;
        public String resultSchema;
        public Long timeoutSeconds;
        public Timestamp expiresAt;
        public String responseData;
        public String responseRequestId;
        public Timestamp respondedAt;
        public Timestamp requestedAt;
    }
    /** native_agent_state 专用实体列。 */
    public static final class AgentStateRow extends DomainRow {
        public String principalRef;
        /** 源 userId 字段是否存在，保留匿名 null、空串与缺失的区别。 */
        public Boolean principalRefPresent;
        public String sessionNamespace;
        public String stateKey;
        public Long stateVersion;
        public Integer serializationVersion;
        public String valueKind;
        public String stateJson;
        public Boolean nativeDeleted;
    }
    /** native_store_entry 专用实体列。 */
    public static final class NativeFileRow extends DomainRow {
        public String namespaceJson;
        public String namespaceHash;
        public String itemKey;
        public Long storeVersion;
        public Integer serializationVersion;
        public String valueJson;
        public Boolean nativeDeleted;
    }
    /** auto_schedule 专用实体列。 */
    public static final class ScheduleRow extends DomainRow {
        public String ownerPrincipalId;
        public String entryResourceId;
        public String targetType;
        public Boolean systemManaged;
        public String name;
        public String triggerKind;
        public Timestamp atTime;
        public String atInput;
        public Long intervalSeconds;
        public String cronExpression;
        public String timeZone;
        public String parameters;
        public String misfirePolicy;
        public String overlapPolicy;
        public Integer maxQueued;
        public Boolean enabled;
        public Timestamp nextAt;
        public Timestamp lastScheduledAt;
        public Long publishedVersion;
        public Timestamp scheduledCreatedAt;
        public Timestamp businessUpdatedAt;
    }
    /** auto_trigger 专用实体列。 */
    public static final class ScheduleTriggerRow extends DomainRow {
        public String ownerPrincipalId;
        public String scheduleId;
        public String entryResourceId;
        public String targetType;
        public Timestamp scheduledAt;
        public Boolean manual;
        public String triggerStatus;
        public String reason;
        public String parameters;
        public String runId;
        public String summary;
        public Timestamp startedAt;
        public Timestamp finishedAt;
        public Timestamp triggeredCreatedAt;
        public Timestamp businessUpdatedAt;
    }
    /** user_notification 专用实体列。 */
    public static final class NotificationRow extends DomainRow {
        public String recipientPrincipalId;
        public String runId;
        public String executionRef;
        public String title;
        public String content;
        public Boolean isRead;
        public String quotaId;
        public String periodKey;
        public Timestamp notifiedAt;
    }
    /** meter_model_call 专用实体列。 */
    public static final class UsageRow extends DomainRow {
        public String callId;
        public String principalId;
        public String runId;
        public String executionRef;
        public String apiKeyId;
        public String requestId;
        public String modelResourceId;
        public String modelRevisionId;
        public Long modelVersion;
        public String modelName;
        public String providerModel;
        public String capability;
        public String priceVersion;
        public String accountingStatus;
        public String outcome;
        public Timestamp startedAt;
        public Timestamp finishedAt;
        public Long durationMs;
        public Long inputTokens;
        public Long outputTokens;
        public Long totalTokens;
        public Long reservedTokens;
        public Long inputUpperBound;
        public Long outputUpperBound;
        public Boolean tokenBoundVerified;
        public String tokenEnforcement;
        public String rawUsage;
        public String errorCode;
    }
    /** meter_quota_rule 专用实体列。 */
    public static final class QuotaRow extends DomainRow {
        public String createdBy;
        public String subjectType;
        public String subjectPrincipalId;
        public String subjectOrgId;
        public String orgScope;
        public String periodCode;
        public String modelResourceId;
        public String capability;
        public Long maxCalls;
        public Long maxConcurrent;
        public Long maxTokens;
        public Boolean enabled;
        public String enforcement;
    }
    /** runtime_run_attachment 专用实体列。 */
    public static final class RunAttachmentRow extends DomainRow {
        public String runId;
        public String fileId;
        public Integer ordinal;
    }
    /** runtime_run_resource 专用实体列。 */
    public static final class RunResourceRow extends DomainRow {
        public String runId;
        public String resourceId;
        public String revisionId;
        public Boolean isEntry;
    }
    /** runtime_node_run 专用实体列。 */
    public static final class NodeRunRow extends DomainRow {
        public String runId;
        public String nodeId;
        public String workflowRevisionId;
        public String nodeType;
        public String nodeStatus;
        public String inputData;
        public String outputData;
        public Timestamp startedAt;
        public Timestamp finishedAt;
        public String errorCode;
        public String errorType;
    }
    /** native_agent_state_item 专用实体列。 */
    public static final class AgentStateItemRow extends DomainRow {
        public String stateId;
        public Integer ordinal;
        public String itemJson;
    }
    /** auto_schedule_resource 专用实体列。 */
    public static final class ScheduleResourceRow extends DomainRow {
        public String scheduleId;
        public String resourceId;
        public String revisionId;
    }
    /** auto_trigger_resource 专用实体列。 */
    public static final class TriggerResourceRow extends DomainRow {
        public String triggerId;
        public String resourceId;
        public String revisionId;
    }
    /** meter_call_org 专用实体列。 */
    public static final class CallOrgRow extends DomainRow {
        public String callId;
        public String orgId;
        public Integer ordinal;
    }
    /** meter_call_quota 专用实体列。 */
    public static final class CallQuotaRow extends DomainRow {
        public String callId;
        public String quotaId;
    }
}
