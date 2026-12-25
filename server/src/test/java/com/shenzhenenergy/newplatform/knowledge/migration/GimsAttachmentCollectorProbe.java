package com.shenzhenenergy.newplatform.knowledge.migration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.integration.gims.AgentExternalApiClient;
import com.shenzhenenergy.newplatform.integration.gims.agent.model.dto.ExternalApiRequestContext;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.AttachmentCollectionItem;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.GetAttachmentCollectionRequest;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.GetAttachmentCollectionResponse;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.GetProjectCodeAndNameItem;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.GetProjectCodeAndNameResponse;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.PubKmFileEntity;
import com.shenzhenenergy.newplatform.knowledge.ProjectAuthorization;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * 纯内存客户端替身；不监听端口，不访问 GIMS 或业务库。使用 main 运行，无测试框架依赖。
 */
public final class GimsAttachmentCollectorProbe {
    private static int checks;

    public static void main(String[] args) {
        stagesAndAttribution();
        authorizedProjectsOnly();
        failureIsolation();
        reconciliationAndLimits();
        globalCategoriesAndOriginalUrls();
        globalVersionMarkers();
        conditionalDownloadsAndCleanup();
        invalidCatalogAndMissingProject();
        explicitWithdrawals();
        boundedDownloads();
        System.out.println("GimsAttachmentCollectorProbe: " + checks + " checks passed");
    }

    private static void stagesAndAttribution() {
        var client = new FixtureClient();
        client.catalog.list = List.of(project("A", "同名项目"), project("B", "同名项目"));
        client.stages.put("0", response(item("A", "初始节点", "/upload/同名.pdf", "/upload/同名.pdf"),
                item(null, "未知归属", "/upload/unknown.pdf"), item("B", "外项目", "/upload/foreign.pdf")));
        client.stages.put("1", response(item("A", "立项节点", "/upload/同名.pdf")));
        var decision = response(item("A", "会议节点", "/upload/会议纪要.pdf"));
        decision.msg = "该阶段暂未上传附件！";
        client.stages.put("3", decision);
        client.stages.put("4", response(item("A", "单位－备案类别－备案材料", "/upload/备案.pdf", "/upload/图纸.DwG")));
        var sink = new FixtureSink();
        collector(client).projects(Set.of("A"), false, sink);
        eq(List.of("A:0", "A:1", "A:2", "A:3", "A:4"), client.queries, "单项目逐阶段查询");
        eq(1, client.catalogType, "项目目录明确国外类型");
        eq(List.of("A"), client.catalogCodes, "限定目录项目范围");
        eq(List.of("PROJECT:A:同名项目"), sink.targets, "同名项目按编码隔离");
        eq(4, sink.sources.size(), "同阶段重复路径去重且跨阶段保留");
        eq(List.of(0, 1, 3, 4), sink.sources.stream().map(AttachmentSource::stageCode).toList(), "阶段来自请求");
        eq("建前准备", sink.sources.get(3).stageName(), "备案节点不靠名称推断阶段");
        eq("单位－备案类别－备案材料", sink.sources.get(3).nodeName(), "保留完整业务节点");
        eq("同名.pdf", sink.sources.getFirst().fileName(), "中文原文件名");
        eq("2026-11-22T01:02:03Z", sink.sources.getFirst().updatedAt(), "保留节点更新时间");
        eq(1, sink.skips.size(), "DWG 单列跳过");
        eq(4, client.projectDownloads.size(), "DWG 和未知归属均不下载");
        truth(sink.failures.stream().filter(value -> value.contains("归属待核")).count() == 2, "不明归属逐项记录");
        truth(sink.failures.stream().anyMatch(value -> value.contains("指定范围之外")), "目录不能扩大选定范围");
    }

    private static void failureIsolation() {
        var client = new FixtureClient();
        client.stageFailure = "0";
        var invalid = response();
        invalid.code = null;
        client.stages.put("1", invalid);
        client.stages.put("2", response(item("A", "错误文件", "/upload/fail.pdf"), item("A", "正常文件", "/upload/good.pdf")));
        client.projectFailure = "/upload/fail.pdf";
        var sink = new FixtureSink();
        collector(client).projects(Set.of("A"), false, sink);
        eq(5, client.queries.size(), "失败阶段不阻断后续清单");
        eq(3, sink.failures.size(), "阶段异常、缺业务码、下载异常分别登记");
        eq(1, sink.downloads.size(), "同阶段坏文件不阻断正常文件");
        truth(sink.failures.stream().filter(value -> value.contains("保留既有文档")).count() == 2,
                "失败清单只记差异，不执行移除");
        var empty = new FixtureClient();
        empty.projectEmpty = true;
        empty.stages.put("0", response(item("A", "空文件", "/upload/empty.pdf")));
        var emptySink = new FixtureSink();
        collector(empty).projects(Set.of(), false, emptySink);
        eq(List.of(), empty.catalogCodes, "全量目录传空编码列表");
        eq(1, emptySink.failures.size(), "空正文不可登记成功");
        var badTarget = new FixtureClient();
        badTarget.catalog.list = List.of(project("A", "项目 A"), project("B", "项目 B"));
        var targets = new FixtureSink();
        targets.targetFailure = "A";
        collector(badTarget).projects(Set.of(), false, targets);
        eq(List.of("B:0", "B:1", "B:2", "B:3", "B:4"), badTarget.queries, "目标库登记失败只影响该项目");
        eq(1, targets.failures.size(), "目标库故障单列");
    }

    private static void authorizedProjectsOnly() {
        var client = new FixtureClient();
        client.catalog.list = List.of(project("A", "项目 A"), project("B", "项目 B"));
        var sink = new FixtureSink();
        var authorization = new ProjectAuthorization(Set.of("A"), Instant.now());
        collector(client).projects(null, false, authorization, sink);
        eq(List.of("PROJECT:A:项目 A"), sink.targets, "项目授权在创建或取得目标库之前生效");
        eq(List.of("A:0", "A:1", "A:2", "A:3", "A:4"), client.queries, "只查询授权项目的附件清单");
        eq(List.of(), sink.failures, "目录中的未授权项目跳过且不计故障");
    }

    private static void reconciliationAndLimits() {
        var client = new FixtureClient();
        client.catalog.list = List.of(project("A", "项目 A"), project("B", "项目 B"));
        client.stages.put("0", response(item("A", "初始节点", "/upload/a.pdf")));
        client.stages.put("1", response(item("A", "单阶段节点", "/upload/stage-only.pdf")));
        var changedTime = item("A", "初始节点", "/upload/a.pdf");
        changedTime.updateAt = Instant.parse("2026-11-23T00:00:00Z");
        client.stages.put("null", response(changedTime, item("A", "全阶段独有", "/upload/all-only.pdf")));
        var sink = new FixtureSink();
        sink.limit = 1;
        collector(client).projects(Set.of("A", "B"), true, sink);
        eq(6, client.queries.size(), "样本达到限额仍完成五阶段和全阶段清单");
        eq("A:null", client.queries.getLast(), "试点全阶段显式 null");
        eq(1, sink.sources.size(), "限额只限制来源交付及下载");
        eq(1, client.projectDownloads.size(), "限额后不下载额外原件");
        eq(1, sink.targets.size(), "命中额度后不为其他项目创建空库");
        eq(2, sink.failures.size(), "对账比较节点路径并集且忽略更新时间");
        truth(sink.failures.stream().anyMatch(value -> value.contains("阶段归属待核")), "未知阶段只列待核");
        truth(sink.failures.stream().anyMatch(value -> value.contains("五阶段独有")), "双向清单对账");
        var regular = new FixtureSink();
        collector(client).projects(Set.of("A"), false, regular);
        eq(2, regular.sources.size(), "常规全量接收端不限额时交付全部来源");
    }

    private static void globalCategoriesAndOriginalUrls() {
        var client = new FixtureClient();
        String original = "https://fixture.invalid/gims/upload/%E6%96%87%E4%BB%B6.pdf?x=a%2Bb&fileName=%E5%8E%9F%E5%90%8D%2B.pdf";
        var file = file(7L, "", original);
        client.globalFiles.put("POLICY_DOCUMENT", List.of(file, file, file(null, null, "/upload/图纸.DWG")));
        client.globalFiles.put("ANALYSIS_MATERIAL", List.of(file, file(null, "另一个.pdf", "/upload/a.pdf?x=1%2B2")));
        var sink = new FixtureSink();
        collector(client).global(sink);
        eq(List.of("POLICY_DOCUMENT", "ANALYSIS_MATERIAL", "INSTITUTIONAL_DOCUMENT"), client.categories, "三类目录完整查询");
        eq(3, sink.sources.size(), "同分类去重且跨类保留来源");
        eq("原名+.pdf", sink.sources.getFirst().fileName(), "解码展示名且加号保留");
        eq(original, sink.sources.getFirst().sourcePath(), "原 URL 编码参数顺序不改变");
        eq(original, client.globalUrls.getFirst(), "原 URL 原样交给现有下载方法");
        eq("7", sink.sources.getFirst().externalId(), "保存来源 ID");
        eq("", sink.sources.getLast().externalId(), "缺 ID 时由完整 URL 标识来源");
        eq(1, sink.skips.size(), "全局 DWG 不下载");
        var failing = new FixtureClient();
        failing.categoryFailure = "POLICY_DOCUMENT";
        failing.globalFiles.put("ANALYSIS_MATERIAL", List.of(file(8L, "正常.pdf", "/upload/good.pdf")));
        var failureSink = new FixtureSink();
        collector(failing).global(failureSink);
        eq(3, failing.categories.size(), "单分类故障不阻断其余类别");
        eq(1, failureSink.downloads.size(), "其余类别继续下载");
    }

    private static void globalVersionMarkers() {
        var client = new FixtureClient();
        var versioned = file(10L, "规则.pdf", "/upload/rule.pdf");
        versioned.updatedAt = java.time.ZonedDateTime.parse("2026-11-22T00:00:00Z");
        versioned.version = "1";
        client.globalFiles.put("POLICY_DOCUMENT", List.of(versioned));
        var first = new FixtureSink();
        collector(client).global(first);
        eq("2026-11-22T00:00Z\nversion:1", first.sources.getFirst().updatedAt(), "全局时间和业务版本共同形成标记");
        versioned.version = "2";
        var second = new FixtureSink();
        collector(client).global(second);
        truth(!first.sources.getFirst().updatedAt().equals(second.sources.getFirst().updatedAt()),
                "只升业务版本且时间相同仍可识别");
        versioned.version = null;
        var legacy = new FixtureSink();
        collector(client).global(legacy);
        eq("2026-11-22T00:00Z", legacy.sources.getFirst().updatedAt(), "无业务版本仍保留旧纯时间格式");
    }

    private static void conditionalDownloadsAndCleanup() {
        var client = new FixtureClient();
        client.globalFiles.put("POLICY_DOCUMENT", List.of(file(1L, "原件.pdf", "/upload/a.pdf?version=1%2B2")));
        var sink = new FixtureSink();
        sink.etag = "\"old\"";
        collector(client).global(sink);
        eq(List.of("\"old\""), client.etags, "条件验证值原样传递");
        truth(sink.downloads.getFirst().notModified(), "304 不虚构正文");
        eq(null, sink.downloads.getFirst().bytes(), "304 字节为空供接收端复用或补件");
        eq("\"old\"", sink.downloads.getFirst().etag(), "304 验证值返回接收端");
        truth(client.targets.stream().noneMatch(Files::exists), "304 后临时文件清理");
        client.forceFresh = true;
        var fresh = new FixtureSink();
        fresh.etag = "\"old\"";
        collector(client).global(fresh);
        eq(null, fresh.downloads.getFirst().etag(), "200 缺 ETag 不沿用旧值");
        eq("body", new String(fresh.downloads.getFirst().bytes(), StandardCharsets.UTF_8), "200 原件正文");
        truth(client.targets.stream().noneMatch(Files::exists), "200 后临时文件清理");
        client.globalFailure = true;
        var failed = new FixtureSink();
        collector(client).global(failed);
        eq(1, failed.failures.size(), "下载故障记录为失败");
        truth(client.targets.stream().noneMatch(Files::exists), "下载异常后临时文件清理");
    }

    private static void invalidCatalogAndMissingProject() {
        var client = new FixtureClient();
        client.catalog.code = null;
        var invalid = new FixtureSink();
        collector(client).projects(Set.of(), true, invalid);
        eq(1, invalid.failures.size(), "缺目录业务码拒绝采集");
        eq(List.of(), client.queries, "无效目录不查阶段");
        client.catalog.code = 200L;
        var missing = new FixtureSink();
        collector(client).projects(Set.of("MISSING"), false, missing);
        truth(missing.failures.stream().anyMatch(value -> value.contains("未返回指定项目")), "缺指定项目明确列差异");
        eq(List.of(), missing.targets, "不按错误项目建库");
    }

    private static void explicitWithdrawals() {
        var client = new FixtureClient();
        var idOnly = file(9L, null, null);
        idOnly.isDeleted = 1L;
        var urlOnly = file(null, "撤回.pdf", "/upload/withdraw.pdf?version=1%2B2");
        urlOnly.isDeleted = 1L;
        var unidentified = file(null, null, null);
        unidentified.isDeleted = 1L;
        client.globalFiles.put("POLICY_DOCUMENT", List.of(idOnly, urlOnly, unidentified, file(8L, "无URL.pdf", null)));
        var sink = new FixtureSink();
        collector(client).global(sink);
        eq(2, sink.withdrawals.size(), "只有明确撤回且可确认来源的条目交付撤回");
        eq("9", sink.withdrawals.getFirst().externalId(), "仅 ID 的墓碑可撤回");
        eq("", sink.withdrawals.getFirst().sourcePath(), "墓碑缺 URL 不伪造原路径");
        eq("POLICY_DOCUMENT", sink.withdrawals.getFirst().category(), "撤回包含完整类别身份");
        eq("/upload/withdraw.pdf?version=1%2B2", sink.withdrawals.getLast().sourcePath(), "仅 URL 的墓碑保留完整地址");
        eq(2, sink.failures.size(), "双缺墓碑与无URL活动项列为差异");
        eq(0, client.globalUrls.size(), "墓碑不下载原件");
        client.globalFiles.clear();
        var absent = new FixtureSink();
        collector(client).global(absent);
        eq(0, absent.withdrawals.size(), "普通查询缺项不撤回");
    }

    private static void boundedDownloads() {
        var client = new FixtureClient();
        client.stages.put("0", response(item("A", "超限项目文件", "/upload/large.pdf")));
        var project = new FixtureSink();
        new GimsAttachmentCollector(client, 3).projects(Set.of("A"), false, project);
        eq(0, project.downloads.size(), "项目字节流超过额度即拒绝聚合");
        truth(project.failures.getFirst().contains("上限 3 字节"), "超限差异含有效额度");
        client.globalFiles.put("POLICY_DOCUMENT", List.of(file(1L, "large.pdf", "/upload/large.pdf")));
        var global = new FixtureSink();
        new GimsAttachmentCollector(client, 3).global(global);
        eq(0, global.downloads.size(), "全局临时文件超限不读取字节数组");
        truth(global.failures.getFirst().contains("实际大小 4 字节"), "全局超限差异含实际大小");
        truth(client.targets.stream().noneMatch(Files::exists), "超限后临时原件清理");
    }

    private static GimsAttachmentCollector collector(AgentExternalApiClient client) {
        return new GimsAttachmentCollector(client, 64L * 1024 * 1024);
    }

    private static GetProjectCodeAndNameItem project(String code, String name) {
        var item = new GetProjectCodeAndNameItem();
        item.code = code;
        item.projectName = name;
        return item;
    }

    private static AttachmentCollectionItem item(String code, String node, String... paths) {
        var item = new AttachmentCollectionItem();
        item.code = code;
        item.name = node;
        item.file = List.of(paths);
        item.updateAt = Instant.parse("2026-11-22T01:02:03Z");
        return item;
    }

    private static GetAttachmentCollectionResponse response(AttachmentCollectionItem... items) {
        var response = new GetAttachmentCollectionResponse();
        response.code = 200L;
        response.list = items.length == 0 ? null : List.of(items);
        return response;
    }

    private static PubKmFileEntity file(Long id, String name, String url) {
        var file = new PubKmFileEntity();
        file.id = id;
        file.fileName = name;
        file.fileUrl = url;
        return file;
    }

    private static void eq(Object expected, Object actual, String label) {
        checks++;
        if (!Objects.equals(expected, actual))
            throw new AssertionError(label + ": expected=" + expected + ", actual=" + actual);
    }

    private static void truth(boolean value, String label) {
        eq(true, value, label);
    }

    private static final class FixtureSink implements MigrationSink {
        final List<AttachmentSource> sources = new ArrayList<>();
        final List<MigrationDownload> downloads = new ArrayList<>();
        final List<String> failures = new ArrayList<>();
        final List<String> skips = new ArrayList<>();
        final List<String> targets = new ArrayList<>();
        final List<AttachmentSource> withdrawals = new ArrayList<>();
        int limit = Integer.MAX_VALUE;
        String etag = "";
        String targetFailure;

        public void target(String kind, String id, String name) {
            if (id.equals(targetFailure)) throw new IllegalStateException("模拟目标库登记失败");
            targets.add(kind + ":" + id + ":" + name);
        }

        public void accept(AttachmentSource source, Function<String, MigrationDownload> fetch) {
            sources.add(source);
            downloads.add(fetch.apply(etag));
        }

        public void withdraw(AttachmentSource source) {
            withdrawals.add(source);
        }

        public void skipped(String kind, String scope, String name, String reason) {
            skips.add(scope + ":" + name + ":" + reason);
        }

        public void failure(String kind, String scope, String message) {
            failures.add(scope + ":" + message);
        }

        public boolean full(String kind) {
            return sources.size() >= limit;
        }
    }

    private static final class FixtureClient extends AgentExternalApiClient {
        final GetProjectCodeAndNameResponse catalog = new GetProjectCodeAndNameResponse();
        final Map<String, GetAttachmentCollectionResponse> stages = new HashMap<>();
        final Map<String, List<PubKmFileEntity>> globalFiles = new HashMap<>();
        final List<String> queries = new ArrayList<>();
        final List<String> categories = new ArrayList<>();
        final List<String> projectDownloads = new ArrayList<>();
        final List<String> globalUrls = new ArrayList<>();
        final List<String> etags = new ArrayList<>();
        final List<Path> targets = new ArrayList<>();
        List<String> catalogCodes;
        Integer catalogType;
        String stageFailure;
        String categoryFailure;
        String projectFailure;
        boolean projectEmpty;
        boolean forceFresh;
        boolean globalFailure;

        FixtureClient() {
            super(WebClient.builder().exchangeFunction(request -> Mono.error(new AssertionError("禁止真实 HTTP"))),
                    "http://fixture.invalid", "fixture", "fixture", new ObjectMapper());
            catalog.code = 200L;
            catalog.list = List.of(project("A", "项目 A"));
        }

        @Override
        public Mono<GetProjectCodeAndNameResponse> getProjectCodeAll(List<String> codes, Integer type,
                                                                     Duration timeout, ExternalApiRequestContext context) {
            catalogCodes = codes;
            catalogType = type;
            return Mono.just(catalog);
        }

        @Override
        public Mono<GetAttachmentCollectionResponse> getAttachmentCollection(GetAttachmentCollectionRequest request,
                                                                             Duration timeout, ExternalApiRequestContext context) {
            queries.add(request.code + ":" + request.type);
            String stage = String.valueOf(request.type);
            return stage.equals(stageFailure) ? Mono.error(new IllegalStateException("模拟清单失败"))
                    : Mono.just(stages.getOrDefault(stage, response()));
        }

        @Override
        public Flux<DataBuffer> downloadAttachment(String path, Duration timeout, ExternalApiRequestContext context) {
            projectDownloads.add(path);
            if (path.equals(projectFailure)) return Flux.error(new IllegalStateException("模拟下载失败"));
            return projectEmpty ? Flux.empty()
                    : Flux.just(DefaultDataBufferFactory.sharedInstance.wrap("body".getBytes(StandardCharsets.UTF_8)));
        }

        @Override
        public Mono<List<PubKmFileEntity>> getLoadDocData(String type, Duration timeout, ExternalApiRequestContext context) {
            categories.add(type);
            return type.equals(categoryFailure) ? Mono.error(new IllegalStateException("模拟分类失败"))
                    : Mono.just(globalFiles.getOrDefault(type, List.of()));
        }

        @Override
        public Mono<KnowledgeDocumentDownloadResult> downloadKnowledgeDocumentToFile(String url, String etag,
                                                                                     Path target, Duration timeout, ExternalApiRequestContext context) {
            globalUrls.add(url);
            etags.add(etag);
            targets.add(target);
            return Mono.fromCallable(() -> {
                if (globalFailure) throw new IllegalStateException("模拟下载失败");
                if (!forceFresh && etag != null && !etag.isBlank())
                    return new KnowledgeDocumentDownloadResult(true, etag);
                Files.writeString(target, "body");
                return new KnowledgeDocumentDownloadResult(false, null);
            });
        }
    }
}
