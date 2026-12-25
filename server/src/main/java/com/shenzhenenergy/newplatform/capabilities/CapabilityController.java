package com.shenzhenenergy.newplatform.capabilities;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.identity.ExecutionScope;
import com.shenzhenenergy.newplatform.identity.IdentityService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicLong;

/** 能力管理与真实执行入口，生成响应统一SSE，身份只从服务端认证获取。 */
@RestController
@Validated
@RequestMapping("/api")
public class CapabilityController {
    private final IdentityService identity;private final AccessService access;private final CapabilityService capabilities;private final ModelService models;private final ScriptService scripts;private final SkillService skills;private final McpService mcp;
    /** 注入共享身份授权与能力组件。 */
    public CapabilityController(IdentityService identity,AccessService access,CapabilityService capabilities,ModelService models,ScriptService scripts,SkillService skills,McpService mcp){this.identity=identity;this.access=access;this.capabilities=capabilities;this.models=models;this.scripts=scripts;this.skills=skills;this.mcp=mcp;}
    /** 工具业务参数，仅模型参数可进入arguments，不能修改服务端执行范围。 */
    public record InvokeRequest(@NotNull Map<String,Object> arguments){}
    /** 语音朗读参数，voice为提供商音色名称。 */
    public record SpeechRequest(@NotBlank String modelId,@NotBlank @Size(max=20000) String text,String voice){}

    /**
     * 返回构建内注册的Java只读查询选项；内部能力目录不向 API Key 暴露。
     */
    @GetMapping("/java-tools")
    public Mono<List<Map<String, Object>>> javaTools(ServerWebExchange exchange) {
        return blocking(() -> {
            identity.requireHuman(exchange);
            return capabilities.javaTools();});}
    /** 独立工具执行需USE并创建服务端发布快照。 */
    @PostMapping(value="/tools/{id}/invoke",produces=MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<Map<String,Object>>> invoke(ServerWebExchange exchange,@PathVariable String id,@Valid @RequestBody InvokeRequest request){
        return generate(exchange,id,scope->Mono.fromCallable(()->capabilities.invoke(scope,id,request.arguments())).subscribeOn(Schedulers.boundedElastic()).flux());
    }
    /** 对发布模型逐个执行真实能力探测，失败作为SSE错误事件保留。 */
    @PostMapping(value="/models/{id}/check",produces=MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<Map<String,Object>>> check(ServerWebExchange exchange,@PathVariable String id){return generate(exchange,id,true,scope->models.check(scope,id));}
    /** 真实MCP发现保存草稿；不把网络连接成功等同于工具执行成功。 */
    @PostMapping("/mcp-connections/{id}/discover")
    public Mono<Map<String,Object>> discover(ServerWebExchange exchange,@PathVariable String id){return blocking(()->mcp.discover(identity.require(exchange),id));}
    /** 上传维护者固定脚本；执行脚本不从客户端或模型接受代码。 */
    @PostMapping(value="/scripts/{id}/versions",consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    public Mono<Map<String,Object>> scriptVersion(ServerWebExchange exchange,@PathVariable String id,@RequestPart("file") FilePart file,@RequestPart("metadata") String metadata){
        return actor(exchange).flatMap(actor->bytes(file,4*1024*1024).flatMap(data->blocking(()->scripts.createVersion(actor,id,data,metadata(metadata)))));
    }
    /** 完整Skill ZIP导入只写版本草稿，发布由通用资源接口负责。 */
    @PostMapping(value="/skills/import",consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    public Mono<Map<String,Object>> importSkill(ServerWebExchange exchange,@RequestPart("file") FilePart file,@RequestPart("metadata") String metadata){
        return actor(exchange).flatMap(actor->bytes(file,32*1024*1024).flatMap(data->blocking(()->skills.importZip(actor,data,metadata(metadata)))));
    }

    /**
     * 授权查看当前草稿包的文件清单；不授予仅有USE的调用者原文权限。
     */
    @GetMapping("/skills/{id}/files")
    public Mono<Map<String, Object>> skillFiles(ServerWebExchange exchange, @PathVariable String id) {
        return blocking(() -> skills.files(identity.require(exchange), id));
    }

    /**
     * 按包内精确路径返回只读文本预览，显式版本保持窗口内文件一致。
     */
    @GetMapping("/skills/{id}/file")
    public Mono<Map<String, Object>> skillFile(ServerWebExchange exchange, @PathVariable String id, @RequestParam String path, @RequestParam(required = false) String versionId) {
        return blocking(() -> skills.file(identity.require(exchange), id, path, versionId));
    }

    /**
     * 授权下载完整原包；不指定版本时沿用当前草稿包。
     */
    @GetMapping(value = "/skills/{id}/package", produces = "application/zip")
    public Mono<ResponseEntity<byte[]>> skillPackage(ServerWebExchange exchange, @PathVariable String id, @RequestParam(required = false) String versionId) {
        return blocking(() -> ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=skill.zip").body(skills.packageBytes(identity.require(exchange), id, versionId)));
    }
    /** 浏览器显式上传音频，ASR通过真实模型调用返回SSE转写结果。 */
    @PostMapping(value="/voice/transcribe",consumes=MediaType.MULTIPART_FORM_DATA_VALUE,produces=MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<Map<String,Object>>> transcribe(ServerWebExchange exchange,@RequestPart("file") FilePart file,@RequestPart("modelId") String modelId){
        String mime=file.headers().getContentType()==null?"application/octet-stream":file.headers().getContentType().toString();
        return generate(exchange,modelId,scope->bytes(file,32*1024*1024).flatMapMany(data->models.transcribeStream(scope,modelId,file.filename(),mime,data)));
    }
    /** 真实音频成果通过FileService发布，只向前端返回可下载文件引用。 */
    @PostMapping(value="/voice/synthesize",produces=MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<Map<String,Object>>> synthesize(ServerWebExchange exchange,@Valid @RequestBody SpeechRequest request){return generate(exchange,request.modelId(),scope->Mono.fromCallable(()->models.synthesize(scope,request.modelId(),request.text(),request.voice())).subscribeOn(Schedulers.boundedElastic()).flux());}
    private Flux<ServerSentEvent<Map<String,Object>>> generate(ServerWebExchange exchange,String id,java.util.function.Function<ExecutionScope,Flux<Map<String,Object>>> action){return generate(exchange,id,false,action);}
    private Flux<ServerSentEvent<Map<String,Object>>> generate(ServerWebExchange exchange,String id,boolean diagnostic,java.util.function.Function<ExecutionScope,Flux<Map<String,Object>>> action){
        String runId=UUID.randomUUID().toString();AtomicLong sequence=new AtomicLong();
        // 权限在响应建立前执行，拒绝时保留真实HTTP状态；之后的执行错误进入标准SSE终态。
        return blocking(() -> {
            Actor actor = identity.require(exchange);
            return diagnostic ? access.diagnosticScope(actor, runId, id) : access.scope(actor, runId, id);
        }).flatMapMany(scope->Flux.concat(
            Flux.defer(()->Flux.just(event(runId,sequence,"capability.accepted",Map.of("resourceId",id)))),
            Flux.defer(()->action.apply(scope)).map(result->event(runId,sequence,"capability.result",result)),
            Flux.defer(()->Flux.just(event(runId,sequence,"terminal",Map.of("status","SUCCEEDED"))))
        ).onErrorResume(error->{ApiException e=error instanceof ApiException a?a:CapabilitySupport.error(502,"CAPABILITY_FAILED","能力执行失败（"+error.getClass().getSimpleName()+"）");return Flux.just(event(runId,sequence,"failure",Map.of("code",e.code(),"message",e.getMessage(),"traceId",runId)),event(runId,sequence,"terminal",Map.of("status","FAILED")));}));
    }
    private ServerSentEvent<Map<String,Object>> event(String runId,AtomicLong sequence,String type,Map<String,Object> payload){long n=sequence.incrementAndGet();return ServerSentEvent.<Map<String,Object>>builder(Map.of("eventId",runId+":"+n,"runId",runId,"sequence",n,"type",type,"timestamp",Instant.now().toString(),"payload",payload)).id(String.valueOf(n)).event(type).build();}
    private Mono<Actor> actor(ServerWebExchange exchange){return blocking(()->identity.require(exchange));}
    private static <T>Mono<T> blocking(Callable<T> action){return Mono.fromCallable(action).subscribeOn(Schedulers.boundedElastic());}
    private static Map<String,Object> metadata(String text){try{return CapabilitySupport.JSON.readValue(text,new com.fasterxml.jackson.core.type.TypeReference<>(){});}catch(Exception e){throw CapabilitySupport.error(422,"VALIDATION_FAILED","metadata必须为JSON对象");}}
    private static Mono<byte[]> bytes(FilePart file,int max){return DataBufferUtils.join(file.content(),max).map(buffer->{try{byte[] result=new byte[buffer.readableByteCount()];buffer.read(result);return result;}finally{DataBufferUtils.release(buffer);}});}
}
