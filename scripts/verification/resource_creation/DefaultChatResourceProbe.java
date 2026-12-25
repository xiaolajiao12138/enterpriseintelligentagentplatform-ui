package com.shenzhenenergy.newplatform.runtime;

import com.shenzhenenergy.newplatform.assets.ResourceService;
import com.shenzhenenergy.newplatform.capabilities.CapabilityService;
import com.shenzhenenergy.newplatform.capabilities.CurrentIdentityJavaQueryTool;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.PageRequest;
import com.shenzhenenergy.newplatform.core.PageResult;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.SecretService;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.identity.ExecutionScope;
import com.shenzhenenergy.newplatform.identity.IdentityService;
import com.shenzhenenergy.newplatform.knowledge.FileService;
import com.shenzhenenergy.newplatform.knowledge.KnowledgePolicy;
import com.shenzhenenergy.newplatform.knowledge.KnowledgePolicyService;
import com.shenzhenenergy.newplatform.operations.AuditChainService;
import com.shenzhenenergy.newplatform.persistence.access.AccessData;
import com.shenzhenenergy.newplatform.persistence.access.AccessMapper;
import com.shenzhenenergy.newplatform.persistence.assets.AssetData;
import com.shenzhenenergy.newplatform.persistence.assets.ResourceCatalogFilter;
import com.shenzhenenergy.newplatform.persistence.operations.AuditRow;
import com.shenzhenenergy.newplatform.persistence.operations.OperationsData;
import com.shenzhenenergy.newplatform.persistence.operations.OperationsMapper;
import com.shenzhenenergy.newplatform.persistence.runtime.CreationData;
import com.shenzhenenergy.newplatform.persistence.runtime.CreationMapper;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeData;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeMapper;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import com.shenzhenenergy.newplatform.persistence.shared.TransactionMapper;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.skill.repository.FileSystemSkillRepository;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.util.JsonUtils;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.session.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Scheduler;

import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import java.util.stream.IntStream;

/** 使用真实权限、工具、AgentScope 和 Run 受理。持久层、模型服务、目录列表和下游能力为合成数据。 */
public final class DefaultChatResourceProbe {
    private static final Actor USER = CreationProbe.OWNER.withRequest("fixture-request");
    private static final String MODEL = "default-model";
    private static final String TEAM = "team-agent";
    private static final String FLOW = "team-flow";
    private static final String TOOL = "bound-tool";
    private static final String MCP = "team-mcp";
    private static final String HIDDEN = "hidden-agent";
    private static final String POLICY = "knowledge-policy";
    private static final String MISSING_SCRIPT = "script-without-body";

    private static final class Assets extends AssetData {
        final Map<String, RecordDocument> current = new LinkedHashMap<>();
        final Map<String, RecordDocument> versions = new LinkedHashMap<>();

        Assets() {
            super(null, null, null, null, null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null, null, null, null);
        }

        void add(String id, String owner, String type, int version, Map<String, Object> config, Map<String, Object> dependencies) {
            var content = new LinkedHashMap<String, Object>();
            content.put("id", id);
            content.put("name", id.equals(HIDDEN) ? "不可见智能体名称" : id);
            content.put("type", type);
            content.put("status", version > 0 ? "PUBLISHED" : "DRAFT");
            content.put("publishedVersion", version);
            content.put("description", "合成资源");
            content.put("config", config);
            content.put("bindings", List.copyOf(dependencies.keySet()));
            content.put("bindingVersions", dependencies);
            var record = new RecordDocument("resource", id, owner, id, content, 1, "", "");
            current.put(id, record);
            if (version > 0) versions.put(id + ":" + version, record);
        }

        @Override public Optional<RecordDocument> findResource(String id) { return Optional.ofNullable(current.get(id)); }
        @Override public RecordDocument getResourceVersion(String id) {
            return Optional.ofNullable(versions.get(id)).orElseThrow(() -> new ApiException(404, "NOT_FOUND", "合成发布版本不存在"));
        }
        @Override public String resolveSnapshot(String id, Map<String, Object> snapshot) { return id + ":" + snapshot.get("publishedVersion"); }
        @Override public Map<String, String> resolveSnapshots(Map<String, Map<String, Object>> snapshots) {
            var result = new LinkedHashMap<String, String>();
            snapshots.forEach((id, snapshot) -> result.put(id, resolveSnapshot(id, snapshot)));
            return result;
        }
    }

    private record Reply(ToolResultState state, Map<String, Object> body) {}
    private record ModelRequest(String model, Object thinking, Object reasoningEffort) {}

    private static Reply call(AgentTool tool, String id, Map<String, Object> args) {
        var use = ToolUseBlock.builder().id(id).name(tool.getName()).input(args).build();
        var result = tool.callAsync(ToolCallParam.builder().toolUseBlock(use).input(args).build()).block(Duration.ofSeconds(20));
        return new Reply(result.getState(), AgentExecution.object(JsonUtils.getJsonCodec()
                .fromJson(((TextBlock) result.getOutput().getFirst()).getText(), Object.class)));
    }

    private static void check(boolean value, String message) {
        CreationProbe.check(value, message);
    }

    private static void verify(HttpServer provider, Path directory, List<String> nextTurnRequests) throws Exception {
        var assets = new Assets();
        String url = "http://127.0.0.1:" + provider.getAddress().getPort() + "/v1";
        assets.add(MODEL, USER.userId(), "MODEL", 1,
                Map.of("baseUrl", url, "model", "fixture-root", "capabilities", List.of("CHAT")), Map.of());
        assets.add("team-model", "other-owner", "MODEL", 1,
                Map.of("baseUrl", url, "model", "fixture-child", "capabilities", List.of("CHAT")), Map.of());
        assets.add(TOOL, "other-owner", "TOOL", 1,
                Map.of("kind", "HTTP", "readOnly", true, "inputSchema", Map.of("type", "object")), Map.of());
        assets.add(TEAM, "other-owner", "AGENT", 1,
                Map.of("modelId", "team-model", "systemPrompt", "目标智能体自己的合成提示词"), Map.of("team-model", 1, TOOL, 1));
        assets.add(HIDDEN, "other-owner", "AGENT", 1, Map.of("systemPrompt", "不可见配置"), Map.of());
        assets.add("draft", USER.userId(), "AGENT", 0, Map.of(), Map.of());
        assets.add("other-tool", USER.userId(), "TOOL", 1,
                Map.of("kind", "JAVA", "handlerId", "current_identity"), Map.of());
        assets.add(POLICY, USER.userId(), "TOOL", 1, Map.of("kind", KnowledgePolicy.RESOURCE_KIND), Map.of());
        assets.add(MISSING_SCRIPT, USER.userId(), "SCRIPT", 1, Map.of(), Map.of());
        assets.add(MCP, USER.userId(), "MCP", 1,
                Map.of("allowedTools", List.of("public"), "tools", List.of(Map.of("name", "hidden"), Map.of("name", "public", "secret", "不应返回"))), Map.of());
        assets.add("knowledge", USER.userId(), "KNOWLEDGE", 1, Map.of(), Map.of());
        assets.add("graph", USER.userId(), "GRAPH", 1, Map.of(), Map.of());
        assets.add("text-model", USER.userId(), "MODEL", 1,
                Map.of("baseUrl", url, "model", "fixture-text", "capabilities", List.of("CHAT")), Map.of());
        assets.add("slow-model", "other-owner", "MODEL", 1,
                Map.of("baseUrl", url, "model", "fixture-slow", "capabilities", List.of("CHAT")), Map.of());
        assets.add("slow-agent", USER.userId(), "AGENT", 1,
                Map.of("modelId", "slow-model", "timeoutSeconds", 1), Map.of("slow-model", 1));
        assets.add(FLOW, "other-owner", "WORKFLOW", 1, Map.of(
                "nodes", List.of(Map.of("id", "start", "type", "START"), Map.of("id", "end", "type", "END")),
                "edges", List.of(Map.of("source", "start", "target", "end"))), Map.of());

        var granted = new java.util.HashSet<>(Set.of(TEAM, FLOW));
        var mapper = (AccessMapper) Proxy.newProxyInstance(AccessMapper.class.getClassLoader(), new Class<?>[]{AccessMapper.class},
                (proxy, method, args) -> {
                    if (!method.getName().equals("matchingBundleActions")) throw new AssertionError(method.getName());
                    return USER.userId().equals(args[0]) && "USE".equals(args[3]) && granted.contains(args[2])
                            ? List.of(Map.of("type", "FIXTURE", "action", "USE")) : List.of();
                });
        var grants = new AccessData(mapper, null);
        var identity = new IdentityService(null, null, null, null, "disabled", "") {
            @Override public Actor require(ServerWebExchange exchange) { return USER; }
            @Override public Actor current(Actor actor) { return actor; }
            @Override public Actor actor(String id) { return USER; }
        };
        var memory = new CreationProbe.Memory();
        var transaction = new ReentrantLock();
        var manager = new PlatformTransactionManager() {
            @Override public TransactionStatus getTransaction(TransactionDefinition definition) {
                transaction.lock();
                return new SimpleTransactionStatus();
            }
            @Override public void commit(TransactionStatus status) { transaction.unlock(); }
            @Override public void rollback(TransactionStatus status) { transaction.unlock(); }
        };
        var storage = new PersistenceSupport(CreationProbe.JSON, memory.mapper(TransactionMapper.class), new TransactionTemplate(manager));
        var records = new RuntimeData(memory.mapper(RuntimeMapper.class), storage, assets);
        var data = new CreationData(memory.mapper(CreationMapper.class), storage);
        var access = new AccessService(grants, assets, records, identity);
        var catalog = new ResourceService(null, null, null, null, null, null, null, null) {
            @Override public Object list(Actor actor, CatalogRequest request, PageRequest page, List<String> allowedTypes,
                                         String excludedToolKind) {
                if (!"USE".equals(request.action()) || !"PUBLISHED".equals(request.status())) throw new AssertionError("目录须按发布态和USE查询");
                var items = assets.current.values().stream().filter(resource -> request.type().isBlank() || request.type().equals(resource.data().get("type")))
                        .filter(resource -> allowedTypes.contains(resource.data().get("type")))
                        .filter(resource -> !"TOOL".equals(resource.data().get("type")) || excludedToolKind == null
                                || !excludedToolKind.equals(AgentExecution.object(resource.data().get("config")).get("kind")))
                        .filter(resource -> ((Number) resource.data().get("publishedVersion")).intValue() > 0)
                        .filter(resource -> request.q().isBlank() || UsageService.text(resource.data(), "name").contains(request.q()))
                        .filter(resource -> access.can(actor, resource.id(), "USE")).map(resource -> {
                            var item = new LinkedHashMap<>(resource.data());
                            item.put("actions", List.of("USE"));
                            return item;
                        }).toList();
                return PageResult.of(page, items, items.size());
            }
        };
        var files = new FileService(null, storage, access, directory.toString(), 10_000, null, null, null);
        var auditRows = memory.table(AuditRow.class);
        var operationsMapper = (OperationsMapper) Proxy.newProxyInstance(OperationsMapper.class.getClassLoader(),
                new Class<?>[]{OperationsMapper.class}, (proxy, method, arguments) -> switch (method.getName()) {
                    // 直接保留 JDBC 时间戳的微秒精度，避免内存 Mapper 的 JSON 拷贝只保留毫秒。
                    case "insertAudit" -> {
                        var row = (AuditRow) arguments[0];
                        auditRows.put(row.id, row);
                        yield 1;
                    }
                    case "findAudit" -> auditRows.get(arguments[0]);
                    default -> memory.invoke(proxy, method, arguments);
                });
        var operations = new OperationsData(operationsMapper, storage);
        var usage = new UsageService(records, identity, new AuditChainService(operations, storage, manager), operations, assets);
        var states = new PgAgentStateStore(records);
        var capability = new CapabilityService(access, null, null, null, null, usage, List.of(new CurrentIdentityJavaQueryTool())) {
            @Override public Map<String, Object> invoke(ExecutionScope scope, String id, Map<String, Object> arguments,
                                                        BiConsumer<String, Map<String, Object>> events) {
                if (MISSING_SCRIPT.equals(id)) throw new ApiException(404, "CONTENT_NOT_FOUND", "合成脚本缺少正文");
                return super.invoke(scope, id, arguments, events);
            }
            @Override public FileSystemSkillRepository skillRepository(ExecutionScope scope) {
                return new FileSystemSkillRepository(directory.resolve("skills"));
            }
        };
        Files.createDirectories(directory.resolve("skills"));
        var agents = new AgentExecution(access, capability, null, files,
                new SecretService(null, "") {
                    @Override public String resolve(String ref) { return "synthetic-test-value"; }
                }, usage, states, new PgNativeBaseStore(records), new PersonalCapabilityTools(access, null, files),
                new ModelChatMemory(records, states, new ChatHistoryService(records, files)), new AgentModelHttpTransport(WebClient.builder()));
        var runs = new RunService(records, access, identity, agents, new WorkflowEngine(agents, capability, null, access), usage, files, 1, 16);
        var workers = RunService.class.getDeclaredField("workers");
        workers.setAccessible(true);
        ((Scheduler) workers.get(runs)).dispose();
        workers.set(runs, new CreationProbe.NoDispatch());

        var chat = new DefaultChatResources(access, catalog, capability, null, new KnowledgePolicyService(null, null), agents);
        ExecutionScope parent = access.scope(USER, "default-chat-parent", MODEL);
        var tools = chat.tools(parent, (kind, payload) -> {});
        AgentTool lookup = tools.getFirst(), invoke = tools.getLast();
        Reply page = call(lookup, "listing", Map.of("type", "AGENT"));
        check(page.state == ToolResultState.SUCCESS && UsageService.num(page.body, "total", 0) == 2
                && !page.body.toString().contains("config") && !page.body.toString().contains(HIDDEN),
                "目录使用当前账号USE、发布态和安全投影");
        check(page.body.toString().contains("resourceId=" + TEAM), "资源列表返回与调用参数一致的 resourceId");
        check(TEAM.equals(call(lookup, "agent-detail", Map.of("resourceId", TEAM)).body.get("resourceId")),
                "资源详情返回同一个 resourceId");
        Reply unavailable = call(invoke, "unauthorized", Map.of("resourceId", HIDDEN, "input", "合成任务"));
        check(unavailable.state == ToolResultState.ERROR && unavailable.body.get("code").equals("PERMISSION_DENIED")
                && !unavailable.body.toString().contains("不可见智能体名称"), "猜测无权限资源ID无法执行或看到名称");
        Reply unknown = call(invoke, "unknown", Map.of("resourceId", "wrong-agent-id"));
        check(unknown.state == ToolResultState.ERROR && unknown.body.equals(unavailable.body)
                && UsageService.text(unknown.body, "message").contains("resourceId"), "错误和无权限的ID返回同一重新查询提示");
        check(call(lookup, "draft", Map.of("resourceId", "draft")).body.get("code").equals("RESOURCE_NOT_PUBLISHED"),
                "自有草稿不进入默认聊天运行范围");
        check(call(lookup, "mcp", Map.of("resourceId", MCP)).body.get("tools").toString().contains("public")
                && !call(lookup, "mcp2", Map.of("resourceId", MCP)).body.toString().contains("hidden"),
                "MCP 参数目录限发布允许列表");
        var admin = new Actor("fixture-admin", "合成管理员", List.of(), List.of(), List.of(), true, Map.of(), "", "admin-request");
        var adminTools = chat.tools(access.scope(admin, "admin-chat-parent", MODEL), (kind, payload) -> {});
        var identityResult = call(adminTools.getLast(), "direct-tool", Map.of("resourceId", "other-tool"));
        check(identityResult.state == ToolResultState.SUCCESS && admin.userId().equals(identityResult.body.get("userId")),
                "管理员直接调用Java工具取得当前调用者身份");
        var audit = operations.getAudit(auditRows.keySet().iterator().next()).data();
        check("CAPABILITY_SUCCEEDED".equals(audit.get("action")) && "other-tool".equals(audit.get("resourceId"))
                && admin.requestId().equals(audit.get("requestId")), "调用成功审计关联当前资源和请求");
        check(call(invoke, "bound-only", Map.of("resourceId", TOOL)).body.get("code").equals("PERMISSION_DENIED"),
                "智能体随用依赖不可被默认聊天独立调用");

        Reply mixed = call(lookup, "untyped", Map.of());
        check(mixed.state == ToolResultState.SUCCESS && UsageService.num(mixed.body, "total", 0) == 7
                && mixed.body.toString().contains(TEAM) && !mixed.body.toString().contains(FLOW)
                && !mixed.body.toString().contains(MODEL) && !mixed.body.toString().contains(POLICY),
                "未指定类型的目录在分页计数前排除模型、工作流和知识策略");
        Reply toolsOnly = call(lookup, "tools-only", Map.of("type", "TOOL"));
        check(UsageService.num(toolsOnly.body, "total", 0) == 1 && !toolsOnly.body.toString().contains(POLICY),
                "按工具类型查找仍排除知识策略");
        for (AgentTool tool : tools) {
            Reply denied = call(tool, "policy-" + tool.getName(), Map.of("resourceId", POLICY));
            check(denied.state == ToolResultState.ERROR && "POLICY_RESOURCE_ONLY".equals(denied.body.get("code")),
                    "以ID直接访问知识策略返回绑定专用错误");
        }
        Reply missingContent = call(invoke, "missing-content", Map.of("resourceId", MISSING_SCRIPT));
        check(missingContent.state == ToolResultState.ERROR && "CONTENT_NOT_FOUND".equals(missingContent.body.get("code"))
                && UsageService.text(missingContent.body, "message").contains("正文"), "固定脚本失败明确指出缺正文");
        for (var excluded : Map.of("MODEL", "text-model", "WORKFLOW", FLOW).entrySet()) {
            check(call(lookup, "typed-" + excluded.getKey(), Map.of("type", excluded.getKey())).state == ToolResultState.ERROR,
                    "拒绝按类型查询 " + excluded.getKey());
            check(call(lookup, "detail-" + excluded.getKey(), Map.of("resourceId", excluded.getValue())).state == ToolResultState.ERROR,
                    "拒绝按 ID 查看 " + excluded.getKey());
            check(call(invoke, "invoke-" + excluded.getKey(), Map.of("resourceId", excluded.getValue(), "input", "{}")).state == ToolResultState.ERROR,
                    "拒绝按 ID 调用 " + excluded.getKey());
            var planner = new CreationService(data, records, runs, identity, access, agents, null, CreationProbe.JSON, chat);
            var creationLookup = new CreationPlanningTools(planner, null, access, parent).tools().getFirst();
            CreationProbe.rejects("VALIDATION_FAILED", () -> call(creationLookup, "plan-lookup", Map.of("type", excluded.getKey())));
        }
        var workflowSession = runs.createSession(USER, "用户打开工作流", FLOW);
        var workflowRun = runs.start(USER, workflowSession.get("id").toString(), FLOW, "{}", List.of(), "user-flow");
        check("QUEUED".equals(workflowRun.get("status")), "用户可从工作流专属入口启动已授权工作流");

        var knowledgeSchema = call(lookup, "knowledge-schema", Map.of("resourceId", "knowledge")).body.get("argumentsSchema");
        var graphSchema = call(lookup, "graph-schema", Map.of("resourceId", "graph")).body.get("argumentsSchema");
        check(knowledgeSchema.toString().contains("topK") && graphSchema.toString().contains("startId")
                && graphSchema.toString().contains("endId"), "知识库与图谱返回各自的调用参数契约");
        var selectedModel = access.scope(USER, "user-text-run", "text-model");
        var text = agents.execute(selectedModel, "text-model", "user-text-session", "单次问答", List.of(), true, (kind, payload) -> {})
                .block(Duration.ofSeconds(20));
        check(text.get("text").equals("独立纯文本答案"), "用户选中的对话模型可按原有路径回答");
        Reply timeout = call(invoke, "slow-agent", Map.of("resourceId", "slow-agent", "input", "等待超时"));
        check(timeout.state == ToolResultState.ERROR && timeout.body.get("code").equals("RESOURCE_CALL_TIMEOUT"),
                "目标智能体超时转为可处理的工具失败");

        var session = runs.createSession(USER, "默认聊天夹具", MODEL);
        var run = runs.startCreation(USER, session.get("id").toString(), MODEL, "请调用授权智能体", List.of(), "root-call", Map.of());
        var creation = new CreationService(data, records, runs, identity, access, agents, null, CreationProbe.JSON, chat);
        var outcome = creation.execute(records.getRun(run.get("id").toString()),
                access.scope(USER, run.get("id").toString(), MODEL)).block(Duration.ofSeconds(25));
        check(outcome != null && !outcome.waiting() && outcome.result().get("text").equals("主对话已汇总"),
                "默认聊天原生循环可调用授权智能体并汇总结果");
        granted.remove(TEAM);
        check(call(invoke, "revoked", Map.of("resourceId", TEAM, "input", "合成任务")).body.get("code").equals("PERMISSION_DENIED"),
                "同一会话查到目标之后撤销USE仍拒绝调用");
        var followUp = runs.startCreation(USER, session.get("id").toString(), MODEL, "再说简单一些", List.of(), "root-follow-up", Map.of());
        var next = creation.execute(records.getRun(followUp.get("id").toString()),
                access.scope(USER, followUp.get("id").toString(), MODEL)).block(Duration.ofSeconds(25));
        check(next.result().get("text").equals("新一轮回答"), "同会话继续回答");
        check(nextTurnRequests.size() == 1 && !nextTurnRequests.getFirst().contains("授权子任务完成")
                && nextTurnRequests.getFirst().contains("主对话已汇总"), "新一轮保留聊天正文，原始资源结果不会再次发送给模型");

        granted.add(TEAM);
        assets.add("standard-model", USER.userId(), "MODEL", 1,
                Map.of("baseUrl", url, "model", "fixture-standard", "capabilities", List.of("CHAT"),
                        "supportedReasoningEfforts", List.of("medium")), Map.of());
        assets.add("standard-agent", USER.userId(), "AGENT", 1,
                Map.of("modelId", "standard-model", "reasoningEffort", "medium"), Map.of("standard-model", 1, TEAM, 1));
        assets.add("workflow-model", USER.userId(), "MODEL", 1,
                Map.of("baseUrl", url, "model", "fixture-workflow", "capabilities", List.of("CHAT")), Map.of());
        assets.add("thinking-flow", USER.userId(), "WORKFLOW", 1, Map.of(
                "nodes", List.of(Map.of("id", "start", "type", "START"), Map.of("id", "confirm", "type", "HUMAN"),
                        Map.of("id", "llm", "type", "LLM", "config", Map.of("resourceId", "workflow-model")),
                        Map.of("id", "end", "type", "END", "inputMap", Map.of("input", "${nodes.llm.output}"))),
                "edges", List.of(Map.of("source", "start", "target", "confirm"), Map.of("source", "confirm", "target", "llm"),
                        Map.of("source", "llm", "target", "end"))), Map.of("workflow-model", 1));
        var worker = new RunService(records, access, identity, agents, new WorkflowEngine(agents, capability, null, access), usage, files, 1, 16);
        try {
            verifyThinkingThroughRunApi(worker, records, identity);
            verifyResumedWorkflowThinking(worker, records);
        } finally {
            ((Scheduler) workers.get(worker)).dispose();
        }
    }

    private static void verifyThinkingThroughRunApi(RunService runs, RuntimeData records, IdentityService identity) {
        var controller = new RuntimeController(identity, runs, null, null, null);
        var json = tools.jackson.databind.json.JsonMapper.builder().build();
        String session = runs.createSession(USER, "标准聊天夹具", "standard-agent").get("id").toString();
        for (boolean enabled : List.of(true, false)) {
            String key = "thinking-" + enabled;
            String input = enabled ? "请先调用子智能体" : "请再次调用子智能体";
            var body = new LinkedHashMap<>(Map.<String, Object>of("input", input, "clientRequestId", key));
            if (!enabled) body.put("thinkingEnabled", false);
            var request = json.convertValue(body, RuntimeController.RunRequest.class);
            controller.start(null, session, request).next().block(Duration.ofSeconds(25));
            String id = records.findRunByClientRequest(session, key).orElseThrow().id();
            var done = awaitRun(runs, records, id, RunService::terminal);
            check("COMPLETED".equals(done.get("status"))
                    && "标准聊天已汇总".equals(AgentExecution.object(done.get("result")).get("text"))
                    && !AgentExecution.object(done.get("result")).containsKey("_thinkingEnabled"),
                    "标准聊天由后台真实执行完成并返回业务结果 thinkingEnabled=" + enabled + " result=" + done.get("result"));
            check(id.equals(runs.start(USER, session, "", input, List.of(), key, false, null, enabled).get("id")),
                    "终态重复提交沿用原 Run thinkingEnabled=" + enabled);
            CreationProbe.rejects("ACTION_CONFLICT",
                    () -> runs.start(USER, session, "", input, List.of(), key, false, null, !enabled));
            if (enabled) {
                records.locked("runtime:run:" + id, () -> {
                    RecordDocument stored = records.getRun(id);
                    var data = new LinkedHashMap<>(stored.data());
                    var result = new LinkedHashMap<>(AgentExecution.object(data.get("result")));
                    result.remove("_thinkingEnabled");
                    data.put("result", result);
                    records.saveRun(id, stored.ownerId(), stored.resourceId(), data);
                    return null;
                });
                check(id.equals(runs.start(USER, session, "", input, List.of(), key, false, null, true).get("id")),
                        "旧 Run 缺少开关按开启匹配同一个幂等键");
            }
        }
    }

    private static void verifyResumedWorkflowThinking(RunService runs, RuntimeData records) {
        String session = runs.createSession(USER, "人工确认夹具", "thinking-flow").get("id").toString();
        String id = runs.start(USER, session, "", "工作流生成", List.of(), "workflow-thinking", false, null, false).get("id").toString();
        var waiting = awaitRun(runs, records, id, run -> "WAITING_INPUT".equals(run.get("status")) || RunService.terminal(run));
        check("WAITING_INPUT".equals(waiting.get("status")), "关闭思考的工作流先等待人工输入");
        runs.respond(USER, UsageService.strings(waiting.get("waitingInteractions")).getFirst(), "继续", "answer-thinking");
        var done = awaitRun(runs, records, id, RunService::terminal);
        check("COMPLETED".equals(done.get("status"))
                && "流程模型已完成".equals(AgentExecution.object(done.get("result")).get("text")), "人工输入后继续执行本轮模型节点");
    }

    private static Map<String, Object> awaitRun(RunService runs, RuntimeData records, String id, Predicate<Map<String, Object>> state) {
        return Flux.interval(Duration.ofMillis(25))
                .map(tick -> records.locked("runtime:run:" + id, () -> runs.run(USER, id)))
                .filter(state).next().block(Duration.ofSeconds(25));
    }

    private static void reusedToolId() {
        var resource = Map.of("id", "reused", "function", Map.of("name", DefaultChatResources.INVOKE));
        var oldLookup = Map.of("id", "old-lookup", "function", Map.of("name", CreationPlanningTools.LOOKUP,
                "arguments", "{\"type\":\"MODEL\"}"));
        var oldCandidates = Map.of("role", "tool", "tool_call_id", "old-lookup", "content", "历史模型候选");
        var planning = Map.of("id", "reused", "function", Map.of("name", "propose_resource_creation"));
        var user = Map.of("role", "user", "content", "用户任务");
        var resourceMessage = Map.of("role", "assistant", "tool_calls", List.of(resource));
        var resourceResult = Map.of("role", "tool", "tool_call_id", "reused", "content", "资源结果");
        var planningMessage = Map.of("role", "assistant", "tool_calls", List.of(planning));
        var planningResult = Map.of("role", "tool", "tool_call_id", "reused", "content", "创建提案结果");
        var request = Map.<String, Object>of("messages", List.of(user, resourceMessage, resourceResult,
                Map.of("role", "assistant", "tool_calls", List.of(oldLookup)), oldCandidates,
                user, planningMessage, planningResult, user, resourceMessage, resourceResult));
        check(CreationModelTransport.resourceRequest(request).get("messages").equals(
                List.of(user, user, planningMessage, planningResult, user, resourceMessage, resourceResult)),
                "过滤历史资源调用与创建候选，保留同ID的创建提案和本轮工具结果");
    }

    private static void catalogScope() throws Exception {
        var config = new Configuration();
        String mapper = "mapper/assets/ResourceCatalogMapper.xml";
        try (var xml = DefaultChatResourceProbe.class.getClassLoader().getResourceAsStream(mapper)) {
            new XMLMapperBuilder(xml, config, mapper, config.getSqlFragments()).parse();
        }
        var filter = new ResourceCatalogFilter(null, null, "PUBLISHED", null, null, null, null, null, null, null,
                false, false, USER.userId(), List.of(TEAM, MODEL, FLOW, POLICY), List.of(), null, null, null,
                List.of("AGENT", "TOOL"), KnowledgePolicy.RESOURCE_KIND);
        var ordinaryCatalog = new ResourceCatalogFilter("TOOL", null, "PUBLISHED", null, null, null, null, null, null, null,
                false, false, USER.userId(), List.of(POLICY), List.of(), null, null, KnowledgePolicy.RESOURCE_KIND);
        String namespace = "com.shenzhenenergy.newplatform.persistence.assets.ResourceCatalogMapper.";
        for (String method : List.of("countResources", "resourceIds")) {
            var bound = config.getMappedStatement(namespace + method).getBoundSql(Map.of("filter", filter, "limit", 20, "offset", 0));
            String sql = bound.getSql().replaceAll("\\s+", " ");
            check(sql.contains("AND r.resource_type IN") && bound.getAdditionalParameter("__frch_allowedType_4").equals("AGENT"),
                    "目录 SQL 在" + method + "时使用允许的类型范围");
            check(sql.contains("r.resource_type != 'TOOL' OR tool.tool_kind IS DISTINCT FROM ?")
                    && bound.getParameterMappings().stream().anyMatch(mapping -> "filter.excludedToolKind".equals(mapping.getProperty())),
                    "目录 SQL 在" + method + "时排除知识策略子类型");
            var ordinarySql = config.getMappedStatement(namespace + method)
                    .getBoundSql(Map.of("filter", ordinaryCatalog, "limit", 20, "offset", 0)).getSql();
            check(ordinarySql.contains("tool.tool_kind=?") && !ordinarySql.contains("IS DISTINCT FROM"),
                    "知识库策略选项仍可通过原目录子类型查询 " + method);
        }
    }

    private static void userFormChoices() {
        var portal = new ResourceService(null, null, null, null, null, null, null, null) {
            @Override public Object list(Actor actor, CatalogRequest request, PageRequest page) {
                if (page != null) throw new AssertionError("表单须包含完整候选");
                String type = request.type();
                if ("AGENT".equals(type)) return List.of();
                if ("MODEL".equals(type) && !"CHAT,VISION".equals(request.capability())) throw new AssertionError("对话模型须按能力筛选");
                return IntStream.rangeClosed(1, 25).mapToObj(i -> Map.of("id", type + i, "name", type + i,
                        "actions", List.of("USE"), "capabilities", List.of("CHAT"), "config", "private")).toList();
            }
        };
        var actions = new CreationActions(null, null, null, null, portal, null, null, null, null);
        var actor = new Actor("fixture-picker", "合成用户", List.of(), List.of());
        var agent = new CreationPlan("AGENT", List.of(new CreationPlan.Step("agent", "CREATE_RESOURCE", "AGENT", Map.of(), List.of())), List.of(), Map.of());
        var schedule = new CreationPlan("SCHEDULE", List.of(new CreationPlan.Step("schedule", "SAVE_SCHEDULE", "SCHEDULE", Map.of(), List.of())), List.of(), Map.of());
        var models = actions.formOptions(actor, agent).get("models");
        var workflows = actions.formOptions(actor, schedule).get("entries");
        check(models.size() == 25 && models.getLast().get("id").equals("MODEL25") && !models.getLast().containsKey("config"),
                "创建预览可由用户选择前20项以外的对话模型");
        check(workflows.size() == 25 && workflows.getLast().get("id").equals("WORKFLOW25"),
                "计划创建预览可由用户选择前20项以外的工作流");
    }

    public static void main(String[] args) throws Exception {
        catalogScope();
        userFormChoices();
        reusedToolId();
        var provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var requests = new CopyOnWriteArrayList<ModelRequest>();
        var rootCalls = new AtomicInteger();
        var standardToolCalls = new AtomicInteger();
        var nextTurnRequests = new CopyOnWriteArrayList<String>();
        provider.createContext("/v1/chat/completions", exchange -> {
            try {
                var request = AgentExecution.object(CreationProbe.JSON.readValue(exchange.getRequestBody(), Map.class));
                String model = UsageService.text(request, "model");
                String wire = CreationProbe.JSON.writeValueAsString(request);
                requests.add(new ModelRequest(model, AgentExecution.object(request.get("chat_template_kwargs")).get("thinking"),
                        request.get("reasoning_effort")));
                String body;
                if (model.equals("fixture-text")) {
                    if (request.containsKey("tools") || request.containsKey("tool_choice")) {
                        exchange.sendResponseHeaders(400, -1);
                        return;
                    }
                    body = sse(model, Map.of("role", "assistant", "content", "独立纯文本答案"), "stop");
                } else if (model.equals("fixture-slow")) {
                    LockSupport.parkNanos(Duration.ofMillis(2200).toNanos());
                    body = sse(model, Map.of("role", "assistant", "content", "已超时响应"), "stop");
                } else if (model.equals("fixture-workflow")) {
                    body = sse(model, Map.of("role", "assistant", "content", "流程模型已完成"), "stop");
                } else if (model.equals("fixture-standard")) {
                    var messages = (List<?>) request.get("messages");
                    body = "tool".equals(AgentExecution.object(messages.getLast()).get("role"))
                            ? sse(model, Map.of("role", "assistant", "content", "标准聊天已汇总"), "stop")
                            : toolCall(model, "standard-delegate-" + standardToolCalls.incrementAndGet(), "delegate_teamagent",
                                    Map.of("input", "合成子任务"));
                } else if (model.equals("fixture-root") && wire.contains("再说简单一些")) {
                    nextTurnRequests.add(CreationProbe.JSON.writeValueAsString(request.get("messages")));
                    body = sse(model, Map.of("role", "assistant", "content", "新一轮回答"), "stop");
                } else if (model.equals("fixture-root") && rootCalls.incrementAndGet() == 1) {
                    if (!wire.contains("lookup_chat_resources") || !wire.contains("propose_resource_creation")) {
                        throw new AssertionError("默认对话缺少运行资源或原有创建工具");
                    }
                    body = toolCall(model, "native-lookup", DefaultChatResources.LOOKUP, Map.of("type", "AGENT", "query", TEAM));
                } else if (model.equals("fixture-root") && rootCalls.get() == 2) {
                    var messages = (List<?>) request.get("messages");
                    var reply = AgentExecution.object(messages.getLast());
                    var listing = AgentExecution.object(CreationProbe.JSON.readValue(UsageService.text(reply, "content"), Map.class));
                    var items = (List<?>) listing.get("items");
                    String id = UsageService.text(AgentExecution.object(items.getFirst()), "resourceId");
                    if (!"native-lookup".equals(reply.get("tool_call_id")) || !TEAM.equals(id) || items.size() != 1) {
                        throw new AssertionError("实际模型请求必须收到本轮查询结果中的唯一资源ID");
                    }
                    body = toolCall(model, "native-delegate", DefaultChatResources.INVOKE, Map.of("resourceId", id, "input", "合成子任务"));
                } else if (model.equals("fixture-child")) {
                    if (!wire.contains("目标智能体自己的合成提示词") || !wire.contains("cap_boundtool")
                            || wire.contains("cap_othertool") || wire.contains("invoke_chat_resource")) {
                        throw new AssertionError("目标智能体只应获得自己的发布配置和绑定工具");
                    }
                    body = sse(model, Map.of("role", "assistant", "content", "授权子任务完成"), "stop");
                } else {
                    if (!wire.contains("授权子任务完成")) throw new AssertionError("主对话未获得子任务结果");
                    body = sse(model, Map.of("role", "assistant", "content", "主对话已汇总"), "stop");
                }
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            } finally {
                exchange.close();
            }
        });
        provider.start();
        try {
            verify(provider, Path.of(args[0]), nextTurnRequests);
            var defaultRequests = List.of("fixture-text", "fixture-slow", "fixture-root", "fixture-root",
                    "fixture-child", "fixture-root", "fixture-root").stream().map(model -> new ModelRequest(model, true, null)).toList();
            check(requests.subList(0, defaultRequests.size()).equals(defaultRequests),
                    "直聊、工具往返及委派的实际模型请求默认开启深度思考");
            check(requests.subList(defaultRequests.size(), requests.size() - 1).equals(List.of(
                    new ModelRequest("fixture-standard", true, "medium"), new ModelRequest("fixture-child", true, null),
                    new ModelRequest("fixture-standard", true, "medium"),
                    new ModelRequest("fixture-standard", false, null), new ModelRequest("fixture-child", false, null),
                    new ModelRequest("fixture-standard", false, null))),
                    "标准聊天的实际模型请求在工具前后和子智能体中使用本轮开关，关闭时省略推理档位");
            check(new ModelRequest("fixture-workflow", false, null).equals(requests.getLast()),
                    "人工等待恢复后的工作流模型请求仍发送关闭");
            System.out.println("DEFAULT_CHAT_RESOURCES_PASSED checks=" + CreationProbe.checks);
        } finally {
            provider.stop(0);
        }
    }

    private static String toolCall(String model, String id, String name, Map<String, Object> arguments) throws com.fasterxml.jackson.core.JsonProcessingException {
        var call = Map.of("index", 0, "id", id, "type", "function", "function",
                Map.of("name", name, "arguments", CreationProbe.JSON.writeValueAsString(arguments)));
        return sse(model, Map.of("role", "assistant", "tool_calls", List.of(call)), "tool_calls");
    }

    private static String sse(String model, Map<String, Object> delta, String finish) throws com.fasterxml.jackson.core.JsonProcessingException {
        var content = Map.of("id", "fixture-chunk", "object", "chat.completion.chunk", "created", 1,
                "model", model, "choices", List.of(Map.of("index", 0, "delta", delta)));
        var end = Map.of("id", "fixture-chunk", "object", "chat.completion.chunk", "created", 1,
                "model", model, "choices", List.of(Map.of("index", 0, "delta", Map.of(), "finish_reason", finish)),
                "usage", Map.of("prompt_tokens", 2, "completion_tokens", 1, "total_tokens", 3));
        return "data: " + CreationProbe.JSON.writeValueAsString(content) + "\n\ndata: " + CreationProbe.JSON.writeValueAsString(end) + "\n\ndata: [DONE]\n\n";
    }
}
