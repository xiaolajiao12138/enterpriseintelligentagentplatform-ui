package com.shenzhenenergy.newplatform.capabilities;

import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.identity.ExecutionScope;
import com.shenzhenenergy.newplatform.knowledge.FileService;
import com.shenzhenenergy.newplatform.operations.OperationAudit;
import com.shenzhenenergy.newplatform.operations.OperationAuditService;
import com.shenzhenenergy.newplatform.persistence.assets.AssetData;
import com.shenzhenenergy.newplatform.persistence.storage.ContentData;
import io.agentscope.core.skill.AgentSkill;
import io.agentscope.core.skill.repository.AgentSkillRepository;
import io.agentscope.core.skill.repository.AgentSkillRepositoryInfo;
import io.agentscope.core.skill.util.SkillUtil;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** 完整Skill包导入及原生只读Repository；保留二进制资源和原ZIP，运行时只加载发布快照。 */
@Service
public class SkillService {
    private final AssetData store;private final AccessService access;private final ContentData content;private final FileService files;
    /** Skill正文与原包保存在数据库，原生加载器仅使用Run临时副本。 */
    private final OperationAuditService audit;

    public SkillService(AssetData store, AccessService access, ContentData content, FileService files, OperationAuditService audit) {
        this.store = store;
        this.access = access;
        this.content = content;
        this.files = files;
        this.audit = audit;
    }
    /** 向已授权Skill资源导入完整ZIP，校验路径、数量、解压大小及唯一SKILL.md。 */
    public Map<String,Object> importZip(Actor actor,byte[] zip,Map<String,Object> metadata){
        String id=CapabilitySupport.text(metadata,"resourceId");if(id.isBlank())throw CapabilitySupport.error(422,"VALIDATION_FAILED","请先创建SKILL资源并提供resourceId");
        access.require(actor,id,"EDIT");var resource=store.getResource(id);if(!"SKILL".equals(resource.data().get("type")))throw CapabilitySupport.error(422,"VALIDATION_FAILED","资源类型必须为SKILL");
        return importPrepared(actor,prepareZip(zip,id));
    }
    public record PreparedZip(byte[] zip,Map<String,byte[]> entries,String prefix,String version,Map<String,Object> metadata){}
    public PreparedZip prepareZip(byte[] zip,String id){
        if(zip.length==0||zip.length>32*1024*1024)throw CapabilitySupport.error(422,"VALIDATION_FAILED","Skill ZIP须小于32MiB");
        String version=UUID.randomUUID().toString();Path directory=Path.of(version).toAbsolutePath().normalize();Map<String,byte[]> entries=new LinkedHashMap<>();long total=0;
        try(ZipInputStream input=new ZipInputStream(new ByteArrayInputStream(zip),StandardCharsets.UTF_8)){
            ZipEntry e;while((e=input.getNextEntry())!=null){
                String name=e.getName();if(name.contains("\\")||name.indexOf('\0')>=0)throw CapabilitySupport.error(422,"VALIDATION_FAILED","ZIP路径无效");
                CapabilitySupport.within(directory,name);if(e.isDirectory())continue;
                if(entries.size()>=1000||entries.containsKey(name))throw CapabilitySupport.error(422,"VALIDATION_FAILED","ZIP文件过多或重名");
                byte[] bytes=input.readNBytes(16*1024*1024+1);total+=bytes.length;if(bytes.length>16*1024*1024||total>64*1024*1024)throw CapabilitySupport.error(422,"VALIDATION_FAILED","Skill解压大小超限");entries.put(name,bytes);
            }
            var manifests=entries.keySet().stream().filter(n->n.equals("SKILL.md")||n.endsWith("/SKILL.md")).toList();if(manifests.size()!=1)throw CapabilitySupport.error(422,"VALIDATION_FAILED","ZIP必须包含唯一SKILL.md");
            String manifest=manifests.get(0),prefix=manifest.substring(0,manifest.length()-8);String content=new String(entries.get(manifest),StandardCharsets.UTF_8);
            if(content.isBlank())throw CapabilitySupport.error(422,"VALIDATION_FAILED","SKILL.md不能为空");
            AgentSkill parsed;try{parsed=SkillUtil.createFrom(content,Map.of());}catch(IllegalArgumentException invalidManifest){throw CapabilitySupport.error(422,"VALIDATION_FAILED","SKILL.md须包含原生name、description YAML元数据与正文");}
            // 所有资源必须在同一Skill根目录，禁止混入平行目录或平台配置。
            if(entries.keySet().stream().anyMatch(n->!n.startsWith(prefix)))throw CapabilitySupport.error(422,"VALIDATION_FAILED","ZIP包含Skill目录外文件");
            Map<String,String> hashes=new LinkedHashMap<>();var paths=new HashSet<Path>();
            for(var item:entries.entrySet()){String relative=item.getKey().substring(prefix.length());Path out=CapabilitySupport.within(directory,relative);if(out.equals(directory)||out.startsWith(directory.resolve("source.zip"))||!paths.add(out))throw CapabilitySupport.error(422,"VALIDATION_FAILED","ZIP包含保留路径或重复文件路径");hashes.put(relative,CapabilitySupport.hash(item.getValue()));}
            for(Path path:paths)for(Path parent=path.getParent();parent!=null&&!parent.equals(directory);parent=parent.getParent())if(paths.contains(parent))throw CapabilitySupport.error(422,"VALIDATION_FAILED","ZIP文件路径与目录冲突");
            var v=new LinkedHashMap<String,Object>();v.put("id",version);v.put("resourceId",id);v.put("hashes",hashes);v.put("zipSha256",CapabilitySupport.hash(zip));v.put("name",parsed.getName());v.put("description",parsed.getDescription());
            // 保存原生完整ID、实际根目录与文件字节数，后续只引用既有包，不重建布局。
            v.put("skillId",SkillUtil.createFrom(content,Map.of(),"platform_"+version).getSkillId());v.put("relativeRoot",version);var sizes=new LinkedHashMap<String,Object>();entries.forEach((name,bytes)->sizes.put(name.substring(prefix.length()),(long)bytes.length));v.put("sizes",sizes);
            return new PreparedZip(zip,entries,prefix,version,v);
        }catch(com.shenzhenenergy.newplatform.core.ApiException e){throw e;}catch(Exception e){throw CapabilitySupport.error(422,"SKILL_IMPORT_FAILED","Skill ZIP读取或保存失败");}
    }
    public Map<String,Object> importPrepared(Actor actor,PreparedZip prepared){
        String id=CapabilitySupport.text(prepared.metadata(),"resourceId"),version=prepared.version();
        access.require(actor,id,"EDIT");if(!"SKILL".equals(store.getResource(id).data().get("type")))throw CapabilitySupport.error(422,"VALIDATION_FAILED","资源类型必须为SKILL");
        store.locked("resource:" + id, () -> {
            var current = store.getResource(id);
            prepared.entries().forEach((name, bytes) -> content.create("skill", version + "/" + name.substring(prepared.prefix().length()), bytes));
            content.create("skill", version + "/source.zip", prepared.zip());
            store.createSkillVersion(version, actor.userId(), id, prepared.metadata());
            var draft = new LinkedHashMap<>(current.data());
            var config = new LinkedHashMap<>(CapabilitySupport.object(draft, "config"));
            config.put("skillVersionId", version);
            draft.put("config", config);
            var saved = store.saveResource(id, current.ownerId(), id, draft);
            audit.success(actor, "SKILL_PACKAGE_IMPORTED", OperationAudit.success(actor, OperationAudit.Target.resource(saved))
                    .withMaintenance(new OperationAudit.Maintenance(version, null)));
            return null;
        });
        return Map.of("resourceId",id,"version",prepared.metadata(),"status","DRAFT");
    }
    /** 按运行快照构造原生Repository，资源文件由Harness原生加载器通过originDir读取。 */
    public AgentSkillRepository repository(ExecutionScope scope){
        Map<String,AgentSkill> skills=new LinkedHashMap<>();Map<String,String> owners=new LinkedHashMap<>();
        scope.resources().forEach((id,r)->{if("SKILL".equals(r.get("type"))){access.requireUse(scope,id);var skill=load(scope,r);skills.put(skill.getSkillId(),skill);owners.put(skill.getSkillId(),id);}});
        return new SnapshotRepository(skills,owners,scope,access);
    }
    private AgentSkill load(ExecutionScope scope,Map<String,Object> resource){
        String version=CapabilitySupport.text(CapabilitySupport.object(resource,"config"),"skillVersionId");if(version.isBlank())throw CapabilitySupport.error(503,"DEPENDENCY_NOT_CONFIGURED","Skill未导入版本");
        var v=store.getSkillVersion(version).data();if(!Objects.equals(resource.get("id"),v.get("resourceId")))throw CapabilitySupport.error(403,"PERMISSION_DENIED","Skill版本不属于当前资源");String relativeRoot=CapabilitySupport.text(v,"relativeRoot",version);Map<String,String> resources=new LinkedHashMap<>();Map<String,byte[]> entries=new LinkedHashMap<>();
        try{
            for(var e:CapabilitySupport.object(v,"hashes").entrySet()){
                byte[] data=content.require("skill",relativeRoot+"/"+e.getKey());Object size=CapabilitySupport.object(v,"sizes").get(e.getKey());
                if(!CapabilitySupport.hash(data).equals(e.getValue())||(size instanceof Number n&&n.longValue()!=data.length))throw CapabilitySupport.error(409,"SKILL_INTEGRITY_FAILED","Skill资源完整性校验失败");entries.put(e.getKey(),data);
                // 文本资源进入原生Map，二进制资源保留原字节由originDir原生路径读取。
                if(!e.getKey().equals("SKILL.md")&&isText(data))resources.put(e.getKey(),new String(data,StandardCharsets.UTF_8));
            }
            if(!entries.containsKey("SKILL.md"))throw CapabilitySupport.error(409,"SKILL_INTEGRITY_FAILED","Skill版本缺少SKILL.md正文");
            Path dir=Files.createTempDirectory(files.workingDirectory(scope.runId()),"skill-");
            for(var e:entries.entrySet()){Path file=CapabilitySupport.within(dir,e.getKey());Files.createDirectories(file.getParent());Files.write(file,e.getValue(),StandardOpenOption.CREATE_NEW);}
            return SkillUtil.createFrom(new String(entries.get("SKILL.md"),StandardCharsets.UTF_8),resources,"platform_"+version).toBuilder().originDir(dir).build();
        }catch(com.shenzhenenergy.newplatform.core.ApiException e){throw e;}catch(Exception e){throw CapabilitySupport.error(503,"SKILL_LOAD_FAILED","Skill正文缺失或无法创建临时副本");}
    }

    /**
     * 列出当前草稿引用包的文件；版本标识供预览和下载固定到同一份内容。
     */
    public Map<String, Object> files(Actor actor, String id) {
        var version = viewVersion(actor, id, null);
        var metadata = version.data();
        var hashes = CapabilitySupport.object(metadata, "hashes");
        var sizes = CapabilitySupport.object(metadata, "sizes");
        String skillPath = hashes.keySet().stream().filter(path -> path.equals("SKILL.md") || path.endsWith("/SKILL.md")).findFirst().orElseThrow(() -> CapabilitySupport.error(409, "SKILL_INTEGRITY_FAILED", "Skill版本缺少SKILL.md正文"));
        String root = CapabilitySupport.text(metadata, "relativeRoot", version.id());
        var entries = hashes.keySet().stream().sorted().map(path -> {
            Object size = sizes.get(path);
            long bytes = size instanceof Number n ? n.longValue() : content.require("skill", root + "/" + path).length;
            return Map.<String, Object>of("path", path, "size", bytes);
        }).toList();
        return Map.of("versionId", version.id(), "skillPath", skillPath, "files", entries);
    }

    /**
     * 只读取metadata列出的原文件，文本按UTF-8原样返回，不渲染HTML或执行脚本。
     */
    public Map<String, Object> file(Actor actor, String id, String path, String versionId) {
        var version = viewVersion(actor, id, versionId);
        var metadata = version.data();
        var hashes = CapabilitySupport.object(metadata, "hashes");
        if (!hashes.containsKey(path)) throw CapabilitySupport.error(404, "NOT_FOUND", "Skill包内不存在该文件");
        byte[] bytes = content.require("skill", CapabilitySupport.text(metadata, "relativeRoot", version.id()) + "/" + path);
        Object size = CapabilitySupport.object(metadata, "sizes").get(path);
        if (!CapabilitySupport.hash(bytes).equals(hashes.get(path)) || (size instanceof Number n && n.longValue() != bytes.length))
            throw CapabilitySupport.error(409, "SKILL_INTEGRITY_FAILED", "Skill资源完整性校验失败");
        if (bytes.length > 512 * 1024)
            return Map.of("path", path, "size", bytes.length, "previewable", false, "reason", "文件超过512 KiB，请下载压缩包查看");
        if (!isText(bytes))
            return Map.of("path", path, "size", bytes.length, "previewable", false, "reason", "文件不是UTF-8文本，请下载压缩包查看");
        return Map.of("path", path, "size", bytes.length, "previewable", true, "content", new String(bytes, StandardCharsets.UTF_8));
    }

    /**
     * 保留原调用方式：下载当前草稿引用的原包。
     */
    public byte[] packageBytes(Actor actor, String id) {
        return packageBytes(actor, id, null);
    }

    /**
     * 下载当前草稿或同一资源的显式包版本，只返回导入原字节。
     */
    public byte[] packageBytes(Actor actor, String id, String versionId) {
        var version = viewVersion(actor, id, versionId);
        byte[] bytes = content.require("skill", CapabilitySupport.text(version.data(), "relativeRoot", version.id()) + "/source.zip");
        if (!CapabilitySupport.hash(bytes).equals(version.data().get("zipSha256")))
            throw CapabilitySupport.error(409, "SKILL_INTEGRITY_FAILED", "原包哈希不一致");
        return bytes;
    }

    /**
     * 预览及原包读取始终要求独立VIEW，显式包标识不得跨资源读取。
     */
    private RecordDocument viewVersion(Actor actor, String id, String versionId) {
        access.require(actor, id, "VIEW");
        var resource = store.getResource(id);
        if (!"SKILL".equals(resource.data().get("type")))
            throw CapabilitySupport.error(422, "VALIDATION_FAILED", "资源类型必须为SKILL");
        String selected = versionId == null || versionId.isBlank() ? CapabilitySupport.text(CapabilitySupport.object(resource.data(), "config"), "skillVersionId") : versionId;
        var version = store.getSkillVersion(selected);
        if (!id.equals(version.resourceId()))
            throw CapabilitySupport.error(403, "PERMISSION_DENIED", "Skill版本不属于当前资源");
        return version;
    }
    private static boolean isText(byte[] bytes){try{StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes));for(byte b:bytes)if(b==0)return false;return true;}catch(Exception e){return false;}}
    /** 运行级只读视图，框架不能通过Repository写入或删除维护版本。 */
    private static final class SnapshotRepository implements AgentSkillRepository{
        private final Map<String,AgentSkill> skills;private final Map<String,String> owners;private final ExecutionScope scope;private final AccessService access;SnapshotRepository(Map<String,AgentSkill> skills,Map<String,String> owners,ExecutionScope scope,AccessService access){this.skills=Collections.unmodifiableMap(skills);this.owners=Map.copyOf(owners);this.scope=scope;this.access=access;}
        /** 仅接受原生完整skillId，名称不能替代版本来源标识。 */ public AgentSkill getSkill(String id){var s=skills.get(id);if(s==null)throw CapabilitySupport.error(404,"NOT_FOUND","Skill完整标识不存在");access.requireUse(scope,owners.get(id));return s;}
        /** 返回原生完整标识列表。 */ public List<String> getAllSkillNames(){owners.values().forEach(id->access.requireUse(scope,id));return List.copyOf(skills.keySet());}
        /** 返回已授权发布Skill。 */ public List<AgentSkill> getAllSkills(){return getAllSkillNames().stream().map(this::getSkill).toList();}
        /** 运行视图禁止写入。 */ public boolean save(List<AgentSkill> s,boolean force){throw new UnsupportedOperationException("运行Skill仓库只读");}
        /** 运行视图禁止删除。 */ public boolean delete(String id){throw new UnsupportedOperationException("运行Skill仓库只读");}
        /** 检查完整标识是否存在。 */ public boolean skillExists(String id){if(!skills.containsKey(id))return false;access.requireUse(scope,owners.get(id));return true;}
        /** 返回不暴露服务器绝对路径的仓库描述。 */ public AgentSkillRepositoryInfo getRepositoryInfo(){return new AgentSkillRepositoryInfo("platform","published-snapshot",false);}
        /** 返回平台原生来源。 */ public String getSource(){return "platform_published";}
        /** 不能通过框架切换为可写。 */ public void setWriteable(boolean value){if(value)throw new UnsupportedOperationException("运行Skill仓库只读");}
        /** 始终只读。 */ public boolean isWriteable(){return false;}
    }
}
