package com.shenzhenenergy.newplatform.capabilities;

import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.identity.ExecutionScope;
import com.shenzhenenergy.newplatform.knowledge.FileService;
import com.shenzhenenergy.newplatform.operations.OperationAudit;
import com.shenzhenenergy.newplatform.operations.OperationAuditService;
import com.shenzhenenergy.newplatform.persistence.assets.AssetData;
import com.shenzhenenergy.newplatform.persistence.storage.ContentData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

/** 维护人员上传固定脚本的不可变版本，模型只能提供Schema参数，不能指定入口。 */
@Service
public class ScriptService {
    private static final Logger LOG=LoggerFactory.getLogger(ScriptService.class);
    /** stdout和stderr各自最多收集2MiB，超限时立即停止该次脚本，禁止无限落盘。 */
    private static final int OUTPUT_LIMIT_BYTES=2*1024*1024;
    private final AssetData store;private final AccessService access;private final FileService files;private final ContentData content;
    private final OperationAuditService audit;
    /** 固定正文只从数据库读取，执行时才创建一次性入口。 */
    public ScriptService(AssetData store, AccessService access, FileService files, ContentData content, OperationAuditService audit) {
        this.store = store;
        this.access = access;
        this.files = files;
        this.content = content;
        this.audit = audit;
    }
    /** 创建固定代码版本并更新资源草稿；发布仍复用统一资源发布接口。 */
    public Map<String,Object> createVersion(Actor actor,String resourceId,byte[] content,Map<String,Object> metadata) {
        access.require(actor,resourceId,"EDIT");var resource=store.getResource(resourceId);
        if(!"SCRIPT".equals(resource.data().get("type")))throw CapabilitySupport.error(422,"VALIDATION_FAILED","只能给SCRIPT资源上传脚本");
        String interpreter=CapabilitySupport.text(metadata,"interpreter","python3");
        if(!Set.of("python3","node","bash").contains(interpreter))throw CapabilitySupport.error(422,"VALIDATION_FAILED","仅支持python3/node/bash固定入口");
        if(content.length==0||content.length>4*1024*1024)throw CapabilitySupport.error(422,"VALIDATION_FAILED","脚本须为1字节至4MiB");
        var schema=CapabilitySupport.object(metadata,"argumentsSchema");if(schema.isEmpty())throw CapabilitySupport.error(422,"VALIDATION_FAILED","必须提供argumentsSchema");
        String versionId=UUID.randomUUID().toString(),hash=CapabilitySupport.hash(content);String relative=versionId+"/main."+(interpreter.equals("python3")?"py":interpreter.equals("node")?"js":"sh");
        var version=new LinkedHashMap<String,Object>();version.put("id",versionId);version.put("resourceId",resourceId);version.put("path",relative);version.put("sha256",hash);version.put("interpreter",interpreter);version.put("argumentsSchema",schema);version.put("argumentOrder",CapabilitySupport.strings(metadata,"argumentOrder"));version.put("createdAt",Instant.now().toString());
        store.locked("resource:" + resourceId, () -> {
            var current = store.getResource(resourceId);
            this.content.create("script", relative, content);
            store.createScriptVersion(versionId, actor.userId(), resourceId, version);
            var draft = new LinkedHashMap<>(current.data());
            var config = new LinkedHashMap<>(CapabilitySupport.object(draft, "config"));
            config.put("kind", "SCRIPT");
            config.put("scriptVersionId", versionId);
            config.put("argumentsSchema", schema);
            draft.put("config", config);
            var saved = store.saveResource(resourceId, current.ownerId(), resourceId, draft);
            audit.success(actor, "SCRIPT_VERSION_UPLOADED", OperationAudit.success(actor, OperationAudit.Target.resource(saved))
                    .withMaintenance(new OperationAudit.Maintenance(versionId, null)));
            return null;
        });
        return Map.of("version",version,"resourceId",resourceId,"status","DRAFT","message","固定脚本已保存，请通过资源发布启用该版本");
    }
    /** 从运行快照选择已发布版本，校验哈希后以参数数组启动固定解释器。 */
    public Map<String,Object> execute(ExecutionScope scope,String resourceId,Map<String,Object> config,Map<String,Object> args) {
        return execute(scope,resourceId,config,args,(type,payload)->{});
    }
    /** 成果逐个保存后立即发布，后续成果失败也不丢失先前已完成的文件。 */
    public Map<String,Object> execute(ExecutionScope scope,String resourceId,Map<String,Object> config,Map<String,Object> args,
                                      BiConsumer<String,Map<String,Object>> events) {
        String versionId=CapabilitySupport.text(config,"scriptVersionId");if(versionId.isBlank())throw CapabilitySupport.error(503,"DEPENDENCY_NOT_CONFIGURED","未发布固定脚本版本");
        var version=store.getScriptVersion(versionId).data();if(!resourceId.equals(version.get("resourceId")))throw CapabilitySupport.error(403,"PERMISSION_DENIED","脚本版本不属于当前资源");CapabilitySupport.schema(CapabilitySupport.object(version,"argumentsSchema"),args);
        Path working=files.workingDirectory(scope.runId()).resolve("script-"+UUID.randomUUID()).normalize();
        try(var materialized=materialize(version)){
        Path entry=materialized.entry();Process process=null;ExecutorService readers=null;Future<byte[]> stdout=null,stderr=null;var outputLimited=new AtomicBoolean();
        try {
            Files.createDirectories(working);List<String> command=new ArrayList<>();command.add(CapabilitySupport.text(version,"interpreter"));command.add(entry.toString());
            // 参数顺序由维护人员固定；未配置顺序时只传一个JSON对象，不拼接shell文本。
            var order=CapabilitySupport.strings(version,"argumentOrder");if(order.isEmpty())command.add(CapabilitySupport.json(args));else for(String key:order)command.add(args.get(key) instanceof String s?s:CapabilitySupport.json(args.get(key)));
            ProcessBuilder builder=new ProcessBuilder(command).directory(working.toFile());
            builder.environment().keySet().removeIf(k->!Set.of("PATH","LANG","LC_ALL","TMPDIR","SYSTEMROOT","WINDIR").contains(k));
            process=builder.start();Process active=process;long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(CapabilitySupport.seconds(config));
            // 两个流同时读取以避免管道互锁；仅保留有界内存，不把未受限输出重定向到磁盘。
            readers=Executors.newFixedThreadPool(2,task->{var thread=new Thread(task,"capability-script-output");thread.setDaemon(true);return thread;});
            stdout=readers.submit(()->collect(active.getInputStream(),active,outputLimited));stderr=readers.submit(()->collect(active.getErrorStream(),active,outputLimited));
            if(!process.waitFor(CapabilitySupport.seconds(config),TimeUnit.SECONDS)){stop(process);throw CapabilitySupport.error(504,"TIMEOUT","固定脚本执行超时");}
            if(outputLimited.get())throw CapabilitySupport.error(502,"OUTPUT_LIMIT","脚本stdout或stderr超过2MiB，已终止执行");
            byte[] output=stdout.get(Math.max(1,deadline-System.nanoTime()),TimeUnit.NANOSECONDS);stderr.get(Math.max(1,deadline-System.nanoTime()),TimeUnit.NANOSECONDS);
            if(outputLimited.get())throw CapabilitySupport.error(502,"OUTPUT_LIMIT","脚本stdout或stderr超过2MiB，已终止执行");
            if(process.exitValue()!=0)throw CapabilitySupport.error(502,"SCRIPT_FAILED","固定脚本退出码 "+process.exitValue());
            var result=new LinkedHashMap<>(CapabilitySupport.parse(new String(output,StandardCharsets.UTF_8)));List<Map<String,Object>> artifacts=new ArrayList<>();
            if(result.get("artifacts") instanceof List<?> list)for(Object item:list){
                if(!(item instanceof Map<?,?> m))throw CapabilitySupport.error(502,"SCRIPT_OUTPUT_INVALID","成果清单格式错误");
                String path=Objects.toString(m.get("path"),"");Path file=CapabilitySupport.within(working,path);
                if(Files.isSymbolicLink(file)||!Files.isRegularFile(file)||!file.toRealPath().startsWith(working.toRealPath()))throw CapabilitySupport.error(502,"SCRIPT_OUTPUT_INVALID","成果路径无效");
                if(Files.size(file)>32*1024*1024)throw CapabilitySupport.error(502,"SCRIPT_OUTPUT_INVALID","单个成果超过32MiB");
                Map<String,Object> artifact=files.createArtifact(scope,Objects.toString(m.get("name"),file.getFileName().toString()),Objects.toString(m.get("mimeType"),""),Files.readAllBytes(file));
                artifacts.add(artifact);
                events.accept("artifact.ready",Map.of("file",artifact));
            }
            result.put("artifacts",artifacts);result.put("scriptVersionId",versionId);return result;
        }catch(com.shenzhenenergy.newplatform.core.ApiException e){throw e;}catch(InterruptedException e){Thread.currentThread().interrupt();if(process!=null)stop(process);throw CapabilitySupport.error(409,"CANCELLED","脚本执行已取消");}catch(TimeoutException e){if(process!=null)stop(process);throw CapabilitySupport.error(504,"TIMEOUT","固定脚本输出收集超时");}catch(Exception e){if(outputLimited.get())throw CapabilitySupport.error(502,"OUTPUT_LIMIT","脚本stdout或stderr超过2MiB，已终止执行");throw CapabilitySupport.error(502,"SCRIPT_FAILED","脚本执行失败（"+e.getClass().getSimpleName()+"）");}
        finally{
            if(process!=null){if(process.isAlive())stop(process);try{process.getInputStream().close();process.getErrorStream().close();process.getOutputStream().close();}catch(java.io.IOException ignored){}}
            if(stdout!=null)stdout.cancel(true);if(stderr!=null)stderr.cancel(true);if(readers!=null)readers.shutdownNow();
            cleanup(working);
        }
        }
    }
    /** 核验数据库正文后物化临时入口；调用者须在子进程或MCP关闭后释放。 */
    public MaterializedScript materialize(Map<String,Object> version) {
        byte[] bytes=content.require("script",CapabilitySupport.text(version,"path"));
        if(!CapabilitySupport.hash(bytes).equals(version.get("sha256")))throw CapabilitySupport.error(409,"SCRIPT_INTEGRITY_FAILED","固定脚本正文完整性校验失败");
        Path directory=null;
        try {directory=Files.createTempDirectory("platform-script-");Path entry=CapabilitySupport.within(directory,CapabilitySupport.text(version,"path"));Files.createDirectories(entry.getParent());Files.write(entry,bytes,StandardOpenOption.CREATE_NEW);return new MaterializedScript(directory,entry);}
        catch(RuntimeException e){if(directory!=null)cleanup(directory);throw e;}
        catch(java.io.IOException e){if(directory!=null)cleanup(directory);throw CapabilitySupport.error(503,"DEPENDENCY_NOT_CONFIGURED","无法创建固定脚本临时入口");}
    }
    /** 每次执行独占正文副本，关闭不触碰数据库中的不可变版本。 */
    public static final class MaterializedScript implements AutoCloseable {
        private final Path directory;private final Path entry;
        private MaterializedScript(Path directory,Path entry){this.directory=directory;this.entry=entry;}
        public Path entry(){return entry;}
        @Override public void close(){cleanup(directory);}
    }
    /** 读取期间逐块计数；超限不再缓存或落盘，立即终止该次脚本及其子进程。 */
    private static byte[] collect(InputStream input,Process process,AtomicBoolean limited)throws java.io.IOException{
        try(input;var output=new ByteArrayOutputStream()){
            byte[] buffer=new byte[8192];for(int count;(count=input.read(buffer))!=-1;){if(count>OUTPUT_LIMIT_BYTES-output.size()){limited.set(true);stop(process);break;}output.write(buffer,0,count);}return output.toByteArray();
        }
    }
    /** 成果已由FileService独立持久化，成功或失败都删除本次唯一工作子目录，不跟随符号链接。 */
    private static void cleanup(Path working){
        if(!Files.exists(working,LinkOption.NOFOLLOW_LINKS))return;
        try(var paths=Files.walk(working)){for(Path path:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(path);}
        catch(java.io.IOException e){LOG.warn("固定脚本临时目录清理失败 path={} errorType={} reason={}",working,e.getClass().getName(),e.getMessage(),e);}
    }
    private static void stop(Process p){p.descendants().forEach(ProcessHandle::destroyForcibly);p.destroyForcibly();}
}
