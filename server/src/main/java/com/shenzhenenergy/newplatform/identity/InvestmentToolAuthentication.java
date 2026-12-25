package com.shenzhenenergy.newplatform.identity;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.CredentialCipher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;

import java.time.Instant;

/**
 * 为已授权的投资工具出站调用签发和验证短时用户凭证。
 */
@RestController
public class InvestmentToolAuthentication {
    static final String VERIFY_PATH = "/api/auth/investment-tools/verify";
    private static final Logger log = LoggerFactory.getLogger(InvestmentToolAuthentication.class);
    private static final String PREFIX = "npit.";
    private static final String PURPOSE = "investment-tool-bearer:";
    private static final long VALID_SECONDS = 60;
    private final CredentialCipher cipher;

    public InvestmentToolAuthentication(@Value("${platform.credentials.encryption-key:}") String key) {
        this.cipher = new CredentialCipher(key);
    }

    private static ApiException invalidBearer() {
        return new ApiException(401, "INVESTMENT_TOOL_BEARER_INVALID", "投资工具凭证无效或已过期");
    }

    /**
     * 只由服务端已授权的 HTTP 执行链传入当前用户和固定工具名。
     */
    public String issue(String toolName, String userName) {
        var payload = (Instant.now().getEpochSecond() + VALID_SECONDS) + "\n" + userName;
        // 用工具名作为加密关联数据，凭证只可用于签发时的工具。
        var sealed = cipher.encrypt(PURPOSE + toolName, payload);
        return PREFIX + sealed.substring(3).replace('+', '-').replace('/', '_').replace("=", "");
    }

    /**
     * 网关持本次出站凭证核验用户，响应不包含平台登录态。
     */
    @PostMapping(VERIFY_PATH)
    public VerifiedUser verify(@RequestBody Verification request, ServerWebExchange exchange) {
        var traceId = exchange.getRequest().getHeaders().getFirst("X-Trace-Id");
        var requestId = exchange.getRequest().getHeaders().getFirst("X-Request-Id");
        var toolName = request.toolName();
        try {
            var headers = exchange.getRequest().getHeaders().getOrEmpty(HttpHeaders.AUTHORIZATION);
            if (headers.size() != 1 || !headers.getFirst().startsWith("Bearer " + PREFIX)
                    || headers.getFirst().length() > 1024 || toolName == null || !toolName.matches("[a-z_]{1,80}")) {
                throw invalidBearer();
            }
            var sealed = headers.getFirst().substring(7 + PREFIX.length()).replace('-', '+').replace('_', '/');
            String payload;
            try {
                payload = cipher.decrypt(PURPOSE + toolName, "v1:" + sealed);
            } catch (ApiException failure) {
                if (failure.status() == 503) throw failure;
                throw invalidBearer();
            }
            int separator = payload.indexOf('\n');
            if (Long.parseLong(payload.substring(0, separator)) <= Instant.now().getEpochSecond()) {
                throw invalidBearer();
            }
            log.info("investment_tool_bearer_verified toolName={} traceId={} requestId={}", toolName, traceId, requestId);
            return new VerifiedUser(payload.substring(separator + 1));
        } catch (ApiException failure) {
            log.warn("investment_tool_bearer_rejected code={} traceId={} requestId={}", failure.code(), traceId, requestId);
            throw failure;
        }
    }

    public record Verification(String toolName) {
    }

    public record VerifiedUser(String userName) {
    }
}
