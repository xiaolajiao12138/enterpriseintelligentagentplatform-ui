package com.shenzhenenergy.newplatform.runtime;

import com.shenzhenenergy.newplatform.capabilities.CapabilityService;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.SecretService;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.ExecutionScope;
import com.shenzhenenergy.newplatform.knowledge.FileService;
import com.shenzhenenergy.newplatform.knowledge.KnowledgePolicy;
import com.shenzhenenergy.newplatform.knowledge.KnowledgeService;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.TextBlockEndEvent;
import io.agentscope.core.event.TextBlockStartEvent;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.ToolkitConfig;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.filesystem.spec.RemoteFilesystemSpec;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;
import reactor.core.scheduler.Schedulers;

import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

/** 每次执行创建原生 Harness/ReAct 实例，平台仅做鉴权、持久事件和用量薄适配。 */
@Service
public final class AgentExecution {
    private final AccessService access;private final CapabilityService capabilities;private final KnowledgeService knowledge;
    private final FileService files;private final SecretService secrets;private final UsageService usage;private final PersonalCapabilityTools personalTools;
    private final PgAgentStateStore states;private final PgNativeBaseStore nativeStore;
    private final ModelChatMemory chatMemory;private final AgentModelHttpTransport modelTransport;

    /** 绑定模块契约与原生 Store，不创建第二套模型/工具循环。 */
    public AgentExecution(AccessService access,CapabilityService capabilities,KnowledgeService knowledge,FileService files,
                          SecretService secrets,UsageService usage,PgAgentStateStore states,PgNativeBaseStore nativeStore,PersonalCapabilityTools personalTools,ModelChatMemory chatMemory,AgentModelHttpTransport modelTransport) {
        this.access=access;this.capabilities=capabilities;this.knowledge=knowledge;this.files=files;this.secrets=secrets;
        this.usage=usage;this.states=states;this.nativeStore=nativeStore;this.personalTools=personalTools;this.chatMemory=chatMemory;this.modelTransport=modelTransport;
    }

    /** 流程模型配置来自已发布节点，合并后仍通过原入口绑定权限检查。 */
    public Mono<Map<String,Object>> executeConfigured(ExecutionScope scope,String target,String session,String input,
            boolean singleStep,Map<String,Object> overrides,BiConsumer<String,Map<String,Object>> events) {
        Map<String,Map<String,Object>> resources=new LinkedHashMap<>(scope.resources());
        Map<String,Object> resource=new LinkedHashMap<>(resources.get(target));
        Map<String,Object> config=new LinkedHashMap<>(object(resource.get("config")));config.putAll(overrides);resource.put("config",config);resources.put(target,resource);
        return execute(new ExecutionScope(scope.actor(), scope.runId(), scope.entryResourceId(), resources,
                        scope.knowledgeAuthorization(), scope.projectKnowledgeResourceId(), scope.thinkingEnabled()),
                target, session, input, List.of(), singleStep, events);
    }

    /** 按固定发布快照运行 Agent 或单步 LLM，流式事件立即交给持久化回调。 */
    public Mono<Map<String,Object>> execute(ExecutionScope scope,String resourceId,String stateSession,String input,
                                            List<String> attachmentIds,boolean singleStep,BiConsumer<String,Map<String,Object>> events) {
        return executeDepth(scope,resourceId,stateSession,input,attachmentIds,singleStep,events,new LinkedHashSet<>());
    }

    private Mono<Map<String,Object>> executeDepth(ExecutionScope scope,String resourceId,String stateSession,String input,
            List<String> attachmentIds,boolean singleStep,BiConsumer<String,Map<String,Object>> events,Set<String> ancestors) {
        return executeProfile(scope, resourceId, stateSession, input, attachmentIds, singleStep, events, ancestors, null, "", null);
    }

    public Mono<Map<String,Object>> executeCreation(ExecutionScope scope,String session,String input,List<String> attachments,List<AgentTool> tools,String instructions,BiConsumer<String,Map<String,Object>> events) {
        return executeProfile(scope, scope.entryResourceId(), session, input, attachments, false, events, new LinkedHashSet<>(), tools, instructions, null).onErrorMap(CreationModelTransport::failure);
    }

    /**
     * 默认聊天委派时运行目标发布版本，并把中间正文留在目标任务上下文。
     */
    Mono<Map<String, Object>> executeChatResource(ExecutionScope parent, ExecutionScope target, String input,
                                                  String callId, BiConsumer<String, Map<String, Object>> events) {
        String id = target.entryResourceId();
        Map<String, Object> resource = target.resources().get(id);
        String type = UsageService.text(resource, "type");
        boolean skill = "SKILL".equals(type);
        if (input.isBlank()) return Mono.error(new ApiException(422, "VALIDATION_FAILED", "任务输入不能为空"));
        String instructions = skill ? "\n请先使用原生工具加载当前发布 Skill，再按 Skill 完成用户任务。" : "";
        BiConsumer<String, Map<String, Object>> traceEvents = (kind, payload) -> {
            if (!kind.startsWith("message.")) events.accept(kind, payload);
        };
        return executeProfile(target, id, target.runId() + ":" + callId, input, List.of(), false, traceEvents,
                Set.of(parent.entryResourceId()), null, instructions, skill ? parent : null);
    }

    private Mono<Map<String,Object>> executeProfile(ExecutionScope scope,String resourceId,String stateSession,String input,
                                                    List<String> attachmentIds, boolean singleStep, BiConsumer<String, Map<String, Object>> events, Set<String> ancestors, List<AgentTool> planningTools, String instructions, ExecutionScope skillModel) {
        return Mono.defer(()-> {
            boolean assisted=planningTools!=null;
            Set<String> path=new LinkedHashSet<>(ancestors);path.add(resourceId);
            access.requireUse(scope,resourceId);
            Map<String,Object> resource=scope.resources().get(resourceId),config=object(resource.get("config"));
            // 在任何模型请求前验证输入，提示词仅由发布配置和本次输入确定性装配。
            Object structuredInput=PromptTemplate.input(input,config);
            String systemPrompt=PromptTemplate.render(UsageService.text(config,"systemPrompt","你是企业助手，请依据可信材料回答。"),structuredInput,object(config.get("promptVariables")));
            String replyStyle=UsageService.text(config,"replyStyle").trim();
            if(!replyStyle.isEmpty())systemPrompt+="\n回复风格："+PromptTemplate.render(replyStyle,structuredInput,object(config.get("promptVariables")));
            // 个人能力仅随普通 Agent 暴露，明确保存边界，禁止自动抽取长期记忆。
            if(!singleStep&&!assisted)systemPrompt+=PersonalCapabilityTools.INSTRUCTIONS;
            systemPrompt+=instructions;
            final String assembledPrompt=systemPrompt;
            Map<String,Object> outputSchema=object(config.get("outputSchema"));
            String type=UsageService.text(resource,"type");
            // 仅默认模型主入口共享状态；流程内 LLM 与委派任务保持原来的独立键。
            boolean sharedChat = "MODEL".equals(type) && resourceId.equals(scope.entryResourceId()) && ancestors.isEmpty();
            String nativeSession=sharedChat?ModelChatMemory.session(stateSession):stateSession;
            if(sharedChat)chatMemory.initialize(scope.actor().userId(),stateSession,scope.runId());
            ExecutionScope modelScope = skillModel == null ? scope : skillModel;
            String modelId = skillModel != null ? modelScope.entryResourceId()
                    : "MODEL".equals(type) ? resourceId : UsageService.text(config, "modelId");
            access.requireUse(modelScope, modelId);
            Map<String, Object> modelConfig = object(modelScope.resources().get(modelId).get("config"));
            if(UsageService.text(modelConfig,"baseUrl").isBlank()||UsageService.text(modelConfig,"model").isBlank())
                throw new ApiException(503,"DEPENDENCY_NOT_CONFIGURED","模型地址或模型名未配置");
            int maxTokens=(int)UsageService.num(modelConfig,"maxTokens",2048);
            GenerateOptions options=GenerateOptions.builder().maxTokens(maxTokens)
                    .temperature(number(modelConfig.get("temperature"),0.3))
                    .additionalBodyParam("chat_template_kwargs", Map.of("thinking", scope.thinkingEnabled()))
                    .reasoningEffort(scope.thinkingEnabled() ? PromptTemplate.reasoningEffort(config, modelConfig) : null)
                    .executionConfig(ExecutionConfig.builder().maxAttempts(1).timeout(Duration.ofSeconds(UsageService.num(modelConfig,"timeoutSeconds",180))).build()).build();
            Model raw=OpenAIChatModel.builder().baseUrl(UsageService.text(modelConfig,"baseUrl"))
                    .modelName(UsageService.text(modelConfig,"model")).apiKey(secrets.resolve(UsageService.text(modelConfig,"credentialRef")))
                    // 保留原生模型/计量链路，HTTP 取消通过 WebClient 直接释放连接。
                    .httpTransport(sharedChat ? new CreationModelTransport(modelTransport, !assisted) : modelTransport).stream(true).generateOptions(options).build();
            AgentRunTrace trace=new AgentRunTrace(scope,resourceId,modelId, events);
            Model metered = new MeteredModel(raw, modelScope, modelId, maxTokens, usage, access, trace, skillModel == null ? null : scope);
            Toolkit toolkit=new Toolkit(ToolkitConfig.builder().parallel(false).build());
            if(assisted)planningTools.forEach(toolkit::registerAgentTool);
            else if(!singleStep) {
                capabilities.tools(scope,events).forEach(toolkit::registerAgentTool);
                personalTools.tools(scope,events).forEach(toolkit::registerAgentTool);
                boolean knowledgeBound = false;
                for (var entry : scope.resources().entrySet()) {
                    String id = entry.getKey();
                    Map<String, Object> r = entry.getValue();
                    String resourceType = UsageService.text(r, "type");
                    if ("KNOWLEDGE".equals(resourceType)) knowledgeBound = true;
                    if ("GRAPH".equals(resourceType)) toolkit.registerAgentTool(new RetrievalTool(scope, id, r));
                    if ("AGENT".equals(resourceType) && !path.contains(id))
                        toolkit.registerAgentTool(new DelegationTool(scope, id, r, path, events));
                }
                if (knowledgeBound) toolkit.registerAgentTool(new KnowledgeSearchTool(scope));
            }
            // 只登记平台显式绑定的业务工具，原生 Skill/文件工具保持摘要展示边界。
            toolkit.getToolNames().forEach(name->trace.registerTool(toolkit.getTool(name)));
            List<ContentBlock> content=new ArrayList<>();content.add(TextBlock.builder().text(input).build());
            if(!attachmentIds.isEmpty()) {
                Map<String,Object> context=knowledge.fileContext(scope.actor(),attachmentIds);
                content.add(TextBlock.builder().text("用户上传材料：\n"+JsonUtils.getJsonCodec().toJson(context)).build());
                for(String id:attachmentIds) {
                    // 图片转换为原生消息块后立即释放S3临时副本，本地持久文件由句柄保留。
                    try (var source=files.openReadable(scope.actor(),id)) {String mime=files.entry(id).mimeType();
                        if(mime!=null&&mime.startsWith("image/")) content.add(ImageBlock.builder().source(Base64Source.builder().mediaType(mime).data(Base64.getEncoder().encodeToString(Files.readAllBytes(source.path()))).build()).build());
                    } catch(java.io.IOException ex) {throw new ApiException(422,"FILE_READ_FAILED","读取附件失败");}
                }
            }
            Msg message=Msg.builder().name(scope.actor().displayName()).role(MsgRole.USER).content(content).build();
            RuntimeContext context=RuntimeContext.builder().userId(scope.actor().userId()).sessionId(nativeSession).build();
            AtomicReference<Msg> result=new AtomicReference<>();
            // 原生 remote filesystem 使用 SESSION 隔离；Shell、动态子代理和自动写记忆均关闭，固定能力由发布资源提供。
            return Flux.using(()-> {
                HarnessAgent.Builder builder=HarnessAgent.builder().name(UsageService.text(resource,"name","Agent"))
                        .agentId(sharedChat?ModelChatMemory.AGENT_ID:resourceId).sysPrompt(outputPrompt(assembledPrompt,outputSchema))
                        // AgentScope 2.0.4要求正数预算；1保证原生模型调用仅尝试一次。
                        .model(metered).toolkit(toolkit).maxIters(singleStep ? 1 : (int) UsageService.num(config, "maxSteps", 12)).maxRetries(1)
                        .modelExecutionConfig(ExecutionConfig.builder().maxAttempts(1).timeout(Duration.ofSeconds(UsageService.num(modelConfig,"timeoutSeconds",180))).build())
                        .stateStore(states).defaultSessionId(nativeSession).workspace(files.workingDirectory(scope.runId()))
                        .filesystem(new RemoteFilesystemSpec(nativeStore).isolationScope(IsolationScope.SESSION))
                        .disableShellTool().disableWebTools().disableSubagents().disableDynamicSubagents()
                        .disableMemoryTools().disableMemoryHooks().disableWorkspaceContext().disableAtPathExpansion()
                        .disableToolsConfig().disableTranscript().disableCompaction().disableToolResultEviction()
                        .disableDefaultWorkspaceSkills().enableAgentTracingLog(false).skillsEnabled(!singleStep);
                if (assisted) builder.disableDynamicSkills().skillRepository(ResourceCreationSkill.INSTANCE);
                else if (!singleStep) builder.skillRepository(capabilities.skillRepository(scope));
                HarnessAgent agent=builder.build();
                // Skill 可读其固定资源；模型不能改写缓存/工作区，更不能写代码后执行。
                agent.getToolkit().removeTool("write_file");agent.getToolkit().removeTool("edit_file");
                        if (sharedChat) {
                            for (String name : new ArrayList<>(agent.getToolkit().getToolNames())) {
                                if (!assisted || (!ResourceCreationSkill.TOOL.equals(name)
                                        && planningTools.stream().noneMatch(tool -> tool.getName().equals(name)))) {
                                    agent.getToolkit().removeTool(name);
                                }
                            }
                        }
                return agent;
            },agent->agent.streamEvents(message,context)
                    .publishOn(Schedulers.boundedElastic()).doOnNext(event->mapEvent(event,result,events,resourceId,trace))
                    .doOnCancel(()->{trace.finishTools("CANCELLED");agent.interrupt();}),HarnessAgent::close)
                    .timeout(Duration.ofSeconds(UsageService.num(config,"timeoutSeconds",600)),Schedulers.boundedElastic())
                    .doOnError(error->trace.finishTools("FAILED"))
                    .doOnComplete(()->trace.finishTools("INTERRUPTED"))
                    .then(Mono.fromSupplier(()-> {
                        Msg finalMessage=result.get();
                        if(finalMessage==null) throw new ApiException(502,"MODEL_OUTPUT_INVALID","Agent 未产生最终结果");
                        return outputResult(finalMessage,outputSchema);
                    }));
        }).subscribeOn(Schedulers.boundedElastic());
    }

    private void mapEvent(AgentEvent event,AtomicReference<Msg> result,BiConsumer<String,Map<String,Object>> sink,String agentId,AgentRunTrace trace) {
        // 原有回答增量继续走原持久语义；新增轨迹由旁路适配器隔离写入失败。
        if(event instanceof TextBlockStartEvent start) sink.accept("message.started",Map.of("agentId",agentId,"messageId",start.getReplyId(),"blockId",start.getBlockId()));
        else if(event instanceof TextBlockEndEvent end) sink.accept("message.completed",Map.of("agentId",agentId,"messageId",end.getReplyId(),"blockId",end.getBlockId()));
        else if(event instanceof TextBlockDeltaEvent d) sink.accept("message.delta",Map.of("agentId",agentId,"messageId",d.getReplyId(),"blockId",d.getBlockId(),"delta",d.getDelta(),"nativeType",event.getType().name()));
        else if(event instanceof AgentResultEvent r) result.set(r.getResult());
        else trace.onEvent(event);
    }

    @SuppressWarnings("unchecked") static Map<String,Object> object(Object v){return v instanceof Map<?,?> m?(Map<String,Object>)m:Map.of();}
    /** 省略或空输出Schema保持普通文本提示，仅显式非空约定才要求JSON。 */
    private static String outputPrompt(String prompt,Map<String,Object> schema){return schema.isEmpty()?prompt:prompt+"\n请严格输出符合以下JSON Schema的JSON："+JsonUtils.getJsonCodec().toJson(schema);}
    /** 保留原生最终文本与消息标识；非空输出Schema才增加已校验的结构化数据。 */
    private static Map<String,Object> outputResult(Msg message,Map<String,Object> schema){
        Map<String,Object> output=new LinkedHashMap<>();output.put("text",message.getTextContent());output.put("messageId",message.getId());
        if(!schema.isEmpty())output.put("data",structuredOutput(message.getTextContent(),schema));
        return output;
    }
    /** 模型输出格式或字段不符合约定时保持模型错误语义，字段路径仍用于定位。 */
    private static Object structuredOutput(String text,Map<String,Object> schema){
        Object data;try{data=JsonUtils.getJsonCodec().fromJson(text,Object.class);}
        catch(RuntimeException error){throw new ApiException(422,"MODEL_OUTPUT_INVALID","结构化模型输出不是有效JSON");}
        try{RuntimeSchema.validate(data,schema,"output");}
        catch(ApiException error){throw new ApiException(422,"MODEL_OUTPUT_INVALID",error.getMessage());}
        return data;
    }
    private static double number(Object v,double fallback){return v instanceof Number n?n.doubleValue():fallback;}

    /** 原生 Model 装饰器，在每轮真实 HTTP 调用前预留、结束后按提供商用量结算。 */
    private static final class MeteredModel implements Model {
        private final Model delegate;private final ExecutionScope scope;private final String id;private final int maxTokens;private final UsageService usage;private final AccessService access;private final AgentRunTrace trace;
        private final ExecutionScope skillScope;

        MeteredModel(Model delegate, ExecutionScope scope, String id, int maxTokens, UsageService usage, AccessService access, AgentRunTrace trace, ExecutionScope skillScope) {
            this.delegate = delegate;
            this.scope = scope;
            this.id = id;
            this.maxTokens = maxTokens;
            this.usage = usage;
            this.access = access;
            this.trace = trace;
            this.skillScope =skillScope;}
        /** 保留原生流与工具 schema，不预聚合模型文本。 */
        @Override public Flux<ChatResponse> stream(List<Msg> messages,List<ToolSchema> tools,GenerateOptions options){
            return Flux.defer(()-> {
                // 工具往返期间可能撤权或调岗，每轮刷新身份并按当前组织预留额度。
                ExecutionScope freshScope=access.currentScope(scope);access.requireUse(freshScope, id);
                if (skillScope != null) access.requireUse(skillScope, skillScope.entryResourceId());
                String call=usage.begin(freshScope,id,"CHAT",-1,maxTokens);AtomicReference<ChatUsage> reported=new AtomicReference<>();AtomicBoolean settled=new AtomicBoolean();
                AgentRunTrace.ModelCall modelCall=trace.modelStarted(call);
                // 延迟创建流，提供商同步抛错也必须进入原有用量结算和真实调用终态。
                return Flux.defer(()->delegate.stream(messages,tools,options)).publishOn(Schedulers.boundedElastic())
                        .doOnNext(r->{if(r.getUsage()!=null)reported.set(r.getUsage());})
                        .doOnComplete(()->settle(call,reported.get(),null,settled,modelCall))
                        .doOnError(error->settle(call,reported.get(),error.getClass().getSimpleName(),settled,modelCall))
                        // 取消轨迹先同步终止，账本仍沿用原有有界线程异步结算，避免被运行终态过滤。
                        .doOnCancel(()->trace.modelFinished(modelCall,reported.get(),"CANCELLED"))
                        .doFinally(signal->{if(signal==SignalType.CANCEL)Schedulers.boundedElastic().schedule(()->settle(call,reported.get(),"CANCELLED",settled,modelCall));});
            }).subscribeOn(Schedulers.boundedElastic());
        }
        private void settle(String call,ChatUsage u,String error,AtomicBoolean settled,AgentRunTrace.ModelCall modelCall){
            if(settled.compareAndSet(false,true)){
                // HTTP 流结束即固定耗时，用量账本的数据库耗时不计入模型响应时间。
                trace.modelFinished(modelCall,u,error);
                usage.settle(call,u==null?Map.of():Map.of("input_tokens",u.getInputTokens(),"output_tokens",u.getOutputTokens(),"total_tokens",u.getTotalTokens(),"cached_tokens",u.getCachedTokens()),error);
            }
        }
        /** 原样返回提供商配置的模型名。 */
        @Override public String getModelName(){return delegate.getModelName();}
        /** 传递原生结构化输出能力。 */
        @Override public boolean supportsNativeStructuredOutput(){return delegate.supportsNativeStructuredOutput();}
        /** 传递带工具的原生结构化输出能力。 */
        @Override public boolean supportsNativeStructuredOutputWithTools(){return delegate.supportsNativeStructuredOutputWithTools();}
        /** 传递原生上下文窗口配置。 */
        @Override public int getContextWindowSize(){return delegate.getContextWindowSize();}
    }

    /**
     * 将所有已绑定知识库收敛为一个模型可见工具，知识库范围由服务端Run授权快照决定。
     */
    private final class KnowledgeSearchTool implements AgentTool {
        private static final Set<String> PARAMETERS = Set.of("query", "topK");
        private final ExecutionScope scope;

        KnowledgeSearchTool(ExecutionScope scope) {
            this.scope = scope;
        }

        @Override
        public String getName() {
            return "search_knowledge";
        }

        @Override
        public String getDescription() {
            return "检索本次运行已授权的知识资料，返回相关片段和引用";
        }

        @Override
        public Map<String, Object> getParameters() {
            return Map.of("type", "object", "properties", Map.of(
                    "query", Map.of("type", "string"), "topK", Map.of("type", "integer", "minimum", 1, "maximum", 50)), "required", List.of("query"));
        }

        @Override
        public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
            return Mono.fromCallable(() -> {
                Map<String, Object> input = param.getInput() == null ? Map.of() : param.getInput();
                for (String key : input.keySet())
                    if (!PARAMETERS.contains(key))
                        throw new ApiException(400, "VALIDATION_FAILED", "search_knowledge仅支持query和topK参数");
                String query = UsageService.text(input, "query");
                if (query.isBlank()) throw new ApiException(400, "VALIDATION_FAILED", "query不能为空");
                int topK = (int) UsageService.num(input, "topK", 5);
                topK = Math.max(1, Math.min(topK, 50));
                List<Map<String, Object>> items = new ArrayList<>();
                List<Map<String, Object>> warnings = new ArrayList<>();
                Set<String> modes = new LinkedHashSet<>();
                for (var entry : scope.resources().entrySet()) {
                    String id = entry.getKey();
                    Map<String, Object> resource = entry.getValue();
                    if (!"KNOWLEDGE".equals(UsageService.text(resource, "type"))) continue;
                    if (!scope.projectKnowledgeResourceId().isBlank() && !id.equals(scope.projectKnowledgeResourceId()))
                        continue;
                    Map<String, Object> config = object(resource.get("config"));
                    KnowledgePolicy policy = KnowledgePolicy.resolve(config);
                    if (policy == KnowledgePolicy.INVESTMENT_PROJECT_V1 && !scope.knowledgeAuthorization().allowsProject(UsageService.text(config, "projectId")))
                        continue;
                    Map<String, Object> result = knowledge.search(scope, id, query, topK);
                    modes.add(UsageService.text(result, "mode"));
                    Object rawItems = result.get("items");
                    if (rawItems instanceof List<?> values) for (Object value : values)
                        if (value instanceof Map<?, ?> map) {
                            Map<String, Object> item = new LinkedHashMap<>();
                            map.forEach((key, itemValue) -> item.put(String.valueOf(key), itemValue));
                            item.put("knowledgeName", UsageService.text(resource, "name", id));
                            items.add(item);
                        }
                    Object rawWarnings = result.get("warnings");
                    if (rawWarnings instanceof List<?> values) for (Object value : values)
                        if (value instanceof Map<?, ?> map) {
                            Map<String, Object> warning = new LinkedHashMap<>();
                            map.forEach((key, itemValue) -> warning.put(String.valueOf(key), itemValue));
                            warning.put("knowledgeName", UsageService.text(resource, "name", id));
                            warnings.add(warning);
                        }
                }
                items.sort(Comparator.comparingDouble((Map<String, Object> item) -> number(item.get("score"), 0)).reversed());
                if (items.size() > topK) items = new ArrayList<>(items.subList(0, topK));
                String mode = modes.contains("MIXED") || modes.size() > 1 ? "MIXED" : modes.stream().findFirst().orElse("NONE");
                return ToolResultBlock.text(JsonUtils.getJsonCodec().toJson(Map.of("items", items, "warnings", warnings, "query", query, "mode", mode)));
            }).subscribeOn(Schedulers.boundedElastic());
        }

        @Override
        public boolean isReadOnly() {
            return true;
        }
    }

    /** 将已绑定知识/图谱暴露为原生 AgentTool，所有目标 ID 都由程序固定。 */
    private final class RetrievalTool implements AgentTool {
        private final ExecutionScope scope;private final String id;private final Map<String,Object> resource;
        RetrievalTool(ExecutionScope scope,String id,Map<String,Object> resource){this.scope=scope;this.id=id;this.resource=resource;}
        /** 工具名只使用服务端生成的资源 ID。 */
        @Override public String getName(){return "retrieve_"+id.replace("-","");}
        /** 提供已发布资源名称作为模型选择依据。 */
        @Override public String getDescription(){return "检索"+UsageService.text(resource,"name");}
        /** 仅开放查询和结果数量，禁止模型替换资源标识。 */
        @Override public Map<String,Object> getParameters(){return Map.of("type","object","properties",Map.of("query",Map.of("type","string"),"topK",Map.of("type","integer")),"required",List.of("query"));}
        /** 在隔离阻塞执行器读取授权范围内的真实知识内容。 */
        @Override public Mono<ToolResultBlock> callAsync(ToolCallParam param){return Mono.fromCallable(()-> {
            access.requireUse(scope,id);String query=UsageService.text(param.getInput(),"query");
            if(query.isBlank())throw new ApiException(400,"VALIDATION_FAILED","query不能为空");
            Map<String,Object> data="GRAPH".equals(resource.get("type"))?knowledge.graphQuery(scope,id,param.getInput()):knowledge.search(scope,id,query,(int)UsageService.num(param.getInput(),"topK",5));
            return ToolResultBlock.text(JsonUtils.getJsonCodec().toJson(data));
        }).subscribeOn(Schedulers.boundedElastic());}
        /** 检索工具不修改业务系统。 */
        @Override public boolean isReadOnly(){return true;}
    }

    /** 原生工具委派绑定 Agent，保留最初入口权限；串行工具配置和无环调用路径限制子任务扩张。 */
    private final class DelegationTool implements AgentTool {
        private final ExecutionScope scope;private final String id;private final Map<String,Object> resource;private final Set<String> ancestors;private final BiConsumer<String,Map<String,Object>> events;
        DelegationTool(ExecutionScope scope,String id,Map<String,Object> resource,Set<String> ancestors,BiConsumer<String,Map<String,Object>> events){this.scope=scope;this.id=id;this.resource=resource;this.ancestors=Set.copyOf(ancestors);this.events=events;}
        /** 程序固定目标资源，模型只能提供任务文本。 */
        @Override public String getName(){return "delegate_"+id.replace("-","");}
        /** 使用已发布子Agent名称说明职责。 */
        @Override public String getDescription(){return "委派给"+UsageService.text(resource,"name");}
        /** 禁止模型替换目标资源、用户或入口上下文。 */
        @Override public Map<String,Object> getParameters(){return Map.of("type","object","properties",Map.of("input",Map.of("type","string")),"required",List.of("input"));}
        /** 子Agent结束才返回工具结果，取消向下传播并由原生using清理实例。 */
        @Override public Mono<ToolResultBlock> callAsync(ToolCallParam param){String input=UsageService.text(param.getInput(),"input");if(input.isBlank())return Mono.error(new ApiException(400,"VALIDATION_FAILED","子Agent任务不能为空"));return executeDepth(scope,id,scope.runId()+":"+param.getToolUseBlock().getId(),input,List.of(),false,events,ancestors).map(result->ToolResultBlock.text(JsonUtils.getJsonCodec().toJson(result)));}
    }

}
