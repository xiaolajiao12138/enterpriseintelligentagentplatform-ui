package com.shenzhenenergy.newplatform.knowledge;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.SecretService;
import com.shenzhenenergy.newplatform.core.Values;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 知识库默认连接与显式覆盖；部署密钥从不进入资源或索引快照。
 */
@Component
public class KnowledgeVectorSettings {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> TYPES = List.of("QDRANT", "MILVUS", "WEAVIATE", "PGVECTOR", "ELASTICSEARCH");
    private static final String CONFIG_CREDENTIAL = "CONFIG:knowledge.vector";
    private static final String CONFIG_DB_CREDENTIAL = "CONFIG:knowledge.vector:DB:";
    private final String defaultType;
    private final String defaultUrl;
    private final String defaultApiKey;
    private final String defaultCredentialRef;
    private final String defaultUsername;
    private final String defaultPassword;
    private final KnowledgeVectorCredentials credentials;

    public KnowledgeVectorSettings(
            @Value("${platform.knowledge.vector.type:QDRANT}") String type,
            @Value("${platform.knowledge.vector.url:${platform.knowledge.qdrant-url:}}") String url,
            @Value("${platform.knowledge.vector.api-key:}") String apiKey,
            @Value("${platform.knowledge.vector.credential-ref:}") String credentialRef,
            @Value("${platform.knowledge.vector.username:}") String username,
            @Value("${platform.knowledge.vector.password:}") String password,
            KnowledgeVectorCredentials credentials) {
        this.defaultType = type.strip().toUpperCase(Locale.ROOT);
        this.defaultUrl = url.strip().replaceAll("/+$", "");
        this.defaultApiKey = apiKey;
        this.defaultCredentialRef = credentialRef.strip();
        this.defaultUsername = username.strip();
        this.defaultPassword = password;
        this.credentials = credentials;
    }

    /**
     * 外部资源配置只在保存边界校验，不补写省略或null字段。
     */
    public static void validate(Map<String, Object> config) {
        String mode = field(config, "vectorMode", "DEFAULT");
        if (!List.of("DEFAULT", "CUSTOM").contains(mode)) throw invalid("向量连接模式必须为 DEFAULT 或 CUSTOM");
        String type = field(config, "vectorType", "QDRANT");
        if (!TYPES.contains(type)) throw invalid("向量库类型必须为 QDRANT、MILVUS、WEAVIATE、PGVECTOR 或 ELASTICSEARCH");
        String url = field(config, "vectorUrl", "");
        if (!url.isEmpty()) validateEndpoint(type, url);
        if ("CUSTOM".equals(mode) && url.isEmpty()) throw invalid("自定义向量连接必须填写服务地址");
        String reference = field(config, "vectorCredentialRef", "");
        if (!reference.isEmpty()) {
            if (url.isEmpty()) throw invalid("保存自定义密钥前必须填写对应向量服务地址");
            KnowledgeVectorCredentials.validateReference(reference, type, url);
        }
        if ("CUSTOM".equals(mode) && "PGVECTOR".equals(type) && reference.isEmpty())
            throw invalid("PostgreSQL 连接请先保存数据库用户名和密码");
        for (String key : List.of("vectorApiKey", "apiKey", "api_key", "secret", "token", "password"))
            if (config.get(key) != null && !String.valueOf(config.get(key)).isBlank())
                throw invalid("向量服务密钥不能直接保存在资源配置中");
    }

    /**
     * 旧代次未记录类型时继续按Qdrant解释。
     */
    public static String type(Map<String, Object> config) {
        return Values.text(config, "vectorType", "QDRANT").strip();
    }

    /**
     * 类型和地址共同标识索引后端，凭证轮换不改变索引位置。
     */
    public static boolean sameStore(Map<String, Object> left, Map<String, Object> right) {
        return type(left).equals(type(right)) && sameEndpoint(type(left),
                Values.text(left, "qdrantUrl"), Values.text(right, "qdrantUrl"));
    }

    /**
     * 快照只含后端类型、地址和引用，绝不复制文件密钥。
     */
    public static Map<String, Object> snapshot(Map<String, Object> config) {
        return Map.of("vectorType", type(config), "qdrantUrl", Values.text(config, "qdrantUrl"),
                "qdrantCredentialRef", Values.text(config, "qdrantCredentialRef"));
    }

    private static String field(Map<String, Object> config, String key, String fallback) {
        Object value = config.get(key);
        if (value == null) return fallback;
        if (!(value instanceof String text)) throw invalid(key + " 必须为字符串");
        return text.isBlank() ? fallback : text.strip();
    }

    /**
     * HTTP库使用服务地址；pgvector只接受单库连接及明确的TLS选项。
     */
    public static void validateEndpoint(String type, String url) {
        if (!TYPES.contains(type)) throw invalid("不支持的向量库类型");
        URI uri;
        try {
            uri = endpointUri(type, url);
        } catch (IllegalArgumentException e) {
            throw invalid("向量服务地址格式不合法");
        }
        if ("PGVECTOR".equals(type)) {
            if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawFragment() != null
                    || !"postgresql".equalsIgnoreCase(uri.getScheme())
                    || uri.getPort() == 0 || uri.getPort() > 65535
                    || uri.getRawPath() == null || !uri.getRawPath().matches("/[^/]+")
                    || uri.getRawQuery() != null && !uri.getRawQuery().matches("sslmode=(disable|allow|prefer|require|verify-ca|verify-full)"))
                throw invalid("PostgreSQL 地址须为 postgresql://主机:端口/数据库，可加 sslmode；请单独保存用户名和密码");
            return;
        }
        if (uri.getHost() == null || uri.getUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null || !List.of("http", "https").contains(uri.getScheme()))
            throw invalid("向量服务地址须为无内嵌凭证、查询参数或片段的 HTTP(S) 地址");
    }

    /**
     * 两种pgvector地址写法统一交给已有PostgreSQL驱动。
     */
    public static String jdbcUrl(String url) {
        URI uri = endpointUri("PGVECTOR", url);
        return "jdbc:postgresql://" + uri.getRawAuthority() + uri.getRawPath()
                + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
    }

    /**
     * 数据库账户整体进入现有加密凭证，资源配置和索引快照只保留引用。
     */
    public static PostgresCredential postgresCredential(String value) {
        Object parsed;
        try {
            parsed = JSON.readValue(value, Object.class);
        } catch (JsonProcessingException | IllegalArgumentException e) {
            throw invalid("PostgreSQL 凭证必须包含用户名和密码");
        }
        if (!(parsed instanceof Map<?, ?> fields) || fields.size() != 2
                || !(fields.get("username") instanceof String username) || username.isBlank()
                || !(fields.get("password") instanceof String password))
            throw invalid("PostgreSQL 凭证必须包含用户名和密码");
        return new PostgresCredential(username.strip(), password);
    }

    /**
     * HTTP摘要保持既有字节格式，避免已保存的专用凭证失效。
     */
    static String endpointIdentity(String type, String url) {
        URI endpoint = endpointUri(type, url);
        boolean postgres = "PGVECTOR".equals(type);
        int port = endpoint.getPort() != -1 ? endpoint.getPort()
                : postgres ? 5432 : "http".equalsIgnoreCase(endpoint.getScheme()) ? 80 : 443;
        return type + "\n" + endpoint.getScheme().toLowerCase(Locale.ROOT) + "\n"
                + endpoint.getHost().toLowerCase(Locale.ROOT) + "\n" + port + "\n"
                + endpoint.getRawPath().replaceAll("/+$", "")
                + (postgres && endpoint.getRawQuery() != null ? "\n" + endpoint.getRawQuery() : "");
    }

    private static URI endpointUri(String type, String url) {
        String endpoint = url.strip();
        if ("PGVECTOR".equals(type) && endpoint.regionMatches(true, 0, "jdbc:", 0, 5)) endpoint = endpoint.substring(5);
        return URI.create(endpoint);
    }

    private static boolean sameEndpoint(String type, String left, String right) {
        if (!"PGVECTOR".equals(type)) return QdrantGateway.sameEndpoint(left, right);
        if (left.isBlank() || right.isBlank()) return left.strip().equals(right.strip());
        return endpointIdentity(type, left).equals(endpointIdentity(type, right));
    }

    private static ApiException invalid(String message) {
        return new ApiException(400, "VALIDATION_FAILED", message);
    }

    /**
     * 已校验资源解析成运行配置，旧qdrant字段仅作为冻结索引协议的列别名。
     */
    public Map<String, Object> resolve(Map<String, Object> config) {
        Map<String, Object> resolved = new LinkedHashMap<>(config);
        if ("CUSTOM".equals(field(config, "vectorMode", "DEFAULT"))) {
            resolved.put("vectorType", field(config, "vectorType", "QDRANT"));
            resolved.put("qdrantUrl", field(config, "vectorUrl", "").replaceAll("/+$", ""));
            resolved.put("qdrantCredentialRef", field(config, "vectorCredentialRef", ""));
        } else {
            if (!TYPES.contains(defaultType))
                throw new ApiException(503, "DEPENDENCY_NOT_CONFIGURED", "平台默认向量库类型未正确配置");
            if (!defaultUrl.isEmpty()) validateEndpoint(defaultType, defaultUrl);
            if ("PGVECTOR".equals(defaultType) && defaultUsername.isEmpty() && defaultCredentialRef.isEmpty())
                throw new ApiException(503, "DEPENDENCY_NOT_CONFIGURED", "平台默认 PostgreSQL 连接未配置用户名或凭证引用");
            resolved.put("vectorType", defaultType);
            resolved.put("qdrantUrl", defaultUrl);
            resolved.put("qdrantCredentialRef", hasDefaultCredential() ? CONFIG_CREDENTIAL
                    : defaultCredentialRef.isEmpty() ? "" : "CONFIG:knowledge.vector:" + defaultCredentialRef);
        }
        return resolved;
    }

    /**
     * 文件密钥仅发送至当前默认连接；历史地址变更后不会向旧服务发送新密钥。
     */
    public String credential(Map<String, Object> frozenConfig, SecretService secrets) {
        String reference = Values.text(frozenConfig, "qdrantCredentialRef");
        if (reference.startsWith("DB:knowledge.vector.")) return credentials.resolve(frozenConfig);
        if (reference.startsWith(CONFIG_DB_CREDENTIAL))
            return secrets.resolve(reference.substring("CONFIG:knowledge.vector:".length()));
        if (!CONFIG_CREDENTIAL.equals(reference)) {
            if (reference.isBlank()) return "";
            // 旧快照没有类型，引用来自原服务端固定地址链路；新代不能以裸全局引用绕过专用入口。
            if (!frozenConfig.containsKey("vectorType")) return secrets.resolve(reference);
            throw invalid("新向量连接不能使用任意平台凭证引用，请重新保存连接密钥");
        }
        if (!defaultType.equals(type(frozenConfig))
                || !sameEndpoint(defaultType, defaultUrl, Values.text(frozenConfig, "qdrantUrl"))
                || !hasDefaultCredential())
            throw new ApiException(409, "VECTOR_CREDENTIAL_CHANGED", "该索引使用的默认连接密钥已变更，请恢复原连接配置后清理旧索引");
        if ("PGVECTOR".equals(defaultType)) {
            try {
                return JSON.writeValueAsString(Map.of("username", defaultUsername, "password", defaultPassword));
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("数据库凭证无法编码");
            }
        }
        return defaultApiKey;
    }

    private boolean hasDefaultCredential() {
        return "PGVECTOR".equals(defaultType) ? !defaultUsername.isEmpty() : !defaultApiKey.isBlank();
    }

    public record PostgresCredential(String username, String password) {
    }
}
