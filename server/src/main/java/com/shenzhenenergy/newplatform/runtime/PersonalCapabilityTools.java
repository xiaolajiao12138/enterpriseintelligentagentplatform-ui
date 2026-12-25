package com.shenzhenenergy.newplatform.runtime;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.ExecutionScope;
import com.shenzhenenergy.newplatform.knowledge.FileService;
import com.shenzhenenergy.newplatform.knowledge.MemoryService;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.util.JsonUtils;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;

/** 普通 Agent 的个人记忆与成果发布工具，复用原有持久化、权限和文件补偿能力。 */
@Service
public final class PersonalCapabilityTools {
    /** 显式记忆和真实成果的使用边界；不启用框架自动记忆抽取。 */
    static final String INSTRUCTIONS = "\n个人能力使用约定：只有用户在当前请求中明确要求记住个人信息时，才可调用 save_personal_memory，"
            + "不得自动抽取、推测或保存其他对话信息。只有该工具成功返回后才能确认记忆已保存，用户可在个人记忆页管理。"
            + "查询已保存信息使用 recall_personal_memory。需要交付文件时使用 create_artifact：文本内容通过 name/content 保存为 TXT、Markdown、HTML、CSV、JSON；"
            + "当前运行中由程序生成的 PDF、Office 等已有文件通过 filePath 相对路径发布，不能同时传 content 或 format。"
            + "已发布脚本返回的 artifacts 已保存并发布，直接使用其下载链接，无需重复创建。文件名扩展和 MIME 由程序确定，不可把文本声称为 PDF 或 Office 文件。"
            + "只有工具成功返回后才能确认文件生成，下载链接必须使用返回的 downloadUrl。";

    private final AccessService access;
    private final MemoryService memories;
    private final FileService files;

    /** 注入既有权限、个人记忆和文件服务，不创建第二套存储。 */
    public PersonalCapabilityTools(AccessService access, MemoryService memories, FileService files) {
        this.access = access;
        this.memories = memories;
        this.files = files;
    }

    /** 为固定执行范围创建工具；事件回调只在真实成果保存后接收文件引用。 */
    public List<AgentTool> tools(ExecutionScope scope, BiConsumer<String, Map<String, Object>> events) {
        return List.of(
                tool(scope, "recall_personal_memory", "查询当前用户显式保存的个人记忆，不读取其他用户信息", true,
                        schema(Map.of("query", Map.of("type", "string")), List.of("query")),
                        (current, input) -> memories.recall(current.actor(), UsageService.text(input, "query"), 5)),
                tool(scope, "save_personal_memory", "仅当用户在当前请求中明确要求记住个人信息时保存；禁止自动抽取或推测保存。成功后用户可在个人记忆页管理", false,
                        schema(Map.of("content", Map.of("type", "string", "minLength", 1),
                                "tags", Map.of("type", "array", "items", Map.of("type", "string"))), List.of("content")),
                        (current, input) -> Map.of("memory", memories.create(current.actor(), input),
                                "message", "个人记忆正文已保存，可在个人记忆页管理；向量索引状态以 indexStatus 为准")),
                tool(scope, "create_artifact", "发布可下载成果，content 与 filePath 必须二选一。文本模式须传 name/content，支持 txt、markdown、html、csv、json，format 省略时按文件名推断，否则默认为 txt。文件模式用 filePath 发布当前运行工作区相对路径的已有 PDF、Office 等真实文件，name 可省略，不能传 format；程序保留源扩展名并识别 MIME", false,
                        schema(Map.of("name", Map.of("type", "string", "minLength", 1, "description", "文本模式必填；文件模式可省略，改名保留源扩展名"),
                                "content", Map.of("type", "string", "minLength", 1, "description", "待保存的文本内容，与 filePath 二选一"),
                                "filePath", Map.of("type", "string", "minLength", 1, "description", "当前 Run 工作区内已有文件的相对路径，与 content 二选一"),
                                "format", Map.of("type", "string", "enum", List.of("txt", "markdown", "html", "csv", "json"), "description", "仅用于文本模式")), List.of()),
                        (current, input) -> createArtifact(current, input, events)));
    }

    /** 每次调用刷新身份并重验入口；模型只能提交工具声明的业务字段。 */
    private AgentTool tool(ExecutionScope scope, String name, String description, boolean readOnly,
                           Map<String, Object> schema, BiFunction<ExecutionScope, Map<String, Object>, Map<String, Object>> action) {
        return new AgentTool() {
            /** 返回平台固定工具名。 */
            @Override public String getName() { return name; }
            /** 说明工具业务用途与显式保存边界。 */
            @Override public String getDescription() { return description; }
            /** 身份与 Run 由服务端固定；filePath 仅允许引用当前运行中的文件。 */
            @Override public Map<String, Object> getParameters() { return schema; }
            /** 召回只读，记忆保存和成果生成保留真实写入语义。 */
            @Override public boolean isReadOnly() { return readOnly; }
            /** 隔离阻塞服务调用，只有真实操作完成后才返回成功，异常保持原语义。 */
            @Override public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                return Mono.fromCallable(() -> {
                    ExecutionScope current = access.currentScope(scope);
                    access.requireUse(current, current.entryResourceId());
                    RuntimeSchema.validate(param.getInput(), schema, "input");
                    ToolResultBlock result = ToolResultBlock.text(JsonUtils.getJsonCodec().toJson(action.apply(current, param.getInput())))
                            .withState(ToolResultState.SUCCESS);
                    return param.getToolUseBlock() == null ? result : result.withIdAndName(param.getToolUseBlock().getId(), name);
                }).subscribeOn(Schedulers.boundedElastic());
            }
        };
    }

    /** 两种文件来源互斥；真实存储成功后才通知运行成果已就绪。 */
    private Map<String, Object> createArtifact(ExecutionScope scope, Map<String, Object> input,
                                               BiConsumer<String, Map<String, Object>> events) {
        boolean fromFile = input.containsKey("filePath"), fromText = input.containsKey("content");
        if (fromFile == fromText) throw new ApiException(422, "VALIDATION_FAILED", "content 与 filePath 必须二选一");
        Map<String, Object> file;
        if (fromFile) {
            if (input.containsKey("format")) throw new ApiException(422, "VALIDATION_FAILED", "文件模式不能指定文本 format");
            file = files.createArtifactFromFile(scope, UsageService.text(input, "filePath"), UsageService.text(input, "name"));
        } else {
            if (UsageService.text(input, "name").isBlank()) throw new ApiException(422, "VALIDATION_FAILED", "文本模式必须提供 name");
            file = createTextArtifact(scope, input);
        }
        Map<String, Object> result = Map.of("file", file);
        events.accept("artifact.ready", result);
        return result;
    }

    /** 文本格式映射确定扩展与 MIME，不将普通文本伪装为二进制文档。 */
    private Map<String, Object> createTextArtifact(ExecutionScope scope, Map<String, Object> input) {
        String name = UsageService.text(input, "name").replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1);
        int dot = name.lastIndexOf('.');
        String extension = dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
        String format = UsageService.text(input, "format");
        if (format.isEmpty()) format = switch (extension) {
            case "md", "markdown" -> "markdown";
            case "htm", "html" -> "html";
            case "csv", "json" -> extension;
            default -> "txt";
        };
        String suffix = "markdown".equals(format) ? "md" : format;
        String mime = switch (format) {
            case "markdown" -> "text/markdown";
            case "html" -> "text/html";
            case "csv" -> "text/csv";
            case "json" -> "application/json";
            default -> "text/plain";
        };
        // 即使输入名使用 Office/PDF 后缀，也只交付与真实文本格式一致的名称。
        if (dot > 0) name = name.substring(0, dot);
        String content = UsageService.text(input, "content");
        if ("json".equals(format)) {
            try { JsonUtils.getJsonCodec().fromJson(content, Object.class); }
            catch (RuntimeException failure) { throw new ApiException(422, "ARTIFACT_INVALID", "JSON 成果内容不是有效 JSON"); }
        }
        return files.createArtifact(scope, name + "." + suffix, mime, content.getBytes(StandardCharsets.UTF_8));
    }

    /** 业务入参仅限已声明字段，身份与 Run 始终取自服务端 ExecutionScope。 */
    private static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
        return Map.of("type", "object", "properties", properties, "required", required, "additionalProperties", false);
    }
}
