import java.lang.reflect.InvocationTargetException;
import java.net.URI;
import java.util.List;
import java.util.Map;

/** 检查请求定义的白盒边界，真实 HTTP 调用由隔离验收覆盖。 */
class HttpRequestDefinitionProbe {
    public static void main(String[] args) throws Exception {
        Class<?> definition = Class.forName("com.shenzhenenergy.newplatform.capabilities.HttpRequestDefinition");
        var validate = definition.getMethod("validate", Map.class);
        var prepare = definition.getDeclaredMethod("prepare", Map.class, Map.class);
        prepare.setAccessible(true);
        Map<String, Object> config = Map.of(
                "method", "POST", "url", "https://example.test/project/{id}", "readOnly", true,
                "bodyEncoding", "JSON", "inputSchema", Map.of("type", "object", "properties", Map.of(
                        "id", Map.of("type", "string"), "count", Map.of("type", "integer", "default", 0),
                        "q", Map.of("type", "array"))),
                "parameterMapping", Map.of("id", Map.of("in", "path", "name", "id"),
                        "q", Map.of("in", "query", "name", "q")),
                "body", Map.of("visible", true), "successCondition", Map.of("pointer", "/code", "equals", 200));
        validate.invoke(null, config);
        Object request = prepare.invoke(null, config, Map.of("id", "项目 7", "q", List.of("a&b", "c+d")));
        var uriMethod = request.getClass().getDeclaredMethod("uri");
        uriMethod.setAccessible(true);
        URI address = (URI) uriMethod.invoke(request);
        if (!"/project/%E9%A1%B9%E7%9B%AE%207".equals(address.getRawPath()) || !"q=a%26b&q=c%2Bd".equals(address.getRawQuery())) {
            throw new AssertionError("路径片段或重复查询参数编码错误");
        }
        var invalid = new java.util.LinkedHashMap<>(config);
        invalid.put("headers", Map.of("aUtHoRiZaTiOn", "synthetic"));
        try {
            validate.invoke(null, invalid);
            throw new AssertionError("普通请求头接受了鉴权信息");
        } catch (InvocationTargetException error) {
            if (!error.getCause().getClass().getSimpleName().equals("ApiException")) throw error;
        }
        invalid.remove("headers");
        invalid.put("url", "https://{id}/project");
        try {
            validate.invoke(null, invalid);
            throw new AssertionError("服务主机接受了变量");
        } catch (InvocationTargetException error) {
            if (!error.getCause().getClass().getSimpleName().equals("ApiException")) throw error;
        }
        try {
            prepare.invoke(null, config, Map.of("id", "division/project"));
            throw new AssertionError("Path 参数须为单个路径段");
        } catch (InvocationTargetException error) {
            if (!error.getCause().getClass().getSimpleName().equals("ApiException")) throw error;
        }
        for (String method : List.of("GET", "POST", "HEAD", "OPTIONS")) {
            var signed = Map.of("method", method, "url", "https://example.test/gims/rest/getPermissionLogic",
                    "authMode", "GIMS", "readOnly", true);
            try {
                validate.invoke(null, signed);
            } catch (InvocationTargetException error) {
                throw new AssertionError("GIMS 签名应接受只读请求方法 " + method, error.getCause());
            }
        }
        System.out.println("HTTP_REQUEST_DEFINITION_PROBE_PASSED checks=8");
    }
}
