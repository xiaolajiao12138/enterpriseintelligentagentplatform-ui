package com.shenzhenenergy.newplatform.knowledge.migration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.knowledge.FileService;
import com.shenzhenenergy.newplatform.knowledge.KnowledgeService;
import com.shenzhenenergy.newplatform.knowledge.KnowledgeTypes;
import com.shenzhenenergy.newplatform.knowledge.storage.MaterializedFile;
import com.shenzhenenergy.newplatform.knowledge.storage.StorageReference;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeData;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeMapper;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.DocumentRow;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.DocumentVersionRow;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.GenerationRow;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.JobRow;
import com.shenzhenenergy.newplatform.persistence.knowledge.migration.AttachmentMapper;
import com.shenzhenenergy.newplatform.persistence.knowledge.migration.AttachmentRows.Original;
import com.shenzhenenergy.newplatform.persistence.knowledge.migration.AttachmentRows.Source;
import com.shenzhenenergy.newplatform.persistence.knowledge.migration.AttachmentRows.Version;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import com.shenzhenenergy.newplatform.persistence.shared.TransactionMapper;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 真实Ledger及KnowledgeData投影的合成内存探针，不连接数据库、业务上游、文件后端或模型。
 */
public final class AttachmentLedgerProbe {
    private static final Actor ACTOR = new Actor("migration", "迁移", List.of(), List.of());
    private static int checks;

    public static void main(String[] args) {
        try (Fixture f = new Fixture()) {
            targets(f);
            projectVersions(f);
            globalAssociations(f);
            recoveryAndRetry(f);
        }
        scheduledVersions();
        globalUrlRotation();
        System.out.println("ATTACHMENT_LEDGER_PASSED checks=" + checks);
    }

    private static void globalUrlRotation() {
        try (Fixture f = new Fixture()) {
            var source = withMarker(global("POLICY_DOCUMENT", "/rule?signature=old", "stable"), "2026-11-22\nversion:7");
            var first = f.ingest("rotated", source, "same", "old-url-etag");
            f.service.complete(String.valueOf(first.get("documentId")));
            int fileCalls = f.files.calls;
            int jobs = f.service.jobs.size();
            var rotated = withPath(source, "/rule?signature=new");
            var known = f.ledger.registered(ACTOR, "rotated", rotated);
            equal(true, known.isPresent(), "稳定GLOBAL ID和版本未变时URL轮换仍视为已登记");
            var receipt = known.orElseThrow();
            equal(first.get("fileId"), receipt.get("fileId"), "URL轮换沿用原件");
            equal(first.get("documentId"), receipt.get("documentId"), "URL轮换沿用文档");
            equal(first.get("sourceVersion"), receipt.get("sourceVersion"), "URL轮换不增加文档版本");
            equal(first.get("jobId"), receipt.get("jobId"), "URL轮换沿用任务");
            equal("INDEXED", receipt.get("status"), "URL轮换保留真实状态");
            equal(2, f.versions.size(), "URL轮换仅追加来源属性修订");
            equal(source.sourcePath(), f.versions.getFirst().sourcePath, "旧URL留在历史修订");
            equal("old-url-etag", f.versions.getFirst().etag, "旧ETag留在历史修订");
            equal(rotated.sourcePath(), f.versions.getLast().sourcePath, "当前来源保存新URL");
            equal("POLICY_DOCUMENT", f.versions.getLast().category, "来源修订保留当前类别");
            equal("", f.versions.getLast().etag, "新URL不得继承旧ETag");
            equal(rotated.sourcePath(), f.ledger.sources("rotated", String.valueOf(first.get("documentId")), 1)
                    .getFirst().get("sourcePath"), "索引引用返回当前来源URL");
            int writes = f.writes;
            f.ledger.registered(ACTOR, "rotated", rotated).orElseThrow();
            equal(writes, f.writes, "相同新URL重复运行无写入");
            equal(Optional.empty(), f.ledger.conditionalEtag("rotated", rotated), "显式迁移也不能向新URL发送旧ETag");
            equal(fileCalls, f.files.calls, "轮换与重复运行不读写原件");
            equal(jobs, f.service.jobs.size(), "轮换与重复运行不创建索引任务");
            equal(1, f.service.versions.size(), "轮换与重复运行不追加文档版本");
            equal(Optional.empty(), f.ledger.registered(ACTOR, "rotated",
                            withMarker(withPath(rotated, "/rule?signature=third"), "2026-11-22\nversion:8")),
                    "URL轮换伴随明确升版仍须核实正文");
        }
        for (String status : List.of("FAILED", "INTERRUPTED", "QUEUED", "RUNNING")) {
            try (Fixture f = new Fixture()) {
                var source = withMarker(global("ANALYSIS_MATERIAL", "/old", "stable"), "2026-11-22\nversion:1");
                var first = f.ingest("rotated", source, "same", "old-etag");
                f.service.docs.get(first.get("documentId")).documentStatus = status;
                int fileCalls = f.files.calls;
                var receipt = f.ledger.registered(ACTOR, "rotated", withPath(source, "/new")).orElseThrow();
                equal(status, receipt.get("status"), "URL轮换不改变 " + status);
                equal(first.get("jobId"), receipt.get("jobId"), "URL轮换不重试 " + status);
                equal(fileCalls, f.files.calls, "URL轮换不操作已有原件 " + status);
                equal(1, f.service.jobs.size(), "URL轮换无新任务 " + status);
            }
        }
        try (Fixture f = new Fixture()) {
            var noId = withMarker(global("POLICY_DOCUMENT", "/no-id-old", ""), "2026-11-22\nversion:1");
            f.ingest("url-identity", noId, "same", "old-etag");
            equal(Optional.empty(), f.ledger.registered(ACTOR, "url-identity", withPath(noId, "/no-id-new")),
                    "缺稳定ID时完整URL仍是来源身份");
            var noVersion = global("POLICY_DOCUMENT", "/old", "stable");
            f.ingest("url-identity", noVersion, "same", "old-etag");
            equal(Optional.empty(), f.ledger.registered(ACTOR, "url-identity", withPath(noVersion, "/new")),
                    "无明确业务版本且路径变化仍须核实正文");
        }
    }

    private static void scheduledVersions() {
        try (Fixture f = new Fixture()) {
            var source = global("POLICY_DOCUMENT", "/rule", "rule");
            var original = f.ingest("scheduled", source, "same", "v1");
            int writes = f.writes;
            int fileCalls = f.files.calls;
            int jobs = f.service.jobs.size();
            String documentId = String.valueOf(original.get("documentId"));
            for (String status : List.of("QUEUED", "RUNNING", "FAILED", "INTERRUPTED", "NO_FACTS", "INDEXED")) {
                f.service.docs.get(documentId).documentStatus = status;
                var receipt = f.ledger.registered(ACTOR, "scheduled", source).orElseThrow();
                equal(status, receipt.get("status"), "严格回执保留 " + status);
                equal(original.get("jobId"), receipt.get("jobId"), "严格回执沿原任务");
            }
            equal(writes, f.writes, "已登记版本零台账写入");
            equal(fileCalls, f.files.calls, "已登记版本不读写或探测文件");
            equal(jobs, f.service.jobs.size(), "已登记失败与运行中版本均不创建任务");
            f.files.missing.add(String.valueOf(original.get("fileId")));
            equal(true, f.ledger.registered(ACTOR, "scheduled", source).isPresent(), "原件缺失也不触发自动修复");

            var marked = withMarker(source, source.updatedAt() + "\nversion:1");
            equal(original.get("jobId"), f.ledger.registered(ACTOR, "scheduled", marked).orElseThrow().get("jobId"),
                    "旧纯时间GLOBAL回执补标记时沿原任务");
            equal(writes + 1, f.writes, "旧GLOBAL仅一次元数据补记");
            f.ledger.registered(ACTOR, "scheduled", marked).orElseThrow();
            equal(writes + 1, f.writes, "复合标记后重复执行不再写入");
            equal(1, f.versions.size(), "标记升级不追加来源版本");
            equal(fileCalls, f.files.calls, "标记升级不操作原件");
            equal(jobs, f.service.jobs.size(), "标记升级不创建索引任务");
            equal(Optional.empty(), f.ledger.registered(ACTOR, "scheduled", withMarker(source, source.updatedAt() + "\nversion:2")),
                    "同时间升业务版本须重新确认正文");
            equal(true, f.ledger.registered(ACTOR, "scheduled", withMarker(source, "")).isPresent(),
                    "上游未给可靠标记不能当作内容变更");
            equal(true, f.ledger.registered(ACTOR, "scheduled", source).isPresent(),
                    "上游暂缺业务版本但时间相同不重新处理");

            f.ledger.withdraw(ACTOR, "scheduled", source);
            int withdrawnWrites = f.writes;
            f.ledger.withdraw(ACTOR, "scheduled", source);
            equal(withdrawnWrites, f.writes, "重复撤回不写入");
            f.ledger.registered(ACTOR, "scheduled", marked).orElseThrow();
            equal(withdrawnWrites + 1, f.writes, "明确重现只恢复来源关联");
            equal(fileCalls, f.files.calls, "恢复来源不操作原件");
            equal(jobs, f.service.jobs.size(), "恢复来源不重试任务");

            f.service.docs.remove(documentId);
            equal("MISSING", f.ledger.registered(ACTOR, "scheduled", marked).orElseThrow().get("status"),
                    "只有来源回执但目标文档缺失须报告MISSING");
        }
        try (Fixture f = new Fixture()) {
            var source = global("POLICY_DOCUMENT", "/rule", "rule");
            f.files.failAfterWrite = true;
            fails("SIMULATED_CRASH", () -> f.ingest("file-only", source, "same", "v1"));
            equal(1, f.files.entries.size(), "中断场景确有文件");
            equal(Optional.empty(), f.ledger.registered(ACTOR, "file-only", source), "仅文件存在不等于来源已登记");
            var first = f.ledger.ingestScheduled(ACTOR, "file-only", source, "same".getBytes(StandardCharsets.UTF_8), "v1");
            f.service.docs.get(first.get("documentId")).documentStatus = "FAILED";
            int jobs = f.service.jobs.size();
            var another = global("ANALYSIS_MATERIAL", "/other-rule", "another");
            var linked = f.ledger.ingestScheduled(ACTOR, "file-only", another, "same".getBytes(StandardCharsets.UTF_8), "v2");
            equal(first.get("fileId"), linked.get("fileId"), "新来源同内容复用原件");
            equal(first.get("documentId"), linked.get("documentId"), "全局新来源同内容共文档");
            equal("FAILED", linked.get("status"), "关联已失败文档也保留真实状态");
            equal(jobs, f.service.jobs.size(), "新来源同内容不重试旧失败任务");
            var changed = f.ledger.ingestScheduled(ACTOR, "file-only", withMarker(source, "2026-11-23"),
                    "new bytes".getBytes(StandardCharsets.UTF_8), "v3");
            truth(!first.get("documentId").equals(changed.get("documentId")), "真实换件产生新全局文档");
        }
        try (Fixture f = new Fixture()) {
            var source = project(0, "项目.pdf");
            var first = f.ledger.ingestScheduled(ACTOR, "project", source, "one".getBytes(StandardCharsets.UTF_8), "");
            equal(true, f.ledger.registered(ACTOR, "project", project(0, "改名.pdf")).isPresent(),
                    "同版本展示名变化不重新下载");
            equal(Optional.empty(), f.ledger.registered(ACTOR, "project", withMarker(source, "2026-11-23")),
                    "项目节点明确更新时间变化须取件");
            var changed = f.ledger.ingestScheduled(ACTOR, "project", withMarker(source, "2026-11-23"),
                    "two".getBytes(StandardCharsets.UTF_8), "");
            equal(first.get("documentId"), changed.get("documentId"), "项目真实变更复用文档");
            equal(2L, changed.get("sourceVersion"), "项目真实变更增加来源版本");
        }
    }

    private static AttachmentSource withMarker(AttachmentSource source, String marker) {
        return new AttachmentSource(source.kind(), source.projectId(), source.projectName(), source.stageCode(),
                source.stageName(), source.nodeName(), source.externalId(), source.sourcePath(), source.category(), source.fileName(), marker);
    }

    private static AttachmentSource withPath(AttachmentSource source, String path) {
        return new AttachmentSource(source.kind(), source.projectId(), source.projectName(), source.stageCode(),
                source.stageName(), source.nodeName(), source.externalId(), path, source.category(), source.fileName(), source.updatedAt());
    }

    private static void targets(Fixture f) {
        equal("kb-a", f.ledger.target("PROJECT", "A", () -> "kb-a"), "首次目标登记");
        equal("kb-a", f.ledger.target("PROJECT", "A", () -> {
            throw new AssertionError("重复建库");
        }), "目标重跑复用");
        equal("", f.ledger.cursor("PROJECT", "A"), "新目标无游标");
        f.ledger.advanceCursor("PROJECT", "A", "2026-11-22 12:00:00");
        f.ledger.advanceCursor("PROJECT", "A", "2026-11-22 11:59:00");
        equal("2026-11-22 12:00:00", f.ledger.cursor("PROJECT", "A"), "游标单调不回退");
        fails("ATTACHMENT_TARGET_MISSING", () -> f.ledger.advanceCursor("MIMS", "missing", "2026-11-22 12:00:00"));
    }

    private static void projectVersions(Fixture f) {
        var source = project(1, "会议.pdf");
        var initial = f.ingest("project-a", source, "same", "");
        equal(initial, f.ingest("project-a", source, "same", ""), "同来源重跑复用文件文档版本任务");
        var stage = f.ingest("project-a", project(3, "会议.txt"), "same", "");
        equal(initial.get("fileId"), stage.get("fileId"), "项目跨阶段同内容复用原件");
        truth(!initial.get("documentId").equals(stage.get("documentId")), "跨阶段独立文档");
        equal("会议.txt", f.service.names.get(stage.get("documentId")), "文档名称取各自来源");
        var other = f.ingest("project-b", source, "same", "");
        truth(!initial.get("fileId").equals(other.get("fileId")), "不同知识库各自原件");
        f.service.complete(String.valueOf(initial.get("documentId")));
        var changed = f.ingest("project-a", source, "new content", "");
        equal(initial.get("documentId"), changed.get("documentId"), "项目换版沿用文档");
        equal(2L, changed.get("sourceVersion"), "项目内容变更增加文档版本");
        var history = f.ledger.sources("project-a", String.valueOf(initial.get("documentId")), 1);
        equal(1, history.size(), "旧索引可读取冻结来源");
        equal(initial.get("fileId"), history.getFirst().get("fileId"), "历史来源保留旧原件");
        equal(1, history.getFirst().get("stageCode"), "历史来源保留阶段");
        equal("海外项目", history.getFirst().get("projectName"), "来源返回完整项目名称");
        truth(!f.ledger.retiredGlobal("project-a", String.valueOf(initial.get("documentId")), 1), "项目历史不误判全局撤回");
    }

    private static void globalAssociations(Fixture f) {
        var policy = global("POLICY_DOCUMENT", "/file?q=1&name=%E4%B8%AD", "one");
        var analysis = global("ANALYSIS_MATERIAL", "/file?q=1&name=%E4%B8%AD", "one");
        var first = f.ingest("global", policy, "shared", "\"one\"");
        var second = f.ingest("global", analysis, "shared", "\"two\"");
        equal(first.get("documentId"), second.get("documentId"), "跨类别同正文共索引");
        equal(2, f.ledger.sources("global", String.valueOf(first.get("documentId")), 1).size(), "相同来源ID跨类别都保留");
        var changed = f.ingest("global", policy, "replacement", "\"three\"");
        truth(!first.get("documentId").equals(changed.get("documentId")), "全局换件只迁移单来源");
        var remaining = f.ledger.sources("global", String.valueOf(first.get("documentId")), 1);
        equal(1, remaining.size(), "旧内容保留其他类别来源");
        equal("ANALYSIS_MATERIAL", remaining.getFirst().get("category"), "未换件类别可继续引用");
        f.ledger.withdraw(ACTOR, "global", analysis);
        equal(0, f.ledger.sources("global", String.valueOf(first.get("documentId")), 1).size(), "最后来源撤回后无活动来源");
        truth(f.ledger.retiredGlobal("global", String.valueOf(first.get("documentId")), 1), "旧全局向量标为不可返回");
        truth(!f.ledger.retiredGlobal("global", "ordinary-document", 1), "无迁移映射的普通文档不被误过滤");
        equal(first.get("documentId"), f.ingest("global", analysis, "shared", "\"two\"").get("documentId"), "明确再次发现时复用原全局文档");
        truth(!f.ledger.retiredGlobal("global", String.valueOf(first.get("documentId")), 1), "来源恢复后重新可引用");
        String manuallyChanged = String.valueOf(first.get("documentId"));
        f.service.complete(manuallyChanged);
        f.support.locked("manual-replacement", () -> f.service.persistPreparedDocument(ACTOR, "global",
                new KnowledgeService.PreparedDocument("manual-file", ACTOR.userId(), "人工替换.pdf"), manuallyChanged));
        var repaired = f.ingest("global", global("ANALYSIS_MATERIAL", "/another", "new-source"), "shared", "fresh");
        truth(!first.get("documentId").equals(repaired.get("documentId")), "人工换件后另建正确内容的全局文档");
        equal(first.get("fileId"), repaired.get("fileId"), "修复canonical仍复用原内容文件");
        equal("manual-file", f.service.data.getDocument(manuallyChanged).data().get("fileId"), "不覆盖人工替换内容");
        equal("ANALYSIS_MATERIAL", f.ledger.sources("global", manuallyChanged, 1).getFirst().get("category"), "不连带切走其他来源关联");
    }

    private static void recoveryAndRetry(Fixture f) {
        var source = global("INSTITUTIONAL_DOCUMENT", "/rules?version=1", "rule");
        f.files.failAfterWrite = true;
        fails("SIMULATED_CRASH", () -> f.ingest("recover", source, "original", "v1"));
        int filesAfterCrash = f.files.entries.size();
        var original = f.ingest("recover", source, "original", "v1");
        equal(filesAfterCrash, f.files.entries.size(), "原件写完中断后复用预留ID");
        equal(Optional.empty(), f.ledger.conditionalEtag("recover", source), "排队中不返回完成ETag");
        f.service.complete(String.valueOf(original.get("documentId")));
        equal(Optional.of("v1"), f.ledger.conditionalEtag("recover", source), "原件索引均成功才复用ETag");
        equal(Optional.empty(), f.ledger.conditionalEtag("recover", global("INSTITUTIONAL_DOCUMENT", "/rules?version=2", "rule")), "URL改变不得复用旧ETag");
        var follow = f.ledger.resume(ACTOR, "recover", source, false);
        equal(original.get("jobId"), follow.get("jobId"), "304继续跟踪原任务");
        var renamed = new AttachmentSource(source.kind(), source.projectId(), source.projectName(), source.stageCode(),
                source.stageName(), source.nodeName(), source.externalId(), source.sourcePath(), source.category(), "更新名称.pdf", "2026-11-23");
        var metadataOnly = f.ledger.resume(ACTOR, "recover", renamed, false);
        equal(original.get("jobId"), metadataOnly.get("jobId"), "304属性更新不重新索引");
        equal(1L, metadataOnly.get("sourceVersion"), "304属性更新不增长文档版本");
        var freshMetadata = f.ledger.sources("recover", String.valueOf(original.get("documentId")), 1);
        equal(1, freshMetadata.size(), "同文档版本属性修订不重复展示来源");
        equal("更新名称.pdf", freshMetadata.getFirst().get("fileName"), "304更新文件名");
        equal("2026-11-23", freshMetadata.getFirst().get("updatedAt"), "304更新上游时间");
        f.files.missing.add(String.valueOf(original.get("fileId")));
        equal(Optional.empty(), f.ledger.conditionalEtag("recover", source), "原件缺失禁用条件请求");
        fails("NOT_FOUND", () -> f.ledger.resume(ACTOR, "recover", source, false));
        equal(original.get("fileId"), f.ingest("recover", source, "original", "v1").get("fileId"), "缺原件补写沿用ID");
        var rebuilt = f.ledger.resume(ACTOR, "recover", source, true);
        equal(1L, rebuilt.get("sourceVersion"), "显式重建不增加来源版本");
        truth(!original.get("jobId").equals(rebuilt.get("jobId")), "显式重建生成新索引任务");
        equal(rebuilt.get("jobId"), f.ledger.resume(ACTOR, "recover", source, true).get("jobId"), "处理中再次重建复用原任务");
        f.service.docs.get(rebuilt.get("documentId")).documentStatus = "INTERRUPTED";
        var retried = f.ingest("recover", source, "original", "v1");
        equal(1L, retried.get("sourceVersion"), "中断重试不追加来源版本");
        truth(!rebuilt.get("jobId").equals(retried.get("jobId")), "中断后重试原文档");
        equal(retried.get("jobId"), f.ledger.sources("recover", String.valueOf(retried.get("documentId")), 1).getFirst().get("jobId"), "来源回执与重试任务同步");
    }

    private static AttachmentSource project(int stage, String name) {
        return new AttachmentSource("PROJECT", "A", "海外项目", stage, "阶段" + stage, "完整节点", "", "/same", "", name, "2026-11-22");
    }

    private static AttachmentSource global(String category, String path, String id) {
        return new AttachmentSource("GLOBAL", "", "", null, "", "", id, path, category, "规则.pdf", "2026-11-22");
    }

    private static void truth(boolean condition, String label) {
        checks++;
        if (!condition) throw new AssertionError(label);
    }

    private static void equal(Object expected, Object actual, String label) {
        checks++;
        if (!Objects.equals(expected, actual))
            throw new AssertionError(label + " expected=" + expected + " actual=" + actual);
    }

    private static void fails(String code, Runnable action) {
        try {
            action.run();
            throw new AssertionError("应失败：" + code);
        } catch (ApiException error) {
            equal(code, error.code(), "错误码");
        }
    }

    private static final class Fixture implements AutoCloseable {
        final Map<String, Source> sources = new HashMap<>();
        final List<Version> versions = new ArrayList<>();
        final Map<String, Original> originals = new HashMap<>();
        final Map<String, String> targets = new HashMap<>(), cursors = new HashMap<>();
        final PersistenceSupport support;
        final FakeFiles files = new FakeFiles();
        final FakeKnowledge service;
        final AttachmentLedger ledger;
        int writes;

        Fixture() {
            var locks = (TransactionMapper) Proxy.newProxyInstance(TransactionMapper.class.getClassLoader(), new Class<?>[]{TransactionMapper.class}, (p, m, a) -> null);
            support = new PersistenceSupport(new ObjectMapper(), locks, new TransactionTemplate(new NoopTransactions()));
            service = new FakeKnowledge(support);
            var mapper = (AttachmentMapper) Proxy.newProxyInstance(AttachmentMapper.class.getClassLoader(), new Class<?>[]{AttachmentMapper.class}, (p, m, a) -> {
                if (m.getName().startsWith("insert") || m.getName().startsWith("update") || m.getName().equals("advanceCursor")
                        || m.getName().equals("originalDocument")) writes++;
                return switch (m.getName()) {
                case "target" -> targets.get(a[0] + ":" + a[1]);
                case "insertTarget" -> {
                    targets.put(a[0] + ":" + a[1], (String) a[2]);
                    yield 1;
                }
                case "cursor" -> cursors.get(a[0] + ":" + a[1]);
                case "advanceCursor" -> {
                    cursors.merge(a[0] + ":" + a[1], (String) a[2], (x, y) -> x.compareTo(y) > 0 ? x : y);
                    yield 1;
                }
                case "original" -> originals.get(a[0] + ":" + a[1] + ":" + a[2]);
                case "insertOriginal" -> {
                    Original r = (Original) a[0];
                    originals.put(r.resourceId + ":" + r.sha256 + ":" + r.sizeBytes, r);
                    yield 1;
                }
                case "originalDocument" -> {
                    originals.values().stream().filter(r -> r.id.equals(a[0])).forEach(r -> r.documentId = (String) a[1]);
                    yield 1;
                }
                case "source" -> sources.get(a[0] + ":" + a[1]);
                case "insertSource", "updateSource" -> {
                    Source r = (Source) a[0];
                    sources.put(r.resourceId + ":" + r.sourceKey, r);
                    yield 1;
                }
                case "current" ->
                        versions.stream().filter(v -> v.sourceId.equals(a[0]) && sources.values().stream().anyMatch(s -> s.id.equals(v.sourceId) && s.currentRevision == v.revision)).findFirst().orElse(null);
                case "insertVersion" -> {
                    truth(TransactionSynchronizationManager.isActualTransactionActive(), "来源版本在事务内登记");
                    versions.add((Version) a[0]);
                    yield 1;
                }
                case "updateEtag" -> {
                    versions.stream().filter(v -> v.sourceId.equals(a[0]) && v.revision == (long) a[1]).forEach(v -> v.etag = (String) a[2]);
                    yield 1;
                }
                    case "updateMarker" -> {
                        versions.stream().filter(v -> v.sourceId.equals(a[0]) && v.revision == (long) a[1]).forEach(v -> v.updatedAt = (String) a[2]);
                        yield 1;
                    }
                case "updateJob" -> {
                    versions.stream().filter(v -> matches(v, a)).forEach(v -> v.jobId = (String) a[3]);
                    yield 1;
                }
                case "sources" -> selected(a);
                case "retiredGlobal" ->
                        versions.stream().anyMatch(v -> matches(v, a) && v.kind.equals("GLOBAL")) && selected(a).stream().noneMatch(v -> v.kind.equals("GLOBAL"));
                default -> throw new UnsupportedOperationException(m.getName());
                };
            });
            var access = new AccessService(null, null, null, null) {
                @Override
                public void require(Actor actor, String resourceId, String action) {
                }
            };
            ledger = new AttachmentLedger(mapper, support, files, service, service.data, access);
        }

        private List<Version> selected(Object[] a) {
            return versions.stream().filter(v -> matches(v, a)).filter(v -> !v.kind.equals("GLOBAL") || sources.values().stream().anyMatch(s -> s.id.equals(v.sourceId) && s.active && s.currentRevision == v.revision))
                    .filter(v -> versions.stream().noneMatch(n -> n.sourceId.equals(v.sourceId) && n.documentId.equals(v.documentId) && n.sourceVersion == v.sourceVersion && n.revision > v.revision)).toList();
        }

        private boolean matches(Version v, Object[] a) {
            return v.resourceId.equals(a[0]) && v.documentId.equals(a[1]) && v.sourceVersion == (long) a[2];
        }

        Map<String, Object> ingest(String resource, AttachmentSource source, String bytes, String etag) {
            return ledger.ingest(ACTOR, resource, source, bytes.getBytes(StandardCharsets.UTF_8), etag);
        }

        @Override
        public void close() {
            service.close();
        }
    }

    private static final class FakeFiles extends FileService {
        final Map<String, KnowledgeTypes.FileEntry> entries = new HashMap<>();
        final List<String> missing = new ArrayList<>();
        boolean failAfterWrite;
        int calls;

        FakeFiles() {
            super(null, null, null, ".", 100000, null, null, null);
        }

        @Override
        public Map<String, Object> persistMigration(Actor actor, String id, String name, byte[] bytes) {
            calls++;
            entries.putIfAbsent(id, new KnowledgeTypes.FileEntry(id, name, bytes.length, "application/pdf", "fixture", actor.userId(), "", "MIGRATION", "", StorageReference.database(id)));
            missing.remove(id);
            if (failAfterWrite) {
                failAfterWrite = false;
                throw new ApiException(500, "SIMULATED_CRASH", "上传后中断");
            }
            return Map.of("id", id);
        }

        @Override
        public KnowledgeTypes.FileEntry entry(String id) {
            calls++;
            return entries.get(id);
        }

        @Override
        public MaterializedFile openSource(String id) {
            calls++;
            if (missing.contains(id) || !entries.containsKey(id)) throw new ApiException(404, "NOT_FOUND", "原件缺失");
            return new MaterializedFile(Path.of("synthetic-file"), false);
        }
    }

    private static final class FakeKnowledge extends KnowledgeService {
        final Map<String, DocumentRow> docs = new HashMap<>();
        final Map<String, DocumentVersionRow> versions = new HashMap<>();
        final Map<String, JobRow> jobs = new HashMap<>();
        final Map<String, GenerationRow> generations = new HashMap<>();
        final Map<Object, String> names = new HashMap<>();
        final KnowledgeData data;
        final PersistenceSupport support;

        FakeKnowledge(PersistenceSupport support) {
            super(support, null, null, null, null, null, null, null, null, null, 1, 1, null, null);
            this.support = support;
            var mapper = (KnowledgeMapper) Proxy.newProxyInstance(KnowledgeMapper.class.getClassLoader(), new Class<?>[]{KnowledgeMapper.class}, (p, m, a) -> switch (m.getName()) {
                case "findDocument" -> docs.get(a[0]);
                case "findDocumentVersionByNumber" -> versions.get(a[0] + ":" + a[1]);
                case "findJob" -> jobs.get(a[0]);
                case "findGeneration" -> generations.get(a[0]);
                default -> throw new UnsupportedOperationException(m.getName());
            });
            data = new KnowledgeData(mapper, support, null);
        }

        @Override
        public Map<String, Object> persistPreparedDocument(Actor actor, String resourceId, PreparedDocument file, String documentId) {
            truth(TransactionSynchronizationManager.isActualTransactionActive(), "知识登记在来源事务内");
            String id = documentId == null ? Values.id() : documentId;
            var previous = docs.get(id);
            var doc = new DocumentRow();
            doc.id = id;
            support.initialize(doc);
            doc.knowledgeResourceId = resourceId;
            doc.ownerPrincipalId = actor.userId();
            doc.sourceVersion = previous == null ? 1 : previous.sourceVersion + 1;
            doc.documentStatus = "QUEUED";
            doc.name = file.fileName();
            doc.latestJobId = Values.id();
            docs.put(id, doc);
            names.put(id, file.fileName());
            var version = new DocumentVersionRow();
            version.id = id + ":" + doc.sourceVersion;
            support.initialize(version);
            version.documentId = id;
            version.knowledgeResourceId = resourceId;
            version.sourceVersion = doc.sourceVersion;
            version.fileId = file.fileId();
            versions.put(version.id, version);
            job(doc);
            return data.getDocument(id).data();
        }

        @Override
        public Map<String, Object> retryDocument(Actor actor, String resourceId, String id) {
            truth(TransactionSynchronizationManager.isActualTransactionActive(), "重试与来源回执同事务");
            var doc = docs.get(id);
            doc.latestJobId = Values.id();
            doc.documentStatus = "QUEUED";
            job(doc);
            return Map.of("id", doc.latestJobId);
        }

        void job(DocumentRow doc) {
            var job = new JobRow();
            job.id = doc.latestJobId;
            support.initialize(job);
            job.documentId = doc.id;
            job.sourceDocumentId = doc.id;
            job.knowledgeResourceId = doc.knowledgeResourceId;
            job.jobStatus = "QUEUED";
            jobs.put(job.id, job);
        }

        void complete(String id) {
            var doc = docs.get(id);
            doc.documentStatus = "INDEXED";
            doc.currentIndexActive = true;
            doc.activeGenerationId = doc.latestJobId;
            var generation = new GenerationRow();
            generation.id = doc.latestJobId;
            generation.originalGenerationId = doc.latestJobId;
            generation.sourceVersion = doc.sourceVersion;
            generations.put(generation.id, generation);
            jobs.get(doc.latestJobId).jobStatus = "SUCCEEDED";
        }
    }

    private static final class NoopTransactions extends AbstractPlatformTransactionManager {
        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
        }
    }
}
