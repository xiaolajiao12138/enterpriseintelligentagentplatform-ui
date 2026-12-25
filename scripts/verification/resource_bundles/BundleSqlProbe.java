package com.shenzhenenergy.newplatform.assets;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.session.Configuration;

/** 导出当前 Mapper 的真实 BoundSql，供任务自有 PostgreSQL 容器验证。 */
public final class BundleSqlProbe {
    private static final String ACCESS = "com.shenzhenenergy.newplatform.persistence.access.AccessMapper.";
    private static final String CATALOG = "com.shenzhenenergy.newplatform.persistence.assets.ResourceCatalogMapper.";
    private static int checks;

    public static void main(String[] args) throws Exception {
        Configuration config = new Configuration();
        for (String mapper : List.of("access/AccessMapper.xml", "assets/ResourceCatalogMapper.xml")) {
            Path path = Path.of("server/src/main/resources/mapper", mapper);
            try (var stream = Files.newInputStream(path)) {
                new XMLMapperBuilder(stream, config, path.toString(), config.getSqlFragments()).parse();
            }
        }
        StringBuilder sql = new StringBuilder("""
                CREATE SCHEMA bundle_probe;
                SET search_path TO bundle_probe;
                CREATE TABLE auth_resource_bundle(id TEXT PRIMARY KEY,name TEXT,description TEXT,created_by TEXT,status_cd TEXT,row_version BIGINT,created_at TIMESTAMPTZ);
                CREATE TABLE asset_resource(id TEXT PRIMARY KEY,resource_type TEXT,status_cd TEXT,published_revision_id TEXT);
                CREATE TABLE asset_revision(id TEXT PRIMARY KEY,resource_id TEXT,revision_kind TEXT,status_cd TEXT,name TEXT,updated_at TIMESTAMPTZ DEFAULT '2026-11-05T00:00:00Z');
                CREATE TABLE auth_bundle_item(bundle_id TEXT,resource_id TEXT,status_cd TEXT,ordinal INTEGER);
                CREATE TABLE auth_bundle_menu(bundle_id TEXT,menu_id TEXT,status_cd TEXT);
                INSERT INTO asset_resource VALUES ('active','TOOL','VALID','active:1'),('denied','MODEL','VALID',NULL),('deleted','SKILL','DELETED','deleted:1');
                INSERT INTO asset_revision(id,resource_id,revision_kind,status_cd,name) VALUES ('active:draft','active','DRAFT','VALID','有效工具'),('deleted:draft','deleted','DRAFT','VALID','已删除的分析技能'),('deleted:1','deleted','PUBLISHED','VALID','技能历史名称');
                INSERT INTO asset_resource VALUES ('migrated-draft','SKILL','DELETED',NULL),('migrated-published','TOOL','DELETED','migrated-published:1');
                INSERT INTO asset_revision(id,resource_id,revision_kind,status_cd,name) VALUES ('migrated-draft:draft','migrated-draft','DRAFT','DELETED','迁移保留的技能名称'),('migrated-published:draft','migrated-published','DRAFT','DELETED','删除前最后名称'),('migrated-published:1','migrated-published','PUBLISHED','DELETED','较早的发布名称');
                INSERT INTO auth_resource_bundle SELECT id,id,'fixture',owner,status,1,'2026-11-05T00:00:00Z'::timestamptz FROM (VALUES
                ('mixed','other','VALID'),('menus','other','VALID'),('empty','owner','VALID'),('blocked','other','VALID'),('plain','other','VALID'),('raw-empty','owner','VALID'),('removed-menu','owner','VALID'),('deleted-bundle','other','DELETED'),('migrated','other','VALID')) AS x(id,owner,status);
                INSERT INTO auth_bundle_item VALUES ('mixed','active','VALID',0),('mixed','deleted','VALID',1),('menus','deleted','VALID',0),('empty','deleted','VALID',0),('blocked','active','VALID',0),('blocked','denied','VALID',1),('plain','active','VALID',0),('deleted-bundle','active','VALID',0),('mixed','denied','DELETED',2);
                INSERT INTO auth_bundle_item VALUES ('migrated','migrated-draft','VALID',0),('migrated','migrated-published','VALID',1);
                INSERT INTO auth_bundle_menu VALUES ('menus','workbench','VALID'),('removed-menu','workbench','DELETED');
                """);
        scenario(sql, config, "allocator", false, true, List.of("active"), List.of("menus", "mixed", "plain"));
        scenario(sql, config, "member", false, false, List.of("active"), List.of());
        scenario(sql, config, "owner", false, false, List.of(), List.of("empty", "raw-empty", "removed-menu"));
        scenario(sql, config, "allocator", false, true, List.of(), List.of("menus"));
        scenario(sql, config, "admin", true, true, List.of("active", "denied"), List.of("blocked", "empty", "menus", "migrated", "mixed", "plain", "raw-empty", "removed-menu"));
        Map<String,Object> params = parameters("allocator", false, true, List.of("active"));
        params.put("q", "mixed");
        expectIds(sql, render(config, CATALOG + "bundleIds", params), List.of("mixed"), "keyword");
        expectScalar(sql, render(config, CATALOG + "countBundles", params), "1", "keyword-count");
        params.put("q", null); params.put("offset", 1); params.put("limit", 1);
        expectIds(sql, render(config, CATALOG + "bundleIds", params), List.of("mixed"), "page");
        expectScalar(sql, render(config, CATALOG + "countBundles", params), "3", "page-count");
        if (!config.hasStatement(ACCESS + "activeBundleResourceIds")) throw new AssertionError("缺少当前有效成员查询，不得跳过SQL覆盖");
        if (config.hasStatement(ACCESS + "activeBundleResourceIds")) {
            expectIds(sql, render(config, ACCESS + "activeBundleResourceIds", Map.of("bundleId", "mixed")), List.of("active"), "active-members", "resource_id");
            expectIds(sql, render(config, ACCESS + "cleanedBundleResources", Map.of("bundleId", "mixed")), List.of("deleted"), "cleaned-members");
            expectScalar(sql, "SELECT name FROM (" + render(config, ACCESS + "cleanedBundleResources", Map.of("bundleId", "mixed")) + ") names", literal("已删除的分析技能"), "cleaned-name");
            expectScalar(sql, render(config, ACCESS + "hasBundleMenus", Map.of("bundleId", "menus")), "TRUE", "effective-menu");
            expectScalar(sql, render(config, ACCESS + "hasBundleMenus", Map.of("bundleId", "removed-menu")), "FALSE", "deleted-menu");
            String migrated=render(config, ACCESS + "cleanedBundleResources", Map.of("bundleId", "migrated"));
            expectScalar(sql, "SELECT name FROM ("+migrated+") names WHERE id='migrated-draft'", literal("迁移保留的技能名称"), "migrated-draft-name");
            expectScalar(sql, "SELECT name FROM ("+migrated+") names WHERE id='migrated-published'", literal("删除前最后名称"), "migrated-last-name");
        }
        sql.append("SELECT 'RESOURCE_BUNDLE_SQL_PASSED checks=").append(checks).append(" version=' || current_setting('server_version');\n");
        Path output = Path.of(args[0]); Files.createDirectories(output); Files.writeString(output.resolve("bundle.sql"), sql);
        System.out.println("RESOURCE_BUNDLE_SQL_EXPORTED checks=" + checks);
    }

    private static void scenario(StringBuilder sql, Configuration config, String user, boolean admin, boolean allocator, List<String> resources, List<String> expected) {
        var params = parameters(user, admin, allocator, resources);
        String label = user + ":" + resources.size();
        expectIds(sql, render(config, ACCESS + "manageableBundles", params), expected, label + ":array");
        expectIds(sql, render(config, CATALOG + "bundleIds", params), expected, label + ":page");
        expectScalar(sql, render(config, CATALOG + "countBundles", params), Integer.toString(expected.size()), label + ":count");
    }
    private static Map<String,Object> parameters(String user, boolean admin, boolean allocator, List<String> resources) {
        Map<String,Object> params = new LinkedHashMap<>();
        params.put("userId", user); params.put("admin", admin); params.put("allocator", allocator); params.put("resourceIds", resources);
        params.put("q", null); params.put("offset", 0); params.put("limit", 100);
        return params;
    }
    private static String render(Configuration config, String statement, Map<String,Object> params) {
        var bound = config.getMappedStatement(statement).getBoundSql(params);
        String query = bound.getSql();
        for (var mapping : bound.getParameterMappings()) {
            String property = mapping.getProperty();
            Object value = bound.hasAdditionalParameter(property) ? bound.getAdditionalParameter(property) : config.newMetaObject(params).getValue(property);
            int marker = query.indexOf('?');
            if (marker < 0) throw new AssertionError("BoundSql参数数量不符");
            query = query.substring(0, marker) + literal(value) + query.substring(marker + 1);
        }
        return query;
    }
    private static void expectIds(StringBuilder sql, String query, List<String> expected, String label) { expectIds(sql, query, expected, label, "id"); }
    private static void expectIds(StringBuilder sql, String query, List<String> expected, String label, String column) {
        String table = "result_" + checks;
        sql.append("CREATE TEMP TABLE ").append(table).append(" AS ").append(query).append(";\n");
        expectScalar(sql, "SELECT COALESCE(string_agg(" + column + ",',' ORDER BY " + column + "),'') FROM " + table, literal(String.join(",", expected)), label);
    }
    private static void expectScalar(StringBuilder sql, String query, String expected, String label) {
        checks++;
        sql.append("DO $probe$ BEGIN IF (").append(query).append(") IS DISTINCT FROM ").append(expected).append(" THEN RAISE EXCEPTION ")
                .append(literal("RESOURCE_BUNDLE_SQL_FAILED " + label)).append("; END IF; END $probe$;\n");
    }
    private static String literal(Object value) {
        if (value == null) return "NULL";
        if (value instanceof Boolean || value instanceof Number) return value.toString();
        return "'" + value.toString().replace("'", "''") + "'";
    }
}
