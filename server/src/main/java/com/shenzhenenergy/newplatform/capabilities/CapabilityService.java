package com.shenzhenenergy.newplatform.capabilities;

import com.fasterxml.jackson.databind.JsonNode;
import com.networknt.schema.AbsoluteIri;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.dialect.Dialects;
import com.networknt.schema.resource.ClasspathResourceLoader;
import com.networknt.schema.resource.InputStreamSource;
import com.networknt.schema.resource.SchemaLoader;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.ExecutionScope;
import com.shenzhenenergy.newplatform.runtime.UsageService;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.skill.repository.AgentSkillRepository;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

/** 统一已发布能力调用入口，为AgentScope提供原生工具和原生Skill仓库。 */
@Service
public class CapabilityService {
    private final AccessService access;private final CapabilityHttpClient http;private final ScriptService scripts;private final SkillService skills;private final McpService mcp;private final UsageService usage;private final Map<String,JavaQueryTool> javaTools;
    private final HttpRequestService httpRequests;
    /** 注入各真实能力适配器，工具本身不重新实现Agent循环。 */
    public CapabilityService(AccessService access,CapabilityHttpClient http,ScriptService scripts,SkillService skills,McpService mcp,UsageService usage,List<JavaQueryTool> javaTools){
        this(access,http,scripts,skills,mcp,usage,javaTools,null);
    }
    @Autowired
    public CapabilityService(AccessService access,CapabilityHttpClient http,ScriptService scripts,SkillService skills,McpService mcp,UsageService usage,List<JavaQueryTool> javaTools,HttpRequestService httpRequests){
        this.access=access;this.http=http;this.scripts=scripts;this.skills=skills;this.mcp=mcp;this.usage=usage;this.httpRequests=httpRequests;var registered=new LinkedHashMap<String,JavaQueryTool>();for(var tool:javaTools)if(registered.putIfAbsent(tool.handlerId(),tool)!=null)throw new IllegalStateException("Java查询注册名重复："+tool.handlerId());this.javaTools=Map.copyOf(registered);
    }
    /** 以服务端运行范围验证并调用固定资源，只接受业务参数。 */
    public Map<String,Object> invoke(ExecutionScope scope,String resourceId,Map<String,Object> arguments){
        return invoke(scope,resourceId,arguments,(type,payload)->{});
    }
    /** Agent 与流程传入当前 Run 的事件接收器，固定脚本成果复用同一发布链路。 */
    public Map<String,Object> invoke(ExecutionScope scope,String resourceId,Map<String,Object> arguments,BiConsumer<String,Map<String,Object>> events){
        // 资源仍使用Run冻结快照，身份则按当前成员关系刷新，避免调岗后向下游传递旧组织。
        scope=access.currentScope(scope);
        var r=CapabilitySupport.resource(scope,resourceId);
        var c=CapabilitySupport.object(r,"config");
        String httpRequestId = "TOOL".equals(r.get("type")) && "HTTP_REQUEST".equals(c.get("kind"))
                ? CapabilitySupport.text(c,"httpRequestId") : null;
        if (httpRequestId == null) access.requireUse(scope,resourceId);
        else access.requireUses(scope,List.of(resourceId,httpRequestId));
        long start=System.nanoTime();
        try{
            // 历史发布快照也先检查配置，禁止调用下游后才发现非法Schema或外部引用。
            Schema outputValidator="TOOL".equals(r.get("type"))?outputValidator(c):null;
            if ("TOOL".equals(CapabilitySupport.text(r, "type")) && "KNOWLEDGE_POLICY".equals(CapabilitySupport.text(c, "kind")))
                throw CapabilitySupport.error(403, "POLICY_RESOURCE_ONLY", "知识策略资源只能用于知识库策略绑定");
            Map<String,Object> result=switch(CapabilitySupport.text(r,"type")){
                case "MCP" -> mcp.invoke(scope,resourceId,arguments);
                case "SCRIPT" -> scripts.execute(scope,resourceId,c,ToolInputSchema.arguments(argumentSchema(scope,r,c),arguments),events);
                case "TOOL" -> {
                    if("SCRIPT".equals(c.get("kind"))){String scriptId=CapabilitySupport.text(c,"scriptId");access.requireUse(scope,scriptId);yield scripts.execute(scope,scriptId,CapabilitySupport.object(CapabilitySupport.resource(scope,scriptId),"config"),ToolInputSchema.arguments(argumentSchema(scope,r,c),arguments),events);}
                    if("JAVA".equals(c.get("kind")))yield javaQuery(scope,c,arguments);
                    if("WEB_SEARCH".equals(c.get("kind")))yield WebSearchService.execute(http,scope,c,arguments);
                    if("HTTP_REQUEST".equals(c.get("kind"))) {
                        yield httpRequests.execute(scope,httpRequestId,arguments,"tool").result();
                    }
                    if(!"HTTP".equals(c.get("kind")))throw CapabilitySupport.error(422,"NOT_IMPLEMENTED","未配置支持的真实工具类型");yield http(scope,c,arguments);
                }
                case "SKILL" -> throw CapabilitySupport.error(422,"SKILL_REQUIRES_AGENT","Skill请由Harness原生load_skill_through_path加载，不直接模拟执行");
                default -> throw CapabilitySupport.error(422,"VALIDATION_FAILED","资源不是可调用能力");
            };
            // 未配置输出Schema的既有工具沿用原行为；配置后校验调用者实际接收的完整结果对象。
            if(outputValidator!=null){
                List<com.networknt.schema.Error> errors;
                try{errors=outputValidator.validate(CapabilitySupport.JSON.valueToTree(result));}
                catch(RuntimeException e){throw CapabilitySupport.error(422,"VALIDATION_FAILED","工具输出Schema配置无效");}
                if(!errors.isEmpty())throw CapabilitySupport.error(502,"DOWNSTREAM_RESPONSE_INVALID","工具结果不符合已发布输出Schema");
            }
            usage.audit(scope,"CAPABILITY_SUCCEEDED",resourceId,auditDetails(r,c,arguments,start,""));return result;
        }catch(RuntimeException e){var details=auditDetails(r,c,arguments,start,e instanceof ApiException api?api.code():"CAPABILITY_INTERNAL_ERROR");details.put("errorType",e.getClass().getSimpleName());usage.audit(scope,"CAPABILITY_FAILED",resourceId,details);throw e;}
    }
    /** 发布前校验工具配置中的可选输出Schema；缺省/空对象保持不启用，非法配置明确失败。 */
    public static void validateOutputSchema(Map<String,Object> config){outputValidator(config);}
    static Schema outputValidator(Map<String,Object> config){
        Object value=config.get("outputSchema");if(value==null)return null;
        if(!(value instanceof Map<?,?> schema))throw CapabilitySupport.error(422,"VALIDATION_FAILED","工具输出Schema必须为对象");
        if(schema.isEmpty())return null;checkOutputSchemaReferences(schema);
        try{
            // 固定应用类加载器读取内置元Schema，避免异步线程TCCL无法访问Boot依赖；仍关闭所有远程抓取。
            var classpath=new ClasspathResourceLoader(()->CapabilityService.class.getClassLoader());
            var loader=new SchemaLoader(SchemaLoader.builder().fetchRemoteResources(false).build()){
                /** 内置元Schema在自定义资源列表前加载，因此在该入口固定应用类加载器。 */
                @Override protected InputStreamSource getClasspathResource(AbsoluteIri iri){return classpath.getResource(iri);}
            };
            var registry=SchemaRegistry.withDefaultDialect(Dialects.getDraft202012(),builder->builder.schemaLoader(loader));
            JsonNode node=CapabilitySupport.JSON.valueToTree(schema);
            var meta=registry.getSchema(SchemaLocation.of("https://json-schema.org/draft/2020-12/schema"));
            if(!meta.validate(node).isEmpty())throw CapabilitySupport.error(422,"VALIDATION_FAILED","工具输出Schema不符合Draft 2020-12规范");
            Schema compiled=registry.getSchema(node);compiled.initializeValidators();return compiled;
        }catch(ApiException e){throw e;}catch(RuntimeException e){throw CapabilitySupport.error(422,"VALIDATION_FAILED","工具输出Schema配置无效");}
    }
    private static void checkOutputSchemaReferences(Object value){
        if(!(value instanceof Map<?,?> map))return;
        for(var entry:map.entrySet()){
            String key=String.valueOf(entry.getKey());
            if(Set.of("$ref","$dynamicRef","$recursiveRef").contains(key)&&(!(entry.getValue() instanceof String ref)||!ref.startsWith("#")))throw CapabilitySupport.error(422,"VALIDATION_FAILED","工具输出Schema仅支持文档内引用");
            if("$schema".equals(key)&&!Set.of("https://json-schema.org/draft/2020-12/schema","https://json-schema.org/draft/2020-12/schema#").contains(String.valueOf(entry.getValue())))throw CapabilitySupport.error(422,"VALIDATION_FAILED","工具输出Schema仅支持Draft 2020-12");
            // 仅遍历规范定义的子Schema，不能把properties中的字段名或default/examples正文误当引用关键字。
            if(Set.of("properties","patternProperties","$defs","dependentSchemas","definitions","dependencies").contains(key)&&entry.getValue() instanceof Map<?,?> schemas)schemas.values().forEach(CapabilityService::checkOutputSchemaReferences);
            else if(Set.of("allOf","anyOf","oneOf","prefixItems").contains(key)&&entry.getValue() instanceof Collection<?> schemas)schemas.forEach(CapabilityService::checkOutputSchemaReferences);
            else if(Set.of("additionalProperties","unevaluatedProperties","propertyNames","items","additionalItems","unevaluatedItems","contains","not","if","then","else","contentSchema").contains(key))checkOutputSchemaReferences(entry.getValue());
        }
    }
    private Map<String,Object> auditDetails(Map<String,Object> resource,Map<String,Object> config,Map<String,Object> arguments,long start,String errorCode){
        // 审计保留能力定位与稳定错误码，不记录业务参数、凭证或结果正文。
        String type=CapabilitySupport.text(resource,"type");String toolName="MCP".equals(type)?CapabilitySupport.text(arguments,"toolName"):CapabilitySupport.text(config,"handlerId",CapabilitySupport.text(resource,"name"));
        var details=new LinkedHashMap<String,Object>();details.put("resourceType",type);details.put("toolName",toolName);details.put("errorCode",errorCode);details.put("durationMs",(System.nanoTime()-start)/1_000_000);return details;
    }
    /** 列出本次构建真实注册的只读Java查询和参数Schema，供维护者配置handlerId。 */
    public List<Map<String,Object>> javaTools(){return javaTools.values().stream().sorted(Comparator.comparing(JavaQueryTool::handlerId)).map(tool->Map.<String,Object>of("handlerId",tool.handlerId(),"name",tool.name(),"description",tool.description(),"inputSchema",tool.inputSchema())).toList();}
    public void validateCreationConfig(Map<String,Object> config){
        String kind=CapabilitySupport.text(config,"kind");
        if(!Set.of("HTTP","JAVA","SCRIPT","WEB_SEARCH").contains(kind))throw CapabilitySupport.error(422,"VALIDATION_FAILED","工具类型须为HTTP/JAVA/SCRIPT/WEB_SEARCH");
        if(!Boolean.TRUE.equals(config.get("readOnly")))throw CapabilitySupport.error(422,"VALIDATION_FAILED","须明确确认工具只读业务性质");
        if(ToolInputSchema.configured(config,Map.of()).isEmpty())throw CapabilitySupport.error(422,"VALIDATION_FAILED","工具缺少真实输入Schema");
        validateOutputSchema(config);CapabilitySupport.seconds(config);
        if("JAVA".equals(kind))ToolInputSchema.documented(javaHandler(config).inputSchema(),config);
        if("WEB_SEARCH".equals(kind))WebSearchService.validateConfig(config);
        if("HTTP".equals(kind)){
            CapabilitySupport.httpUri(CapabilitySupport.text(config,"url").replaceAll("\\{[A-Za-z0-9_]+\\}","preview"));
            if(!Set.of("GET","HEAD","POST","PUT","PATCH","DELETE","OPTIONS").contains(CapabilitySupport.text(config,"method").toUpperCase(Locale.ROOT)))throw CapabilitySupport.error(422,"VALIDATION_FAILED","HTTP方法无效");
            for(var value:CapabilitySupport.object(config,"parameterMapping").values())if(!Set.of("query","body","path").contains(CapabilitySupport.text(CapabilitySupport.object(Map.of("rule",value),"rule"),"in")))throw CapabilitySupport.error(422,"VALIDATION_FAILED","工具仅支持query/body/path参数映射");
        }
    }
    private JavaQueryTool javaHandler(Map<String,Object> config){var handler=javaTools.get(CapabilitySupport.text(config,"handlerId"));if(handler==null)throw CapabilitySupport.error(404,"TOOL_NOT_FOUND","未注册该Java只读查询");return handler;}
    private Map<String,Object> javaQuery(ExecutionScope scope,Map<String,Object> config,Map<String,Object> arguments){var handler=javaHandler(config);return handler.query(scope,ToolInputSchema.arguments(ToolInputSchema.documented(handler.inputSchema(),config),arguments));}
    private Map<String,Object> http(ExecutionScope scope,Map<String,Object> c,Map<String,Object> arguments){
        if(!Boolean.TRUE.equals(c.get("readOnly")))throw CapabilitySupport.error(422,"VALIDATION_FAILED","HTTP工具必须由维护者确认只读业务性质，不能按HTTP方法推断");
        Map<String,Object> schema=ToolInputSchema.configured(c,Map.of());
        if(schema.isEmpty())throw CapabilitySupport.error(422,"VALIDATION_FAILED","能力缺少参数Schema");
        arguments=ToolInputSchema.arguments(schema,arguments);
        // 维护者URL可以包含受控路径模板；先替换编码参数，再校验最终HTTP地址。
        String url=CapabilitySupport.text(c,"url");var query=new LinkedHashMap<String,Object>();var body=new LinkedHashMap<String,Object>(CapabilitySupport.object(c,"body"));
        var mapping=CapabilitySupport.object(c,"parameterMapping");String method=CapabilitySupport.text(c,"method","GET").toUpperCase(Locale.ROOT);
        // 无显式映射时只映射Schema参数，GET/HEAD进入query，其余进入JSON；不能覆盖URL/headers/身份。
        for(var arg:arguments.entrySet()){
            var rule=CapabilitySupport.object(mapping,arg.getKey());String target=CapabilitySupport.text(rule,"name",arg.getKey());String location=CapabilitySupport.text(rule,"in",Set.of("GET","HEAD").contains(method)?"query":"body");
            switch(location){case "query"->query.put(target,arg.getValue());case "body"->body.put(target,arg.getValue());case "path"->url=url.replace("{"+target+"}",encode(arg.getValue()));default->throw CapabilitySupport.error(422,"VALIDATION_FAILED","工具仅支持query/body/path受控参数映射");}
        }
        if(url.contains("{")||url.contains("}"))throw CapabilitySupport.error(422,"VALIDATION_FAILED","路径参数缺失");
        // 业务系统身份字段由维护者映射为可信上下文，覆盖模型同名参数而不推断对方IAM契约。
        for(var identity:CapabilitySupport.object(c,"identityMapping").entrySet()){
            if(!(identity.getValue() instanceof Map<?,?>))throw CapabilitySupport.error(422,"VALIDATION_FAILED","identityMapping必须为对象");
            var rule=CapabilitySupport.object(CapabilitySupport.object(c,"identityMapping"),identity.getKey());
            Object value=switch(identity.getKey()){case "userId"->scope.actor().userId();case "orgIds"->scope.actor().orgIds();default->throw CapabilitySupport.error(422,"VALIDATION_FAILED","身份映射仅支持userId/orgIds");};
            String target=CapabilitySupport.text(rule,"name",identity.getKey());
            switch(CapabilitySupport.text(rule,"in","body")){case "query"->query.put(target,value);case "body"->body.put(target,value);default->throw CapabilitySupport.error(422,"VALIDATION_FAILED","身份映射仅支持query/body");}
        }
        for(var q:query.entrySet())url+=(url.contains("?")?"&":"?")+encode(q.getKey())+"="+encode(q.getValue());
        var b=http.request(scope,url,c);HttpRequest.BodyPublisher publisher=body.isEmpty()?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(CapabilitySupport.json(body));
        if(!body.isEmpty())b.header("Content-Type","application/json");var response=http.send(b.method(method,publisher).build());
        JsonNode raw;try{raw=CapabilitySupport.JSON.readTree(http.safeText(c,new String(response.body(),StandardCharsets.UTF_8)));}catch(Exception e){throw CapabilitySupport.error(502,"DOWNSTREAM_RESPONSE_INVALID","查询工具未返回有效JSON");}
        var output=CapabilitySupport.object(c,"outputMapping");var result=new LinkedHashMap<String,Object>();
        if(output.isEmpty())result.put("data",CapabilitySupport.JSON.convertValue(raw,Object.class));
        else for(var item:output.entrySet()){String pointer=String.valueOf(item.getValue());if(!pointer.startsWith("/"))throw CapabilitySupport.error(422,"VALIDATION_FAILED","输出映射使用JSON Pointer");JsonNode value=raw.at(pointer);if(value.isMissingNode())throw CapabilitySupport.error(502,"DOWNSTREAM_RESPONSE_INVALID","输出映射字段缺失");result.put(item.getKey(),CapabilitySupport.JSON.convertValue(value,Object.class));}
        if(raw.isNull()||(raw.isArray()&&raw.isEmpty()))throw CapabilitySupport.error(404,"NO_DATA","查询无数据");return result;
    }
    private static String encode(Object value){return URLEncoder.encode(value instanceof String s?s:CapabilitySupport.json(value),StandardCharsets.UTF_8).replace("+","%20");}
    /** 为当前运行快照构造AgentScope原生Tool，MCP仅暴露发布允许列表。 */
    public List<AgentTool> tools(ExecutionScope scope){
        return tools(scope,(type,payload)->{});
    }
    private static List<Map<String, Object>> allowedMcpTools(Map<String, Object> config) {
        List<String> allowed = CapabilitySupport.strings(config, "allowedTools");
        return McpService.snapshotTools(config).stream().filter(tool -> allowed.contains(tool.get("name"))).toList();
    }

    /** 原生工具调用保留当前 Run 的成果事件接收器。 */
    public List<AgentTool> tools(ExecutionScope scope,BiConsumer<String,Map<String,Object>> events){
        List<AgentTool> tools=new ArrayList<>();scope.resources().forEach((id,r)->{
            String type=CapabilitySupport.text(r,"type");var c=CapabilitySupport.object(r,"config");
            if (type.equals("MCP")) {
                for (var tool : allowedMcpTools(c)) {
                    String remote = CapabilitySupport.text(tool, "name");
                    tools.add(tool(scope, id, "mcp_" + id.replace("-", "") + "_" + CapabilitySupport.hash(remote.getBytes(StandardCharsets.UTF_8)).substring(0, 12), toolDescription(r, "MCP工具") + "\n远端工具：" + remote + "\n远端说明：" + CapabilitySupport.text(tool, "description", remote), CapabilitySupport.object(tool, "inputSchema"), remote, events));
                }
            } else if (type.equals("TOOL") || type.equals("SCRIPT")) {
                if (type.equals("TOOL") && "KNOWLEDGE_POLICY".equals(CapabilitySupport.text(c, "kind"))) return;
                tools.add(tool(scope, id, "cap_" + id.replace("-", ""), toolDescription(r, type.equals("SCRIPT") ? "固定脚本" : "WEB_SEARCH".equals(c.get("kind")) ? "联网搜索" : "业务查询工具"), argumentSchema(scope, r, c), null, events));
            }
        });return tools;
    }

    /**
     * 仅公开已发布能力允许调用的工具及其输入 Schema。
     */
    public List<Map<String, Object>> invocationParameters(ExecutionScope scope, String id) {
        Map<String, Object> resource = CapabilitySupport.resource(scope, id);
        Map<String, Object> config = CapabilitySupport.object(resource, "config");
        if ("MCP".equals(resource.get("type"))) {
            return allowedMcpTools(config).stream().map(tool -> Map.<String, Object>of(
                    "name", CapabilitySupport.text(tool, "name"),
                    "description", CapabilitySupport.text(tool, "description"),
                    "inputSchema", CapabilitySupport.object(tool, "inputSchema"))).toList();
        }
        if ("KNOWLEDGE_POLICY".equals(config.get("kind"))) return List.of();
        return List.of(Map.of("inputSchema", argumentSchema(scope, resource, config)));
    }

    private Map<String,Object> argumentSchema(ExecutionScope scope,Map<String,Object> resource,Map<String,Object> config){
        if("SCRIPT".equals(resource.get("type")))return CapabilitySupport.object(config,"argumentsSchema");
        if("SCRIPT".equals(config.get("kind"))){String scriptId=CapabilitySupport.text(config,"scriptId");access.requireUse(scope,scriptId);return ToolInputSchema.documented(CapabilitySupport.object(CapabilitySupport.object(CapabilitySupport.resource(scope,scriptId),"config"),"argumentsSchema"),config);}
        if("JAVA".equals(config.get("kind")))return ToolInputSchema.documented(javaHandler(config).inputSchema(),config);
        if("WEB_SEARCH".equals(config.get("kind")))return WebSearchService.inputSchema(config);
        if("HTTP_REQUEST".equals(config.get("kind"))) {
            var dependency = HttpRequestService.resource(scope,CapabilitySupport.text(config,"httpRequestId"));
            return HttpRequestDefinition.inputSchema(CapabilitySupport.object(dependency,"config"));
        }
        return ToolInputSchema.configured(config,Map.of());
    }
    private static String toolDescription(Map<String,Object> resource,String kind){return "资源名称："+CapabilitySupport.text(resource,"name")+"\n能力类型："+kind+"\n资源说明："+CapabilitySupport.text(resource,"description",kind);}
    private AgentTool tool(ExecutionScope scope,String id,String name,String description,Map<String,Object> schema,String remote,BiConsumer<String,Map<String,Object>> events){
        return new AgentTool(){
            /** 返回确定性工具名称。 */public String getName(){return name;}
            /** 返回维护者发布的业务说明。 */public String getDescription(){return description;}
            /** 返回发布Schema。 */public Map<String,Object> getParameters(){return schema;}
            /** 只有查询工具是外部只读，脚本会生成平台成果。 */public boolean isReadOnly(){return !"SCRIPT".equals(CapabilitySupport.resource(scope,id).get("type"));}
            /** 阻塞I/O隔离到有界线程，成功状态明确设置SUCCESS。 */public Mono<ToolResultBlock> callAsync(ToolCallParam param){return Mono.fromCallable(()->{
                var args=remote==null?param.getInput():Map.<String,Object>of("toolName",remote,"arguments",param.getInput());
                var result=ToolResultBlock.text(CapabilitySupport.json(invoke(scope,id,args,events))).withState(ToolResultState.SUCCESS);
                return param.getToolUseBlock()==null?result:result.withIdAndName(param.getToolUseBlock().getId(),name);
            }).subscribeOn(Schedulers.boundedElastic());}
        };
    }
    /** 原生Harness读取发布Skill资源，不另造动态加载机制。 */
    public AgentSkillRepository skillRepository(ExecutionScope scope){return skills.repository(scope);}
}
