package com.shenzhenenergy.newplatform.capabilities;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.http.HttpRequest;
import java.util.List;
import java.util.Map;

/**
 * 附件专用文件连接；资源和执行快照只保存非秘密协议字段。
 */
@Component
public class AttachmentModelConnections {
    public static final String EMBEDDING_ID = "system-attachment-embedding";
    public static final String VISION_ID = "system-attachment-vision";
    private final Connection embedding;
    private final Connection vision;

    public AttachmentModelConnections(
            @Value("${platform.knowledge.attachment-automation.embedding.url:}") String embeddingUrl,
            @Value("${platform.knowledge.attachment-automation.embedding.model:}") String embeddingModel,
            @Value("${platform.knowledge.attachment-automation.embedding.api-key:}") String embeddingApiKey,
            @Value("${platform.knowledge.attachment-automation.vision.url:}") String visionUrl,
            @Value("${platform.knowledge.attachment-automation.vision.model:}") String visionModel,
            @Value("${platform.knowledge.attachment-automation.vision.api-key:}") String visionApiKey,
            @Value("${platform.knowledge.attachment-automation.vision.max-output-tokens:16384}") int maxOutputTokens) {
        embedding = connection(embeddingUrl, embeddingModel, embeddingApiKey, "EMBEDDING", "/embeddings", 0);
        vision = connection(visionUrl, visionModel, visionApiKey, "VISION", "/chat/completions", maxOutputTokens);
    }

    static boolean fixed(String id) {
        return EMBEDDING_ID.equals(id) || VISION_ID.equals(id);
    }

    private static Connection connection(String rawUrl, String rawModel, String rawKey, String capability,
                                         String endpointPath, int maxOutputTokens) {
        String url = rawUrl == null ? "" : rawUrl.trim();
        String model = rawModel == null ? "" : rawModel.trim();
        String key = rawKey == null || rawKey.isBlank() ? "" : rawKey;
        if (url.isEmpty() && model.isEmpty() && key.isEmpty()) return null;
        return new Connection(capability, url, model, endpointPath, key, maxOutputTokens);
    }

    private static RuntimeException changed() {
        return CapabilitySupport.error(409, "ATTACHMENT_MODEL_CONFIG_CHANGED", "附件模型连接与发布快照不一致，请重新建立本次附件执行");
    }

    /**
     * 默认输出上限本身不启用连接；任一地址、模型或密钥字段启用成组校验。
     */
    public boolean configured(String id) {
        return EMBEDDING_ID.equals(id) ? embedding != null : VISION_ID.equals(id) && vision != null;
    }

    /**
     * 可持久化为真实 MODEL 的非秘密配置，不含 API Key 或凭证引用。
     */
    public Map<String, Object> resourceConfig(String id) {
        return required(id).config;
    }

    /**
     * 文件连接变更后需由资源入口生成新发布版本，不偷换旧执行快照。
     */
    void requireBoundConfig(String id, Map<String, Object> config) {
        Connection connection = required(id);
        for (String field : List.of("baseUrl", "model", "capabilities"))
            if (!connection.config.get(field).equals(config.get(field))) throw changed();
        if (VISION_ID.equals(id) && (!(config.get("maxTokens") instanceof Number count)
                || count.longValue() != ((Number) connection.config.get("maxTokens")).longValue())) throw changed();
    }

    /**
     * 只在固定模型及对应已校验端点上加入文件凭证，不接受资源配置传入明文 key。
     */
    HttpRequest.Builder authorize(String id, String capability, String url, HttpRequest.Builder request) {
        if (!fixed(id)) return request;
        Connection connection = required(id);
        if (!connection.capability.equals(capability) || !connection.endpoint.equals(url)) throw changed();
        if (!connection.apiKey.isEmpty()) request.setHeader("Authorization", "Bearer " + connection.apiKey);
        return request;
    }

    String safeText(String id, String text) {
        if (!fixed(id)) return text;
        String key = required(id).apiKey;
        return key.isEmpty() ? text : text.replace(key, "[REDACTED_SECRET]");
    }

    StreamRedactor streamRedactor(String id) {
        return new StreamRedactor(required(id).apiKey);
    }

    private Connection required(String id) {
        Connection connection = EMBEDDING_ID.equals(id) ? embedding : VISION_ID.equals(id) ? vision : null;
        if (connection == null) throw CapabilitySupport.error(503,
                "ATTACHMENT_" + (VISION_ID.equals(id) ? "VISION" : "EMBEDDING") + "_CONFIG_MISSING",
                "请配置 platform.knowledge.attachment-automation." + (VISION_ID.equals(id) ? "vision" : "embedding") + ".{url,model,api-key}");
        connection.validate();
        return connection;
    }

    /**
     * 只保留可能跨帧构成密钥的后缀，安全正文立即输出；每次订阅独占状态。
     */
    static final class StreamRedactor {
        private final String key;
        private final StringBuilder pending = new StringBuilder();

        StreamRedactor(String key) {
            this.key = key;
        }

        String append(String text) {
            if (key.isEmpty()) return text;
            pending.append(text);
            StringBuilder output = new StringBuilder();
            int match;
            while ((match = pending.indexOf(key)) >= 0) {
                output.append(pending, 0, match).append("[REDACTED_SECRET]");
                pending.delete(0, match + key.length());
            }
            int retained = Math.min(key.length() - 1, pending.length());
            while (retained > 0 && !pending.substring(pending.length() - retained).equals(key.substring(0, retained)))
                retained--;
            int safeLength = pending.length() - retained;
            output.append(pending, 0, safeLength);
            pending.delete(0, safeLength);
            return output.toString();
        }

        String finish() {
            String tail = pending.toString();
            pending.setLength(0);
            return tail;
        }
    }

    // 不使用 record，避免其默认 toString 输出文件凭证。
    private static final class Connection {
        final String capability;
        final String url;
        final String model;
        final String endpointPath;
        final String apiKey;
        final int maxOutputTokens;
        String endpoint;
        volatile Map<String, Object> config;

        Connection(String capability, String url, String model, String endpointPath, String apiKey, int maxOutputTokens) {
            this.capability = capability;
            this.url = url;
            this.model = model;
            this.endpointPath = endpointPath;
            this.apiKey = apiKey;
            this.maxOutputTokens = maxOutputTokens;
        }

        void validate() {
            if (config != null) return;
            String property = "platform.knowledge.attachment-automation." + ("VISION".equals(capability) ? "vision" : "embedding");
            if (url.isEmpty() || model.isEmpty())
                throw CapabilitySupport.error(422, "ATTACHMENT_" + capability + "_CONFIG_INVALID", property + " 的 url 与 model 须成组填写，api-key 可为空");
            java.net.URI uri;
            try {
                uri = CapabilitySupport.httpUri(url);
            } catch (com.shenzhenenergy.newplatform.core.ApiException invalid) {
                throw CapabilitySupport.error(422, "ATTACHMENT_" + capability + "_CONFIG_INVALID", property + ".url 须为不含凭证或片段的 HTTP(S) 地址");
            }
            if (uri.getRawQuery() != null || apiKey.chars().anyMatch(ch -> ch < 32 || ch == 127))
                throw CapabilitySupport.error(422, "ATTACHMENT_" + capability + "_CONFIG_INVALID", property + " 的 URL 不允许查询参数，密钥不允许控制字符");
            String base = url.replaceAll("/+$", "");
            String path = uri.getRawPath().replaceAll("/+$", "");
            if (path.endsWith(endpointPath)) base = base.substring(0, base.length() - endpointPath.length());
            else if (path.endsWith("/embeddings") || path.endsWith("/chat/completions"))
                throw CapabilitySupport.error(422, "ATTACHMENT_" + capability + "_CONFIG_INVALID", property + " 的完整端点与能力不匹配");
            if ("VISION".equals(capability) && maxOutputTokens < 1)
                throw CapabilitySupport.error(422, "ATTACHMENT_" + capability + "_CONFIG_INVALID", property + ".max-output-tokens 须为正数");
            endpoint = base + endpointPath;
            config = "VISION".equals(capability)
                    ? Map.of("baseUrl", base, "model", model, "capabilities", List.of(capability), "maxTokens", maxOutputTokens)
                    : Map.of("baseUrl", base, "model", model, "capabilities", List.of(capability));
        }
    }
}
