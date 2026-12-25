package com.shenzhenenergy.newplatform.knowledge;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.session.Configuration;

/** 从当前MyBatis XML导出SQL，由隔离PostgreSQL 9.2执行。 */
public final class VectorSqlProbe {
    private static final String ASSET="com.shenzhenenergy.newplatform.persistence.assets.KnowledgeBaseDefinitionMapper.";
    private static final String KNOWLEDGE="com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeMapper.";
    private static int checks;

    public static void main(String[] args) throws Exception {
        Path output=Path.of(args[0]); Configuration config=new Configuration();
        for(String name:List.of("assets/KnowledgeBaseDefinitionMapper.xml","knowledge/KnowledgeMapper.xml")){
            Path mapper=Path.of("server/src/main/resources/mapper",name);
            try(var input=Files.newInputStream(mapper)){new XMLMapperBuilder(input,config,mapper.toString(),config.getSqlFragments()).parse();}
        }
        String assets=Files.readString(Path.of("db/002_relational/create/20-assets.sql"));
        String knowledge=Files.readString(Path.of("db/002_relational/create/55-knowledge.sql"));
        StringBuilder sql=new StringBuilder("SET search_path TO public;\n");
        sql.append(createTable(assets,"knowledge_base_definition")).append(";\n");
        for(String table:List.of("kb_document","kb_index_generation","kb_job")) sql.append(createTable(knowledge,table)).append(";\n");
        sql.append("INSERT INTO knowledge_base_definition(revision_id,created_at,updated_at) VALUES ('old-config',now(),now());\n")
           .append("INSERT INTO kb_index_generation(id,document_id,source_version,generation_status,created_at,updated_at) VALUES ('old-gen','old-doc',1,'READY',now(),now());\n")
           .append("INSERT INTO kb_job(id,operation,job_status,created_at,updated_at) VALUES ('old-job','INDEX','READY',now(),now());\n")
           .append("INSERT INTO kb_document(id,knowledge_resource_id,source_version,document_status,previous_index_fields,created_at,updated_at) VALUES ('old-doc','kb',1,'READY',0,now(),now());\n")
           .append(Files.readString(Path.of("db/008_knowledge_chunk_strategy.sql"))).append('\n')
           .append(Files.readString(Path.of("db/009_knowledge_vector_connection.sql"))).append('\n')
           .append("UPDATE kb_index_generation SET vector_endpoint='https://same.example' WHERE id='old-gen';\n");
        check(sql,"SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='public' AND ((table_name='knowledge_base_definition' AND column_name IN ('vector_mode','vector_type','custom_vector_endpoint','custom_vector_credential_ref')) OR (table_name='kb_index_generation' AND column_name='vector_type') OR (table_name='kb_job' AND column_name='vector_type') OR (table_name='kb_document' AND column_name='previous_vector_type'))","7","009-seven-columns");
        check(sql,"SELECT vector_type FROM kb_index_generation WHERE id='old-gen'","NULL","legacy-generation-null");
        check(sql,"SELECT vector_type FROM kb_job WHERE id='old-job'","NULL","legacy-job-null");
        check(sql,"SELECT previous_vector_type FROM kb_document WHERE id='old-doc'","NULL","legacy-checkpoint-null");
        var job=bean("id","job-custom","operation","INDEX","jobStatus","READY","stage","DONE","attempts",0,"vectorType","MILVUS","vectorEndpoint","https://same.example","vectorCredentialRef","DB:fixture","statusCd","VALID","version",1L,"createdAt","2026-11-05 00:00:00","updatedAt","2026-11-05 00:00:00");
        sql.append(render(config,KNOWLEDGE+"insertJob",job)).append(";\n");
        check(sql,"SELECT vector_type FROM kb_job WHERE id='job-custom'","'MILVUS'","job-vector-type-write");
        sql.append(render(config,KNOWLEDGE+"updateJob",Map.of("row",bean("id","job-custom","operation","INDEX","jobStatus","READY","stage","DONE","attempts",0,"vectorType","ELASTICSEARCH","vectorEndpoint","https://same.example","vectorCredentialRef","DB:fixture","statusCd","VALID","version",2L,"createdAt","2026-11-05 00:00:00","updatedAt","2026-11-05 00:00:00"),"expected",1L))).append(";\n");
        check(sql,"SELECT vector_type || ':' || row_version FROM kb_job WHERE id='job-custom'","'ELASTICSEARCH:2'","job-vector-type-update");
        var def=new LinkedHashMap<String,Object>();
        def.put("row",bean("revisionId","custom-config","vectorMode","CUSTOM","vectorType","WEAVIATE","customVectorEndpoint","https://vector.example","customVectorCredentialRef","DB:fixture","version",1L,"statusCd","VALID","createdAt","2026-11-05 00:00:00","updatedAt","2026-11-05 00:00:00"));def.put("expectedVersion",1L);
        sql.append(render(config,ASSET+"insert",def)).append(";\n");
        check(sql,"SELECT vector_mode || ':' || vector_type || ':' || custom_vector_endpoint || ':' || custom_vector_credential_ref FROM knowledge_base_definition WHERE revision_id='custom-config'","'CUSTOM:WEAVIATE:https://vector.example:DB:fixture'","config-fields-write");
        String updateConfig=render(config,ASSET+"update",Map.of("row",bean("revisionId","custom-config","vectorMode","CUSTOM","vectorType","MILVUS","customVectorEndpoint","https://milvus.example","customVectorCredentialRef","DB:fixture-updated","version",2L,"statusCd","VALID","createdAt","2026-11-05 00:00:00","updatedAt","2026-11-05 00:00:00"),"expectedVersion",1L));
        sql.append(updateConfig).append(";\n");
        String findConfig=render(config,ASSET+"find",Map.of("revisionId","custom-config"));sql.append(findConfig).append(";\n");
        check(sql,"SELECT vector_mode || ':' || vector_type || ':' || custom_vector_endpoint || ':' || custom_vector_credential_ref || ':' || row_version FROM ("+findConfig+") found","'CUSTOM:MILVUS:https://milvus.example:DB:fixture-updated:2'","config-update-find-projection");
        sql.append(staleCas(updateConfig,"config-update-stale-cas"));
        check(sql,"SELECT vector_type || ':' || row_version FROM knowledge_base_definition WHERE revision_id='custom-config'","'MILVUS:2'","config-stale-cas-preserves-current");
        var doc=bean("id","doc-checkpoint","knowledgeResourceId","kb","sourceVersion",1L,"documentStatus","READY","previousIndexFields",50331648L,
                "currentIndexActive",false,"previousChunkStrategy","HEADING","previousVectorType","PGVECTOR","previousVectorEndpoint","jdbc:postgresql://same.example/catalog","statusCd","VALID","version",1L,
                "createdAt","2026-11-05 00:00:00","updatedAt","2026-11-05 00:00:00","documentIndexSettingsPresent",false);
        sql.append(render(config,KNOWLEDGE+"insertDocument",doc)).append(";\n");
        String findDoc=render(config,KNOWLEDGE+"findDocument",Map.of("id","doc-checkpoint"));sql.append(findDoc).append(";\n");
        check(sql,"SELECT previous_vector_type || ':' || previous_chunk_strategy || ':' || previous_index_fields FROM ("+findDoc+") found","'PGVECTOR:HEADING:50331648'","checkpoint-insert-find-vector-type-bit25");
        var updatedDoc=bean("id","doc-checkpoint","knowledgeResourceId","kb","sourceVersion",1L,"documentStatus","READY","previousIndexFields",50331648L,
                "currentIndexActive",false,"previousChunkStrategy","HEADING","previousVectorType","ELASTICSEARCH","previousVectorEndpoint","https://search.example/index","statusCd","VALID","version",2L,
                "createdAt","2026-11-05 00:00:00","updatedAt","2026-11-05 00:00:00","documentIndexSettingsPresent",false);
        String updateDoc=render(config,KNOWLEDGE+"updateDocument",Map.of("row",updatedDoc,"expected",1L));sql.append(updateDoc).append(";\n");
        findDoc=render(config,KNOWLEDGE+"findDocument",Map.of("id","doc-checkpoint"));sql.append(findDoc).append(";\n");
        check(sql,"SELECT previous_vector_type || ':' || previous_vector_endpoint || ':' || previous_chunk_strategy || ':' || previous_index_fields || ':' || row_version FROM ("+findDoc+") found","'ELASTICSEARCH:https://search.example/index:HEADING:50331648:2'","checkpoint-update-find-vector-type-bit25");
        sql.append(staleCas(updateDoc,"checkpoint-update-stale-cas"));
        check(sql,"SELECT previous_vector_type || ':' || row_version FROM kb_document WHERE id='doc-checkpoint'","'ELASTICSEARCH:2'","checkpoint-stale-cas-preserves-current");
        for(String type:List.of("QDRANT","MILVUS","WEAVIATE","PGVECTOR","ELASTICSEARCH")){
            Map<String,Object> gen=bean("id","gen-"+type,"documentId","doc-"+type,"sourceVersion",1L,"generationStatus","READY","vectorType",type,"vectorEndpoint","https://same.example","vectorCredentialRef","DB:fixture","chunkCount",0,"statusCd","VALID","version",1L,"createdAt","2026-11-05 00:00:00","updatedAt","2026-11-05 00:00:00");
            sql.append(render(config,KNOWLEDGE+"insertGeneration",gen)).append(";\n");
        }
        check(sql,"SELECT COUNT(*) FROM kb_index_generation WHERE vector_endpoint IN ('https://same.example','jdbc:postgresql://same.example/catalog','https://search.example/index')","6","generation-types-written");
        check(sql,"SELECT string_agg(id || ':' || vector_type,',' ORDER BY id) FROM kb_index_generation WHERE id IN ('gen-PGVECTOR','gen-ELASTICSEARCH')","'gen-ELASTICSEARCH:ELASTICSEARCH,gen-PGVECTOR:PGVECTOR'","generation-new-types-bound-sql-write-read");
        var update=render(config,KNOWLEDGE+"updateGeneration",Map.of("row",bean("id","gen-PGVECTOR","documentId","doc-PGVECTOR","sourceVersion",1L,"generationStatus","READY","vectorType","ELASTICSEARCH","vectorEndpoint","https://search.example/index","vectorCredentialRef","DB:fixture","chunkCount",0,"statusCd","VALID","version",2L,"createdAt","2026-11-05 00:00:00","updatedAt","2026-11-05 00:00:00"),"expected",1L));
        sql.append(update).append(";\n");check(sql,"SELECT vector_type || ':' || row_version FROM kb_index_generation WHERE id='gen-PGVECTOR'","'ELASTICSEARCH:2'","generation-update-cas");
        sql.append("DO $probe$ DECLARE n integer; BEGIN ").append(update).append("; GET DIAGNOSTICS n = ROW_COUNT; IF n <> 0 THEN RAISE EXCEPTION 'KNOWLEDGE_VECTOR_SQL_FAILED stale-cas'; END IF; END $probe$;\n");checks++;
        var filters=bean("documentId",null,"collectionName",null,"vectorEndpoint","https://same.example","vectorType","QDRANT");
        String list=render(config,KNOWLEDGE+"listGenerations",filters);sql.append(list).append(";\n");
        check(sql,"SELECT string_agg(id,',' ORDER BY id) FROM ("+list+") filtered","'gen-QDRANT,old-gen'","cleanup-type-and-endpoint-filter-qdrant-legacy-null");
        filters.put("vectorType","MILVUS");list=render(config,KNOWLEDGE+"listGenerations",filters);sql.append(list).append(";\n");
        check(sql,"SELECT string_agg(id,',' ORDER BY id) FROM ("+list+") filtered","'gen-MILVUS'","cleanup-type-and-endpoint-filter-milvus");
        filters.put("vectorType","WEAVIATE");list=render(config,KNOWLEDGE+"listGenerations",filters);sql.append(list).append(";\n");
        check(sql,"SELECT string_agg(id,',' ORDER BY id) FROM ("+list+") filtered","'gen-WEAVIATE'","cleanup-type-and-endpoint-filter-after-update");
        filters.put("vectorType","PGVECTOR");filters.put("vectorEndpoint","jdbc:postgresql://same.example/catalog");list=render(config,KNOWLEDGE+"listGenerations",filters);sql.append(list).append(";\n");
        check(sql,"SELECT string_agg(id,',' ORDER BY id) FROM ("+list+") filtered","NULL","cleanup-type-and-endpoint-filter-pgvector");
        filters.put("vectorType","ELASTICSEARCH");filters.put("vectorEndpoint","https://search.example/index");list=render(config,KNOWLEDGE+"listGenerations",filters);sql.append(list).append(";\n");
        check(sql,"SELECT string_agg(id,',' ORDER BY id) FROM ("+list+") filtered","'gen-PGVECTOR'","cleanup-type-and-endpoint-filter-elasticsearch-after-update");
        sql.append("SELECT 'KNOWLEDGE_VECTOR_SQL_PASSED checks=").append(checks).append(" version=' || current_setting('server_version');\n");
        Files.createDirectories(output);Files.writeString(output.resolve("vector.sql"),sql);System.out.println("KNOWLEDGE_VECTOR_SQL_EXPORTED checks="+checks);
    }
    private static Map<String,Object> bean(Object... values){var map=new LinkedHashMap<String,Object>();for(int i=0;i<values.length;i+=2)map.put((String)values[i],values[i+1]);return map;}
    private static String render(Configuration config,String id,Object params){var bound=config.getMappedStatement(id).getBoundSql(params);String query=bound.getSql();var meta=config.newMetaObject(params);for(var mapping:bound.getParameterMappings()){String name=mapping.getProperty();Object value=bound.hasAdditionalParameter(name)?bound.getAdditionalParameter(name):meta.getValue(name);int marker=query.indexOf('?');if(marker<0)throw new AssertionError("BoundSql参数不符: "+id);query=query.substring(0,marker)+literal(value)+query.substring(marker+1);}if(query.contains("?"))throw new AssertionError("BoundSql参数未绑定: "+id);return query;}
    private static void check(StringBuilder sql,String query,String expected,String label){checks++;sql.append("DO $probe$ BEGIN IF (").append(query).append(") IS DISTINCT FROM ").append(expected).append(" THEN RAISE EXCEPTION ").append(literal("KNOWLEDGE_VECTOR_SQL_FAILED "+label)).append("; END IF; END $probe$;\n");}
    private static String staleCas(String update,String label){checks++;return "DO $probe$ DECLARE n integer; BEGIN "+update+"; GET DIAGNOSTICS n = ROW_COUNT; IF n <> 0 THEN RAISE EXCEPTION "+literal("KNOWLEDGE_VECTOR_SQL_FAILED "+label)+"; END IF; END $probe$;\n";}
    private static String literal(Object value){if(value==null)return "NULL";if(value instanceof Number||value instanceof Boolean)return value.toString();return "'"+value.toString().replace("'","''")+"'";}
    private static String createTable(String source,String table){String marker="CREATE TABLE "+table+" (";int start=source.indexOf(marker);if(start<0)throw new IllegalStateException("DDL缺少表: "+table);int depth=0;for(int i=source.indexOf('(',start);i<source.length();i++){char c=source.charAt(i);if(c=='(')depth++;if(c==')'&&--depth==0)return source.substring(start,i+1);}throw new IllegalStateException("DDL表定义未闭合: "+table);}
}
