package com.shenzhenenergy.newplatform.identity;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.SecretService;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.reactivestreams.Publisher;
import org.springframework.core.io.buffer.*;
import org.springframework.http.*;
import org.springframework.http.client.reactive.ClientHttpRequest;
import org.springframework.util.*;
import org.springframework.web.reactive.function.client.*;
import reactor.core.publisher.*;

/** 仅使用内存 HTTP 响应与合成数据，不连接数据库、业务服务或真实用户中心。 */
public final class UserHubClientProbe {
    private static final String BASE = "https://userhub.invalid";
    private static final String TOKEN = "synthetic-probe-token";
    private static final Map<String, Object> PAGE = Map.of("page", 1, "size", 100);
    private static int checks;

    private static final class Secrets extends SecretService {
        int calls;
        String token = TOKEN;
        RuntimeException failure;
        Secrets() { super(null, ""); }
        @Override public String resolve(String reference) {
            calls++;
            check("DB:probe.userhub".equals(reference), "凭证仅按服务端 DB 引用解析");
            if (failure != null) throw failure;
            return token;
        }
    }

    private static final class Request implements ClientHttpRequest {
        final ClientRequest source;
        final HttpHeaders headers = new HttpHeaders();
        final MultiValueMap<String, HttpCookie> cookies = new LinkedMultiValueMap<>();
        final Map<String, Object> attributes = new HashMap<>();
        String body = "";
        Request(ClientRequest source) { this.source = source; }
        public HttpMethod getMethod() { return source.method(); }
        public URI getURI() { return source.url(); }
        public HttpHeaders getHeaders() { return headers; }
        public MultiValueMap<String, HttpCookie> getCookies() { return cookies; }
        public Map<String, Object> getAttributes() { return attributes; }
        @SuppressWarnings("unchecked") public <T> T getNativeRequest() { return (T) this; }
        public DataBufferFactory bufferFactory() { return DefaultDataBufferFactory.sharedInstance; }
        public void beforeCommit(java.util.function.Supplier<? extends Mono<Void>> action) { }
        public boolean isCommitted() { return false; }
        public Mono<Void> writeWith(Publisher<? extends DataBuffer> buffers) {
            return DataBufferUtils.join(buffers).doOnNext(buffer -> {
                body = buffer.toString(StandardCharsets.UTF_8);
                DataBufferUtils.release(buffer);
            }).then();
        }
        public Mono<Void> writeAndFlushWith(Publisher<? extends Publisher<? extends DataBuffer>> buffers) {
            return Flux.from(buffers).concatMap(this::writeWith).then();
        }
        public Mono<Void> setComplete() { return Mono.empty(); }
    }

    private static final class Fixture {
        final Secrets secrets = new Secrets();
        final AtomicInteger calls = new AtomicInteger();
        int status = 200;
        String response = "{\"success\":true,\"code\":200,\"data\":[],\"total\":0}";
        Throwable failure;
        Request request;
        final WebClient web = WebClient.builder().exchangeFunction(source -> {
            calls.incrementAndGet();
            request = new Request(source);
            return source.writeTo(request, ExchangeStrategies.withDefaults()).then(Mono.defer(() -> {
                if (failure != null) return Mono.error(failure);
                return Mono.just(ClientResponse.create(HttpStatusCode.valueOf(status))
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE).body(response).build());
            }));
        }).build();
        UserHubClient client() { return configured(BASE, "DB:probe.userhub", "bearer"); }
        UserHubClient configured(String base, String credential, String authentication) {
            return new UserHubClient(web, secrets, base, credential, authentication);
        }
    }

    private static void check(boolean passed, String label) {
        if (!passed) throw new AssertionError(label);
        checks++;
        System.out.println("PASS " + label);
    }

    private static ApiException rejects(int status, Runnable work) {
        try {
            work.run();
            throw new AssertionError("预期拒绝，HTTP " + status);
        } catch (ApiException error) {
            check(status == error.status(), "拒绝状态 " + status);
            check(!error.getMessage().contains(TOKEN) && !error.getMessage().contains("private-response")
                    && error.getCause() == null, "错误不携带原响应、令牌或原始异常");
            return error;
        }
    }

    private static void immutable(Runnable work, String label) {
        try { work.run(); throw new AssertionError(label); }
        catch (UnsupportedOperationException expected) { check(true, label); }
    }

    public static void main(String[] args) {
        Fixture f = new Fixture();
        f.response = "{\"success\":true,\"code\":200,\"data\":[{\"id\":\"uuid-b\",\"state\":null},{\"id\":\"uuid-a\"}],\"total\":9223372036854775807}";
        var page = f.client().users(PAGE);
        check(Long.MAX_VALUE == page.total(), "保留 long 总数");
        check(List.of("uuid-b", "uuid-a").equals(page.items().stream().map(row -> row.get("id")).toList()), "保留分页顺序和字符串 ID");
        immutable(() -> page.items().clear(), "返回列表不可修改");
        check(page.items().getFirst().containsKey("state"), "记录字段不额外校验并保留 null");
        check(HttpMethod.POST == f.request.getMethod()
                && "/userhub/rest/selectPageQuery".equals(f.request.getURI().getPath()), "用户使用固定 POST 路径");
        check(("Bearer " + TOKEN).equals(f.request.headers.getFirst(HttpHeaders.AUTHORIZATION)), "使用数据库解析的 Bearer");
        check(MediaType.APPLICATION_JSON.isCompatibleWith(f.request.headers.getContentType()), "请求使用 JSON");
        check(f.request.body.contains("\"page\":1") && f.request.body.contains("\"size\":100")
                && !f.request.body.contains("state"), "原样发送分页且不补状态筛选");

        var mutable = new ArrayList<Map<String, Object>>();
        mutable.add(Map.of("id", "copied"));
        var copied = new UserHubClient.UserPage(mutable, 1);
        mutable.clear();
        check(1 == copied.items().size(), "UserPage 构造复制外部列表");

        f.response = "[{\"id\":\"d-uuid\",\"parentId\":\"root-uuid\",\"companyId\":null}]";
        var departments = f.client().departments(Map.of("id", "d-uuid", "parentId", "root-uuid"));
        check("d-uuid".equals(departments.getFirst().get("id")), "支持顶层部门数组和字符串 UUID");
        check(f.request.body.contains("\"id\":\"d-uuid\"") && f.request.body.contains("\"parentId\":\"root-uuid\""), "请求 ID 字符串不转换数值");
        check("/userhub/rest/queryDepartment".equals(f.request.getURI().getPath()), "部门使用固定 POST 路径");
        immutable(() -> departments.clear(), "部门列表不可修改");
        f.response = "{\"success\":true,\"code\":200,\"data\":[{\"id\":17}],\"total\":1}";
        check(Integer.valueOf(17).equals(f.client().departments(Map.of()).getFirst().get("id")), "部门 envelope 与数值 ID 保持类型");
        f.response = "[]";
        check(f.configured(BASE, "", "none").departments(null).isEmpty(), "显式 none 模式允许无凭证");
        check(!f.request.headers.containsHeader(HttpHeaders.AUTHORIZATION), "none 模式不发送授权头");

        f.response = "{\"success\":true,\"code\":200,\"data\":[],\"total\":0}";
        for (String key : List.of("userId", "userName", "displayName", "phone", "email", "workNo", "departmentIds", "departmentNames", "positionIds", "positionNames", "companyIds", "companyNames", "roleIds", "roleCodes", "roleNames", "state")) {
            var query = new LinkedHashMap<>(PAGE);
            query.put(key, "opaque-value");
            f.client().users(query);
            check(f.request.body.contains("\"" + key + "\":\"opaque-value\""), "用户允许原文字段 " + key);
        }
        f.response = "[]";
        for (String key : List.of("id", "name", "code", "companyId", "parentId", "level", "isLeaf", "state", "deleted")) {
            Object value = Set.of("level", "isLeaf", "deleted").contains(key) ? 1L : "opaque-value";
            f.client().departments(Map.of(key, value));
            check(f.request.body.contains("\"" + key + "\":"), "部门允许原文字段 " + key);
        }
        int before = f.calls.get();
        for (String key : List.of("q", "role", "pageSize", "source", "password", "baseUrl")) {
            var query = new LinkedHashMap<>(PAGE);
            query.put(key, "private-response");
            rejects(400, () -> f.client().users(query));
            rejects(400, () -> f.client().departments(Map.of(key, "private-response")));
        }
        for (Object invalid : List.of(0, -1, 1.0, "1", true, Long.MAX_VALUE)) rejects(400, () -> f.client().users(Map.of("page", invalid, "size", 100)));
        for (Object invalid : List.of(0, 101, 1.0, "1", true)) rejects(400, () -> f.client().users(Map.of("page", 1, "size", invalid)));
        rejects(400, () -> f.client().users(Map.of("size", 100)));
        rejects(400, () -> f.client().users(Map.of("page", 1)));
        rejects(400, () -> f.client().users(Map.of("page", 1, "size", 100, "departmentIds", List.of("d"))));
        rejects(400, () -> f.client().departments(Map.of("page", 1)));
        rejects(400, () -> f.client().departments(Map.of("level", 1.0)));
        check(before == f.calls.get(), "非法查询在 HTTP 前拒绝");

        for (String response : List.of("", "null", "[]", "\"private-response\"", "{", "{}",
                "{\"success\":false,\"code\":200,\"data\":[],\"total\":0,\"msg\":\"private-response\"}",
                "{\"success\":true,\"code\":500,\"data\":[],\"total\":0}",
                "{\"success\":\"true\",\"code\":200,\"data\":[],\"total\":0}",
                "{\"success\":true,\"code\":\"200\",\"data\":[],\"total\":0}",
                "{\"success\":true,\"code\":200.0,\"data\":[],\"total\":0}",
                "{\"success\":true,\"code\":200,\"data\":{},\"total\":0}",
                "{\"success\":true,\"code\":200,\"data\":[null],\"total\":1}",
                "{\"success\":true,\"code\":200,\"data\":[\"private-response\"],\"total\":1}")) {
            f.response = response;
            rejects(502, () -> f.client().users(PAGE));
        }
        for (String total : List.of("-1", "1.0", "1e0", "\"1\"", "true", "null", "9223372036854775808")) {
            f.response = "{\"success\":true,\"code\":200,\"data\":[],\"total\":" + total + "}";
            rejects(502, () -> f.client().users(PAGE));
        }
        f.response = "{\"success\":true,\"code\":200,\"data\":[{}],\"total\":0}";
        rejects(502, () -> f.client().users(PAGE));
        for (String response : List.of("", "null", "[null]", "[17]", "{}", "{\"success\":false,\"code\":200,\"data\":[]}", "{\"success\":true,\"code\":200,\"data\":{}}")) {
            f.response = response;
            rejects(502, () -> f.client().departments(Map.of()));
        }
        f.response = "private-response " + TOKEN;
        for (int status : List.of(302, 400, 401, 403, 404, 429, 500, 502)) {
            f.status = status;
            rejects(502, () -> f.client().users(PAGE));
        }
        f.status = 503;
        rejects(503, () -> f.client().users(PAGE));
        f.status = 504;
        rejects(504, () -> f.client().users(PAGE));
        f.status = 200;
        f.failure = new WebClientRequestException(new java.net.ConnectException(TOKEN), HttpMethod.POST, URI.create(BASE), new HttpHeaders());
        rejects(503, () -> f.client().users(PAGE));
        f.failure = new TimeoutException(TOKEN);
        rejects(504, () -> f.client().users(PAGE));
        f.failure = new ApiException(409, "SAFE_FIXTURE", "安全错误");
        check("SAFE_FIXTURE".equals(rejects(409, () -> f.client().users(PAGE)).code()), "保留安全 ApiException");
        f.failure = null;
        before = f.calls.get();
        rejects(424, () -> f.configured("", "DB:probe.userhub", "bearer").users(PAGE));
        rejects(424, () -> f.configured("file:///private-response", "DB:probe.userhub", "none").users(PAGE));
        rejects(424, () -> f.configured("https://name:private-response@userhub.invalid", "DB:probe.userhub", "none").users(PAGE));
        rejects(424, () -> f.configured(BASE, "", "bearer").users(PAGE));
        rejects(424, () -> f.configured(BASE, "DB:probe.userhub", "basic").users(PAGE));
        f.secrets.token = "";
        rejects(424, () -> f.client().users(PAGE));
        f.secrets.token = TOKEN + "\r\nInjected: value";
        rejects(424, () -> f.client().users(PAGE));
        f.secrets.failure = new ApiException(503, "SECRET_ENCRYPTION_NOT_CONFIGURED", "主密钥未配置");
        check("SECRET_ENCRYPTION_NOT_CONFIGURED".equals(rejects(503, () -> f.client().users(PAGE)).code()), "保留凭证配置的安全错误");
        check(before == f.calls.get(), "缺配置与凭证错误不访问上游");
        System.out.println("USERHUB_CLIENT_PASSED checks=" + checks + " database=NOT_CONNECTED upstream=IN_MEMORY business_server=NOT_STARTED");
    }
}
