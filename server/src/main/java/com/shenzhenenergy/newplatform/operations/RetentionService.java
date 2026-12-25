package com.shenzhenenergy.newplatform.operations;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.PageRequest;
import com.shenzhenenergy.newplatform.core.PageResult;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.persistence.files.FileData;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeData;
import com.shenzhenenergy.newplatform.persistence.operations.OperationsData;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeData;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import com.shenzhenenergy.newplatform.persistence.storage.ContentData;
import jakarta.annotation.PreDestroy;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/** 分类保留策略只产生只读归档副本，永不删除在线正文、文件、配额账本或审计。 */
@Service
public class RetentionService {
    /** 保留日数上限为100年；0明确表示永久保留且不自动归档。 */
    public static final int MAX_DAYS=36500;
    private static final String POLICY_ID=UUID.nameUUIDFromBytes("newplatform:retention:policy".getBytes(StandardCharsets.UTF_8)).toString();
    private static final Set<String> TERMINAL=Set.of("COMPLETED","FAILED","CANCELLED","INTERRUPTED");
    private static final Logger LOG=LoggerFactory.getLogger(RetentionService.class);
    private final OperationsData records;
    private final RuntimeData runtime;
    private final FileData files;
    private final KnowledgeData knowledge;
    private final PersistenceSupport support;
    private final ContentData content;
    private final ObjectMapper json;
    private final ManagementAudit audit;
    private final Policy defaults;
    private final ExecutorService worker=Executors.newSingleThreadExecutor(task->{Thread thread=new Thread(task,"retention-archive");thread.setDaemon(true);return thread;});
    private ArchiveTask current;

    /** 五类固定策略以天为单位，所有字段必填，禁止负数或无界保留配置。 */
    public record Policy(@NotNull @Min(0) @Max(MAX_DAYS) Integer sessionDays,
                         @NotNull @Min(0) @Max(MAX_DAYS) Integer fileDays,
                         @NotNull @Min(0) @Max(MAX_DAYS) Integer knowledgeDays,
                         @NotNull @Min(0) @Max(MAX_DAYS) Integer usageDays,
                         @NotNull @Min(0) @Max(MAX_DAYS) Integer auditDays) { }

    /** 单次归档的实际计数，不将只读副本冒称为在线空间释放。 */
    public record ArchiveResult(String id,String status,int scanned,int archived,int existing,int protectedRecords,
                                int notDue,int failed,String startedAt,String finishedAt,boolean originalDataRetained) { }

    /** 读取默认五类天数，周期由platform.retention.poll-ms驱动。 */
    public RetentionService(OperationsData records, RuntimeData runtime, FileData fileData, KnowledgeData knowledgeData, PersistenceSupport support, ContentData content, ObjectMapper json, ManagementAudit managementAudit,
            @Value("${platform.retention.session-days:0}") int sessions,
            @Value("${platform.retention.file-days:0}") int files,
            @Value("${platform.retention.knowledge-days:0}") int knowledge,
            @Value("${platform.retention.usage-days:0}") int usage,
            @Value("${platform.retention.audit-days:0}") int audit) {
        this.records = records;
        this.runtime = runtime;
        this.files = fileData;
        this.knowledge = knowledgeData;
        this.support = support;
        this.content = content;
        this.json = json.copy().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
        this.audit = managementAudit;
        this.defaults=validate(new Policy(sessions,files,knowledge,usage,audit));
    }

    /** 归档列表只回显元数据；不存在绕过原owner或知识VIEW的正文入口。 */
    public record ArchiveMetadata(String id,String domain,String sourceKind,String sourceId,long sourceVersion,
                                  String ownerId,String resourceId,String anchorAt,String archivedAt,String sha256,
                                  String path,String status,String errorCode) { }

    /** 管理员触发与周期扫描相同的后台任务，HTTP取消观察不会取消归档。 */
    public CompletableFuture<ArchiveResult> archive(Actor actor) {
        return archiveTask(actor);
    }

    /** 管理员读取当前五类策略，缺少持久覆盖时使用显式配置默认值。 */
    public Policy policy(Actor actor) {admin(actor);return effectivePolicy();}

    /** 管理员完整替换五项策略；0与正天数的含义保持明确，保存不触发销毁。 */
    public Policy savePolicy(Actor actor,Policy policy) {
        admin(actor);validate(policy);
        records.saveRetentionPolicy(POLICY_ID,actor.userId(),null,support.map(policy));return policy;
    }

    /**
     * 手工请求取得真实任务标识，审计由调用入口在提交锁外写入。
     */
    public ArchiveTask archiveTask(Actor actor) {
        admin(actor);
        return submit(true);}

    /** 周期线程只提交任务；单独工作线程执行本地IO与JDBC，不占SSE事件循环。 */
    @Scheduled(fixedDelayString="${platform.retention.poll-ms:60000}",initialDelayString="${platform.retention.poll-ms:60000}")
    public void poll() {submit(false);}

    /** 管理员只读归档状态、源版本、时间锚点和摘要，不返回归档正文。 */
    public List<ArchiveMetadata> archives(Actor actor) {
        admin(actor);return records.listArchives().stream().map(row->metadata(row.data()))
                .sorted(Comparator.comparing(ArchiveMetadata::archivedAt).thenComparing(ArchiveMetadata::id)).toList();
    }

    /** 管理员读取按原归档时间顺序分页的只读归档元数据。 */
    public PageResult<ArchiveMetadata> archives(Actor actor,PageRequest page) {
        admin(actor);
        return PageResult.of(page,records.pageArchives(page).stream().map(row->metadata(row.data())).toList(),records.countArchives());
    }

    /** 仅关闭本服务创建的后台执行器，保留在线数据与所有已完成归档。 */
    @PreDestroy public void close() {
        worker.shutdownNow();
    }

    private ArchiveTask submit(boolean requested) {
        ArchiveTask result;
        synchronized (this) {
            if (current != null && !current.isDone()) {
                if (requested) current.requested = true;
                return current;
            }
            current = new ArchiveTask(requested);
            result = current;
        }
        String taskId = result.id();
        Actor actor = new Actor("system:retention", "保留归档任务", List.of(), List.of()).withRequest(taskId);
        // 每个实际任务只注册一次；审计回调的失败不改变原Future，也不触发新的归档。
        result.whenComplete((archived, error) -> {
            if (error != null)
                audit.failed(actor, "RETENTION_ARCHIVE_FAILED", "RETENTION_ARCHIVE", error instanceof RuntimeException failure ? failure : new ApiException(500, "ARCHIVE_FAILED", "归档任务失败"));
            else if (archived.failed() > 0)
                audit.failed(actor, "RETENTION_ARCHIVE_PARTIAL_FAILED", "RETENTION_ARCHIVE", new ApiException(500, "ARCHIVE_PARTIAL_FAILED", "归档任务存在失败项"));
            else if (result.requested || archived.archived() > 0)
                audit.success(actor, "DISABLED_OR_EMPTY".equals(archived.status()) ? "RETENTION_ARCHIVE_DISABLED_OR_EMPTY" : "RETENTION_ARCHIVE_COMPLETED", "RETENTION_ARCHIVE", taskId);
        });
        try {
            worker.execute(() -> {
                try {
                    result.complete(sweep(taskId));
                } catch (Throwable error) {
                    LOG.error("保留归档任务失败 stage=SCAN errorType={} reason={}", error.getClass().getSimpleName(), error.getMessage(), error);
                    result.completeExceptionally(error);}});}
        catch(RejectedExecutionException error){result.completeExceptionally(new ApiException(503,"SERVICE_STOPPING","归档服务正在停止"));}
        return result;
    }

    private ArchiveResult sweep(String taskId) {
        Policy policy = effectivePolicy();
        Instant now = Instant.now();
        int scanned = 0, archived = 0, existing = 0, protectedCount=0,notDue=0,failed=0;
        LOG.debug("保留归档任务开始 taskId={} mode=ARCHIVE_ONLY", taskId);
        for(Domain domain:Domain.values()) {
            int days=days(policy,domain);if(days==0)continue;
            for(RecordDocument source:sources(domain)) {
                scanned++;
                try {
                    String session=domain==Domain.SESSION?sessionId(source):"";
                    String document=domain==Domain.KNOWLEDGE?documentId(source):"";
                    String guard=domain==Domain.SESSION?"runtime:session:"+session:domain==Domain.KNOWLEDGE?"knowledge-document:"+document:"retention-source:"+source.kind()+":"+source.id();
                    int outcome=support.locked(guard,()->{
                        Selection selection=select(domain,source,session,document);
                        if(selection.protectedRecord())return 2;
                        if(selection.anchor().isAfter(now.minus(Duration.ofDays(days))))return 3;
                        return writeArchive(domain,source,selection.anchor());
                    });
                    if(outcome==0)archived++;else if(outcome==1)existing++;else if(outcome==2)protectedCount++;else notDue++;
                } catch(RuntimeException error) {
                    failed++;failure(domain,source,error);
                    LOG.warn("保留归档单项失败 taskId={} domain={} recordKind={} recordId={} sourceVersion={} errorType={} reason={}",taskId,domain.path,source.kind(),source.id(),source.version(),error.getClass().getSimpleName(),error.getMessage(),error);
                }
            }
        }
        String status=failed>0?"PARTIAL_FAILED":scanned==0?"DISABLED_OR_EMPTY":"COMPLETED";
        LOG.info("保留归档任务结束 taskId={} status={} scanned={} archived={} existing={} protected={} notDue={} failed={}",taskId,status,scanned,archived,existing,protectedCount,notDue,failed);
        return new ArchiveResult(taskId,status,scanned,archived,existing,protectedCount,notDue,failed,now.toString(),Instant.now().toString(),true);
    }

    /**
     * 任务标识在提交时固定；所有观察者继续共享同一个Future。
     */
    public static final class ArchiveTask extends CompletableFuture<ArchiveResult> {
        private final String id = Values.id();
        private volatile boolean requested;

        private ArchiveTask(boolean requested) {
            this.requested = requested;
        }

        public String id() {
            return id;
        }
    }

    private Selection select(Domain domain,RecordDocument source,String session,String document) {
        if(domain==Domain.SESSION) {
            if(session.isBlank()||runtime.findSession(session).isEmpty())return new Selection(Instant.MAX,true);
            List<RecordDocument> runs=runtime.listRunsBySession(session);
            if(runs.stream().anyMatch(row->!TERMINAL.contains(Values.text(row.data(),"status"))))return new Selection(Instant.MAX,true);
            Instant anchor=anchor(runtime.getSession(session),"createdAt");
            for(RecordDocument run:runs)anchor=later(anchor,anchor(run,"finishedAt","acceptedAt"));
            for(RecordDocument message:runtime.listMessagesBySession(session,runtime.getSession(session).ownerId()))anchor=later(anchor,anchor(message,"createdAt"));
            return new Selection(anchor,false);
        }
        if(domain==Domain.USAGE)return new Selection(anchor(source,"finishedAt"),!"SETTLED".equals(Values.text(source.data(),"status")));
        if(domain==Domain.KNOWLEDGE)return new Selection(anchor(source,"updatedAt","createdAt"),knowledgeActive(source,document));
        if(domain==Domain.FILE) {
            boolean active=knowledgeReferencesFile(source.id());
            if(!active)active=runtime.listNonterminalRuns().stream().anyMatch(run->!TERMINAL.contains(Values.text(run.data(),"status"))
                    &&(run.id().equals(Values.text(source.data(),"runId"))||Values.strings(run.data(),"attachmentIds").contains(source.id())));
            return new Selection(anchor(source,"createdAt"),active);
        }
        return new Selection(anchor(source,"timestamp","createdAt"),false);
    }

    private boolean knowledgeActive(RecordDocument source,String documentId) {
        if(documentId.isBlank())return true;
        return knowledge.findDocument(documentId).map(current->{
            Map<String,Object> data=current.data(),previous=Values.object(data,"previousIndex");
            return sameKnowledgeSource(source.data(),data)||(!previous.isEmpty()&&sameKnowledgeSource(source.data(),previous));
        }).orElse(false);
    }

    private boolean sameKnowledgeSource(Map<String,Object> version,Map<String,Object> current) {
        long candidate=Values.number(version,"sourceVersion",-1),active=Values.number(current,"sourceVersion",-2);
        String generation=Values.text(version,"generation",Values.text(version,"activeGeneration",Values.text(version,"jobId")));
        String live=Values.text(current,"activeGeneration",Values.text(current,"jobId"));
        return candidate==active||(!generation.isBlank()&&generation.equals(live));
    }

    private boolean referencesFile(Map<String,Object> document,String fileId) {
        return fileId.equals(Values.text(document,"fileId"))||fileId.equals(Values.text(Values.object(document,"previousIndex"),"fileId"));
    }

    private boolean knowledgeReferencesFile(String fileId) {
        // 重建期间旧活动索引可能仍引用上一来源版本，不能只按当前source_version筛文件。
        Set<String> documents=new LinkedHashSet<>();
        for(RecordDocument version:knowledge.listDocumentVersionsByFileId(fileId))documents.add(Values.text(version.data(),"id"));
        for(String id:documents)if(knowledge.findDocument(id).map(row->referencesFile(row.data(),fileId)).orElse(false))return true;
        return false;
    }

    private int writeArchive(Domain domain,RecordDocument source,Instant anchor) {
        String id=archiveId(domain,source);
        return support.locked("retention-archive:"+id,()->{
            Map<String,Object> previous=records.findArchive(id).map(RecordDocument::data).orElse(Map.of());
            boolean existing="ARCHIVED".equals(Values.text(previous,"status"));
            String path=previous.isEmpty()?Values.text(archiveData(domain,source,anchor,id),"path"):Values.text(previous,"path");
            if(existing) {
                // 已归档正文保持不可变，只核对数据库中保存的字节与摘要。
                byte[] archived=content.find("archive",path).orElseThrow(()->new ApiException(500,"ARCHIVE_INTEGRITY_FAILED","数据库归档正文不存在"));
                verifyContent(archived,Values.text(previous,"sha256"));return 1;
            }
            // 源数据按固定kind序列化；file只含原元数据/storage引用，绝不读取或嵌入二进制。
            Map<String,Object> document=new LinkedHashMap<>();document.put("formatVersion",2);document.put("domain",domain.path);
            document.put("source",source);
            if(domain==Domain.FILE)document.put("storageReference",source.data().get("storage"));
            byte[] bytes=writeContent(document);String hash=hash(bytes);
            Map<String,Object> metadata=previous.isEmpty()?archiveData(domain,source,anchor,id):new LinkedHashMap<>(previous);metadata.put("path",path);metadata.put("sourceFormat",OperationsData.ARCHIVE_FORMAT);metadata.put("sha256",hash);metadata.put("status","STAGING");
            records.saveArchive(id,source.ownerId(),source.resourceId(),metadata);
            content.create("archive",path,bytes);
            metadata.put("status","ARCHIVED");metadata.put("archivedAt",Instant.now().toString());
            records.saveArchive(id,source.ownerId(),source.resourceId(),metadata);return 0;
        });
    }

    private byte[] writeContent(Map<String,Object> document) {
        try{return json.writeValueAsBytes(document);}catch(Exception error){throw new ApiException(500,"ARCHIVE_SERIALIZATION_FAILED","只读归档正文序列化失败");}
    }

    private void verifyContent(byte[] bytes,String expected) {
        if(expected.isBlank()||!hash(bytes).equals(expected))throw new ApiException(500,"ARCHIVE_INTEGRITY_FAILED","归档正文或SHA-256核验失败");
    }

    private void failure(Domain domain,RecordDocument source,RuntimeException error) {
        try {
            String id=archiveId(domain,source);support.locked("retention-archive:"+id,()->{
                Map<String,Object> data=records.findArchive(id).<Map<String,Object>>map(row->new LinkedHashMap<>(row.data())).orElseGet(()->archiveData(domain,source,anchor(source,"createdAt"),id));
                data.put("status","FAILED");data.put("errorCode",error instanceof ApiException api?api.code():"ARCHIVE_FAILED");
                records.saveArchive(id,source.ownerId(),source.resourceId(),data);return null;
            });
        }catch(RuntimeException diagnostic){LOG.warn("归档失败状态保存失败 recordKind={} recordId={} errorType={} reason={}",source.kind(),source.id(),diagnostic.getClass().getSimpleName(),diagnostic.getMessage(),diagnostic);}
    }

    private Map<String,Object> archiveData(Domain domain,RecordDocument source,Instant anchor,String id) {
        Map<String,Object> data=new LinkedHashMap<>();data.put("id",id);data.put("domain",domain.path);data.put("sourceKind",source.kind());
        data.put("sourceId",source.id());data.put("sourceVersion",source.version());data.put("ownerId",source.ownerId());data.put("resourceId",source.resourceId());
        data.put("sourceFormat",OperationsData.ARCHIVE_FORMAT);data.put("originalDataRetained",true);data.put("anchorAt",anchor.toString());data.put("archivedAt","");data.put("sha256","");data.put("path","archives/"+domain.path+"/"+id+".json");data.put("errorCode","");return data;
    }

    private ArchiveMetadata metadata(Map<String,Object> data) {
        return new ArchiveMetadata(Values.text(data,"id"),Values.text(data,"domain"),Values.text(data,"sourceKind"),Values.text(data,"sourceId"),Values.number(data,"sourceVersion",0),
                Values.text(data,"ownerId"),Values.text(data,"resourceId"),Values.text(data,"anchorAt"),Values.text(data,"archivedAt"),Values.text(data,"sha256"),Values.text(data,"path"),Values.text(data,"status"),Values.text(data,"errorCode"));
    }

    private String sessionId(RecordDocument source) {
        if("runtime-session".equals(source.kind()))return source.id();String session=Values.text(source.data(),"sessionId");
        if(!session.isBlank())return session;String run=Values.text(source.data(),"runId");
        return run.isBlank()?"":runtime.findRun(run).map(row->Values.text(row.data(),"sessionId")).orElse("");
    }

    private String documentId(RecordDocument source) {return Values.text(source.data(),"knowledge-document-version".equals(source.kind())?"id":"documentId");}
    private String archiveId(Domain domain,RecordDocument source) {return UUID.nameUUIDFromBytes((domain.path+"\u0000"+source.kind()+"\u0000"+source.id()+"\u0000"+source.version()).getBytes(StandardCharsets.UTF_8)).toString();}
    private String hash(byte[] bytes) {try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}catch(Exception error){throw new IllegalStateException("SHA-256不可用",error);}}
    private Instant anchor(RecordDocument source,String... fields) {for(String field:fields){String value=Values.text(source.data(),field);if(!value.isBlank())return Instant.parse(value);}return Instant.parse(source.updatedAt());}
    private Instant later(Instant first,Instant second) {return first.isAfter(second)?first:second;}
    private Policy effectivePolicy() {return validate(records.findRetentionPolicy(POLICY_ID).map(row->support.convert(row.data(),Policy.class)).orElse(defaults));}
    private Policy validate(Policy policy) {if(policy==null||policy.sessionDays()==null||policy.fileDays()==null||policy.knowledgeDays()==null||policy.usageDays()==null||policy.auditDays()==null)throw new ApiException(400,"VALIDATION_FAILED","五类保留天数必须完整填写");for(int days:List.of(policy.sessionDays(),policy.fileDays(),policy.knowledgeDays(),policy.usageDays(),policy.auditDays()))if(days<0||days>MAX_DAYS)throw new ApiException(400,"VALIDATION_FAILED","保留天数须在0至36500之间");return policy;}
    private int days(Policy policy,Domain domain) {return switch(domain){case SESSION->policy.sessionDays();case FILE->policy.fileDays();case KNOWLEDGE->policy.knowledgeDays();case USAGE->policy.usageDays();case AUDIT->policy.auditDays();};}
    private void admin(Actor actor) {if(actor==null||!actor.admin())throw new ApiException(403,"PERMISSION_DENIED","仅管理员可维护保留归档策略");}

    /** 固定领域到既有聚合读取方法的封闭分支，不接受动态表名或用户指定来源。 */
    private List<RecordDocument> sources(Domain domain) {
        return switch(domain){
            case SESSION->{List<RecordDocument> source=new ArrayList<>();source.addAll(runtime.listSessions());source.addAll(runtime.listRuns());source.addAll(runtime.listMessages());source.addAll(runtime.listEvents());source.addAll(runtime.listInteractions());yield source;}
            case FILE->files.listFiles();
            case KNOWLEDGE->{List<RecordDocument> source=new ArrayList<>(knowledge.listDocumentVersions());source.addAll(knowledge.listChunks());yield source;}
            case USAGE->runtime.listUsages();
            case AUDIT->records.listAuditsForActor("",true);
        };
    }
    /** 领域名只用于归档路径及策略选择，不用它选择数据库表。 */
    private enum Domain {
        SESSION("session"),FILE("file"),KNOWLEDGE("knowledge"),USAGE("usage"),AUDIT("audit");
        final String path;
        Domain(String path){this.path=path;}
    }
    /** 时间锚点与活动保护只用于归档选择，不改变正常业务请求准入。 */
    private record Selection(Instant anchor,boolean protectedRecord) { }
}
