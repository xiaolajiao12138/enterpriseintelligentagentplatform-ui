package com.shenzhenenergy.newplatform.capabilities;

import com.shenzhenenergy.newplatform.core.*;
import com.shenzhenenergy.newplatform.identity.*;
import com.shenzhenenergy.newplatform.persistence.assets.AssetData;
import com.shenzhenenergy.newplatform.persistence.storage.*;
import java.io.*;
import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.*;

/** 对真实SkillService与ContentData进行内存边界验证；不替代HTTP或真实授权来源集成验收。 */
public final class SkillPreviewProbe {
    static int checks;
    static final Actor VIEWER=new Actor("viewer","预览用户",List.of(),List.of());
    static void check(boolean ok,String label){if(!ok)throw new AssertionError(label);checks++;System.out.println("PASS "+label);}
    static void rejects(String code,Runnable work){try{work.run();throw new AssertionError("expected "+code);}catch(ApiException e){check(code.equals(e.code()),"拒绝 "+code);}}
    static final class Assets extends AssetData {
        final Map<String,RecordDocument> versions=new HashMap<>();String draft;String type="SKILL";
        Assets(){super(null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null);}
        public RecordDocument getResource(String id){return record(id,id,Map.of("type",type,"config",Map.of("skillVersionId",draft)));}
        public RecordDocument getSkillVersion(String id){var v=versions.get(id);if(v==null)throw new ApiException(404,"NOT_FOUND","包不存在");return v;}
    }
    static final class Access extends AccessService {
        Access(){super(null,null,null,null);}
        public void require(Actor actor,String id,String action){if(!"VIEW".equals(action))throw new AssertionError("必须校验VIEW");if(!"viewer".equals(actor.userId()))throw new ApiException(403,"PERMISSION_DENIED","无查看权");}
    }
    static RecordDocument record(String id,String resourceId,Map<String,Object> data){return new RecordDocument("fixture",id,"owner",resourceId,data,1,"","");}
    static final Map<String,ContentRow> content=new HashMap<>();
    static void put(String key,byte[] bytes){var row=new ContentRow();row.content=bytes;row.sizeBytes=bytes.length;row.sha256=CapabilitySupport.hash(bytes);content.put(key,row);}
    static byte[] zip(Map<String,byte[]> entries)throws Exception{var out=new ByteArrayOutputStream();try(var z=new ZipOutputStream(out,StandardCharsets.UTF_8)){for(var e:entries.entrySet()){z.putNextEntry(new ZipEntry("目录/"+e.getKey()));z.write(e.getValue());z.closeEntry();}}return out.toByteArray();}
    static byte[] utf8(String text){return text.getBytes(StandardCharsets.UTF_8);}
    static SkillService.PreparedZip prepare(SkillService service,Assets assets,String resource,Map<String,byte[]> entries)throws Exception{
        var prepared=service.prepareZip(zip(entries),resource);assets.versions.put(prepared.version(),record(prepared.version(),resource,prepared.metadata()));
        entries.forEach((path,bytes)->put(prepared.version()+"/"+path,bytes));put(prepared.version()+"/source.zip",prepared.zip());return prepared;
    }
    // 反射让旧实现也能编译：Red阶段必须因缺少预览能力而失败，而非编译工具故障。
    @SuppressWarnings("unchecked") static <T>T invoke(SkillService service,String method,Class<?>[] types,Object... args){try{return (T)SkillService.class.getMethod(method,types).invoke(service,args);}catch(InvocationTargetException e){if(e.getCause() instanceof RuntimeException r)throw r;throw new AssertionError(e.getCause());}catch(ReflectiveOperationException e){throw new AssertionError("缺少预览接口: "+method,e);}}
    static Map<String,Object> files(SkillService service,Actor actor){return invoke(service,"files",new Class<?>[]{Actor.class,String.class},actor,"r1");}
    static Map<String,Object> file(SkillService service,Actor actor,String path,String version){return invoke(service,"file",new Class<?>[]{Actor.class,String.class,String.class,String.class},actor,"r1",path,version);}
    static byte[] archive(SkillService service,Actor actor,String version){return invoke(service,"packageBytes",new Class<?>[]{Actor.class,String.class,String.class},actor,"r1",version);}
    public static void main(String[] args)throws Exception{
        Assets assets=new Assets();Access access=new Access();
        ContentMapper mapper=(ContentMapper)Proxy.newProxyInstance(ContentMapper.class.getClassLoader(),new Class<?>[]{ContentMapper.class},(p,m,a)->{if(m.getName().equals("findContent")){check("skill".equals(a[0]),"仅Skill正文分类");return content.get(a[1]);}throw new AssertionError("意外存储操作 "+m.getName());});
        SkillService service=new SkillService(assets,access,new ContentData(mapper,null),null,null);
        var entries=new LinkedHashMap<String,byte[]>();entries.put("SKILL.md",utf8("---\nname: sample\ndescription: 示例技能\n---\n# 技能正文\n"));entries.put("references/中文.txt",utf8("中文正文\nhello"));entries.put("assets/data.bin",new byte[]{0,1,2});entries.put("bad-utf8.txt",new byte[]{(byte)0xc3,0x28});entries.put("empty.txt",new byte[0]);entries.put("large.txt",new byte[512*1024+1]);entries.put("limit.txt",utf8("a".repeat(512*1024)));entries.put("页面.html",utf8("<script>alert(1)</script>"));
        var first=prepare(service,assets,"r1",entries);assets.draft=first.version();
        var listing=files(service,VIEWER);check("SKILL.md".equals(listing.get("skillPath")),"默认manifest相对路径");check(first.version().equals(listing.get("versionId")),"文件列表绑定包版本");
        var listed=(List<?>)listing.get("files");check(listed.size()==entries.size(),"完整文件列表");check(listed.stream().anyMatch(v->v instanceof Map<?,?> m&&"references/中文.txt".equals(m.get("path"))&&((Number)m.get("size")).longValue()==entries.get("references/中文.txt").length),"中文路径和字节大小");
        check("中文正文\nhello".equals(file(service,VIEWER,"references/中文.txt",first.version()).get("content")),"UTF8中文正文");
        check(file(service,VIEWER,"SKILL.md",null).get("content").equals(new String(entries.get("SKILL.md"),StandardCharsets.UTF_8)),"manifest正文");
        check(Boolean.TRUE.equals(file(service,VIEWER,"empty.txt",null).get("previewable")),"空文本可预览");
        check(Boolean.TRUE.equals(file(service,VIEWER,"limit.txt",null).get("previewable")),"512KiB边界可预览");
        check("<script>alert(1)</script>".equals(file(service,VIEWER,"页面.html",null).get("content")),"HTML仅作文本返回");
        for(String path:List.of("assets/data.bin","bad-utf8.txt","large.txt")){var result=file(service,VIEWER,path,null);check(Boolean.FALSE.equals(result.get("previewable"))&&!result.containsKey("content")&&result.get("reason") instanceof String,"不可预览且不返回正文 "+path);}
        for(String path:List.of("../SKILL.md","/SKILL.md","source.zip","references/../SKILL.md","missing"))rejects("NOT_FOUND",()->file(service,VIEWER,path,first.version()));
        for(String user:List.of("use-only","edit-only","api-key:fixture")){Actor denied=new Actor(user,"拒绝用户",List.of(),List.of());rejects("PERMISSION_DENIED",()->files(service,denied));rejects("PERMISSION_DENIED",()->file(service,denied,"SKILL.md",null));rejects("PERMISSION_DENIED",()->archive(service,denied,null));}
        var foreign=prepare(service,assets,"r2",entries);rejects("PERMISSION_DENIED",()->file(service,VIEWER,"SKILL.md",foreign.version()));rejects("PERMISSION_DENIED",()->archive(service,VIEWER,foreign.version()));rejects("NOT_FOUND",()->file(service,VIEWER,"SKILL.md","unknown"));rejects("NOT_FOUND",()->archive(service,VIEWER,"unknown"));
        var newerEntries=new LinkedHashMap<>(entries);newerEntries.put("SKILL.md",utf8("---\nname: changed\ndescription: 新草稿\n---\nnew"));var second=prepare(service,assets,"r1",newerEntries);assets.draft=second.version();
        check(second.version().equals(files(service,VIEWER).get("versionId")),"列表采用新草稿");check(file(service,VIEWER,"SKILL.md",first.version()).get("content").equals(new String(entries.get("SKILL.md"),StandardCharsets.UTF_8)),"显式版本仍预览旧包");
        check(Arrays.equals(first.zip(),archive(service,VIEWER,first.version())),"显式原ZIP字节不变");check(Arrays.equals(second.zip(),service.packageBytes(VIEWER,"r1")),"兼容旧调用读取当前草稿ZIP");check(Arrays.equals(second.zip(),archive(service,VIEWER,null)),"无版本读取当前草稿ZIP");
        put(first.version()+"/SKILL.md",utf8("tampered"));rejects("SKILL_INTEGRITY_FAILED",()->file(service,VIEWER,"SKILL.md",first.version()));
        put(first.version()+"/source.zip",utf8("wrong zip"));rejects("SKILL_INTEGRITY_FAILED",()->archive(service,VIEWER,first.version()));
        var sizes=CapabilitySupport.object(second.metadata(),"sizes");Object originalSize=sizes.put("SKILL.md",0L);rejects("SKILL_INTEGRITY_FAILED",()->file(service,VIEWER,"SKILL.md",second.version()));sizes.put("SKILL.md",originalSize);
        content.get(second.version()+"/SKILL.md").sizeBytes=0;rejects("CONTENT_INTEGRITY_FAILED",()->file(service,VIEWER,"SKILL.md",second.version()));
        assets.draft="";rejects("NOT_FOUND",()->files(service,VIEWER));rejects("NOT_FOUND",()->archive(service,VIEWER,null));
        assets.type="TOOL";rejects("VALIDATION_FAILED",()->files(service,VIEWER));rejects("VALIDATION_FAILED",()->archive(service,VIEWER,first.version()));
        var controller=CapabilityController.class;
        var filesMethod=controller.getMethod("skillFiles",org.springframework.web.server.ServerWebExchange.class,String.class);
        check(Arrays.asList(filesMethod.getAnnotation(org.springframework.web.bind.annotation.GetMapping.class).value()).contains("/skills/{id}/files"),"文件列表HTTP映射");
        var fileMethod=controller.getMethod("skillFile",org.springframework.web.server.ServerWebExchange.class,String.class,String.class,String.class);
        check(fileMethod.getParameters()[2].getAnnotation(org.springframework.web.bind.annotation.RequestParam.class).required(),"单文件path必传");
        check(!fileMethod.getParameters()[3].getAnnotation(org.springframework.web.bind.annotation.RequestParam.class).required(),"单文件versionId可省略");
        var archiveMethod=controller.getMethod("skillPackage",org.springframework.web.server.ServerWebExchange.class,String.class,String.class);
        check(!archiveMethod.getParameters()[2].getAnnotation(org.springframework.web.bind.annotation.RequestParam.class).required(),"ZIP版本参数向后兼容");
        System.out.println("SKILL_PREVIEW_PASSED checks="+checks+" database=NOT_CONNECTED http=NOT_EXECUTED authorization_sources=STUBBED");
    }
}
