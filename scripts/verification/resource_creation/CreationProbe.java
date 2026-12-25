package com.shenzhenenergy.newplatform.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.assets.ResourceService;
import com.shenzhenenergy.newplatform.capabilities.CapabilityService;
import com.shenzhenenergy.newplatform.capabilities.JavaQueryTool;
import com.shenzhenenergy.newplatform.capabilities.SkillService;
import com.shenzhenenergy.newplatform.capabilities.WebSearchService;
import com.shenzhenenergy.newplatform.persistence.identity.*;
import com.shenzhenenergy.newplatform.core.*;
import com.shenzhenenergy.newplatform.identity.*;
import com.shenzhenenergy.newplatform.persistence.assets.AssetData;
import com.shenzhenenergy.newplatform.persistence.runtime.*;
import com.shenzhenenergy.newplatform.persistence.runtime.CreationRows.*;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.*;
import com.shenzhenenergy.newplatform.persistence.shared.*;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.message.*;
import io.agentscope.core.model.*;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import java.lang.reflect.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.transaction.*;
import org.springframework.transaction.support.*;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.scheduler.Scheduler;

public final class CreationProbe {
    static final ObjectMapper JSON=new ObjectMapper();
    static int checks;
    static void check(boolean valid,String name){if(!valid)throw new AssertionError(name);checks++;System.out.println("PASS "+name);}
    static void rejects(String code,Runnable work){try{work.run();throw new AssertionError("expected "+code);}catch(ApiException error){check(code.equals(error.code()),"拒绝 "+code+" 实际="+error.code());}}
    static Object invoke(Object target,String name,Class<?>[] types,Object... args){try{var method=target.getClass().getDeclaredMethod(name,types);method.setAccessible(true);return method.invoke(target,args);}catch(InvocationTargetException error){if(error.getCause() instanceof RuntimeException failure)throw failure;throw new RuntimeException(error.getCause());}catch(ReflectiveOperationException error){throw new RuntimeException(error);}}
    static final Actor OWNER=new Actor("fixture-owner","合成用户",List.of(),List.of(),List.of("RESOURCE_CREATE"),false,Map.of(),"","");
    static final class Memory implements InvocationHandler {
        final Map<Class<?>,Map<String,DomainRow>> rows=new HashMap<>();
        Map<String,DomainRow> table(Class<?> type){return rows.computeIfAbsent(type,key->new LinkedHashMap<>());}
        @SuppressWarnings("unchecked") <T>T mapper(Class<T> type){return (T)Proxy.newProxyInstance(type.getClassLoader(),new Class<?>[]{type},this);}
        Object copy(Object row){return row==null?null:JSON.convertValue(row,row.getClass());}
        public Object invoke(Object proxy,Method method,Object[] args) {
            String name=method.getName();args=args==null?new Object[0]:args;
            if(name.equals("lock"))return null;
            if(name.equals("usedActionKey")){String proposal=args[0].toString(),key=args[1].toString();return (int)table(InteractionRow.class).values().stream().map(row->(InteractionRow)row).filter(row->(proposal.equals(row.creationProposalId)||(row.nodeId!=null&&row.nodeId.startsWith("creation:"+proposal+":r")))&&key.equals(row.responseRequestId)&&"RESPONDED".equals(row.interactionStatus)).count();}
            if(name.equals("findActiveRun")){String run=args[0].toString();return table(ProposalRow.class).values().stream().map(row->(ProposalRow)row).filter(row->run.equals(row.activeRunId)).findFirst().map(this::copy).orElse(null);}
            if(name.equals("findRunByClientRequest")){String session=args[0].toString(),key=args[1].toString();return table(RunRow.class).values().stream().map(row->(RunRow)row).filter(row->session.equals(row.sessionId)&&key.equals(row.clientRequestId)).findFirst().map(this::copy).orElse(null);}
            if((name.startsWith("insert")||name.startsWith("update"))&&args.length>0&&args[0] instanceof DomainRow row){
                var table=table(row.getClass());
                String id=switch(row){
                    case RunResourceRow resource -> resource.runId+":"+resource.resourceId;
                    case NodeRunRow node -> node.runId+":"+node.nodeId;
                    default -> row.id;
                };
                if(name.startsWith("update")&&args.length>1&&table.containsKey(id)&&table.get(id).version!=((Number)args[1]).longValue())return 0;
                table.put(id,(DomainRow)copy(row));return 1;
            }
            if(DomainRow.class.isAssignableFrom(method.getReturnType()))return copy(table(method.getReturnType()).get(args[0]));
            if(method.getReturnType()==List.class&&method.getGenericReturnType() instanceof ParameterizedType list&&list.getActualTypeArguments()[0] instanceof Class<?> type){
                var result=new ArrayList<Object>();String key=args.length>0?Objects.toString(args[0],""):"";
                for(var row:table(type).values()) {
                    if(row instanceof StepRow step&&!key.equals(step.proposalId))continue;
                    if(row instanceof InteractionRow interaction&&!name.equals("listInteractions")&&!key.equals(interaction.runId))continue;
                    if(row instanceof RunResourceRow resource&&!key.equals(resource.runId))continue;
                    if(row instanceof NodeRunRow node&&!key.equals(node.runId))continue;
                    if(row instanceof EventRow event&&name.equals("listEventsAfter")
                            &&(!key.equals(event.runId)||event.sequence<=((Number)args[1]).longValue()))continue;
                    if(row instanceof RunRow run&&name.equals("listNonterminalRuns")&&!Set.of("RUNNING","QUEUED").contains(run.runStatus))continue;
                    if(row instanceof RunRow run&&name.equals("listWaitingRuns")&&!"WAITING_INPUT".equals(run.runStatus))continue;
                    result.add(copy(row));
                }
                return result;
            }
            if(method.getReturnType()==int.class)return 1;
            if(method.getReturnType()==long.class)return 0L;
            if(method.getReturnType()==boolean.class)return false;
            if(method.getReturnType()==List.class)return List.of();
            return null;
        }
    }
    static final class NoDispatch implements Scheduler {
        public Disposable schedule(Runnable task){return Disposables.single();}
        public Worker createWorker(){return new Worker(){public Disposable schedule(Runnable task){return Disposables.single();}public void dispose(){}};}
        public void dispose(){}
    }
    static final class Access extends AccessService {
        boolean allowed=true;
        Map<String,Map<String,Object>> snapshots=Map.of();
        Access(IdentityService identity){super(null,null,null,identity);}
        public boolean can(Actor actor,String id,String action){return allowed;}
        public void requireCapability(Actor actor,String capability){if(!allowed||!actor.capable(capability))throw new ApiException(403,"PERMISSION_DENIED","fixture revoke");}
        public ExecutionScope scope(Actor actor,String run,String resource){return new ExecutionScope(actor,run,resource,snapshots);}
        public void requireUse(ExecutionScope scope,String resource){if(!allowed)throw new ApiException(403,"PERMISSION_DENIED","fixture revoke");}
    }
    static final class Resources extends ResourceService {
        final Map<String,Map<String,Object>> saved=new HashMap<>();int saves;boolean failParent=true;
        Resources(){super(null,null,null,null,null,null,null,null);}
        public Map<String,Object> previewCreation(Actor actor,Map<String,Object> source){var result=new LinkedHashMap<>(source);var bindings=new ArrayList<>(UsageService.strings(source.get("explicitBindings")));String model=UsageService.text(AgentExecution.object(source.get("config")),"modelId");if(!model.isBlank())bindings.add(model);result.put("bindings",bindings);return result;}
        public Map<String,Object> get(Actor actor,String id){return "fixture-model".equals(id)?Map.of("id",id,"type","MODEL","status","PUBLISHED","publishedVersion",1,"capabilities",List.of("CHAT")):saved.get(id);}
        public Map<String,Object> create(Actor actor,Map<String,Object> source){if(failParent&&"AGENT".equals(source.get("type")))throw new ApiException(422,"FIXTURE_PARENT_FAILURE","合成父保存失败");saves++;String id="fixture-target-"+saves;var result=new LinkedHashMap<>(previewCreation(actor,source));result.put("id",id);result.put("status","DRAFT");result.put("publishedVersion",0);saved.put(id,result);return result;}
        public Object list(Actor actor,CatalogRequest request,PageRequest page){
            var items=List.of(Map.of("id","fixture-model","name","合成候选","type","MODEL","publishedVersion",1,
                    "actions",List.of("USE"),"capabilities",List.of("CHAT"),"config",Map.of("private","must-not-leak"),"bindings",List.of("private-id")));
            return page==null?items:PageResult.of(page,items,1);
        }
    }
    static Map<String,Object> step(String key,String type,Map<String,Object> payload,List<String> dependencies){return Map.of("stepKey",key,"operationKind","CREATE_RESOURCE","resourceType",type,"payload",payload,"dependsOn",dependencies);}
    static Map<String,Object> plan(){return Map.of("resourceType","AGENT","steps",List.of(step("child","TOOL",Map.of("name","查询工具","config",Map.of("kind","HTTP","readOnly",true,"url","https://example.invalid/search","method","GET","inputSchema",Map.of("type","object"),"outputSchema",Map.of("type","object"),"timeoutSeconds",30)),List.of()),step("parent","AGENT",Map.of("name","资料助手","config",Map.of("modelId","fixture-model","systemPrompt","依据可信材料回答"),"explicitBindings",List.of("step:child")),List.of("child"))),"missing",List.of(),"sources",Map.of("purpose","用户明确输入"));}
    static Map<String,Object> action(ProposalRow proposal,String name,String key){return Map.of("interactionId",proposal.interactionId,"proposalRevision",proposal.revision,"proposalHash",proposal.proposalHash,"clientRequestId",key,"message",Map.of("userAction",Map.of("name",name,"surfaceId",proposal.surfaceId,"sourceComponentId",name,"timestamp",Instant.now().toString(),"context",Map.of("proposalId",proposal.id,"revision",proposal.revision,"hash",proposal.proposalHash))));}
    static void lifecycle() throws Exception {
        var memory=new Memory();var manager=new PlatformTransactionManager(){public TransactionStatus getTransaction(TransactionDefinition definition){return new SimpleTransactionStatus();}public void commit(TransactionStatus status){}public void rollback(TransactionStatus status){}};
        var support=new PersistenceSupport(JSON,memory.mapper(TransactionMapper.class),new TransactionTemplate(manager));
        var arguments=new Object[AssetData.class.getConstructors()[0].getParameterCount()];arguments[0]=support;var assets=(AssetData)AssetData.class.getConstructors()[0].newInstance(arguments);
        var records=new RuntimeData(memory.mapper(RuntimeMapper.class),support,assets);var data=new CreationData(memory.mapper(CreationMapper.class),support);
        var identity=new IdentityService(null,null,null,null,"disabled",""){public Actor current(Actor actor){return actor;}public Actor actor(String id){return OWNER;}};
        var access=new Access(identity);var resources=new Resources();var capability=new CapabilityService(access,null,null,null,null,null,List.of());
        var actions=new CreationActions(new CreationResourceActions(resources,capability,access,null),null,null,null,resources,access,capability,new IdentityData(memory.mapper(IdentityMapper.class),support),null);
        var runs=new RunService(records,access,identity,null,null,null,null,1,32);
        var workers=RunService.class.getDeclaredField("workers");workers.setAccessible(true);((Scheduler)workers.get(runs)).dispose();workers.set(runs,new NoDispatch());
        var service=new CreationService(data,records,runs,identity,access,null,actions,JSON,null);var factory=new DefaultListableBeanFactory();factory.registerSingleton("creation",service);runs.creationServices(factory.getBeanProvider(CreationService.class));
        records.createSession("fixture-session",OWNER.userId(),"fixture-model",Map.of("id","fixture-session","createdAt",Instant.now().toString()));
        var start=new LinkedHashMap<String,Object>();start.put("sessionId","fixture-session");start.put("resourceId","fixture-model");start.put("clientRequestId","fixture-K0");start.put("executionMode",CreationProtocol.MODE);start.put("status","WAITING_INPUT");start.put("acceptedAt",Instant.now().toString());start.put("result",Map.of());start.put("resources",Map.of());start.put("nodes",Map.of());records.createRun("fixture-B0",OWNER.userId(),"fixture-model",start);
        var scope=new ExecutionScope(OWNER,"fixture-B0","fixture-model",Map.of());var proposed=service.propose(scope,plan());String id=UsageService.text(proposed,"proposalId");
        check(resources.saves==0,"规划无领域写入");
        invoke(service,"preview",new Class<?>[]{Actor.class,ProposalRow.class},OWNER,data.get(id));var clarifying=data.get(id);var clarification=new LinkedHashMap<>(action(clarifying,"clarify","fixture-clarify"));var message=new LinkedHashMap<>(AgentExecution.object(clarification.get("message")));var userAction=new LinkedHashMap<>(AgentExecution.object(message.get("userAction")));var context=new LinkedHashMap<>(AgentExecution.object(userAction.get("context")));context.put("text","请保留现有步骤并进一步澄清");userAction.put("context",context);message.put("userAction",userAction);clarification.put("message",message);runs.respond(OWNER,clarifying.interactionId,clarification,"fixture-clarify");
        check(data.get(id).interactionId==null&&!service.readyToResume("fixture-B0"),"澄清清除旧交互，避免RESPONDED循环重排队");
        invoke(service,"preview",new Class<?>[]{Actor.class,ProposalRow.class},OWNER,data.get(id));var first=data.get(id);var currentRun=records.getRun("fixture-B0");var waitingAgain=new LinkedHashMap<>(currentRun.data());waitingAgain.put("status","WAITING_INPUT");records.saveRun(currentRun.id(),currentRun.ownerId(),currentRun.resourceId(),waitingAgain);var confirm=action(first,"confirm_create","fixture-F0");
        var stale=new LinkedHashMap<>(confirm);stale.put("proposalHash","stale");rejects("PROPOSAL_STALE",()->runs.respond(OWNER,first.interactionId,stale,"fixture-F0"));
        runs.respond(OWNER,first.interactionId,confirm,"fixture-F0");check("EXECUTING".equals(data.get(id).phase),"确认进入固定批次");
        var partial=AgentExecution.object(invoke(service,"executeBatch",new Class<?>[]{ExecutionScope.class,String.class},scope,id));
        check(resources.saves==1&&"PARTIAL".equals(AgentExecution.object(partial.get("creation")).get("phase")),"子成功父失败保留实际步骤回执（内存领域替身）");
        var child=data.steps(id).stream().filter(row->row.stepKey.equals("child")).findFirst().orElseThrow();String childBefore=JSON.writeValueAsString(child);
        var frozen=service.freeze(records.getRun("fixture-B0"),"COMPLETED",partial,"");var oldRun=records.getRun("fixture-B0");var finished=new LinkedHashMap<>(oldRun.data());finished.put("status","COMPLETED");var finalResult=new LinkedHashMap<>(AgentExecution.object(oldRun.data().get("result")));finalResult.putAll(frozen);finished.put("result",finalResult);records.saveRun(oldRun.id(),oldRun.ownerId(),oldRun.resourceId(),finished);
        check(UsageService.strings(AgentExecution.object(frozen.get("creation")).get("allowedActions")).isEmpty(),"终态冻结无授权动作");
        runs.respond(OWNER,first.interactionId,confirm,"fixture-F0");check(resources.saves==1,"原确认键同参只读重取");
        rejects("ACTION_CONFLICT",()->runs.respond(OWNER,first.interactionId,action(first,"confirm_create","fixture-F-new"),"fixture-F-new"));
        var current=data.get(id);var continuation=Map.<String,Object>of("action","continue_remaining","sourceBusinessRunId","fixture-B0","proposalRevision",current.revision,"proposalHash",current.proposalHash,"clientRequestId","fixture-K1");
        var accepted=service.continuation(OWNER,id,continuation);var repeated=service.continuation(OWNER,id,continuation);String next=UsageService.text(accepted,"businessRunId");
        check(accepted.equals(repeated)&&!next.equals("fixture-B0")&&id.equals(accepted.get("proposalId")),"原续办键在源CAS之前重取同P同新Run");
        var changed=new LinkedHashMap<>(continuation);changed.put("clientRequestId","fixture-K2");rejects("CONTINUATION_STALE",()->service.continuation(OWNER,id,changed));
        var nextRun=records.getRun(next);var waiting=new LinkedHashMap<>(nextRun.data());waiting.put("status","WAITING_INPUT");records.saveRun(next,OWNER.userId(),"fixture-model",waiting);invoke(service,"preview",new Class<?>[]{Actor.class,ProposalRow.class},OWNER,data.get(id));
        check(JSON.writeValueAsString(data.steps(id).stream().filter(row->row.stepKey.equals("child")).findFirst().orElseThrow()).equals(childBefore),"续办不复制/重建/更新成功步骤");
        rejects("ACTION_CONFLICT",()->runs.respond(OWNER,first.interactionId,action(first,"confirm_create","fixture-F-new2"),"fixture-F-new2"));
        var second=data.get(id);rejects("ACTION_CONFLICT",()->runs.respond(OWNER,second.interactionId,action(second,"confirm_create","fixture-F0"),"fixture-F0"));
        resources.failParent=false;runs.respond(OWNER,second.interactionId,action(second,"confirm_create","fixture-F1"),"fixture-F1");
        var complete=AgentExecution.object(invoke(service,"executeBatch",new Class<?>[]{ExecutionScope.class,String.class},new ExecutionScope(OWNER,next,"fixture-model",Map.of()),id));
        check(resources.saves==2&&"COMPLETED".equals(AgentExecution.object(complete.get("creation")).get("phase")),"独立新确认仅保存剩余父资源");
        check(JSON.writeValueAsString(data.steps(id).stream().filter(row->row.stepKey.equals("child")).findFirst().orElseThrow()).equals(childBefore),"父成功后原子回执来源与成功步骤完全不变");
        check(resources.saved.get("fixture-target-2").get("explicitBindings").equals(List.of("fixture-target-1")),"父绑定真实子ID而非步骤占位");
        var safe=JSON.writeValueAsString(actions.candidates(OWNER,Map.of("type","MODEL")));check(!safe.contains("must-not-leak")&&!safe.contains("private-id"),"候选目录不泄漏USE无VIEW配置和绑定");
        var cancelledFreeze=service.freeze(records.getRun(next),"CANCELLED",complete,"");check("CANCELLED".equals(AgentExecution.object(cancelledFreeze.get("creation")).get("phase"))&&resources.saves==2,"取消冻结保留已提交回执，不重建成功项");
        var restartFreeze=service.freeze(records.getRun(next),"INTERRUPTED",complete,"SERVICE_RESTART");check("INTERRUPTED".equals(AgentExecution.object(restartFreeze.get("creation")).get("phase")),"活动中断冻结真实回执（非进程重启验证）");
        access.allowed=false;check(AgentExecution.object(service.get(OWNER,id).get("steps") instanceof List<?> steps?AgentExecution.object(steps.getFirst()).get("navigation"):null).get("path")==null,"当前撤权后无配置导航");
        var event=Map.<String,Object>of("type","run.completed","sequence",99,"timestamp",Instant.now().toString(),"payload",Map.of("result",frozen));var projected=AgUiEventAdapter.project(oldRun,event);check("RUN_FINISHED".equals(projected.get("type")),"实际事件适配通过官方Schema");
        var cancelled=AgUiEventAdapter.project(oldRun,Map.of("type","run.cancelled","sequence",100,"payload",Map.of("result",frozen)));check("cancelled".equals(AgentExecution.object(cancelled.get("outcome")).get("type")),"取消是合法outcome对象");
        var messages=CreationSurface.messages(data.get(id),CreationPlan.parse(data.object(data.get(id).proposalData)),data.get(id).proposalData);check(messages.size()==3,"服务端真实A2UI三消息通过Schema及catalog");
        Files.writeString(Path.of("evidence/resource-creation/dev-handoff-01/server-events.json"),JSON.writeValueAsString(List.of(AgUiEventAdapter.project(oldRun,Map.of("type","run.accepted","sequence",1,"payload",Map.of())),projected,cancelled)));
        Files.writeString(Path.of("evidence/resource-creation/dev-handoff-01/server-a2ui.json"),JSON.writeValueAsString(messages));
        var schemaConfig=new org.apache.ibatis.session.Configuration();for(String name:List.of("CreationMapper","RuntimeMapper")){String file="server/src/main/resources/mapper/runtime/"+name+".xml";try(var stream=Files.newInputStream(Path.of(file))){new org.apache.ibatis.builder.xml.XMLMapperBuilder(stream,schemaConfig,file,schemaConfig.getSqlFragments()).parse();}}check(schemaConfig.hasStatement("com.shenzhenenergy.newplatform.persistence.runtime.CreationMapper.usedActionKey"),"真实MyBatis装载全部新增语句（不执行SQL）");
    }
    static void domains() throws Exception {
        var handler=new JavaQueryTool(){public String handlerId(){return "fixture-query";}public String name(){return "合成查询";}public String description(){return "不访问业务";}public Map<String,Object> inputSchema(){return Map.of("type","object","properties",Map.of("query",Map.of("type","string")));}public Map<String,Object> query(ExecutionScope scope,Map<String,Object> arguments){throw new AssertionError("不得执行查询");}};
        var capabilities=new CapabilityService(null,null,null,null,null,null,List.of(handler));
        for(String kind:List.of("HTTP","JAVA","SCRIPT","WEB_SEARCH")) {
            var config=new LinkedHashMap<String,Object>();config.put("kind",kind);config.put("readOnly",true);config.put("inputSchema",handler.inputSchema());config.put("outputSchema",Map.of("type","object"));config.put("timeoutSeconds",30);
            if("HTTP".equals(kind)){config.put("url","https://example.invalid/query/{query}");config.put("method","GET");}
            if("JAVA".equals(kind))config.put("handlerId",handler.handlerId());if("SCRIPT".equals(kind))config.put("scriptId","fixture-published-script");
            if("WEB_SEARCH".equals(kind)){config.put("url","https://example.invalid/search");config.put("method","GET");config.put("body",Map.of("provider","CUSTOM","maxResults",50));config.put("inputSchema",WebSearchService.inputSchema());}
            capabilities.validateCreationConfig(config);check(true,"四类工具纯配置预检 "+kind+"（未调用工具）");
            config.put("readOnly",false);rejects("VALIDATION_FAILED",()->capabilities.validateCreationConfig(config));
        }
        var skills=new SkillService(null,null,null,null,null);var skillActions=new CreationSkillActions(skills,null);var prepared=skillActions.prepare(OWNER,Map.of("resourceId","fixture-skill","skillMarkdown","---\nname: fixture-native-skill\ndescription: 合成原生规则\n---\n\n按用户要求整理资料。"));check(prepared.entries().containsKey("SKILL.md")&&prepared.metadata().containsKey("zipSha256"),"真实原生Skill生成/元数据/哈希，不是模拟解析");rejects("VALIDATION_FAILED",()->skills.prepareZip(new byte[0],"fixture-skill"));
        var output=new java.io.ByteArrayOutputStream();try(var zip=new java.util.zip.ZipOutputStream(output)){zip.putNextEntry(new java.util.zip.ZipEntry("../SKILL.md"));zip.write("bad".getBytes(StandardCharsets.UTF_8));zip.closeEntry();}rejects("VALIDATION_FAILED",()->skills.prepareZip(output.toByteArray(),"fixture-skill"));
        var resources=new Resources();rejects("VALIDATION_FAILED",()->resources.validateCreationSecrets(Map.of("config",Map.of("apiKey","fixture-forbidden-plaintext"))));
        var resourceActions = new CreationResourceActions(resources, capabilities, new AccessService(null, null, null, null), null);
        var httpConfig = Map.of("method", "POST", "url", "https://example.invalid/permissions", "readOnly", true, "authMode", "GIMS");
        var httpStep = new CreationPlan.Step("http", "CREATE_RESOURCE", "HTTP_REQUEST",
                Map.of("name", "合成权限查询", "config", httpConfig), List.of());
        var withoutCreate = new Actor("fixture-no-create", "合成普通用户", List.of(), List.of());
        rejects("PERMISSION_DENIED", () -> resourceActions.inspect(withoutCreate, httpStep, false, false));
        rejects("HTTP_GIMS_ADMIN_REQUIRED", () -> resourceActions.inspect(OWNER, httpStep, false, false));
        var input=Map.<String,Object>of("protocolVersion","1.0","threadId","session","runId","key","state",Map.of(),"messages",List.of(Map.of("id","user","role","user","content","创建")),"tools",List.of(),"context",List.of(),"forwardedProps",Map.of("resourceId","model","protocols",Map.of("agUi","1.0","a2ui","0.8","catalogId",CreationProtocol.CATALOG)));
        CreationProtocol.input(input);check(true,"真实AG-UI输入Schema");var unsupported=new LinkedHashMap<>(input);unsupported.put("protocolVersion","0.0");rejects("PROTOCOL_UNSUPPORTED",()->CreationProtocol.input(unsupported));
    }
    static void provider() throws Exception {
        var requests=new ArrayList<Map<String,Object>>();var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/v1/chat/completions",exchange->{try{var body=JSON.readValue(exchange.getRequestBody(),Map.class);requests.add(AgentExecution.object(body));boolean tools=body.containsKey("tools")||body.containsKey("tool_choice")||JSON.writeValueAsString(body.get("messages")).contains("\"role\":\"tool\"");String response=tools?"{\"error\":{\"message\":\"tools not supported\"}}":"data: {\"id\":\"fixture-reply\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"fixture-same-M\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"受控纯文本回答\"},\"finish_reason\":null}]}\n\ndata: {\"id\":\"fixture-reply\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2,\"total_tokens\":5}}\n\ndata: [DONE]\n\n";byte[] bytes=response.getBytes(StandardCharsets.UTF_8);exchange.getResponseHeaders().set("Content-Type",tools?"application/json":"text/event-stream");exchange.sendResponseHeaders(tools?400:200,bytes.length);exchange.getResponseBody().write(bytes);}finally{exchange.close();}});
        server.start();try{
            String url="http://127.0.0.1:"+server.getAddress().getPort()+"/v1";var transport=new AgentModelHttpTransport(WebClient.builder());
            var assisted=OpenAIChatModel.builder().baseUrl(url).modelName("fixture-same-M").apiKey("public-fixture-not-a-credential").httpTransport(new CreationModelTransport(transport,false)).stream(true).build();
            var messages=List.of(Msg.builder().role(MsgRole.USER).textContent("合成请求").build());var tool=ToolSchema.builder().name("lookup_creation_candidates").description("fixture").parameters(Map.of("type","object","properties",Map.of())).build();
            boolean denied=false;try{assisted.stream(messages,List.of(tool),GenerateOptions.builder().build()).collectList().block(Duration.ofSeconds(10));}catch(RuntimeException error){for(Throwable cause=error;cause!=null;cause=cause.getCause())if(cause instanceof ApiException api&&"CREATION_MODEL_UNSUPPORTED".equals(api.code()))denied=true;}
            check(denied,"真实原生模型HTTP拒tools映射明确不支持，而非假成功");
            var text=OpenAIChatModel.builder().baseUrl(url).modelName("fixture-same-M").apiKey("public-fixture-not-a-credential").httpTransport(new CreationModelTransport(transport,true)).stream(true).build();
            var response=text.stream(messages,List.of(tool),GenerateOptions.builder().build()).collectList().block(Duration.ofSeconds(10));
            check(response!=null&&!response.isEmpty(),"同一模型标识实际无tools请求得到原生文本流");
            check(requests.size()==2&&!requests.get(1).containsKey("tools")&&!requests.get(1).containsKey("tool_choice"),"受控provider实际JSON不带tools/tool_choice；未额外调用");
            var projected=CreationModelTransport.textRequest(Map.of("tools",List.of("old"),"tool_choice","auto","messages",List.of(Map.of("role","assistant","tool_calls",List.of("old"),"content","真实助手正文"),Map.of("role","tool","content","旧工具结果"),Map.of("role","user","content",List.of(Map.of("type","image_url","image_url",Map.of("url","data:image/png;base64,fixture")))))));
            check(!JSON.writeValueAsString(projected).contains("tool_calls")&&!JSON.writeValueAsString(projected).contains("旧工具结果")&&JSON.writeValueAsString(projected).contains("image_url"),"历史工具只读投影清除，真实正文与本次图片附件不丢失");
        }finally{server.stop(0);}
    }
    static void schedulePreviews() {
        var access=new Access(null);access.snapshots=Map.of("fixture-entry",Map.of("id","fixture-entry","type","AGENT","publishedVersion",7L,"config",Map.of("inputSchema",Map.of("type","object"))));
        var schedules=new ScheduleService(null,null,access,null,null,null,null,null);var actions=new CreationScheduleActions(schedules,access);
        try {
            rejects("VALIDATION_FAILED",()->actions.inspect(OWNER,Map.of("name","待选择计划入口")));
            for(String kind:List.of("ONCE","INTERVAL","CRON")) {
                var request=new LinkedHashMap<String,Object>();request.put("name","合成计划");request.put("resourceId","fixture-entry");request.put("input","{}");request.put("kind",kind);request.put("timeZone","Asia/Shanghai");
                if("ONCE".equals(kind))request.put("at","2099-11-04T09:00:00+08:00");
                if("INTERVAL".equals(kind))request.put("intervalSeconds",3600);
                if("CRON".equals(kind))request.put("cron","0 0 9 * * *");
                var preview=actions.inspect(OWNER,request);
                check(Boolean.FALSE.equals(preview.get("enabled"))&&UsageService.num(preview,"publishedVersion",0)==7&&!preview.containsKey("resources")&&!preview.containsKey("id"),"真实三种计划预检 "+kind+" 明确未启用、保留版本和时区（未持久化/未调度）");
                rejects("RESOURCE_VERSION_CHANGED",()->schedules.saveCreation(OWNER,request,6));
                request.put("enabled",true);rejects("VALIDATION_FAILED",()->actions.inspect(OWNER,request));
            }
        } finally { schedules.close(); }
    }
    public static void main(String[] args)throws Exception{lifecycle();domains();schedulePreviews();provider();System.out.println("RESOURCE_CREATION_JAVA_PASSED checks="+checks+" backend=IN_MEMORY_MAPPERS provider=LOOPBACK_NATIVE_SDK database=NOT_EXECUTED");}
}
