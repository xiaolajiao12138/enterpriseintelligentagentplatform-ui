package com.shenzhenenergy.newplatform.knowledge.migration;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.shenzhenenergy.newplatform.assets.ResourceService;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.knowledge.KnowledgePolicy;
import com.shenzhenenergy.newplatform.knowledge.ProjectAuthorization;
import com.shenzhenenergy.newplatform.knowledge.migration.AttachmentMigrationService.Report;
import com.shenzhenenergy.newplatform.knowledge.migration.AttachmentMigrationService.Request;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 内置任务只用合成清单与内存回执，不访问业务源、数据库、原件或模型。
 */
public final class ScheduledAttachmentProbe {
    private static final Actor ACTOR = new Actor("scheduled", "内置任务", List.of(), List.of());
    private static int checks;

    public static void main(String[] args) {
        for (String status : List.of("INDEXED", "NO_FACTS", "FAILED", "INTERRUPTED", "QUEUED", "RUNNING")) {
            try (Fixture f = new Fixture("GLOBAL")) {
                f.ledger.saved.put(f.source, receipt(status));
                Report report = scheduled(f.service, f.request(null, false, false));
                equal(0, f.downloads, status + " 已登记版本不下载");
                equal(0, f.ledger.ingests, status + " 已登记版本不写文件或重试");
                equal(0, f.audits, status + " 已登记版本不访问向量");
                equal(status, report.items().getFirst().get("status"), "保留真实状态");
                equal(true, report.items().getFirst().get("unchanged"), "明确已登记跳过");
            }
        }
        try (Fixture f = new Fixture("GLOBAL")) {
            scheduled(f.service, f.request(null, false, false));
            scheduled(f.service, f.request(null, false, false));
            equal(1, f.downloads, "新来源首次下载，下一轮沿回执跳过");
            equal(1, f.ledger.ingests, "新来源只登记一次");
            equal(0, f.audits, "内置任务首次登记也不做修复审计");
        }
        try (Fixture f = new Fixture("GLOBAL")) {
            f.ledger.saved.put(f.source, receipt("INDEXED"));
            f.service.run(ACTOR, f.request(null, false, false));
            equal(1, f.downloads, "显式迁移仍进行源校验");
            equal(1, f.audits, "显式迁移保留向量对账");
        }
        for (String status : List.of("FAILED", "INTERRUPTED", "MISSING")) {
            try (Fixture f = new Fixture("MIMS")) {
                f.ledger.saved.put(f.source, receipt(status));
                var report = scheduled(f.service, f.request(null, true, false));
                equal("2026-11-22 09:58:00", f.mimsFrom, "增量从持久游标回看120秒");
                equal("MISSING".equals(status) ? 0 : 1, f.ledger.advances, status + " 按是否完整登记决定水位推进");
                equal("MISSING".equals(status) ? 1 : 0, report.failures().size(), status + " 区分历史失败与损坏回执");
                equal(status, report.items().getFirst().get("status"), "已有失败在回执中可见");
                equal(0, f.downloads, status + " 保持不自动重试");
            }
        }
        try (Fixture f = new Fixture("MIMS")) {
            f.ledger.saved.put(f.source, receipt("INDEXED"));
            scheduled(f.service, f.request(null, true, false));
            equal(1, f.ledger.advances, "完整成功轮推进游标");
            equal("2026-11-22 11:00:00", f.ledger.maximum, "保存本轮最大创建时间");
            equal(0, f.downloads, "重叠窗口已登记来源无下载");
        }
        try (Fixture f = new Fixture("MIMS")) {
            f.complete = false;
            scheduled(f.service, f.request(null, true, false));
            equal(0, f.ledger.advances, "未完成分页不推进游标");
        }
        try (Fixture f = new Fixture("MIMS")) {
            scheduled(f.service, f.request("2026-11-01 00:00:00", true, false));
            equal("2026-11-01 00:00:00", f.mimsFrom, "显式起点不覆盖为默认游标");
            equal(0, f.ledger.advances, "显式窗口不覆盖默认游标");
        }
        try (Fixture f = new Fixture("MIMS")) {
            scheduled(f.service, f.request(null, true, true));
            equal(0, f.ledger.advances, "限额轮不推进游标");
        }
        failureLogging();
        projectAuthorizationIsolation();
        System.out.println("SCHEDULED_ATTACHMENT_PASSED checks=" + checks);
    }

    private static void failureLogging() {
        var logger = (Logger) LoggerFactory.getLogger(AttachmentMigrationService.class);
        var logs = new ListAppender<ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        try (Fixture f = new Fixture("GLOBAL")) {
            f.ledger.targetFailure = new IllegalStateException("fixture SQL details",
                    new SQLException("fixture connection information", "42501"));
            var report = f.service.runScheduled(ACTOR.withRequest("fixture-trigger"), f.request(null, false, false));
            equal(Map.of(), report.counts(), "目标库登记失败在逐件扫描前发生");
            equal(1, report.failures().size(), "目标库登记失败保留原采集报告");
            var warning = logs.list.stream().filter(event -> event.getFormattedMessage().contains("附件同步采集失败"))
                    .findFirst().orElseThrow();
            String message = warning.getFormattedMessage();
            equal(true, message.contains("triggerId=fixture-trigger kind=GLOBAL reason=TARGET_REGISTRATION_FAILED"),
                    "告警携带触发 ID 和目标登记环节");
            equal(true, message.contains("errorType=SQLException sqlState=42501"), "告警包含底层 SQLState");
            equal(false, message.contains("fixture connection information") || message.contains("fixture SQL details"),
                    "告警不记录原始异常消息");
            equal(null, warning.getThrowableProxy(), "告警不附带异常栈");

            f.ledger.targetFailure = null;
            var denied = new ApiException(403, "PERMISSION_DENIED", "fixture endpoint");
            denied.initCause(WebClientResponseException.create(401, "Unauthorized", HttpHeaders.EMPTY,
                    "fixture response body".getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8));
            f.downloadFailure = denied;
            report = f.service.runScheduled(ACTOR.withRequest("fixture-http"), f.request(null, false, false));
            equal(1, report.failures().size(), "附件读取异常保留原采集报告");
            message = logs.list.getLast().getFormattedMessage();
            equal(true, message.contains("triggerId=fixture-http kind=GLOBAL reason=ATTACHMENT_PROCESSING_FAILED"),
                    "附件读取异常关联触发");
            equal(true, message.contains("errorCode=PERMISSION_DENIED") && message.contains("httpStatus=401"),
                    "平台错误码和实际下游 HTTP 状态分别可见");
            equal(false, message.contains("fixture endpoint") || message.contains("fixture response body"),
                    "告警不记录下游响应和地址");
        } finally {
            logger.detachAppender(logs);
            logs.stop();
        }
    }

    private static Report scheduled(AttachmentMigrationService service, Request request) {
        return service.runScheduled(ACTOR, request);
    }

    private static void projectAuthorizationIsolation() {
        var request = new Request(Set.of("PROJECT", "GLOBAL"), null, null, false, "policy", "embedding", null, null, false, false);
        try (Fixture f = new Fixture("GLOBAL")) {
            var report = f.service.runScheduled(ACTOR.withRequest("fixture-project-auth-error"), request, false, () -> {
                throw new ApiException(502, "PROJECT_AUTH_INVALID_RESPONSE", "合成项目授权失败");
            });
            equal(Map.of("GLOBAL", 1), report.counts(), "项目授权失败仍同步全局");
            equal(1, report.failures().size(), "项目授权失败只记录一次");
            equal("AUTHORIZATION", report.failures().getFirst().get("scope"), "在项目发现之前拒绝失败授权");
        }
        try (Fixture f = new Fixture("GLOBAL")) {
            var report = f.service.runScheduled(ACTOR.withRequest("fixture-project-auth-empty"), request, false,
                    () -> new ProjectAuthorization(Set.of(), Instant.now()));
            equal(Map.of("GLOBAL", 1), report.counts(), "空授权仅同步全局");
            equal(List.of(), report.failures(), "合法空授权不回退全量");
        }
    }

    private static Map<String, Object> receipt(String status) {
        return Map.of("status", status, "fileId", "file", "documentId", "document", "sourceVersion", 1L, "jobId", "job");
    }

    private static void equal(Object expected, Object actual, String label) {
        checks++;
        if (!Objects.equals(expected, actual))
            throw new AssertionError(label + " expected=" + expected + " actual=" + actual);
    }

    private static final class Fixture implements AutoCloseable {
        final String kind;
        final AttachmentSource source;
        final FakeLedger ledger = new FakeLedger();
        final AttachmentMigrationService service;
        int downloads, audits;
        RuntimeException downloadFailure;
        boolean complete = true;
        String mimsFrom;

        Fixture(String kind) {
            this.kind = kind;
            source = new AttachmentSource(kind, "", "MIMS".equals(kind) ? "金属监督" : "投资全局附件", null,
                    "", "", "source", "/synthetic", "synthetic", "synthetic.txt", "2026-11-22 11:00:00");
            var gims = new GimsAttachmentCollector(null, 100) {
                @Override
                public void global(MigrationSink sink) {
                    if (ledger.targetFailure != null) super.global(sink);
                    else deliver(sink);
                }
            };
            var mims = new MimsAttachmentCollector(null) {
                @Override
                public ScanResult scan(String from, MigrationSink sink) {
                    mimsFrom = from;
                    deliver(sink);
                    return new ScanResult(complete, source.updatedAt());
                }
            };
            var audit = new AttachmentIndexAudit(null, null) {
                @Override
                public boolean incomplete(String resourceId, String documentId, long version) {
                    audits++;
                    return false;
                }
            };
            var resources = new ResourceService(null, null, null, null, null, null, null, null) {
                @Override
                public KnowledgePolicy requireKnowledgePolicy(Actor actor, String id, KnowledgePolicy policy) {
                    return policy;
                }

                @Override
                public Map<String, Object> get(Actor actor, String id) {
                    if (Set.of("embedding", "vision").contains(id))
                        return Map.of("type", "MODEL", "status", "PUBLISHED",
                                "config", Map.of("capabilities", List.of("EMBEDDING", "VISION")));
                    var config = new HashMap<String, Object>();
                    config.put("embeddingModelId", "embedding");
                    if ("MIMS".equals(kind)) config.put("visionModelId", "vision");
                    return Map.of("id", id, "name", source.projectName(), "status", "PUBLISHED", "publishedVersion", 1L,
                            "hasUnpublishedChanges", false, "config", config);
                }
            };
            service = new AttachmentMigrationService(gims, mims, ledger, audit, resources, null, null, 100);
        }

        void deliver(MigrationSink sink) {
            sink.target(kind, "", source.projectName());
            sink.accept(source, etag -> {
                downloads++;
                if (downloadFailure != null) throw downloadFailure;
                return new MigrationDownload(new byte[]{1}, "", false);
            });
        }

        Request request(String from, boolean incremental, boolean limited) {
            return new Request(Set.of(kind), null, limited ? 1 : null, false, null, "embedding", "vision", from, incremental, false);
        }

        @Override
        public void close() {
        }
    }

    private static final class FakeLedger extends AttachmentLedger {
        final Map<AttachmentSource, Map<String, Object>> saved = new HashMap<>();
        int ingests, advances;
        String maximum;
        RuntimeException targetFailure;

        FakeLedger() {
            super(null, null, null, null, null, null);
        }

        @Override
        public String target(String kind, String key, Supplier<String> create) {
            if (targetFailure != null) throw targetFailure;
            return "kb-" + kind;
        }

        @Override
        public String cursor(String kind, String key) {
            return "2026-11-22 10:00:00";
        }

        @Override
        public void advanceCursor(String kind, String key, String maximum) {
            advances++;
            this.maximum = maximum;
        }

        @Override
        public Optional<String> conditionalEtag(String resourceId, AttachmentSource source) {
            return Optional.empty();
        }

        public Optional<Map<String, Object>> registered(Actor actor, String resourceId, AttachmentSource source) {
            return Optional.ofNullable(saved.get(source));
        }

        @Override
        public Map<String, Object> ingest(Actor actor, String resourceId, AttachmentSource source, byte[] bytes, String etag, boolean rebuild) {
            ingests++;
            var receipt = saved.computeIfAbsent(source, ignored -> receipt("INDEXED"));
            return receipt;
        }

        public Map<String, Object> ingestScheduled(Actor actor, String resourceId, AttachmentSource source, byte[] bytes, String etag) {
            return ingest(actor, resourceId, source, bytes, etag, false);
        }
    }
}
