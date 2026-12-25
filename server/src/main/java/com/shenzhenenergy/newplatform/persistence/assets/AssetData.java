package com.shenzhenenergy.newplatform.persistence.assets;

import com.shenzhenenergy.newplatform.core.*;
import com.shenzhenenergy.newplatform.persistence.shared.*;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Autowired;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.util.*;
import java.util.function.Supplier;

/** 资源目录、不可变类型版本与包的关系持久化；HTTP config仅是类型列与关系的装配结果。 */
@Component
public class AssetData implements LegacyImportHandler {
    private final PersistenceSupport support;
    private final AssetDefinitionCodec codec;
    private final ResourceMapper resource;
    private final RevisionMapper revision;
    private final RevisionTagMapper revisionTag;
    private final DependencyMapper dependency;
    private final ScriptPackageMapper scriptPackage;
    private final ScriptArgumentMapper scriptArgument;
    private final SkillPackageMapper skillPackage;
    private final SkillPackageFileMapper skillPackageFile;
    private final ModelCapabilityMapper modelCapability;
    private final McpToolMapper mcpTool;
    private final McpAllowedToolMapper mcpAllowedTool;
    private final WorkflowNodeMapper workflowNode;
    private final WorkflowEdgeMapper workflowEdge;
    private final AgentDefinitionMapper agentDefinition;
    private final ModelDefinitionMapper modelDefinition;
    private final ToolDefinitionMapper toolDefinition;
    private final HttpRequestDefinitionMapper httpRequestDefinition;
    private final ScriptDefinitionMapper scriptDefinition;
    private final SkillDefinitionMapper skillDefinition;
    private final McpDefinitionMapper mcpDefinition;
    private final WorkflowDefinitionMapper workflowDefinition;
    private final KnowledgeBaseDefinitionMapper knowledgeBaseDefinition;
    private final GraphDefinitionMapper graphDefinition;
    /** 注入明确实体Mapper与短事务支持，不访问旧通用表。 */
    public AssetData(PersistenceSupport support,ResourceMapper resource,RevisionMapper revision,RevisionTagMapper revisionTag,DependencyMapper dependency,ScriptPackageMapper scriptPackage,ScriptArgumentMapper scriptArgument,SkillPackageMapper skillPackage,SkillPackageFileMapper skillPackageFile,ModelCapabilityMapper modelCapability,McpToolMapper mcpTool,McpAllowedToolMapper mcpAllowedTool,WorkflowNodeMapper workflowNode,WorkflowEdgeMapper workflowEdge,AgentDefinitionMapper agentDefinition,ModelDefinitionMapper modelDefinition,ToolDefinitionMapper toolDefinition,ScriptDefinitionMapper scriptDefinition,SkillDefinitionMapper skillDefinition,McpDefinitionMapper mcpDefinition,WorkflowDefinitionMapper workflowDefinition,KnowledgeBaseDefinitionMapper knowledgeBaseDefinition,GraphDefinitionMapper graphDefinition){
        this(support,resource,revision,revisionTag,dependency,scriptPackage,scriptArgument,skillPackage,skillPackageFile,modelCapability,mcpTool,mcpAllowedTool,workflowNode,workflowEdge,agentDefinition,modelDefinition,toolDefinition,scriptDefinition,skillDefinition,mcpDefinition,workflowDefinition,knowledgeBaseDefinition,graphDefinition,null);
    }
    /** 完整类型Mapper由Spring注入；旧构造签名保留给现有离线探针。 */
    @Autowired
    public AssetData(PersistenceSupport support,ResourceMapper resource,RevisionMapper revision,RevisionTagMapper revisionTag,DependencyMapper dependency,ScriptPackageMapper scriptPackage,ScriptArgumentMapper scriptArgument,SkillPackageMapper skillPackage,SkillPackageFileMapper skillPackageFile,ModelCapabilityMapper modelCapability,McpToolMapper mcpTool,McpAllowedToolMapper mcpAllowedTool,WorkflowNodeMapper workflowNode,WorkflowEdgeMapper workflowEdge,AgentDefinitionMapper agentDefinition,ModelDefinitionMapper modelDefinition,ToolDefinitionMapper toolDefinition,ScriptDefinitionMapper scriptDefinition,SkillDefinitionMapper skillDefinition,McpDefinitionMapper mcpDefinition,WorkflowDefinitionMapper workflowDefinition,KnowledgeBaseDefinitionMapper knowledgeBaseDefinition,GraphDefinitionMapper graphDefinition,HttpRequestDefinitionMapper httpRequestDefinition){
        this.support=support;this.codec=new AssetDefinitionCodec(support);
        this.resource=resource;
        this.revision=revision;
        this.revisionTag=revisionTag;
        this.dependency=dependency;
        this.scriptPackage=scriptPackage;
        this.scriptArgument=scriptArgument;
        this.skillPackage=skillPackage;
        this.skillPackageFile=skillPackageFile;
        this.modelCapability=modelCapability;
        this.mcpTool=mcpTool;
        this.mcpAllowedTool=mcpAllowedTool;
        this.workflowNode=workflowNode;
        this.workflowEdge=workflowEdge;
        this.agentDefinition=agentDefinition;
        this.modelDefinition=modelDefinition;
        this.toolDefinition=toolDefinition;
        this.httpRequestDefinition=httpRequestDefinition;
        this.scriptDefinition=scriptDefinition;
        this.skillDefinition=skillDefinition;
        this.mcpDefinition=mcpDefinition;
        this.workflowDefinition=workflowDefinition;
        this.knowledgeBaseDefinition=knowledgeBaseDefinition;
        this.graphDefinition=graphDefinition;
    }
    /** 读取有效Resource，墓碑不向在线调用暴露。 */
    public Optional<RecordDocument> findResource(String id){var row=resource.find(id);return valid(row)?Optional.of(resourceDocument(row)):Optional.empty();}
    /** 必需实体不存在时保留旧404错误语义。 */
    public RecordDocument getResource(String id){return findResource(id).orElseThrow(()->new ApiException(404,"NOT_FOUND","记录不存在或已删除"));}
    /** 检查有效Agent定义是否仍引用头像文件，供个人文件删除前保护被引用文件。 */
    public boolean hasAgentAvatarReference(String fileId){return fileId!=null&&!fileId.isBlank()&&agentDefinition.countAvatarReferences(fileId)>0;}
    /** 兼容调用入口；业务目录应使用带SQL筛选的重载。 */
    public List<RecordDocument> listResources(){return listResources(null,null,0,Integer.MAX_VALUE);}
    /** 新建Resource；不可变版本禁止覆盖已有内容。 */
    public RecordDocument createResource(String id,String ownerId,String resourceId,Map<String,Object> data){return locked("resource:"+id,()->writeResource(id,ownerId,resourceId,data,true,null));}
    /** 保存Resource；不可变版本禁止覆盖已有内容。 */
    public RecordDocument saveResource(String id,String ownerId,String resourceId,Map<String,Object> data){return locked("resource:"+id,()->writeResource(id,ownerId,resourceId,data,false,null));}
    /** 逻辑删除稳定资源身份，历史版本和关系继续保留。 */
    public void deleteResource(String id){locked("resource:"+id,()->{var row=resource.find(id);if(valid(row)){long previous=row.version;row.statusCd="DELETED";row.version++;row.updatedAt=Timestamp.from(java.time.Instant.now());support.changed(resource.update(row,previous));}return null;});}
    /** 读取有效ResourceVersion，墓碑不向在线调用暴露。 */
    public Optional<RecordDocument> findResourceVersion(String id){var row=revision.find(id);if(row==null){int colon=id.lastIndexOf(':');if(colon>0)try{row=revision.published(id.substring(0,colon),Long.parseLong(id.substring(colon+1)));}catch(NumberFormatException ignored){}}return valid(row)&&!"DRAFT".equals(row.revisionKind)?Optional.of(revisionDocument(row)):Optional.empty();}
    /** 必需实体不存在时保留旧404错误语义。 */
    public RecordDocument getResourceVersion(String id){return findResourceVersion(id).orElseThrow(()->new ApiException(404,"NOT_FOUND","记录不存在或已删除"));}
    /** 兼容调用入口；业务目录应使用带SQL筛选的重载。 */
    public List<RecordDocument> listResourceVersions(){return listResourceVersions(null);}
    /** 新建ResourceVersion；不可变版本禁止覆盖已有内容。 */
    public RecordDocument createResourceVersion(String id,String ownerId,String resourceId,Map<String,Object> data){return locked("resourceVersion:"+id,()->writePublished(id,ownerId,resourceId,data,true,null));}
    /** 保存ResourceVersion；不可变版本禁止覆盖已有内容。 */
    public RecordDocument saveResourceVersion(String id,String ownerId,String resourceId,Map<String,Object> data){return locked("resourceVersion:"+id,()->writePublished(id,ownerId,resourceId,data,false,null));}
    /** 固定版本只追加，不提供改写/删除语义。 */
    public void deleteResourceVersion(String id){throw new ApiException(409,"IMMUTABLE_REVISION","固定版本不可删除或改写");}
    /** 读取有效ScriptVersion，墓碑不向在线调用暴露。 */
    public Optional<RecordDocument> findScriptVersion(String id){var row=scriptPackage.find(id);return valid(row)?Optional.of(scriptDocument(row)):Optional.empty();}
    /** 必需实体不存在时保留旧404错误语义。 */
    public RecordDocument getScriptVersion(String id){return findScriptVersion(id).orElseThrow(()->new ApiException(404,"NOT_FOUND","记录不存在或已删除"));}
    /** 兼容调用入口；业务目录应使用带SQL筛选的重载。 */
    public List<RecordDocument> listScriptVersions(){return scriptPackage.list(null).stream().map(this::scriptDocument).toList();}
    /** 新建ScriptVersion；不可变版本禁止覆盖已有内容。 */
    public RecordDocument createScriptVersion(String id,String ownerId,String resourceId,Map<String,Object> data){return locked("scriptVersion:"+id,()->writeScript(id,ownerId,resourceId,data,true,null));}
    /** 保存ScriptVersion；不可变版本禁止覆盖已有内容。 */
    public RecordDocument saveScriptVersion(String id,String ownerId,String resourceId,Map<String,Object> data){return locked("scriptVersion:"+id,()->writeScript(id,ownerId,resourceId,data,false,null));}
    /** 固定版本只追加，不提供改写/删除语义。 */
    public void deleteScriptVersion(String id){throw new ApiException(409,"IMMUTABLE_REVISION","固定版本不可删除或改写");}
    /** 读取有效SkillVersion，墓碑不向在线调用暴露。 */
    public Optional<RecordDocument> findSkillVersion(String id){var row=skillPackage.find(id);return valid(row)?Optional.of(skillDocument(row)):Optional.empty();}
    /** 必需实体不存在时保留旧404错误语义。 */
    public RecordDocument getSkillVersion(String id){return findSkillVersion(id).orElseThrow(()->new ApiException(404,"NOT_FOUND","记录不存在或已删除"));}
    /** 兼容调用入口；业务目录应使用带SQL筛选的重载。 */
    public List<RecordDocument> listSkillVersions(){return skillPackage.list(null).stream().map(this::skillDocument).toList();}
    /** 新建SkillVersion；不可变版本禁止覆盖已有内容。 */
    public RecordDocument createSkillVersion(String id,String ownerId,String resourceId,Map<String,Object> data){return locked("skillVersion:"+id,()->writeSkill(id,ownerId,resourceId,data,true,null));}
    /** 保存SkillVersion；不可变版本禁止覆盖已有内容。 */
    public RecordDocument saveSkillVersion(String id,String ownerId,String resourceId,Map<String,Object> data){return locked("skillVersion:"+id,()->writeSkill(id,ownerId,resourceId,data,false,null));}
    /** 固定版本只追加，不提供改写/删除语义。 */
    public void deleteSkillVersion(String id){throw new ApiException(409,"IMMUTABLE_REVISION","固定版本不可删除或改写");}
    /** SQL先过滤类型/维护方再分页，避免先读取全部资源。 */
    public List<RecordDocument> listResources(String type,String ownerId,int offset,int limit){return listResources(type,ownerId,null,offset,limit);}
    /** 权限域提供可访问ID时在SQL限制范围；空ID集合不会扩大权限。 */
    public List<RecordDocument> listResources(String type,String ownerId,List<String> ids,int offset,int limit){return resource.list(type,ownerId,ids,Math.max(0,offset),Math.max(0,limit)).stream().map(this::resourceDocument).toList();}
    /** 只查询指定资源已发布版本，保持版本号降序。 */
    public List<RecordDocument> listResourceVersions(String resourceId){return revision.list(resourceId,"PUBLISHED").stream().map(this::revisionDocument).toList();}
    /** 仅统计指定资源有效发布历史，调用方沿用原VIEW权限校验。 */
    public long countResourceVersions(String resourceId){return revision.countPublished(resourceId);}
    /** 数据库分页后只装配本页历史配置，保持原有不可变版本投影。 */
    public List<RecordDocument> pageResourceVersions(String resourceId,PageRequest page){return revision.pagePublished(resourceId,page.offset(),page.pageSize()).stream().map(this::revisionDocument).toList();}
    /** 复用统一的事务键锁，外层发布事务覆盖目录、定义与关系。 */
    public <T>T locked(String key,Supplier<T> work){return support.locked(key,work);}
    /** 将协议DTO转接口对象，仅用于MCP结果装配，不持久化整对象。 */
    public Map<String,Object> map(Object value){return support.map(value);}
    /** 冻结单个配置；完整Run/计划应使用批量方法解析历史依赖快照。 */
    public String resolveSnapshot(String resourceId,Map<String,Object> snapshot){return resolveSnapshots(Map.of(resourceId,snapshot)).get(resourceId);}
    /** 返回迁移可处理的四类明确源实体；在线调用不经过kind分流。 */
    @Override public Set<String> kinds(){return Set.of("resource","resource-version","script-version","skill-version");}
    /** 保存源ID、墓碑、CAS版本与时间；关系行采用同一来源元数据，包文件不搬动。 */
    @Override public void importRecord(LegacyRecord source){locked("asset-import:"+source.kind()+":"+source.id(),()->{
        switch(source.kind()){
            case "resource" -> writeResource(source.id(),source.ownerId(),source.resourceId(),source.data(),true,source);
            case "resource-version" -> writePublished(source.id(),source.ownerId(),source.resourceId(),source.data(),true,source);
            case "script-version" -> writeScript(source.id(),source.ownerId(),source.resourceId(),source.data(),true,source);
            case "skill-version" -> writeSkill(source.id(),source.ownerId(),source.resourceId(),source.data(),true,source);
            default -> throw new ApiException(400,"UNSUPPORTED_LEGACY_KIND","资源导入类别不匹配");
        }return null;
    });}
    private RecordDocument writeResource(String id,String ownerId,String recordResourceId,Map<String,Object> data,boolean create,LegacyRecord source){
        var old=resource.find(id);if(old!=null&&(create||!valid(old)))throw conflict();
        var row=new AssetRows.Resource();row.id=id;row.recordResourceId=recordResourceId;row.resourceType=Values.text(data,"type");row.ownerPrincipalId=ownerId;row.ownerOrgId=reference(data,"ownerOrgId");row.lifecycleStatus=Values.text(data,"status","DRAFT");row.publishedVersion=Values.number(data,"publishedVersion",0);row.publishedRevisionId=old==null?null:old.publishedRevisionId;
        if(source!=null)support.initialize(row,source);else if(old==null)support.initialize(row);else support.updated(row,old);
        if(old==null)resource.insert(row);else support.changed(resource.update(row,old.version));
        var draft=revision.draft(id);if(draft==null&&source!=null&&"DELETED".equals(source.statusCd()))draft=null;
        var next=revisionRow(draft==null?UUID.randomUUID().toString():draft.id,id,"DRAFT",data);
        if(source!=null){String derived=next.id;support.initialize(next,source);next.id=derived;}else if(draft==null)support.initialize(next);else support.updated(next,draft);
        if(draft==null)revision.insert(next);else support.changed(revision.update(next,draft.version));writeDefinition(next,data);
        return resourceDocument(row,next);
    }
    private RecordDocument writePublished(String id,String ownerId,String resourceId,Map<String,Object> data,boolean create,LegacyRecord source){
        var old=revision.find(id);if(old!=null){if(!create&&valid(old)&&definitionHash(data,publishedReferences(data)).equals(old.definitionHash))return revisionDocument(old);throw conflict();}
        var row=revisionRow(id,resourceId,"PUBLISHED",data);if(source!=null)support.initialize(row,source);else support.initialize(row);row.ownerPrincipalId=ownerId;revision.insert(row);writeDefinition(row,data);
        // 源当前指针可能早于历史版本导入，待版本出现时才绑定；外键在独立阶段验证。
        var identity=resource.find(resourceId);if(identity!=null&&Objects.equals(identity.publishedVersion,row.publishedVersion)){long previous=identity.version;identity.publishedRevisionId=id;support.changed(resource.update(identity,previous));}
        return revisionDocument(row);
    }
    private AssetRows.Revision revisionRow(String id,String resourceId,String kind,Map<String,Object> data){
        var row=new AssetRows.Revision();row.id=id;row.resourceId=resourceId;row.resourceType=Values.text(data,"type");row.revisionKind=kind;row.publishedVersion=Values.number(data,"publishedVersion",0);row.sourceStatus=Values.text(data,"status","DRAFT");row.diagnostic=data.get("_diagnostic") instanceof Boolean value?value:null;var identity=resource.find(resourceId);row.ownerPrincipalId=identity==null?null:identity.ownerPrincipalId;
        row.name=Values.text(data,"name");row.description=Values.text(data,"description");row.category=Values.text(data,"category");row.emoji=Values.text(data,"emoji");row.versionNotes=Values.text(data,"versionNotes");row.ownerOrgId=reference(data,"ownerOrgId");row.ownerOrgFieldState=ownerOrgFieldState(data);
        // 纯空白原串不能进入组织外键，也不能丢失后在编辑时触发 actor 组织缺省。
        String ownerOrg=Values.text(data,"ownerOrgId");row.ownerOrgLiteral=!ownerOrg.isEmpty()&&ownerOrg.isBlank()?ownerOrg:null;row.publishedAtValue=data.containsKey("publishedAt")?Values.text(data,"publishedAt"):null;row.publishedAt=support.timestamp(Values.text(data,"publishedAt"));row.definitionHash=definitionHash(data,publishedReferences(data));return row;
    }
    private RecordDocument resourceDocument(AssetRows.Resource row){var draft=revision.draft(row.id);if(draft==null&&"DELETED".equals(row.statusCd))draft=revision.deletedDraft(row.id);if(draft==null)throw new ApiException(500,"STORAGE_CORRUPTED","资源缺少草稿版本");return resourceDocument(row,draft);}
    private RecordDocument resourceDocument(AssetRows.Resource row,AssetRows.Revision draft){return resourceDocument(row,draft,null);}
    /** 目录批量装配复用同一投影，单资源继续按原Mapper读取。 */
    private RecordDocument resourceDocument(AssetRows.Resource row,AssetRows.Revision draft,AssetRevisionBatch batch){var data=revisionData(draft,batch);data.put("publishedVersion",row.publishedVersion);data.put("status",row.lifecycleStatus);return support.document("resource",row,row.ownerPrincipalId,row.recordResourceId,data);}
    private RecordDocument revisionDocument(AssetRows.Revision row){return support.document("resource-version",row,row.ownerPrincipalId,row.resourceId,revisionData(row));}
    private RecordDocument revisionDocument(AssetRows.Revision row,AssetRevisionBatch batch){return support.document("resource-version",row,row.ownerPrincipalId,row.resourceId,revisionData(row,batch));}
    /** 历史墓碑仅装配同状态子行；在线入口仍先校验父实体有效，避免回显已移除关系。 */
    private Map<String,Object> revisionData(AssetRows.Revision row){return revisionData(row,null);}
    /** 批量数据仅替换读取来源，字段存在性、原串与依赖顺序仍由原投影装配。 */
    private Map<String,Object> revisionData(AssetRows.Revision row,AssetRevisionBatch batch){
        var data=new LinkedHashMap<String,Object>();data.put("id",row.resourceId);data.put("type",row.resourceType);data.put("name",row.name);data.put("description",row.description);data.put("category",row.category);data.put("emoji",row.emoji);data.put("versionNotes",row.versionNotes);data.put("status",row.sourceStatus);data.put("publishedVersion",row.publishedVersion==null?0:row.publishedVersion);
        // 缺字段和显式空串会触发不同的组织缺省逻辑，不能在投影中统一补为空串。
        switch(Objects.toString(row.ownerOrgFieldState,row.ownerOrgId==null?"EMPTY":"VALUE")){case "NULL"->data.put("ownerOrgId",null);case "EMPTY"->data.put("ownerOrgId","");case "VALUE"->data.put("ownerOrgId",row.ownerOrgLiteral==null?row.ownerOrgId:row.ownerOrgLiteral);default->{}}
        if(row.diagnostic!=null)data.put("_diagnostic",row.diagnostic);if(row.publishedAtValue!=null)data.put("publishedAt",row.publishedAtValue);else if(row.publishedAt!=null)data.put("publishedAt",support.instant(row.publishedAt));data.put("tags",(batch==null?("DELETED".equals(row.statusCd)?revisionTag.deleted(row.id):revisionTag.list(row.id)):batch.tags.getOrDefault(row.id,List.of())).stream().map(r->r.tag).toList());data.put("config",readDefinition(row,batch));
        var dependencies=batch==null?("DELETED".equals(row.statusCd)?dependency.deleted(row.id):dependency.list(row.id)):batch.dependencies.getOrDefault(row.id,List.of());var ids=new LinkedHashSet<String>();var explicit=new LinkedHashSet<String>();var versions=new LinkedHashMap<String,Object>();for(var d:dependencies){if(!"VERSION_ONLY".equals(d.bindingRole))ids.add(d.targetResourceId);if("EXPLICIT".equals(d.bindingSource))explicit.add(d.targetResourceId);if(d.targetPublishedVersion!=null)versions.put(d.targetResourceId,d.targetPublishedVersion);}
        data.put("bindings",List.copyOf(ids));data.put("explicitBindings",List.copyOf(explicit));data.put("bindingVersions",versions);return data;
    }
    private RecordDocument writeScript(String id,String ownerId,String resourceId,Map<String,Object> data,boolean create,LegacyRecord source){
        if(scriptPackage.find(id)!=null)throw conflict();var row=new AssetRows.ScriptPackage();row.id=id;row.resourceId=resourceId;row.relativePath=Values.text(data,"path");row.sha256=Values.text(data,"sha256");row.interpreter=Values.text(data,"interpreter");row.argumentsSchema=support.json(Values.object(data,"argumentsSchema"));row.uploadedBy=ownerId;row.contentCreatedAt=data.containsKey("createdAt")?Values.text(data,"createdAt"):null;init(row,source);scriptPackage.insert(row);
        int ordinal=0;for(String argument:Values.strings(data,"argumentOrder")){var child=new AssetRows.ScriptArgument();child.packageId=id;child.ordinal=ordinal++;child.argumentName=argument;copyMeta(child,row);scriptArgument.insert(child);}return scriptDocument(row);
    }
    private RecordDocument scriptDocument(AssetRows.ScriptPackage row){var data=new LinkedHashMap<String,Object>();data.put("id",row.id);data.put("resourceId",row.resourceId);data.put("path",row.relativePath);data.put("sha256",row.sha256);data.put("interpreter",row.interpreter);data.put("argumentsSchema",support.object(row.argumentsSchema));data.put("argumentOrder",("DELETED".equals(row.statusCd)?scriptArgument.deleted(row.id):scriptArgument.list(row.id)).stream().map(r->r.argumentName).toList());if(row.contentCreatedAt!=null)data.put("createdAt",row.contentCreatedAt);return support.document("script-version",row,row.uploadedBy,row.resourceId,data);}
    private RecordDocument writeSkill(String id,String ownerId,String resourceId,Map<String,Object> data,boolean create,LegacyRecord source){
        if(skillPackage.find(id)!=null)throw conflict();var row=new AssetRows.SkillPackage();row.id=id;row.resourceId=resourceId;row.nativeSkillId=reference(data,"skillId");row.skillName=Values.text(data,"name");row.description=Values.text(data,"description");row.relativeRoot=Values.text(data,"relativeRoot",id);row.zipSha256=Values.text(data,"zipSha256");row.uploadedBy=ownerId;init(row,source);skillPackage.insert(row);
        var sizes=Values.object(data,"sizes");for(var file:Values.object(data,"hashes").entrySet()){var child=new AssetRows.SkillPackageFile();child.packageId=id;child.relativePath=file.getKey();child.sha256=String.valueOf(file.getValue());Object size=sizes.get(file.getKey());child.sizeBytes=size instanceof Number n?n.longValue():null;copyMeta(child,row);skillPackageFile.insert(child);}return skillDocument(row);
    }
    private RecordDocument skillDocument(AssetRows.SkillPackage row){var data=new LinkedHashMap<String,Object>();data.put("id",row.id);data.put("resourceId",row.resourceId);data.put("name",row.skillName);data.put("description",row.description);data.put("zipSha256",row.zipSha256);if(row.nativeSkillId!=null)data.put("skillId",row.nativeSkillId);data.put("relativeRoot",row.relativeRoot);var hashes=new LinkedHashMap<String,Object>();var sizes=new LinkedHashMap<String,Object>();for(var f:"DELETED".equals(row.statusCd)?skillPackageFile.deleted(row.id):skillPackageFile.list(row.id)){hashes.put(f.relativePath,f.sha256);if(f.sizeBytes!=null)sizes.put(f.relativePath,f.sizeBytes);}data.put("hashes",hashes);if(!sizes.isEmpty())data.put("sizes",sizes);return support.document("skill-version",row,row.uploadedBy,row.resourceId,data);}
    private void init(DomainRow row,LegacyRecord source){if(source==null)support.initialize(row);else support.initialize(row,source);}
    private static void copyMeta(DomainRow row,DomainRow parent){row.version=parent.version;row.statusCd=parent.statusCd;row.createdAt=parent.createdAt;row.updatedAt=parent.updatedAt;}
    private static boolean valid(DomainRow row){return row!=null&&"VALID".equals(row.statusCd);}
    private static String reference(Map<String,Object> data,String key){String value=Values.text(data,key);return value.isBlank()?null:value;}
    /** 用明确状态列保留组织字段的输入形态，不把空值写进组织外键。 */
    private static String ownerOrgFieldState(Map<String,Object> data){return !data.containsKey("ownerOrgId")?"ABSENT":data.get("ownerOrgId")==null?"NULL":Values.text(data,"ownerOrgId").isEmpty()?"EMPTY":"VALUE";}
    private static ApiException conflict(){return new ApiException(409,"CONFLICT","固定版本已存在或资源已删除");}
    private void writeDefinition(AssetRows.Revision parent,Map<String,Object> data){writeDefinition(parent,data,publishedReferences(data));}
    private void writeDefinition(AssetRows.Revision parent,Map<String,Object> data,Map<String,String> pins){
        requireMappedFields(data);Map<String,Object> config=Values.object(data,"config");switch(parent.resourceType){
            case "AGENT" -> {var row=codec.agentDefinition(parent.id,config);copyMeta(row,parent);var previous=agentDefinition.find(parent.id);if(previous==null)agentDefinition.insert(row);else support.changed(agentDefinition.update(row,previous.version));}
            case "MODEL" -> {var row=codec.modelDefinition(parent.id,config);copyMeta(row,parent);var previous=modelDefinition.find(parent.id);if(previous==null)modelDefinition.insert(row);else support.changed(modelDefinition.update(row,previous.version));}
            case "TOOL" -> {var row=codec.toolDefinition(parent.id,config);copyMeta(row,parent);var previous=toolDefinition.find(parent.id);if(previous==null)toolDefinition.insert(row);else support.changed(toolDefinition.update(row,previous.version));}
            case "HTTP_REQUEST" -> {var row=codec.httpRequestDefinition(parent.id,config);copyMeta(row,parent);var previous=httpRequestDefinition.find(parent.id);if(previous==null)httpRequestDefinition.insert(row);else support.changed(httpRequestDefinition.update(row,previous.version));}
            case "SCRIPT" -> {var row=codec.scriptDefinition(parent.id,config);copyMeta(row,parent);var previous=scriptDefinition.find(parent.id);if(previous==null)scriptDefinition.insert(row);else support.changed(scriptDefinition.update(row,previous.version));}
            case "SKILL" -> {var row=codec.skillDefinition(parent.id,config);copyMeta(row,parent);var previous=skillDefinition.find(parent.id);if(previous==null)skillDefinition.insert(row);else support.changed(skillDefinition.update(row,previous.version));}
            case "MCP" -> {var row=codec.mcpDefinition(parent.id,config);copyMeta(row,parent);var previous=mcpDefinition.find(parent.id);if(previous==null)mcpDefinition.insert(row);else support.changed(mcpDefinition.update(row,previous.version));}
            case "WORKFLOW" -> {var row=codec.workflowDefinition(parent.id,config);copyMeta(row,parent);var previous=workflowDefinition.find(parent.id);if(previous==null)workflowDefinition.insert(row);else support.changed(workflowDefinition.update(row,previous.version));}
            case "KNOWLEDGE" -> {var row=codec.knowledgeBaseDefinition(parent.id,config);copyMeta(row,parent);var previous=knowledgeBaseDefinition.find(parent.id);if(previous==null)knowledgeBaseDefinition.insert(row);else support.changed(knowledgeBaseDefinition.update(row,previous.version));}
            case "GRAPH" -> {var row=codec.graphDefinition(parent.id,config);copyMeta(row,parent);var previous=graphDefinition.find(parent.id);if(previous==null)graphDefinition.insert(row);else support.changed(graphDefinition.update(row,previous.version));}
            default -> throw new ApiException(400,"INVALID_RESOURCE_TYPE","未知资源类型");
        }
        writeRelations(parent,data,config,pins);
    }
    private Map<String,Object> readDefinition(AssetRows.Revision row,AssetRevisionBatch batch){
        Map<String,Object> config=switch(row.resourceType){
            case "AGENT" -> codec.config(batch==null?agentDefinition.find(row.id):batch.agents.get(row.id));
            case "MODEL" -> codec.config(batch==null?modelDefinition.find(row.id):batch.models.get(row.id));
            case "TOOL" -> codec.config(batch==null?toolDefinition.find(row.id):batch.tools.get(row.id));
            case "HTTP_REQUEST" -> codec.config(batch==null?httpRequestDefinition.find(row.id):batch.httpRequests.get(row.id));
            case "SCRIPT" -> codec.config(batch==null?scriptDefinition.find(row.id):batch.scripts.get(row.id));
            case "SKILL" -> codec.config(batch==null?skillDefinition.find(row.id):batch.skills.get(row.id));
            case "MCP" -> codec.config(batch==null?mcpDefinition.find(row.id):batch.mcps.get(row.id));
            case "WORKFLOW" -> codec.config(batch==null?workflowDefinition.find(row.id):batch.workflows.get(row.id));
            case "KNOWLEDGE" -> codec.config(batch==null?knowledgeBaseDefinition.find(row.id):batch.knowledgeBases.get(row.id));
            case "GRAPH" -> codec.config(batch==null?graphDefinition.find(row.id):batch.graphs.get(row.id));
            default -> throw new ApiException(500,"STORAGE_CORRUPTED","资源类型缺少定义");
        };
        readRelations(row,config,batch);return config;
    }
    private void saveRevisionTag(AssetRows.RevisionTag row,DomainRow parent){var previous=revisionTag.find(row.revisionId,row.tag);copyMeta(row,parent);if(previous==null)revisionTag.insert(row);else{row.version=previous.version+1;row.createdAt=previous.createdAt;support.changed(revisionTag.update(row,previous.version));}}
    private void saveDependency(AssetRows.Dependency row,DomainRow parent){var previous=dependency.find(row.id);copyMeta(row,parent);if(previous==null)dependency.insert(row);else{row.version=previous.version+1;row.createdAt=previous.createdAt;support.changed(dependency.update(row,previous.version));}}
    private void saveScriptArgument(AssetRows.ScriptArgument row,DomainRow parent){var previous=scriptArgument.find(row.packageId,row.ordinal);copyMeta(row,parent);if(previous==null)scriptArgument.insert(row);else{row.version=previous.version+1;row.createdAt=previous.createdAt;support.changed(scriptArgument.update(row,previous.version));}}
    private void saveSkillPackageFile(AssetRows.SkillPackageFile row,DomainRow parent){var previous=skillPackageFile.find(row.packageId,row.relativePath);copyMeta(row,parent);if(previous==null)skillPackageFile.insert(row);else{row.version=previous.version+1;row.createdAt=previous.createdAt;support.changed(skillPackageFile.update(row,previous.version));}}
    private void saveModelCapability(AssetRows.ModelCapability row,DomainRow parent){var previous=modelCapability.find(row.revisionId,row.capability);copyMeta(row,parent);if(previous==null)modelCapability.insert(row);else{row.version=previous.version+1;row.createdAt=previous.createdAt;support.changed(modelCapability.update(row,previous.version));}}
    private void saveMcpTool(AssetRows.McpTool row,DomainRow parent){var previous=mcpTool.find(row.revisionId,row.toolName);copyMeta(row,parent);if(previous==null)mcpTool.insert(row);else{row.version=previous.version+1;row.createdAt=previous.createdAt;support.changed(mcpTool.update(row,previous.version));}}
    private void saveMcpAllowedTool(AssetRows.McpAllowedTool row,DomainRow parent){var previous=mcpAllowedTool.find(row.revisionId,row.toolName);copyMeta(row,parent);if(previous==null)mcpAllowedTool.insert(row);else{row.version=previous.version+1;row.createdAt=previous.createdAt;support.changed(mcpAllowedTool.update(row,previous.version));}}
    private void saveWorkflowNode(AssetRows.WorkflowNode row,DomainRow parent){var previous=workflowNode.find(row.revisionId,row.nodeId);copyMeta(row,parent);if(previous==null)workflowNode.insert(row);else{row.version=previous.version+1;row.createdAt=previous.createdAt;support.changed(workflowNode.update(row,previous.version));}}
    private void saveWorkflowEdge(AssetRows.WorkflowEdge row,DomainRow parent){var previous=workflowEdge.find(row.revisionId,row.edgeId);copyMeta(row,parent);if(previous==null)workflowEdge.insert(row);else{row.version=previous.version+1;row.createdAt=previous.createdAt;support.changed(workflowEdge.update(row,previous.version));}}
    /** 给知识/图谱生成版本外键；不按资源ID猜造发布revision。 */
    public String resolvePublishedRevisionId(String resourceId,long version){var row=revision.importedPublished(resourceId,version);return row==null?null:row.id;}
    /** 为权限域提供SQL筛选后的目录适配入口。 */
    public List<RecordDocument> listResources(String type,List<String> ids){return listResources(type,null,ids,0,Integer.MAX_VALUE);}
    /** 按类型及权限ID范围批量装配目录与当前发布版；null沿用未筛选语义，空ID返回空列表。 */
    public List<ResourceListEntry> listResourceEntries(String type,List<String> ids){
        if(ids!=null&&ids.isEmpty())return List.of();
        var resources=resource.list(type,null,ids,0,Integer.MAX_VALUE);
        if(resources.isEmpty())return List.of();
        var resourceIds=resources.stream().map(row->row.id).toList();
        var drafts=AssetRevisionBatch.index(revision.drafts(resourceIds),row->row.resourceId);
        for(var row:resources)if(!drafts.containsKey(row.id))throw new ApiException(500,"STORAGE_CORRUPTED","资源缺少草稿版本");
        // 精确ID即使命中墓碑或草稿也阻止回退，不能只依赖目录中的发布指针。
        var exact=AssetRevisionBatch.index(revision.findAll(resources.stream().map(this::catalogPublishedId).toList()),row->row.id);
        var missing=new LinkedHashMap<String,Long>();
        for(var row:resources)if(!exact.containsKey(catalogPublishedId(row)))missing.put(row.id,row.publishedVersion==null?0:row.publishedVersion);
        Map<String,AssetRows.Revision> fallback=missing.isEmpty()?Map.of():AssetRevisionBatch.index(revision.publishedForResources(missing),row->row.resourceId);
        var published=new LinkedHashMap<String,AssetRows.Revision>();
        var selected=new LinkedHashMap<String,AssetRows.Revision>();
        for(var row:drafts.values())selected.put(row.id,row);
        for(var row:resources){
            var version=exact.get(catalogPublishedId(row));
            if(version==null)version=fallback.get(row.id);
            if(valid(version)&&!"DRAFT".equals(version.revisionKind)){published.put(row.id,version);selected.put(version.id,version);}
        }
        var batch=readRevisionBatch(new ArrayList<>(selected.values()));
        var result=new ArrayList<ResourceListEntry>();
        for(var row:resources)result.add(new ResourceListEntry(resourceDocument(row,drafts.get(row.id),batch),Optional.ofNullable(published.get(row.id)).map(version->revisionDocument(version,batch))));
        return List.copyOf(result);
    }
    /** 与目录消费者的publishedVersion缺省0保持一致，支持资源ID本身包含冒号。 */
    private String catalogPublishedId(AssetRows.Resource row){return row.id+":"+(row.publishedVersion==null?0:row.publishedVersion);}
    /** 每个实际出现的类型和关系各读取一次，只查询本次草稿和发布版所需的领域行。 */
    private AssetRevisionBatch readRevisionBatch(List<AssetRows.Revision> revisions){
        var batch=new AssetRevisionBatch();
        var ids=revisions.stream().map(row->row.id).toList();
        batch.tags=AssetRevisionBatch.group(revisionTag.listForRevisions(ids),row->row.revisionId);
        batch.dependencies=AssetRevisionBatch.group(dependency.listForRevisions(ids),row->row.revisionId);
        var types=new LinkedHashMap<String,List<String>>();
        for(var row:revisions)types.computeIfAbsent(row.resourceType,ignored->new ArrayList<>()).add(row.id);
        for(var entry:types.entrySet()){
            var typeIds=entry.getValue();
            // 类型find原本包含DELETED行；批量读取保持相同边界，仅关系列表过滤VALID。
            switch(entry.getKey()){
                case "AGENT" -> batch.agents=AssetRevisionBatch.index(agentDefinition.findForRevisions(typeIds),row->row.revisionId);
                case "MODEL" -> {batch.models=AssetRevisionBatch.index(modelDefinition.findForRevisions(typeIds),row->row.revisionId);batch.capabilities=AssetRevisionBatch.group(modelCapability.listForRevisions(typeIds),row->row.revisionId);}
                case "TOOL" -> batch.tools=AssetRevisionBatch.index(toolDefinition.findForRevisions(typeIds),row->row.revisionId);
                case "HTTP_REQUEST" -> batch.httpRequests=AssetRevisionBatch.index(httpRequestDefinition.findForRevisions(typeIds),row->row.revisionId);
                case "SCRIPT" -> batch.scripts=AssetRevisionBatch.index(scriptDefinition.findForRevisions(typeIds),row->row.revisionId);
                case "SKILL" -> batch.skills=AssetRevisionBatch.index(skillDefinition.findForRevisions(typeIds),row->row.revisionId);
                case "MCP" -> {batch.mcps=AssetRevisionBatch.index(mcpDefinition.findForRevisions(typeIds),row->row.revisionId);batch.mcpTools=AssetRevisionBatch.group(mcpTool.listForRevisions(typeIds),row->row.revisionId);batch.allowedTools=AssetRevisionBatch.group(mcpAllowedTool.listForRevisions(typeIds),row->row.revisionId);}
                case "WORKFLOW" -> {batch.workflows=AssetRevisionBatch.index(workflowDefinition.findForRevisions(typeIds),row->row.revisionId);batch.nodes=AssetRevisionBatch.group(workflowNode.listForRevisions(typeIds),row->row.revisionId);batch.edges=AssetRevisionBatch.group(workflowEdge.listForRevisions(typeIds),row->row.revisionId);}
                case "KNOWLEDGE" -> batch.knowledgeBases=AssetRevisionBatch.index(knowledgeBaseDefinition.findForRevisions(typeIds),row->row.revisionId);
                case "GRAPH" -> batch.graphs=AssetRevisionBatch.index(graphDefinition.findForRevisions(typeIds),row->row.revisionId);
                default -> throw new ApiException(500,"STORAGE_CORRUPTED","资源类型缺少定义");
            }
        }
        return batch;
    }
    private void writeRelations(AssetRows.Revision parent,Map<String,Object> data,Map<String,Object> config,Map<String,String> pins){
        revisionTag.retire(parent.id);int order=0;for(String tag:new LinkedHashSet<>(Values.strings(data,"tags"))){var row=new AssetRows.RevisionTag();row.revisionId=parent.id;row.tag=tag;row.ordinal=order++;saveRevisionTag(row,parent);}
        dependency.retire(parent.id);Map<String,Object> versions=Values.object(data,"bindingVersions");Set<String> inferred=new LinkedHashSet<>();order=0;
        for(var binding:inferredBindings(parent.resourceType,config).entrySet()){String target=binding.getValue();if(target.isBlank())continue;inferred.add(target);saveBinding(parent,target,"CONFIG",binding.getKey(),versions,pins,bindingOrder(data,target,order++));}
        List<String> explicit=data.containsKey("explicitBindings")?Values.strings(data,"explicitBindings"):Values.strings(data,"bindings").stream().filter(id->!inferred.contains(id)).toList();
        for(String target:new LinkedHashSet<>(explicit))if(!target.isBlank())saveBinding(parent,target,"EXPLICIT","explicit",versions,pins,bindingOrder(data,target,order++));
        // 旧快照bindings中无法从当前支持的配置推导的条目仍保留为显式绑定，不丢历史可执行依赖。
        Set<String> retained=new HashSet<>(explicit);retained.addAll(inferred);for(String target:Values.strings(data,"bindings"))if(!target.isBlank()&&retained.add(target))saveBinding(parent,target,"EXPLICIT","legacy",versions,pins,bindingOrder(data,target,order++));
        for(String target:versions.keySet())if(!retained.contains(target))saveBinding(parent,target,"CONFIG","_versionOnly",versions,pins,order++);
        switch(parent.resourceType){
            case "MODEL" -> {modelCapability.retire(parent.id);order=0;for(String cap:new LinkedHashSet<>(Values.strings(config,"capabilities"))){var row=new AssetRows.ModelCapability();row.revisionId=parent.id;row.capability=cap;row.ordinal=order++;saveModelCapability(row,parent);}}
            case "MCP" -> {mcpTool.retire(parent.id);mcpAllowedTool.retire(parent.id);order=0;for(var tool:maps(config.get("tools"))){var row=new AssetRows.McpTool();row.revisionId=parent.id;row.toolName=Values.text(tool,"name");row.description=nullableText(tool,"description");row.title=nullableText(tool,"title");row.inputSchema=jsonField(tool,"inputSchema");row.outputSchema=jsonField(tool,"outputSchema");row.annotations=jsonField(tool,"annotations");row.metadata=jsonField(tool,"_meta");row.ordinal=order++;saveMcpTool(row,parent);}order=0;for(String name:new LinkedHashSet<>(Values.strings(config,"allowedTools"))){var row=new AssetRows.McpAllowedTool();row.revisionId=parent.id;row.toolName=name;row.ordinal=order++;saveMcpAllowedTool(row,parent);}}
            case "WORKFLOW" -> writeWorkflow(parent,config);
            default -> { }
        }
    }
    private void saveBinding(AssetRows.Revision parent,String target,String source,String key,Map<String,Object> versions,Map<String,String> pins,int ordinal){
        var row=new AssetRows.Dependency();row.id=stableId(parent.id+"\0"+source+"\0"+key+"\0"+target);row.revisionId=parent.id;row.targetResourceId=target;row.bindingSource=source;row.bindingKey=key;row.bindingRole="_versionOnly".equals(key)?"VERSION_ONLY":"EXPLICIT".equals(source)?"RESOURCE":key;row.ordinal=ordinal;
        if(versions.containsKey(target)){row.targetPublishedVersion=Values.number(versions,target,0);row.targetRevisionId=resolvePublishedRevisionId(target,row.targetPublishedVersion);}
        if(pins.containsKey(target))row.targetRevisionId=pins.get(target);saveDependency(row,parent);
    }
    private Map<String,String> inferredBindings(String type,Map<String,Object> config){
        var out = new LinkedHashMap<String, String>();
        List<String> keys = switch (type) {
            case "AGENT" -> List.of("modelId");
            case "KNOWLEDGE" ->
                    List.of("embeddingModelId", "rerankModelId", "visionModelId", "ocrModelId", "policyResourceId");
            case "GRAPH" -> List.of("modelId", "extractionModelId", "knowledgeId");
            case "TOOL" -> switch (Values.text(config, "kind")) {
                case "SCRIPT" -> List.of("scriptId");
                case "HTTP_REQUEST" -> List.of("httpRequestId");
                default -> List.of();
            };
            default -> List.of();
        };
        for (String key : keys) {
            String value = Values.text(config, key);
            if (!value.isBlank()) out.put(key, value);
        }
        if("MCP".equals(type)&&"STDIO".equals(Values.text(config,"transport"))){var script=scriptPackage.find(Values.text(config,"scriptVersionId"));if(script!=null)out.put("scriptVersionId",script.resourceId);}
        if("WORKFLOW".equals(type))for(var node:maps(config.get("nodes"))){var c=Values.object(node,"config");for(String key:List.of("resourceId","agentId","modelId","skillId","toolId","knowledgeId","graphId")){String target=Values.text(c,key);if(!target.isBlank())out.put("node:"+Values.text(node,"id")+":"+key,target);}}
        return out;
    }
    private void readRelations(AssetRows.Revision row,Map<String,Object> config,AssetRevisionBatch batch){
        switch(row.resourceType){
            case "MODEL" -> config.put("capabilities",(batch==null?("DELETED".equals(row.statusCd)?modelCapability.deleted(row.id):modelCapability.list(row.id)):batch.capabilities.getOrDefault(row.id,List.of())).stream().map(r->r.capability).toList());
            case "MCP" -> {config.put("tools",(batch==null?("DELETED".equals(row.statusCd)?mcpTool.deleted(row.id):mcpTool.list(row.id)):batch.mcpTools.getOrDefault(row.id,List.of())).stream().map(t->{var tool=new LinkedHashMap<String,Object>();tool.put("name",t.toolName);put(tool,"description",t.description);put(tool,"title",t.title);putJson(tool,"inputSchema",t.inputSchema);putJson(tool,"outputSchema",t.outputSchema);putJson(tool,"annotations",t.annotations);putJson(tool,"_meta",t.metadata);return tool;}).toList());config.put("allowedTools",(batch==null?("DELETED".equals(row.statusCd)?mcpAllowedTool.deleted(row.id):mcpAllowedTool.list(row.id)):batch.allowedTools.getOrDefault(row.id,List.of())).stream().map(t->t.toolName).toList());}
            case "WORKFLOW" -> readWorkflow(row,config,batch);
            default -> { }
        }
    }
    private void writeWorkflow(AssetRows.Revision parent,Map<String,Object> config){
        workflowEdge.retire(parent.id);workflowNode.retire(parent.id);int order=0;
        for(var node:maps(config.get("nodes"))){
            var c=Values.object(node,"config");var row=new AssetRows.WorkflowNode();row.revisionId=parent.id;row.nodeId=Values.text(node,"id");row.nodeType=Values.text(node,"type");row.name=nullableText(node,"name");row.ordinal=order++;row.nodeFields=support.json(new ArrayList<>(node.keySet()));row.configFields=support.json(new ArrayList<>(c.keySet()));row.blankConfigReferences=support.json(c.entrySet().stream().filter(e->"".equals(e.getValue())).map(Map.Entry::getKey).toList());row.inputMapping=jsonField(node,"inputMap");row.layout=jsonField(node,"position");
            for(String key:List.of("resourceId","agentId","modelId","skillId","toolId","knowledgeId","graphId")){String value=reference(c,key);if(value!=null){row.targetResourceId=value;row.targetBindingKey=key;break;}}
            row.resourceParameterId=reference(c,"resourceId");row.agentResourceId=reference(c,"agentId");row.overrideModelId=reference(c,"modelId");row.skillResourceId=reference(c,"skillId");row.toolResourceId=reference(c,"toolId");row.knowledgeResourceId=reference(c,"knowledgeId");row.graphResourceId=reference(c,"graphId");
            row.promptTemplate=jsonField(c,"prompt");row.timeoutSeconds=integer(c,"timeoutSeconds");row.inputSchema=jsonField(c,"inputSchema");row.outputSchema=jsonField(c,"outputSchema");row.resultSchema=jsonField(c,"resultSchema");row.argumentMapping=jsonField(c,"arguments");row.conditionExpression=jsonField(c,"expression");row.formSchema=jsonField(c,"formSchema");
            row.queryExpression=jsonField(c,"query");row.inputExpression=jsonField(c,"input");row.topKExpression=jsonField(c,"topK");row.startIdExpression=jsonField(c,"startId");row.endIdExpression=jsonField(c,"endId");row.maxDepthExpression=jsonField(c,"maxDepth");row.humanFields=jsonField(c,"fields");row.humanOptions=jsonField(c,"options");row.humanExpiresAt=jsonField(c,"expiresAt");row.humanTimeoutSeconds=integer(c,"expiresInSeconds");row.humanSchema=jsonField(c,"schema");row.strategy=nullableText(c,"strategy");row.expressionLeft=jsonField(c,"left");row.expressionRight=jsonField(c,"right");row.expressionOp=nullableText(c,"operator");saveWorkflowNode(row,parent);
        }
        order=0;for(var edge:maps(config.get("edges"))){var row=new AssetRows.WorkflowEdge();row.revisionId=parent.id;row.edgeFields=support.json(new ArrayList<>(edge.keySet()));row.edgeId=Values.text(edge,"id",stableId(Values.text(edge,"source")+"\0"+Values.text(edge,"target")+"\0"+order));row.sourceNodeId=Values.text(edge,"source");row.targetNodeId=Values.text(edge,"target");row.ordinal=order++;row.conditionExpression=jsonField(edge,"condition");row.layout=jsonField(edge,"style");saveWorkflowEdge(row,parent);}
    }
    private void readWorkflow(AssetRows.Revision parent,Map<String,Object> config,AssetRevisionBatch batch){
        var nodes=new ArrayList<Map<String,Object>>();for(var row:batch==null?("DELETED".equals(parent.statusCd)?workflowNode.deleted(parent.id):workflowNode.list(parent.id)):batch.nodes.getOrDefault(parent.id,List.of())){
            var node=new LinkedHashMap<String,Object>();for(Object field:support.list(row.nodeFields))node.put(String.valueOf(field),null);node.put("id",row.nodeId);node.put("type",row.nodeType);put(node,"name",row.name);putJson(node,"position",row.layout);putJson(node,"inputMap",row.inputMapping);var c=new LinkedHashMap<String,Object>();for(Object field:support.list(row.configFields))c.put(String.valueOf(field),null);for(Object field:support.list(row.blankConfigReferences))c.put(String.valueOf(field),"");
            put(c,"resourceId",row.resourceParameterId);put(c,"agentId",row.agentResourceId);put(c,"modelId",row.overrideModelId);put(c,"skillId",row.skillResourceId);put(c,"toolId",row.toolResourceId);put(c,"knowledgeId",row.knowledgeResourceId);put(c,"graphId",row.graphResourceId);
            putJson(c,"prompt",row.promptTemplate);put(c,"timeoutSeconds",row.timeoutSeconds);putJson(c,"inputSchema",row.inputSchema);putJson(c,"outputSchema",row.outputSchema);putJson(c,"resultSchema",row.resultSchema);putJson(c,"arguments",row.argumentMapping);putJson(c,"expression",row.conditionExpression);putJson(c,"formSchema",row.formSchema);putJson(c,"query",row.queryExpression);putJson(c,"input",row.inputExpression);putJson(c,"topK",row.topKExpression);putJson(c,"startId",row.startIdExpression);putJson(c,"endId",row.endIdExpression);putJson(c,"maxDepth",row.maxDepthExpression);putJson(c,"fields",row.humanFields);putJson(c,"options",row.humanOptions);putJson(c,"expiresAt",row.humanExpiresAt);put(c,"expiresInSeconds",row.humanTimeoutSeconds);putJson(c,"schema",row.humanSchema);put(c,"strategy",row.strategy);putJson(c,"left",row.expressionLeft);putJson(c,"right",row.expressionRight);put(c,"operator",row.expressionOp);if(node.containsKey("config")||!c.isEmpty())node.put("config",c);nodes.add(node);
        }
        config.put("nodes",nodes);var edges=new ArrayList<Map<String,Object>>();for(var row:batch==null?("DELETED".equals(parent.statusCd)?workflowEdge.deleted(parent.id):workflowEdge.list(parent.id)):batch.edges.getOrDefault(parent.id,List.of())){var edge=new LinkedHashMap<String,Object>();for(Object field:support.list(row.edgeFields))edge.put(String.valueOf(field),null);if(edge.containsKey("id"))edge.put("id",row.edgeId);edge.put("source",row.sourceNodeId);edge.put("target",row.targetNodeId);putJson(edge,"condition",row.conditionExpression);putJson(edge,"style",row.layout);edges.add(edge);}config.put("edges",edges);
    }
    private int bindingOrder(Map<String,Object> data,String target,int fallback){int position=Values.strings(data,"bindings").indexOf(target);return position<0?Values.strings(data,"bindings").size()+fallback:position;}
    private String definitionHash(Map<String,Object> data,Map<String,String> pins){
        var content=new TreeMap<String,Object>();for(String field:List.of("type","name","description","ownerOrgId","category","emoji","versionNotes"))content.put(field,Values.text(data,field));content.put("ownerOrgFieldState",ownerOrgFieldState(data));content.put("tags",new ArrayList<>(new LinkedHashSet<>(Values.strings(data,"tags"))));
        var c=Values.object(data,"config");var normalized=new LinkedHashMap<>(c);for(String key:List.of("modelId","embeddingModelId","rerankModelId","visionModelId","ocrModelId","scriptId","scriptVersionId","skillVersionId","extractionModelId","knowledgeId"))if("".equals(normalized.get(key)))normalized.remove(key);
        switch(Values.text(data,"type")){case "MODEL"->normalized.putIfAbsent("capabilities",List.of());case "MCP"->{normalized.putIfAbsent("tools",List.of());normalized.putIfAbsent("allowedTools",List.of());}case "WORKFLOW"->{normalized.putIfAbsent("nodes",List.of());normalized.putIfAbsent("edges",List.of());}default->{}}
        content.put("config",normalized);var inferred=new LinkedHashSet<>(inferredBindings(Values.text(data,"type"),c).values());List<String> explicit=data.containsKey("explicitBindings")?Values.strings(data,"explicitBindings"):Values.strings(data,"bindings").stream().filter(id->!inferred.contains(id)).toList();var all=new LinkedHashSet<>(inferred);all.addAll(explicit);all.addAll(Values.strings(data,"bindings"));content.put("bindings",new TreeSet<>(all));content.put("explicitBindings",new TreeSet<>(explicit));content.put("bindingVersions",Values.object(data,"bindingVersions"));content.put("dependencyRevisions",pins);
        return sha(support.json(canonical(content)));
    }
    private Object canonical(Object value){if(value instanceof Map<?,?> map){var result=new TreeMap<String,Object>();map.forEach((key,v)->result.put(String.valueOf(key),canonical(v)));return result;}if(value instanceof List<?> list)return list.stream().map(this::canonical).toList();if(value instanceof Number n)return new java.math.BigDecimal(n.toString()).stripTrailingZeros();return value;}
    private static String sha(String text){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));}catch(Exception e){throw new IllegalStateException(e);}}
    private static String stableId(String text){return UUID.nameUUIDFromBytes(text.getBytes(StandardCharsets.UTF_8)).toString();}
    private String jsonField(Map<String,Object> map,String field){return map.containsKey(field)?support.json(map.get(field)):null;}
    private static String nullableText(Map<String,Object> map,String field){return map.get(field)==null?null:String.valueOf(map.get(field));}
    private static Integer integer(Map<String,Object> map,String field){return map.get(field)==null?null:(int)Values.number(map,field,0);}
    private static void put(Map<String,Object> map,String key,Object value){if(value!=null)map.put(key,value);}
    private void putJson(Map<String,Object> map,String key,String value){if(value!=null)map.put(key,support.value(value));}
    private List<Map<String,Object>> maps(Object value){if(!(value instanceof List<?> list))return List.of();return list.stream().map(support::map).toList();}
    /** 在一次短事务中冻结完整执行范围，按真实依赖快照匹配不可变revision。 */
    public Map<String,String> resolveSnapshots(Map<String,Map<String,Object>> snapshots){return locked("asset-execution-snapshots",()->{
        var resolved=new LinkedHashMap<String,String>();var stack=new LinkedHashSet<String>();for(String id:snapshots.keySet())freezeSnapshot(id,snapshots,resolved,stack);return Collections.unmodifiableMap(resolved);
    });}
    private String freezeSnapshot(String id,Map<String,Map<String,Object>> snapshots,Map<String,String> resolved,Set<String> stack){
        if(resolved.containsKey(id))return resolved.get(id);if(!stack.add(id))throw new ApiException(409,"DEPENDENCY_CYCLE","历史执行快照包含循环依赖");
        var snapshot=snapshots.get(id);if(snapshot==null)throw new ApiException(409,"MISSING_SNAPSHOT_RESOURCE","执行范围缺少依赖快照");var identity=resource.find(id);if(identity==null)throw new ApiException(409,"MISSING_SNAPSHOT_RESOURCE","执行快照缺少原资源");
        var pins=new LinkedHashMap<String,String>();var versions=Values.object(snapshot,"bindingVersions");for(String target:bindingIds(snapshot)){
            if(snapshots.containsKey(target))pins.put(target,freezeSnapshot(target,snapshots,resolved,stack));
            else {if(!versions.containsKey(target))throw new ApiException(409,"MISSING_DEPENDENCY_VERSION","执行快照未记录依赖版本："+target);String revisionId=resolvePublishedRevisionId(target,Values.number(versions,target,0));if(revisionId==null)throw new ApiException(409,"MISSING_DEPENDENCY_VERSION","执行依赖发布版本不存在："+target);pins.put(target,revisionId);}
        }
        String digest=definitionHash(snapshot,pins);long number=Values.number(snapshot,"publishedVersion",snapshot.get("resourceVersion") instanceof Number n?n.longValue():0);AssetRows.Revision candidate=null;Object compatibility=snapshot.get("resourceVersion");if(compatibility instanceof String reference&&!reference.isBlank())candidate=revision.find(reference);if(candidate==null&&number>0)candidate=revision.published(id,number);
        String result=null;
        if(valid(candidate)&&id.equals(candidate.resourceId)&&!"DRAFT".equals(candidate.revisionKind)&&digest.equals(candidate.definitionHash)&&sameSnapshotMetadata(candidate,snapshot,number))result=candidate.id;
        if(result==null)for(var previous:revision.list(id,"EXECUTION_SNAPSHOT"))if(digest.equals(previous.definitionHash)&&sameSnapshotMetadata(previous,snapshot,number)){result=previous.id;break;}
        if(result==null){var frozen=revisionRow(UUID.randomUUID().toString(),id,"EXECUTION_SNAPSHOT",snapshot);frozen.publishedVersion=number;frozen.definitionHash=digest;support.initialize(frozen);revision.insert(frozen);writeDefinition(frozen,snapshot,pins);result=frozen.id;}
        stack.remove(id);resolved.put(id,result);return result;
    }
    /** 快照复用保留发布号与时间原文；时间回退与读取投影一致，通用定义摘要不包含这些元数据。 */
    private boolean sameSnapshotMetadata(AssetRows.Revision row,Map<String,Object> snapshot,long number){
        String publishedAt=row.publishedAtValue!=null?row.publishedAtValue:row.publishedAt==null?null:support.instant(row.publishedAt);
        return number==(row.publishedVersion==null?0:row.publishedVersion)&&Objects.equals(snapshot.containsKey("publishedAt")?Values.text(snapshot,"publishedAt"):null,publishedAt)
                &&Objects.equals(snapshot.get("_diagnostic") instanceof Boolean value?value:null,row.diagnostic)&&Objects.equals(Values.text(snapshot,"status","DRAFT"),row.sourceStatus);
    }
    private Set<String> bindingIds(Map<String,Object> data){var ids=new LinkedHashSet<>(Values.strings(data,"bindings"));ids.addAll(Values.strings(data,"explicitBindings"));ids.addAll(inferredBindings(Values.text(data,"type"),Values.object(data,"config")).values());ids.remove("");return ids;}
    private Map<String,String> publishedReferences(Map<String,Object> data){
        var references=new LinkedHashMap<String,String>();var versions=Values.object(data,"bindingVersions");for(String target:bindingIds(data))if(versions.containsKey(target)){String id=resolvePublishedRevisionId(target,Values.number(versions,target,0));if(id!=null)references.put(target,id);}return references;
    }
    /** 两遍导入结束后以实际表查找版本并回填；保留来源CAS版本、时间和墓碑，不猜造父ID。 */
    public void reconcileImportedReferences(){locked("asset-import-references",()->{
        for(var row:dependency.unresolved()){var target=revision.importedPublished(row.targetResourceId,row.targetPublishedVersion);if(target==null)throw new ApiException(409,"MISSING_DEPENDENCY_VERSION","导入依赖版本缺失："+row.targetResourceId);row.targetRevisionId=target.id;support.changed(dependency.update(row,row.version));}
        for(var row:resource.importedResources())if(row.publishedVersion!=null&&row.publishedVersion>0){var published=revision.importedPublished(row.id,row.publishedVersion);if(published==null)throw new ApiException(409,"MISSING_PUBLISHED_REVISION","导入资源发布指针缺失："+row.id);if(!Objects.equals(row.publishedRevisionId,published.id)){row.publishedRevisionId=published.id;support.changed(resource.update(row,row.version));}}
        // 只有导入时尚未解析的PUBLISHED/DRAFT摘要需要补齐；已有执行快照的实际绑定不可改写。
        for(var row:revision.importedRevisions())if(valid(row)&&!"EXECUTION_SNAPSHOT".equals(row.revisionKind)){var pins=new LinkedHashMap<String,String>();for(var dep:dependency.list(row.id))if(!"VERSION_ONLY".equals(dep.bindingRole)&&dep.targetRevisionId!=null)pins.put(dep.targetResourceId,dep.targetRevisionId);String digest=definitionHash(revisionData(row),pins);if(!digest.equals(row.definitionHash)){row.definitionHash=digest;support.changed(revision.update(row,row.version));}}
        return null;
    });}
    /** 为迁移预检返回未映射字段路径；不记录字段值和凭证。 */
    public List<String> unmappedConfigurationFields(String type,Map<String,Object> config){
        var issues=new ArrayList<String>();for(String key:config.keySet())if(!AssetFieldCoverage.allowed(type).contains(key))issues.add("config."+key);
        if("WORKFLOW".equals(type))for(var node:maps(config.get("nodes"))){String path="config.nodes["+Values.text(node,"id")+"]";for(String key:node.keySet())if(!Set.of("id","type","name","position","inputMap","config").contains(key))issues.add(path+"."+key);for(String key:Values.object(node,"config").keySet())if(!Set.of("resourceId","agentId","modelId","skillId","toolId","knowledgeId","graphId","prompt","timeoutSeconds","inputSchema","outputSchema","resultSchema","arguments","expression","formSchema","query","input","topK","startId","endId","maxDepth","fields","options","expiresAt","expiresInSeconds","schema","strategy","left","right","operator").contains(key))issues.add(path+".config."+key);}
        if("WORKFLOW".equals(type))for(var edge:maps(config.get("edges")))for(String key:edge.keySet())if(!Set.of("id","source","target","condition","style").contains(key))issues.add("config.edges."+key);
        if("MCP".equals(type))for(var tool:maps(config.get("tools")))for(String key:tool.keySet())if(!Set.of("name","description","title","inputSchema","outputSchema","annotations","_meta").contains(key))issues.add("config.tools."+key);return issues;
    }
    private void requireMappedFields(Map<String,Object> data){var issues=unmappedConfigurationFields(Values.text(data,"type"),Values.object(data,"config"));if(!issues.isEmpty())throw new ApiException(409,"UNMAPPED_ASSET_FIELDS","资源字段尚未映射，拒绝丢弃："+String.join(",",issues));}
}
