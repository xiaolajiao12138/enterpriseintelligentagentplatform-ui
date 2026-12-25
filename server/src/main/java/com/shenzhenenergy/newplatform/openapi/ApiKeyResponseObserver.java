package com.shenzhenenergy.newplatform.openapi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.reactivestreams.Publisher;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.*;
import reactor.core.publisher.*;

/** 观察标准错误码而不改写响应字节，SSE业务失败不会误计为HTTP200成功。 */
public final class ApiKeyResponseObserver extends ServerHttpResponseDecorator {
    private final ObjectMapper json;private final AtomicReference<String> errorCode;private final AtomicBoolean businessCancelled;private final StringBuilder pending=new StringBuilder();
    /** 只将稳定错误码交给审计，任何请求/模型正文都不落入审计。 */
    public ApiKeyResponseObserver(ServerHttpResponse response,ObjectMapper json,AtomicReference<String> errorCode,AtomicBoolean businessCancelled){super(response);this.json=json;this.errorCode=errorCode;this.businessCancelled=businessCancelled;}
    /** 复用原始缓冲区传输，读取副本不推进readPosition。 */
    @Override public Mono<Void> writeWith(Publisher<? extends DataBuffer> body){return super.writeWith(Flux.from(body).doOnNext(this::observe));}
    /** SSE分组flush同样经过只读错误观察器。 */
    @Override public Mono<Void> writeAndFlushWith(Publisher<? extends Publisher<? extends DataBuffer>> body){return super.writeAndFlushWith(Flux.from(body).map(group->Flux.from(group).doOnNext(this::observe)));}
    private void observe(DataBuffer buffer){
        MediaType type=getHeaders().getContentType();boolean sse=type!=null&&MediaType.TEXT_EVENT_STREAM.isCompatibleWith(type);boolean failure=getStatusCode()!=null&&getStatusCode().value()>=400;if(!sse&&!failure)return;
        // 限制内存；响应正文只在当前回调解析，不持久化或记录日志。
        if(buffer.readableByteCount()>65536){pending.setLength(0);return;}String chunk=buffer.toString(StandardCharsets.UTF_8);
        if(!sse){parse(chunk,false);return;}
        pending.append(chunk);if(pending.length()>65536){pending.setLength(0);return;}int newline;
        while((newline=pending.indexOf("\n"))>=0){String line=pending.substring(0,newline).stripTrailing();pending.delete(0,newline+1);if(line.startsWith("data:"))parse(line.substring(5).trim(),true);}
    }
    private void parse(String text,boolean sse){
        try{JsonNode root=json.readTree(text);if(root==null)return;String type=root.path("type").asText();JsonNode payload=root.path("payload");
            if(sse&&!type.endsWith(".failed")&&!java.util.Set.of("failure","run.interrupted","run.cancelled","terminal").contains(type))return;
            String code=(sse?payload:root).path("code").asText();if(code.isBlank())code=(sse?payload:root).path("errorCode").asText();
            // 模型结束可能先发model.failed并携带CANCELLED状态/错误码，这是取消派生事件而非真实失败。
            boolean cancelled=sse&&("run.cancelled".equals(type)||"CANCELLED".equals(payload.path("status").asText())||"CANCELLED".equals(payload.path("state").asText())||"CANCELLED".equals(code));
            if(cancelled)businessCancelled.set(true);
            if(sse&&"terminal".equals(type)&&!cancelled&&!"FAILED".equals(payload.path("status").asText()))return;
            // 正常业务取消不补失败码；显式错误和其他失败事件继续优先于取消终态。
            if(cancelled&&"CANCELLED".equals(code))code="";if(code.isBlank()&&sse&&!cancelled)code="SSE_EXECUTION_FAILED";
            if(code.matches("[A-Za-z][A-Za-z0-9_.:-]{0,100}")){
                // 末尾无code的FAILED终态只补缺省码，不能覆盖先前failure事件的真实业务错误。
                if("SSE_EXECUTION_FAILED".equals(code))errorCode.compareAndSet("",code);else errorCode.set(code);
            }
        }catch(Exception ignored){/* 非完整JSON片段不影响原始响应传输。 */}
    }
}
