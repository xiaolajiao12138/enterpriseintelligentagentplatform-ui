package com.shenzhenenergy.newplatform.persistence.graph;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.persistence.assets.AssetData;
import com.shenzhenenergy.newplatform.persistence.graph.GraphRows.*;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeData;
import com.shenzhenenergy.newplatform.persistence.shared.*;
import org.springframework.stereotype.Component;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** 图谱十张固定实体/关系表；来源类型、快照及历史版本均显式保存。 */
@Component
public final class GraphData implements LegacyImportHandler {
    private final GraphMapper mapper;
    private final KnowledgeData knowledge;
    private final AssetData assets;
    private final PersistenceSupport support;
    /** 抽取投影只记录这些固定字段的存在性，旧早期失败记录不补造ID/来源/时间。 */
    private static final List<String> EXTRACTION_FIELDS=List.of("id","resourceId","status","createdAt","completedAt","sourceIds","sourceVersions","sourceHash","modelId","modelVersion","extractionId","code","message","errorCode","error");
    /** 通过知识与资源领域解析已有事实，不从当前配置猜历史版本。 */
    public GraphData(GraphMapper mapper,KnowledgeData knowledge,AssetData assets,PersistenceSupport support) {this.mapper=mapper;this.knowledge=knowledge;this.assets=assets;this.support=support;}

    /** 查询显式文本来源；文档来源仍由知识文档接口提供。 */
    public Optional<RecordDocument> findSource(String id){return valid(mapper.findSource(id)).filter(r->"TEXT".equals(r.sourceKind)).map(this::source);}
    /** 读取文本来源。 */
    public RecordDocument getSource(String id){return required(findSource(id));}
    /** 管理用途列出文本来源。 */
    public List<RecordDocument> listSources(){Query q=new Query();q.sourceKind="TEXT";return mapper.listSources(q).stream().map(this::source).toList();}
    /** 按图谱过滤文本来源。 */
    public List<RecordDocument> sourcesByGraph(String graphId){Query q=query(graphId);q.sourceKind="TEXT";return mapper.listSources(q).stream().map(this::source).toList();}
    /** 文本去重通过固定图谱/hash列查询。 */
    public Optional<RecordDocument> findTextSourceByHash(String graphId,String hash){Query q=query(graphId);q.sourceKind="TEXT";q.contentHash=hash;return mapper.listSources(q).stream().findFirst().map(this::source);}
    /** 新建显式文本来源。 */
    public RecordDocument createSource(String id,String owner,String graph,Map<String,Object> data){return writeSource(id,owner,graph,data,true,null);}
    /** 更新文本来源，历史快照不随之变化。 */
    public RecordDocument saveSource(String id,String owner,String graph,Map<String,Object> data){return writeSource(id,owner,graph,data,false,null);}
    /** 保留文本来源墓碑。 */
    public void deleteSource(String id){support.locked("graph-source:"+id,()->{mapper.deleteSource(id);return null;});}

    /** 按ID查询当前有效实体。 */
    public Optional<RecordDocument> findEntity(String id){return valid(mapper.findEntity(id)).map(this::entity);}
    /** 读取当前实体。 */
    public RecordDocument getEntity(String id){return required(findEntity(id));}
    /** 管理用途列出实体。 */
    public List<RecordDocument> listEntities(){return mapper.listEntitys(new Query()).stream().map(this::entity).toList();}
    /** 按图谱加载实体，避免跨图全量扫描。 */
    public List<RecordDocument> entitiesByGraph(String graph){return entitiesByGraph(graph,Map.of());}
    /** 名称/类型筛选在SQL执行；来源授权仍由现有业务层判断。 */
    public List<RecordDocument> entitiesByGraph(String graph,Map<String,Object> filters){Query q=query(graph);q.entityName=Values.text(filters,"entityName").strip();q.entityType=Values.text(filters,"entityType").strip();return mapper.listEntitys(q).stream().map(this::entity).toList();}
    /** 新实体及当前版本/来源关系原子提交。 */
    public RecordDocument createEntity(String id,String owner,String graph,Map<String,Object> data){return writeEntity(id,owner,graph,data,true,null);}
    /** 保存实体及明确版本，不重写旧版本来源。 */
    public RecordDocument saveEntity(String id,String owner,String graph,Map<String,Object> data){return writeEntity(id,owner,graph,data,false,null);}
    /** 删除当前实体，版本仍可追溯。 */
    public void deleteEntity(String id){support.locked("graph-entity:"+id,()->{mapper.deleteEntity(id);return null;});}

    /** 查询有效关系。 */
    public Optional<RecordDocument> findRelation(String id){return valid(mapper.findRelation(id)).map(this::relation);}
    /** 读取有效关系。 */
    public RecordDocument getRelation(String id){return required(findRelation(id));}
    /** 管理用途列出关系。 */
    public List<RecordDocument> listRelations(){return mapper.listRelations(new Query()).stream().map(this::relation).toList();}
    /** SQL限定图谱。 */
    public List<RecordDocument> relationsByGraph(String graph){return relationsByGraph(graph,Map.of());}
    /** 按图谱、名称和类型筛选关系。 */
    public List<RecordDocument> relationsByGraph(String graph,Map<String,Object> filters){Query q=query(graph);q.relationName=Values.text(filters,"relationName").strip();q.relationType=Values.text(filters,"relationType").strip();return mapper.listRelations(q).stream().map(this::relation).toList();}
    /** 邻接查询只扫描本图指定端点。 */
    public List<RecordDocument> relationsByEndpoint(String graph,String entityId){Query q=query(graph);q.endpointId=entityId;return mapper.listRelations(q).stream().map(this::relation).toList();}
    /** 新增关系及固定端点版本。 */
    public RecordDocument createRelation(String id,String owner,String graph,Map<String,Object> data){return writeRelation(id,owner,graph,data,true,null);}
    /** 保存关系，历史端点不漂移。 */
    public RecordDocument saveRelation(String id,String owner,String graph,Map<String,Object> data){return writeRelation(id,owner,graph,data,false,null);}
    /** 保留当前关系墓碑。 */
    public void deleteRelation(String id){support.locked("graph-relation:"+id,()->{mapper.deleteRelation(id);return null;});}

    /** 兼容旧版本ID，只在实体/关系两个固定版本表查找。 */
    public Optional<RecordDocument> findGraphVersion(String id){EntityVersionRow e=mapper.findEntityVersion(id);RelationVersionRow r=mapper.findRelationVersion(id);if(valid(e).isPresent()&&Boolean.TRUE.equals(e.archived)&&valid(r).isPresent()&&Boolean.TRUE.equals(r.archived))throw new ApiException(409,"GRAPH_VERSION_AMBIGUOUS","版本ID同时对应实体和关系");if(valid(e).isPresent()&&Boolean.TRUE.equals(e.archived))return Optional.of(entityVersion(e));if(valid(r).isPresent()&&Boolean.TRUE.equals(r.archived))return Optional.of(relationVersion(r));return Optional.empty();}
    /** 读取旧GraphVersion投影。 */
    public RecordDocument getGraphVersion(String id){return required(findGraphVersion(id));}
    /** 列出明确归档的两个版本类型，不把当前补齐快照冒充用户历史操作。 */
    public List<RecordDocument> listGraphVersions(){return graphVersions(null);}
    /** 版本列表在SQL限制图谱。 */
    public List<RecordDocument> graphVersionsByGraph(String graph){return graphVersions(graph);}
    /** SQL先合并和分页两个版本表，之后只读取本页固定引用的正文及来源。 */
    public List<RecordDocument> queryGraphVersions(Query query) {
        return mapper.queryGraphVersions(query).stream().map(ref -> "ENTITY".equals(ref.versionKind)
                ? entityVersion(mapper.findEntityVersion(ref.id)) : relationVersion(mapper.findRelationVersion(ref.id))).toList();
    }
    /** 版本总数使用与页面一致的来源授权条件。 */
    public long countGraphVersions(Query query) { return mapper.countGraphVersions(query); }
    /** 创建已有实体或关系的归档，按现有端点字段封闭分流。 */
    public RecordDocument createGraphVersion(String id,String owner,String graph,Map<String,Object> data){return writeGraphVersion(id,owner,graph,data,true,null);}
    /** 保存归档，只有两种已存在的对象形态可以进入版本表。 */
    public RecordDocument saveGraphVersion(String id,String owner,String graph,Map<String,Object> data){return writeGraphVersion(id,owner,graph,data,false,null);}
    /** 逻辑删除兼容版本，明确查定类型后更新对应表。 */
    public void deleteGraphVersion(String id){support.locked("graph-version:"+id,()->{var old=getGraphVersion(id);if(isRelation(old.data()))mapper.deleteRelationVersion(id);else mapper.deleteEntityVersion(id);return null;});}

    /** 查询抽取状态和固定来源。 */
    public Optional<RecordDocument> findExtraction(String id){return valid(mapper.findExtraction(id)).map(this::extraction);}
    /** 读取抽取记录。 */
    public RecordDocument getExtraction(String id){return required(findExtraction(id));}
    /** 管理用途列出抽取。 */
    public List<RecordDocument> listExtractions(){return mapper.listExtractions(new Query()).stream().map(this::extraction).toList();}
    /** 图谱统计按资源列过滤抽取。 */
    public List<RecordDocument> extractionsByGraph(String graph){return mapper.listExtractions(query(graph)).stream().map(this::extraction).toList();}
    /** 创建抽取时同时固定来源，不等待模型结束才关联。 */
    public RecordDocument createExtraction(String id,String owner,String graph,Map<String,Object> data){return writeExtraction(id,owner,graph,data,true,null);}
    /** 更新状态保持最初来源快照，禁止成功/失败路径重新绑定当前文档。 */
    public RecordDocument saveExtraction(String id,String owner,String graph,Map<String,Object> data){return writeExtraction(id,owner,graph,data,false,null);}
    /** 保留抽取墓碑。 */
    public void deleteExtraction(String id){support.locked("graph-extraction:"+id,()->{mapper.deleteExtraction(id);return null;});}

    private RecordDocument writeSource(String id,String owner,String graph,Map<String,Object> data,boolean create,LegacyRecord legacy){return support.locked("graph:"+graph,()->{SourceRow old=mapper.findSource(id),r=new SourceRow();r.id=id;prepare(r,old,create,legacy);r.graphResourceId=graph;r.ownerPrincipalId=owner;r.sourceKind="TEXT";r.originId=id;r.originResourceId=graph;r.contentText=Values.text(data,"text");r.contentHash=Values.text(data,"contentHash");r.sourceVersion=Values.number(data,"version",1);
        // 查询时间独立存TIMESTAMPTZ，业务投影使用原String保留纳秒和时区表达；缺失不补造。
        r.sourceCreatedAt=support.timestamp(Values.text(data,"createdAt"));r.sourceCreatedAtIso=data.get("createdAt") instanceof String value?value:null;
        if(old==null)mapper.insertSource(r);else support.changed(mapper.updateSource(r,old.version));return source(r);});}
    private RecordDocument writeEntity(String id,String owner,String graph,Map<String,Object> data,boolean create,LegacyRecord legacy){return support.locked("graph:"+graph,()->{EntityRow old=mapper.findEntity(id),r=new EntityRow();r.id=id;prepare(r,old,create,legacy);r.graphResourceId=graph;r.ownerPrincipalId=owner;r.name=Values.text(data,"name");r.entityType=Values.text(data,"type");r.propertiesJson=support.json(Values.object(data,"properties"));r.extractionId=nullable(Values.text(data,"extractionId"));r.entityVersion=Values.number(data,"version",1);if(old==null)mapper.insertEntity(r);else support.changed(mapper.updateEntity(r,old.version));ensureEntityVersion(id+":"+r.entityVersion,owner,graph,data,false,legacy);return entity(r);});}
    private RecordDocument writeRelation(String id,String owner,String graph,Map<String,Object> data,boolean create,LegacyRecord legacy){return support.locked("graph:"+graph,()->{RelationRow old=mapper.findRelation(id),r=new RelationRow();r.id=id;prepare(r,old,create,legacy);r.graphResourceId=graph;r.ownerPrincipalId=owner;r.fromEntityId=Values.text(data,"fromId");r.toEntityId=Values.text(data,"toId");r.name=data.containsKey("name")?Values.text(data,"name"):null;r.relationType=Values.text(data,"type");r.propertiesJson=support.json(Values.object(data,"properties"));r.extractionId=nullable(Values.text(data,"extractionId"));r.relationVersion=Values.number(data,"version",1);if(old==null)mapper.insertRelation(r);else support.changed(mapper.updateRelation(r,old.version));ensureRelationVersion(id+":"+r.relationVersion,owner,graph,data,false,legacy);return relation(r);});}
    private RecordDocument writeGraphVersion(String id,String owner,String graph,Map<String,Object> data,boolean create,LegacyRecord legacy){return support.locked("graph:"+graph,()->{if(isRelation(data)){RelationVersionRow old=mapper.findRelationVersion(id);if(create&&old!=null&&Boolean.TRUE.equals(old.archived))throw conflict();return relationVersion(ensureRelationVersion(id,owner,graph,data,true,legacy));}EntityVersionRow old=mapper.findEntityVersion(id);if(create&&old!=null&&Boolean.TRUE.equals(old.archived))throw conflict();return entityVersion(ensureEntityVersion(id,owner,graph,data,true,legacy));});}
    private RecordDocument writeExtraction(String id,String owner,String graph,Map<String,Object> data,boolean create,LegacyRecord legacy){return support.locked("graph:"+graph,()->{ExtractionRow old=mapper.findExtraction(id),r=new ExtractionRow();r.id=id;prepare(r,old,create,legacy);r.graphResourceId=graph;r.ownerPrincipalId=owner;r.extractionStatus=Values.text(data,"status");r.modelResourceId=nullable(Values.text(data,"modelId"));r.modelVersion=number(data,"modelVersion");r.modelRevisionId=r.modelVersion==null||r.modelResourceId==null?null:assets.resolvePublishedRevisionId(r.modelResourceId,r.modelVersion);r.executionRef=id;r.sourceHash=nullable(Values.text(data,"sourceHash"));r.startedAt=support.timestamp(Values.text(data,"createdAt"));r.completedAt=support.timestamp(Values.text(data,"completedAt"));r.sourceCreatedAtText=data.get("createdAt") instanceof String value?value:null;r.sourceCompletedAtText=data.get("completedAt") instanceof String value?value:null;r.projectionFields=0L;for(int i=0;i<EXTRACTION_FIELDS.size();i++)if(data.containsKey(EXTRACTION_FIELDS.get(i)))r.projectionFields|=1L<<i;r.legacyFailureShape=data.containsKey("code")||data.containsKey("message");r.errorCode=nullable(Values.text(data,"code",Values.text(data,"errorCode")));r.errorMessage=nullable(Values.text(data,"message",Values.text(data,"error")));List<SnapshotRow> snapshots=snapshots(graph,owner,data,legacy);
        Query q=query(graph);q.extractionId=id;List<ExtractionSourceRow> previous=mapper.listExtractionSources(q);if(old!=null&&!previous.isEmpty()&&!sameIds(previous.stream().map(x->x.sourceSnapshotId).toList(),snapshots.stream().map(x->x.id).toList()))throw new ApiException(409,"SOURCE_VERSION_CONFLICT","抽取来源已冻结，不能改写");
        if(old==null)mapper.insertExtraction(r);else support.changed(mapper.updateExtraction(r,old.version));if(previous.isEmpty())for(int i=0;i<snapshots.size();i++){SnapshotRow s=snapshots.get(i);ExtractionSourceRow link=new ExtractionSourceRow();link.id=derived("extraction-source",id,s.id);metadata(link,legacy);link.extractionId=id;link.sourceSnapshotId=s.id;link.graphResourceId=graph;link.ordinal=i;mapper.insertExtractionSource(link);}return extraction(r);});}

    private EntityVersionRow ensureEntityVersion(String id,String owner,String graph,Map<String,Object> data,boolean archived,LegacyRecord legacy){String entityId=Values.text(data,"id");long version=Values.number(data,"version",1);Query q=query(graph);q.entityId=entityId;q.versionNo=version;EntityVersionRow old=mapper.findEntityVersionByNumber(entityId,version);
        if(legacy!=null&&archived&&old!=null&&!id.equals(old.id)){support.changed(mapper.rekeyEntityVersion(old.id,id));old.id=id;}
        EntityVersionRow r=new EntityVersionRow();r.id=old==null?id:old.id;r.entityId=entityId;r.ownerPrincipalId=owner;r.graphResourceId=graph;r.versionNo=version;r.name=Values.text(data,"name");r.entityType=Values.text(data,"type");r.propertiesJson=support.json(Values.object(data,"properties"));r.extractionId=nullable(Values.text(data,"extractionId"));r.archived=archived||old!=null&&Boolean.TRUE.equals(old.archived);
        if(old!=null&&(!Objects.equals(old.name,r.name)||!Objects.equals(old.entityType,r.entityType)||!support.object(old.propertiesJson).equals(support.object(r.propertiesJson))||!Objects.equals(old.extractionId,r.extractionId)))throw new ApiException(409,"GRAPH_VERSION_CONFLICT","同一实体版本内容不一致");versionMetadata(r,old,archived,legacy);
        if(old==null)mapper.insertEntityVersion(r);else if(archived)support.changed(mapper.updateEntityVersion(r,old.version));else r=old;
        List<SnapshotRow> s=snapshots(graph,owner,data,legacy);q.entityVersion=version;List<EntitySourceRow> links=mapper.listEntitySources(q);if(old!=null&&!sameIds(links.stream().map(x->x.sourceSnapshotId).toList(),s.stream().map(x->x.id).toList()))throw new ApiException(409,"GRAPH_VERSION_CONFLICT","同一实体版本来源不一致");if(links.isEmpty())for(int i=0;i<s.size();i++){EntitySourceRow l=new EntitySourceRow();l.id=derived("entity-source",entityId,version+":"+s.get(i).id);metadata(l,legacy);l.entityId=entityId;l.entityVersion=version;l.sourceSnapshotId=s.get(i).id;l.graphResourceId=graph;l.ordinal=i;mapper.insertEntitySource(l);}return r;}
    private RelationVersionRow ensureRelationVersion(String id,String owner,String graph,Map<String,Object> data,boolean archived,LegacyRecord legacy){String relationId=Values.text(data,"id");long version=Values.number(data,"version",1);Query q=query(graph);q.relationId=relationId;q.versionNo=version;RelationVersionRow old=mapper.findRelationVersionByNumber(relationId,version);
        if(legacy!=null&&archived&&old!=null&&!id.equals(old.id)){support.changed(mapper.rekeyRelationVersion(old.id,id));old.id=id;}
        RelationVersionRow r=new RelationVersionRow();r.id=old==null?id:old.id;r.relationId=relationId;r.ownerPrincipalId=owner;r.graphResourceId=graph;r.versionNo=version;r.fromEntityId=Values.text(data,"fromId");r.toEntityId=Values.text(data,"toId");r.name=data.containsKey("name")?Values.text(data,"name"):null;r.relationType=Values.text(data,"type");r.propertiesJson=support.json(Values.object(data,"properties"));r.extractionId=nullable(Values.text(data,"extractionId"));r.archived=archived||old!=null&&Boolean.TRUE.equals(old.archived);
        if(old!=null&&(!Objects.equals(old.fromEntityId,r.fromEntityId)||!Objects.equals(old.toEntityId,r.toEntityId)||!Objects.equals(old.name,r.name)||!Objects.equals(old.relationType,r.relationType)||!support.object(old.propertiesJson).equals(support.object(r.propertiesJson))||!Objects.equals(old.extractionId,r.extractionId)))throw new ApiException(409,"GRAPH_VERSION_CONFLICT","同一关系版本内容不一致");versionMetadata(r,old,archived,legacy);
        if(old==null)mapper.insertRelationVersion(r);else if(archived)support.changed(mapper.updateRelationVersion(r,old.version));else r=old;
        List<SnapshotRow> s=snapshots(graph,owner,data,legacy);q.relationVersion=version;List<RelationSourceRow> links=mapper.listRelationSources(q);if(old!=null&&!sameIds(links.stream().map(x->x.sourceSnapshotId).toList(),s.stream().map(x->x.id).toList()))throw new ApiException(409,"GRAPH_VERSION_CONFLICT","同一关系版本来源不一致");if(links.isEmpty())for(int i=0;i<s.size();i++){RelationSourceRow l=new RelationSourceRow();l.id=derived("relation-source",relationId,version+":"+s.get(i).id);metadata(l,legacy);l.relationId=relationId;l.relationVersion=version;l.sourceSnapshotId=s.get(i).id;l.graphResourceId=graph;l.ordinal=i;mapper.insertRelationSource(l);}return r;}

    private List<SnapshotRow> snapshots(String graph,String owner,Map<String,Object> data,LegacyRecord legacy){List<SnapshotRow> result=new ArrayList<>();Map<String,Object> versions=Values.object(data,"sourceVersions");for(String origin:new LinkedHashSet<>(Values.strings(data,"sourceIds"))){Map<String,Object> fixed=Values.object(versions,origin);boolean document=fixed.containsKey("documentId");boolean text=fixed.containsKey("sourceId");SourceRow source;
        if(!document&&!text){Optional<RecordDocument> doc=knowledge.findDocumentIncludingDeleted(origin);if(doc.isPresent())document=true;else text=true;}
        if(document){String sourceId=derived("document-source",graph,origin);source=mapper.findSource(sourceId);if(source==null){RecordDocument doc=knowledge.findDocumentIncludingDeleted(origin).orElseThrow(()->new ApiException(409,"LEGACY_SOURCE_MISSING","图谱文档来源缺失: "+origin));source=new SourceRow();source.id=sourceId;metadata(source,legacy);source.graphResourceId=graph;source.ownerPrincipalId=owner;source.sourceKind="DOCUMENT";source.originId=origin;source.documentId=origin;source.originResourceId=doc.resourceId();mapper.insertSource(source);}}
        else{source=mapper.findSource(origin);if(source==null||!graph.equals(source.graphResourceId)||!"TEXT".equals(source.sourceKind))throw new ApiException(409,"LEGACY_SOURCE_MISSING","图谱文本来源缺失: "+origin);}
        if(fixed.containsKey("resourceId")&&!Objects.equals(Values.text(fixed,"resourceId"),source.originResourceId))throw new ApiException(409,"LEGACY_SOURCE_RESOURCE_CONFLICT","固定来源资源与实际来源不同: "+origin);
        SnapshotRow s=new SnapshotRow();s.documentId=source.documentId;s.sourceId=source.id;s.graphResourceId=graph;s.sourceVersion=number(fixed,"version");s.fileId=nullable(Values.text(fixed,"fileId"));s.originalGenerationId=nullable(Values.text(fixed,"generation"));s.generationId=document?knowledge.existingGenerationId(origin,s.originalGenerationId):null;s.contentHash=nullable(Values.text(fixed,"contentHash"));if(document&&s.sourceVersion!=null){RecordDocument historical=knowledge.findDocumentVersionIncludingDeleted(origin,s.sourceVersion).orElseThrow(()->new ApiException(409,"LEGACY_SOURCE_VERSION_MISSING","图谱来源版本缺失: "+origin+":"+Values.text(fixed,"version")));if(s.fileId!=null&&!s.fileId.equals(Values.text(historical.data(),"fileId")))throw new ApiException(409,"LEGACY_SOURCE_FILE_CONFLICT","图谱固定文件与文档版本不一致: "+origin);}
        s.snapshotState=fixed.isEmpty()?"MISSING_VERSION":s.originalGenerationId!=null&&s.generationId==null?"MISSING_GENERATION":"FIXED";
        String key=support.json(Arrays.asList(s.sourceVersion,s.fileId,s.originalGenerationId,s.contentHash,s.snapshotState));s.id=derived("source-snapshot",source.id,key);SnapshotRow old=mapper.findSnapshot(s.id);if(old==null){metadata(s,legacy);mapper.insertSnapshot(s);}else s=old;result.add(s);}return result;}
    private Map<String,Object> sourceData(List<SnapshotRow> snapshots){List<String> ids=new ArrayList<>();Map<String,Object> versions=new LinkedHashMap<>();for(SnapshotRow s:snapshots){SourceRow source=mapper.findSource(s.sourceId);if(source==null)throw new ApiException(500,"STORAGE_CORRUPTED","图谱来源行不存在");ids.add(source.originId);if(!"MISSING_VERSION".equals(s.snapshotState)){Map<String,Object> fixed=new LinkedHashMap<>();fixed.put("DOCUMENT".equals(source.sourceKind)?"documentId":"sourceId",source.originId);fixed.put("resourceId",source.originResourceId);if(s.sourceVersion!=null)fixed.put("version",s.sourceVersion);if(s.fileId!=null)fixed.put("fileId",s.fileId);if(s.originalGenerationId!=null)fixed.put("generation",s.originalGenerationId);if(s.contentHash!=null)fixed.put("contentHash",s.contentHash);versions.put(source.originId,fixed);}}Map<String,Object>d=new LinkedHashMap<>();d.put("sourceIds",ids);d.put("sourceVersions",versions);return d;}
    private Map<String,Object> entitySources(String graph,String id,long version){Query q=query(graph);q.entityId=id;q.entityVersion=version;return sourceData(mapper.listEntitySources(q).stream().map(x->mapper.findSnapshot(x.sourceSnapshotId)).toList());}
    private Map<String,Object> relationSources(String graph,String id,long version){Query q=query(graph);q.relationId=id;q.relationVersion=version;return sourceData(mapper.listRelationSources(q).stream().map(x->mapper.findSnapshot(x.sourceSnapshotId)).toList());}
    private RecordDocument source(SourceRow r){Map<String,Object>d=new LinkedHashMap<>();d.put("id",r.originId);d.put("resourceId",r.graphResourceId);d.put("text",r.contentText);d.put("contentHash",r.contentHash);d.put("version",r.sourceVersion);if(r.sourceCreatedAtIso!=null)d.put("createdAt",r.sourceCreatedAtIso);return support.document("graph-source",r,r.ownerPrincipalId,r.graphResourceId,d);}
    private Map<String,Object> fact(String id,String graph,String name,String type,String properties,String extraction,long version,Map<String,Object> sources){Map<String,Object>d=new LinkedHashMap<>();d.put("id",id);d.put("resourceId",graph);if(name!=null)d.put("name",name);d.put("type",type);d.put("properties",support.object(properties));d.put("extractionId",empty(extraction));d.put("version",version);d.putAll(sources);return d;}
    private RecordDocument entity(EntityRow r){return support.document("graph-entity",r,r.ownerPrincipalId,r.graphResourceId,fact(r.id,r.graphResourceId,r.name,r.entityType,r.propertiesJson,r.extractionId,r.entityVersion,entitySources(r.graphResourceId,r.id,r.entityVersion)));}
    private RecordDocument entityVersion(EntityVersionRow r){return support.document("graph-version",r,r.ownerPrincipalId,r.graphResourceId,fact(r.entityId,r.graphResourceId,r.name,r.entityType,r.propertiesJson,r.extractionId,r.versionNo,entitySources(r.graphResourceId,r.entityId,r.versionNo)));}
    private RecordDocument relation(RelationRow r){Map<String,Object>d=fact(r.id,r.graphResourceId,r.name,r.relationType,r.propertiesJson,r.extractionId,r.relationVersion,relationSources(r.graphResourceId,r.id,r.relationVersion));d.put("fromId",r.fromEntityId);d.put("toId",r.toEntityId);return support.document("graph-relation",r,r.ownerPrincipalId,r.graphResourceId,d);}
    private RecordDocument relationVersion(RelationVersionRow r){Map<String,Object>d=fact(r.relationId,r.graphResourceId,r.name,r.relationType,r.propertiesJson,r.extractionId,r.versionNo,relationSources(r.graphResourceId,r.relationId,r.versionNo));d.put("fromId",r.fromEntityId);d.put("toId",r.toEntityId);return support.document("graph-version",r,r.ownerPrincipalId,r.graphResourceId,d);}
    private RecordDocument extraction(ExtractionRow r){Query q=query(r.graphResourceId);q.extractionId=r.id;Map<String,Object>d=sourceData(mapper.listExtractionSources(q).stream().map(x->mapper.findSnapshot(x.sourceSnapshotId)).toList());d.put("id",r.id);d.put("resourceId",r.graphResourceId);d.put("status",r.extractionStatus);d.put("createdAt",r.sourceCreatedAtText==null?support.instant(r.startedAt):r.sourceCreatedAtText);if(r.completedAt!=null)d.put("completedAt",r.sourceCompletedAtText==null?support.instant(r.completedAt):r.sourceCompletedAtText);if(r.modelResourceId!=null)d.put("modelId",r.modelResourceId);if(r.modelVersion!=null)d.put("modelVersion",r.modelVersion);if(r.sourceHash!=null)d.put("sourceHash",r.sourceHash);if(Boolean.TRUE.equals(r.legacyFailureShape)){d.put("extractionId",r.id);d.put("code",empty(r.errorCode));d.put("message",empty(r.errorMessage));}else{if(r.errorCode!=null)d.put("errorCode",r.errorCode);if(r.errorMessage!=null)d.put("error",r.errorMessage);}if(r.projectionFields!=null)for(int i=0;i<EXTRACTION_FIELDS.size();i++)if((r.projectionFields&(1L<<i))==0)d.remove(EXTRACTION_FIELDS.get(i));return support.document("graph-extraction",r,r.ownerPrincipalId,r.graphResourceId,d);}
    private List<RecordDocument> graphVersions(String graph){Query q=query(graph);q.archivedOnly=true;List<RecordDocument> records=new ArrayList<>();mapper.listEntityVersions(q).forEach(r->records.add(entityVersion(r)));mapper.listRelationVersions(q).forEach(r->records.add(relationVersion(r)));records.sort(Comparator.comparing(RecordDocument::createdAt).thenComparing(RecordDocument::id));return records;}
    private void versionMetadata(DomainRow r,DomainRow old,boolean archived,LegacyRecord legacy){if(legacy!=null&&archived){support.initialize(r,legacy);return;}if(old==null){metadata(r,legacy);}else{r.version=old.version;r.statusCd=old.statusCd;r.createdAt=old.createdAt;r.updatedAt=old.updatedAt;if(archived){boolean existingArchive=old instanceof EntityVersionRow e?Boolean.TRUE.equals(e.archived):old instanceof RelationVersionRow v&&Boolean.TRUE.equals(v.archived);if(existingArchive)support.updated(r,old);else support.initialize(r);}}}
    private void metadata(DomainRow row,LegacyRecord legacy){String id=row.id;if(legacy==null)support.initialize(row);else support.initialize(row,legacy);row.id=id;row.statusCd="VALID";}
    private void prepare(DomainRow r,DomainRow old,boolean create,LegacyRecord legacy){if(legacy!=null){support.initialize(r,legacy);return;}if(old==null)support.initialize(r);else{if(create)throw conflict();if(!"VALID".equals(old.statusCd))throw new ApiException(409,"DELETED_RECORD","已删除记录不可隐式恢复");support.updated(r,old);}}
    private static Query query(String graph){Query q=new Query();q.resourceId=graph;return q;}
    private static String derived(String type,String owner,String value){return UUID.nameUUIDFromBytes((type+":"+owner+":"+value).getBytes(StandardCharsets.UTF_8)).toString();}
    private static boolean sameIds(List<String>a,List<String>b){return a.equals(b);}
    private static boolean isRelation(Map<String,Object>d){if(d.containsKey("fromId")||d.containsKey("toId")){if(!d.containsKey("fromId")||!d.containsKey("toId"))throw new ApiException(409,"LEGACY_VERSION_TYPE_INVALID","关系历史缺少端点");return true;}return false;}
    private static <T extends DomainRow> Optional<T> valid(T r){return r==null||!"VALID".equals(r.statusCd)?Optional.empty():Optional.of(r);}
    private static RecordDocument required(Optional<RecordDocument> r){return r.orElseThrow(()->new ApiException(404,"NOT_FOUND","记录不存在或已删除"));}
    private static ApiException conflict(){return new ApiException(409,"CONFLICT","记录已存在");}
    private static String nullable(String v){return v==null||v.isBlank()?null:v;}
    private static String empty(String v){return v==null?"":v;}
    private static Long number(Map<String,Object>d,String key){return d.get(key) instanceof Number n?n.longValue():null;}
    private void validateLegacy(LegacyRecord s){Set<String> fields=switch(s.kind()){
        case "graph-source" -> Set.of("id","resourceId","text","contentHash","version","createdAt");
        case "graph-entity" -> Set.of("id","resourceId","name","type","properties","sourceIds","sourceVersions","extractionId","version");
        case "graph-relation" -> Set.of("id","resourceId","name","type","fromId","toId","properties","sourceIds","sourceVersions","extractionId","version");
        case "graph-version" -> isRelation(s.data())?Set.of("id","resourceId","name","type","fromId","toId","properties","sourceIds","sourceVersions","extractionId","version"):Set.of("id","resourceId","name","type","properties","sourceIds","sourceVersions","extractionId","version");
        case "graph-extraction" -> Set.of("id","resourceId","status","createdAt","completedAt","sourceIds","sourceVersions","sourceHash","modelId","modelVersion","extractionId","code","message","errorCode","error");
        default -> Set.of();};Set<String> unknown=new TreeSet<>(s.data().keySet());unknown.removeAll(fields);if(!unknown.isEmpty())throw new ApiException(409,"LEGACY_FIELDS_UNMAPPED",s.kind()+"/"+s.id()+" 未映射字段: "+unknown);
        if(!"graph-version".equals(s.kind())&&s.data().containsKey("id")&&!s.id().equals(Values.text(s.data(),"id")))throw new ApiException(409,"LEGACY_ID_CONFLICT",s.kind()+"/"+s.id()+" 投影ID不一致");
        if(s.data().containsKey("resourceId")&&!Objects.equals(s.resourceId(),Values.text(s.data(),"resourceId")))throw new ApiException(409,"LEGACY_RESOURCE_CONFLICT",s.kind()+"/"+s.id()+" 资源ID不一致");
        List<String> ids=Values.strings(s.data(),"sourceIds");if(new HashSet<>(ids).size()!=ids.size())throw new ApiException(409,"LEGACY_DUPLICATE_SOURCE",s.kind()+"/"+s.id()+" 来源重复");
        for(var entry:Values.object(s.data(),"sourceVersions").entrySet()){Map<String,Object> fixed=Values.object(Map.of("snapshot",entry.getValue()),"snapshot");Set<String> extra=new TreeSet<>(fixed.keySet());extra.removeAll(Set.of("documentId","sourceId","resourceId","version","fileId","generation","contentHash"));if(!extra.isEmpty())throw new ApiException(409,"LEGACY_FIELDS_UNMAPPED",s.id()+" 来源快照未映射字段: "+extra);if(fixed.containsKey("documentId")&&fixed.containsKey("sourceId"))throw new ApiException(409,"LEGACY_SOURCE_TYPE_CONFLICT",s.id()+" 来源类型同时为文本及文档");if(fixed.containsKey("documentId")&&!entry.getKey().equals(Values.text(fixed,"documentId"))||fixed.containsKey("sourceId")&&!entry.getKey().equals(Values.text(fixed,"sourceId")))throw new ApiException(409,"LEGACY_SOURCE_CONFLICT",s.id()+" 来源ID不一致");if(!ids.contains(entry.getKey()))throw new ApiException(409,"LEGACY_SOURCE_CONFLICT",s.id()+" 来源快照缺少sourceIds关联: "+entry.getKey());}
    }
    /** 图谱旧记录只允许五种固定实体，版本只分实体与关系两类。 */
    @Override public Set<String> kinds(){return Set.of("graph-source","graph-entity","graph-relation","graph-version","graph-extraction");}
    /** 迁移保持原ID/RecordStore版本/时间/墓碑；缺来源或冲突显式中止该源行。 */
    @Override public void importRecord(LegacyRecord s){validateLegacy(s);switch(s.kind()){
        case "graph-source" -> writeSource(s.id(),s.ownerId(),s.resourceId(),s.data(),false,s);
        case "graph-entity" -> writeEntity(s.id(),s.ownerId(),s.resourceId(),s.data(),false,s);
        case "graph-relation" -> writeRelation(s.id(),s.ownerId(),s.resourceId(),s.data(),false,s);
        case "graph-version" -> writeGraphVersion(s.id(),s.ownerId(),s.resourceId(),s.data(),false,s);
        case "graph-extraction" -> writeExtraction(s.id(),s.ownerId(),s.resourceId(),s.data(),false,s);
        default -> throw new ApiException(400,"LEGACY_KIND_UNSUPPORTED","不是图谱领域源记录");}}
}
