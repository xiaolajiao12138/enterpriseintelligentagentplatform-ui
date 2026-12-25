package com.shenzhenenergy.newplatform.capabilities;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.SecretService;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.identity.ExecutionScope;
import com.shenzhenenergy.newplatform.operations.OperationAudit;
import com.shenzhenenergy.newplatform.operations.OperationAuditService;
import com.shenzhenenergy.newplatform.persistence.assets.AssetData;
import io.agentscope.core.tool.mcp.McpClientBuilder;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/** 使用官方MCP SDK完成初始化、发现与调用；每次操作持有独立会话并关闭传输资源。 */
@Service
public class McpService {
    private final AssetData store;private final AccessService access;private final SecretService secrets;private final ScriptService scripts;
    private final OperationAuditService audit;
    /** 注入资源、权限与固定脚本执行入口。 */
    public McpService(AssetData store, AccessService access, SecretService secrets, ScriptService scripts, OperationAuditService audit) {
        this.store = store;
        this.access = access;
        this.secrets = secrets;
        this.scripts = scripts;
        this.audit = audit;
    }
    /** 维护者真实发现工具并保存草稿快照，统一资源发布后才影响新运行。 */
    public Map<String,Object> discover(Actor actor,String id){
        access.require(actor,id,"EDIT");var resource=store.getResource(id);if(!"MCP".equals(resource.data().get("type")))throw CapabilitySupport.error(422,"VALIDATION_FAILED","资源不是MCP");
        var config=CapabilitySupport.object(resource.data(),"config");
        if("STDIO".equals(config.get("transport"))){var v=store.getScriptVersion(CapabilitySupport.text(config,"scriptVersionId"));access.require(actor,v.resourceId(),"EDIT");}
        List<Map<String,Object>> found;
        try(var session=client(id,config,actor)){
            var client=session.client();
            client.initialize().block(Duration.ofSeconds(CapabilitySupport.seconds(config)));var tools=client.listTools().block(Duration.ofSeconds(CapabilitySupport.seconds(config)));
            if(tools==null)throw CapabilitySupport.error(502,"MCP_PROTOCOL_ERROR","MCP未返回工具列表");
            found=tools.stream().map(t->store.map(t)).toList();
        }catch(ApiException e){throw e;}catch(Exception e){throw failure(e);}
        store.locked("resource:" + id, () -> {
            var current = store.getResource(id);
            if (current.version() != resource.version())
                throw CapabilitySupport.error(409, "VERSION_CONFLICT", "MCP配置已变更，请重新发现工具");
            var draft = new LinkedHashMap<>(current.data());
            var updated = new LinkedHashMap<>(config);
            updated.put("tools", found);
            draft.put("config", updated);
            var saved = store.saveResource(id, current.ownerId(), id, draft);
            audit.success(actor, "MCP_TOOLS_DISCOVERED", OperationAudit.success(actor, OperationAudit.Target.resource(saved))
                    .withMaintenance(new OperationAudit.Maintenance(null, found.size())));
            return null;
        });
        return Map.of("resourceId",id,"tools",found,"status","DRAFT","message","发现结果已保存到草稿，请选择allowedTools并发布");
    }
    /** 调用已发布工具快照，禁止模型发现或执行未绑定工具以及外部写入能力。 */
    public Map<String,Object> invoke(ExecutionScope scope,String id,Map<String,Object> args){
        access.requireUse(scope,id);var c=CapabilitySupport.object(CapabilitySupport.resource(scope,id),"config");
        if("STDIO".equals(c.get("transport"))){String version=CapabilitySupport.text(c,"scriptVersionId");var v=store.getScriptVersion(version);access.requireUse(scope,v.resourceId());if(!version.equals(CapabilitySupport.object(CapabilitySupport.resource(scope,v.resourceId()),"config").get("scriptVersionId")))throw CapabilitySupport.error(403,"PERMISSION_DENIED","Stdio版本不属于绑定SCRIPT发布快照");}
        String name=CapabilitySupport.text(args,"toolName");
        if(!Boolean.TRUE.equals(c.get("readOnly")))throw CapabilitySupport.error(422,"VALIDATION_FAILED","MCP必须由维护者确认只读业务性质");
        if(!CapabilitySupport.strings(c,"allowedTools").contains(name))throw CapabilitySupport.error(403,"PERMISSION_DENIED","MCP工具不在已发布允许列表");
        var tool=snapshotTools(c).stream().filter(t->name.equals(t.get("name"))).findFirst().orElseThrow(()->CapabilitySupport.error(404,"TOOL_NOT_FOUND","已发布MCP快照未发现该工具"));
        // 先覆盖维护者明确映射的身份参数，再按远端Schema校验，模型不能伪造同名身份。
        var input=trustedArguments(c,scope.actor(),CapabilitySupport.object(args,"arguments"));CapabilitySupport.schema(CapabilitySupport.object(tool,"inputSchema"),input);
        try(var session=client(id,c,scope.actor())){
            var client=session.client();
            client.initialize().block(Duration.ofSeconds(CapabilitySupport.seconds(c)));
            // 只使用发布Schema调用，不因远端工具列表改变而新增模型能力。
            var result=client.callTool(name,input).block(Duration.ofSeconds(CapabilitySupport.seconds(c)));
            if(result==null)throw CapabilitySupport.error(502,"MCP_PROTOCOL_ERROR","MCP返回空结果");
            var mapped=store.map(result);if(Boolean.TRUE.equals(mapped.get("isError")))throw CapabilitySupport.error(502,"MCP_TOOL_FAILED","远端MCP工具返回isError");
            return Map.of("toolName",name,"result",mapped);
        }catch(ApiException e){throw e;}catch(Exception e){throw failure(e);}
    }
    @SuppressWarnings("unchecked") static List<Map<String,Object>> snapshotTools(Map<String,Object> c){Object value=c.get("tools");return value instanceof List<?> l?l.stream().filter(v->v instanceof Map<?,?>).map(v->(Map<String,Object>)v).toList():List.of();}
    private ManagedClient client(String id,Map<String,Object> c,Actor actor){
        var builder=McpClientBuilder.create("platform-"+id+"-"+UUID.randomUUID()).timeout(Duration.ofSeconds(CapabilitySupport.seconds(c))).initializationTimeout(Duration.ofSeconds(Math.min(30,CapabilitySupport.seconds(c)))).propagateMeta(false);
        String transport=CapabilitySupport.text(c,"transport","STREAMABLE_HTTP");
        ScriptService.MaterializedScript script=null;
        try{
        switch(transport){
            case "STREAMABLE_HTTP","HTTP" -> builder.streamableHttpTransport(CapabilitySupport.httpUri(CapabilitySupport.text(c,"url")).toString());
            case "SSE" -> builder.sseTransport(CapabilitySupport.httpUri(CapabilitySupport.text(c,"url")).toString());
            case "STDIO" -> {
                // Stdio只能启动维护人员上传的固定发布文件，模型和普通调用者均不能更改命令/参数。
                String versionId=CapabilitySupport.text(c,"scriptVersionId");if(versionId.isBlank())throw CapabilitySupport.error(503,"DEPENDENCY_NOT_CONFIGURED","Stdio未配置固定脚本版本");
                var v=store.getScriptVersion(versionId).data();script=scripts.materialize(v);var argv=new ArrayList<String>();argv.add(script.entry().toString());argv.addAll(CapabilitySupport.strings(c,"arguments"));
                var env=new HashMap<String,String>();CapabilitySupport.object(c,"environmentRefs").forEach((key,ref)->env.put(key,secrets.resolve(String.valueOf(ref))));
                trustedIdentity(c,actor,"env").forEach((key,value)->env.put(key,identityText(value)));builder.stdioTransport(CapabilitySupport.text(v,"interpreter"),argv,env);
            }
            default -> throw CapabilitySupport.error(422,"VALIDATION_FAILED","未知MCP传输协议");
        }
        if(!transport.equals("STDIO")){
            // Header名不区分大小写，使用单一值覆盖，避免静态配置与可信身份形成重复头。
            var headers=new TreeMap<String,String>(String.CASE_INSENSITIVE_ORDER);
            CapabilitySupport.object(c,"headers").forEach((key,value)->{if(Set.of("authorization","cookie","x-user-id","x-tenant-id").contains(key.toLowerCase(Locale.ROOT)))throw CapabilitySupport.error(422,"VALIDATION_FAILED","MCP身份凭证必须使用credentialRef");headers.put(key,String.valueOf(value));});
            String credential=secrets.resolve(CapabilitySupport.text(c,"credentialRef"));if(!credential.isBlank())headers.put("Authorization",CapabilitySupport.text(c,"credentialPrefix","Bearer ")+credential);
            trustedIdentity(c,actor,"header").forEach((key,value)->headers.put(key,identityText(value)));headers.forEach(builder::header);
        }
        var versions=CapabilitySupport.strings(c,"protocolVersions");if(!versions.isEmpty())builder.protocolVersions(versions.toArray(String[]::new));
        var client=builder.buildAsync().doOnDiscard(McpClientWrapper.class,McpClientWrapper::close).block(Duration.ofSeconds(30));
        if(client==null)throw CapabilitySupport.error(502,"MCP_PROTOCOL_ERROR","MCP未创建客户端");return new ManagedClient(client,script);
        }catch(RuntimeException|Error e){if(script!=null)script.close();throw e;}
    }
    /** 先关闭SDK会话及子进程，再删除本次Stdio固定入口；失败和取消走同一释放路径。 */
    private record ManagedClient(McpClientWrapper client,ScriptService.MaterializedScript script) implements AutoCloseable{
        @Override public void close(){try{client.close();}finally{if(script!=null)script.close();}}
    }
    /** 仅按维护者显式映射使用可信Actor；未配置时允许公共资料继续采用服务凭证。 */
    private Map<String,Object> trustedArguments(Map<String,Object> c,Actor actor,Map<String,Object> input){
        var result=new LinkedHashMap<>(input);result.putAll(trustedIdentity(c,actor,"arguments"));return result;
    }
    private Map<String,Object> trustedIdentity(Map<String,Object> c,Actor actor,String destination){
        var result=new LinkedHashMap<String,Object>();String transport=CapabilitySupport.text(c,"transport","STREAMABLE_HTTP");
        for(var item:CapabilitySupport.object(c,"identityMapping").entrySet()){
            if(!(item.getValue() instanceof Map<?,?>))throw CapabilitySupport.error(422,"VALIDATION_FAILED","identityMapping规则必须为对象");
            var rule=CapabilitySupport.object(CapabilitySupport.object(c,"identityMapping"),item.getKey());String location=CapabilitySupport.text(rule,"in","arguments");
            if(!Set.of("header","env","arguments").contains(location)||("header".equals(location)&&"STDIO".equals(transport))||("env".equals(location)&&!"STDIO".equals(transport)))throw CapabilitySupport.error(422,"VALIDATION_FAILED","MCP身份映射仅支持HTTP header、Stdio env或工具arguments");
            Object value=switch(item.getKey()){case "userId"->actor.userId();case "orgIds"->actor.orgIds();default->throw CapabilitySupport.error(422,"VALIDATION_FAILED","身份映射仅支持userId/orgIds");};
            if(destination.equals(location))result.put(CapabilitySupport.text(rule,"name",item.getKey()),value);
        }
        return result;
    }
    private static String identityText(Object value){return value instanceof String s?s:CapabilitySupport.json(value);}
    private static ApiException failure(Exception e){boolean timeout=e instanceof java.util.concurrent.TimeoutException||String.valueOf(e.getMessage()).contains("Timeout");return CapabilitySupport.error(timeout?504:502,timeout?"TIMEOUT":"MCP_PROTOCOL_ERROR","MCP连接或协议调用失败（"+e.getClass().getSimpleName()+"）");}
}
