package com.shenzhenenergy.newplatform.capabilities;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.SecretService;
import com.shenzhenenergy.newplatform.identity.ExecutionScope;
import org.springframework.stereotype.Component;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

/** 统一外部能力HTTP客户端：不跟随重定向，凭证只由服务端引用解析。 */
@Component
public class CapabilityHttpClient {
    private final SecretService secrets;
    private final HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
    /** 注入服务器凭证解析器，不接收模型提供的鉴权头。 */
    public CapabilityHttpClient(SecretService secrets) { this.secrets=secrets; }
    /** 构建受控请求，透传运行关联信息且拒绝配置冒充用户身份。 */
    public HttpRequest.Builder request(ExecutionScope scope,String url,Map<String,Object> config) {
        return request(scope,url,config,"Authorization",CapabilitySupport.text(config,"credentialPrefix","Bearer "));
    }
    /** 专用适配器指定凭证头与精确前缀，空前缀可用于原样API Key；旧入口保持原语义。 */
    public HttpRequest.Builder request(ExecutionScope scope,String url,Map<String,Object> config,String credentialHeader,String credentialPrefix) {
        if(credentialHeader==null||!credentialHeader.matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+")||Set.of("cookie","host","content-length","content-type","connection","transfer-encoding","x-user-id","x-tenant-id","x-run-id","x-request-id","x-trace-id").contains(credentialHeader.toLowerCase(Locale.ROOT)))throw CapabilitySupport.error(422,"VALIDATION_FAILED","凭证头无效");
        var b=HttpRequest.newBuilder(CapabilitySupport.httpUri(url)).timeout(Duration.ofSeconds(CapabilitySupport.seconds(config)));
        for(var e:CapabilitySupport.object(config,"headers").entrySet()) {
            String key=e.getKey();
            if(Set.of("authorization","cookie","host","x-user-id","x-tenant-id","x-run-id","x-request-id","x-trace-id").contains(key.toLowerCase(Locale.ROOT))||key.equalsIgnoreCase(credentialHeader)) throw CapabilitySupport.error(422,"VALIDATION_FAILED","身份及鉴权头必须由服务器生成");
            b.header(key,String.valueOf(e.getValue()));
        }
        String secret=secrets.resolve(CapabilitySupport.text(config,"credentialRef"));
        if(!secret.isBlank()) b.header(credentialHeader,Objects.requireNonNullElse(credentialPrefix,"Bearer ")+secret);
        if(scope!=null) b.header("X-Run-Id",scope.runId()).header("X-Trace-Id",scope.runId()).header("X-Request-Id",UUID.randomUUID().toString());
        return b;
    }
    /** 执行真实请求；错误响应正文不回显，避免远程服务器反射凭证。 */
    public HttpResponse<byte[]> send(HttpRequest request) {
        try {
            var response=client.send(request,HttpResponse.BodyHandlers.ofByteArray());
            if(response.statusCode()<200||response.statusCode()>=300) throw CapabilitySupport.error(response.statusCode()==408||response.statusCode()==504?504:502,"DOWNSTREAM_UNAVAILABLE","外部能力返回HTTP "+response.statusCode());
            if(response.body().length>32*1024*1024) throw CapabilitySupport.error(502,"RESPONSE_TOO_LARGE","外部能力响应超过32MiB");
            return response;
        } catch(ApiException e) { throw e; } catch(java.net.http.HttpTimeoutException e) { throw CapabilitySupport.error(504,"TIMEOUT","外部能力调用超时"); }
        catch(InterruptedException e) { Thread.currentThread().interrupt(); throw CapabilitySupport.error(409,"CANCELLED","能力执行已取消"); }
        catch(Exception e) { throw CapabilitySupport.error(502,"DOWNSTREAM_UNAVAILABLE","外部能力连接失败（"+e.getClass().getSimpleName()+"）"); }
    }
    /** 发送JSON请求并解析真实返回。 */
    public Map<String,Object> json(ExecutionScope scope,String url,Map<String,Object> config,Object body) {
        var req=request(scope,url,config).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(CapabilitySupport.json(body),StandardCharsets.UTF_8)).build();
        return CapabilitySupport.parse(safeText(config,new String(send(req).body(),StandardCharsets.UTF_8)));
    }
    /** 清除下游可能反射的当前连接凭证，再把查询结果暴露给模型或下载调用者。 */
    public String safeText(Map<String,Object> config,String text){String secret=secrets.resolve(CapabilitySupport.text(config,"credentialRef"));if(secret.isBlank())return text;return text.replace(secret,"[REDACTED_SECRET]");}
    /** 发送JSON并保留对象或数组结构，用于专用rerank协议。 */
    public com.fasterxml.jackson.databind.JsonNode jsonTree(ExecutionScope scope,String url,Map<String,Object> config,Object body){
        var req=request(scope,url,config).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(CapabilitySupport.json(body),StandardCharsets.UTF_8)).build();
        try{return CapabilitySupport.JSON.readTree(safeText(config,new String(send(req).body(),StandardCharsets.UTF_8)));}catch(ApiException e){throw e;}catch(Exception e){throw CapabilitySupport.error(502,"DOWNSTREAM_RESPONSE_INVALID","外部能力返回无效JSON");}
    }
    /** 仅供流式模型接入共享连接设置，取消由响应流close和线程中断传播。 */
    public HttpClient client() { return client; }
}
