package com.shenzhenenergy.newplatform.capabilities;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.CredentialCipher;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.persistence.storage.ContentData;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/** 按资源、目标源和路径模板绑定的独立加密请求头。 */
@Component
final class HttpRequestCredentials {
    private final ContentData data;
    private final CredentialCipher cipher;

    HttpRequestCredentials(ContentData data, @Value("${platform.credentials.encryption-key:}") String key) {
        this.data = data;
        this.cipher = new CredentialCipher(key);
    }

    void save(String resourceId, Map<String, Object> config, Map<String, Object> headers) {
        var secure = HttpRequestDefinition.headers(headers, true);
        if (secure.isEmpty() || secure.size() > 16 || secure.values().stream().anyMatch(String::isBlank)) {
            throw new ApiException(422, "VALIDATION_FAILED", "请填写 1 至 16 个非空凭证请求头");
        }
        String name = credentialName(resourceId, config);
        data.saveCredential(name, cipher.encrypt("HTTP_REQUEST:" + name, CapabilitySupport.json(secure)));
    }

    Map<String, String> resolve(String resourceId, Map<String, Object> config) {
        if (!"HEADERS".equals(HttpRequestDefinition.authMode(config))) return Map.of();
        String name = credentialName(resourceId, config);
        String stored = data.findCredential(name).orElseThrow(() ->
                new ApiException(424, "HTTP_CREDENTIALS_MISSING", "当前地址未配置 HTTP 请求凭证"));
        try {
            return CapabilitySupport.JSON.readValue(cipher.decrypt("HTTP_REQUEST:" + name, stored),
                    new TypeReference<Map<String, String>>() {});
        } catch (JsonProcessingException error) {
            throw new ApiException(500, "HTTP_CREDENTIALS_INVALID", "HTTP 请求凭证格式无效");
        }
    }

    private static String credentialName(String resourceId, Map<String, Object> config) {
        String template = Values.text(config, "url");
        var uri = HttpRequestDefinition.templateUri(template);
        int pathStart = template.indexOf('/', template.indexOf("://") + 3);
        String path = pathStart < 0 ? "/" : template.substring(pathStart);
        String binding = resourceId + "\n" + HttpRequestDefinition.origin(uri) + "\n" + path;
        return "http-request-" + CapabilitySupport.hash(binding.getBytes(StandardCharsets.UTF_8));
    }
}
