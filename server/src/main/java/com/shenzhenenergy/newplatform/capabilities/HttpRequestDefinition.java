package com.shenzhenenergy.newplatform.capabilities;

import com.fasterxml.jackson.core.JsonPointer;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.Values;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** HTTP 能力的发布契约及声明式请求映射。 */
public final class HttpRequestDefinition {
    private static final Set<String> METHODS = Set.of("GET", "POST", "HEAD", "OPTIONS");
    private static final Set<String> LOCATIONS = Set.of("path", "query", "header", "body");
    private static final Set<String> SYSTEM_HEADERS = Set.of("host", "connection", "content-length",
            "content-type", "transfer-encoding", "upgrade", "expect", "trailer", "te", "cookie",
            "forwarded", "x-user-id", "x-tenant-id", "x-run-id", "x-trace-id", "x-request-id");
    private static final Set<String> AUTH_HEADERS = Set.of("authorization", "proxy-authorization", "ak",
            "timestamp", "signature", "api-key", "x-api-key", "x-internal-token");
    private static final Pattern HEADER_NAME = Pattern.compile("[!#$%&'*+.^_\u0060|~0-9A-Za-z-]+");
    private static final Pattern PATH_PARAM = Pattern.compile("\\{([A-Za-z0-9_]+)}");
    static final Map<String, Object> EMPTY_SCHEMA = Map.of("type", "object", "properties", Map.of());

    private HttpRequestDefinition() {}

    /** 草稿允许缺少 URL，凭证始终使用专用的独立存储入口。 */
    public static void validateDraft(Map<String, Object> config) {
        if (config.containsKey("readOnly") && !Boolean.TRUE.equals(config.get("readOnly"))) {
            throw invalid("HTTP 请求能力须明确为只读查询");
        }
        headers(Values.object(config, "headers"), false);
        Object timeout = config.get("timeoutSeconds");
        if (timeout != null && (!(timeout instanceof Number number) || number.doubleValue() != number.intValue()
                || number.intValue() < 1 || number.intValue() > 60)) {
            throw invalid("HTTP 请求超时须为 1 至 60 秒的整数");
        }
        Values.object(config, "parameterMapping").forEach((key, value) -> {
            if (value instanceof Map<?, ?> rule && "header".equals(rule.get("in"))) {
                Object name = rule.get("name");
                validateHeaderName(name == null ? key : String.valueOf(name), false);
            }
        });
        if (!Values.text(config, "url").isBlank()) templateUri(Values.text(config, "url"));
    }

    /** 发布和试跑共用定义校验。 */
    public static void validate(Map<String, Object> config) {
        validateDraft(config);
        if (!Boolean.TRUE.equals(config.get("readOnly"))) throw invalid("须确认 HTTP 请求为只读查询");
        String method = method(config);
        if (!METHODS.contains(method)) throw invalid("请选择 GET、POST、HEAD 或 OPTIONS");
        String encoding = encoding(config);
        if (!Set.of("NONE", "JSON", "FORM").contains(encoding) || (!"POST".equals(method) && !"NONE".equals(encoding))) {
            throw invalid("仅 POST 查询支持 JSON 或表单请求体");
        }
        String auth = authMode(config);
        if (!Set.of("NONE", "HEADERS", "GIMS").contains(auth)) {
            throw invalid("请选择有效鉴权方式");
        }
        String responseType = responseType(config);
        if (!Set.of("JSON", "TEXT", "EMPTY").contains(responseType) ||
                ("HEAD".equals(method) && !"EMPTY".equals(responseType))) {
            throw invalid("请选择有效响应类型，HEAD 使用空响应");
        }

        String template = Values.text(config, "url");
        templateUri(template);
        Map<String, Object> properties = Values.object(inputSchema(config), "properties");
        Map<String, Object> mappings = Values.object(config, "parameterMapping");
        Set<String> mappedPaths = new HashSet<>();
        Set<String> targets = new HashSet<>();
        for (var entry : mappings.entrySet()) {
            if (!properties.containsKey(entry.getKey()) || !(entry.getValue() instanceof Map<?, ?>)) {
                throw invalid("请求映射只能引用已声明参数");
            }
            var rule = Values.object(mappings, entry.getKey());
            String location = Values.text(rule, "in");
            String name = Values.text(rule, "name", entry.getKey());
            if (!LOCATIONS.contains(location) || name.isBlank()) throw invalid("请求参数映射位置或名称无效");
            if ("header".equals(location)) validateHeaderName(name, false);
            if ("path".equals(location)) mappedPaths.add(name);
            if ("body".equals(location) && "NONE".equals(encoding)) throw invalid("当前请求方式没有请求体");
            String target = "header".equals(location) ? name.toLowerCase(Locale.ROOT) : name;
            if (!targets.add(location + ":" + target)) throw invalid("请求映射目标重复");
        }
        if (!matches(template).equals(mappedPaths)) throw invalid("地址占位符须与 Path 参数映射一一对应");
        Map<String, Object> body = Values.object(config, "body");
        if (!body.isEmpty() && "NONE".equals(encoding)) throw invalid("当前请求方式没有请求体");
        if ("FORM".equals(encoding)) body.values().forEach(HttpRequestDefinition::validatePairs);

        Object statuses = config.get("successStatusCodes");
        if (statuses != null && (!(statuses instanceof List<?> codes) || codes.stream().anyMatch(value ->
                !(value instanceof Number number) || number.doubleValue() != number.intValue()
                        || number.intValue() < 100 || number.intValue() > 599))) {
            throw invalid("成功状态码必须为 100 至 599 的整数数组");
        }
        var condition = Values.object(config, "successCondition");
        var outputMapping = Values.object(config, "outputMapping");
        if ((!condition.isEmpty() || !outputMapping.isEmpty()) && !"JSON".equals(responseType)) {
            throw invalid("业务成功条件和结果字段映射需要 JSON 响应");
        }
        if (!condition.isEmpty()) {
            pointer(condition.get("pointer"));
            if (!condition.containsKey("equals")) throw invalid("业务成功条件须配置比较值");
        }
        outputMapping.values().forEach(HttpRequestDefinition::pointer);
        CapabilityService.validateOutputSchema(config);
    }

    static Map<String, Object> inputSchema(Map<String, Object> config) {
        return ToolInputSchema.configured(config, EMPTY_SCHEMA);
    }

    static String method(Map<String, Object> config) {
        return Values.text(config, "method", "GET");
    }

    static String authMode(Map<String, Object> config) {
        return Values.text(config, "authMode", "NONE");
    }

    public static void requireSigningAuthority(com.shenzhenenergy.newplatform.identity.Actor actor, Map<String, Object> config) {
        if ("GIMS".equals(authMode(config)) && !actor.admin()) {
            throw new ApiException(403, "HTTP_GIMS_ADMIN_REQUIRED", "GIMS 服务端签名由平台管理员使用");
        }
    }

    static String responseType(Map<String, Object> config) {
        return Values.text(config, "responseType", "HEAD".equals(method(config)) ? "EMPTY" : "JSON");
    }

    private static String encoding(Map<String, Object> config) {
        return Values.text(config, "bodyEncoding", "POST".equals(method(config)) ? "JSON" : "NONE");
    }

    static URI templateUri(String template) {
        URI target = CapabilitySupport.httpUri(PATH_PARAM.matcher(template).replaceAll("parameter"));
        int scheme = template.indexOf("://");
        int path = template.indexOf('/', scheme + 3);
        if (target.getRawQuery() != null || template.substring(0, path < 0 ? template.length() : path).contains("{")) {
            throw invalid("服务地址只支持路径变量，查询参数请在请求映射配置");
        }
        return target;
    }

    static String origin(URI uri) {
        int port = uri.getPort();
        boolean defaultPort = port == -1 || ("https".equals(uri.getScheme()) ? port == 443 : port == 80);
        return uri.getScheme() + "://" + uri.getHost().toLowerCase(Locale.ROOT) + (defaultPort ? "" : ":" + port);
    }

    static JsonPointer pointer(Object value) {
        if (!(value instanceof String path) || !path.startsWith("/") || Pattern.compile("~(?![01])").matcher(path).find()) {
            throw invalid("响应映射须使用 JSON Pointer");
        }
        return JsonPointer.compile(path);
    }

    static Map<String, String> headers(Map<String, Object> values, boolean confidential) {
        Map<String, String> headers = new LinkedHashMap<>();
        values.forEach((name, value) -> {
            validateHeaderName(name, confidential);
            if (headers.putIfAbsent(name.toLowerCase(Locale.ROOT), headerValue(value)) != null) {
                throw invalid("请求头名称重复");
            }
        });
        return headers;
    }

    private static void validateHeaderName(String name, boolean confidential) {
        String key = name.toLowerCase(Locale.ROOT);
        if (!HEADER_NAME.matcher(name).matches() || SYSTEM_HEADERS.contains(key) || key.startsWith("x-forwarded-")
                || key.equals("proxy-authorization") || (!confidential &&
                (AUTH_HEADERS.contains(key) || key.contains("token") || key.contains("secret") || key.contains("api-key")))) {
            throw invalid("请求头受平台保留，鉴权信息请在凭证配置中维护");
        }
    }

    private static String headerValue(Object value) {
        if (!(value instanceof String text) || text.length() > 16384 || text.chars().anyMatch(c -> c < 32 || c == 127)) {
            throw invalid("请求头值须为有效文本");
        }
        return text;
    }

    record Request(URI uri, String method, Map<String, String> headers, String contentType, String body, int timeout) {}

    static Request prepare(Map<String, Object> config, Map<String, Object> input) {
        var schema = Values.object(config, "inputSchema");
        var arguments = ToolInputSchema.arguments(schema, input);
        if (!Values.object(schema, "properties").keySet().containsAll(arguments.keySet())) {
            throw invalid("请求含未声明的参数");
        }
        String url = Values.text(config, "url");
        String encoding = encoding(config);
        var headers = headers(Values.object(config, "headers"), false);
        var body = Values.object(config, "body");
        var mappings = Values.object(config, "parameterMapping");
        List<String> query = new ArrayList<>();
        for (var argument : arguments.entrySet()) {
            var mapping = Values.object(mappings, argument.getKey());
            String name = Values.text(mapping, "name", argument.getKey());
            Object value = argument.getValue();
            switch (Values.text(mapping, "in", "NONE".equals(encoding) ? "query" : "body")) {
                case "path" -> {
                    String segment = String.valueOf(value);
                    if (!(value instanceof String || value instanceof Number || value instanceof Boolean)
                            || Set.of("", ".", "..").contains(segment) || segment.contains("/")
                            || segment.contains("\\") || segment.contains("%")) {
                        throw invalid("路径参数须为单个有效路径段");
                    }
                    url = url.replace("{" + name + "}", encode(segment));
                }
                case "query" -> pairs(query, name, value, false);
                case "header" -> headers.put(name.toLowerCase(Locale.ROOT), headerValue(value));
                case "body" -> body.put(name, value);
                default -> throw invalid("请求参数映射位置无效");
            }
        }
        if (url.contains("{") || url.contains("}")) throw invalid("请求缺少路径参数");
        URI uri = CapabilitySupport.httpUri(query.isEmpty() ? url : url + "?" + String.join("&", query));
        String contentType = "";
        String payload = "";
        if ("JSON".equals(encoding)) {
            contentType = "application/json";
            payload = CapabilitySupport.json(body);
        } else if ("FORM".equals(encoding)) {
            contentType = "application/x-www-form-urlencoded";
            List<String> form = new ArrayList<>();
            body.forEach((name, value) -> pairs(form, name, value, true));
            payload = String.join("&", form);
        }
        return new Request(uri, method(config), headers, contentType, payload,
                (int) Values.number(config, "timeoutSeconds", 30));
    }

    private static Set<String> matches(String template) {
        var result = new HashSet<String>();
        PATH_PARAM.matcher(template).results().forEach(match -> result.add(match.group(1)));
        return result;
    }

    private static void validatePairs(Object value) {
        if (value instanceof List<?> list) {
            for (Object element : list) if (element instanceof Map<?, ?> || element instanceof List<?>) {
                throw invalid("查询参数和表单数组只支持标量元素");
            }
        } else if (value instanceof Map<?, ?>) throw invalid("查询参数和表单只支持标量或标量数组");
    }

    private static void pairs(List<String> destination, String name, Object value, boolean form) {
        validatePairs(value);
        List<?> values = value instanceof List<?> list ? list : java.util.Collections.singletonList(value);
        for (Object element : values) {
            String text = element == null ? "" : String.valueOf(element);
            destination.add(form ? URLEncoder.encode(name, StandardCharsets.UTF_8) + "="
                    + URLEncoder.encode(text, StandardCharsets.UTF_8) : encode(name) + "=" + encode(text));
        }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static ApiException invalid(String message) {
        return new ApiException(422, "VALIDATION_FAILED", message);
    }
}
