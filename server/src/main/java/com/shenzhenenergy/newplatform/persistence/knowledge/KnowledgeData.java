package com.shenzhenenergy.newplatform.persistence.knowledge;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.knowledge.KnowledgeStatistics.ChunkCounts;
import com.shenzhenenergy.newplatform.persistence.assets.AssetData;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.ChunkRow;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.DocumentRow;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.DocumentVersionRow;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.GenerationRow;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.JobRow;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.Query;
import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;
import com.shenzhenenergy.newplatform.persistence.shared.LegacyImportHandler;
import com.shenzhenenergy.newplatform.persistence.shared.LegacyRecord;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/** 知识文档、来源版本、索引代次与任务的关系型持久化；接口投影由显式列装配。 */
@Component
public final class KnowledgeData implements LegacyImportHandler {
    public static final String SCHEDULED_INVESTMENT_INDEX = "scheduledInvestmentIndex";
    private final KnowledgeMapper mapper;
    private final PersistenceSupport support;
    private final AssetData assets;
    /** checkpoint位图只记录这些固定字段的存在性；实际值始终保存在明确类型列。 */
    private static final List<String> PREVIOUS_FIELDS = List.of("id", "resourceId", "fileId", "name", "sourceVersion", "status", "jobId", "collection", "embeddingModelId", "chunkCount", "errorCode", "error", "createdAt", "activeGeneration", "embeddingModelVersion", "indexConfig", "indexConfig.qdrantUrl", "indexConfig.qdrantCredentialRef", "indexSettings", "indexSettings.chunkSize", "indexSettings.chunkOverlap", "indexSettings.ocrModelId", "indexConfig:null", "indexSettings:null", "indexSettings.chunkStrategy", "indexConfig.vectorType", "indexSettings.parentChunkSize");
    /** 注入固定表Mapper及短事务/JSON辅助，不再访问通用记录表。 */
    public KnowledgeData(KnowledgeMapper mapper, PersistenceSupport support, AssetData assets) { this.mapper=mapper; this.support=support; this.assets=assets; }

    /** 按ID读取有效文档。 */
    public Optional<RecordDocument> findDocument(String id) { return valid(mapper.findDocument(id)).map(this::document); }
    /** 读取有效文档，缺失保持原404语义。 */
    public RecordDocument getDocument(String id) { return required(findDocument(id)); }
    /** 列出文档，供离线/管理用途；业务列表使用带资源条件方法。 */
    public List<RecordDocument> listDocuments() { return mapper.listDocuments(new Query()).stream().map(this::document).toList(); }
    /** 数据库按知识空间过滤。 */
    public List<RecordDocument> documentsByResource(String resourceId) { Query q=new Query(); q.resourceId=resourceId; return mapper.listDocuments(q).stream().map(this::document).toList(); }

    /**
     * 复用当前索引和历史快照的文档投影，统计不读取来源版本。
     */
    public List<Map<String, Object>> statisticsDocuments(String resourceId) {
        return mapper.listStatisticsDocuments(resourceId).stream()
                .map(row -> documentData(row, null, row.generation)).toList();
    }

    /**
     * 统计仅取数据库聚合后的计数。
     */
    public List<ChunkCounts> statisticsChunkCounts(String resourceId) {
        return mapper.countStatisticsChunks(resourceId);
    }
    /** 文件引用检查在SQL关联当前来源版本，只返回有效文档。 */
    public List<RecordDocument> listDocumentsByFileId(String fileId) {Query q=new Query();q.fileId=fileId;return mapper.listDocuments(q).stream().map(this::document).toList();}
    /** 文件引用检查按历史版本file_id过滤。 */
    public List<RecordDocument> listDocumentVersionsByFileId(String fileId) {Query q=new Query();q.fileId=fileId;return mapper.listDocumentVersions(q).stream().map(this::documentVersion).toList();}
    /** 图谱覆盖率只加载明确绑定知识空间。 */
    public List<RecordDocument> documentsByResources(Collection<String> resourceIds) { Query q=new Query(); q.resourceIds=List.copyOf(resourceIds); return mapper.listDocuments(q).stream().map(this::document).toList(); }
    /** 迁移解析来源身份时保留墓碑的已知资源，不把它恢复为有效文档。 */
    public Optional<RecordDocument> findDocumentIncludingDeleted(String id) { return Optional.ofNullable(mapper.findDocument(id)).map(this::document); }
    /** 创建文档以及第一份来源版本。 */
    public RecordDocument createDocument(String id,String ownerId,String resourceId,Map<String,Object> data) { return writeDocument(id,ownerId,resourceId,data,true,null); }
    /** 更新文档并在同一短事务切换活动代引用。 */
    public RecordDocument saveDocument(String id,String ownerId,String resourceId,Map<String,Object> data) { return writeDocument(id,ownerId,resourceId,data,false,null); }
    /** 删除只保留墓碑，不物理抹去历史版本或外部集合。 */
    public void deleteDocument(String id) { support.locked("knowledge-document:"+id,()->{mapper.deleteDocument(id);return null;}); }

    /** 查询指定历史版本ID。 */
    public Optional<RecordDocument> findDocumentVersion(String id) { return valid(mapper.findDocumentVersion(id)).map(this::documentVersion); }
    /** 读取有效历史版本。 */
    public RecordDocument getDocumentVersion(String id) { return required(findDocumentVersion(id)); }
    /** 列出历史版本。 */
    public List<RecordDocument> listDocumentVersions() { return mapper.listDocumentVersions(new Query()).stream().map(this::documentVersion).toList(); }
    /** SQL按文档和空间定位历史，避免全类别扫描。 */
    public List<RecordDocument> documentVersionsByDocument(String resourceId,String documentId) { Query q=new Query();q.resourceId=resourceId;q.documentId=documentId;return mapper.listDocumentVersions(q).stream().map(this::documentVersion).toList(); }
    /** 图谱迁移按明确文档与来源编号读取原版本，包含墓碑。 */
    public Optional<RecordDocument> findDocumentVersionIncludingDeleted(String documentId,long sourceVersion) {return Optional.ofNullable(mapper.findDocumentVersionByNumber(documentId,sourceVersion)).map(this::documentVersion);}
    /** 创建固定来源版本。 */
    public RecordDocument createDocumentVersion(String id,String ownerId,String resourceId,Map<String,Object> data) { return writeDocumentVersion(id,ownerId,resourceId,data,true,null); }
    /** 保存来源版本的索引元数据，原文件和来源编号不可漂移。 */
    public RecordDocument saveDocumentVersion(String id,String ownerId,String resourceId,Map<String,Object> data) { return writeDocumentVersion(id,ownerId,resourceId,data,false,null); }
    /** 逻辑删除历史版本。 */
    public void deleteDocumentVersion(String id) { support.locked("knowledge-version:"+id,()->{mapper.deleteDocumentVersion(id);return null;}); }

    /** 读取稳定UUID切片。 */
    public Optional<RecordDocument> findChunk(String id) { return valid(mapper.findChunk(id)).map(this::chunk); }
    /** 读取有效切片。 */
    public RecordDocument getChunk(String id) { return required(findChunk(id)); }
    /** 管理用途列出有效切片。 */
    public List<RecordDocument> listChunks() { return mapper.listChunks(new Query()).stream().map(this::chunk).toList(); }
    /** 切片按文档和全局代次SQL定位，并在SQL中按序号排序。 */
    public List<RecordDocument> chunksByGeneration(String documentId,String generation) { Query q=new Query();q.documentId=documentId;q.generationId=generationId(documentId,generation);return mapper.listChunks(q).stream().map(this::chunk).toList(); }
    /** 删除/补偿只查询目标文档切片。 */
    public List<RecordDocument> chunksByDocument(String documentId) { Query q=new Query();q.documentId=documentId;return mapper.listChunks(q).stream().map(this::chunk).toList(); }
    /** 创建切片时原UUID同时作为Qdrant point ID。 */
    public RecordDocument createChunk(String id,String ownerId,String resourceId,Map<String,Object> data) { return writeChunk(id,ownerId,resourceId,data,true,null); }
    /** 保存切片，不重命名已有UUID。 */
    public RecordDocument saveChunk(String id,String ownerId,String resourceId,Map<String,Object> data) { return writeChunk(id,ownerId,resourceId,data,false,null); }
    /** 保留切片墓碑。 */
    public void deleteChunk(String id) { support.locked("knowledge-chunk:"+id,()->{mapper.deleteChunk(id);return null;}); }

    /** 查询可恢复任务。 */
    public Optional<RecordDocument> findJob(String id) { return valid(mapper.findJob(id)).map(this::job); }
    /** 读取可恢复任务。 */
    public RecordDocument getJob(String id) { return required(findJob(id)); }
    /** 管理用途列出任务。 */
    public List<RecordDocument> listJobs() { return mapper.listJobs(new Query()).stream().map(this::job).toList(); }
    /** 用户任务和资源任务均在SQL限定范围。 */
    public List<RecordDocument> jobsByResourceOrOwner(String resourceId,String ownerId) { Query q=new Query();if(resourceId!=null&&!resourceId.isBlank())q.resourceId=resourceId;else q.ownerId=ownerId;return mapper.listJobs(q).stream().map(this::job).toList(); }
    /** 启动恢复只扫描指定状态任务。 */
    public List<RecordDocument> jobsByStatuses(List<String> statuses) { Query q=new Query();q.statuses=statuses;return mapper.listJobs(q).stream().map(this::job).toList(); }
    /** 创建入库或独立清理任务。 */
    public RecordDocument createJob(String id,String ownerId,String resourceId,Map<String,Object> data) { return writeJob(id,ownerId,resourceId,data,true,null); }
    /** 阶段变化、重试和错误落独立列，清理选项单独序列化。 */
    public RecordDocument saveJob(String id,String ownerId,String resourceId,Map<String,Object> data) { return writeJob(id,ownerId,resourceId,data,false,null); }
    /** 逻辑删除任务。 */
    public void deleteJob(String id) { support.locked("knowledge-job:"+id,()->{mapper.deleteJob(id);return null;}); }

    /** 保存已确认的向量维度，缺失历史模型版本保持NULL。 */
    public void setGenerationDimension(String documentId,String generation,int dimension) {
        support.locked("knowledge-document:"+documentId,()->{GenerationRow row=mapper.findGeneration(generationId(documentId,generation));
            if(row==null)throw new ApiException(409,"GENERATION_NOT_FOUND","索引代次未建立");long expected=row.version;row.vectorDimension=dimension;row.version++;row.updatedAt=java.sql.Timestamp.from(java.time.Instant.now());support.changed(mapper.updateGeneration(row,expected));return null;});
    }
    /** 在解析后、外部向量调用前保存本代实际切片/模型配置，失败仍有恢复证据。 */
    public void configureGeneration(String documentId, String generation, String modelId, Long modelVersion, int size, int overlap, String chunkStrategy, String ocrModelId, Map<String, Object> vectorConfig) {
        configureGeneration(documentId, generation, modelId, modelVersion, size, overlap, chunkStrategy, null, ocrModelId, vectorConfig);
    }

    public void configureGeneration(String documentId, String generation, String modelId, Long modelVersion, int size, int overlap, String chunkStrategy, Integer parentSize, String ocrModelId, Map<String, Object> vectorConfig) {
        support.locked("knowledge-document:" + documentId, () -> {
            DocumentRow doc = mapper.findDocument(documentId);
            if (doc == null) throw new ApiException(404, "NOT_FOUND", "文档不存在");
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("sourceVersion", doc.sourceVersion);
            data.put("jobId", generation);
            data.put("embeddingModelId", modelId);
            if (modelVersion != null) data.put("embeddingModelVersion", modelVersion);
            data.put("indexConfig", vectorConfig);
            Map<String, Object> settings = new LinkedHashMap<>();
            settings.put("chunkSize", size);
            settings.put("chunkOverlap", overlap);
            settings.put("chunkStrategy", chunkStrategy);
            settings.put("parentChunkSize", parentSize);
            settings.put("ocrModelId", ocrModelId);
            data.put("indexSettings", settings);
            ensureGeneration(documentId, generation, data, "BUILDING", null);
            return null;
        });
    }
    /** 将局部代次映射为稳定全局ID；只变数据库关联，不改chunk和Qdrant ID。 */
    public String generationId(String documentId,String generation) { return UUID.nameUUIDFromBytes(("kb-generation:"+documentId+":"+generation).getBytes(StandardCharsets.UTF_8)).toString(); }
    /** 图快照仅固定已经存在的代次，缺失历史不从当前代推测。 */
    public String existingGenerationId(String documentId,String generation) { if(generation==null||generation.isBlank())return null;String id=generationId(documentId,generation);return mapper.findGeneration(id)==null?null:id; }

    /** 成功清理后只标记对应集合的代次，保留来源及切片证据。 */
    public void markGenerationCleaned(String collection, Map<String, Object> config) {
        Query q = new Query();
        q.collectionName = collection;
        q.vectorEndpoint = Values.text(config, "qdrantUrl");
        q.vectorType = Values.text(config, "vectorType", "QDRANT");
        support.locked("knowledge-collection:" + collection, () -> {
            for (GenerationRow r : mapper.listGenerations(q)) {
                long expected = r.version;
                r.generationStatus = "CLEANED";
                r.version++;
                r.updatedAt = java.sql.Timestamp.from(java.time.Instant.now());
                support.changed(mapper.updateGeneration(r, expected));
            }
            return null;
        });
    }

    private RecordDocument writeDocument(String id,String owner,String resource,Map<String,Object> data,boolean create,LegacyRecord source) {
        return support.locked("knowledge-document:"+id,()->{
            DocumentRow old=mapper.findDocument(id),row=new DocumentRow();row.id=id;prepare(row,old,create,source);
            row.knowledgeResourceId=resource;row.ownerPrincipalId=owner;row.name=Values.text(data,"name");row.sourceVersion=Values.number(data,"sourceVersion",1);
            row.documentStatus=Values.text(data,"status");row.latestJobId=nullable(Values.text(data,"jobId"));row.errorCode=nullable(Values.text(data,"errorCode"));row.errorMessage=nullable(Values.text(data,"error"));row.sourceCreatedAt=support.timestamp(Values.text(data,"createdAt"));row.sourceCreatedAtText=checkpointText(data,"createdAt");
            Map<String,Object> active=data;Map<String,Object> previous=Values.object(data,"previousIndex");
            if(Values.text(data,"collection").isBlank()&&!previous.isEmpty())active=previous;
            // 当前失败/重试状态和旧索引checkpoint可处于同一来源版本，不能据版本号合并。
            row.currentIndexActive=!Values.text(data,"collection").isBlank();row.documentEmbeddingModelId=Values.text(data,"embeddingModelId");row.documentIndexSettingsPresent=data.containsKey("indexSettings");row.documentChunkCount=(int)Values.number(data,"chunkCount",0);
            savePreviousIndex(row,data);row.activeGenerationId=null;
            String activeName=Values.text(active,"activeGeneration",Values.text(active,"jobId"));
            if(!Values.text(active,"collection").isBlank()&&!activeName.isBlank()) row.activeGenerationId=generationId(id,activeName);
            if(old!=null&&!Objects.equals(old.activeGenerationId,row.activeGenerationId)&&old.activeGenerationId!=null){GenerationRow retired=mapper.findGeneration(old.activeGenerationId);if(retired!=null){long expected=retired.version;retired.generationStatus="RETIRED";retired.version++;retired.updatedAt=java.sql.Timestamp.from(java.time.Instant.now());support.changed(mapper.updateGeneration(retired,expected));}}
            if(old==null)mapper.insertDocument(row);else support.changed(mapper.updateDocument(row,old.version));
            ensureVersion(id,owner,resource,data,source);
            // previousIndex只是旧索引/状态checkpoint；真实历史版本由独立记录随后导入并在FK阶段核验。
            if(!Values.text(active,"collection").isBlank()&&!activeName.isBlank())ensureGeneration(id,activeName,active,"ACTIVE",source);
            return document(row);
        });
    }
    private RecordDocument writeDocumentVersion(String id,String owner,String resource,Map<String,Object> data,boolean create,LegacyRecord source) {
        String documentId=Values.text(data,"id");
        return support.locked("knowledge-document:"+documentId,()->{
            DocumentVersionRow old=version(documentId,Values.number(data,"sourceVersion",1));
            if(source!=null&&old!=null&&!id.equals(old.id)){support.changed(mapper.rekeyDocumentVersion(old.id,id));old.id=id;}
            DocumentVersionRow row=versionRow(id,documentId,owner,resource,data);if(old!=null)row.id=old.id;
            immutableFile(old,row);prepare(row,old,create,source);
            if(old==null)mapper.insertDocumentVersion(row);else support.changed(mapper.updateDocumentVersion(row,old.version));
            String generation=Values.text(data,"activeGeneration",Values.text(data,"collection").isBlank()?"":Values.text(data,"jobId"));if(!generation.isBlank())ensureGeneration(documentId,generation,data,"HISTORICAL",source);
            return documentVersion(row);
        });
    }
    private RecordDocument writeChunk(String id,String owner,String resource,Map<String,Object> data,boolean create,LegacyRecord source) {
        String doc=Values.text(data,"documentId"),gen=Values.text(data,"generation");
        return support.locked("knowledge-document:"+doc,()->{
            ChunkRow old=mapper.findChunk(id),row=new ChunkRow();row.id=id;prepare(row,old,create,source);row.ownerPrincipalId=owner;row.knowledgeResourceId=resource;
            row.documentId=doc;row.documentVersion=Values.number(data,"sourceVersion",1);row.generationId=generationId(doc,gen);row.fileId=Values.text(data,"fileId");row.ordinal=(int)Values.number(data,"ordinal",0);
            row.pageNumber = data.get("page") instanceof Number n ? n.intValue() : null;
            row.sourceLocation = Values.text(data, "location");
            row.content = Values.text(data, "text");
            row.chunkRole = nullable(Values.text(data, "chunkRole"));
            row.parentChunkId = nullable(Values.text(data, "parentChunkId"));
            if(version(doc,row.documentVersion)==null)throw new ApiException(409,"LEGACY_SOURCE_VERSION_MISSING","切片引用的文档来源版本缺失: "+doc+":"+row.documentVersion);
            if(mapper.findGeneration(row.generationId)==null){Map<String,Object> g=new LinkedHashMap<>();g.put("sourceVersion",row.documentVersion);g.put("jobId",gen);ensureGeneration(doc,gen,g,"BUILDING",source);}
            if(old==null)mapper.insertChunk(row);else support.changed(mapper.updateChunk(row,old.version));return chunk(row);
        });
    }
    private RecordDocument writeJob(String id,String owner,String resource,Map<String,Object> data,boolean create,LegacyRecord source) {
        return support.locked("knowledge-job:"+id,()->{
            JobRow old=mapper.findJob(id),row=new JobRow();row.id=id;prepare(row,old,create,source);row.ownerPrincipalId=owner;row.knowledgeResourceId=nullable(resource);row.sourceDocumentId=nullable(Values.text(data,"documentId"));
            DocumentRow doc=row.sourceDocumentId==null?null:mapper.findDocument(row.sourceDocumentId);row.documentId=doc==null?null:doc.id;if(doc!=null){DocumentVersionRow sourceVersion=version(doc.id,doc.sourceVersion);row.sourceFileId=sourceVersion==null?null:sourceVersion.fileId;}
            row.operation=Values.text(data,"kind");row.jobStatus=Values.text(data,"status");row.stage=Values.text(data,"stage");row.attempts=(int)Values.number(data,"attempts",0);row.errorCode=nullable(Values.text(data,"errorCode"));row.errorMessage=nullable(Values.text(data,"error"));row.updatedStageAt=support.timestamp(Values.text(data,"updatedAt"));row.sourceUpdatedAtText=checkpointText(data,"updatedAt");row.sourceCreatedAt=support.timestamp(Values.text(data,"createdAt"));row.sourceCreatedAtText=checkpointText(data,"createdAt");
            Map<String, Object> details = Values.object(data, "details"), config = Values.object(details, "indexConfig");
            row.cleanupCollection = nullable(Values.text(details, "pendingCollection"));
            row.vectorType = nullable(Values.text(config, "vectorType"));
            row.vectorEndpoint = nullable(Values.text(config, "qdrantUrl"));
            row.vectorCredentialRef = nullable(Values.text(config, "qdrantCredentialRef"));
            Map<String, Object> options = new LinkedHashMap<>();
            if (details.containsKey("indexes")) options.put("indexes", details.get("indexes"));
            // 解析器的外部任务标识及标准参数属于任务专用选项，不保存正文或连接密钥。
            if (details.containsKey("parser")) options.put("parser", details.get("parser"));
            if (Boolean.TRUE.equals(details.get(SCHEDULED_INVESTMENT_INDEX)))
                options.put(SCHEDULED_INVESTMENT_INDEX, true);
            row.operationOptionsJson = support.json(options);
            if(doc!=null&&"INDEX".equals(row.operation)){
                row.generationId=generationId(doc.id,id);GenerationRow known=mapper.findGeneration(row.generationId);
                // 历史任务若既无代次/切片又不是当前任务，只保留原标识和清理目标，不猜它的来源版本。
                if(source!=null&&known==null&&!id.equals(doc.latestJobId))row.generationId=null;
                else{Map<String,Object> g=new LinkedHashMap<>();g.put("sourceVersion",known==null?doc.sourceVersion:known.sourceVersion);g.put("jobId",id);g.put("activeGeneration",id);if(row.cleanupCollection!=null)g.put("collection",row.cleanupCollection);g.put("indexConfig",config);
                    ensureGeneration(doc.id,id,g,"BUILDING",source);}
                GenerationRow indexed=row.generationId==null?null:mapper.findGeneration(row.generationId);row.embeddingRevisionId=indexed==null?null:indexed.embeddingRevisionId;
                DocumentVersionRow dv=indexed==null?null:version(doc.id,indexed.sourceVersion);row.sourceFileId=dv==null?null:dv.fileId;
            }
            if(old==null)mapper.insertJob(row);else support.changed(mapper.updateJob(row,old.version));return job(row);
        });
    }
    private void ensureVersion(String doc,String owner,String resource,Map<String,Object> data,LegacyRecord source) {
        if(Values.text(data,"fileId").isBlank())throw new ApiException(409,"LEGACY_SOURCE_FILE_MISSING","文档来源缺少fileId: "+doc);
        long number=Values.number(data,"sourceVersion",1);DocumentVersionRow old=version(doc,number);
        DocumentVersionRow row=versionRow(old==null?doc+":"+number:old.id,doc,owner,resource,data);immutableFile(old,row);
        if(old!=null){if(source==null)support.updated(row,old);else{row.version=old.version;row.statusCd=old.statusCd;row.createdAt=old.createdAt;row.updatedAt=old.updatedAt;}support.changed(mapper.updateDocumentVersion(row,old.version));}
        else{if(source==null)support.initialize(row);else{support.initialize(row,source);row.id=doc+":"+number;}mapper.insertDocumentVersion(row);}
    }
    private DocumentVersionRow versionRow(String id,String doc,String owner,String resource,Map<String,Object> data) {
        DocumentVersionRow r=new DocumentVersionRow();r.id=id;r.documentId=doc;r.ownerPrincipalId=owner;r.knowledgeResourceId=resource;r.sourceVersion=Values.number(data,"sourceVersion",1);r.fileId=Values.text(data,"fileId");r.name=Values.text(data,"name");r.sourceStatus=Values.text(data,"status");r.sourceJobId=nullable(Values.text(data,"jobId"));r.sourceCollection=nullable(Values.text(data,"collection"));r.sourceEmbeddingModelId=nullable(Values.text(data,"embeddingModelId"));r.sourceChunkCount=(int)Values.number(data,"chunkCount",0);r.sourceErrorCode=nullable(Values.text(data,"errorCode"));r.sourceErrorMessage=nullable(Values.text(data,"error"));r.sourceCreatedAt=support.timestamp(Values.text(data,"createdAt"));r.sourceCreatedAtText=checkpointText(data,"createdAt");r.sourceIndexSettingsPresent=data.containsKey("indexSettings");r.sourceGenerationId=nullable(Values.text(data,"activeGeneration",Values.text(data,"collection").isBlank()?"":Values.text(data,"jobId")));return r;
    }
    private void ensureGeneration(String documentId,String original,Map<String,Object> data,String status,LegacyRecord source) {
        String id=generationId(documentId,original);GenerationRow old=mapper.findGeneration(id),r=new GenerationRow();r.id=id;
        if(old==null){if(source==null)support.initialize(r);else{support.initialize(r,source);r.id=id;}}
        else{if(source==null)support.updated(r,old);else{r.version=old.version;r.statusCd=old.statusCd;r.createdAt=old.createdAt;r.updatedAt=old.updatedAt;}}
        r.documentId=documentId;r.originalGenerationId=original;r.sourceVersion=Values.number(data,"sourceVersion",old==null?1:old.sourceVersion);r.jobId=old==null?nullable(original):old.jobId;
        r.collectionName=nullable(Values.text(data,"collection",old==null?"":Objects.requireNonNullElse(old.collectionName,"")));r.generationStatus=old!=null&&"ACTIVE".equals(old.generationStatus)&&!"ACTIVE".equals(status)?old.generationStatus:status;
        r.embeddingModelId=nullable(Values.text(data,"embeddingModelId",old==null?"":Objects.requireNonNullElse(old.embeddingModelId,"")));r.embeddingRevisionId=old==null?null:old.embeddingRevisionId;r.embeddingModelVersion=number(data,"embeddingModelVersion",old==null?null:old.embeddingModelVersion);if(r.embeddingModelId!=null&&r.embeddingModelVersion!=null)r.embeddingRevisionId=assets.resolvePublishedRevisionId(r.embeddingModelId,r.embeddingModelVersion);r.vectorDimension=old==null?null:old.vectorDimension;
        Map<String,Object> config=Values.object(data,"indexConfig"),settings=Values.object(data,"indexSettings");
        r.vectorType = config.containsKey("vectorType") ? nullable(Values.text(config, "vectorType")) : old == null ? null : old.vectorType;
        r.vectorEndpoint=nullable(Values.text(config,"qdrantUrl",old==null?"":Objects.requireNonNullElse(old.vectorEndpoint,"")));r.vectorCredentialRef=nullable(Values.text(config,"qdrantCredentialRef",old==null?"":Objects.requireNonNullElse(old.vectorCredentialRef,"")));
        r.chunkSize=settings.get("chunkSize") instanceof Number n?n.intValue():old==null?null:old.chunkSize;r.chunkOverlap=settings.get("chunkOverlap") instanceof Number n?n.intValue():old==null?null:old.chunkOverlap;
        r.chunkStrategy = settings.containsKey("chunkStrategy") ? nullable(Values.text(settings, "chunkStrategy")) : old == null ? null : old.chunkStrategy;
        r.parentChunkSize = settings.containsKey("parentChunkSize") ? (settings.get("parentChunkSize") instanceof Number n ? n.intValue() : null) : old == null ? null : old.parentChunkSize;
        Map<String,Object> parser=new LinkedHashMap<>();if(settings.containsKey("ocrModelId"))parser.put("ocrModelId",settings.get("ocrModelId"));else if(old!=null)parser=support.object(old.parserOptionsJson);r.parserOptionsJson=support.json(parser);r.chunkCount=(int)Values.number(data,"chunkCount",old==null?0:old.chunkCount);r.activatedAt=old==null?null:old.activatedAt;
        if("ACTIVE".equals(status)&&r.activatedAt==null)r.activatedAt=source==null?java.sql.Timestamp.from(java.time.Instant.now()):java.sql.Timestamp.from(source.updatedAt());
        if(old==null)mapper.insertGeneration(r);else support.changed(mapper.updateGeneration(r,old.version));
    }
    private RecordDocument document(DocumentRow row) {
        DocumentVersionRow source = version(row.id, row.sourceVersion);
        GenerationRow generation = row.activeGenerationId == null ? null : mapper.findGeneration(row.activeGenerationId);
        return support.document("knowledge-document", row, row.ownerPrincipalId, row.knowledgeResourceId,
                documentData(row, source, generation));
    }

    private Map<String, Object> documentData(DocumentRow row, DocumentVersionRow source, GenerationRow generation) {
        Map<String, Object> data = source == null ? new LinkedHashMap<>() : versionData(source);
        data.put("id",row.id);data.put("resourceId",row.knowledgeResourceId);data.put("name",row.name);data.put("sourceVersion",row.sourceVersion);data.put("status",row.documentStatus);data.put("jobId",empty(row.latestJobId));data.put("errorCode",empty(row.errorCode));data.put("error",empty(row.errorMessage));data.put("createdAt",row.sourceCreatedAtText==null?support.instant(row.sourceCreatedAt):row.sourceCreatedAtText);
        data.put("collection","");data.put("embeddingModelId",empty(row.documentEmbeddingModelId));data.put("chunkCount",row.documentChunkCount==null?0:row.documentChunkCount);
        if(generation!=null&&Boolean.TRUE.equals(row.currentIndexActive))data.putAll(generationData(generation));
        // 字段缺失与显式空对象保持独立，历史代次配置不能给原投影补默认值。
        if(!Boolean.TRUE.equals(row.documentIndexSettingsPresent))data.remove("indexSettings");else data.putIfAbsent("indexSettings",new LinkedHashMap<>());
        if(row.previousIndexFields!=null)data.put("previousIndex", previousIndex(row));
        return data;
    }
    /** 保存封闭字段集合的checkpoint；不据索引快照生成文件/名称/状态等来源事实。 */
    private void savePreviousIndex(DocumentRow row,Map<String,Object> document) {
        if(!document.containsKey("previousIndex"))return;
        Map<String,Object> previous=Values.object(document,"previousIndex");row.previousIndexFields=0L;
        for(int i=0;i<PREVIOUS_FIELDS.size();i++){String field=PREVIOUS_FIELDS.get(i);boolean present;
            if(field.endsWith(":null")){String key=field.substring(0,field.length()-5);present=previous.containsKey(key)&&previous.get(key)==null;}
            else if(field.contains(".")){int dot=field.indexOf('.');present=Values.object(previous,field.substring(0,dot)).containsKey(field.substring(dot+1));}
            else present=previous.containsKey(field);
            if(present)row.previousIndexFields|=1L<<i;}
        row.previousId=checkpointText(previous,"id");row.previousResourceId=checkpointText(previous,"resourceId");row.previousFileId=checkpointText(previous,"fileId");row.previousName=checkpointText(previous,"name");row.previousSourceVersion=number(previous,"sourceVersion",null);
        row.previousStatus=checkpointText(previous,"status");row.previousJobId=checkpointText(previous,"jobId");row.previousCollection=checkpointText(previous,"collection");row.previousEmbeddingModelId=checkpointText(previous,"embeddingModelId");row.previousChunkCount=checkpointInteger(previous,"chunkCount");row.previousErrorCode=checkpointText(previous,"errorCode");row.previousErrorMessage=checkpointText(previous,"error");row.previousCreatedAt=checkpointText(previous,"createdAt");row.previousActiveGeneration=checkpointText(previous,"activeGeneration");row.previousEmbeddingModelVersion=number(previous,"embeddingModelVersion",null);
        Map<String, Object> config = Values.object(previous, "indexConfig"), settings = Values.object(previous, "indexSettings");
        row.previousVectorType = checkpointText(config, "vectorType");
        row.previousVectorEndpoint = checkpointText(config, "qdrantUrl");
        row.previousVectorCredentialRef = checkpointText(config, "qdrantCredentialRef");
        row.previousChunkSize = checkpointInteger(settings, "chunkSize");
        row.previousChunkOverlap = checkpointInteger(settings, "chunkOverlap");
        row.previousChunkStrategy = checkpointText(settings, "chunkStrategy");
        row.previousOcrModelId = checkpointText(settings, "ocrModelId");
        row.previousParentChunkSize = checkpointInteger(settings, "parentChunkSize");
    }
    /** 按原字段存在性还原完整或精简checkpoint，不用当前文档或历史版本补齐缺失字段。 */
    private Map<String,Object> previousIndex(DocumentRow row) {
        Map<String,Object> result=new LinkedHashMap<>();Object[] values={row.previousId,row.previousResourceId,row.previousFileId,row.previousName,row.previousSourceVersion,row.previousStatus,row.previousJobId,row.previousCollection,row.previousEmbeddingModelId,row.previousChunkCount,row.previousErrorCode,row.previousErrorMessage,row.previousCreatedAt,row.previousActiveGeneration,row.previousEmbeddingModelVersion};
        for(int i=0;i<values.length;i++)if(hasPrevious(row,i))result.put(PREVIOUS_FIELDS.get(i),values[i]);
        if (hasPrevious(row, 15)) {
            Map<String, Object> config = new LinkedHashMap<>();
            if (hasPrevious(row, 16)) config.put("qdrantUrl", row.previousVectorEndpoint);
            if (hasPrevious(row, 17)) config.put("qdrantCredentialRef", row.previousVectorCredentialRef);
            if (hasPrevious(row, 25)) config.put("vectorType", row.previousVectorType);
            result.put("indexConfig", hasPrevious(row, 22) ? null : config);
        }
        if (hasPrevious(row, 18)) {
            Map<String, Object> settings = new LinkedHashMap<>();
            if (hasPrevious(row, 19)) settings.put("chunkSize", row.previousChunkSize);
            if (hasPrevious(row, 20)) settings.put("chunkOverlap", row.previousChunkOverlap);
            if (hasPrevious(row, 21)) settings.put("ocrModelId", row.previousOcrModelId);
            if (hasPrevious(row, 24)) settings.put("chunkStrategy", row.previousChunkStrategy);
            if (hasPrevious(row, 26)) settings.put("parentChunkSize", row.previousParentChunkSize);
            result.put("indexSettings", hasPrevious(row, 23) ? null : settings);
        }
        return result;
    }
    private static boolean hasPrevious(DocumentRow row,int field){return (row.previousIndexFields&(1L<<field))!=0;}
    private static String checkpointText(Map<String,Object> data,String field){return data.get(field) instanceof String value?value:null;}
    private static Integer checkpointInteger(Map<String,Object> data,String field){return data.get(field) instanceof Number value?value.intValue():null;}
    private RecordDocument documentVersion(DocumentVersionRow row) {Map<String,Object> data=versionData(row);if(row.sourceGenerationId!=null){GenerationRow g=mapper.findGeneration(generationId(row.documentId,row.sourceGenerationId));if(g!=null)data.putAll(generationData(g));}if(!Boolean.TRUE.equals(row.sourceIndexSettingsPresent))data.remove("indexSettings");else data.putIfAbsent("indexSettings",new LinkedHashMap<>());return support.document("knowledge-document-version",row,row.ownerPrincipalId,row.knowledgeResourceId,data);}
    private Map<String,Object> versionData(DocumentVersionRow r) {Map<String,Object>d=new LinkedHashMap<>();d.put("id",r.documentId);d.put("resourceId",r.knowledgeResourceId);d.put("sourceVersion",r.sourceVersion);d.put("fileId",r.fileId);d.put("name",r.name);d.put("status",empty(r.sourceStatus));d.put("jobId",empty(r.sourceJobId));d.put("collection",empty(r.sourceCollection));d.put("embeddingModelId",empty(r.sourceEmbeddingModelId));d.put("chunkCount",r.sourceChunkCount==null?0:r.sourceChunkCount);d.put("errorCode",empty(r.sourceErrorCode));d.put("error",empty(r.sourceErrorMessage));d.put("createdAt",r.sourceCreatedAtText==null?support.instant(r.sourceCreatedAt):r.sourceCreatedAtText);return d;}

    private Map<String, Object> generationData(GenerationRow r) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("activeGeneration", r.originalGenerationId);
        d.put("sourceVersion", r.sourceVersion);
        d.put("collection", empty(r.collectionName));
        d.put("embeddingModelId", empty(r.embeddingModelId));
        if (r.embeddingModelVersion != null) d.put("embeddingModelVersion", r.embeddingModelVersion);
        d.put("chunkCount", r.chunkCount);
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("qdrantUrl", empty(r.vectorEndpoint));
        c.put("qdrantCredentialRef", empty(r.vectorCredentialRef));
        if (r.vectorType != null) c.put("vectorType", r.vectorType);
        d.put("indexConfig", c);
        Map<String, Object> s = support.object(r.parserOptionsJson);
        if (r.chunkSize != null) s.put("chunkSize", r.chunkSize);
        if (r.chunkOverlap != null) s.put("chunkOverlap", r.chunkOverlap);
        if (r.chunkStrategy != null) s.put("chunkStrategy", r.chunkStrategy);
        if (r.parentChunkSize != null) s.put("parentChunkSize", r.parentChunkSize);
        d.put("indexSettings", s);
        return d;
    }

    private RecordDocument chunk(ChunkRow r) {
        GenerationRow g = mapper.findGeneration(r.generationId);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("id", r.id);
        d.put("resourceId", r.knowledgeResourceId);
        d.put("documentId", r.documentId);
        d.put("fileId", r.fileId);
        d.put("sourceVersion", r.documentVersion);
        d.put("generation", g == null ? r.generationId : g.originalGenerationId);
        d.put("ordinal", r.ordinal);
        d.put("page", r.pageNumber);
        d.put("location", r.sourceLocation);
        d.put("text", r.content);
        if (r.chunkRole != null) d.put("chunkRole", r.chunkRole);
        if (r.parentChunkId != null) d.put("parentChunkId", r.parentChunkId);
        return support.document("knowledge-chunk", r, r.ownerPrincipalId, r.knowledgeResourceId, d);
    }

    private RecordDocument job(JobRow r) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("id", r.id);
        d.put("resourceId", empty(r.knowledgeResourceId));
        d.put("documentId", empty(r.sourceDocumentId));
        d.put("ownerId", r.ownerPrincipalId);
        d.put("kind", r.operation);
        d.put("status", r.jobStatus);
        d.put("stage", r.stage);
        d.put("attempts", r.attempts);
        d.put("errorCode", empty(r.errorCode));
        d.put("error", empty(r.errorMessage));
        d.put("createdAt", r.sourceCreatedAtText == null ? support.instant(r.sourceCreatedAt) : r.sourceCreatedAtText);
        d.put("updatedAt", r.sourceUpdatedAtText == null ? support.instant(r.updatedStageAt) : r.sourceUpdatedAtText);
        Map<String, Object> details = support.object(r.operationOptionsJson);
        if (r.cleanupCollection != null) details.put("pendingCollection", r.cleanupCollection);
        if (r.vectorType != null || r.vectorEndpoint != null || r.vectorCredentialRef != null) {
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("qdrantUrl", empty(r.vectorEndpoint));
            c.put("qdrantCredentialRef", empty(r.vectorCredentialRef));
            if (r.vectorType != null) c.put("vectorType", r.vectorType);
            details.put("indexConfig", c);
        }
        d.put("details", details);
        return support.document("knowledge-job", r, r.ownerPrincipalId, r.knowledgeResourceId, d);
    }
    private DocumentVersionRow version(String doc,long version) {return mapper.findDocumentVersionByNumber(doc,version);}
    private void immutableFile(DocumentVersionRow old,DocumentVersionRow next) {if(old!=null&&(!Objects.equals(old.fileId,next.fileId)||!Objects.equals(old.name,next.name)))throw new ApiException(409,"SOURCE_VERSION_CONFLICT","同一来源版本的文件或名称不一致");}
    private void prepare(DomainRow row,DomainRow old,boolean create,LegacyRecord source) {if(source!=null){support.initialize(row,source);return;}if(old!=null){if(create)throw new ApiException(409,"CONFLICT","记录已存在");if(!"VALID".equals(old.statusCd))throw new ApiException(409,"DELETED_RECORD","已删除记录不可隐式恢复");support.updated(row,old);}else support.initialize(row);}
    private static <T extends DomainRow> Optional<T> valid(T r){return r==null||!"VALID".equals(r.statusCd)?Optional.empty():Optional.of(r);}
    private static RecordDocument required(Optional<RecordDocument> r){return r.orElseThrow(()->new ApiException(404,"NOT_FOUND","记录不存在或已删除"));}
    private static String nullable(String v){return v==null||v.isBlank()?null:v;}
    private static String empty(String v){return v==null?"":v;}
    private static Long number(Map<String,Object>d,String k,Long fallback){return d.get(k) instanceof Number n?n.longValue():fallback;}
    private void validateLegacy(LegacyRecord s){Set<String> fields=switch(s.kind()){
        case "knowledge-document","knowledge-document-version" -> Set.of("id","resourceId","fileId","name","sourceVersion","status","jobId","collection","embeddingModelId","chunkCount","errorCode","error","createdAt","previousIndex","activeGeneration","embeddingModelVersion","indexConfig","indexSettings");
        case "knowledge-chunk" ->
                Set.of("id", "resourceId", "documentId", "fileId", "sourceVersion", "generation", "ordinal", "page", "location", "text", "chunkRole", "parentChunkId");
        case "knowledge-job" -> Set.of("id","resourceId","documentId","ownerId","kind","status","stage","attempts","errorCode","error","createdAt","updatedAt","details");default -> Set.of();};unknown(s.data(),fields,s.kind()+"/"+s.id());
        if(!"knowledge-document-version".equals(s.kind())&&s.data().containsKey("id")&&!s.id().equals(Values.text(s.data(),"id")))throw new ApiException(409,"LEGACY_ID_CONFLICT",s.kind()+"/"+s.id()+" 投影ID不一致");
        if(s.data().containsKey("resourceId")&&!Objects.equals(s.resourceId(),Values.text(s.data(),"resourceId")))throw new ApiException(409,"LEGACY_RESOURCE_CONFLICT",s.kind()+"/"+s.id()+" 资源ID不一致");
        if("knowledge-chunk".equals(s.kind())&&Values.text(s.data(),"generation").isBlank())throw new ApiException(409,"LEGACY_GENERATION_UNRESOLVED",s.id()+" 切片缺少代次");
        validateIndex(s.data(),s.id());Map<String,Object> previous=Values.object(s.data(),"previousIndex");if(!previous.isEmpty()){unknown(previous,fields,s.id()+" previousIndex");validateIndex(previous,s.id());}
        Map<String, Object> details = Values.object(s.data(), "details");
        unknown(details, Set.of("pendingCollection", "indexConfig", "indexes"), s.id() + " details");
        unknown(Values.object(details, "indexConfig"), Set.of("vectorType", "qdrantUrl", "qdrantCredentialRef"), s.id() + " details.indexConfig");
        Object indexes = details.get("indexes");
        if (indexes instanceof List<?> list) for (Object item : list) {
            Map<String, Object> index = support.map(item);
            unknown(index, Set.of("collection", "config"), s.id() + " cleanup index");
            unknown(Values.object(index, "config"), Set.of("vectorType", "qdrantUrl", "qdrantCredentialRef"), s.id() + " cleanup config");
        }
    }

    private void validateIndex(Map<String, Object> data, String id) {
        if (!Values.text(data, "collection").isBlank() && Values.text(data, "activeGeneration", Values.text(data, "jobId")).isBlank())
            throw new ApiException(409, "LEGACY_GENERATION_UNRESOLVED", id + " 集合缺少确定代次标识");
        unknown(Values.object(data, "indexConfig"), Set.of("vectorType", "qdrantUrl", "qdrantCredentialRef"), id + " indexConfig");
        unknown(Values.object(data, "indexSettings"), Set.of("chunkSize", "chunkOverlap", "chunkStrategy", "parentChunkSize", "ocrModelId"), id + " indexSettings");
    }
    private static void unknown(Map<String,Object> data,Set<String> allowed,String id){Set<String> extra=new TreeSet<>(data.keySet());extra.removeAll(allowed);if(!extra.isEmpty())throw new ApiException(409,"LEGACY_FIELDS_UNMAPPED",id+" 未映射字段: "+extra);}
    /** 声明本领域四种旧记录，代次是结构化派生实体而非旧kind。 */
    @Override public Set<String> kinds(){return Set.of("knowledge-document","knowledge-document-version","knowledge-chunk","knowledge-job");}
    /** 无模型/向量调用地导入源记录；保留ID、行版本、墓碑及原时间。 */
    @Override public void importRecord(LegacyRecord s){validateLegacy(s);switch(s.kind()){
        case "knowledge-document" -> writeDocument(s.id(),s.ownerId(),s.resourceId(),s.data(),false,s);
        case "knowledge-document-version" -> writeDocumentVersion(s.id(),s.ownerId(),s.resourceId(),s.data(),false,s);
        case "knowledge-chunk" -> writeChunk(s.id(),s.ownerId(),s.resourceId(),s.data(),false,s);
        case "knowledge-job" -> writeJob(s.id(),s.ownerId(),s.resourceId(),s.data(),false,s);
        default -> throw new ApiException(400,"LEGACY_KIND_UNSUPPORTED","不是知识领域源记录");}}
    /** 读取已在SQL限定范围的一页或兼容数组，投影不再截取记录。 */
    public List<RecordDocument> queryDocuments(Query query) { return mapper.queryDocuments(query).stream().map(this::document).toList(); }
    /** 按与页面相同的权限和筛选条件计数。 */
    public long countDocuments(Query query) { return mapper.countDocuments(query); }
    /** 读取已在SQL限定范围的一页或兼容数组，投影不再截取记录。 */
    public List<RecordDocument> queryDocumentVersions(Query query) { return mapper.queryDocumentVersions(query).stream().map(this::documentVersion).toList(); }
    /** 按与页面相同的权限和筛选条件计数。 */
    public long countDocumentVersions(Query query) { return mapper.countDocumentVersions(query); }
    /** 读取已在SQL限定范围的一页或兼容数组，投影不再截取记录。 */
    public List<RecordDocument> queryChunks(Query query) { return mapper.queryChunks(query).stream().map(this::chunk).toList(); }
    /** 按与页面相同的权限和筛选条件计数。 */
    public long countChunks(Query query) { return mapper.countChunks(query); }
    /** 读取已在SQL限定范围的一页或兼容数组，投影不再截取记录。 */
    public List<RecordDocument> queryJobs(Query query) { return mapper.queryJobs(query).stream().map(this::job).toList(); }
    /** 按与页面相同的权限和筛选条件计数。 */
    public long countJobs(Query query) { return mapper.countJobs(query); }
}
