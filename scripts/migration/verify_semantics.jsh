import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.migration.*;
import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import javax.sql.DataSource;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.lang.reflect.*;
import java.time.Instant;
import java.util.*;
import java.io.*;

/** 只读语义对账：真实Mapper读取含墓碑的行，领域Data装配投影；报告不含字段值。 */
class SemanticVerifier {
    final ObjectMapper json = new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    final Map<String,Route> routes = new LinkedHashMap<>();
    final List<String> retained = List.of("gap-governance-44393960-audit","gap-governance-44393960-head","gap-governance-b1a4b8bd-audit","gap-governance-b1a4b8bd-head","gap-governance-business","retention-probe-other");
    final Map<String,JsonNode> fixtures = new LinkedHashMap<>();
    final Set<String> fixtureSeen = new HashSet<>();
    final Set<String> sourceSeen = new HashSet<>();
    final Map<String,Map<String,Long>> counts = new LinkedHashMap<>();
    final Map<String,Long> categories = new TreeMap<>();
    final Map<String,String> sourceScriptResources=new HashMap<>();
    final List<MigrationRows.Source> scriptSources=new ArrayList<>();
    final List<MigrationRows.Source> archiveSources=new ArrayList<>();
    final Map<String,SourceReference> archiveSourceReferences=new HashMap<>();
    final Map<String,Object> summary = new LinkedHashMap<>();
    // 批准版本只用于完整性核验；规则文件内容绝不参与生成或放宽比较逻辑。
    final Map<String,String> approvedPolicyHashes=Map.of(
        "runtime-live/normalizations.json","f2f0450da7c4b42671c5431ffb4cd6f04ce3cc60feb1d59e0832d555e5fece6b",
        "files-memory/comparison_defaults.py","9d6bd00cae63a82a3b86127a8c28e8ecb30e94b438f60cdbc26b90bc16b0a8b0",
        "identity/access-history/normalization-policy.json","7273dded4299fd4315a467484e42a2577517a1ab9bd93c546df67e66a30417b0",
        "assets/semantics-default-rules.json","4fd8208c8875da188e8b824a1017d206674a4e688cdfac721ce9d5f27641a8fc",
        "files-memory/memory_defaults.py","3216464878aa8a234e0e617d634789ae9cc4866a5ae69281681d1777fa38c47e",
        "operations/r4/classification.md","2877d1641b57d69e7b9de93533b82656c245a8e83935e28cb6942d4df89cc71c",
        "runtime/r4-normalizations.json","016cd17bdce7c30e7a62d40ca8522d85dfd9bc21f6730942ffd9f0964fe8f228");
    BufferedWriter differences, normalizations;
    long differenceCount, normalizationCount, compared, sourceCount, retainedCount, fixtureCount;
    final Map<String,Map<String,JsonNode>> runtimeDefaults=Map.of(
        "runtime-run",Map.of("executionMode",node("STANDARD"),"cancelRequested",node(false),"apiKeyId",node(""),"requestId",node("")),
        "runtime-quota",Map.of("enabled",node(true),"enforcement",node("BLOCK")),
        "runtime-usage",Map.of("apiKeyId",node(""),"requestId",node(""),"modelName",node(""),"model",node("")),
        "runtime-schedule",Map.of("parameters",json.createObjectNode()));
    record Route(String domain,String data,String mapper,String lookup,String assemble) {}
    record Projection(RecordDocument document,DomainRow row) {}
    record PolicySnapshot(String path,String sha256) {}
    /** 旧源引用仅保留墓碑状态与原版本，不缓存正文或使用目标推导。 */
    record SourceReference(String statusCd,long version) {}

    SemanticVerifier() {
        add("organization","identity","Identity","Organization","document");
        add("user","identity","Identity","User","document");
        add("login-session","identity","Identity","LoginSession","document");
        add("resource-bundle","access","Access","ResourceBundle","document");
        add("resource-grant","access","Access","ResourceGrant","document");
        add("resource-bundle-grant","access","Access","BundleGrant","document");
        add("resource-favorite","access","Access","Favorite","document");
        add("platform-api-key","openapi","OpenApi","ApiKey","document");
        add("api-key-audit","openapi","OpenApi","ApiRequest","document");
        asset("resource","Resource","resourceDocument");
        asset("resource-version","Revision","revisionDocument");
        asset("script-version","ScriptPackage","scriptDocument");
        asset("skill-version","SkillPackage","skillDocument");
        String[][] runtime={{"session","Session"},{"run","Run"},{"message","Message"},{"event","Event"},{"interaction","Interaction"},{"agent-state","AgentState"},{"native-file","NativeFile"},{"schedule","Schedule"},{"schedule-trigger","ScheduleTrigger"},{"notification","Notification"},{"usage","Usage"},{"quota","Quota"}};
        for(var r:runtime)add("runtime-"+r[0],"runtime","Runtime",r[1],Character.toLowerCase(r[1].charAt(0))+r[1].substring(1)+"Document");
        add("file","files","File","File","document");
        add("file-write-job","files","File","FileWriteJob","document");
        add("file-folder","files","File","FileFolder","document");
        add("file-personal-entry","files","File","PersonalEntry","document");
        add("memory","memory","Memory","Memory","document");
        add("memory-audit","memory","Memory","MemoryAudit","document");
        add("memory-vector-job","memory","Memory","MemoryVectorJob","document");
        add("knowledge-document","knowledge","Knowledge","Document","document");
        add("knowledge-document-version","knowledge","Knowledge","DocumentVersion","documentVersion");
        add("knowledge-chunk","knowledge","Knowledge","Chunk","chunk");
        add("knowledge-job","knowledge","Knowledge","Job","job");
        add("graph-source","graph","Graph","Source","source");
        add("graph-entity","graph","Graph","Entity","entity");
        add("graph-relation","graph","Graph","Relation","relation");
        add("graph-version","graph","Graph","EntityVersion","entityVersion");
        add("graph-extraction","graph","Graph","Extraction","extraction");
        add("runtime-audit","operations","Operations","Audit","auditDocument");
        add("operations-audit-head","operations","Operations","AuditHead","headDocument");
        add("retention-policy","operations","Operations","RetentionPolicy","policyDocument");
        add("retention-archive","operations","Operations","Archive","archiveDocument");
    }
    void add(String kind,String domain,String group,String entity,String assembler) { routes.put(kind,new Route(domain,group+"Data",group+"Mapper","find"+entity,assembler)); }
    void asset(String kind,String entity,String assembler) { routes.put(kind,new Route("assets","AssetData",entity+"Mapper","find",assembler)); }
    Class<?> type(Route route,boolean mapper) throws Exception { return Class.forName("com.shenzhenenergy.newplatform.persistence."+route.domain()+"."+(mapper?route.mapper():route.data())); }
    String key(String kind,String id) { return kind+'\u0000'+id; }
    String hash(byte[] value) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value)); }
    String textHash(String value) throws Exception { return hash(value.getBytes(StandardCharsets.UTF_8)); }
    /** 按固定授权路径读取原始字节；缺文件直接失败，报告使用真实路径与实际摘要。 */
    Map<String,PolicySnapshot> policySnapshot(Path root,Map<String,String> approved) throws Exception {
        Map<String,PolicySnapshot> actual=new TreeMap<>();
        for(String relative:approved.keySet()){Path path=root.resolve(relative).toRealPath();actual.put(relative,new PolicySnapshot(path.toString(),hash(Files.readAllBytes(path))));}
        return Map.copyOf(actual);
    }
    /** 批准版本与本次开始、结束快照分别校验，避免报告旧摘要或运行中规则漂移。 */
    void requireApprovedPolicies(Map<String,PolicySnapshot> actual,Map<String,String> approved) {
        if(!actual.keySet().equals(approved.keySet()))throw new IllegalStateException("POLICY_SET_MISMATCH");
        for(var entry:actual.entrySet())if(!entry.getValue().sha256().equals(approved.get(entry.getKey())))throw new IllegalStateException("POLICY_NOT_APPROVED");
    }
    void requireStablePolicies(Map<String,PolicySnapshot> before,Map<String,PolicySnapshot> after) {
        if(!before.equals(after))throw new IllegalStateException("POLICY_CHANGED_DURING_RUN");
    }
    /** 仅记录读取结果；不加载Python模块，也不解析JSON来驱动规范化。 */
    Map<String,PolicySnapshot> normalizationPolicySnapshot() throws Exception {
        var actual=policySnapshot(Path.of("evidence/relational"),approvedPolicyHashes);
        Map<String,String> paths=new TreeMap<>(),hashes=new TreeMap<>();
        actual.forEach((relative,snapshot)->{paths.put(relative,snapshot.path());hashes.put(relative,snapshot.sha256());});
        summary.put("normalizationPolicyPaths",paths);summary.put("normalizationPolicyHashes",hashes);
        summary.put("approvedNormalizationPolicyHashes",approvedPolicyHashes);summary.put("normalizationPoliciesApproved",false);
        requireApprovedPolicies(actual,approvedPolicyHashes);summary.put("normalizationPoliciesApproved",true);return actual;
    }
    /** 边界产物只写当前证据目录，覆盖真实读取、批准不符、运行变化和文件缺失。 */
    int policyChecks() throws Exception {
        Path root=Path.of(System.getenv("SEMANTICS_OUTPUT")).resolve("tmp/policy-checks");Files.createDirectory(root);
        Files.writeString(root.resolve("approved.txt"),"approved",StandardCharsets.UTF_8,StandardOpenOption.CREATE_NEW);
        Map<String,String> expected=Map.of("approved.txt",textHash("approved"));var before=policySnapshot(root,expected);requireApprovedPolicies(before,expected);
        if(!before.get("approved.txt").path().equals(root.resolve("approved.txt").toRealPath().toString()))throw new IllegalStateException("POLICY_PATH_REPORT");
        requireStablePolicies(before,policySnapshot(root,expected));int checks=2;
        boolean rejected=false;try{requireApprovedPolicies(before,Map.of("approved.txt",textHash("unapproved")));}catch(IllegalStateException expectedFailure){rejected=true;}if(!rejected)throw new IllegalStateException("POLICY_APPROVAL_BOUNDARY");checks++;
        Files.writeString(root.resolve("approved.txt"),"changed",StandardCharsets.UTF_8);var changed=policySnapshot(root,expected);
        rejected=false;try{requireStablePolicies(before,changed);}catch(IllegalStateException expectedFailure){rejected=true;}if(!rejected)throw new IllegalStateException("POLICY_STABILITY_BOUNDARY");checks++;
        rejected=false;try{requireApprovedPolicies(changed,expected);}catch(IllegalStateException expectedFailure){rejected=true;}if(!rejected)throw new IllegalStateException("POLICY_CHANGED_APPROVAL_BOUNDARY");checks++;
        rejected=false;try{policySnapshot(root,Map.of("missing.txt",textHash("approved")));}catch(NoSuchFileException expectedFailure){rejected=true;}if(!rejected)throw new IllegalStateException("POLICY_MISSING_BOUNDARY");checks++;
        rejected=false;try{requireApprovedPolicies(Map.of(),expected);}catch(IllegalStateException expectedFailure){rejected=true;}if(!rejected)throw new IllegalStateException("POLICY_SET_BOUNDARY");return checks+1;
    }
    String sourceHash(MigrationRows.Source row) throws Exception {
        MessageDigest digest=MessageDigest.getInstance("SHA-256");
        for(String value:new String[]{row.kind,row.id,row.ownerId,row.resourceId,row.payload,Long.toString(row.version),row.statusCd,row.createdAt.toInstant().toString(),row.updatedAt.toInstant().toString()}){
            byte[] bytes=value==null?null:value.getBytes(StandardCharsets.UTF_8);digest.update(ByteBuffer.allocate(4).putInt(bytes==null?-1:bytes.length).array());if(bytes!=null)digest.update(bytes);
        }
        return HexFormat.of().formatHex(digest.digest());
    }
    // 对象键排序只用于摘要稳定；数组顺序、缺字段和显式null始终保留。
    JsonNode canonical(JsonNode value) {
        if(value.isObject()){ObjectNode out=json.createObjectNode();TreeSet<String> keys=new TreeSet<>();value.fieldNames().forEachRemaining(keys::add);for(String k:keys)out.set(k,canonical(value.get(k)));return out;}
        if(value.isArray()){ArrayNode out=json.createArrayNode();value.forEach(x->out.add(canonical(x)));return out;}
        return value;
    }
    String nodeHash(JsonNode value) throws Exception { return textHash(value==null?"MISSING":json.writeValueAsString(canonical(value))); }
    JsonNode node(Object value) { return json.valueToTree(value); }
    // 二级及更深对象键可能来自用户正文、文件路径或原生状态，仅显示键摘要。
    String segment(String value,int depth) throws Exception { return depth==0&&value.matches("[A-Za-z_][A-Za-z0-9_]{0,63}")?value:"keySha256:"+textHash(value); }
    void issue(String kind,String id,String path,String category,JsonNode expected,JsonNode actual) throws Exception {
        differenceCount++;categories.merge(category,1L,Long::sum);bump(kind,"differences");
        if(differences!=null){differences.write(json.writeValueAsString(Map.of("kind",kind,"id",id,"path",path,"category",category,"sourceHash",nodeHash(expected),"targetHash",nodeHash(actual))));differences.newLine();}
    }
    /** 仅记录已经满足精确规则的原节点摘要，绝不记录值或修改数据库。 */
    void accepted(MigrationRows.Source source,String path,String category,JsonNode expected,JsonNode actual) throws Exception {
        normalizationCount++;bump(source.kind,"normalizations");
        if(normalizations!=null){normalizations.write(json.writeValueAsString(Map.of("kind",source.kind,"id",source.id,"path",path,"category",category,"sourceHash",nodeHash(expected),"targetHash",nodeHash(actual))));normalizations.newLine();}
    }
    // 主代理已批准且仅限user信封的可选resourceId空引用等价；保留逐条摘要证据。
    void resourceReference(MigrationRows.Source source,RecordDocument document) throws Exception {
        if(source.kind.equals("user")&&(source.resourceId==null||source.resourceId.equals(""))&&(document.resourceId()==null||document.resourceId().equals(""))){
            if(!Objects.equals(source.resourceId,document.resourceId())){
                accepted(source,"/resourceId","ACCEPTED_USER_EMPTY_NULL_REFERENCE",node(source.resourceId),node(document.resourceId()));
            }
        }else diff(source.kind,source.id,"/resourceId",node(source.resourceId),node(document.resourceId()),0);
    }
    /** 源key必须不存在，目标节点的JSON类型和值必须精确等于已核实缺省。 */
    void missingDefault(MigrationRows.Source source,ObjectNode copy,JsonNode target,String field,JsonNode exact,String path,String category) throws Exception {
        if(!copy.has(field)&&target.has(field)&&exact.equals(target.get(field))){accepted(source,path,category,null,target.get(field));copy.set(field,target.get(field).deepCopy());}
    }
    /** 完整匹配旧FileService.local(file.id())引用；任何额外key、凭证或类型变化均继续报告。 */
    void fileDefaults(MigrationRows.Source source,ObjectNode copy,JsonNode target,String path) throws Exception {
        if(!copy.has("storage")&&copy.path("id").isTextual()&&!copy.path("id").asText().isEmpty()){
            ObjectNode expected=json.createObjectNode();expected.put("backend","local");expected.put("endpoint","");expected.put("region","");expected.put("bucket","");expected.put("key",copy.path("id").asText());expected.put("pathStyle",false);expected.put("accessKeyCredentialRef","");expected.put("secretKeyCredentialRef","");
            missingDefault(source,copy,target,"storage",expected,path+"/storage","ACCEPTED_FILE_LOCAL_STORAGE_DEFAULT");
        }
    }
    /** 复现旧ResourceService从源配置推导显式绑定；MCP包关联只使用旧源信封，不读取新目标。 */
    JsonNode legacyExplicit(JsonNode payload) throws Exception {
        Map<String,Object> data=json.convertValue(payload,Map.class),config=Values.object(data,"config");String type=Values.text(data,"type");Set<String> inferred=new LinkedHashSet<>();
        List<String> keys=switch(type){case "AGENT"->List.of("modelId");case "KNOWLEDGE"->List.of("embeddingModelId","rerankModelId","visionModelId","ocrModelId");case "GRAPH"->List.of("modelId","extractionModelId","knowledgeId");case "TOOL"->"SCRIPT".equals(Values.text(config,"kind"))?List.of("scriptId"):List.of();default->List.of();};
        for(String key:keys){String value=Values.text(config,key);if(!value.isBlank())inferred.add(value);}
        if(type.equals("MCP")&&Values.text(config,"transport").equals("STDIO")){
            String version=Values.text(config,"scriptVersionId");if(!version.isBlank()){if(!sourceScriptResources.containsKey(version)||sourceScriptResources.get(version)==null)return null;inferred.add(sourceScriptResources.get(version));}
        }
        if(type.equals("WORKFLOW")&&config.get("nodes") instanceof List<?> nodes)for(Object value:nodes)if(value instanceof Map<?,?> item){Map<String,Object> fields=json.convertValue(item,Map.class),c=Values.object(fields,"config");for(String key:List.of("resourceId","agentId","modelId","skillId","toolId","knowledgeId","graphId")){String id=Values.text(c,key);if(!id.isBlank())inferred.add(id);}}
        inferred.remove("");return node(Values.strings(data,"bindings").stream().filter(id->!inferred.contains(id)).distinct().toList());
    }
    /** 资产与明确运行快照共用已批准字段，路径深度决定静态字段是否使用摘要。 */
    void assetDefinitionDefaults(MigrationRows.Source source,JsonNode original,ObjectNode copy,JsonNode target,String path,int depth,boolean mcpTools) throws Exception {
        for(String field:List.of("category","emoji","versionNotes","description"))missingDefault(source,copy,target,field,node(""),path+"/"+segment(field,depth),"ACCEPTED_ASSET_EMPTY_DEFAULT");
        missingDefault(source,copy,target,"tags",json.createArrayNode(),path+"/"+segment("tags",depth),"ACCEPTED_ASSET_EMPTY_TAGS");
        missingDefault(source,copy,target,"bindingVersions",json.createObjectNode(),path+"/"+segment("bindingVersions",depth),"ACCEPTED_ASSET_EMPTY_BINDING_VERSIONS");
        if(!copy.has("explicitBindings")&&target.has("explicitBindings")){JsonNode expected=legacyExplicit(original);if(expected!=null)missingDefault(source,copy,target,"explicitBindings",expected,path+"/"+segment("explicitBindings",depth),"ACCEPTED_ASSET_LEGACY_EXPLICIT_BINDINGS");}
        if(mcpTools&&original.path("type").asText().equals("MCP")&&copy.path("config").isObject()&&target.path("config").isObject())missingDefault(source,(ObjectNode)copy.get("config"),target.get("config"),"tools",json.createArrayNode(),path+"/"+segment("config",depth)+"/"+segment("tools",depth+1),"ACCEPTED_ASSET_EMPTY_MCP_TOOLS");
    }
    /** 仅整合资产规则中已批准的recommended项；ownerOrgId仍严格区分缺失、空串及null。 */
    void assetDefaults(MigrationRows.Source source,JsonNode original,ObjectNode copy,JsonNode target) throws Exception {
        if(Set.of("resource","resource-version").contains(source.kind))assetDefinitionDefaults(source,original,copy,target,"/data",0,source.kind.equals("resource"));
        if(source.kind.equals("skill-version"))missingDefault(source,copy,target,"relativeRoot",node(source.id),"/data/relativeRoot","ACCEPTED_SKILL_RELATIVE_ROOT_ID");
    }
    /** 只处理三种运行记录resources中源、目标同键快照；不遍历其他任意JSON对象。 */
    void runtimeSnapshotDefaults(MigrationRows.Source source,JsonNode original,ObjectNode copy,JsonNode target) throws Exception {
        if(!Set.of("runtime-run","runtime-schedule","runtime-schedule-trigger").contains(source.kind)||!original.path("resources").isObject()||!target.path("resources").isObject())return;
        var entries=original.get("resources").fields();while(entries.hasNext()){
            var entry=entries.next();JsonNode actual=target.get("resources").get(entry.getKey());
            if(entry.getValue().isObject()&&actual!=null&&actual.isObject())assetDefinitionDefaults(source,entry.getValue(),(ObjectNode)copy.get("resources").get(entry.getKey()),actual,"/data/resources/"+segment(entry.getKey(),1),2,true);
        }
    }
    /** Runtime r4额外条件只读取旧源信封与正文，不因目标推导值而放宽准入。 */
    void runtimeGuardedDefaults(MigrationRows.Source source,JsonNode original,ObjectNode copy,JsonNode target) throws Exception {
        if(source.kind.equals("runtime-event")&&original.path("eventId").isTextual()&&Objects.equals(source.id,original.get("eventId").asText()))
            missingDefault(source,copy,target,"id",node(source.id),"/data/id","ACCEPTED_RUNTIME_EVENT_ENVELOPE_ALIAS");
        if(Objects.equals("VALID",source.statusCd)&&Set.of("runtime-agent-state","runtime-native-file").contains(source.kind)){
            missingDefault(source,copy,target,"deleted",node(false),"/data/deleted","ACCEPTED_RUNTIME_NATIVE_ACTIVE_DEFAULT");
            if(source.kind.equals("runtime-agent-state")&&node(true).equals(original.get("deleted"))&&!original.has("json")&&!original.has("items"))
                missingDefault(source,copy,target,"list",node(false),"/data/list","ACCEPTED_RUNTIME_NATIVE_DELETED_LIST_DEFAULT");
        }
    }
    /** 连接配置只接受源缺键且目标精确为空串；已有值、显式null及未知键继续比较。 */
    void memoryConfigDefaults(MigrationRows.Source source,JsonNode original,JsonNode copy,JsonNode target,String path) throws Exception {
        if(original.isObject()&&copy.isObject()&&target.isObject())for(String field:List.of("qdrantUrl","qdrantCredentialRef"))missingDefault(source,(ObjectNode)copy,target,field,node(""),path+"/keySha256:"+textHash(field),"ACCEPTED_MEMORY_EMPTY_CONFIG_DEFAULT");
    }
    /** 顶层镜像必须完整等于同一源任务details配置，仅可补两个精确空串。 */
    JsonNode frozenMemoryConfig(JsonNode original,JsonNode target) {
        if(!original.isObject()||!target.isObject())return null;
        ObjectNode expected=original.deepCopy();for(String field:List.of("qdrantUrl","qdrantCredentialRef"))if(!expected.has(field)&&node("").equals(target.get(field)))expected.set(field,node(""));
        return expected.equals(target)?expected:null;
    }
    /** 按源任务原有优先级选择冻结token；空值不使用当前memory或新目标补齐。 */
    JsonNode frozenMemoryToken(JsonNode original,JsonNode details) {
        JsonNode[] candidates={original.get("contentUpdatedAt"),details.get("contentRevisionToken"),details.get("contentUpdatedAt")};
        for(JsonNode candidate:candidates)if(candidate!=null&&!candidate.isNull())return candidate.isTextual()&&!candidate.asText().isBlank()?candidate:null;
        return null;
    }
    /** 仅冻结模型数值镜像沿用主比较器的十进制精确等价，避免IntNode/LongNode误判。 */
    void frozenMemoryModelDefault(MigrationRows.Source source,ObjectNode details,JsonNode target,String field,JsonNode expected) throws Exception {
        JsonNode actual=target.get(field);
        if(Set.of("indexModelVersion","indexDimensions").contains(field)&&expected.isNumber()&&actual!=null&&actual.isNumber()){
            if(expected.decimalValue().compareTo(actual.decimalValue())!=0)return;
            expected=actual;
        }
        missingDefault(source,details,target,field,expected,"/data/details/keySha256:"+textHash(field),"ACCEPTED_MEMORY_JOB_FROZEN_MODEL");
    }
    /** 精确复现获批记忆缺省；所有预期值都来自同一旧源记录，不读取当前memory。 */
    void memoryDefaults(MigrationRows.Source source,JsonNode original,ObjectNode copy,JsonNode target) throws Exception {
        if(source.kind.equals("memory")){
            JsonNode updated=original.get("updatedAt");if(updated!=null&&updated.isTextual()&&!updated.asText().isBlank())for(String field:List.of("contentRevisionToken","contentUpdatedAt"))missingDefault(source,copy,target,field,updated,"/data/"+field,"ACCEPTED_MEMORY_SOURCE_UPDATED_AT");
            return;
        }
        if(!source.kind.equals("memory-vector-job"))return;
        missingDefault(source,copy,target,"errorCode",node(""),"/data/errorCode","ACCEPTED_MEMORY_JOB_EMPTY_ERROR_CODE");
        JsonNode details=original.path("details"),targetDetails=target.path("details");
        memoryConfigDefaults(source,original.path("config"),copy.path("config"),target.path("config"),"/data/config");
        memoryConfigDefaults(source,details.path("config"),copy.path("details").path("config"),targetDetails.path("config"),"/data/details/keySha256:"+textHash("config"));
        if(details.isObject()&&details.has("collection"))missingDefault(source,copy,target,"collection",details.get("collection"),"/data/collection","ACCEPTED_MEMORY_JOB_FROZEN_COLLECTION");
        if(!copy.has("config")){JsonNode expected=frozenMemoryConfig(details.path("config"),target.path("config"));if(expected!=null)missingDefault(source,copy,target,"config",expected,"/data/config","ACCEPTED_MEMORY_JOB_FROZEN_CONFIG");}
        if(details.isObject()&&targetDetails.isObject())for(String field:List.of("indexModelId","indexModelVersion","indexDimensions"))if(original.has(field))frozenMemoryModelDefault(source,(ObjectNode)copy.get("details"),targetDetails,field,original.get(field));
        JsonNode token=frozenMemoryToken(original,details);if(token!=null)missingDefault(source,copy,target,"contentRevisionToken",token,"/data/contentRevisionToken","ACCEPTED_MEMORY_JOB_FROZEN_TOKEN");
    }
    /** 归档内部元数据只接受旧清单的精确新增，路径摘要及原字段始终严格比较。 */
    void archiveDefaults(MigrationRows.Source source,JsonNode original,ObjectNode copy,JsonNode target) throws Exception {
        if(!source.kind.equals("retention-archive")||!node("ARCHIVED").equals(original.get("status"))||!original.has("path")||!original.has("sha256")
                ||!Objects.equals(original.get("path"),target.get("path"))||!Objects.equals(original.get("sha256"),target.get("sha256")))return;
        missingDefault(source,copy,target,"sourceFormat",node("LEGACY_RECORD_V1"),"/data/sourceFormat","ACCEPTED_ARCHIVE_LEGACY_SOURCE_FORMAT");
        if(!node("ARCHIVED").equals(target.get("status"))||!original.path("sourceKind").isTextual()||!original.path("sourceId").isTextual()||!original.path("sourceVersion").isNumber())return;
        SourceReference reference=archiveSourceReferences.get(key(original.get("sourceKind").asText(),original.get("sourceId").asText()));
        if(reference!=null&&Objects.equals("VALID",reference.statusCd())&&original.get("sourceVersion").decimalValue().compareTo(java.math.BigDecimal.valueOf(reference.version()))==0)
            missingDefault(source,copy,target,"originalDataRetained",node(true),"/data/originalDataRetained","ACCEPTED_ARCHIVE_ORIGINAL_SOURCE_RETAINED");
    }
    /** grant仅在原USER主体、动作、资源及信封语义完全一致时允许四个精确缺省。 */
    boolean userGrantUnchanged(MigrationRows.Source source,JsonNode payload,JsonNode target,DomainRow row,RecordDocument document) throws Exception {
        if(!source.kind.equals("resource-grant")||!payload.path("subjectType").isTextual()||!payload.path("subjectType").asText().equals("USER"))return false;
        for(String field:List.of("subjectType","subjectId","resourceId","actions"))if(!Objects.equals(payload.get(field),target.get(field)))return false;
        return Objects.equals(source.ownerId,document.ownerId())&&Objects.equals(source.resourceId,document.resourceId())
            &&Objects.equals(source.ownerId,row.getClass().getField("grantedBy").get(row))&&Objects.equals(source.resourceId,row.getClass().getField("resourceId").get(row))
            &&Objects.equals("USER",row.getClass().getField("subjectType").get(row))&&payload.path("subjectId").isTextual()
            &&Objects.equals(payload.path("subjectId").asText(),row.getClass().getField("subjectUserId").get(row));
    }
    /** 仅在比较副本补齐已核实的新增字段；显式null、原值和未知字段始终进入递归比较。 */
    JsonNode normalizedData(MigrationRows.Source source,JsonNode payload,Projection projection) throws Exception {
        ObjectNode copy=(ObjectNode)payload.deepCopy();JsonNode target=node(projection.document().data());
        assetDefaults(source,payload,copy,target);
        runtimeSnapshotDefaults(source,payload,copy,target);
        runtimeGuardedDefaults(source,payload,copy,target);
        memoryDefaults(source,payload,copy,target);
        archiveDefaults(source,payload,copy,target);
        for(var rule:runtimeDefaults.getOrDefault(source.kind,Map.of()).entrySet())missingDefault(source,copy,target,rule.getKey(),rule.getValue(),"/data/"+rule.getKey(),"ACCEPTED_RUNTIME_EXACT_DEFAULT");
        if(source.kind.equals("file"))fileDefaults(source,copy,target,"/data");
        if(source.kind.equals("file-write-job")){
            if(copy.path("file").isObject()&&target.path("file").isObject())fileDefaults(source,(ObjectNode)copy.get("file"),target.get("file"),"/data/file");
            missingDefault(source,copy,target,"errorCode",node(""),"/data/errorCode","ACCEPTED_FILE_JOB_EMPTY_ERROR_CODE");
        }
        if(userGrantUnchanged(source,payload,target,projection.row(),projection.document())){
            missingDefault(source,copy,target,"id",node(source.id),"/data/id","ACCEPTED_USER_GRANT_DERIVED_ID");
            if(source.ownerId!=null)missingDefault(source,copy,target,"grantedBy",node(source.ownerId),"/data/grantedBy","ACCEPTED_USER_GRANT_DERIVED_OWNER");
            if(Objects.equals("SELF",projection.row().getClass().getField("orgScope").get(projection.row())))missingDefault(source,copy,target,"orgScope",node("SELF"),"/data/orgScope","ACCEPTED_USER_GRANT_SELF_DEFAULT");
            if(projection.row().getClass().getField("grantedAt").get(projection.row())==null)missingDefault(source,copy,target,"createdAt",node(""),"/data/createdAt","ACCEPTED_USER_GRANT_EMPTY_CREATED_AT");
        }
        return copy;
    }
    void diff(String kind,String id,String path,JsonNode expected,JsonNode actual,int depth) throws Exception {
        if(expected==null||actual==null){if(expected!=actual)issue(kind,id,path,expected==null?"ADDED_FIELD":"MISSING_FIELD",expected,actual);return;}
        if(expected.isNumber()&&actual.isNumber()){if(expected.decimalValue().compareTo(actual.decimalValue())!=0)issue(kind,id,path,"NUMBER_CHANGED",expected,actual);return;}
        if(expected.getNodeType()!=actual.getNodeType()){issue(kind,id,path,"TYPE_CHANGED",expected,actual);return;}
        if(expected.isObject()){TreeSet<String> keys=new TreeSet<>();expected.fieldNames().forEachRemaining(keys::add);actual.fieldNames().forEachRemaining(keys::add);for(String k:keys)diff(kind,id,path+"/"+segment(k,depth),expected.get(k),actual.get(k),depth+1);return;}
        if(expected.isArray()){int n=Math.max(expected.size(),actual.size());for(int i=0;i<n;i++)diff(kind,id,path+"/"+i,i<expected.size()?expected.get(i):null,i<actual.size()?actual.get(i):null,depth+1);return;}
        if(!expected.equals(actual))issue(kind,id,path,"VALUE_CHANGED",expected,actual);
    }
    void bump(String kind,String field) { counts.computeIfAbsent(kind,k->new LinkedHashMap<>()).merge(field,1L,Long::sum); }
    /** 离线边界样例只创建内存行，不访问Mapper或数据库。 */
    MigrationRows.Source example(String kind) {var s=new MigrationRows.Source();s.kind=kind;s.id="synthetic";s.ownerId="actor";s.resourceId="res";return s;}
    /** 只供边界验证从实际目标键反解摘要路径，覆盖资源ID中的JSON Pointer转义字符。 */
    String normalizationPointer(JsonNode target,String path) throws Exception {
        JsonNode current=target;StringBuilder pointer=new StringBuilder();
        for(String encoded:path.substring("/data/".length()).split("/")){
            String key=encoded;
            if(encoded.startsWith("keySha256:")){key=null;var names=current.fieldNames();while(names.hasNext()){String candidate=names.next();if(encoded.equals("keySha256:"+textHash(candidate))){key=candidate;break;}}if(key==null)throw new IllegalStateException("NORMALIZATION_PATH_HASH");}
            pointer.append('/').append(key.replace("~","~0").replace("/","~1"));current=current.get(key);if(current==null)throw new IllegalStateException("NORMALIZATION_PATH_MISSING");
        }
        return pointer.toString();
    }
    void normalizationCase(MigrationRows.Source source,JsonNode payload,JsonNode target,DomainRow row,String... expectedPaths) throws Exception {
        String original=json.writeValueAsString(payload);StringWriter evidence=new StringWriter();normalizations=new BufferedWriter(evidence);
        var projection=new Projection(new RecordDocument(source.kind,source.id,source.ownerId,source.resourceId,json.convertValue(target,Map.class),1,"2000-01-01T00:00:00Z","2000-01-01T00:00:00Z"),row);
        // 摘要断言针对实际领域投影；Jackson转Map再转树时可能规范BigDecimal尾零。
        JsonNode projectedTarget=node(projection.document().data());
        JsonNode normalized=normalizedData(source,payload,projection);normalizations.flush();normalizations=null;
        List<String> paths=new ArrayList<>();
        for(String line:evidence.toString().lines().toList()){
            JsonNode record=json.readTree(line);Set<String> fields=new HashSet<>();record.fieldNames().forEachRemaining(fields::add);
            if(!fields.equals(Set.of("kind","id","path","category","sourceHash","targetHash")))throw new IllegalStateException("NORMALIZATION_OUTPUT_FIELDS");
            String path=record.path("path").asText(),relative=normalizationPointer(projectedTarget,path);paths.add(path);
            if(!record.path("sourceHash").asText().equals(nodeHash(null))||!record.path("targetHash").asText().equals(nodeHash(projectedTarget.at(relative))))throw new IllegalStateException("NORMALIZATION_HASHES");
            int slash=relative.lastIndexOf('/');((ObjectNode)normalized.at(relative.substring(0,slash))).remove(relative.substring(slash+1));
        }
        if(!new HashSet<>(paths).equals(Set.of(expectedPaths))||paths.size()!=expectedPaths.length||!normalized.equals(payload)||!original.equals(json.writeValueAsString(payload)))throw new IllegalStateException("NORMALIZATION_BOUNDARY");
    }
    /** 覆盖缺字段、显式null、错误类型、错误值、嵌套位置及授权事实变化。 */
    int normalizationChecks() throws Exception {
        int checks=0;DomainRow row=new DomainRow();
        for(var kind:runtimeDefaults.entrySet())for(var rule:kind.getValue().entrySet()){
            String field=rule.getKey(),path="/data/"+field;ObjectNode empty=json.createObjectNode(),exact=json.createObjectNode();exact.set(field,rule.getValue());
            normalizationCase(example(kind.getKey()),empty,exact,row,path);checks++;
            ObjectNode explicitNull=json.createObjectNode();explicitNull.putNull(field);normalizationCase(example(kind.getKey()),explicitNull,exact,row);checks++;
            ObjectNode explicitValue=json.createObjectNode();explicitValue.put(field,"original");normalizationCase(example(kind.getKey()),explicitValue,exact,row);checks++;
            ObjectNode wrong=json.createObjectNode();wrong.put(field,0);normalizationCase(example(kind.getKey()),empty,wrong,row);checks++;
            normalizationCase(example("runtime-event"),empty,exact,row);checks++;
            ObjectNode nested=json.createObjectNode();nested.putArray("resources").add(exact);normalizationCase(example(kind.getKey()),empty,nested,row);checks++;
        }
        ObjectNode file=json.createObjectNode();file.put("id","original-file");ObjectNode storage=json.createObjectNode();storage.put("backend","local");storage.put("endpoint","");storage.put("region","");storage.put("bucket","");storage.put("key","original-file");storage.put("pathStyle",false);storage.put("accessKeyCredentialRef","");storage.put("secretKeyCredentialRef","");ObjectNode stored=file.deepCopy();stored.set("storage",storage);
        normalizationCase(example("file"),file,stored,row,"/data/storage");checks++;
        ObjectNode job=json.createObjectNode();job.set("file",file);ObjectNode storedJob=json.createObjectNode();storedJob.set("file",stored);storedJob.put("errorCode","");normalizationCase(example("file-write-job"),job,storedJob,row,"/data/file/storage","/data/errorCode");checks++;
        for(JsonNode explicit:List.of(NullNode.instance,json.createObjectNode(),storage)){
            ObjectNode source=file.deepCopy();source.set("storage",explicit);normalizationCase(example("file"),source,stored,row);checks++;
        }
        for(String changed:List.of("key","backend","secretKeyCredentialRef","unknown")){
            ObjectNode wrongStorage=storage.deepCopy();wrongStorage.put(changed,"changed");ObjectNode target=file.deepCopy();target.set("storage",wrongStorage);normalizationCase(example("file"),file,target,row);checks++;
        }
        ObjectNode wrongBoolean=storage.deepCopy();wrongBoolean.put("pathStyle",0);ObjectNode wrongFile=file.deepCopy();wrongFile.set("storage",wrongBoolean);normalizationCase(example("file"),file,wrongFile,row);checks++;
        for(JsonNode changed:List.of(NullNode.instance,node("FAILED"),node(" "),node(0))){ObjectNode target=job.deepCopy();target.set("errorCode",changed);normalizationCase(example("file-write-job"),job,target,row);checks++;}
        ObjectNode nullError=job.deepCopy();nullError.putNull("errorCode");ObjectNode emptyError=job.deepCopy();emptyError.put("errorCode","");normalizationCase(example("file-write-job"),nullError,emptyError,row);checks++;
        normalizationCase(example("file"),json.createObjectNode(),stored,row);checks++;
        DomainRow grant=(DomainRow)Class.forName("com.shenzhenenergy.newplatform.persistence.access.ResourceGrantRow").getConstructor().newInstance();
        for(var value:Map.of("resourceId","res","subjectType","USER","subjectUserId","subject","orgScope","SELF","grantedBy","actor").entrySet())grant.getClass().getField(value.getKey()).set(grant,value.getValue());
        ObjectNode sourceGrant=json.createObjectNode();sourceGrant.put("subjectType","USER");sourceGrant.put("subjectId","subject");sourceGrant.put("resourceId","res");sourceGrant.putArray("actions").add("USE");
        ObjectNode targetGrant=sourceGrant.deepCopy();targetGrant.put("id","synthetic");targetGrant.put("grantedBy","actor");targetGrant.put("orgScope","SELF");targetGrant.put("createdAt","");
        String[] grantFields={"id","grantedBy","orgScope","createdAt"};String[] grantPaths={"/data/id","/data/grantedBy","/data/orgScope","/data/createdAt"};
        normalizationCase(example("resource-grant"),sourceGrant,targetGrant,grant,grantPaths);checks++;
        for(int i=0;i<grantFields.length;i++){
            ObjectNode explicit=sourceGrant.deepCopy();explicit.putNull(grantFields[i]);List<String> remaining=new ArrayList<>(List.of(grantPaths));remaining.remove(i);normalizationCase(example("resource-grant"),explicit,targetGrant,grant,remaining.toArray(String[]::new));checks++;
            ObjectNode wrong=targetGrant.deepCopy();wrong.put(grantFields[i],"wrong");normalizationCase(example("resource-grant"),sourceGrant,wrong,grant,remaining.toArray(String[]::new));checks++;
        }
        for(String field:List.of("subjectId","resourceId")){ObjectNode changed=targetGrant.deepCopy();changed.put(field,"changed");normalizationCase(example("resource-grant"),sourceGrant,changed,grant);checks++;}
        ObjectNode changedActions=targetGrant.deepCopy();changedActions.putArray("actions").add("MANAGE");normalizationCase(example("resource-grant"),sourceGrant,changedActions,grant);checks++;
        ObjectNode orgSource=sourceGrant.deepCopy();orgSource.put("subjectType","ORG");normalizationCase(example("resource-grant"),orgSource,targetGrant,grant);checks++;
        grant.getClass().getField("grantedAt").set(grant,java.sql.Timestamp.from(Instant.parse("2000-01-01T00:00:00Z")));normalizationCase(example("resource-grant"),sourceGrant,targetGrant,grant,"/data/id","/data/grantedBy","/data/orgScope");checks++;
        grant.getClass().getField("grantedAt").set(grant,null);grant.getClass().getField("grantedBy").set(grant,"other");normalizationCase(example("resource-grant"),sourceGrant,targetGrant,grant);checks++;
        for(String kind:List.of("resource","resource-version"))for(String field:List.of("category","emoji","versionNotes","description","tags","bindingVersions")){
            ObjectNode source=json.createObjectNode(),target=json.createObjectNode();target.set(field,field.equals("tags")?json.createArrayNode():field.equals("bindingVersions")?json.createObjectNode():node(""));
            normalizationCase(example(kind),source,target,row,"/data/"+field);checks++;
            ObjectNode explicit=source.deepCopy();explicit.putNull(field);normalizationCase(example(kind),explicit,target,row);checks++;
            ObjectNode wrong=target.deepCopy();wrong.put(field,"wrong");normalizationCase(example(kind),source,wrong,row);checks++;
        }
        ObjectNode agent=json.createObjectNode();agent.put("type","AGENT");agent.putObject("config").put("modelId","model");agent.putArray("bindings").add("model").add("manual").add("manual");ObjectNode agentTarget=agent.deepCopy();agentTarget.putArray("explicitBindings").add("manual");normalizationCase(example("resource"),agent,agentTarget,row,"/data/explicitBindings");checks++;
        ObjectNode wrongExplicit=agent.deepCopy();wrongExplicit.putArray("explicitBindings").add("model").add("manual");normalizationCase(example("resource"),agent,wrongExplicit,row);checks++;
        ObjectNode explicitNull=agent.deepCopy();explicitNull.putNull("explicitBindings");normalizationCase(example("resource"),explicitNull,agentTarget,row);checks++;
        ObjectNode mcp=json.createObjectNode();mcp.put("type","MCP");mcp.putObject("config").put("transport","STDIO").put("scriptVersionId","package");mcp.putArray("bindings").add("script-resource").add("manual");ObjectNode mcpTarget=mcp.deepCopy();mcpTarget.putArray("explicitBindings").add("manual");
        normalizationCase(example("resource"),mcp,mcpTarget,row);checks++;
        sourceScriptResources.put("package","script-resource");normalizationCase(example("resource"),mcp,mcpTarget,row,"/data/explicitBindings");checks++;sourceScriptResources.clear();
        ObjectNode tools=json.createObjectNode();tools.put("type","MCP");tools.putObject("config");ObjectNode toolsTarget=tools.deepCopy();((ObjectNode)toolsTarget.get("config")).putArray("tools");normalizationCase(example("resource"),tools,toolsTarget,row,"/data/config/keySha256:"+textHash("tools"));checks++;
        normalizationCase(example("resource-version"),tools,toolsTarget,row);checks++;
        ObjectNode nullTools=tools.deepCopy();((ObjectNode)nullTools.get("config")).putNull("tools");normalizationCase(example("resource"),nullTools,toolsTarget,row);checks++;
        ObjectNode root=json.createObjectNode();root.put("relativeRoot","synthetic");normalizationCase(example("skill-version"),json.createObjectNode(),root,row,"/data/relativeRoot");checks++;
        root.put("relativeRoot","other");normalizationCase(example("skill-version"),json.createObjectNode(),root,row);checks++;
        ObjectNode org=json.createObjectNode();org.put("ownerOrgId","");normalizationCase(example("resource"),json.createObjectNode(),org,row);checks++;
        int memoryChecks=memoryNormalizationChecks(),snapshotChecks=runtimeSnapshotChecks(),archiveChecks=archiveNormalizationChecks(),runtimeGuardChecks=runtimeGuardedChecks();summary.put("memoryNormalizationAssertions",memoryChecks);summary.put("runtimeSnapshotAssertions",snapshotChecks);summary.put("archiveNormalizationAssertions",archiveChecks);summary.put("runtimeGuardAssertions",runtimeGuardChecks);
        return checks+memoryChecks+snapshotChecks+archiveChecks+runtimeGuardChecks;
    }
    /** 覆盖事件别名、原生VALID墓碑标记和deleted/list规则中的每一个源前置条件。 */
    int runtimeGuardedChecks() throws Exception {
        int checks=0;DomainRow row=new DomainRow();ObjectNode event=json.createObjectNode();event.put("eventId","synthetic");ObjectNode eventTarget=event.deepCopy();eventTarget.put("id","synthetic");
        normalizationCase(example("runtime-event"),event,eventTarget,row,"/data/id");checks++;
        for(JsonNode invalid:List.of(NullNode.instance,node("other"),node(1))){ObjectNode source=event.deepCopy();source.set("eventId",invalid);normalizationCase(example("runtime-event"),source,eventTarget,row);checks++;}
        normalizationCase(example("runtime-event"),json.createObjectNode(),eventTarget,row);checks++;
        for(JsonNode value:List.of(NullNode.instance,node("prior"),node("synthetic"))){ObjectNode source=event.deepCopy();source.set("id",value);normalizationCase(example("runtime-event"),source,eventTarget,row);checks++;}
        for(JsonNode value:List.of(NullNode.instance,node("other"),node(1))){ObjectNode target=event.deepCopy();target.set("id",value);normalizationCase(example("runtime-event"),event,target,row);checks++;}
        normalizationCase(example("runtime-message"),event,eventTarget,row);checks++;
        ObjectNode nestedEvent=event.deepCopy();nestedEvent.putObject("details");ObjectNode nestedTarget=nestedEvent.deepCopy();((ObjectNode)nestedTarget.get("details")).put("id","synthetic");normalizationCase(example("runtime-event"),nestedEvent,nestedTarget,row);checks++;
        for(String kind:List.of("runtime-agent-state","runtime-native-file")){
            var sourceRow=example(kind);sourceRow.statusCd="VALID";ObjectNode empty=json.createObjectNode(),active=json.createObjectNode();active.put("deleted",false);normalizationCase(sourceRow,empty,active,row,"/data/deleted");checks++;
            sourceRow.statusCd="DELETED";normalizationCase(sourceRow,empty,active,row);checks++;sourceRow.statusCd=null;normalizationCase(sourceRow,empty,active,row);checks++;sourceRow.statusCd="VALID";
            for(JsonNode value:List.of(NullNode.instance,node(false),node(true),node(0))){ObjectNode explicit=json.createObjectNode();explicit.set("deleted",value);normalizationCase(sourceRow,explicit,active,row);checks++;}
            for(JsonNode value:List.of(NullNode.instance,node(true),node(0),node("false"))){ObjectNode target=json.createObjectNode();target.set("deleted",value);normalizationCase(sourceRow,empty,target,row);checks++;}
            ObjectNode source=json.createObjectNode();source.putObject("details");ObjectNode target=source.deepCopy();((ObjectNode)target.get("details")).put("deleted",false);normalizationCase(sourceRow,source,target,row);checks++;
        }
        var nativeRow=example("runtime-agent-state");nativeRow.statusCd="VALID";ObjectNode deleted=json.createObjectNode();deleted.put("deleted",true);ObjectNode listed=deleted.deepCopy();listed.put("list",false);normalizationCase(nativeRow,deleted,listed,row,"/data/list");checks++;
        nativeRow.statusCd="DELETED";normalizationCase(nativeRow,deleted,listed,row);checks++;nativeRow.statusCd="VALID";
        for(JsonNode value:List.of(NullNode.instance,node(false),node(1),node("true"))){ObjectNode source=deleted.deepCopy();source.set("deleted",value);normalizationCase(nativeRow,source,listed,row);checks++;}
        ObjectNode noDeleted=json.createObjectNode();ObjectNode onlyList=json.createObjectNode();onlyList.put("list",false);normalizationCase(nativeRow,noDeleted,onlyList,row);checks++;
        for(String field:List.of("json","items"))for(JsonNode value:List.of(NullNode.instance,json.createObjectNode(),json.createArrayNode())){ObjectNode source=deleted.deepCopy();source.set(field,value);normalizationCase(nativeRow,source,listed,row);checks++;}
        for(JsonNode value:List.of(NullNode.instance,node(false),node(true))){ObjectNode source=deleted.deepCopy();source.set("list",value);normalizationCase(nativeRow,source,listed,row);checks++;}
        for(JsonNode value:List.of(NullNode.instance,node(true),node(0),node("false"))){ObjectNode target=deleted.deepCopy();target.set("list",value);normalizationCase(nativeRow,deleted,target,row);checks++;}
        var otherNative=example("runtime-native-file");otherNative.statusCd="VALID";normalizationCase(otherNative,deleted,listed,row);checks++;
        // 缺失与原值变化始终由严格比较器报告，不能由新增字段规则消除。
        long before=differenceCount;diff("runtime-schedule","boundary","/data",json.readTree("{\"parameters\":{}}"),json.createObjectNode(),0);if(differenceCount!=before+1)throw new IllegalStateException("RUNTIME_MISSING_FIELD_MUST_DIFFER");checks++;
        return checks;
    }
    /** 归档边界核对旧源Mapper引用、精确新增及所有限定条件；审计正文从不获得缺省白名单。 */
    int archiveNormalizationChecks() throws Exception {
        int checks=0;DomainRow row=new DomainRow();ObjectNode source=json.createObjectNode();source.put("sourceKind","runtime-audit");source.put("sourceId","old-source");source.put("sourceVersion",3);source.put("status","ARCHIVED");source.put("path","old/archive");source.put("sha256","frozen-sha256");
        var archive=example("retention-archive");archive.payload=json.writeValueAsString(source);var referenced=example("runtime-audit");referenced.id="old-source";referenced.version=3;referenced.statusCd="VALID";List<String> mapperCalls=new ArrayList<>();
        LegacySourceMapper mapper=(LegacySourceMapper)java.lang.reflect.Proxy.newProxyInstance(LegacySourceMapper.class.getClassLoader(),new Class<?>[]{LegacySourceMapper.class},(proxy,method,args)->{
            if(!method.getName().equals("page")||!Objects.equals(args[0],"offline_old_source"))throw new IllegalStateException("ARCHIVE_REFERENCE_MAPPER_BOUNDARY");mapperCalls.add((String)args[1]);
            if(!Objects.equals(args[2],""))return List.of();return switch((String)args[1]){case "retention-archive"->List.of(archive);case "runtime-audit"->List.of(referenced);default->throw new IllegalStateException("ARCHIVE_REFERENCE_KIND");};
        });
        loadArchiveSourceReferences(mapper,"offline_old_source");
        if(!mapperCalls.equals(List.of("retention-archive","retention-archive","runtime-audit","runtime-audit"))||archiveSources.size()!=1||!archiveSourceReferences.get(key("runtime-audit","old-source")).equals(new SourceReference("VALID",3)))throw new IllegalStateException("ARCHIVE_REFERENCE_SOURCE_ONLY");checks++;
        archiveSources.clear();summary.remove("archiveSourceReferencePolicy");summary.remove("archiveSourceReferencesFound");
        ObjectNode target=source.deepCopy();target.put("sourceFormat","LEGACY_RECORD_V1");target.put("originalDataRetained",true);
        normalizationCase(archive,source,target,row,"/data/sourceFormat","/data/originalDataRetained");checks++;
        for(String field:List.of("sourceFormat","originalDataRetained")){
            ObjectNode only=source.deepCopy();only.set(field,target.get(field));normalizationCase(archive,source,only,row,"/data/"+field);checks++;
            for(JsonNode explicit:List.of(NullNode.instance,node(false),node("explicit"))){ObjectNode prior=source.deepCopy();prior.set(field,explicit);normalizationCase(archive,prior,only,row);checks++;}
            List<JsonNode> wrong=field.equals("sourceFormat")?List.of(NullNode.instance,node("DOMAIN_DOCUMENT_V2"),node(true)):List.of(NullNode.instance,node(false),node(1));
            for(JsonNode value:wrong){ObjectNode changed=source.deepCopy();changed.set(field,value);normalizationCase(archive,source,changed,row);checks++;}
        }
        for(String field:List.of("path","sha256")){
            ObjectNode changed=target.deepCopy();changed.put(field,"changed");normalizationCase(archive,source,changed,row);checks++;
            ObjectNode absent=source.deepCopy();absent.remove(field);ObjectNode absentTarget=target.deepCopy();absentTarget.remove(field);normalizationCase(archive,absent,absentTarget,row);checks++;
        }
        for(JsonNode state:List.of(NullNode.instance,node("PENDING"),node(""))){ObjectNode prior=source.deepCopy();prior.set("status",state);normalizationCase(archive,prior,target,row);checks++;}
        ObjectNode otherStatus=target.deepCopy();otherStatus.put("status","PENDING");normalizationCase(archive,source,otherStatus,row,"/data/sourceFormat");checks++;
        for(SourceReference reference:List.of(new SourceReference("DELETED",3),new SourceReference("VALID",4),new SourceReference("VALID",2))){archiveSourceReferences.put(key("runtime-audit","old-source"),reference);normalizationCase(archive,source,target,row,"/data/sourceFormat");checks++;}
        archiveSourceReferences.clear();normalizationCase(archive,source,target,row,"/data/sourceFormat");checks++;
        archiveSourceReferences.put(key("runtime-audit","old-source"),new SourceReference("VALID",3));
        for(String field:List.of("sourceKind","sourceId","sourceVersion")){
            ObjectNode changed=source.deepCopy();changed.putNull(field);ObjectNode changedTarget=changed.deepCopy();changedTarget.put("originalDataRetained",true);normalizationCase(archive,changed,changedTarget,row);checks++;
        }
        ObjectNode fractional=source.deepCopy();fractional.set("sourceVersion",DecimalNode.valueOf(new java.math.BigDecimal("3.000000000000001")));normalizationCase(archive,fractional,target,row,"/data/sourceFormat");checks++;
        ObjectNode nested=source.deepCopy();nested.putObject("details");ObjectNode nestedTarget=nested.deepCopy();((ObjectNode)nestedTarget.get("details")).put("sourceFormat","LEGACY_RECORD_V1").put("originalDataRetained",true);normalizationCase(archive,nested,nestedTarget,row);checks++;
        for(String kind:List.of("runtime-audit","operations-audit-head","retention-policy","memory")){normalizationCase(example(kind),source,target,row);checks++;}
        archiveSourceReferences.clear();return checks;
    }
    /** 运行快照边界只验证源map同键资源，不让相似任意JSON或ownerOrg差异获得豁免。 */
    int runtimeSnapshotChecks() throws Exception {
        int checks=0;DomainRow row=new DomainRow();String id="source/resource~id",prefix="/data/resources/keySha256:"+textHash(id);
        for(String kind:List.of("runtime-run","runtime-schedule","runtime-schedule-trigger")){
            for(String field:List.of("category","emoji","versionNotes","description","tags","bindingVersions")){
                ObjectNode source=json.createObjectNode();source.putObject("resources").putObject(id);ObjectNode target=source.deepCopy();((ObjectNode)target.path("resources").get(id)).set(field,field.equals("tags")?json.createArrayNode():field.equals("bindingVersions")?json.createObjectNode():node(""));
                normalizationCase(example(kind),source,target,row,prefix+"/keySha256:"+textHash(field));checks++;
                ObjectNode explicit=source.deepCopy();((ObjectNode)explicit.path("resources").get(id)).putNull(field);normalizationCase(example(kind),explicit,target,row);checks++;
                ObjectNode wrong=source.deepCopy();((ObjectNode)wrong.path("resources").get(id)).put(field,"wrong");normalizationCase(example(kind),source,wrong,row);checks++;
            }
            ObjectNode source=json.createObjectNode();ObjectNode asset=source.putObject("resources").putObject(id);asset.put("type","AGENT");asset.putObject("config").put("modelId","model");asset.putArray("bindings").add("model").add("manual");ObjectNode target=source.deepCopy();((ObjectNode)target.path("resources").get(id)).putArray("explicitBindings").add("manual");
            normalizationCase(example(kind),source,target,row,prefix+"/keySha256:"+textHash("explicitBindings"));checks++;
            ((ObjectNode)target.path("resources").get(id)).putArray("explicitBindings").add("model");normalizationCase(example(kind),source,target,row);checks++;
            ObjectNode mcp=json.createObjectNode();ObjectNode mcpAsset=mcp.putObject("resources").putObject(id);mcpAsset.put("type","MCP");mcpAsset.putObject("config").put("transport","STDIO").put("scriptVersionId","old-package");mcpAsset.putArray("bindings").add("old-script-resource").add("manual");ObjectNode mcpTarget=mcp.deepCopy();((ObjectNode)mcpTarget.path("resources").get(id)).putArray("explicitBindings").add("manual");
            normalizationCase(example(kind),mcp,mcpTarget,row);checks++;
            sourceScriptResources.put("old-package","old-script-resource");normalizationCase(example(kind),mcp,mcpTarget,row,prefix+"/keySha256:"+textHash("explicitBindings"));checks++;sourceScriptResources.clear();
            ObjectNode toolTarget=mcp.deepCopy();((ObjectNode)toolTarget.path("resources").path(id).get("config")).putArray("tools");normalizationCase(example(kind),mcp,toolTarget,row,prefix+"/keySha256:"+textHash("config")+"/keySha256:"+textHash("tools"));checks++;
            ObjectNode org=source.deepCopy();((ObjectNode)org.path("resources").get(id)).put("ownerOrgId","");normalizationCase(example(kind),source,org,row);checks++;
            ObjectNode other=json.createObjectNode();other.putObject("resources").putObject("different-id").put("category","");normalizationCase(example(kind),source,other,row);checks++;
            ObjectNode arbitrary=json.createObjectNode();arbitrary.putObject("input").set("resources",source.get("resources"));ObjectNode arbitraryTarget=arbitrary.deepCopy();((ObjectNode)arbitraryTarget.path("input").path("resources").get(id)).put("category","");normalizationCase(example(kind),arbitrary,arbitraryTarget,row);checks++;
        }
        for(String kind:List.of("runtime-session","runtime-message","runtime-event","memory","resource")){ObjectNode source=json.createObjectNode();source.putObject("resources").putObject(id);ObjectNode target=source.deepCopy();((ObjectNode)target.path("resources").get(id)).put("category","");normalizationCase(example(kind),source,target,row);checks++;}
        ObjectNode absent=json.createObjectNode(),added=json.createObjectNode();added.putObject("resources").putObject(id).put("category","");normalizationCase(example("runtime-run"),absent,added,row);checks++;
        ObjectNode nullSnapshot=json.createObjectNode();nullSnapshot.putObject("resources").putNull(id);normalizationCase(example("runtime-run"),nullSnapshot,added,row);checks++;
        return checks;
    }
    /** 记忆边界覆盖原记录时间、冻结镜像、配置缺省及显式值冲突；不创建测试类。 */
    int memoryNormalizationChecks() throws Exception {
        int checks=0;DomainRow row=new DomainRow();String updated="2000-01-01T00:00:00.123456789Z";
        ObjectNode memory=json.createObjectNode();memory.put("updatedAt",updated);memory.putArray("tags").add("z").add("a").add("z");
        for(String field:List.of("contentRevisionToken","contentUpdatedAt")){
            ObjectNode target=memory.deepCopy();target.put(field,updated);normalizationCase(example("memory"),memory,target,row,"/data/"+field);checks++;
            for(JsonNode explicit:List.of(NullNode.instance,node("old"))){ObjectNode source=memory.deepCopy();source.set(field,explicit);normalizationCase(example("memory"),source,target,row);checks++;}
            for(JsonNode wrong:List.of(NullNode.instance,node("changed"),node(0))){ObjectNode changed=memory.deepCopy();changed.set(field,wrong);normalizationCase(example("memory"),memory,changed,row);checks++;}
            for(JsonNode invalid:List.of(NullNode.instance,node(""),node(" "),node(0))){ObjectNode source=memory.deepCopy();source.set("updatedAt",invalid);normalizationCase(example("memory"),source,target,row);checks++;}
        }
        ObjectNode delete=json.createObjectNode();delete.put("kind","MEMORY_DELETE");delete.putObject("details").put("collection","frozen").putObject("config");
        ObjectNode deleteTarget=delete.deepCopy();deleteTarget.put("collection","frozen");deleteTarget.putObject("config").put("qdrantUrl","").put("qdrantCredentialRef","");((ObjectNode)deleteTarget.path("details")).putObject("config").put("qdrantUrl","").put("qdrantCredentialRef","");deleteTarget.put("errorCode","");
        String configPath="/data/details/keySha256:"+textHash("config");
        normalizationCase(example("memory-vector-job"),delete,deleteTarget,row,"/data/errorCode","/data/collection","/data/config",configPath+"/keySha256:"+textHash("qdrantUrl"),configPath+"/keySha256:"+textHash("qdrantCredentialRef"));checks++;
        for(String field:List.of("qdrantUrl","qdrantCredentialRef")){
            ObjectNode source=json.createObjectNode();source.putObject("config");ObjectNode target=source.deepCopy();((ObjectNode)target.get("config")).put(field,"");
            normalizationCase(example("memory-vector-job"),source,target,row,"/data/config/keySha256:"+textHash(field));checks++;
            for(JsonNode invalid:List.of(NullNode.instance,node(" "),node(0))){ObjectNode changed=source.deepCopy();((ObjectNode)changed.get("config")).set(field,invalid);normalizationCase(example("memory-vector-job"),source,changed,row);checks++;}
            ObjectNode explicit=source.deepCopy();((ObjectNode)explicit.get("config")).putNull(field);normalizationCase(example("memory-vector-job"),explicit,target,row);checks++;
        }
        for(JsonNode wrong:List.of(NullNode.instance,node("changed"),node(0))){ObjectNode target=delete.deepCopy();target.set("collection",wrong);normalizationCase(example("memory-vector-job"),delete,target,row);checks++;}
        for(JsonNode wrongConfig:List.of(NullNode.instance,json.readTree("{\"qdrantUrl\":null}"),json.readTree("{\"qdrantUrl\":\" \"}"),json.readTree("{\"qdrantUrl\":\"\",\"unknown\":1}"))){ObjectNode target=delete.deepCopy();target.set("config",wrongConfig);normalizationCase(example("memory-vector-job"),delete,target,row);checks++;}
        ObjectNode index=json.createObjectNode();index.put("contentUpdatedAt",updated);index.put("indexModelId","model");index.put("indexModelVersion",2);index.put("indexDimensions",3);index.putObject("details").put("contentUpdatedAt",updated);
        ObjectNode indexTarget=index.deepCopy();indexTarget.put("contentRevisionToken",updated);((ObjectNode)indexTarget.get("details")).put("indexModelId","model").put("indexModelVersion",2).put("indexDimensions",3);
        normalizationCase(example("memory-vector-job"),index,indexTarget,row,"/data/contentRevisionToken","/data/details/keySha256:"+textHash("indexModelId"),"/data/details/keySha256:"+textHash("indexModelVersion"),"/data/details/keySha256:"+textHash("indexDimensions"));checks++;
        for(String field:List.of("indexModelId","indexModelVersion","indexDimensions")){
            ObjectNode target=index.deepCopy();((ObjectNode)target.get("details")).put(field,false);normalizationCase(example("memory-vector-job"),index,target,row);checks++;
            ObjectNode source=index.deepCopy();((ObjectNode)source.get("details")).putNull(field);target=index.deepCopy();((ObjectNode)target.get("details")).set(field,index.get(field));normalizationCase(example("memory-vector-job"),source,target,row);checks++;
        }
        for(String field:List.of("indexModelVersion","indexDimensions")){
            ObjectNode source=json.createObjectNode();source.put(field,2);source.putObject("details");ObjectNode target=source.deepCopy();((ObjectNode)target.get("details")).put(field,2L);
            normalizationCase(example("memory-vector-job"),source,target,row,"/data/details/keySha256:"+textHash(field));checks++;
            ((ObjectNode)target.get("details")).set(field,DecimalNode.valueOf(new java.math.BigDecimal("2.000")));normalizationCase(example("memory-vector-job"),source,target,row,"/data/details/keySha256:"+textHash(field));checks++;
            for(JsonNode wrong:List.of(node(3L),node("2"),node(false),DecimalNode.valueOf(new java.math.BigDecimal("2.000000000000001")))){((ObjectNode)target.get("details")).set(field,wrong);normalizationCase(example("memory-vector-job"),source,target,row);checks++;}
            ((ObjectNode)target.get("details")).put(field,2L);ObjectNode explicit=source.deepCopy();((ObjectNode)explicit.get("details")).putNull(field);normalizationCase(example("memory-vector-job"),explicit,target,row);checks++;
            ObjectNode noSource=source.deepCopy();noSource.remove(field);normalizationCase(example("memory-vector-job"),noSource,target,row);checks++;
        }
        for(String field:List.of("contentRevisionToken","contentUpdatedAt")){ObjectNode source=json.createObjectNode();source.putObject("details").put(field,updated);ObjectNode target=source.deepCopy();target.put("contentRevisionToken",updated);normalizationCase(example("memory-vector-job"),source,target,row,"/data/contentRevisionToken");checks++;}
        for(JsonNode invalid:List.of(node(""),node(" "),node(0))){ObjectNode source=index.deepCopy();source.set("contentUpdatedAt",invalid);ObjectNode target=source.deepCopy();target.put("contentRevisionToken",updated);normalizationCase(example("memory-vector-job"),source,target,row);checks++;}
        ObjectNode explicit=index.deepCopy();explicit.putNull("contentRevisionToken");ObjectNode explicitTarget=explicit.deepCopy();explicitTarget.put("contentRevisionToken",updated);normalizationCase(example("memory-vector-job"),explicit,explicitTarget,row);checks++;
        ObjectNode wrongToken=index.deepCopy();wrongToken.put("contentRevisionToken","new-memory-token");normalizationCase(example("memory-vector-job"),index,wrongToken,row);checks++;
        ObjectNode noFrozen=json.createObjectNode();noFrozen.putObject("details");ObjectNode newToken=noFrozen.deepCopy();newToken.put("contentRevisionToken",updated);normalizationCase(example("memory-vector-job"),noFrozen,newToken,row);checks++;
        for(JsonNode code:List.of(NullNode.instance,node(0),node(false),node("FAILED"))){ObjectNode target=json.createObjectNode();target.set("errorCode",code);normalizationCase(example("memory-vector-job"),json.createObjectNode(),target,row);checks++;}
        // 标签顺序和重复不能归一化，即使同一记录的新增时间字段符合规则。
        for(JsonNode tags:List.of(json.readTree("[\"a\",\"z\",\"z\"]"),json.readTree("[\"z\",\"a\"]"))){ObjectNode target=memory.deepCopy();target.set("tags",tags);long before=differenceCount;diff("memory","boundary","/data",normalizedData(example("memory"),memory,new Projection(new RecordDocument("memory","synthetic","actor","res",json.convertValue(target,Map.class),1,updated,updated),row)),target,0);if(differenceCount<=before)throw new IllegalStateException("MEMORY_TAGS_MUST_DIFFER");checks++;}
        return checks;
    }
    // 语法模式不创建Spring上下文、不连接数据库；同时核对45个明确路由及差异器边界。
    void syntax() throws Exception {
        if(routes.size()!=45)throw new IllegalStateException("ROUTE_COUNT");
        var field=Class.forName("com.shenzhenenergy.newplatform.migration.MigrationCatalog").getDeclaredField("KINDS");field.setAccessible(true);
        if(!routes.keySet().equals(new HashSet<>((List<String>)field.get(null))))throw new IllegalStateException("CATALOG_ROUTE_MISMATCH");
        for(Route r:routes.values())routeMethod(r);
        routeMethod(new Route("graph","GraphData","GraphMapper","findRelationVersion","relationVersion"));
        Class.forName("com.shenzhenenergy.newplatform.persistence.assets.RevisionMapper").getMethod("deletedDraft",String.class);
        diff("syntax","numeric","/data",json.readTree("{\"n\":1}"),json.readTree("{\"n\":1.0}"),0);
        if(differenceCount!=0)throw new IllegalStateException("NUMERIC_COMPARISON");
        diff("syntax","missing","/data",json.readTree("{\"n\":null}"),json.readTree("{}"),0);
        diff("syntax","ordered","/data",json.readTree("[1,2]"),json.readTree("[2,1]"),0);
        if(differenceCount!=3)throw new IllegalStateException("DIFF_BOUNDARIES");
        int normalizedChecks=normalizationChecks(),policyChecks=policyChecks();
        differenceCount=0;normalizationCount=0;counts.clear();categories.clear();
        summary.put("mode","syntax-only");summary.put("routeCount",routes.size());summary.put("comparatorAssertions",3+normalizedChecks+policyChecks);summary.put("normalizationAssertions",normalizedChecks);summary.put("policyAssertions",policyChecks);summary.put("status","SYNTAX_OK");
    }
    Method routeMethod(Route route) throws Exception {
        Method lookup=type(route,true).getMethod(route.lookup(),String.class);
        Method assembly=type(route,false).getDeclaredMethod(route.assemble(),lookup.getReturnType());
        if(assembly.getReturnType()!=RecordDocument.class||!DomainRow.class.isAssignableFrom(lookup.getReturnType()))throw new IllegalStateException("INVALID_ROUTE");
        return assembly;
    }
    Projection projection(AnnotationConfigApplicationContext context,MigrationRows.Source source,JsonNode payload) throws Exception {
        Route r=routes.get(source.kind);
        // graph-version两种物理历史表按原始关系端点选择，墓碑同样走类型化Mapper。
        if(source.kind.equals("graph-version")&&(payload.has("fromId")||payload.has("toId")))r=new Route("graph","GraphData","GraphMapper","findRelationVersion","relationVersion");
        Object mapper=context.getBean(type(r,true));Object data=context.getBean(type(r,false));
        DomainRow row=(DomainRow)type(r,true).getMethod(r.lookup(),String.class).invoke(mapper,source.id);
        if(row==null)return null;
        // 最新AssetData.resourceDocument(row)自行选择有效/墓碑草稿，并读取同状态子行。
        Method assembly=routeMethod(r);assembly.setAccessible(true);
        return new Projection((RecordDocument)assembly.invoke(data,row),row);
    }
    void loadFixtures(Path path) throws Exception {
        byte[] bytes=Files.readAllBytes(path);JsonNode root=json.readTree(bytes);
        if(!root.path("formatVersion").isIntegralNumber()||root.path("formatVersion").asInt()!=1||!root.path("entries").isArray())throw new IllegalStateException("INVALID_FIXTURE_MANIFEST");
        for(JsonNode e:root.path("entries")){
            String k=e.path("kind").asText(),id=e.path("id").asText();
            for(String name:List.of("kind","id","statusCd","payloadSha256","reason","provenance"))if(!e.path(name).isTextual()||e.path(name).asText().isBlank())throw new IllegalStateException("INVALID_FIXTURE_ENTRY");
            if((!routes.containsKey(k)&&!retained.contains(k))||Set.of("runtime-audit","operations-audit-head").contains(k)||id.length()>240||!e.path("sourceVersion").isIntegralNumber()||!e.path("sourceVersion").canConvertToLong()||e.path("sourceVersion").asLong()<1||!Set.of("VALID","DELETED").contains(e.path("statusCd").asText())||!e.path("payloadSha256").asText().matches("[a-f0-9]{64}")||fixtures.putIfAbsent(key(k,id),e)!=null)throw new IllegalStateException("INVALID_FIXTURE_ENTRY");
        }
        summary.put("manifestHash",hash(bytes));summary.put("manifestEntries",fixtures.size());
    }
    /** 在当前只读REPEATABLE_READ事务内用旧源Mapper核对引用，不查询新目标自证。 */
    void loadArchiveSourceReferences(LegacySourceMapper mapper,String schema) throws Exception {
        Map<String,Set<String>> wanted=new TreeMap<>();String after="";
        while(true){var page=mapper.page(schema,"retention-archive",after,200);if(page.isEmpty())break;archiveSources.addAll(page);
            for(var source:page){JsonNode data=json.readTree(source.payload);if(data.path("sourceKind").isTextual()&&data.path("sourceId").isTextual())wanted.computeIfAbsent(data.get("sourceKind").asText(),kind->new HashSet<>()).add(data.get("sourceId").asText());}
            after=page.get(page.size()-1).id;
        }
        for(var kind:wanted.entrySet()){after="";while(true){var page=mapper.page(schema,kind.getKey(),after,200);if(page.isEmpty())break;
            for(var source:page)if(kind.getValue().contains(source.id))archiveSourceReferences.put(key(source.kind,source.id),new SourceReference(source.statusCd,source.version));
            after=page.get(page.size()-1).id;
        }}
        summary.put("archiveSourceReferencePolicy","OLD_SOURCE_MAPPER_SAME_READ_ONLY_SNAPSHOT");summary.put("archiveSourceReferencesFound",archiveSourceReferences.size());
    }
    // envelope时间仅作Instant表示转换，不舍入；data内业务ISO严格逐字符比较，-1与null也不等价。
    void instant(String kind,String id,String field,Instant expected,String actual) throws Exception {
        try{diff(kind,id,field,node(expected.toString()),node(Instant.parse(actual).toString()),0);}
        catch(java.time.format.DateTimeParseException invalid){issue(kind,id,field,"INVALID_INSTANT",node(expected.toString()),node(actual));}
    }
    void source(AnnotationConfigApplicationContext context,MigrationRows.Source s,Map<String,MigrationRows.Item> ledger) throws Exception {
        sourceCount++;sourceSeen.add(key(s.kind,s.id));bump(s.kind,"source");bump(s.kind,"source_"+s.statusCd);
        JsonNode fixture=fixtures.get(key(s.kind,s.id));String result=fixture!=null?"RETAINED_FIXTURE":retained.contains(s.kind)?"RETAINED":"APPLIED";
        if(fixture!=null){fixtureSeen.add(key(s.kind,s.id));diff(s.kind,s.id,"/manifest/sourceVersion",fixture.get("sourceVersion"),node(s.version),0);diff(s.kind,s.id,"/manifest/statusCd",fixture.get("statusCd"),node(s.statusCd),0);diff(s.kind,s.id,"/manifest/payloadSha256",fixture.get("payloadSha256"),node(textHash(s.payload)),0);fixtureCount++;bump(s.kind,"retainedFixture");}
        if(retained.contains(s.kind)){retainedCount++;bump(s.kind,"retainedKind");}
        MigrationRows.Item item=ledger.get(key(s.kind,s.id));
        if(item==null)issue(s.kind,s.id,"/ledger","MISSING_LEDGER",node(result),null);
        else{diff(s.kind,s.id,"/ledger/result",node(result),node(item.result),0);diff(s.kind,s.id,"/ledger/sourceVersion",node(s.version),node(item.sourceVersion),0);diff(s.kind,s.id,"/ledger/statusCd",node(s.statusCd),node(item.sourceStatusCd),0);diff(s.kind,s.id,"/ledger/sourceHash",node(sourceHash(s)),node(item.sourceHash),0);}
        if(!result.equals("APPLIED"))return;
        if(!routes.containsKey(s.kind)){issue(s.kind,s.id,"/kind","UNKNOWN_KIND",node(s.kind),null);return;}
        JsonNode payload=json.readTree(s.payload);if(!payload.isObject()){issue(s.kind,s.id,"/data","INVALID_SOURCE_OBJECT",payload,null);return;}
        try{
            Projection p=projection(context,s,payload);
            if(p==null){issue(s.kind,s.id,"/target","MISSING_TARGET",node(s.id),null);return;}
            compared++;bump(s.kind,"compared");bump(s.kind,"target_"+p.row().statusCd);
            RecordDocument d=p.document();
            diff(s.kind,s.id,"/kind",node(s.kind),node(d.kind()),0);diff(s.kind,s.id,"/id",node(s.id),node(d.id()),0);
            diff(s.kind,s.id,"/ownerId",node(s.ownerId),node(d.ownerId()),0);resourceReference(s,d);
            diff(s.kind,s.id,"/version",node(s.version),node(d.version()),0);diff(s.kind,s.id,"/statusCd",node(s.statusCd),node(p.row().statusCd),0);
            instant(s.kind,s.id,"/createdAt",s.createdAt.toInstant(),d.createdAt());instant(s.kind,s.id,"/updatedAt",s.updatedAt.toInstant(),d.updatedAt());
            diff(s.kind,s.id,"/data",normalizedData(s,payload,p),node(d.data()),0);
            if(s.kind.equals("runtime-audit")&&payload.has("chain")){
                JsonNode body=payload.deepCopy();((ObjectNode)body).remove("chain");String original=(String)p.row().getClass().getField("hashBodyJson").get(p.row());
                diff(s.kind,s.id,"/audit/hashBodyJson",body,original==null?null:json.readTree(original),0);bump(s.kind,"auditBodyChecked");
            }
        }catch(Exception failure){issue(s.kind,s.id,"/target","ASSEMBLY_ERROR",node("RecordDocument"),node(rootType(failure)));}
    }
    String rootType(Throwable failure) { Set<Throwable> seen=new HashSet<>();while(failure.getCause()!=null&&seen.add(failure))failure=failure.getCause();return failure.getClass().getName(); }
    void run(Path out) throws Exception {
        syntax();summary.clear();
        loadFixtures(Path.of(System.getenv("SEMANTICS_FIXTURES")));
        String[] args={"--phase","verify","--source-schema",System.getenv("SEMANTICS_SOURCE_SCHEMA"),"--target-schema",System.getenv("SEMANTICS_TARGET_SCHEMA")};
        MigrationOptions options=MigrationOptions.parse(args,System.getenv());
        // 正式库与带时间戳恢复库均由调用者明确选择，地址和实际SQL身份仍独立核对。
        String database=System.getenv("SEMANTICS_DATABASE");
        if(database==null||!database.matches("agent_platform|newplatform_restore_[0-9]{8}_[0-9]{6}")||!options.jdbcUrl().equals("jdbc:postgresql://127.0.0.1:5432/"+database))throw new IllegalStateException("UNEXPECTED_DATABASE");
        // 即便领域装配出现意外写调用，数据库本身也拒绝写入；上下文不扫描Service或worker。
        options.connectionProperties().setProperty("options",options.connectionProperties().getProperty("options")+" -c default_transaction_read_only=on");
        try(var context=new AnnotationConfigApplicationContext()){
            context.registerBean(MigrationOptions.class,()->options);context.register(MigrationConfiguration.class);context.refresh();
            DataSourceTransactionManager manager=context.getBean(DataSourceTransactionManager.class);manager.setEnforceReadOnly(true);
            TransactionTemplate tx=new TransactionTemplate(manager);tx.setReadOnly(true);tx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            tx.execute(status->{try{
                LegacySourceMapper mapper=context.getBean(LegacySourceMapper.class);MigrationRows.DatabaseIdentity identity=mapper.identity();
                if(!Set.of(90204,90223).contains(identity.serverVersionNum)||!identity.databaseName.equals(database)||!identity.currentSchema.equals(options.targetSchema()))throw new IllegalStateException("DATABASE_IDENTITY_MISMATCH");
                var conn=DataSourceUtils.getConnection(context.getBean(DataSource.class));
                try(var stmt=conn.createStatement();var rs=stmt.executeQuery("SHOW transaction_read_only")){rs.next();if(!rs.getString(1).equals("on"))throw new IllegalStateException("READ_ONLY_REQUIRED");}
                MigrationMapper migration=context.getBean(MigrationMapper.class);MigrationRows.Batch batch=migration.batch(options.sourceSchema(),options.targetSchema());
                if(batch==null)throw new IllegalStateException("MISSING_MIGRATION_BATCH");
                if(!Objects.equals(summary.get("manifestHash"),batch.retainedFixturesHash))throw new IllegalStateException("MANIFEST_BATCH_HASH_MISMATCH");
                summary.put("batchStatus",batch.batchStatus);summary.put("databaseVersionNum",identity.serverVersionNum);summary.put("databaseName",identity.databaseName);summary.put("transactionReadOnly",true);summary.put("isolation","REPEATABLE_READ");
                summary.put("completedKinds",migration.completedKinds(batch.id));
                Map<String,MigrationRows.Item> ledger=new LinkedHashMap<>();
                for(var item:migration.completedSources(batch.id))if(ledger.putIfAbsent(key(item.sourceKind,item.sourceId),item)!=null)throw new IllegalStateException("DUPLICATE_LEDGER");
                // 全量物理行计数单列展示，包含派生行；不把它与逐源投影数混为一谈。
                var tablesField=Class.forName("com.shenzhenenergy.newplatform.migration.MigrationCatalog").getDeclaredField("TABLES");tablesField.setAccessible(true);
                Map<String,Object> tableCounts=new TreeMap<>();
                for(String table:(Set<String>)tablesField.get(null)){
                    MigrationOptions.identifier(table);Map<String,Long> statusCounts=new TreeMap<>();
                    try(var stmt=conn.createStatement();var rs=stmt.executeQuery("SELECT status_cd,count(*) FROM \""+options.targetSchema()+"\".\""+table+"\" GROUP BY status_cd")){while(rs.next())statusCounts.put(rs.getString(1),rs.getLong(2));}
                    tableCounts.put(table,statusCounts);
                }
                summary.put("targetTableCounts",tableCounts);
                // 先缓存旧脚本包关联供资源比较推导；后续script-version循环复用这些源行。
                String scriptAfter="";while(true){var page=mapper.page(options.sourceSchema(),"script-version",scriptAfter,200);if(page.isEmpty())break;scriptSources.addAll(page);for(var row:page)if("VALID".equals(row.statusCd))sourceScriptResources.put(row.id,row.resourceId);scriptAfter=page.get(page.size()-1).id;}
                loadArchiveSourceReferences(mapper,options.sourceSchema());
                TreeSet<String> kinds=new TreeSet<>(routes.keySet());kinds.addAll(retained);kinds.addAll(mapper.kinds(options.sourceSchema()));
                try(var writer=Files.newBufferedWriter(out.resolve("differences.jsonl"),StandardCharsets.UTF_8,StandardOpenOption.CREATE_NEW);var normalizedWriter=Files.newBufferedWriter(out.resolve("normalizations.jsonl"),StandardCharsets.UTF_8,StandardOpenOption.CREATE_NEW)){
                    differences=writer;normalizations=normalizedWriter;
                    if(!"IMPORTED".equals(batch.batchStatus))issue("migration","batch","/status","BATCH_NOT_COMPLETED",node("IMPORTED"),node(batch.batchStatus));
                    for(String kind:kinds){counts.computeIfAbsent(kind,k->new LinkedHashMap<>());if(kind.equals("script-version")){for(var row:scriptSources)source(context,row,ledger);continue;}if(kind.equals("retention-archive")){for(var row:archiveSources)source(context,row,ledger);continue;}String after="";while(true){var page=mapper.page(options.sourceSchema(),kind,after,200);if(page.isEmpty())break;for(var row:page)source(context,row,ledger);after=page.get(page.size()-1).id;}}
                    for(var entry:fixtures.entrySet())if(!fixtureSeen.contains(entry.getKey()))issue(entry.getValue().path("kind").asText(),entry.getValue().path("id").asText(),"/manifest","MISSING_RETAINED_SOURCE",entry.getValue().path("payloadSha256"),null);
                    for(var item:ledger.values())if(!sourceSeen.contains(key(item.sourceKind,item.sourceId)))issue(item.sourceKind,item.sourceId,"/ledger","ORPHAN_LEDGER",null,node(item.sourceHash));
                }finally{differences=null;normalizations=null;}
                summary.put("ledgerSources",ledger.size());return null;
            }catch(Exception failure){throw new IllegalStateException("SEMANTICS_READ_FAILED",failure);}});
        }
        summary.put("mode","database");summary.put("routeCount",routes.size());summary.put("sourceCount",sourceCount);summary.put("comparedCount",compared);summary.put("retainedFixtureCount",fixtureCount);summary.put("retainedKindCount",retainedCount);summary.put("differenceCount",differenceCount);summary.put("normalizationCount",normalizationCount);summary.put("categories",categories);summary.put("kinds",counts);
        // 每kind明确采用严格data比较；不忽略缺省、派生字段、业务时间或-1/null差异。
        Map<String,Object> policies=new LinkedHashMap<>();for(String kind:routes.keySet())policies.put(kind,Map.of("data","STRICT_RECURSIVE","dataTime","EXACT_STRING","missingVsNull","DISTINCT","minusOneVsNull","DISTINCT","derivedFields","REPORT","numbers","DECIMAL_VALUE","envelopeTime","INSTANT_NO_ROUNDING","envelopeResourceId",kind.equals("user")?"EMPTY_STRING_NULL_EQUIVALENT":"STRICT"));summary.put("comparisonPolicies",policies);
        summary.put("exactDefaultPaths",Map.of("runtime-run",List.of("/data/executionMode","/data/cancelRequested","/data/apiKeyId","/data/requestId"),"runtime-quota",List.of("/data/enabled","/data/enforcement"),"file",List.of("/data/storage"),"file-write-job",List.of("/data/file/storage","/data/errorCode"),"resource-grant",List.of("/data/id","/data/grantedBy","/data/orgScope","/data/createdAt"),"resource",List.of("/data/category","/data/emoji","/data/versionNotes","/data/description","/data/tags","/data/bindingVersions","/data/explicitBindings","/data/config/keySha256:"+textHash("tools")),"resource-version",List.of("/data/category","/data/emoji","/data/versionNotes","/data/description","/data/tags","/data/bindingVersions","/data/explicitBindings"),"skill-version",List.of("/data/relativeRoot")));
        summary.put("memoryDefaultPaths",Map.of("memory",List.of("/data/contentRevisionToken","/data/contentUpdatedAt"),"memory-vector-job",List.of("/data/errorCode","/data/collection","/data/config","/data/contentRevisionToken","/data/config/keySha256:"+textHash("qdrantUrl"),"/data/config/keySha256:"+textHash("qdrantCredentialRef"),"/data/details/keySha256:"+textHash("config")+"/keySha256:"+textHash("qdrantUrl"),"/data/details/keySha256:"+textHash("config")+"/keySha256:"+textHash("qdrantCredentialRef"),"/data/details/keySha256:"+textHash("indexModelId"),"/data/details/keySha256:"+textHash("indexModelVersion"),"/data/details/keySha256:"+textHash("indexDimensions"))));
        summary.put("runtimeSnapshotDefaultPolicy",Map.of("kinds",List.of("runtime-run","runtime-schedule","runtime-schedule-trigger"),"path","/data/resources/<SOURCE_MAP_KEY>","matching","SOURCE_TARGET_SAME_KEY_ONLY","fields","APPROVED_ASSET_DEFINITION_DEFAULTS","ownerOrgId","STRICT","explicitBindings","SOURCE_SNAPSHOT_AND_OLD_SCRIPT_ENVELOPE_ONLY"));
        summary.put("archiveDefaultPaths",List.of("/data/sourceFormat","/data/originalDataRetained"));
        summary.put("runtimeR4DefaultPaths",Map.of("runtime-event",List.of("/data/id"),"runtime-usage",List.of("/data/apiKeyId","/data/requestId","/data/modelName","/data/model"),"runtime-agent-state",List.of("/data/deleted","/data/list"),"runtime-native-file",List.of("/data/deleted"),"runtime-schedule",List.of("/data/parameters")));
        summary.put("status",differenceCount==0?"MATCH":"DIFFERENCES");
    }
    void save(Path out) throws Exception { Files.writeString(out.resolve("summary.json"),json.writerWithDefaultPrettyPrinter().writeValueAsString(summary)+"\n",StandardCharsets.UTF_8,StandardOpenOption.CREATE_NEW); }
}

// 最外层只输出稳定标记，不输出异常message、SQL参数、正文或凭证。
var verifier=new SemanticVerifier();
try {
    ((ch.qos.logback.classic.Logger)org.slf4j.LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)).setLevel(ch.qos.logback.classic.Level.OFF);
    var output=Path.of(System.getenv("SEMANTICS_OUTPUT"));var policiesBefore=verifier.normalizationPolicySnapshot();
    boolean syntaxOnly="1".equals(System.getenv("SEMANTICS_SYNTAX_ONLY"));if(syntaxOnly)verifier.syntax();else verifier.run(output);
    var policiesAfter=verifier.normalizationPolicySnapshot();verifier.requireStablePolicies(policiesBefore,policiesAfter);verifier.summary.put("normalizationPoliciesStable",true);verifier.save(output);
    if(syntaxOnly)System.out.println("SEMANTICS_SYNTAX_OK routes=45 assertions="+verifier.summary.get("comparatorAssertions"));
    else System.out.println("SEMANTICS_FINISHED compared="+verifier.compared+" differences="+verifier.differenceCount);
} catch(Throwable failure) {
    System.out.println("SEMANTICS_FAILED");
    try {verifier.summary.put("status","FAILED");verifier.summary.put("failureTypeHash",verifier.textHash(verifier.rootType(failure)));verifier.save(Path.of(System.getenv("SEMANTICS_OUTPUT")));}catch(Throwable ignored){}
}
/exit
