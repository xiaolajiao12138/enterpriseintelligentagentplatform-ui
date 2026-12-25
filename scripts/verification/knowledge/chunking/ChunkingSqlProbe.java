package com.shenzhenenergy.newplatform.knowledge;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.session.Configuration;

/** Emits PostgreSQL SQL from the current knowledge and asset MyBatis XML mappings. */
public final class ChunkingSqlProbe {
    private static final String ASSET = "com.shenzhenenergy.newplatform.persistence.assets.KnowledgeBaseDefinitionMapper.";
    private static final String KNOWLEDGE = "com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeMapper.";
    private static int checks;

    public static void main(String[] args) throws Exception {
        Path output = Path.of(args[0]);
        Configuration config = new Configuration();
        for (String name : List.of("assets/KnowledgeBaseDefinitionMapper.xml", "knowledge/KnowledgeMapper.xml")) {
            Path mapper = Path.of("server/src/main/resources/mapper", name);
            try (var input = Files.newInputStream(mapper)) {
                new XMLMapperBuilder(input, config, mapper.toString(), config.getSqlFragments()).parse();
            }
        }

        String assets = Files.readString(Path.of("db/002_relational/create/20-assets.sql"));
        String knowledge = Files.readString(Path.of("db/002_relational/create/55-knowledge.sql"));
        StringBuilder sql = new StringBuilder("SET search_path TO public;\n");
        for (String table : List.of("knowledge_base_definition")) sql.append(createTable(assets, table)).append(";\n");
        for (String table : List.of("kb_document", "kb_index_generation", "kb_chunk", "kb_job")) sql.append(createTable(knowledge, table)).append(";\n");
        sql.append("INSERT INTO knowledge_base_definition(revision_id,created_at,updated_at) VALUES ('old-config',now(),now());\n")
           .append("INSERT INTO kb_index_generation(id,document_id,source_version,generation_status,created_at,updated_at) VALUES ('old-gen','old-doc',1,'READY',now(),now());\n")
           .append("INSERT INTO kb_document(id,knowledge_resource_id,source_version,document_status,previous_index_fields,created_at,updated_at) VALUES ('old-doc','kb',1,'READY',0,now(),now());\n");
        sql.append("INSERT INTO kb_chunk(id,knowledge_resource_id,document_id,document_version,generation_id,file_id,ordinal,content,created_at,updated_at) VALUES ('old-chunk','kb','old-doc',1,'old-gen','file',0,'legacy',now(),now());\n");
        sql.append(Files.readString(Path.of("db/008_knowledge_chunk_strategy.sql"))).append('\n');
        sql.append(Files.readString(Path.of("db/009_knowledge_vector_connection.sql"))).append('\n');
        sql.append(Files.readString(Path.of("db/010_knowledge_parent_child_chunking.sql"))).append('\n');
        check(sql, "SELECT chunk_strategy FROM knowledge_base_definition WHERE revision_id='old-config'", "NULL", "legacy-config-null");
        check(sql, "SELECT chunk_strategy FROM kb_index_generation WHERE id='old-gen'", "NULL", "legacy-generation-null");
        check(sql, "SELECT previous_chunk_strategy FROM kb_document WHERE id='old-doc'", "NULL", "legacy-checkpoint-null");
        check(sql, "SELECT parent_chunk_size FROM knowledge_base_definition WHERE revision_id='old-config'", "NULL", "legacy-parent-size-null");
        check(sql, "SELECT parent_chunk_size FROM kb_index_generation WHERE id='old-gen'", "NULL", "legacy-generation-parent-size-null");
        check(sql, "SELECT previous_parent_chunk_size FROM kb_document WHERE id='old-doc'", "NULL", "legacy-checkpoint-parent-size-null");
        check(sql, "SELECT chunk_role || ':' || COALESCE(parent_chunk_id,'') FROM kb_chunk WHERE id='old-chunk'", "NULL", "legacy-chunk-parent-fields-null");

        for (String strategy : List.of("GENERAL", "RECURSIVE", "HEADING")) {
            Map<String,Object> def = new LinkedHashMap<>();
            def.put("row", bean("revisionId", "cfg-" + strategy, "chunkStrategy", strategy, "version", 1L, "statusCd", "VALID", "createdAt", "2026-11-05 00:00:00", "updatedAt", "2026-11-05 00:00:00"));
            def.put("expectedVersion", 1L);
            sql.append(render(config, ASSET + "insert", def)).append(";\n");
            check(sql, "SELECT chunk_strategy FROM knowledge_base_definition WHERE revision_id=" + literal("cfg-" + strategy), literal(strategy), "config-insert-" + strategy);
            Map<String,Object> gen = new LinkedHashMap<>();
            gen.put("id", "gen-" + strategy); gen.put("documentId", "doc-" + strategy); gen.put("sourceVersion", 1L);
            gen.put("generationStatus", "READY"); gen.put("chunkStrategy", strategy); gen.put("chunkCount", 0);
            gen.put("statusCd", "VALID"); gen.put("version", 1L); gen.put("createdAt", "2026-11-05 00:00:00"); gen.put("updatedAt", "2026-11-05 00:00:00");
            sql.append(render(config, KNOWLEDGE + "insertGeneration", gen)).append(";\n");
            check(sql, "SELECT chunk_strategy FROM kb_index_generation WHERE id=" + literal("gen-" + strategy), literal(strategy), "generation-insert-" + strategy);
        }
        Map<String,Object> parentConfig = new LinkedHashMap<>();
        parentConfig.put("row", bean("revisionId", "cfg-PARENT_CHILD", "chunkStrategy", "PARENT_CHILD",
                "chunkSize", 500, "chunkOverlap", 80, "parentChunkSize", 4000, "version", 1L,
                "statusCd", "VALID", "createdAt", "2026-11-05 00:00:00", "updatedAt", "2026-11-05 00:00:00"));
        sql.append(render(config, ASSET + "insert", parentConfig)).append(";\n");
        check(sql, "SELECT parent_chunk_size FROM knowledge_base_definition WHERE revision_id='cfg-PARENT_CHILD'", "4000", "config-parent-size-write");
        Map<String,Object> parentGeneration = new LinkedHashMap<>();
        parentGeneration.putAll(bean("id", "gen-PARENT_CHILD", "documentId", "doc-PARENT_CHILD", "sourceVersion", 1L,
                "generationStatus", "READY", "chunkStrategy", "PARENT_CHILD", "chunkSize", 500,
                "chunkOverlap", 80, "parentChunkSize", 4000, "chunkCount", 2,
                "statusCd", "VALID", "version", 1L, "createdAt", "2026-11-05 00:00:00", "updatedAt", "2026-11-05 00:00:00"));
        sql.append(render(config, KNOWLEDGE + "insertGeneration", parentGeneration)).append(";\n");
        check(sql, "SELECT parent_chunk_size FROM kb_index_generation WHERE id='gen-PARENT_CHILD'", "4000", "generation-parent-size-write");
        Map<String,Object> child = bean("id", "child-probe", "knowledgeResourceId", "kb", "ownerPrincipalId", "owner",
                "documentId", "old-doc", "documentVersion", 1L, "generationId", "old-gen", "fileId", "file",
                "ordinal", 1, "pageNumber", 1, "sourceLocation", "probe", "content", "child body",
                "chunkRole", "CHILD", "parentChunkId", "parent-probe", "statusCd", "VALID", "version", 1L,
                "createdAt", "2026-11-05 00:00:00", "updatedAt", "2026-11-05 00:00:00");
        sql.append(render(config, KNOWLEDGE + "insertChunk", child)).append(";\n");
        check(sql, "SELECT chunk_role || ':' || parent_chunk_id FROM kb_chunk WHERE id='child-probe'", "'CHILD:parent-probe'", "chunk-parent-role-write");
        String findChunk = render(config, KNOWLEDGE + "findChunk", Map.of("id", "child-probe"));
        sql.append(findChunk).append(";\n");
        check(sql, "SELECT chunk_role || ':' || parent_chunk_id FROM (" + findChunk + ") q", "'CHILD:parent-probe'", "chunk-parent-role-read");
        sql.append(render(config, KNOWLEDGE + "updateGeneration", Map.of("row", bean("id", "gen-RECURSIVE", "documentId", "doc-RECURSIVE", "sourceVersion", 1L, "generationStatus", "READY", "chunkStrategy", "HEADING", "chunkCount", 0, "statusCd", "VALID", "version", 2L, "createdAt", "2026-11-05 00:00:00", "updatedAt", "2026-11-05 00:00:00"), "expected", 1L))).append(";\n");
        check(sql, "SELECT chunk_strategy FROM kb_index_generation WHERE id='gen-RECURSIVE'", "'HEADING'", "generation-update");
        check(sql, "SELECT row_version FROM kb_index_generation WHERE id='gen-RECURSIVE'", "2", "generation-update-cas");

        String findConfig = render(config, ASSET + "find", Map.of("revisionId", "cfg-HEADING"));
        sql.append(findConfig).append(";\n");
        check(sql, "SELECT chunk_strategy FROM (" + findConfig + ") q", "'HEADING'", "config-find-projection");
        String revisions = render(config, ASSET + "findForRevisions", Map.of("revisionIds", List.of("cfg-GENERAL", "cfg-RECURSIVE", "cfg-HEADING")));
        sql.append(revisions).append(";\n");
        check(sql, "SELECT COUNT(*) FROM (" + revisions + ") q", "3", "config-revisions-projection");
        String findGeneration = render(config, KNOWLEDGE + "findGeneration", Map.of("id", "gen-GENERAL"));
        sql.append(findGeneration).append(";\n");
        check(sql, "SELECT chunk_strategy FROM (" + findGeneration + ") q", "'GENERAL'", "generation-find-projection");
        Map<String,Object> list = new LinkedHashMap<>(); list.put("documentId", "doc-GENERAL"); list.put("collectionName", null); list.put("vectorEndpoint", null);
        String listGenerations = render(config, KNOWLEDGE + "listGenerations", list);
        sql.append(listGenerations).append(";\n");
        check(sql, "SELECT chunk_strategy FROM (" + listGenerations + ") q", "'GENERAL'", "generation-list-projection");
        String findDocument = render(config, KNOWLEDGE + "findDocument", Map.of("id", "old-doc"));
        sql.append(findDocument).append(";\n");
        check(sql, "SELECT previous_chunk_strategy FROM (" + findDocument + ") q", "NULL", "checkpoint-find-null-projection");
        sql.append(render(config, KNOWLEDGE + "updateDocument", Map.of("row", bean("id", "old-doc", "knowledgeResourceId", "kb", "sourceVersion", 1L, "documentStatus", "READY", "currentIndexActive", false, "previousIndexFields", 83886080L, "previousChunkStrategy", "HEADING", "previousParentChunkSize", 4000, "version", 2L, "statusCd", "VALID", "createdAt", "2026-11-05 00:00:00", "updatedAt", "2026-11-05 00:00:00", "documentIndexSettingsPresent", false), "expected", 1L))).append(";\n");
        check(sql, "SELECT previous_chunk_strategy FROM kb_document WHERE id='old-doc'", "'HEADING'", "checkpoint-write");
        check(sql, "SELECT previous_parent_chunk_size FROM kb_document WHERE id='old-doc'", "4000", "checkpoint-parent-size-write");
        check(sql, "SELECT row_version FROM kb_document WHERE id='old-doc'", "2", "checkpoint-update-cas");
        sql.append(render(config, ASSET + "update", Map.of("row", bean("revisionId", "cfg-RECURSIVE", "chunkStrategy", "HEADING", "parentChunkSize", 5000, "version", 2L, "statusCd", "VALID", "createdAt", "2026-11-05 00:00:00", "updatedAt", "2026-11-05 00:00:00"), "expectedVersion", 1L))).append(";\n");
        check(sql, "SELECT chunk_strategy FROM knowledge_base_definition WHERE revision_id='cfg-RECURSIVE'", "'HEADING'", "config-update");
        check(sql, "SELECT parent_chunk_size FROM knowledge_base_definition WHERE revision_id='cfg-RECURSIVE'", "5000", "config-parent-size-update");
        check(sql, "SELECT row_version FROM knowledge_base_definition WHERE revision_id='cfg-RECURSIVE'", "2", "config-update-cas");
        sql.append("SELECT 'KNOWLEDGE_CHUNK_SQL_PASSED checks=").append(checks).append(" version=' || current_setting('server_version');\n");
        Files.createDirectories(output);
        Files.writeString(output.resolve("chunking.sql"), sql);
        System.out.println("KNOWLEDGE_CHUNK_SQL_EXPORTED checks=" + checks);
    }

    private static Map<String,Object> bean(Object... values) {
        Map<String,Object> map = new LinkedHashMap<>();
        for (int i = 0; i < values.length; i += 2) map.put((String) values[i], values[i + 1]);
        return map;
    }

    private static String render(Configuration config, String id, Object params) {
        var bound = config.getMappedStatement(id).getBoundSql(params);
        String query = bound.getSql();
        var meta = config.newMetaObject(params);
        for (var mapping : bound.getParameterMappings()) {
            String name = mapping.getProperty();
            Object value = bound.hasAdditionalParameter(name) ? bound.getAdditionalParameter(name) : meta.getValue(name);
            int marker = query.indexOf('?');
            if (marker < 0) throw new AssertionError("BoundSql 参数数量不符: " + id);
            query = query.substring(0, marker) + literal(value) + query.substring(marker + 1);
        }
        if (query.indexOf('?') >= 0) throw new AssertionError("BoundSql 尚有未绑定参数: " + id);
        return query;
    }

    private static void check(StringBuilder sql, String query, String expected, String label) {
        checks++;
        sql.append("DO $probe$ BEGIN IF (").append(query).append(") IS DISTINCT FROM ").append(expected)
            .append(" THEN RAISE EXCEPTION ").append(literal("KNOWLEDGE_CHUNK_SQL_FAILED " + label)).append("; END IF; END $probe$;\n");
    }

    private static String literal(Object value) {
        if (value == null) return "NULL";
        if (value instanceof Number || value instanceof Boolean) return value.toString();
        return "'" + value.toString().replace("'", "''") + "'";
    }

    private static String createTable(String source, String table) {
        String marker = "CREATE TABLE " + table + " (";
        int start = source.indexOf(marker);
        if (start < 0) throw new IllegalStateException("DDL 缺少表: " + table);
        int depth = 0;
        for (int i = source.indexOf('(', start); i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '(') depth++;
            if (c == ')' && --depth == 0) return source.substring(start, i + 1);
        }
        throw new IllegalStateException("DDL 表定义未闭合: " + table);
    }
}
