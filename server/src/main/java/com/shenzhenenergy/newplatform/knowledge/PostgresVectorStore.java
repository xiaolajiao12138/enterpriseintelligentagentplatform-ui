package com.shenzhenenergy.newplatform.knowledge;

import com.shenzhenenergy.newplatform.core.ApiException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

/**
 * pgvector独立目标；表名来自完整代次名的摘要，不受PostgreSQL标识符截断影响。
 */
final class PostgresVectorStore {
    private final String url;
    private final KnowledgeVectorSettings.PostgresCredential credential;

    PostgresVectorStore(String url, KnowledgeVectorSettings.PostgresCredential credential) {
        this.url = url;
        this.credential = credential;
    }

    private static String extensionSchema(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT n.nspname FROM pg_catalog.pg_extension e "
                + "JOIN pg_catalog.pg_namespace n ON n.oid = e.extnamespace WHERE e.extname = 'vector'"); ResultSet result = statement.executeQuery()) {
            if (!result.next())
                throw new ApiException(503, "PGVECTOR_EXTENSION_REQUIRED", "目标PostgreSQL尚未安装pgvector扩展，请由管理员准备后重试");
            return result.getString("nspname");
        }
    }

    private static void verifySchema(Connection connection, String collection, String vectorSchema, int dimensions) throws SQLException {
        Map<String, Column> columns = new HashMap<>();
        try (PreparedStatement statement = connection.prepareStatement("SELECT a.attname, t.typname, tn.nspname, a.atttypmod, a.attnotnull "
                + "FROM pg_catalog.pg_attribute a JOIN pg_catalog.pg_class c ON c.oid = a.attrelid "
                + "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace JOIN pg_catalog.pg_type t ON t.oid = a.atttypid "
                + "JOIN pg_catalog.pg_namespace tn ON tn.oid = t.typnamespace "
                + "WHERE n.nspname = 'public' AND c.relname = ? AND a.attnum > 0 AND NOT a.attisdropped")) {
            statement.setString(1, tableName(collection));
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) columns.put(result.getString("attname"), new Column(result.getString("typname"),
                        result.getString("nspname"), result.getInt("atttypmod"), result.getBoolean("attnotnull")));
            }
        }
        if (columns.size() != 4 || !new Column("uuid", "pg_catalog", -1, true).equals(columns.get("id"))
                || !new Column("varchar", "pg_catalog", 132, true).equals(columns.get("document_id"))
                || !new Column("int8", "pg_catalog", -1, true).equals(columns.get("source_version")))
            throw incompatible();
        Column vector = columns.get("vector");
        if (vector == null || !vector.type.equals("vector") || !vector.schema.equals(vectorSchema) || !vector.notNull)
            throw incompatible();
        if (vector.modifier != dimensions)
            throw new ApiException(409, "VECTOR_DIMENSION_MISMATCH", "已有向量集合维度与当前模型不一致");
        try (PreparedStatement statement = connection.prepareStatement("SELECT EXISTS (SELECT 1 FROM pg_catalog.pg_index i "
                + "JOIN pg_catalog.pg_class c ON c.oid = i.indrelid JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
                + "JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid AND a.attname = 'id' "
                + "WHERE n.nspname = 'public' AND c.relname = ? AND i.indisprimary AND i.indnatts = 1 AND i.indkey[0] = a.attnum) AS primary_key")) {
            statement.setString(1, tableName(collection));
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next() || !result.getBoolean("primary_key")) throw incompatible();
            }
        }
    }

    static String tableName(String collection) {
        try {
            return "newplatform_v_" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(collection.getBytes(StandardCharsets.UTF_8))).substring(0, 48);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JDK缺少SHA-256支持");
        }
    }

    private static String table(String collection) {
        return "\"public\"." + quote(tableName(collection));
    }

    private static String quote(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    private static String vectorLiteral(List<?> vector) {
        return "[" + String.join(",", vector.stream().map(value -> String.valueOf(((Number) value).doubleValue())).toList()) + "]";
    }

    private static ApiException unavailable() {
        return new ApiException(502, "DOWNSTREAM_UNAVAILABLE", "PGVECTOR 向量服务调用失败");
    }

    private static ApiException incompatible() {
        return new ApiException(409, "VECTOR_SCHEMA_MISMATCH", "已有向量集合结构与当前索引不一致");
    }

    private static ApiException invalidResponse() {
        return new ApiException(502, "DOWNSTREAM_INVALID_RESPONSE", "向量服务返回失败或不合法的协议数据");
    }

    void create(String collection, int dimensions) {
        try (Connection connection = open()) {
            connection.setAutoCommit(false);
            try {
                String vectorSchema = extensionSchema(connection);
                boolean exists;
                try (PreparedStatement statement = connection.prepareStatement("SELECT c.relkind FROM pg_catalog.pg_class c "
                        + "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = 'public' AND c.relname = ?")) {
                    statement.setString(1, tableName(collection));
                    try (ResultSet result = statement.executeQuery()) {
                        exists = result.next();
                        if (exists && !"r".equals(result.getString("relkind"))) throw incompatible();
                    }
                }
                if (exists) verifySchema(connection, collection, vectorSchema, dimensions);
                else try (PreparedStatement statement = connection.prepareStatement("CREATE TABLE " + table(collection)
                        + " (id pg_catalog.uuid PRIMARY KEY, document_id pg_catalog.varchar(128) NOT NULL, "
                        + "source_version pg_catalog.int8 NOT NULL, vector " + quote(vectorSchema) + ".\"vector\"(" + dimensions + ") NOT NULL)")) {
                    statement.executeUpdate();
                }
                connection.commit();
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw unavailable();
        }
    }

    /**
     * 单批提交；executeBatch异常或任何未成功条目都会回滚整批。
     */
    void upsert(String collection, List<Map<String, Object>> rows) {
        try (Connection connection = open()) {
            connection.setAutoCommit(false);
            try {
                String vectorType = quote(extensionSchema(connection)) + ".\"vector\"";
                try (PreparedStatement statement = connection.prepareStatement("INSERT INTO " + table(collection)
                        + " (id, document_id, source_version, vector) VALUES (?, ?, ?, CAST(? AS " + vectorType + ")) "
                        + "ON CONFLICT (id) DO UPDATE SET document_id = EXCLUDED.document_id, source_version = EXCLUDED.source_version, vector = EXCLUDED.vector")) {
                    for (Map<String, Object> row : rows) {
                        statement.setObject(1, UUID.fromString((String) row.get("id")));
                        statement.setString(2, (String) row.get("documentId"));
                        statement.setLong(3, ((Number) row.get("sourceVersion")).longValue());
                        statement.setString(4, vectorLiteral((List<?>) row.get("vector")));
                        statement.addBatch();
                    }
                    int[] counts = statement.executeBatch();
                    if (counts.length != rows.size()) throw invalidResponse();
                    for (int count : counts)
                        if (count != 1 && count != Statement.SUCCESS_NO_INFO) throw invalidResponse();
                }
                connection.commit();
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw unavailable();
        }
    }

    /**
     * 只读精确计数；仅缺表视作缺集合，其他数据库错误正常失败。
     */
    long count(String collection, String documentId, long version) {
        try (Connection connection = open(); PreparedStatement statement = connection.prepareStatement(
                "SELECT count(*) AS point_count FROM " + table(collection) + " WHERE document_id = ? AND source_version = ?")) {
            statement.setString(1, documentId);
            statement.setLong(2, version);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) throw invalidResponse();
                long count = result.getLong("point_count");
                if (result.wasNull() || count < 0) throw invalidResponse();
                return count;
            }
        } catch (SQLException e) {
            if ("42P01".equals(e.getSQLState())) return 0;
            throw unavailable();
        }
    }

    List<Map<String, Object>> search(String collection, List<Double> vector, String documentId, long version, int topK) {
        try (Connection connection = open()) {
            String schema = quote(extensionSchema(connection));
            // 精确cosine检索；文档、来源版本及数量由绑定参数限制，正文从不进入远端表。
            try (PreparedStatement statement = connection.prepareStatement("SELECT id, 1 - (vector OPERATOR(" + schema
                    + ".<=>) CAST(? AS " + schema + ".\"vector\")) AS score FROM " + table(collection)
                    + " WHERE document_id = ? AND source_version = ? ORDER BY score DESC, id LIMIT ?")) {
                statement.setString(1, vectorLiteral(vector));
                statement.setString(2, documentId);
                statement.setLong(3, version);
                statement.setInt(4, topK);
                List<Map<String, Object>> hits = new ArrayList<>();
                try (ResultSet result = statement.executeQuery()) {
                    while (result.next()) {
                        double score = result.getDouble("score");
                        if (result.wasNull() || !Double.isFinite(score)) throw invalidResponse();
                        String id = result.getString("id");
                        if (id == null) throw invalidResponse();
                        hits.add(Map.of("id", id, "score", score));
                    }
                }
                return hits;
            }
        } catch (SQLException e) {
            throw unavailable();
        }
    }

    void delete(String collection) {
        try (Connection connection = open(); PreparedStatement statement = connection.prepareStatement("DROP TABLE IF EXISTS " + table(collection))) {
            statement.executeUpdate();
        } catch (SQLException e) {
            throw unavailable();
        }
    }

    private Connection open() throws SQLException {
        Properties properties = new Properties();
        properties.setProperty("user", credential.username());
        properties.setProperty("password", credential.password());
        properties.setProperty("connectTimeout", "10");
        properties.setProperty("socketTimeout", "60");
        return DriverManager.getConnection(url, properties);
    }

    private record Column(String type, String schema, int modifier, boolean notNull) {
    }
}
