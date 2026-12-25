package com.shenzhenenergy.newplatform.knowledge.migration;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.IdentityService;
import com.shenzhenenergy.newplatform.operations.ManagementAudit;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 平台管理入口，按所选来源采集。返回的 jobId 可在平台知识任务中查询。
 */
@RestController
@RequestMapping("/api/knowledge-attachment-migrations")
public class AttachmentMigrationController {
    private final IdentityService identity;
    private final AttachmentMigrationService migrations;
    private final AttachmentAutomationResources resources;
    private final ManagementAudit audit;

    public AttachmentMigrationController(IdentityService identity, AttachmentMigrationService migrations,
                                         AttachmentAutomationResources resources, ManagementAudit audit) {
        this.identity = identity;
        this.migrations = migrations;
        this.resources = resources;
        this.audit = audit;
    }

    @PostMapping
    public Mono<AttachmentMigrationService.Report> start(ServerWebExchange exchange,
                                                         @RequestBody AttachmentMigrationService.Request request) {
        return Mono.fromCallable(() -> {
            var actor = identity.require(exchange);
            var report = audit.record(actor, "ATTACHMENT_MIGRATION_ACCEPTED", "ATTACHMENT_MIGRATION", actor.requestId(), () -> {
                if (!actor.admin()) throw new ApiException(403, "PERMISSION_DENIED", "仅平台管理员可启动业务附件迁移");
                return migrations.run(actor, resources.withDefaults(actor, request));
            });
            // 返回回执只说明受理，索引终态仍以知识任务账本为准。
            report.items().stream().map(item -> Values.text(item, "jobId")).filter(id -> !id.isBlank()).distinct()
                    .forEach(id -> audit.success(actor, "ATTACHMENT_MIGRATION_JOB_LINKED", "KNOWLEDGE_JOB", id));
            if (!report.failures().isEmpty())
                audit.failed(actor, "ATTACHMENT_MIGRATION_COLLECTION_COMPLETED", "ATTACHMENT_MIGRATION",
                        new ApiException(502, "ATTACHMENT_MIGRATION_PARTIAL_FAILURE", "部分附件采集或受理失败"));
            return report;
        }).subscribeOn(Schedulers.boundedElastic());
    }
}
