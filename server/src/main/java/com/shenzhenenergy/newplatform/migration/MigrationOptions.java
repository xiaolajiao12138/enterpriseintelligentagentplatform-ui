package com.shenzhenenergy.newplatform.migration;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Pattern;

/** 离线迁移参数；实例固定为本机5432，schema必须显式给出。 */
public record MigrationOptions(String phase, String sourceSchema, String targetSchema, int pageSize,
                               String jdbcUrl, String username, String password, Properties connectionProperties,
                               String retainedFixturesPath) {
    private static final Pattern IDENTIFIER = Pattern.compile("^[a-z][a-z0-9_]{0,62}$");
    private static final Set<String> CONNECTION_OPTIONS = Set.of("sslmode", "connectTimeout", "socketTimeout", "tcpKeepAlive");

    /** 从CLI与应用同名环境变量读取参数；未指定阶段时只运行只读预检。 */
    public static MigrationOptions parse(String[] args, Map<String, String> environment) {
        String phase = "preflight", source = null, target = null, retainedFixtures = null;
        int pageSize = 200;
        for (int i = 0; i < args.length; i++) {
            if (i + 1 >= args.length) throw new MigrationFailure("INVALID_ARGUMENT");
            String value = args[++i];
            switch (args[i - 1]) {
                case "--phase" -> phase = value;
                case "--source-schema" -> source = identifier(value);
                case "--target-schema" -> target = identifier(value);
                case "--retained-fixtures" -> {
                    if (value.isBlank()) throw new MigrationFailure("INVALID_FIXTURE_MANIFEST_PATH");
                    retainedFixtures = value;
                }
                case "--page-size" -> {
                    try { pageSize = Integer.parseInt(value); }
                    catch (NumberFormatException e) { throw new MigrationFailure("INVALID_PAGE_SIZE"); }
                }
                default -> throw new MigrationFailure("UNKNOWN_ARGUMENT");
            }
        }
        if (!Set.of("preflight", "import", "verify").contains(phase)) throw new MigrationFailure("INVALID_PHASE");
        if (source == null || target == null) throw new MigrationFailure("EXPLICIT_SCHEMAS_REQUIRED");
        if (pageSize < 1 || pageSize > 5000) throw new MigrationFailure("INVALID_PAGE_SIZE");
        String url = required(environment, "NEWPLATFORM_DB_URL");
        Properties properties = new Properties();
        String database;
        try {
            if (!url.startsWith("jdbc:postgresql://")) throw new IllegalArgumentException();
            URI uri = URI.create(url.substring(5));
            if (!"127.0.0.1".equals(uri.getHost()) || uri.getPort() != 5432
                    || uri.getPath() == null || !uri.getPath().matches("/[a-z][a-z0-9_]{0,62}")
                    || uri.getUserInfo() != null || uri.getFragment() != null)
                throw new IllegalArgumentException();
            database = uri.getPath().substring(1);
            if (!database.equals("agent_platform") && !database.matches("newplatform_[a-z0-9_]+"))
                throw new IllegalArgumentException();
            if (uri.getRawQuery() != null) for (String pair : uri.getRawQuery().split("&")) {
                String[] entry = pair.split("=", 2);
                String key = URLDecoder.decode(entry[0], StandardCharsets.UTF_8);
                String value = entry.length == 2 ? URLDecoder.decode(entry[1], StandardCharsets.UTF_8) : "";
                // URL中的旧currentSchema不参与目标路由，其余仅保留明确的连接参数。
                if ("currentSchema".equals(key)) continue;
                if (!CONNECTION_OPTIONS.contains(key)) throw new IllegalArgumentException();
                properties.setProperty(key, value);
            }
        } catch (RuntimeException e) { throw new MigrationFailure("UNEXPECTED_SOURCE_ENDPOINT"); }
        properties.setProperty("currentSchema", target);
        properties.setProperty("ApplicationName", "newplatform-offline-migration");
        properties.putIfAbsent("connectTimeout", "10");
        properties.putIfAbsent("socketTimeout", "120");
        // 固定时间/数值输出，保证跨进程生成的目标行摘要可比较。
        properties.setProperty("options", "-c timezone=UTC -c datestyle=ISO,YMD -c extra_float_digits=3");
        return new MigrationOptions(phase, source, target, pageSize,
                "jdbc:postgresql://127.0.0.1:5432/" + database, required(environment, "NEWPLATFORM_DB_USER"),
                required(environment, "NEWPLATFORM_DB_PASSWORD"), properties, retainedFixtures);
    }

    /** 校验全部动态SQL标识符；SQL业务值仍由MyBatis参数化绑定。 */
    public static String identifier(String value) {
        if (value == null || !IDENTIFIER.matcher(value).matches()) throw new MigrationFailure("INVALID_SCHEMA_IDENTIFIER");
        return value;
    }

    /** 防止record默认toString意外输出数据库密码与连接参数。 */
    @Override public String toString() { return "MigrationOptions[phase=" + phase + ",source=" + sourceSchema + ",target=" + targetSchema + "]"; }

    private static String required(Map<String, String> values, String key) {
        String value = values.get(key);
        if (value == null || value.isBlank()) throw new MigrationFailure("MISSING_DATABASE_ENVIRONMENT");
        return value;
    }
}
