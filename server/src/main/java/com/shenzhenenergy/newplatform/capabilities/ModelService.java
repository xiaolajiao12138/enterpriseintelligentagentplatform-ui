package com.shenzhenenergy.newplatform.capabilities;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.SecretService;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.ExecutionScope;
import com.shenzhenenergy.newplatform.knowledge.FileService;
import com.shenzhenenergy.newplatform.runtime.UsageService;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** 发布模型的真实聊天、向量、重排及语音调用；所有调用统一授权并计量。 */
@Service
public class ModelService {
    private final AccessService access; private final SecretService secrets; private final CapabilityHttpClient http;
    private final UsageService usage; private final FileService files;
    private final AttachmentModelConnections attachmentModels;
    /** 注入权限、秘密引用、真实客户端、文件发布和用量账本。 */
    public ModelService(AccessService access,SecretService secrets,CapabilityHttpClient http,UsageService usage,FileService files) {
        this(access, secrets, http, usage, files, null);
    }

    @Autowired
    public ModelService(AccessService access, SecretService secrets, CapabilityHttpClient http, UsageService usage, FileService files,
                        AttachmentModelConnections attachmentModels) {
        this.access = access;
        this.secrets = secrets;
        this.http = http;
        this.usage = usage;
        this.files = files;
        this.attachmentModels = attachmentModels;
    }
    private Map<String,Object> config(ExecutionScope scope,String id,String capability) {
        access.requireUse(scope,id); var r=CapabilitySupport.resource(scope,id);
        if(!"MODEL".equals(r.get("type"))) throw CapabilitySupport.error(422,"VALIDATION_FAILED","资源不是模型");
        var c=CapabilitySupport.object(r,"config");
        if (attachmentModels != null && AttachmentModelConnections.fixed(id))
            attachmentModels.requireBoundConfig(id, c);
        if(!CapabilitySupport.strings(c,"capabilities").contains(capability)) throw CapabilitySupport.error(422,"CAPABILITY_NOT_SUPPORTED","模型未配置能力 "+capability);
        if(CapabilitySupport.text(c,"model").isBlank()||CapabilitySupport.text(c,"baseUrl").isBlank()) throw CapabilitySupport.error(503,"DEPENDENCY_NOT_CONFIGURED","模型地址或名称未配置");
        CapabilitySupport.httpUri(CapabilitySupport.text(c,"baseUrl")); return c;
    }
    private String endpoint(Map<String,Object> c,String key,String suffix) {
        String path=CapabilitySupport.text(c,key,suffix); String base=CapabilitySupport.text(c,"baseUrl").replaceAll("/+$","");
        if(path.startsWith("http")) throw CapabilitySupport.error(422,"VALIDATION_FAILED","模型路径须为相对路径");
        return base+(path.startsWith("/")?path:"/"+path);
    }

    private HttpRequest.Builder modelRequest(ExecutionScope scope, String id, String capability, String url, Map<String, Object> config) {
        var request = http.request(scope, url, config);
        return attachmentModels == null ? request : attachmentModels.authorize(id, capability, url, request);
    }

    private String modelText(String id, String text) {
        return attachmentModels == null ? text : attachmentModels.safeText(id, text);
    }

    /**
     * 文件提供商的任意元数据不能进入用量库，只保留账本实际识别的数值计数器。
     */
    private Map<String, Object> modelUsage(String id, Map<String, Object> raw) {
        if (attachmentModels == null || !AttachmentModelConnections.fixed(id)) return raw;
        if (raw.get("usage") instanceof Map<?, ?>) raw = CapabilitySupport.object(raw, "usage");
        var result = new LinkedHashMap<String, Object>();
        for (String field : List.of("prompt_tokens", "completion_tokens", "total_tokens", "input_tokens", "output_tokens", "inputTokens", "outputTokens", "totalTokens"))
            if (raw.get(field) instanceof Number number) result.put(field, number);
        return result;
    }

    /**
     * 普通模型使用Spring AI；文件附件连接使用不跟随重定向的HTTP，统一检查向量及用量。
     */
    public List<List<Double>> embed(ExecutionScope scope,String modelId,List<String> texts) {
        var c=config(scope,modelId,"EMBEDDING"); String call=usage.begin(scope,modelId,"EMBEDDING", -1, 0);
        try {
            org.springframework.ai.embedding.EmbeddingResponse response;
            Map<String, Object> rawUsage;
            if (attachmentModels != null && AttachmentModelConnections.EMBEDDING_ID.equals(modelId)) {
                var request = modelRequest(scope, modelId, "EMBEDDING", endpoint(c, "embeddingPath", "/embeddings"), c)
                        .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(
                                CapabilitySupport.json(Map.of("model", c.get("model"), "input", texts, "encoding_format", "float")), StandardCharsets.UTF_8)).build();
                var result = CapabilitySupport.parse(modelText(modelId, new String(http.send(request).body(), StandardCharsets.UTF_8)));
                if (!(result.get("data") instanceof List<?> rows))
                    throw CapabilitySupport.error(502, "MODEL_OUTPUT_INVALID", "Embedding缺少data数组");
                var embeddings = new ArrayList<org.springframework.ai.embedding.Embedding>();
                for (Object value : rows) {
                    if (!(value instanceof Map<?, ?> row) || !(row.get("index") instanceof Number index)
                            || !(index instanceof Integer || index instanceof Long) || index.longValue() < 0 || index.longValue() > Integer.MAX_VALUE
                            || !(row.get("embedding") instanceof List<?> vector))
                        throw CapabilitySupport.error(502, "MODEL_OUTPUT_INVALID", "Embedding结果格式无效");
                    float[] values = new float[vector.size()];
                    for (int i = 0; i < values.length; i++) {
                        if (!(vector.get(i) instanceof Number number))
                            throw CapabilitySupport.error(502, "MODEL_OUTPUT_INVALID", "Embedding含非数值内容");
                        values[i] = number.floatValue();
                    }
                    embeddings.add(new org.springframework.ai.embedding.Embedding(values, index.intValue()));
                }
                response = new org.springframework.ai.embedding.EmbeddingResponse(embeddings);
                rawUsage = modelUsage(modelId, CapabilitySupport.object(result, "usage"));
            } else {
                var options = OpenAiEmbeddingOptions.builder().baseUrl(CapabilitySupport.text(c, "baseUrl")).apiKey(secrets.resolve(CapabilitySupport.text(c, "credentialRef")))
                        .model(CapabilitySupport.text(c, "model")).timeout(Duration.ofSeconds(CapabilitySupport.seconds(c))).maxRetries(0).customHeaders(Map.of("X-Run-Id", scope.runId(), "X-Trace-Id", scope.runId(), "X-Request-Id", UUID.randomUUID().toString())).build();
                // 每次真实调用独占SDK客户端并关闭，防止动态模型配置累积连接池。
                var sdk = org.springframework.ai.openai.setup.OpenAiSetup.setupSyncClient(options.getBaseUrl(), options.getApiKey(), null, null, null, null, false, false, options.getModel(), options.getTimeout(), 0, null, options.getCustomHeaders(), io.micrometer.observation.ObservationRegistry.NOOP, null, List.of());
                try {
                    response = OpenAiEmbeddingModel.builder().openAiClient(sdk).options(options).build().call(new EmbeddingRequest(texts, options));
                } finally {
                    sdk.close();
                }
                var u = response.getMetadata().getUsage();
                rawUsage = u == null ? Map.of() : Map.of("prompt_tokens", u.getPromptTokens(), "completion_tokens", u.getCompletionTokens(), "total_tokens", u.getTotalTokens());
            }
            if(response.getResults().size()!=texts.size()) throw CapabilitySupport.error(502,"MODEL_OUTPUT_INVALID","Embedding数量与输入不一致");
            List<List<Double>> vectors=new ArrayList<>(Collections.nCopies(texts.size(),null)); int dimension=-1;
            for(var result:response.getResults()) {
                float[] values=result.getOutput(); if(dimension<0)dimension=values.length;
                if(values.length==0||values.length!=dimension)throw CapabilitySupport.error(502,"MODEL_OUTPUT_INVALID","Embedding维度无效");
                List<Double> v=new ArrayList<>(); for(float value:values) { if(!Float.isFinite(value))throw CapabilitySupport.error(502,"MODEL_OUTPUT_INVALID","Embedding含无效数值");v.add((double)value); } int index=result.getIndex();if(index<0||index>=texts.size()||vectors.get(index)!=null)throw CapabilitySupport.error(502,"MODEL_OUTPUT_INVALID","Embedding索引无效");vectors.set(index, v);
            }
            usage.success(call, rawUsage); return vectors;
        } catch(Exception e) { usage.failed(call,"EMBEDDING_FAILED"); throw mapped(e); }
    }
    /** 按模型配置调用专用rerank端点，保留原始索引与真实分数。 */
    public List<Map<String,Object>> rerank(ExecutionScope scope,String modelId,String query,List<String> texts,int topK) {
        var c=config(scope,modelId,"RERANK");String call=usage.begin(scope,modelId,"RERANK",-1,0);
        try {
            String protocol=CapabilitySupport.text(c,"rerankProtocol","OPENAI_COMPATIBLE");
            var body=new LinkedHashMap<String,Object>();body.put("query",query);
            if(protocol.equals("TEI")){body.put("texts",texts);body.put("truncate",true);}
            else if(protocol.equals("OPENAI_COMPATIBLE")||protocol.equals("COHERE")){body.put("model",c.get("model"));body.put("documents",texts);body.put("top_n",Math.min(topK,texts.size()));}
            else if(protocol.equals("DASHSCOPE")){body.clear();body.put("model",c.get("model"));body.put("input",Map.of("query",query,"documents",texts));body.put("parameters",Map.of("top_n",Math.min(topK,texts.size()),"return_documents",false));}
            else throw CapabilitySupport.error(422,"VALIDATION_FAILED","不支持的rerankProtocol");
            var response=http.jsonTree(scope,endpoint(c,"rerankPath",protocol.equals("DASHSCOPE")?"/services/rerank/text-rerank/text-rerank":"/rerank"),c,body);
            var rows=protocol.equals("TEI")?response:protocol.equals("DASHSCOPE")?response.at("/output/results"):response.get("results");
            if(rows==null||!rows.isArray())throw CapabilitySupport.error(502,"MODEL_OUTPUT_INVALID","Rerank结果须为数组");
            List<Map<String,Object>> result=new ArrayList<>();Set<Integer> seen=new HashSet<>();
            for(var row:rows){
                var indexNode=row.get("index");var scoreNode=row.get(protocol.equals("TEI")?"score":"relevance_score");
                if(indexNode==null||!indexNode.isIntegralNumber()||scoreNode==null||!scoreNode.isNumber())throw CapabilitySupport.error(502,"MODEL_OUTPUT_INVALID","Rerank结果格式错误");
                int index=indexNode.intValue();double score=scoreNode.doubleValue();
                if(index<0||index>=texts.size()||!seen.add(index)||!Double.isFinite(score))throw CapabilitySupport.error(502,"MODEL_OUTPUT_INVALID","Rerank索引或分数无效");
                result.add(Map.of("index",index,"relevance_score",score));
            }
            result.sort(Comparator.comparingDouble((Map<String,Object> row)->((Number)row.get("relevance_score")).doubleValue()).reversed());
            Map<String,Object> rawUsage=response.isObject()&&response.has("usage")?CapabilitySupport.JSON.convertValue(response.get("usage"),new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){}):Map.of();
            usage.success(call,rawUsage);return result.stream().limit(Math.max(0,topK)).toList();
        }catch(Exception e){usage.failed(call,"RERANK_FAILED");throw mapped(e);}
    }
    /** 流式聊天/图片理解，逐SSE事件读取，取消立即关闭响应流；不聚合模型正文。 */
    public Flux<String> chat(ExecutionScope scope,String modelId,List<Map<String,Object>> messages) {
        return chat(scope, modelId, messages, false);
    }

    /**
     * 工程图识读要求完整报告，只接受提供方以 stop 完成的响应。
     */
    public Flux<String> chat(ExecutionScope scope, String modelId, List<Map<String, Object>> messages, boolean requireStop) {
        boolean vision=messages.stream().anyMatch(m->CapabilitySupport.json(m).contains("\"image_url\""));
        return textStream(scope, modelId, vision ? "VISION" : "CHAT", messages, "chatPath", "/chat/completions", requireStop);
    }
    /** 聊天、视觉与chat-audio ASR共用逐事件解析和用量结算，保留原生流与取消语义。 */
    private Flux<String> textStream(ExecutionScope scope,String modelId,String capability,List<Map<String,Object>> messages,String pathKey,String defaultPath) {
        return textStream(scope, modelId, capability, messages, pathKey, defaultPath, false);
    }

    private Flux<String> textStream(ExecutionScope scope, String modelId, String capability, List<Map<String, Object>> messages, String pathKey, String defaultPath, boolean requireStop){
        return Flux.defer(()->{
            var c=config(scope, modelId, capability);
            var redactor = attachmentModels != null && AttachmentModelConnections.VISION_ID.equals(modelId)
                    ? attachmentModels.streamRedactor(modelId):null;
            long max=c.get("maxTokens") instanceof Number n?n.longValue():1024;
            String call=usage.begin(scope,modelId,capability,-1,max);
            var rawUsage=new AtomicReference<Map<String,Object>>(Map.of());var finished=new AtomicBoolean(false);
            var stopped = new AtomicBoolean(false);
            var body=new LinkedHashMap<String,Object>();body.put("model",c.get("model"));body.put("messages",messages);body.put("stream",true);body.put("stream_options",Map.of("include_usage",true));body.put("max_tokens",max);
            if (!"ASR".equals(capability))
                body.put("chat_template_kwargs", Map.of("thinking", scope.thinkingEnabled()));
            if(c.containsKey("temperature"))body.put("temperature", c.get("temperature"));
            var request = modelRequest(scope, modelId, capability, endpoint(c, pathKey, defaultPath), c).header("Content-Type", "application/json").header("Accept", "text/event-stream").POST(HttpRequest.BodyPublishers.ofString(CapabilitySupport.json(body))).build();
            Flux<String> stream = Flux.using(() -> openStream(request), reader -> Flux.<String>generate(sink->{
                try {
                    String data=nextEvent(reader);
                    if(data==null){if(!finished.get())sink.error(CapabilitySupport.error(502,"MODEL_OUTPUT_INVALID","模型流提前结束"));else sink.complete();
                        return;
                    }
                    if ("[DONE]".equals(data)) {
                        if (requireStop && !stopped.get())
                            throw CapabilitySupport.error(502, "MODEL_OUTPUT_INVALID", "图纸识读流缺少完整结束标志");
                        finished.set(true);
                        if (redactor != null) {
                            String tail = redactor.finish();
                            if (!tail.isEmpty()) sink.next(tail);
                        }
                        sink.complete();
                        return;
                    }
                    Map<String, Object> event;
                    try {
                        event = CapabilitySupport.parse(modelText(modelId,data));
                    } catch (ApiException invalid) {
                        if (requireStop) throw new MalformedStreamEvent(invalid);
                        throw invalid;
                    }
                    if (event.containsKey("error")) throw CapabilitySupport.error(502, "DOWNSTREAM_UNAVAILABLE", "模型流返回错误");
                    if (event.get("usage") instanceof Map<?, ?>) rawUsage.set(modelUsage(modelId, CapabilitySupport.object(event,"usage")));
                    Object choices=event.get("choices");StringBuilder delta=new StringBuilder();
                    if(choices instanceof List<?> l)for(Object o:l)if(o instanceof Map<?, ?> choice) {
                        if (requireStop && choice.get("finish_reason") != null) {
                            if (!"stop".equals(choice.get("finish_reason")))
                                throw CapabilitySupport.error(502, "MODEL_OUTPUT_INVALID", "图纸识读输出被截断或提前终止");
                            stopped.set(true);
                        }
                        Object d=choice.get("delta");if(d instanceof Map<?,?> dm&&dm.get("content") instanceof String s)delta.append(s);
                    }
                    // usage空增量也作为真实事件保留，调用者可忽略空字符串。
                    sink.next(redactor == null ? modelText(modelId, delta.toString()) : redactor.append(delta.toString()));
                } catch(Exception e){sink.error(mapped(e));}
            }),reader->{try{reader.close();}catch(IOException ignored){}})
                .timeout(Duration.ofSeconds(CapabilitySupport.seconds(c)))
                .doOnComplete(()->usage.success(call,rawUsage.get()))
                    .doOnError(e -> {
                        if (requireStop && !rawUsage.get().isEmpty())
                            usage.settle(call, rawUsage.get(), "MODEL_CALL_FAILED");
                        else usage.failed(call, "MODEL_CALL_FAILED");
                    })
                .doOnCancel(()->usage.failed(call,"CANCELLED"));
            if (!requireStop) return stream;
            // 完整报告不外发半份内容，坏帧时丢弃已读增量，再向同一提供商请求一次完整响应。
            return stream.collect(StringBuilder::new, StringBuilder::append).map(StringBuilder::toString).flux()
                    .onErrorResume(MalformedStreamEvent.class, ignored -> completeReport(scope, modelId, capability, c, body,
                            endpoint(c, pathKey, defaultPath),max));
        }).subscribeOn(Schedulers.boundedElastic());
    }

    private Flux<String> completeReport(ExecutionScope scope, String modelId, String capability, Map<String, Object> config,
                                        Map<String, Object> streamBody, String url, long max) {
        return Mono.fromCallable(() -> {
            access.requireUse(scope, modelId);
            String call = usage.begin(scope, modelId, capability, -1, max);
            Map<String, Object> rawUsage = Map.of();
            try {
                var body = new LinkedHashMap<>(streamBody);
                body.put("stream", false);
                body.remove("stream_options");
                Map<String, Object> result;
                if (attachmentModels != null && AttachmentModelConnections.VISION_ID.equals(modelId)) {
                    var request = modelRequest(scope, modelId, capability, url, config).header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(CapabilitySupport.json(body), StandardCharsets.UTF_8)).build();
                    result = CapabilitySupport.parse(modelText(modelId, new String(http.send(request).body(), StandardCharsets.UTF_8)));
                } else result = http.json(scope, url, config, body);
                rawUsage = modelUsage(modelId, CapabilitySupport.object(result, "usage"));
                if (!(result.get("choices") instanceof List<?> choices) || choices.isEmpty()
                        || !(choices.get(0) instanceof Map<?, ?> choice) || !"stop".equals(choice.get("finish_reason")))
                    throw CapabilitySupport.error(502, "MODEL_OUTPUT_INVALID", "图纸完整响应被截断或缺少完整结束标志");
                if (!(choice.get("message") instanceof Map<?, ?> message) || !(message.get("content") instanceof String text) || text.isBlank())
                    throw CapabilitySupport.error(502, "MODEL_OUTPUT_INVALID", "图纸视觉模型没有返回报告正文");
                usage.success(call, rawUsage);
                return modelText(modelId,text);
            } catch (Exception error) {
                if (rawUsage.isEmpty()) usage.failed(call, "MODEL_CALL_FAILED");
                else usage.settle(call, rawUsage, "MODEL_CALL_FAILED");
                throw mapped(error);
            }
        }).subscribeOn(Schedulers.boundedElastic()).flux();
    }

    private static final class MalformedStreamEvent extends ApiException {
        MalformedStreamEvent(ApiException cause) {
            super(502, "MODEL_OUTPUT_INVALID", "模型SSE事件不是有效JSON对象");
            initCause(cause);}
    }
    private BufferedReader openStream(HttpRequest request) {
        try {
            var response=http.client().send(request,HttpResponse.BodyHandlers.ofInputStream());
            if(response.statusCode()<200||response.statusCode()>=300){response.body().close();throw CapabilitySupport.error(502,"DOWNSTREAM_UNAVAILABLE","模型返回HTTP "+response.statusCode());}
            if(!response.headers().firstValue("Content-Type").orElse("").contains("text/event-stream")){response.body().close();throw CapabilitySupport.error(502,"MODEL_OUTPUT_INVALID","模型未返回SSE流");}
            return new BufferedReader(new InputStreamReader(response.body(),StandardCharsets.UTF_8));
        }catch(InterruptedException e){Thread.currentThread().interrupt();throw CapabilitySupport.error(409,"CANCELLED","模型调用已取消");}catch(Exception e){throw mapped(e);}
    }
    private static String nextEvent(BufferedReader reader)throws IOException {
        StringBuilder data=new StringBuilder();String line;
        while((line=reader.readLine())!=null){if(line.isEmpty()){if(data.length()>0)return data.toString();continue;}if(line.startsWith("data:")){if(data.length()>0)data.append('\n');data.append(line.substring(5).stripLeading());}if(data.length()>8*1024*1024)throw CapabilitySupport.error(502,"RESPONSE_TOO_LARGE","模型事件过大");}
        return data.length()>0?data.toString():null;
    }
    /** 按发布协议转写音频；DashScope以chat input_audio调用并立即返回每段增量，不聚合全文。 */
    public Flux<Map<String,Object>> transcribeStream(ExecutionScope scope,String modelId,String filename,String mime,byte[] audio){
        return Flux.defer(()->{
            var c=config(scope,modelId,"ASR");String protocol=CapabilitySupport.text(c,"asrProtocol","OPENAI_MULTIPART");
            if(protocol.equals("OPENAI_MULTIPART"))return Mono.fromCallable(()->transcribe(scope,modelId,filename,mime,audio)).subscribeOn(Schedulers.boundedElastic()).flux();
            if(!protocol.equals("DASHSCOPE_CHAT_AUDIO"))return Flux.error(CapabilitySupport.error(422,"VALIDATION_FAILED","不支持的asrProtocol"));
            String format=mime.startsWith("audio/")?mime.substring(6).split(";")[0]:filename.substring(filename.lastIndexOf('.')+1);if(format.equals("mpeg"))format="mp3";if(format.equals("x-wav"))format="wav";
            var input=Map.of("type","input_audio","input_audio",Map.of("data","data:"+mime+";base64,"+Base64.getEncoder().encodeToString(audio),"format",format));
            return textStream(scope,modelId,"ASR",List.of(Map.of("role","user","content",List.of(input))),"asrPath","/chat/completions")
                    .map(delta->Map.<String,Object>of("text",delta,"delta",delta,"partial",true));
        });
    }
    /** 真实multipart ASR请求，转写由控制器通过SSE传给调用者。 */
    public Map<String,Object> transcribe(ExecutionScope scope,String modelId,String filename,String mime,byte[] audio) {
        var c=config(scope,modelId,"ASR");String call=usage.begin(scope,modelId,"ASR",-1,-1);
        try {
            String boundary="np-"+UUID.randomUUID();ByteArrayOutputStream out=new ByteArrayOutputStream();
            String safeName=filename.replaceAll("[^a-zA-Z0-9._-]","_");
            out.write(("--"+boundary+"\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\n"+c.get("model")+"\r\n--"+boundary+"\r\nContent-Disposition: form-data; name=\"file\"; filename=\""+safeName+"\"\r\nContent-Type: "+mime+"\r\n\r\n").getBytes(StandardCharsets.UTF_8));out.write(audio);out.write(("\r\n--"+boundary+"--\r\n").getBytes(StandardCharsets.UTF_8));
            var req=http.request(scope,endpoint(c,"asrPath","/audio/transcriptions"),c).header("Content-Type","multipart/form-data; boundary="+boundary).POST(HttpRequest.BodyPublishers.ofByteArray(out.toByteArray())).build();
            var result=CapabilitySupport.parse(new String(http.send(req).body(),StandardCharsets.UTF_8));if(!(result.get("text") instanceof String))throw CapabilitySupport.error(502,"MODEL_OUTPUT_INVALID","ASR缺少text");usage.success(call,CapabilitySupport.object(result,"usage"));return result;
        }catch(Exception e){usage.failed(call,"ASR_FAILED");throw mapped(e);}
    }
    /** 真实TTS响应必须为音频，成果交由文件服务按运行身份发布。 */
    public Map<String,Object> synthesize(ExecutionScope scope,String modelId,String text,String voice) {
        var c=config(scope,modelId,"TTS");String call=usage.begin(scope,modelId,"TTS",-1,-1);
        try {
            String protocol=CapabilitySupport.text(c,"ttsProtocol","OPENAI_AUDIO");java.net.http.HttpResponse<byte[]> response;
            if(protocol.equals("DASHSCOPE")){
                var input=Map.of("text",text,"voice",voice==null||voice.isBlank()?CapabilitySupport.text(c,"voice","Cherry"):voice,"language_type",CapabilitySupport.text(c,"language","Chinese"));
                var result=http.json(scope,endpoint(c,"ttsPath","/services/aigc/multimodal-generation/generation"),c,Map.of("model",c.get("model"),"input",input));
                String audioUrl=CapabilitySupport.text(CapabilitySupport.object(CapabilitySupport.object(result,"output"),"audio"),"url");if(audioUrl.isBlank())throw CapabilitySupport.error(502,"MODEL_OUTPUT_INVALID","TTS缺少音频地址");
                // 签名音频URL仅在本次调用内存中使用；下载不携带模型Authorization，也不向调用者暴露URL。
                response=http.send(http.request(scope,audioUrl,Map.of("timeoutSeconds",CapabilitySupport.seconds(c))).GET().build());
            }else if(protocol.equals("OPENAI_AUDIO")){
                var body=Map.of("model",c.get("model"),"input",text,"voice",voice==null||voice.isBlank()?CapabilitySupport.text(c,"voice","alloy"):voice,"response_format","mp3");
                var req=http.request(scope,endpoint(c,"ttsPath","/audio/speech"),c).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(CapabilitySupport.json(body))).build();response=http.send(req);
            }else throw CapabilitySupport.error(422,"VALIDATION_FAILED","不支持的ttsProtocol");
            String mime=response.headers().firstValue("Content-Type").orElse("").split(";")[0];
            if(!(mime.startsWith("audio/")||mime.equals("application/octet-stream"))||response.body().length==0)throw CapabilitySupport.error(502,"MODEL_OUTPUT_INVALID","TTS未返回音频");
            // 格式和完整帧先验真，再发布文件及成功计量，避免把HTTP 200错误正文当作音频。
            String fileMime=verifiedAudioMime(response.body(),protocol.equals("DASHSCOPE"));
            var file=files.createArtifact(scope,fileMime.equals("audio/wav")?"speech.wav":"speech.mp3",fileMime,response.body());usage.success(call,Map.of());return Map.of("file",file,"mimeType",fileMime);
        }catch(Exception e){usage.failed(call,"TTS_FAILED");throw mapped(e);}
    }
    /** 验证当前TTS协议输出的WAV容器或MP3完整帧，不信任Content-Type或文件名。 */
    private static String verifiedAudioMime(byte[] audio,boolean dashscope){
        if(tag(audio,0,"RIFF")&&tag(audio,8,"WAVE")){
            var bytes=java.nio.ByteBuffer.wrap(audio).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            long riffSize=Integer.toUnsignedLong(bytes.getInt(4));int position=12,align=0;long dataSize=0;boolean format=false,streamHeader=false;
            while(position+8<=audio.length){
                long length=Integer.toUnsignedLong(bytes.getInt(position+4));int start=position+8;
                // DashScope原生流式WAV使用固定未知长度占位；已完整下载后按实际PCM长度规范化。
                if(dashscope&&tag(audio,position,"data")&&riffSize==2147483583L&&length==2147483547L&&start==44){length=audio.length-start;bytes.putInt(position+4,(int)length);streamHeader=true;}
                long end=(long)start+length;if(end>audio.length)throw invalidAudio();
                if(tag(audio,position,"fmt ")){
                    if(length<16)throw invalidAudio();int encoding=Short.toUnsignedInt(bytes.getShort(start)),channels=Short.toUnsignedInt(bytes.getShort(start+2)),bits=Short.toUnsignedInt(bytes.getShort(start+14));
                    long rate=Integer.toUnsignedLong(bytes.getInt(start+4)),byteRate=Integer.toUnsignedLong(bytes.getInt(start+8));align=Short.toUnsignedInt(bytes.getShort(start+12));
                    if(!(encoding==1||encoding==3||encoding==65534&&length>=40)||channels==0||rate==0||bits==0||bits%8!=0||align!=(long)channels*bits/8||byteRate!=rate*align)throw invalidAudio();format=true;
                }
                if(tag(audio,position,"data"))dataSize+=length;
                position=(int)end+(int)(length&1);
            }
            if(!format||dataSize==0||align==0||dataSize%align!=0||position!=audio.length||(!streamHeader&&riffSize!=audio.length-8L))throw invalidAudio();
            if(streamHeader)bytes.putInt(4,audio.length-8);return "audio/wav";
        }
        int position=0,frames=0;
        if(tag(audio,0,"ID3")){
            if(audio.length<10)throw invalidAudio();int size=0;for(int i=6;i<10;i++){int value=audio[i]&255;if(value>=128)throw invalidAudio();size=(size<<7)|value;}
            position=10+size+((audio[5]&16)!=0?10:0);if(position>=audio.length)throw invalidAudio();
        }
        // MPEG Layer III按版本、码率与采样率推导每帧长度，拒绝只含同步字或被截断的MP3。
        int[] rateTable={44100,48000,32000},mpeg1={0,32,40,48,56,64,80,96,112,128,160,192,224,256,320},mpeg2={0,8,16,24,32,40,48,56,64,80,96,112,128,144,160};
        while(position<audio.length){
            if(audio.length-position==128&&tag(audio,position,"TAG")){position=audio.length;break;}
            if(position+4>audio.length)throw invalidAudio();int header=java.nio.ByteBuffer.wrap(audio,position,4).getInt();int version=(header>>>19)&3,layer=(header>>>17)&3,bitrate=(header>>>12)&15,sample=(header>>>10)&3;
            if((header&0xffe00000)!=0xffe00000||version==1||layer!=1||bitrate==0||bitrate==15||sample==3)throw invalidAudio();
            int rate=rateTable[sample]/(version==3?1:version==2?2:4);int length=(version==3?144000:72000)*(version==3?mpeg1[bitrate]:mpeg2[bitrate])/rate+((header>>>9)&1);
            if(length<4||position+length>audio.length)throw invalidAudio();position+=length;frames++;
        }
        if(frames==0)throw invalidAudio();return "audio/mpeg";
    }
    private static boolean tag(byte[] bytes,int offset,String value){return offset>=0&&offset+value.length()<=bytes.length&&new String(bytes,offset,value.length(),StandardCharsets.US_ASCII).equals(value);}
    private static RuntimeException invalidAudio(){return CapabilitySupport.error(502,"MODEL_OUTPUT_INVALID","TTS音频格式或长度无效");}
    /** 逐个真实探测配置能力，CHAT/VISION保持流式；不以声明能力冒充检查成功。 */
    public Flux<Map<String,Object>> check(ExecutionScope scope,String id) {
        var c=CapabilitySupport.object(CapabilitySupport.resource(scope,id),"config");
        if(CapabilitySupport.strings(c,"capabilities").isEmpty())return Flux.error(CapabilitySupport.error(422,"VALIDATION_FAILED","模型尚未配置可检测能力"));
        return Flux.fromIterable(CapabilitySupport.strings(c,"capabilities")).concatMap(cap->{
            if(cap.equals("CHAT")||cap.equals("VISION")){
                // 使用64×64合成色块，满足真实视觉提供商的最小图片尺寸且不包含业务图像。
                Object content=cap.equals("VISION")?List.of(Map.of("type","text","text","Describe this image briefly"),Map.of("type","image_url","image_url",Map.of("url","data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAEAAAABACAIAAAAlC+aJAAAAeklEQVR4nO3PUQkAIBTAwBfFqEY1iiH8OITBAtxm7fN1wwUNaEEDWtCAFjSgBQ1oQQNa0IAWNKAFDWhBA1rQgBY0oAUNaEEDWtCAFjSgBQ1oQQNa0IAWNKAFDWhBA1rQgBY0oAUNaEEDWtCAFjSgBQ1oQQNa0IAWPHYBHooBaUWUf6MAAAAASUVORK5CYII="))):"Reply OK";
                return chat(scope,id,List.of(Map.of("role","user","content",content))).map(delta->Map.<String,Object>of("capability",cap,"delta",delta)).concatWithValues(Map.of("capability",cap,"status","PASSED"));
            }
            if(cap.equals("ASR"))return transcribeStream(scope,id,"check.wav","audio/wav",silentWav()).map(result->{var event=new LinkedHashMap<String,Object>(result);event.put("capability",cap);return (Map<String,Object>)event;}).concatWithValues(Map.of("capability",cap,"status","PASSED"));
            return Flux.defer(()->{
                Map<String,Object> result=switch(cap){
                    case "EMBEDDING" -> Map.of("dimensions",embed(scope,id,List.of("capability check")).get(0).size());
                    case "RERANK" -> Map.of("results",rerank(scope,id,"energy",List.of("energy","water"),1));
                    case "TTS" -> synthesize(scope,id,"Model capability check","");
                    default -> throw CapabilitySupport.error(422,"CAPABILITY_NOT_SUPPORTED","未知模型能力 "+cap);
                };return Flux.just(Map.<String,Object>of("capability",cap,"status","PASSED","result",result));
            }).subscribeOn(Schedulers.boundedElastic());
        });
    }
    private static byte[] silentWav(){byte[] b=new byte[32044];var v=java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN);v.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(b.length-8).put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16).putShort((short)1).putShort((short)1).putInt(16000).putInt(32000).putShort((short)2).putShort((short)16).put("data".getBytes(StandardCharsets.US_ASCII)).putInt(32000);return b;}
    private static RuntimeException mapped(Exception e){
        if(e instanceof com.shenzhenenergy.newplatform.core.ApiException a)return a;
        boolean timeout=e instanceof java.net.http.HttpTimeoutException||e instanceof java.util.concurrent.TimeoutException;
        return CapabilitySupport.error(timeout?504:502,timeout?"TIMEOUT":"DOWNSTREAM_UNAVAILABLE","模型能力调用失败（"+e.getClass().getSimpleName()+"）");
    }
}
