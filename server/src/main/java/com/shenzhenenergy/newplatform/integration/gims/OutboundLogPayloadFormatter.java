package com.shenzhenenergy.newplatform.integration.gims;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 出站日志载荷格式化器，完整序列化业务内容并递归脱敏凭据字段。
 */
public final class OutboundLogPayloadFormatter {

    private static final String REDACTED = "[REDACTED]";
    private static final Set<String> SENSITIVE_KEYS = Set.of(
            "authorization", "proxyauthorization", "cookie", "setcookie",
            "token", "accesstoken", "refreshtoken", "apikey",
            "password", "passwd", "secret", "clientsecret",
            "accesskey", "secretkey", "privatekey", "auth", "authentication",
            "credential", "credentials", "sk", "signature", "sign"
    );
    /**
     * 非 JSON 或中断正文沿用同一凭证清单，字段中的下划线、连字符与 JSON 路径同样归一化。
     */
    private static final String SENSITIVE_KEY_PATTERN = SENSITIVE_KEYS.stream().sorted()
            .map(key -> String.join("[_-]?", key.split("")))
            .collect(java.util.stream.Collectors.joining("|"));
    private static final Pattern SENSITIVE_TEXT_PATTERN = Pattern.compile(
            "(?i)(?<![\\w-])(\\\"?(?:" + SENSITIVE_KEY_PATTERN + "|[\\w-]*(?:password|secret|token|api[_-]?key))"
                    + "\\\"?\\s*[:=]\\s*)(\\\"(?:[^\\\"\\\\]++|\\\\[\\s\\S]?)*+(?:\\\"|$)"
                    + "|'(?:[^'\\\\]++|\\\\[\\s\\S]?)*+(?:'|$)|[^,\\s}\\]]+)"
    );
    private static final Pattern HEADER_SECRET_PATTERN = Pattern.compile(
            "(?i)((?:authorization|proxy-authorization|cookie|set-cookie)\\\"?\\s*[:=]\\s*\\\"?)"
                    + "([^\\\"\\r\\n,;}]+)"
    );
    private static final Pattern BEARER_PATTERN = Pattern.compile(
            "(?i)(bearer\\s+)[a-z0-9._~+/-]+=*"
    );
    private static final ObjectMapper LOG_MAPPER = JsonMapper.builder()
            .findAndAddModules()
            .disable(SerializationFeature.FAIL_ON_EMPTY_BEANS)
            .build();

    private OutboundLogPayloadFormatter() {
        // 工具类不允许实例化。
    }

    /**
     * 完整序列化对象，序列化失败时保留对象文本并继续执行凭据脱敏。
     */
    public static String format(Object value) {
        if (value == null) {
            return "null";
        }
        try {
            JsonNode tree = LOG_MAPPER.valueToTree(value);
            redact(tree);
            return redactText(LOG_MAPPER.writeValueAsString(tree));
        } catch (IllegalArgumentException | JsonProcessingException error) {
            return formatText(String.valueOf(value));
        }
    }

    /**
     * 完整保留原始文本；JSON 响应按字段脱敏，非 JSON 文本按凭据键模式脱敏。
     */
    public static String formatText(String value) {
        String safe = value == null ? "" : value;
        if (safe.isBlank()) {
            return safe;
        }
        try {
            // 非法尾部也是排障依据，不能仅序列化第一个 JSON 根而丢失后续原文。
            JsonNode tree = LOG_MAPPER.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(safe);
            redact(tree);
            return redactText(LOG_MAPPER.writeValueAsString(tree));
        } catch (JsonProcessingException error) {
            return redactText(safe);
        }
    }

    private static String redactText(String value) {
        String headerRedacted = HEADER_SECRET_PATTERN.matcher(value)
                .replaceAll("$1" + REDACTED);
        String keyRedacted = SENSITIVE_TEXT_PATTERN.matcher(headerRedacted)
                .replaceAll("$1\\\"" + REDACTED + "\\\"");
        return BEARER_PATTERN.matcher(keyRedacted).replaceAll("$1" + REDACTED);
    }

    private static void redact(JsonNode node) {
        if (node instanceof ObjectNode objectNode) {
            List<String> names = new ArrayList<>();
            objectNode.fieldNames().forEachRemaining(names::add);
            for (String name : names) {
                if (isSensitive(name)) {
                    objectNode.put(name, REDACTED);
                } else {
                    redact(objectNode.get(name));
                }
            }
            return;
        }
        if (node instanceof ArrayNode arrayNode) {
            arrayNode.forEach(OutboundLogPayloadFormatter::redact);
        }
    }

    private static boolean isSensitive(String name) {
        String normalized = (name == null ? "" : name).replace("-", "").replace("_", "")
                .toLowerCase(Locale.ROOT);
        return SENSITIVE_KEYS.contains(normalized)
                || normalized.endsWith("password")
                || normalized.endsWith("secret")
                || normalized.endsWith("token")
                || normalized.endsWith("apikey");
    }
}
