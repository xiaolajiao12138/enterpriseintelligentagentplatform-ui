package com.shenzhenenergy.newplatform.runtime;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.identity.*;
import com.shenzhenenergy.newplatform.capabilities.CapabilityService;
import com.shenzhenenergy.newplatform.knowledge.KnowledgeService;
import io.agentscope.core.util.JsonUtils;
import java.time.Instant;
import java.util.*;
import java.util.function.*;
import java.util.regex.*;
import org.springframework.stereotype.Service;
import reactor.core.publisher.*;
import reactor.core.scheduler.Schedulers;

/** 固定 DAG 节点执行器；模型节点复用原生 AgentScope，表达式仅支持受限数据比较。 */
@Service
public final class WorkflowEngine {
    private static final Set<String> TYPES=Set.of("START","END","LLM","AGENT","SKILL","TOOL","KNOWLEDGE","GRAPH","CONDITION","PARALLEL","JOIN","HUMAN");
    private static final Pattern REFERENCE=Pattern.compile("\\$\\{([^}]+)}");
    private final AgentExecution agents;private final CapabilityService capabilities;private final KnowledgeService knowledge;private final AccessService access;

    /** 注入同一运行链路的模型、能力与知识组件。 */
    public WorkflowEngine(AgentExecution agents,CapabilityService capabilities,KnowledgeService knowledge,AccessService access){this.agents=agents;this.capabilities=capabilities;this.knowledge=knowledge;this.access=access;}

    /** 流程结果包含最终输出；waiting=true 表示已落盘等待人工输入且没有占用工作线程。 */
    public record Outcome(Map<String,Object> result,boolean waiting) {}
    /** 已验证的流程图只包含服务器固定节点类型。 */
    private record Graph(List<Map<String,Object>> nodes,List<Map<String,Object>> edges) {}

    /** 发布和运行共用的 DAG 校验：节点、引用、连线、可达性、环与必需目标配置。 */
    public void validate(Map<String,Object> config) { graph(config); }

    /** 推进已固定版本流程；每次节点变更先持久化，等待对象由 RunService 管理。 */
    public Mono<Outcome> execute(ExecutionScope scope,Map<String,Object> config,String input,Map<String,Object> state,
            Consumer<Map<String,Object>> persist,BiConsumer<String,Map<String,Object>> events,
            BiFunction<String,Map<String,Object>,Optional<Object>> human) {
        Graph graph=graph(config);Object initial=parseInput(input);RuntimeSchema.validate(initial,object(config.get("inputSchema")),"input");
        return advance(scope,graph,config,initial,state,persist,events,human).subscribeOn(Schedulers.boundedElastic());
    }

    private Mono<Outcome> advance(ExecutionScope scope,Graph graph,Map<String,Object> config,Object input,
            Map<String,Object> state,Consumer<Map<String,Object>> persist,BiConsumer<String,Map<String,Object>> events,
            BiFunction<String,Map<String,Object>,Optional<Object>> human) {
        return Mono.defer(()-> {
            List<Map<String,Object>> ready=new ArrayList<>();
            boolean skippedAny=false;
            for(Map<String,Object> node:graph.nodes()) {
                String id=text(node,"id");Map<String,Object> previous=object(state.get(id));String status=text(previous,"status","PENDING");
                if(!"PENDING".equals(status))continue;
                List<Map<String,Object>> incoming=graph.edges().stream().filter(e->id.equals(text(e,"target"))).toList();
                if(incoming.stream().anyMatch(e->!terminalNode(object(state.get(text(e,"source"))))))continue;
                Map<String,Object> vars=variables(input,state,object(config.get("contextVariables")));
                boolean active="START".equals(text(node,"type"))||incoming.stream().anyMatch(e->edgeActive(e,state,vars));
                if(!active) {
                    update(state,id,Map.of("status","SKIPPED","finishedAt",Instant.now().toString()),persist);
                    events.accept("node.skipped",Map.of("nodeId",id));
                    skippedAny=true;
                } else ready.add(node);
            }
            if(ready.isEmpty()) {
                if(skippedAny)return advance(scope,graph,config,input,state,persist,events,human);
                if(state.values().stream().map(WorkflowEngine::object).anyMatch(n->"WAITING_INPUT".equals(n.get("status"))))return Mono.just(new Outcome(Map.of(),true));
                if(graph.nodes().stream().anyMatch(n->!terminalNode(object(state.get(text(n,"id"))))))
                    throw new ApiException(422,"WORKFLOW_DEADLOCK","流程存在无法到达的节点或未满足的汇合");
                Map<String,Object> results=new LinkedHashMap<>();
                graph.nodes().stream().filter(n->"END".equals(n.get("type"))).forEach(n-> {
                    Map<String,Object> s=object(state.get(text(n,"id")));if("COMPLETED".equals(s.get("status")))results.put(text(n,"id"),s.get("output"));
                });
                Map<String,Object> result=results.size()==1?objectOrValue(results.values().iterator().next()):results;
                return Mono.just(new Outcome(result,false));
            }
            int parallel=(int)Math.max(1,Math.min(16,UsageService.num(config,"maxParallel",4)));
            return Flux.fromIterable(ready).flatMap(node->runNode(scope,graph,node,input,state,object(config.get("contextVariables")),persist,events,human),parallel)
                    .then(Mono.defer(()->advance(scope,graph,config,input,state,persist,events,human)));
        });
    }

    private Mono<Void> runNode(ExecutionScope scope,Graph graph,Map<String,Object> node,Object input,
            Map<String,Object> state,Map<String,Object> context,Consumer<Map<String,Object>> persist,BiConsumer<String,Map<String,Object>> events,
            BiFunction<String,Map<String,Object>,Optional<Object>> human) {
        return Mono.defer(()-> {
            String id=text(node,"id"),type=text(node,"type");Map<String,Object> cfg=object(node.get("config"));
            Map<String,Object> vars; synchronized(state){vars=variables(input,state,context);}
            Map<String,Object> mapped=new LinkedHashMap<>();object(node.get("inputMap")).forEach((k,v)->mapped.put(k,resolve(v,vars)));
            if(mapped.isEmpty()) {
                mapped.put("input",input);
                for(Map<String,Object> edge:graph.edges())if(id.equals(text(edge,"target"))&&edgeActive(edge,state,vars))mapped.put(text(edge,"source"),object(state.get(text(edge,"source"))).get("output"));
            }
            RuntimeSchema.validate(mapped,object(cfg.get("inputSchema")),"nodes."+id+".input");
            Map<String,Object> initial=new LinkedHashMap<>();initial.put("status","RUNNING");initial.put("input",mapped);initial.put("startedAt",Instant.now().toString());
            update(state,id,initial,persist);events.accept("node.started",Map.of("nodeId",id,"nodeType",type));
            Mono<Object> work;
            switch(type) {
                case "START" -> work=Mono.just(input);
                // END显式映射input时输出前序计算结果，不能退回流程最初输入。
                case "END" -> work=Mono.just(mapped.size()==1&&mapped.containsKey("input")?mapped.get("input"):mapped);
                case "PARALLEL","JOIN" -> work=Mono.just(mapped);
                case "CONDITION" -> work=Mono.just(Map.of("branch",condition(cfg.getOrDefault("expression",cfg),vars),"value",condition(cfg.getOrDefault("expression",cfg),vars)));
                case "HUMAN" -> {
                    Optional<Object> response=human.apply(id,cfg);
                    if(response.isEmpty()) {
                        initial.put("status","WAITING_INPUT");update(state,id,initial,persist);return Mono.empty();
                    }
                    work=Mono.just(response.get());
                }
                case "TOOL" -> work=Mono.fromCallable(()-> {String target=target(cfg);access.requireUse(scope,target);return (Object)capabilities.invoke(scope,target,arguments(cfg,mapped,vars),
                        (kind,payload)-> {Map<String,Object> p=new LinkedHashMap<>(payload);p.put("nodeId",id);events.accept(kind,p);});});
                case "KNOWLEDGE" -> work=Mono.fromCallable(()-> {String target=target(cfg);Map<String,Object> args=arguments(cfg,mapped,vars);return (Object)knowledge.search(scope,target,text(args,"query",string(args.getOrDefault("input",input))),(int)UsageService.num(args,"topK",5));});
                case "GRAPH" -> work=Mono.fromCallable(()->(Object)knowledge.graphQuery(scope,target(cfg),arguments(cfg,mapped,vars)));
                case "AGENT","LLM","SKILL" -> {
                    String target=target(cfg);access.requireUse(scope,target);
                    String prompt=string(resolve(cfg.getOrDefault("prompt",cfg.getOrDefault("input",mapped)),vars));
                    Map<String,Object> overrides=new LinkedHashMap<>();
                    if(cfg.containsKey("modelId"))overrides.put("modelId",cfg.get("modelId"));
                    if(cfg.containsKey("outputSchema"))overrides.put("outputSchema",cfg.get("outputSchema"));
                    if("SKILL".equals(type))prompt="请先通过原生 Skill 工具加载并遵循绑定 Skill："+text(scope.resources().get(target),"name")+"。\n"+prompt;
                    work=agents.executeConfigured(scope,target,scope.runId()+":"+id,prompt,"LLM".equals(type),overrides,
                            (kind,payload)-> {Map<String,Object> p=new LinkedHashMap<>(payload);p.put("nodeId",id);events.accept(kind,p);}).map(v->(Object)v);
                }
                default -> throw new ApiException(400,"VALIDATION_FAILED","未知流程节点类型");
            }
            return work.subscribeOn(Schedulers.boundedElastic()).doOnNext(output-> {
                RuntimeSchema.validate(output,object(cfg.get("resultSchema")),"nodes."+id+".output");
                Map<String,Object> completed=new LinkedHashMap<>(initial);completed.put("status","COMPLETED");completed.put("output",output);
                completed.put("finishedAt",Instant.now().toString());update(state,id,completed,persist);
                events.accept("node.completed",Map.of("nodeId",id,"nodeType",type,"output",output));
            }).doOnError(error->{Map<String,Object> failed=new LinkedHashMap<>(initial);failed.put("status","FAILED");failed.put("errorType",error.getClass().getSimpleName());failed.put("finishedAt",Instant.now().toString());update(state,id,failed,persist);events.accept("node.failed",Map.of("nodeId",id,"errorType",error.getClass().getSimpleName()));}).then();
        });
    }

    private Graph graph(Map<String,Object> config) {
        List<Map<String,Object>> nodes=maps(config.get("nodes")),edges=maps(config.get("edges"));
        if(nodes.isEmpty())throw invalid("流程节点不能为空");
        Map<String,Map<String,Object>> byId=new LinkedHashMap<>();
        for(Map<String,Object> node:nodes) {
            String id=text(node,"id"),type=text(node,"type");if(id.isBlank()||byId.putIfAbsent(id,node)!=null)throw invalid("节点ID为空或重复");
            if(!TYPES.contains(type))throw invalid("不支持的节点类型："+type);
            if(Set.of("AGENT","LLM","SKILL","TOOL","KNOWLEDGE","GRAPH").contains(type)&&target(object(node.get("config"))).isBlank())throw invalid("节点缺少resourceId："+id);
            for(Object value:object(node.get("inputMap")).values())validateReferences(value,nodes);
        }
        if(nodes.stream().filter(n->"START".equals(n.get("type"))).count()!=1||nodes.stream().noneMatch(n->"END".equals(n.get("type"))))throw invalid("流程需要一个START和至少一个END");
        Map<String,Integer> degree=new HashMap<>();byId.keySet().forEach(id->degree.put(id,0));
        for(Map<String,Object> edge:edges) {String from=text(edge,"source"),to=text(edge,"target");if(!byId.containsKey(from)||!byId.containsKey(to))throw invalid("连线引用不存在的节点");degree.merge(to,1,Integer::sum);}
        String start=nodes.stream().filter(n->"START".equals(n.get("type"))).findFirst().orElseThrow().get("id").toString();
        if(degree.get(start)!=0)throw invalid("START节点不能有入边");
        Queue<String> queue=new ArrayDeque<>();degree.forEach((id,count)->{if(count==0)queue.add(id);});int count=0;
        while(!queue.isEmpty()){String id=queue.remove();count++;for(Map<String,Object> e:edges)if(id.equals(text(e,"source"))&&degree.merge(text(e,"target"),-1,Integer::sum)==0)queue.add(text(e,"target"));}
        if(count!=nodes.size())throw invalid("流程包含循环连线");
        Set<String> reached=new HashSet<>();queue.add(start);while(!queue.isEmpty()){String id=queue.remove();if(reached.add(id))edges.stream().filter(e->id.equals(text(e,"source"))).forEach(e->queue.add(text(e,"target")));}
        if(reached.size()!=nodes.size())throw invalid("流程存在START不可达节点");
        for(Map<String,Object> node:nodes)if(!"END".equals(node.get("type"))&&edges.stream().noneMatch(e->text(node,"id").equals(text(e,"source"))))throw invalid("非END节点缺少后继");
        return new Graph(nodes,edges);
    }

    private void validateReferences(Object value,List<Map<String,Object>> nodes) {
        if(value instanceof String s){Matcher m=REFERENCE.matcher(s);while(m.find())if(m.group(1).startsWith("nodes.")){String id=m.group(1).split("\\.")[1];if(nodes.stream().noneMatch(n->id.equals(text(n,"id"))))throw invalid("变量引用不存在的节点："+id);}}
        else if(value instanceof Map<?,?> m)m.values().forEach(v->validateReferences(v,nodes));else if(value instanceof Collection<?> c)c.forEach(v->validateReferences(v,nodes));
    }
    private boolean edgeActive(Map<String,Object> edge,Map<String,Object> state,Map<String,Object> vars) {
        Map<String,Object> source=object(state.get(text(edge,"source")));if(!"COMPLETED".equals(source.get("status")))return false;
        Object c=edge.get("condition");if(c==null||"".equals(c))return true;
        if(c instanceof String s&&(s.equalsIgnoreCase("true")||s.equalsIgnoreCase("false")))return Boolean.parseBoolean(s)==truth(object(source.get("output")).get("branch"));
        return condition(c,vars);
    }
    private boolean condition(Object expr,Map<String,Object> vars) {
        if(!(expr instanceof Map<?,?>))return truth(resolve(expr,vars));
        Map<String,Object> e=object(expr);Object left=resolve(e.get("left"),vars),right=resolve(e.get("right"),vars);
        return switch(text(e,"operator",text(e,"op","EQ")).toUpperCase(Locale.ROOT)) {
            case "EQ","==" -> Objects.equals(left,right)||Objects.equals(string(left),string(right));
            case "NE","!=" -> !Objects.equals(string(left),string(right));
            case "GT",">" -> decimal(left)>decimal(right);case "GTE",">=" -> decimal(left)>=decimal(right);
            case "LT","<" -> decimal(left)<decimal(right);case "LTE","<=" -> decimal(left)<=decimal(right);
            case "CONTAINS" -> left instanceof Collection<?> c?c.contains(right):string(left).contains(string(right));
            case "EXISTS" -> left!=null;default -> throw invalid("不支持的条件运算符");
        };
    }
    private Object resolve(Object value,Map<String,Object> vars) {
        if(value instanceof String s){Matcher m=REFERENCE.matcher(s);if(m.matches())return path(vars,m.group(1));StringBuffer b=new StringBuffer();while(m.find())m.appendReplacement(b,Matcher.quoteReplacement(string(path(vars,m.group(1)))));m.appendTail(b);return b.toString();}
        if(value instanceof Map<?,?> m){Map<String,Object> out=new LinkedHashMap<>();m.forEach((k,v)->out.put(k.toString(),resolve(v,vars)));return out;}
        if(value instanceof List<?> l)return l.stream().map(v->resolve(v,vars)).toList();return value;
    }
    private Object path(Object root,String path){Object v=root;if(root instanceof Map<?,?> m&&!path.startsWith("nodes.")&&!path.startsWith("input.")&&!m.containsKey(path.split("\\.")[0]))v=m.get("nodes");for(String part:path.split("\\.")){if(v instanceof Map<?,?> m&&m.containsKey(part))v=m.get(part);else if(v instanceof List<?> l&&part.matches("[0-9]+")){int i=Integer.parseInt(part);if(i>=l.size())throw invalid("变量数组越界："+path);v=l.get(i);}else throw invalid("变量路径不存在："+path);}return v;}
    // context仅取固定发布版本中的常量，不混入身份、密钥或任意环境变量。
    private Map<String,Object> variables(Object input,Map<String,Object> state,Map<String,Object> context){Map<String,Object> vars=new LinkedHashMap<>();vars.put("input",input);vars.put("nodes",new LinkedHashMap<>(state));if(!context.isEmpty())vars.put("context",context);return vars;}
    private Map<String,Object> arguments(Map<String,Object> cfg,Map<String,Object> mapped,Map<String,Object> vars){Map<String,Object> out=new LinkedHashMap<>(object(resolve(cfg.get("arguments"),vars)));for(String k:List.of("query","input","topK","startId","endId","maxDepth"))if(cfg.containsKey(k))out.put(k,resolve(cfg.get(k),vars));out.putAll(mapped);return out;}
    private void update(Map<String,Object> state,String id,Map<String,Object> value,Consumer<Map<String,Object>> persist){synchronized(state){state.put(id,new LinkedHashMap<>(value));persist.accept(state);}}
    private static boolean terminalNode(Map<String,Object> state){return Set.of("COMPLETED","SKIPPED").contains(text(state,"status"));}
    private static String target(Map<String,Object> cfg){for(String key:List.of("resourceId","agentId","modelId","skillId","toolId","knowledgeId","graphId")){String value=text(cfg,key);if(!value.isBlank())return value;}return "";}
    private static Object parseInput(String input){try{return JsonUtils.getJsonCodec().fromJson(input,Object.class);}catch(RuntimeException ignored){return Map.of("text",input);}}
    private static String string(Object v){return v==null?"":v instanceof String s?s:JsonUtils.getJsonCodec().toJson(v);}
    private static double decimal(Object v){try{return Double.parseDouble(string(v));}catch(NumberFormatException ex){throw invalid("比较值必须为数字");}}
    private static boolean truth(Object v){return v instanceof Boolean b?b:v!=null&&!string(v).isBlank()&&!"false".equalsIgnoreCase(string(v))&&!"0".equals(string(v));}
    private static String text(Map<String,Object> m,String k){return UsageService.text(m,k);}
    private static String text(Map<String,Object> m,String k,String fallback){return UsageService.text(m,k,fallback);}
    private static Map<String,Object> object(Object v){return AgentExecution.object(v);}
    private static Map<String,Object> objectOrValue(Object v){return v instanceof Map<?,?>?object(v):Map.of("value",v,"text",string(v));}
    private static List<Map<String,Object>> maps(Object v){return v instanceof List<?> l?l.stream().map(WorkflowEngine::object).toList():List.of();}
    private static ApiException invalid(String message){return new ApiException(400,"VALIDATION_FAILED",message);}
}
