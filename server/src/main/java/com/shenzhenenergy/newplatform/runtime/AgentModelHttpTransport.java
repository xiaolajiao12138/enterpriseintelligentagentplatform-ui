package com.shenzhenenergy.newplatform.runtime;

import io.agentscope.core.model.transport.HttpRequest;
import io.agentscope.core.model.transport.HttpResponse;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.core.model.transport.HttpTransportConfig;
import io.agentscope.core.model.transport.HttpTransportException;
import io.agentscope.core.model.transport.HttpTransportFactory;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeoutException;
import org.springframework.core.codec.StringDecoder;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.netty.http.client.HttpClientRequest;

/** 将原生模型 HTTP 流接入受治理的 WebClient，使取消直接释放网络订阅。 */
@Component
public final class AgentModelHttpTransport implements HttpTransport {
    private final WebClient client;

    /** 复用平台连接器、连接超时与解码大小限制，模型保留原生响应超时策略。 */
    public AgentModelHttpTransport(WebClient.Builder builder) {
        // BufferedReader 同时识别 CRLF、LF 和 CR；注册时继承平台的缓冲区上限。
        this.client=builder.clone().codecs(codecs->codecs.customCodecs().registerWithDefaultConfig(
                StringDecoder.textPlainOnly(List.of("\r\n","\n","\r"),true))).build();
    }

    /** 非流式调用仍交给 SDK 默认实现，返回其原始 HTTP 响应。 */
    @Override public HttpResponse execute(HttpRequest request) {
        return HttpTransportFactory.getDefault().execute(request);
    }

    /** 原样传递请求，以原生 SSE/NDJSON 行语义输出数据，取消同步向网络订阅传播。 */
    @Override public Flux<String> stream(HttpRequest request) {
        return Flux.defer(()-> {
            long started=System.nanoTime();
            Sinks.Empty<Void> headersReceived=Sinks.empty();
            WebClient.RequestBodySpec outgoing=client.method(HttpMethod.valueOf(request.getMethod().toUpperCase(Locale.ROOT)))
                    .uri(java.net.URI.create(request.getUrl())).headers(headers->request.getHeaders().forEach(headers::set))
                    // 共享连接器的原始读取超时由 SDK 的首帧/帧间预算替代，避免收紧长推理请求。
                    .httpRequest(nativeRequest->nativeRequest.<HttpClientRequest>getNativeRequest().responseTimeout(null));
            WebClient.RequestHeadersSpec<?> body=request.getBody()==null?outgoing:outgoing.bodyValue(request.getBody());
            Flux<String> response=body.exchangeToFlux(received-> {
                headersReceived.tryEmitEmpty();
                return decode(received,request,started);
            });
            // 响应头尚未到达也使用同一个原生预算；收到头后取消计时器，网络取消不依赖阻塞 reader.close。
            Flux<String> headerTimeout=Mono.delay(HttpTransportConfig.DEFAULT_RESPONSE_TIMEOUT)
                    .takeUntilOther(headersReceived.asMono())
                    .flatMapMany(ignored->Flux.error(new TimeoutException("Model HTTP response timed out")));
            return Flux.merge(response,headerTimeout);
        }).onErrorMap(error->error instanceof HttpTransportException?error:
                new HttpTransportException("Streaming request failed",error));
    }

    private Flux<String> decode(ClientResponse response,HttpRequest request,long started) {
        int status=response.statusCode().value();
        if(status<200||status>=300) {
            // SDK 在错误正文读取失败或超时时仍保留 HTTP 状态，正文为空；此处不记录模型正文或凭证。
            return response.bodyToMono(String.class).defaultIfEmpty("").timeout(HttpTransportConfig.DEFAULT_RESPONSE_TIMEOUT)
                    .onErrorReturn("").flatMapMany(body->Flux.error(new HttpTransportException("HTTP request failed: "+status,status,body)));
        }
        // 仅调整本地解码 MIME，防止 Spring SSE reader 合并或剥离 data:，线上协议和请求头保持原样。
        Flux<String> lines=response.mutate().headers(headers->headers.setContentType(new MediaType("text","plain",StandardCharsets.UTF_8)))
                .build().bodyToFlux(String.class);
        Flux<String> data="ndjson".equals(request.getHeaders().get("X-AgentScope-Stream-Format"))?
                lines.filter(line->!line.isEmpty()):lines.filter(line->line.startsWith("data:"))
                        .map(line->line.substring("data:".length()).trim()).takeWhile(line->!"[DONE]".equals(line)).filter(line->!line.isEmpty());
        // 首帧包含连接及响应头耗时；后续按有效数据帧刷新空闲预算，与 SDK 2.0.4 一致。
        Duration remaining=HttpTransportConfig.DEFAULT_RESPONSE_TIMEOUT.minus(Duration.ofNanos(System.nanoTime()-started));
        return data.timeout(Mono.delay(remaining.isNegative()?Duration.ZERO:remaining),
                ignored->Mono.delay(HttpTransportConfig.DEFAULT_STREAM_IDLE_TIMEOUT));
    }

    /** 连接池和 SDK 默认传输均由其所有者管理，单个模型关闭不得销毁共享资源。 */
    @Override public void close() { }
}
