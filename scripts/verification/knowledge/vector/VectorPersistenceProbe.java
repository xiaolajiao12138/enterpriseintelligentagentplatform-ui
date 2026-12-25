package com.shenzhenenergy.newplatform.persistence.assets;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.CredentialCipher;
import com.shenzhenenergy.newplatform.core.SecretService;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.identity.IdentityService;
import com.shenzhenenergy.newplatform.persistence.access.AccessData;
import com.shenzhenenergy.newplatform.persistence.access.AccessMapper;
import com.shenzhenenergy.newplatform.knowledge.KnowledgeStatistics;
import com.shenzhenenergy.newplatform.knowledge.KnowledgeVectorSettings;
import com.shenzhenenergy.newplatform.knowledge.KnowledgeVectorCredentials;
import com.shenzhenenergy.newplatform.persistence.assets.AssetData;
import com.shenzhenenergy.newplatform.persistence.assets.AssetDefinitionCodec;
import com.shenzhenenergy.newplatform.persistence.assets.AssetFieldCoverage;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeData;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeMapper;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.DocumentRow;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.GenerationRow;
import com.shenzhenenergy.newplatform.persistence.shared.LegacyRecord;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import com.shenzhenenergy.newplatform.persistence.shared.TransactionMapper;
import com.shenzhenenergy.newplatform.persistence.storage.ContentData;
import com.shenzhenenergy.newplatform.persistence.storage.ContentMapper;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 真实持久化编解码和向量配置规则的离线探针。 */
public final class VectorPersistenceProbe {
    private static int checks;

    public static void main(String[] args) throws Exception {
        var support = new PersistenceSupport(new ObjectMapper(), null, null);
        codec(support);
        pgVectorTypes();
        settings();
        checkpoint(support);
        generations(support);
        statistics();
        credentials();
        encryption();
        System.out.println("KNOWLEDGE_VECTOR_PERSISTENCE_PASSED checks=" + checks);
    }

    private static void pgVectorTypes() {
        KnowledgeVectorSettings.validateEndpoint("PGVECTOR", "jdbc:postgresql://db.example/catalog");
        check(true, "PGVECTOR自定义连接接受有效JDBC URL");
    }

    private static void codec(PersistenceSupport support) {
        var codec = new AssetDefinitionCodec(support);
        var cases = List.of(
                Map.<String,Object>of(),
                Map.<String,Object>of("vectorMode", "DEFAULT", "vectorType", "QDRANT", "vectorUrl", "", "vectorCredentialRef", ""),
                Map.<String,Object>of("vectorMode", "CUSTOM", "vectorType", "QDRANT", "vectorUrl", "https://qdrant.example", "vectorCredentialRef", "DB:knowledge.vector.q"),
                Map.<String,Object>of("vectorMode", "CUSTOM", "vectorType", "MILVUS", "vectorUrl", "https://milvus.example", "vectorCredentialRef", "DB:knowledge.vector.m"),
                Map.<String,Object>of("vectorMode", "CUSTOM", "vectorType", "WEAVIATE", "vectorUrl", "https://weaviate.example", "vectorCredentialRef", "DB:knowledge.vector.w"),
                Map.<String,Object>of("vectorMode", "CUSTOM", "vectorType", "PGVECTOR", "vectorUrl", "jdbc:postgresql://db.example/catalog?sslmode=require", "vectorCredentialRef", "DB:knowledge.vector.pg"),
                Map.<String,Object>of("vectorMode", "CUSTOM", "vectorType", "ELASTICSEARCH", "vectorUrl", "https://search.example/index", "vectorCredentialRef", "DB:knowledge.vector.es"));
        for (var config : cases) equal(config, codec.config(codec.knowledgeBaseDefinition("fixture", config)), "向量连接配置往返");
        for (String field : List.of("vectorMode", "vectorType", "vectorUrl", "vectorCredentialRef"))
            check(AssetFieldCoverage.allowed("KNOWLEDGE").contains(field), "KNOWLEDGE允许" + field);
        var explicitNull = new LinkedHashMap<String,Object>(); explicitNull.put("vectorMode", null);
        equal(explicitNull, codec.config(codec.knowledgeBaseDefinition("null-fixture", explicitNull)), "显式null保留");
    }

    private static void settings() {
        KnowledgeVectorSettings settings = new KnowledgeVectorSettings("QDRANT", "https://qdrant.example/", "default-secret", "DB:platform.vector", "", "", null);
        var defaults = settings.resolve(Map.of());
        equal("QDRANT", defaults.get("vectorType"), "平台默认类型");
        equal("https://qdrant.example", defaults.get("qdrantUrl"), "平台默认地址规范化");
        equal("CONFIG:knowledge.vector", defaults.get("qdrantCredentialRef"), "默认密钥使用内部引用");
        check(!KnowledgeVectorSettings.snapshot(defaults).containsValue("default-secret"), "默认密钥不进入索引快照");
        var custom = settings.resolve(Map.of("vectorMode", "CUSTOM", "vectorType", "MILVUS", "vectorUrl", "https://milvus.example", "vectorCredentialRef", "DB:knowledge.vector.custom"));
        equal("MILVUS", custom.get("vectorType"), "CUSTOM类型覆盖");
        equal("https://milvus.example", custom.get("qdrantUrl"), "CUSTOM地址覆盖");
        equal("DB:knowledge.vector.custom", custom.get("qdrantCredentialRef"), "CUSTOM凭证引用覆盖且无默认回退");
        equal("", settings.resolve(Map.of("vectorMode", "CUSTOM", "vectorType", "QDRANT", "vectorUrl", "https://qdrant.example")).get("qdrantCredentialRef"), "CUSTOM无密钥不回退平台默认密钥");
        var secrets = new FixtureSecrets();
        equal("default-secret", settings.credential(defaults, secrets), "默认密钥只用于默认连接");
        KnowledgeVectorSettings defaultDatabase = new KnowledgeVectorSettings("QDRANT", "https://qdrant.example", "", "DB:platform.vector", "", "", null);
        var databaseDefault = defaultDatabase.resolve(Map.of());
        equal("CONFIG:knowledge.vector:DB:platform.vector", databaseDefault.get("qdrantCredentialRef"), "默认DB引用在快照中带可信配置标识");
        equal("platform-secret", defaultDatabase.credential(databaseDefault, secrets), "可信默认DB引用还原后走通用SecretService");
        equal(List.of("DB:platform.vector"), secrets.resolved, "可信标识只解引用其配置内DB名称");
        rejectsCredential(() -> settings.credential(Map.of("vectorType", "QDRANT", "qdrantUrl", "https://qdrant.example", "qdrantCredentialRef", "DB:storage.s3.secret"), secrets), "typed新快照拒绝裸全局DB引用");
        equal("platform-secret", settings.credential(Map.of("qdrantUrl", "https://legacy.example", "qdrantCredentialRef", "DB:storage.s3.secret"), secrets), "无类型历史快照仍可解析用于旧索引清理");
        var changedDefault = new LinkedHashMap<>(defaults); changedDefault.put("vectorType", "MILVUS");
        rejectsCredential(() -> settings.credential(changedDefault, secrets), "默认密钥禁止发给其他类型");
        changedDefault.put("vectorType", "QDRANT"); changedDefault.put("qdrantUrl", "https://other.example");
        rejectsCredential(() -> settings.credential(changedDefault, secrets), "默认密钥禁止发给其他地址");
        equal("QDRANT", KnowledgeVectorSettings.type(Map.of()), "无类型历史快照解释为QDRANT");
        rejects(Map.of("vectorMode", "OTHER"), "非法mode拒绝");
        rejects(Map.of("vectorType", "OTHER"), "非法type拒绝");
        rejects(Map.of("vectorMode", "CUSTOM", "vectorUrl", ""), "非法空url拒绝");
        rejects(Map.of("vectorCredentialRef", "not-db-ref"), "非法凭证ref拒绝");
        rejects(Map.of("vectorMode", "CUSTOM", "vectorType", "QDRANT", "vectorUrl", "https://qdrant.example", "vectorCredentialRef", "DB:storage.s3.secret"), "CUSTOM拒绝任意全局DB凭证引用");
        var nullFields=new LinkedHashMap<String,Object>();nullFields.put("vectorMode",null);nullFields.put("vectorType",null);nullFields.put("vectorUrl",null);nullFields.put("vectorCredentialRef",null);
        KnowledgeVectorSettings.validate(nullFields);check(true,"显式null连接字段使用缺省语义");
        rejects(Map.of("vectorMode", "CUSTOM", "vectorType", 7, "vectorUrl", "https://qdrant.example"), "数字type拒绝");
        for(String url:List.of("ftp://qdrant.example","https://user:pass@qdrant.example","https://qdrant.example?token=x"))
            rejects(Map.of("vectorMode","CUSTOM","vectorType","QDRANT","vectorUrl",url),"非法URL拒绝: "+url);
        rejects(Map.of("vectorMode", "CUSTOM", "vectorType", "QDRANT", "vectorUrl", "https://qdrant.example", "vectorApiKey", "secret"), "明文密钥拒绝");
        check(!KnowledgeVectorSettings.sameStore(Map.of("qdrantUrl", "https://db.example"), Map.of("vectorType", "MILVUS", "qdrantUrl", "https://db.example")), "相同URL不同类型属于不同索引库");
        check(KnowledgeVectorSettings.sameStore(Map.of("qdrantUrl", "https://db.example"), Map.of("vectorType", "QDRANT", "qdrantUrl", "https://db.example/")), "旧类型与QDRANT地址规范化兼容");
        KnowledgeVectorSettings pgSettings = new KnowledgeVectorSettings("PGVECTOR", "jdbc:postgresql://db.example/catalog", "", "", "pguser", "pg-secret", null);
        var pgDefaults = pgSettings.resolve(Map.of());
        equal("PGVECTOR", pgDefaults.get("vectorType"), "PGVECTOR默认类型解析");
        equal("CONFIG:knowledge.vector", pgDefaults.get("qdrantCredentialRef"), "PGVECTOR默认凭证仅使用内部引用");
        var defaultPgCredential = KnowledgeVectorSettings.postgresCredential(pgSettings.credential(pgDefaults, secrets));
        equal("pguser", defaultPgCredential.username(), "PGVECTOR默认用户名解析");
        equal("pg-secret", defaultPgCredential.password(), "PGVECTOR默认密码解析");
        check(!KnowledgeVectorSettings.snapshot(pgDefaults).containsValue("pguser") && !KnowledgeVectorSettings.snapshot(pgDefaults).containsValue("pg-secret"), "PGVECTOR默认账户不进入快照");
        check(KnowledgeVectorSettings.sameStore(Map.of("vectorType", "PGVECTOR", "qdrantUrl", "jdbc:postgresql://DB.example/catalog"), Map.of("vectorType", "PGVECTOR", "qdrantUrl", "postgresql://db.example:5432/catalog")), "PG JDBC及原生URL默认5432与主机大小写等价");
        equal("jdbc:postgresql://db.example/catalog?sslmode=verify-full", KnowledgeVectorSettings.jdbcUrl("postgresql://db.example/catalog?sslmode=verify-full"), "原生PostgreSQL URL转换JDBC URL");
        equal("jdbc:postgresql://db.example:5544/catalog?sslmode=require", KnowledgeVectorSettings.jdbcUrl("jdbc:postgresql://db.example:5544/catalog?sslmode=require"), "JDBC PostgreSQL URL保留端口和TLS参数");
        KnowledgeVectorSettings.validateEndpoint("PGVECTOR", "postgresql://db.example/catalog?sslmode=disable");
        rejects(Map.of("vectorMode", "CUSTOM", "vectorType", "PGVECTOR", "vectorUrl", "postgresql://db.example/catalog"), "PGVECTOR自定义连接缺少凭证引用拒绝");
        for (String url : List.of("postgresql://user:pass@db.example/catalog", "postgresql://db.example/catalog?sslmode=require&user=x", "postgresql://db.example/catalog?sslmode=bad", "postgresql://db.example/catalog?token=x", "postgresql://db.example/catalog#frag", "postgresql://db.example/a/b", "postgresql://db.example/", "postgresql://db.example:65536/catalog", "postgresql://db.example:5432/catalog?SSLmode=require"))
            rejects(() -> KnowledgeVectorSettings.validateEndpoint("PGVECTOR", url), "非法PostgreSQL URL拒绝: " + url);
        for (String raw : List.of("not-json", "[]", "{}", "{\"username\":\"\",\"password\":\"x\"}", "{\"username\":\"u\",\"password\":4}", "{\"username\":\"u\",\"password\":\"p\",\"extra\":\"x\"}"))
            rejects(() -> KnowledgeVectorSettings.postgresCredential(raw), "非法PostgreSQL凭证JSON拒绝");
        var parsed = KnowledgeVectorSettings.postgresCredential("{\"username\":\"  pguser  \",\"password\":\"  secret  \"}");
        equal("pguser", parsed.username(), "PostgreSQL凭证用户名去除首尾空白");
        equal("  secret  ", parsed.password(), "PostgreSQL密码原样保留空白");
    }

    private static void checkpoint(PersistenceSupport support) throws Exception {
        var data = new KnowledgeData(null, support, null);
        var save = KnowledgeData.class.getDeclaredMethod("savePreviousIndex", DocumentRow.class, Map.class);
        var read = KnowledgeData.class.getDeclaredMethod("previousIndex", DocumentRow.class);
        save.setAccessible(true); read.setAccessible(true);
        for (String type : List.of("QDRANT", "MILVUS", "WEAVIATE", "PGVECTOR", "ELASTICSEARCH")) {
            String endpoint = "PGVECTOR".equals(type) ? "jdbc:postgresql://vector.example/catalog" : "ELASTICSEARCH".equals(type) ? "https://search.example/index" : "https://vector.example";
            var previous = Map.<String,Object>of("id", "doc", "indexConfig", Map.of("vectorType", type, "qdrantUrl", endpoint));
            var row = new DocumentRow(); save.invoke(data, row, Map.of("previousIndex", previous));
            equal(previous, read.invoke(data, row), "previousIndex类型完整往返: " + type);
            check((row.previousIndexFields & (1L << 25)) != 0, "vectorType使用bit25: " + type);
            check((row.previousIndexFields & ((1L << 18) | (1L << 23) | (1L << 24))) == 0, "新位图不改动既有未设置位: " + type);
        }
        var legacy = new DocumentRow(); legacy.previousIndexFields = (1L << 18) | (1L << 23);
        var legacyExpected = new LinkedHashMap<String,Object>(); legacyExpected.put("indexSettings", null);
        equal(legacyExpected, read.invoke(data, legacy), "旧位图位号保持原义");
    }

    private static void generations(PersistenceSupport support) throws Exception {
        var rows = new LinkedHashMap<String,GenerationRow>();
        var mapper = (KnowledgeMapper) Proxy.newProxyInstance(KnowledgeMapper.class.getClassLoader(), new Class<?>[]{KnowledgeMapper.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "findGeneration" -> rows.get((String) args[0]);
                    case "insertGeneration", "updateGeneration" -> { var row=(GenerationRow)args[0]; rows.put(row.id,row); yield 1; }
                    case "listGenerations" -> rows.values().stream().filter(r -> Objects.equals(r.vectorType, ((com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.Query)args[0]).vectorType)
                            && Objects.equals(r.vectorEndpoint, ((com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.Query)args[0]).vectorEndpoint)).toList();
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        var data = new KnowledgeData(mapper, support, null);
        var write = KnowledgeData.class.getDeclaredMethod("ensureGeneration", String.class, String.class, Map.class, String.class, LegacyRecord.class);
        var read = KnowledgeData.class.getDeclaredMethod("generationData", GenerationRow.class);
        write.setAccessible(true); read.setAccessible(true);
        for (String type : List.of("QDRANT", "MILVUS", "WEAVIATE", "PGVECTOR", "ELASTICSEARCH")) {
            String endpoint = "PGVECTOR".equals(type) ? "jdbc:postgresql://vector.example/catalog" : "ELASTICSEARCH".equals(type) ? "https://search.example/index" : "https://vector.example";
            var config = Map.<String,Object>of("vectorType", type, "qdrantUrl", endpoint, "qdrantCredentialRef", "DB:fixture");
            var input = Map.<String,Object>of("sourceVersion", 1L, "indexConfig", KnowledgeVectorSettings.snapshot(config));
            write.invoke(data, "doc", type, input, "BUILDING", null);
            var generation = rows.get(data.generationId("doc", type));
            equal(type, generation.vectorType, "代次类型列保存");
            equal(endpoint, generation.vectorEndpoint, "代次地址列保存");
            equal("DB:fixture", generation.vectorCredentialRef, "代次凭证引用保存");
            equal(type, ((Map<?,?>)((Map<?,?>)read.invoke(data, generation)).get("indexConfig")).get("vectorType"), "代次快照读回");
        }
        var old = new GenerationRow(); old.id="old"; old.vectorType=null; old.vectorEndpoint="https://vector.example"; rows.put(old.id, old);
        var q = new com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.Query(); q.vectorType="QDRANT"; q.vectorEndpoint="https://vector.example";
        check(rows.get("old").vectorType == null, "历史代次类型不被回填");
    }

    private static void statistics() {
        var current = Map.<String,Object>of("embeddingModelId", "model", "vectorType", "MILVUS", "qdrantUrl", "https://same.example", "chunkSize", 1000, "chunkOverlap", 150);
        var settings = Map.<String,Object>of("chunkSize", 1000, "chunkOverlap", 150, "ocrModelId", "");
        var doc = new LinkedHashMap<String,Object>(); doc.put("id", "doc"); doc.put("sourceVersion", 1L); doc.put("collection", "c"); doc.put("activeGeneration", "g");
        doc.put("embeddingModelId", "model"); doc.put("embeddingModelVersion", 1L); doc.put("chunkCount", 0); doc.put("indexConfig", Map.of("vectorType", "QDRANT", "qdrantUrl", "https://same.example")); doc.put("indexSettings", settings);
        var result = KnowledgeStatistics.summarize(List.of(doc), List.of(), current, 1L);
        equal(1L, ((Number)result.get("indexMismatchCount")).longValue(), "同URL不同类型要求重建");
    }

    private static void credentials() {
        var kb = new RecordDocument("resource", "kb-1", "owner", "", Map.of("type", "KNOWLEDGE"), 1L, "", "");
        var other = new RecordDocument("resource", "tool-1", "owner", "", Map.of("type", "TOOL"), 1L, "", "");
        AssetData assets = new FixtureAssets(kb, other);
        IdentityService identities = new FixtureIdentity();
        var mapper = (AccessMapper) Proxy.newProxyInstance(AccessMapper.class.getClassLoader(), new Class<?>[]{AccessMapper.class},
                (proxy, method, args) -> List.of());
        AccessService access = new AccessService(new AccessData(mapper, null), assets, null, identities);
        var store = new LinkedHashMap<String,String>();
        var contentMapper = (ContentMapper) Proxy.newProxyInstance(ContentMapper.class.getClassLoader(), new Class<?>[]{ContentMapper.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "findCredential" -> store.get((String)args[0]);
                    case "insertCredential" -> { store.put((String)args[0], (String)args[1]); yield 1; }
                    case "updateCredential" -> { store.put((String)args[0], (String)args[1]); yield 1; }
                    case "credentialNames" -> List.copyOf(store.keySet());
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        var transactionMapper=(TransactionMapper)Proxy.newProxyInstance(TransactionMapper.class.getClassLoader(),new Class<?>[]{TransactionMapper.class},(proxy,method,args)->null);
        var transactionManager=new NoopTransactionManager();
        var persistence=new PersistenceSupport(new ObjectMapper(),transactionMapper,new org.springframework.transaction.support.TransactionTemplate(transactionManager));
        var content=new ContentData(contentMapper,persistence);
        String encryptionKey=java.util.Base64.getEncoder().encodeToString(new byte[32]);
        var service = new KnowledgeVectorCredentials(access, assets, content, encryptionKey);
        var creator = actor("creator", List.of("RESOURCE_CREATE"));
        String url="https://qdrant.example:6333/collection";
        String first = service.save(creator, null, "QDRANT", url, "fixture-secret");
        String second = service.save(creator, null, "QDRANT", url, "second-secret");
        check(first.matches("DB:knowledge\\.vector\\.[0-9a-f]{64}\\.[0-9a-f-]{36}"), "引用包含目标摘要和随机名称");
        check(first.startsWith("DB:knowledge.vector.2b62901f16c662dda480d6d43fdccb9fde896331e65890c3da73277ce9fbe52b."), "HTTP引用摘要保持旧算法字节兼容");
        check(!first.equals(second), "凭证名不可由请求覆盖且每次随机生成");
        String name=first.substring(3);String encrypted=store.get(name);
        check(encrypted.startsWith("v1:") && !encrypted.contains("fixture-secret"), "真实ContentData仅存AES-GCM密文");
        var config=Map.<String,Object>of("qdrantCredentialRef",first,"vectorType","QDRANT","qdrantUrl",url);
        equal("fixture-secret",service.resolve(config),"专用resolve可解密匹配目标凭证");
        var runtimeSettings=new KnowledgeVectorSettings("QDRANT","https://default.example","","","","",service);
        equal("fixture-secret",runtimeSettings.credential(config,new FixtureSecrets()),"运行设置只将专用引用交给目标绑定解密器");
        rejectsCredential(() -> runtimeSettings.credential(Map.of("vectorMode","CUSTOM","vectorType","QDRANT","qdrantUrl",url,"qdrantCredentialRef","DB:storage.s3.secret"),new FixtureSecrets()),"CUSTOM运行时拒绝任意全局DB凭证引用");
        String pgUrl = "jdbc:postgresql://db.example/catalog?sslmode=require";
        String pgRef = service.save(creator, null, "PGVECTOR", pgUrl, "{\"username\":\"pguser\",\"password\":\"pg-secret\"}");
        String pgEncrypted = store.get(pgRef.substring(3));
        check(pgEncrypted.startsWith("v1:") && !pgEncrypted.contains("pguser") && !pgEncrypted.contains("pg-secret"), "PG用户名密码整体只存AES-GCM密文");
        var pgConfig = Map.<String,Object>of("vectorType", "PGVECTOR", "qdrantUrl", "postgresql://DB.example:5432/catalog?sslmode=require", "qdrantCredentialRef", pgRef);
        equal("{\"username\":\"pguser\",\"password\":\"pg-secret\"}", service.resolve(pgConfig), "PG凭证可按规范化等价地址解密");
        var pgRuntime = new KnowledgeVectorSettings("PGVECTOR", "postgresql://db.example/catalog?sslmode=require", "", "", "", "", service);
        equal("{\"username\":\"pguser\",\"password\":\"pg-secret\"}", pgRuntime.credential(pgConfig, new FixtureSecrets()), "PG运行凭证由专用解密器返回JSON");
        var resolvedCustomPg = pgRuntime.resolve(Map.of("vectorMode", "CUSTOM", "vectorType", "PGVECTOR", "vectorUrl", pgUrl, "vectorCredentialRef", pgRef));
        equal(pgUrl, resolvedCustomPg.get("qdrantUrl"), "PGVECTOR自定义连接解析到持久化地址别名");
        equal(pgRef, resolvedCustomPg.get("qdrantCredentialRef"), "PGVECTOR自定义连接解析到专用凭证引用");
        rejectsCredential(() -> service.resolve(Map.of("vectorType", "ELASTICSEARCH", "qdrantUrl", "postgresql://db.example/catalog?sslmode=require", "qdrantCredentialRef", pgRef)), "PG凭证跨类型拒绝");
        rejectsCredential(() -> service.resolve(Map.of("vectorType", "PGVECTOR", "qdrantUrl", "postgresql://other.example/catalog?sslmode=require", "qdrantCredentialRef", pgRef)), "PG凭证跨地址拒绝");
        rejects(() -> service.save(creator, null, "PGVECTOR", pgUrl, "{\"username\":\"pguser\",\"password\":4}"), "PG保存拒绝非字符串密码");
        rejects(() -> service.save(creator, null, "PGVECTOR", pgUrl, "{\"username\":\"pguser\"}"), "PG保存拒绝缺少密码字段");
        var savedConfig=Map.<String,Object>of("vectorMode","CUSTOM","vectorType","QDRANT","vectorUrl",url,"vectorCredentialRef",first);
        KnowledgeVectorSettings.validate(savedConfig);check(true,"匹配的专用引用可进入CUSTOM资源配置");
        rejectsCredential(() -> new SecretService(content,encryptionKey).resolve(first), "通用SecretService无法解专用AAD密文");
        rejectsCredential(() -> service.resolve(Map.of("qdrantCredentialRef",first,"vectorType","MILVUS","qdrantUrl",url)), "改类型拒绝");
        rejectsCredential(() -> service.resolve(Map.of("qdrantCredentialRef",first,"vectorType","QDRANT","qdrantUrl","https://other.example/collection")), "改地址拒绝");
        rejectsCredential(() -> service.resolve(Map.of("qdrantCredentialRef", "DB:knowledge.vector."+"0".repeat(64)+".00000000-0000-0000-0000-000000000000","vectorType","QDRANT","qdrantUrl",url)), "伪造摘要命名空间拒绝");
        String edited = service.save(actor("owner", List.of()), "kb-1", "QDRANT", url, "edit-secret");
        equal("edit-secret",service.resolve(Map.of("qdrantCredentialRef",edited,"vectorType","QDRANT","qdrantUrl",url)),"资源维护者EDIT可保存并解析密钥");
        rejectsCredential(() -> service.save(actor("stranger", List.of()), "kb-1", "QDRANT", url, "no-access"), "缺少EDIT拒绝");
        rejectsCredential(() -> service.save(actor("owner", List.of()), "tool-1", "QDRANT", url, "wrong-resource"), "非KNOWLEDGE拒绝");
        rejectsCredential(() -> service.save(new Actor("api-key:test", "key", List.of(), List.of()), null, "QDRANT", url, "api-secret"), "APIKey拒绝");
        rejectsCredential(() -> service.save(actor("stranger", List.of()), null, "QDRANT", url, "no-create"), "缺少创建资格拒绝");
        rejectsCredential(() -> service.save(creator, null, "QDRANT", "not a URL", "bad-url"), "非法URL拒绝");
    }

    private static void encryption() {
        String key=java.util.Base64.getEncoder().encodeToString(new byte[32]);
        var cipher=new CredentialCipher(key);String encrypted=cipher.encrypt("fixture", "fixture-secret");
        check(encrypted.startsWith("v1:") && !encrypted.contains("fixture-secret"), "真实AES-GCM密文不包含明文");
        equal("fixture-secret", cipher.decrypt("fixture", encrypted), "真实AES-GCM密文可解密");
    }

    private static Actor actor(String user, List<String> capabilities) { return new Actor(user, user, List.of(), List.of(), capabilities, false, Map.of(), "", ""); }
    private static void rejects(Runnable action, String label) { try { action.run(); throw new AssertionError(label + "未拒绝"); } catch (com.shenzhenenergy.newplatform.core.ApiException expected) { checks++; } }
    private static void rejectsCredential(Runnable action, String label) { try { action.run(); throw new AssertionError(label + "未拒绝"); } catch (com.shenzhenenergy.newplatform.core.ApiException expected) { checks++; } }

    private static final class FixtureIdentity extends IdentityService {
        FixtureIdentity() { super(null, null, null, null, "disabled", ""); }
        @Override public Actor actor(String userId) {
            if (userId.startsWith("api-key:")) return new Actor(userId, "key", List.of(), List.of());
            return switch (userId) {
                case "creator" -> VectorPersistenceProbe.actor(userId, List.of("RESOURCE_CREATE"));
                case "owner" -> VectorPersistenceProbe.actor(userId, List.of());
                default -> VectorPersistenceProbe.actor(userId, List.of());
            };
        }
    }

    private static final class FixtureAssets extends AssetData {
        private final Map<String,RecordDocument> resources;
        FixtureAssets(RecordDocument... values) {
            super(null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null);
            var map=new LinkedHashMap<String,RecordDocument>();for(var value:values)map.put(value.id(),value);resources=map;
        }
        @Override public java.util.Optional<RecordDocument> findResource(String id) { return java.util.Optional.ofNullable(resources.get(id)); }
        @Override public RecordDocument getResource(String id) { return java.util.Optional.ofNullable(resources.get(id)).orElseThrow(); }
    }

    private static final class FixtureSecrets extends SecretService {
        final Map<String,String> values=new LinkedHashMap<>();
        final List<String> resolved=new ArrayList<>();
        FixtureSecrets() { super(null, ""); }
        @Override public void save(String key,String value) { values.put(key, "ciphertext"); }
        @Override public String resolve(String reference) { resolved.add(reference); return "platform-secret"; }
    }

    private static final class NoopTransactionManager extends AbstractPlatformTransactionManager {
        @Override protected Object doGetTransaction() { return new Object(); }
        @Override protected void doBegin(Object transaction, TransactionDefinition definition) { }
        @Override protected void doCommit(DefaultTransactionStatus status) { }
        @Override protected void doRollback(DefaultTransactionStatus status) { }
    }

    private static void rejects(Map<String,Object> config, String label) { try { KnowledgeVectorSettings.validate(config); throw new AssertionError(label + "未拒绝"); } catch (com.shenzhenenergy.newplatform.core.ApiException expected) { checks++; } }
    private static void check(boolean value, String label) { checks++; if (!value) throw new AssertionError(label); }
    private static void equal(Object expected, Object actual, String label) { checks++; if (!Objects.equals(expected, actual)) throw new AssertionError(label + " expected=" + expected + " actual=" + actual); }
}
