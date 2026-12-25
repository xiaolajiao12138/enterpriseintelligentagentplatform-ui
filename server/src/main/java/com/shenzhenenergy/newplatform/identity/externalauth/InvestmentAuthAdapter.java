package com.shenzhenenergy.newplatform.identity.externalauth;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.identity.IdentityService;
import com.shenzhenenergy.newplatform.integration.gims.AgentExternalApiClient;
import com.shenzhenenergy.newplatform.persistence.externalauth.AuthConnectorRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * 投资管理系统的实时 Cookie 查人与标准票据校验适配。
 */
@Component
public class InvestmentAuthAdapter implements BusinessAuthAdapter {
    private static final Logger log = LoggerFactory.getLogger(InvestmentAuthAdapter.class);
    private static final String COOKIE_VERIFY_PATH = "/rest/getTokenCode";
    private final ExternalAuthClient client;
    private final AgentExternalApiClient gims;

    public InvestmentAuthAdapter(ExternalAuthClient client, AgentExternalApiClient gims) {
        this.client = client;
        this.gims = gims;
    }

    public String businessCode() {
        return "investment";
    }

    /**
     * 投资连接器的查人接口对应实时会话，其他校验地址沿用标准的一次性票据。
     */
    static boolean usesCookieSession(AuthConnectorRow connector) {
        return "investment".equals(connector.code) && URI.create(connector.verifyUrl).getPath().endsWith(COOKIE_VERIFY_PATH);
    }

    private static ExternalAuthResult parseCookieResponse(Map<String, Object> response) {
        if (!(response.get("code") instanceof Number code)) {
            throw ExternalAuthResult.invalid();
        }
        if (code.intValue() != 200) {
            throw new ApiException(401, "AUTH_TICKET_INVALID", "投资登录会话无效，请重新登录投资系统");
        }
        var data = ExternalAuthResult.map(response.get("data"));
        var subject = verifiedFields(data.get("subject"));
        // 投资接口的 ID 为空，按投资系统约定以唯一登录名建立稳定的外部身份映射。
        subject.put("id", subject.get("loginName"));

        List<Map<String, Object>> organizationPaths = new ArrayList<>();
        if (data.get("organizationPaths") instanceof List<?> paths) {
            for (Object value : paths) {
                var path = ExternalAuthResult.map(value);
                if (!(path.get("path") instanceof List<?> nodes) || nodes.isEmpty()) {
                    throw ExternalAuthResult.organizationInvalid();
                }
                // 上游从当前组织返回到根组织，平台按根到当前组织处理。第一个组织路径作为主组织。
                var chain = nodes.reversed().stream().map(InvestmentAuthAdapter::verifiedFields).toList();
                var normalized = new LinkedHashMap<String, Object>();
                normalized.put("primary", organizationPaths.isEmpty());
                normalized.put("currentOrgId", chain.getLast().get("id"));
                normalized.put("path", chain);
                organizationPaths.add(normalized);
            }
        }
        return ExternalAuthResult.parseVerifiedSession(subject, organizationPaths);
    }

    /**
     * 成功查人响应省略状态标记，若响应显式返回状态则交统一校验。
     */
    private static Map<String, Object> verifiedFields(Object value) {
        var fields = new LinkedHashMap<String, Object>();
        ExternalAuthResult.map(value).forEach((key, field) -> fields.put(String.valueOf(key), field));
        if (!fields.containsKey("enabled")) {
            fields.put("enabled", true);
        }
        return fields;
    }

    public ExternalAuthResult verify(AuthConnectorRow connector, AuthAttempt attempt, String ticket) {
        if (usesCookieSession(connector)) {
            return verifyCookie(connector, attempt, ticket);
        }
        var request = client.request(connector, attempt, HttpMethod.POST);
        gims.authenticateTicketRequest(URI.create(connector.verifyUrl), request);
        var json = request.contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("schemaVersion", "1", "ticket", ticket,
                "audience", "agent-platform", "entryCode", attempt.entryCode(), "requestId", attempt.requestId(), "requestedAt", Instant.now().toString()));
        return ExternalAuthResult.parse(client.exchange(connector, json));
    }

    private ExternalAuthResult verifyCookie(AuthConnectorRow connector, AuthAttempt attempt, String cookieHeader) {
        // 同源请求可能同时携带平台会话，发给投资查人前去掉 NP_SESSION。
        String cookies = Arrays.stream(cookieHeader.split(";"))
                .map(String::strip)
                .filter(cookie -> !cookie.isEmpty() && !cookie.startsWith(IdentityService.COOKIE + "="))
                .collect(Collectors.joining("; "));
        if (cookies.isEmpty()) {
            throw new ApiException(401, "AUTH_TICKET_INVALID", "缺少投资登录 Cookie，请先登录投资系统");
        }

        long start = System.nanoTime();
        URI target = URI.create(connector.verifyUrl);
        try {
            var request = client.request(connector, attempt, HttpMethod.GET).header(HttpHeaders.COOKIE, cookies);
            // Cookie 确认当前用户，GIMS 签名校验调用方。
            gims.authenticateTicketRequest(target, request);
            ExternalAuthResult verified = parseCookieResponse(client.exchangeInvestmentCookie(connector, attempt, request));
            log.info("投资 Cookie 校验成功 method=GET host={} path={} connectorId={} requestId={} durationMs={}",
                    target.getHost(), target.getPath(), connector.id, attempt.requestId(),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
            return verified;
        } catch (ApiException error) {
            log.warn("投资 Cookie 校验失败 method=GET host={} path={} connectorId={} requestId={} durationMs={} code={}",
                    target.getHost(), target.getPath(), connector.id, attempt.requestId(),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start), error.code());
            throw error;
        }
    }
}
