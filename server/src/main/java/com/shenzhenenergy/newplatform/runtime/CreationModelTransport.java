package com.shenzhenenergy.newplatform.runtime;

import com.shenzhenenergy.newplatform.core.ApiException;
import io.agentscope.core.model.transport.HttpRequest;
import io.agentscope.core.model.transport.HttpResponse;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.core.model.transport.HttpTransportException;
import io.agentscope.core.util.JsonUtils;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

final class CreationModelTransport implements HttpTransport {
    private final HttpTransport delegate;
    private final boolean textOnly;
    CreationModelTransport(HttpTransport delegate,boolean textOnly){this.delegate=delegate;this.textOnly=textOnly;}
    static Map<String,Object> textRequest(Map<String,Object> source) {
        var result=new LinkedHashMap<>(source);result.remove("tools");result.remove("tool_choice");result.remove("parallel_tool_calls");result.remove("functions");result.remove("function_call");
        var messages=new ArrayList<Map<String,Object>>();
        if(source.get("messages") instanceof List<?> list)for(Object value:list) {
            var item=AgentExecution.object(value);String role=UsageService.text(item,"role");
            if(Set.of("tool","function").contains(role))continue;
            var message=new LinkedHashMap<>(item);message.remove("tool_calls");message.remove("tool_call_id");message.remove("function_call");
            if("assistant".equals(role)) {
                Object content=message.get("content");
                if(content instanceof List<?> blocks)content=blocks.stream().map(AgentExecution::object).filter(block->"text".equals(block.get("type"))).map(block->UsageService.text(block,"text")).reduce("",String::concat);
                if(!(content instanceof String text)||text.isBlank())continue;
                message.put("content",content);
            }
            messages.add(message);
        }
        result.put("messages",messages);return result;
    }

    /**
     * 新一轮只继承对话正文和创建上下文，资源工具数据需要按本轮权限重新获取。
     */
    static Map<String, Object> resourceRequest(Map<String, Object> source) {
        if (!(source.get("messages") instanceof List<?> messages)) return source;
        int currentUser = messages.size() - 1;
        while (currentUser > 0 && !"user".equals(AgentExecution.object(messages.get(currentUser)).get("role")))
            currentUser--;

        boolean changed = false;
        Set<String> removedCalls = new HashSet<>();
        List<Object> retainedMessages = new ArrayList<>();
        for (Object value : messages.subList(0, Math.max(0, currentUser))) {
            Map<String, Object> message = AgentExecution.object(value);
            if ("tool".equals(message.get("role")) && removedCalls.contains(message.get("tool_call_id"))) continue;
            if (message.get("tool_calls") instanceof List<?> calls) {
                removedCalls.clear();
                var retainedCalls = new ArrayList<>();
                for (Object item : calls) {
                    var call = AgentExecution.object(item);
                    String name = UsageService.text(AgentExecution.object(call.get("function")), "name");
                    if (DefaultChatResources.LOOKUP.equals(name) || DefaultChatResources.INVOKE.equals(name)
                            || CreationPlanningTools.LOOKUP.equals(name) || ResourceCreationSkill.TOOL.equals(name)) {
                        removedCalls.add(UsageService.text(call, "id"));
                    } else retainedCalls.add(item);
                }
                if (retainedCalls.size() != calls.size()) {
                    changed = true;
                    var safe = new LinkedHashMap<>(message);
                    if (retainedCalls.isEmpty()) {
                        Object content = safe.get("content");
                        if (content == null || content instanceof String text && text.isBlank()
                                || content instanceof List<?> blocks && blocks.isEmpty()) continue;
                        safe.remove("tool_calls");
                    } else safe.put("tool_calls", retainedCalls);
                    value = safe;
                }
            }
            retainedMessages.add(value);
        }
        if (!changed) return source;
        retainedMessages.addAll(messages.subList(currentUser, messages.size()));
        var result = new LinkedHashMap<>(source);
        result.put("messages", retainedMessages);
        return result;
    }

    private HttpRequest request(HttpRequest request) {
        if (request.getBody() == null) return request;
        var body = AgentExecution.object(JsonUtils.getJsonCodec().fromJson(request.getBody(), Map.class));
        var projected = textOnly ? textRequest(body) : resourceRequest(body);
        if (projected == body) return request;
        return HttpRequest.builder().url(request.getUrl()).method(request.getMethod()).headers(request.getHeaders())
                .body(JsonUtils.getJsonCodec().toJson(projected)).build();
    }
    static Throwable failure(Throwable error) {
        for(Throwable cause=error;cause!=null;cause=cause.getCause())if(cause instanceof HttpTransportException http) {
            String body=Objects.toString(http.getResponseBody(),"").toLowerCase(Locale.ROOT);
            if((http.getStatusCode()==400||http.getStatusCode()==422)&&(body.contains("tools")||body.contains("tool_choice"))&&(body.contains("not support")||body.contains("unsupported")||body.contains("not allowed")))return new ApiException(422,"CREATION_MODEL_UNSUPPORTED","当前模型明确拒绝工具请求；可保留当前模型与附件，切换仅问答后明确发送新请求");
        }
        for(Throwable cause=error;cause!=null;cause=cause.getCause())if(cause instanceof ApiException api&&"CREATION_MODEL_UNSUPPORTED".equals(api.code()))return api;
        return error;
    }
    public HttpResponse execute(HttpRequest request){try{return delegate.execute(request(request));}catch(RuntimeException error){if(!textOnly&&failure(error) instanceof RuntimeException mapped)throw mapped;throw error;}}
    public Flux<String> stream(HttpRequest request){return Flux.defer(()->delegate.stream(request(request))).onErrorMap(error->textOnly?error:failure(error));}
    public void close(){}
}
