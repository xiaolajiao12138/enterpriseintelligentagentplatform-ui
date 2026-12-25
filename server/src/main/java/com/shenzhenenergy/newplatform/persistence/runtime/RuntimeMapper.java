package com.shenzhenenergy.newplatform.persistence.runtime;

import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.AgentStateItemRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.AgentStateRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.CallOrgRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.CallQuotaRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.ChatAttachmentRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.ChatRunRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.EventRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.InteractionRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.ListQuery;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.MessageRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.NativeFileRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.NodeRunRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.NotificationRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.QuotaRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.RunAttachmentRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.RunResourceRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.RunRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.ScheduleResourceRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.ScheduleRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.ScheduleSummaryRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.ScheduleTriggerRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.SessionRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.TriggerResourceRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.UsageRow;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;
/** 固定实体 SQL 接口；不接受 kind、表名或任意 SQL。 */
@Mapper
public interface RuntimeMapper {
    /** 一次读取本人会话的运行摘要，保留已发布入口类型以隔离模型聊天。 */
    List<ChatRunRow> chatRuns(@Param("owner") String owner,@Param("session") String session);
    /** 一次读取本人会话的附件元数据；来源权限由既有文件授权继续确认。 */
    List<ChatAttachmentRow> chatAttachments(@Param("owner") String owner,@Param("session") String session);

    /**
     * 一次读取本人会话的已就绪成果和旧文件清单。
     */
    List<EventRow> chatFileEvents(@Param("owner") String owner, @Param("session") String session);
    /** 仅为缺失正文的指定运行读取回答增量，不读取思考、工具及其余事件。 */
    List<EventRow> chatDeltas(@Param("owner") String owner,@Param("session") String session,@Param("runs") List<String> runs);
    /** 读取chat_session，含墓碑用于并发及迁移。 */
    SessionRow findSession(@Param("id") String id);
    /** 查询有效chat_session记录。 */
    List<SessionRow> listSessions();
    /** 新增明确的Session实体。 */
    int insertSession(@Param("row") SessionRow row);
    /** 按原版本更新Session实体。 */
    int updateSession(@Param("row") SessionRow row,@Param("expected") long expected);
    /** 仅逻辑删除Session实体。 */
    int deleteSession(@Param("id") String id);
    /** 读取runtime_run，含墓碑用于并发及迁移。 */
    RunRow findRun(@Param("id") String id);
    /** 查询有效runtime_run记录。 */
    List<RunRow> listRuns();
    /** 新增明确的Run实体。 */
    int insertRun(@Param("row") RunRow row);
    /** 按原版本更新Run实体。 */
    int updateRun(@Param("row") RunRow row,@Param("expected") long expected);
    /** 仅逻辑删除Run实体。 */
    int deleteRun(@Param("id") String id);
    /** 读取chat_message，含墓碑用于并发及迁移。 */
    MessageRow findMessage(@Param("id") String id);
    /** 查询有效chat_message记录。 */
    List<MessageRow> listMessages();
    /** 新增明确的Message实体。 */
    int insertMessage(@Param("row") MessageRow row);
    /** 按原版本更新Message实体。 */
    int updateMessage(@Param("row") MessageRow row,@Param("expected") long expected);
    /** 仅逻辑删除Message实体。 */
    int deleteMessage(@Param("id") String id);
    /** 读取runtime_event，含墓碑用于并发及迁移。 */
    EventRow findEvent(@Param("id") String id);
    /** 查询有效runtime_event记录。 */
    List<EventRow> listEvents();
    /** 新增明确的Event实体。 */
    int insertEvent(@Param("row") EventRow row);
    /** 按原版本更新Event实体。 */
    int updateEvent(@Param("row") EventRow row,@Param("expected") long expected);
    /** 仅逻辑删除Event实体。 */
    int deleteEvent(@Param("id") String id);
    /** 读取runtime_interaction，含墓碑用于并发及迁移。 */
    InteractionRow findInteraction(@Param("id") String id);
    /** 查询有效runtime_interaction记录。 */
    List<InteractionRow> listInteractions();
    /** 新增明确的Interaction实体。 */
    int insertInteraction(@Param("row") InteractionRow row);
    /** 按原版本更新Interaction实体。 */
    int updateInteraction(@Param("row") InteractionRow row,@Param("expected") long expected);
    /** 仅逻辑删除Interaction实体。 */
    int deleteInteraction(@Param("id") String id);
    /** 读取native_agent_state，含墓碑用于并发及迁移。 */
    AgentStateRow findAgentState(@Param("id") String id);
    /** 查询有效native_agent_state记录。 */
    List<AgentStateRow> listAgentStates();
    /** 新增明确的AgentState实体。 */
    int insertAgentState(@Param("row") AgentStateRow row);
    /** 按原版本更新AgentState实体。 */
    int updateAgentState(@Param("row") AgentStateRow row,@Param("expected") long expected);
    /** 仅逻辑删除AgentState实体。 */
    int deleteAgentState(@Param("id") String id);
    /** 读取native_store_entry，含墓碑用于并发及迁移。 */
    NativeFileRow findNativeFile(@Param("id") String id);
    /** 查询有效native_store_entry记录。 */
    List<NativeFileRow> listNativeFiles();
    /** 新增明确的NativeFile实体。 */
    int insertNativeFile(@Param("row") NativeFileRow row);
    /** 按原版本更新NativeFile实体。 */
    int updateNativeFile(@Param("row") NativeFileRow row,@Param("expected") long expected);
    /** 仅逻辑删除NativeFile实体。 */
    int deleteNativeFile(@Param("id") String id);
    /** 读取auto_schedule，含墓碑用于并发及迁移。 */
    ScheduleRow findSchedule(@Param("id") String id);
    /** 查询有效auto_schedule记录。 */
    List<ScheduleRow> listSchedules();
    /** 新增明确的Schedule实体。 */
    int insertSchedule(@Param("row") ScheduleRow row);
    /** 按原版本更新Schedule实体。 */
    int updateSchedule(@Param("row") ScheduleRow row,@Param("expected") long expected);
    /** 仅逻辑删除Schedule实体。 */
    int deleteSchedule(@Param("id") String id);
    /** 读取auto_trigger，含墓碑用于并发及迁移。 */
    ScheduleTriggerRow findScheduleTrigger(@Param("id") String id);
    /** 查询有效auto_trigger记录。 */
    List<ScheduleTriggerRow> listScheduleTriggers();
    /** 新增明确的ScheduleTrigger实体。 */
    int insertScheduleTrigger(@Param("row") ScheduleTriggerRow row);
    /** 按原版本更新ScheduleTrigger实体。 */
    int updateScheduleTrigger(@Param("row") ScheduleTriggerRow row,@Param("expected") long expected);
    /** 仅逻辑删除ScheduleTrigger实体。 */
    int deleteScheduleTrigger(@Param("id") String id);
    /** 读取user_notification，含墓碑用于并发及迁移。 */
    NotificationRow findNotification(@Param("id") String id);
    /** 查询有效user_notification记录。 */
    List<NotificationRow> listNotifications();
    /** 新增明确的Notification实体。 */
    int insertNotification(@Param("row") NotificationRow row);
    /** 按原版本更新Notification实体。 */
    int updateNotification(@Param("row") NotificationRow row,@Param("expected") long expected);
    /** 仅逻辑删除Notification实体。 */
    int deleteNotification(@Param("id") String id);
    /** 读取meter_model_call，含墓碑用于并发及迁移。 */
    UsageRow findUsage(@Param("id") String id);
    /** 查询有效meter_model_call记录。 */
    List<UsageRow> listUsages();
    /** 新增明确的Usage实体。 */
    int insertUsage(@Param("row") UsageRow row);
    /** 按原版本更新Usage实体。 */
    int updateUsage(@Param("row") UsageRow row,@Param("expected") long expected);
    /** 仅逻辑删除Usage实体。 */
    int deleteUsage(@Param("id") String id);
    /** 读取meter_quota_rule，含墓碑用于并发及迁移。 */
    QuotaRow findQuota(@Param("id") String id);
    /** 查询有效meter_quota_rule记录。 */
    List<QuotaRow> listQuotas();
    /** 新增明确的Quota实体。 */
    int insertQuota(@Param("row") QuotaRow row);
    /** 按原版本更新Quota实体。 */
    int updateQuota(@Param("row") QuotaRow row,@Param("expected") long expected);
    /** 仅逻辑删除Quota实体。 */
    int deleteQuota(@Param("id") String id);
    /** 读取RunAttachment关系，按业务顺序装配。 */
    List<RunAttachmentRow> listRunAttachments(@Param("parentId") String parentId);
    /** 失效本次被移除的RunAttachment关系，保留墓碑。 */
    int clearRunAttachments(@Param("parentId") String parentId);
    /** 在父实体键锁内插入尚未出现的RunAttachment关系。 */
    int insertRunAttachment(@Param("row") RunAttachmentRow row);
    /** 在父实体事务内更新或重新激活RunAttachment关系。 */
    int updateRunAttachment(@Param("row") RunAttachmentRow row);
    /** 读取RunResource关系，按业务顺序装配。 */
    List<RunResourceRow> listRunResources(@Param("parentId") String parentId);
    /** 失效本次被移除的RunResource关系，保留墓碑。 */
    int clearRunResources(@Param("parentId") String parentId);
    /** 在父实体键锁内插入尚未出现的RunResource关系。 */
    int insertRunResource(@Param("row") RunResourceRow row);
    /** 在父实体事务内更新或重新激活RunResource关系。 */
    int updateRunResource(@Param("row") RunResourceRow row);
    /** 读取NodeRun关系，按业务顺序装配。 */
    List<NodeRunRow> listNodeRuns(@Param("parentId") String parentId);
    /** 失效本次被移除的NodeRun关系，保留墓碑。 */
    int clearNodeRuns(@Param("parentId") String parentId);
    /** 在父实体键锁内插入尚未出现的NodeRun关系。 */
    int insertNodeRun(@Param("row") NodeRunRow row);
    /** 在父实体事务内更新或重新激活NodeRun关系。 */
    int updateNodeRun(@Param("row") NodeRunRow row);
    /** 读取AgentStateItem关系，按业务顺序装配。 */
    List<AgentStateItemRow> listAgentStateItems(@Param("parentId") String parentId);
    /** 失效本次被移除的AgentStateItem关系，保留墓碑。 */
    int clearAgentStateItems(@Param("parentId") String parentId);
    /** 在父实体键锁内插入尚未出现的AgentStateItem关系。 */
    int insertAgentStateItem(@Param("row") AgentStateItemRow row);
    /** 在父实体事务内更新或重新激活AgentStateItem关系。 */
    int updateAgentStateItem(@Param("row") AgentStateItemRow row);
    /** 读取ScheduleResource关系，按业务顺序装配。 */
    List<ScheduleResourceRow> listScheduleResources(@Param("parentId") String parentId);
    /** 失效本次被移除的ScheduleResource关系，保留墓碑。 */
    int clearScheduleResources(@Param("parentId") String parentId);
    /** 在父实体键锁内插入尚未出现的ScheduleResource关系。 */
    int insertScheduleResource(@Param("row") ScheduleResourceRow row);
    /** 在父实体事务内更新或重新激活ScheduleResource关系。 */
    int updateScheduleResource(@Param("row") ScheduleResourceRow row);
    /** 读取TriggerResource关系，按业务顺序装配。 */
    List<TriggerResourceRow> listTriggerResources(@Param("parentId") String parentId);
    /** 失效本次被移除的TriggerResource关系，保留墓碑。 */
    int clearTriggerResources(@Param("parentId") String parentId);
    /** 在父实体键锁内插入尚未出现的TriggerResource关系。 */
    int insertTriggerResource(@Param("row") TriggerResourceRow row);
    /** 在父实体事务内更新或重新激活TriggerResource关系。 */
    int updateTriggerResource(@Param("row") TriggerResourceRow row);
    /** 读取CallOrg关系，按业务顺序装配。 */
    List<CallOrgRow> listCallOrgs(@Param("parentId") String parentId);
    /** 失效本次被移除的CallOrg关系，保留墓碑。 */
    int clearCallOrgs(@Param("parentId") String parentId);
    /** 在父实体键锁内插入尚未出现的CallOrg关系。 */
    int insertCallOrg(@Param("row") CallOrgRow row);
    /** 在父实体事务内更新或重新激活CallOrg关系。 */
    int updateCallOrg(@Param("row") CallOrgRow row);
    /** 读取CallQuota关系，按业务顺序装配。 */
    List<CallQuotaRow> listCallQuotas(@Param("parentId") String parentId);
    /** 失效本次被移除的CallQuota关系，保留墓碑。 */
    int clearCallQuotas(@Param("parentId") String parentId);
    /** 在父实体键锁内插入尚未出现的CallQuota关系。 */
    int insertCallQuota(@Param("row") CallQuotaRow row);
    /** 在父实体事务内更新或重新激活CallQuota关系。 */
    int updateCallQuota(@Param("row") CallQuotaRow row);
    /** SQL 条件检索 SessionsByOwner，避免整类 Java 扫描。 */
    List<SessionRow> listSessionsByOwner(@Param("owner") String owner);
    /** SQL 条件检索 RunsByOwner，避免整类 Java 扫描。 */
    List<RunRow> listRunsByOwner(@Param("owner") String owner);
    /** SQL 条件检索 RunsBySession，避免整类 Java 扫描。 */
    List<RunRow> listRunsBySession(@Param("session") String session);
    /** SQL 条件检索 NonterminalRuns，避免整类 Java 扫描。 */
    List<RunRow> listNonterminalRuns();
    /** SQL 条件检索 ReservedUsages，避免整类 Java 扫描。 */
    List<UsageRow> listReservedUsages();
    /** SQL 条件检索 MessagesBySession，避免整类 Java 扫描。 */
    List<MessageRow> listMessagesBySession(@Param("session") String session,@Param("owner") String owner);
    /** SQL 条件检索 EventsAfter，避免整类 Java 扫描。 */
    List<EventRow> listEventsAfter(@Param("run") String run,@Param("after") long after,@Param("limit") int limit);
    /** SQL 条件检索 InteractionsByRun，避免整类 Java 扫描。 */
    List<InteractionRow> listInteractionsByRun(@Param("run") String run);
    /** SQL 条件检索 ExpiredInteractions，避免整类 Java 扫描。 */
    List<InteractionRow> listExpiredInteractions(@Param("now") java.sql.Timestamp now);
    /** SQL 条件检索 AgentStatesByNamespace，避免整类 Java 扫描。 */
    List<AgentStateRow> listAgentStatesByNamespace(@Param("owner") String owner,@Param("session") String session);
    /** SQL 条件检索 AgentStatesByOwner，避免整类 Java 扫描。 */
    List<AgentStateRow> listAgentStatesByOwner(@Param("owner") String owner);
    /** SQL 条件检索 NativeFilesByNamespace，避免整类 Java 扫描。 */
    List<NativeFileRow> listNativeFilesByNamespace(@Param("hash") String hash,@Param("namespace") String namespace,@Param("limit") int limit,@Param("offset") int offset);
    /** SQL 条件检索 SchedulesByOwner，避免整类 Java 扫描。 */
    List<ScheduleRow> listSchedulesByOwner(@Param("owner") String owner);
    /** SQL 条件检索 SchedulesForTick，避免整类 Java 扫描。 */
    List<ScheduleRow> listSchedulesForTick(@Param("now") java.sql.Timestamp now);
    /** SQL 条件检索 TriggersBySchedule，避免整类 Java 扫描。 */
    List<ScheduleTriggerRow> listTriggersBySchedule(@Param("schedule") String schedule);
    /** SQL 条件检索 ActiveTriggers，避免整类 Java 扫描。 */
    List<ScheduleTriggerRow> listActiveTriggers();
    /** SQL 条件检索 NotificationsByOwner，避免整类 Java 扫描。 */
    List<NotificationRow> listNotificationsByOwner(@Param("owner") String owner);
    /** SQL 条件检索 UsagesByOwner，避免整类 Java 扫描。 */
    List<UsageRow> listUsagesByOwner(@Param("owner") String owner);
    /** 按会话及稳定请求键查询唯一 Run，包含终态。 */
    RunRow findRunByClientRequest(@Param("session") String session,@Param("request") String request);
    /** 按调用主体、模型、能力和时间分页读取账本。 */
    List<UsageRow> queryUsages(@Param("owner") String owner,@Param("model") String model,@Param("capability") String capability,@Param("from") java.sql.Timestamp from,@Param("to") java.sql.Timestamp to,@Param("limit") int limit,@Param("offset") int offset);
    /** 使用当前配额范围及 UTC 周期聚合调用，活跃并发跨周期计算。 */
    java.util.Map<String,Object> aggregateQuota(@Param("principal") String principal,@Param("orgs") List<String> orgs,@Param("subtree") boolean subtree,@Param("model") String model,@Param("capability") String capability,@Param("from") java.sql.Timestamp from,@Param("to") java.sql.Timestamp to);
    /** 检查有效运行对附件的引用，避免全量Run扫描。 */
    boolean hasFileAttachment(@Param("fileId") String fileId);
    /** 按主体当前组织及祖先匹配配额，模型和能力条件均在SQL执行。 */
    List<QuotaRow> listApplicableQuotas(@Param("principal") String principal,@Param("orgs") List<String> orgs,@Param("model") String model,@Param("capability") String capability,@Param("enabledOnly") boolean enabledOnly);
    /** 按会话、主体、时间及稳定ID分页查询运行。 */
    List<RunRow> queryRuns(@Param("owner") String owner,@Param("session") String session,@Param("from") java.sql.Timestamp from,@Param("to") java.sql.Timestamp to,@Param("limit") int limit,@Param("offset") int offset);
    /** 按会话和时间/ID游标读取消息。 */
    List<MessageRow> queryMessages(@Param("owner") String owner,@Param("session") String session,@Param("before") java.sql.Timestamp before,@Param("beforeId") String beforeId,@Param("limit") int limit);
    /** 恢复等待任务的单会话占位，启动时不重放执行。 */
    List<RunRow> listWaitingRuns();
    /** 按当前用户和稳定时间/ID游标分页读取会话。 */
    List<SessionRow> querySessions(@Param("owner") String owner,@Param("before") java.sql.Timestamp before,@Param("beforeId") String beforeId,@Param("limit") int limit);
    /** 按最近实际入口及真实活动时间分页查询会话。 */
    List<SessionRow> pageSessions(ListQuery query);
    /** 统计同条件会话。 */
    long countSessions(ListQuery query);
    /** 按本人、会话、资源及状态分页查询运行。 */
    List<RunRow> pageRuns(ListQuery query);
    /** 统计同条件运行。 */
    long countRuns(ListQuery query);
    /** 按本人和文本分页查询计划。 */
    List<ScheduleRow> pageSchedules(ListQuery query);
    /** 统计同条件计划。 */
    long countSchedules(ListQuery query);
    /** 按列表相同主体及文本条件聚合计划数、启停数和今日触发终态。 */
    ScheduleSummaryRow scheduleSummary(ListQuery query);
    /** 按计划及文本分页查询触发记录。 */
    List<ScheduleTriggerRow> pageTriggers(ListQuery query);
    /** 统计同条件触发记录。 */
    long countTriggers(ListQuery query);
    /** 按收件人及文本分页查询通知。 */
    List<NotificationRow> pageNotifications(ListQuery query);
    /** 统计同条件通知。 */
    long countNotifications(ListQuery query);
    /** 按可见主体及文本分页查询账本。 */
    List<UsageRow> pageUsages(ListQuery query);
    /** 统计同条件账本。 */
    long countUsages(ListQuery query);
    /** 在适用主体和组织范围内分页查询配额。 */
    List<QuotaRow> pageQuotas(ListQuery query);
    /** 统计同条件配额。 */
    long countQuotas(ListQuery query);
}
