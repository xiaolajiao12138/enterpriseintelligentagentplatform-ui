package com.shenzhenenergy.newplatform.knowledge.migration;

import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.identity.IdentityService;
import com.shenzhenenergy.newplatform.knowledge.InvestmentProjectAuthorizationClient;
import com.shenzhenenergy.newplatform.operations.ManagementAudit;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeData;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeData;
import com.shenzhenenergy.newplatform.runtime.InternalScheduleHttpClient;
import com.shenzhenenergy.newplatform.runtime.SystemAttachmentSchedules;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 供调度器凭一次性票据访问。仅接受服务端预置动作和资源绑定。
 */
@RestController
public class AttachmentAutomationController {
    private static final Logger log = LoggerFactory.getLogger(AttachmentAutomationController.class);
    private final InternalScheduleHttpClient calls;
    private final IdentityService identity;
    private final AttachmentAutomationResources resources;
    private final AttachmentMigrationService migrations;
    private final KnowledgeData knowledge;
    private final ManagementAudit audit;
    private final RuntimeData runtime;
    private final InvestmentProjectAuthorizationClient projectAuthorization;

    public AttachmentAutomationController(InternalScheduleHttpClient calls, IdentityService identity,
                                          AttachmentAutomationResources resources, AttachmentMigrationService migrations,
                                          KnowledgeData knowledge, ManagementAudit audit, RuntimeData runtime,
                                          InvestmentProjectAuthorizationClient projectAuthorization) {
        this.calls = calls;
        this.identity = identity;
        this.resources = resources;
        this.migrations = migrations;
        this.knowledge = knowledge;
        this.audit = audit;
        this.runtime = runtime;
        this.projectAuthorization = projectAuthorization;
    }

    @PostMapping(InternalScheduleHttpClient.PATH + "{scheduleId}")
    public Mono<InternalScheduleHttpClient.Outcome> execute(
            @PathVariable String scheduleId,
            @RequestHeader(value = InternalScheduleHttpClient.TRIGGER_HEADER, required = false) String triggerId,
            @RequestHeader(value = InternalScheduleHttpClient.TICKET_HEADER, required = false) String ticket) {
        calls.consume(scheduleId, triggerId, ticket);
        return Mono.fromCallable(() -> {
            var task = SystemAttachmentSchedules.find(scheduleId).orElseThrow();
            var trigger = runtime.getScheduleTrigger(triggerId);
            boolean investment = task == SystemAttachmentSchedules.INVESTMENT;
            boolean manualInvestment = investment && Boolean.TRUE.equals(trigger.data().get("manual"));
            var actor = (manualInvestment ? identity.freshActor(trigger.ownerId()) : identity.localAdministrator())
                    .withRequest(triggerId);
            var request = resources.request(actor, task);
            var report = investment ? migrations.runScheduled(actor, request, !manualInvestment, () -> manualInvestment
                    ? projectAuthorization.list(actor) : projectAuthorization.listForScheduledInvestment())
                    : migrations.runScheduled(actor, request);
            Actor source = new Actor("system:attachment-automation", "业务附件采集任务", List.of(), List.of()).withRequest(triggerId);
            report.items().stream().filter(item -> !Boolean.TRUE.equals(item.get("unchanged")))
                    .map(item -> Values.text(item, "jobId")).filter(id -> !id.isBlank()).distinct()
                    .forEach(id -> audit.success(source, "ATTACHMENT_MIGRATION_JOB_LINKED", "KNOWLEDGE_JOB", id));
            return finish(triggerId, report);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 现存来源保持其原任务状态。新处理来源对应的任务取得终态后才结束本轮。
     */
    private InternalScheduleHttpClient.Outcome finish(String triggerId, AttachmentMigrationService.Report report) throws InterruptedException {
        int unchanged = 0;
        int previousFailures = 0;
        int processed = 0;
        Set<String> jobs = new LinkedHashSet<>();
        for (var item : report.items()) {
            if (Boolean.TRUE.equals(item.get("unchanged"))) {
                unchanged++;
                if (Set.of("FAILED", "INTERRUPTED").contains(Values.text(item, "status"))) previousFailures++;
            } else {
                String jobId = Values.text(item, "jobId");
                if (!jobId.isBlank()) {
                    processed++;
                    jobs.add(jobId);
                }
            }
        }
        var failuresByKind = report.failures().stream().collect(
                Collectors.groupingBy(row -> row.get("kind"), LinkedHashMap::new, Collectors.counting()));
        log.info("附件同步采集结束 triggerId={} scanned={} jobs={} collectionFailures={} failuresByKind={}",
                triggerId, report.counts(), jobs.size(), report.failures().size(), failuresByKind);
        int succeeded = 0;
        for (String id : jobs) {
            String status;
            Map<String, Object> job;
            boolean waitingLogged = false;
            do {
                job = knowledge.findJob(id).map(RecordDocument::data).orElseGet(() -> Map.of("status", "MISSING"));
                status = Values.text(job, "status");
                if (!Set.of("QUEUED", "RUNNING").contains(status)) break;
                if (!waitingLogged) {
                    log.info("附件同步等待入库完成 triggerId={} jobId={} status={}", triggerId, id, status);
                    waitingLogged = true;
                }
                Thread.sleep(500);
            } while (true);
            if ("SUCCEEDED".equals(status)) succeeded++;
            else log.warn("附件同步入库失败 triggerId={} jobId={} status={} stage={} errorCode={}",
                    triggerId, id, status, Values.text(job, "stage"), Values.text(job, "errorCode"));
        }
        int failures = report.failures().size() + jobs.size() - succeeded;
        String summary = "本轮处理 " + processed + " 条来源，已有 " + unchanged + " 条"
                + (previousFailures == 0 ? "" : "（含历史失败或中断 " + previousFailures + " 条）")
                + "，其他跳过 " + (report.skipped().size() - unchanged) + " 条，入库任务成功 " + succeeded
                + " 个，采集或入库失败 " + failures + " 项";
        log.info("附件同步汇总 triggerId={} summary={}", triggerId, summary);
        return new InternalScheduleHttpClient.Outcome(failures == 0, summary);
    }
}
