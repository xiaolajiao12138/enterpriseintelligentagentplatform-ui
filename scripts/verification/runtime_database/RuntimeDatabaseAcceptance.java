import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.*;
import com.shenzhenenergy.newplatform.identity.*;
import com.shenzhenenergy.newplatform.knowledge.*;
import com.shenzhenenergy.newplatform.knowledge.storage.*;
import com.shenzhenenergy.newplatform.capabilities.*;
import com.shenzhenenergy.newplatform.operations.AuditChainService;
import com.shenzhenenergy.newplatform.operations.ManagementAudit;
import com.shenzhenenergy.newplatform.operations.OperationAuditService;
import com.shenzhenenergy.newplatform.operations.RetentionService;
import com.shenzhenenergy.newplatform.operations.AuditChainService;
import com.shenzhenenergy.newplatform.operations.OperationAuditService;
import com.shenzhenenergy.newplatform.persistence.assets.AssetData;
import com.shenzhenenergy.newplatform.persistence.files.FileData;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeData;
import com.shenzhenenergy.newplatform.persistence.operations.OperationsData;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeData;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import com.shenzhenenergy.newplatform.persistence.storage.ContentData;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.sql.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.zip.*;
import javax.sql.DataSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** 合成数据的真实数据库/领域服务验收；AccessService替身不构成鉴权测试。 */
public final class RuntimeDatabaseAcceptance {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<Map<String,Object>> CHECKS = new ArrayList<>();
    private static int passed, failed;
    private static final Actor ACTOR = new Actor("acceptance-user", "Acceptance", List.of(), List.of("ADMIN", "BUILDER"));
    private static final byte[] BODY = "database attachment synthetic 正文".getBytes(StandardCharsets.UTF_8);
    private static final String SECRET = "synthetic-database-credential-value";
    private static ContentData content;
    private static AssetData assets;
    private static JdbcTemplate jdbc;
    private static PersistenceSupport support;
    private static OperationAuditService audit;
    private static FileService files;
    private static Path output, runtimeA, runtimeB;
    private static AccessService access;

    @FunctionalInterface private interface Probe { void run() throws Exception; }
    private static void check(String name, boolean value) {
        CHECKS.add(Map.of("name",name,"passed",value));
        if(value)passed++;else failed++;
        System.out.println((value?"PASS ":"FAIL ")+name);
    }
    private static void group(String name, Probe work) {
        try{work.run();}catch(Throwable error){
            failed++;String code=error instanceof ApiException api?api.code():error.getClass().getSimpleName();
            CHECKS.add(Map.of("name",name,"passed",false,"errorType",code));
            System.out.println("FAIL "+name+" errorType="+code);
            if(System.getenv("RUNTIME_TEST_DB_URL").contains(":19429/"))try(var writer=new PrintWriter(output.resolve("failure-"+CHECKS.size()+".log").toFile())){error.printStackTrace(writer);}catch(IOException ignored){}
        }
    }
    private static boolean denied(Probe action,int status,String code) throws Exception {
        try{action.run();return false;}catch(ApiException error){return error.status()==status&&error.code().equals(code);}
    }
    private static String hash(byte[] bytes) throws Exception {return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}
    private static Map<String,Object> map(Object input){return JSON.convertValue(input,new com.fasterxml.jackson.core.type.TypeReference<LinkedHashMap<String,Object>>(){});}
    private static String text(Map<String,Object> map,String key){return Objects.toString(map.get(key),"");}
    private static boolean empty(Path path) throws IOException {try(var walk=Files.walk(path)){return walk.noneMatch(Files::isRegularFile);}}
    private static FileStorageService storage(SecretService secrets,Path directory,String backend){return new FileStorageService(content,secrets,directory.toString(),backend,"","us-east-1","","",true,"","");}
    private static FileService files(Path directory,FileStorageService storage) {
        FileData data=context.getBean(FileData.class);KnowledgeData knowledge=context.getBean(KnowledgeData.class);
        var catalog=new PersonalFileCatalog(data,support,access,knowledge,context.getBean(RuntimeData.class),assets);
        return new FileService(data,support,access,directory.toString(),67108864L,storage,catalog,knowledge);
    }
    private static AnnotationConfigApplicationContext context;

    public static void main(String[] args) throws Exception {
        output=Path.of(System.getenv("RUNTIME_TEST_OUTPUT"));runtimeA=Files.createDirectories(output.resolve("runtime-a"));runtimeB=Files.createDirectories(output.resolve("runtime-b"));
        try {
            var source=new DriverManagerDataSource(System.getenv("RUNTIME_TEST_DB_URL"),System.getenv("RUNTIME_TEST_DB_USER"),System.getenv("RUNTIME_TEST_DB_PASSWORD"));
            jdbc=new JdbcTemplate(source);
            check("连接严格处于隔离schema",System.getenv("RUNTIME_TEST_SCHEMA").equals(jdbc.queryForObject("select current_schema()",String.class)));
            context=new AnnotationConfigApplicationContext();
            context.registerBean(DataSource.class,()->source);
            context.registerBean(org.springframework.transaction.PlatformTransactionManager.class,()->new DataSourceTransactionManager(source));
            context.register(PersistenceConfiguration.class,PersistenceSupport.class);
            context.scan("com.shenzhenenergy.newplatform.persistence");context.refresh();
            content=context.getBean(ContentData.class);assets=context.getBean(AssetData.class);support=context.getBean(PersistenceSupport.class);
            audit = new OperationAuditService(new AuditChainService(context.getBean(OperationsData.class), support,
                    context.getBean(org.springframework.transaction.PlatformTransactionManager.class)), support);
            access=new AccessService(null,assets,null,null){
                @Override public void require(Actor actor,String resource,String action){}
                @Override public void requireUse(ExecutionScope scope,String resource){}
                @Override public void requireOwner(Actor actor,String owner){}
            };
            jdbc.update("insert into iam_principal(id,principal_type,created_at,updated_at) values (?,'USER',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",ACTOR.userId());
            jdbc.update("insert into iam_user(id,display_name,enabled,source_present,created_at,updated_at) values (?, 'Acceptance',true,true,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",ACTOR.userId());
            var key=Base64.getEncoder().encodeToString(new byte[32]);var secrets=new SecretService(content,key);
            var storage=storage(secrets,runtimeA,"database");files=files(runtimeA,storage);
            group("凭证",()->credentials(secrets,key));
            group("正文事务与完整性",RuntimeDatabaseAcceptance::contentChecks);
            group("附件",()->attachments(secrets,storage));
            group("Skill",RuntimeDatabaseAcceptance::skills);
            group("Script与stdio入口生命周期",RuntimeDatabaseAcceptance::scripts);
            group("归档",RuntimeDatabaseAcceptance::archives);
            check("第二runtime无持久正文文件",empty(runtimeB));
            check("原runtime无config凭证或files正文",!Files.exists(runtimeA.resolve("config"))&&!Files.exists(runtimeA.resolve("files"))&&!Files.exists(runtimeA.resolve("archives"))&&!Files.exists(runtimeA.resolve("skills"))&&!Files.exists(runtimeA.resolve("scripts")));
        }catch(Throwable error){failed++;CHECKS.add(Map.of("name","setup","passed",false,"errorType",error.getClass().getSimpleName()));System.out.println("FAIL setup errorType="+error.getClass().getSimpleName());if(System.getenv("RUNTIME_TEST_DB_URL").contains(":19429/"))try(var writer=new PrintWriter(output.resolve("failure-setup.log").toFile())){error.printStackTrace(writer);}}
        finally{if(context!=null)context.close();}
        JSON.writerWithDefaultPrettyPrinter().writeValue(output.resolve("checks.json").toFile(),Map.of("passed",passed,"failed",failed,"checks",CHECKS,"authenticationTested",false));
        System.out.println("RUNTIME_DATABASE_RESULT passed="+passed+" failed="+failed);
        if(failed>0)System.exit(1);
    }

    private static void credentials(SecretService secrets,String key) throws Exception {
        check("保存前两runtime目录均为空",empty(runtimeA)&&empty(runtimeB));
        secrets.save("acceptance.credential",SECRET);
        check("凭证数据库保存后runtime仍为空",empty(runtimeA)&&empty(runtimeB));
        var second=new SecretService(content,key);
        check("DB引用读数据库凭证",SECRET.equals(second.resolve("DB:acceptance.credential")));
        check("裸凭证引用明确拒绝",denied(()->second.resolve("acceptance.credential"),400,"INVALID_CREDENTIAL_REF"));
        check("旧FILE凭证引用明确拒绝",denied(()->second.resolve("FILE:acceptance.credential"),400,"INVALID_CREDENTIAL_REF"));
        check("ENV凭证引用明确拒绝",denied(()->second.resolve("ENV:RUNTIME_DATABASE_ACCEPTANCE_ENV"),400,"INVALID_CREDENTIAL_REF"));
        check("凭证列表仅键名",second.names().contains("acceptance.credential"));
        String encrypted=jdbc.queryForObject("select encrypted_value from platform_credential where name=?",String.class,"acceptance.credential");
        check("数据库凭证为GCM密文",encrypted.startsWith("v1:")&&!encrypted.contains(SECRET));
        byte[] wrong=new byte[32];wrong[0]=1;
        check("错误主密钥拒绝解密",denied(()->new SecretService(content,Base64.getEncoder().encodeToString(wrong)).resolve("DB:acceptance.credential"),500,"SECRET_DECRYPTION_FAILED"));
        byte[] damaged=Base64.getDecoder().decode(encrypted.substring(3));damaged[damaged.length-1]^=1;
        jdbc.update("update platform_credential set encrypted_value=? where name=?","v1:"+Base64.getEncoder().encodeToString(damaged),"acceptance.credential");
        check("篡改凭证拒绝解密",denied(()->second.resolve("DB:acceptance.credential"),500,"SECRET_DECRYPTION_FAILED"));
        jdbc.update("update platform_credential set encrypted_value=? where name=?",encrypted,"acceptance.credential");
        check("缺失DB凭证返回424",denied(()->second.resolve("DB:missing.credential"),424,"DEPENDENCY_NOT_CONFIGURED"));
    }

    private static void contentChecks() throws Exception {
        content.create("script","fixed-version",BODY);content.create("script","fixed-version",BODY);
        check("同字节正文重复写入幂等",Arrays.equals(BODY,content.require("script","fixed-version")));
        check("固定版本不同正文返回409",denied(()->content.create("script","fixed-version",new byte[]{9}),409,"CONTENT_CONFLICT"));
        check("冲突后原文保持不变",Arrays.equals(BODY,content.require("script","fixed-version")));
        content.create("script","corruption-probe",BODY);
        jdbc.update("update platform_binary_content set sha256=? where category='script' and content_key='corruption-probe'","0".repeat(64));
        check("DB内部摘要损坏拒绝读取",denied(()->content.require("script","corruption-probe"),500,"CONTENT_INTEGRITY_FAILED"));
        try{support.locked("acceptance-rollback",()->{content.create("script","rolled-back",BODY);content.saveCredential("rollback.credential","synthetic-encrypted-placeholder");throw new IllegalStateException("synthetic rollback");});}catch(IllegalStateException expected){}
        check("正文事务回滚",content.find("script","rolled-back").isEmpty());
        check("凭证事务回滚",content.findCredential("rollback.credential").isEmpty());
    }

    private static void attachments(SecretService secrets,FileStorageService storage) throws Exception {
        var uploaded=files.upload(ACTOR,"acceptance.txt",BODY);String id=text(uploaded,"id");
        check("真实FileService上传保存数据库正文",Arrays.equals(BODY,content.require("file",id)));
        check("附件默认backend为database","database".equals(files.entry(id).storage().backend()));
        Path path;try(var opened=files.openReadable(ACTOR,id)){path=opened.path();check("附件上传后真实读回",Arrays.equals(BODY,Files.readAllBytes(path)));}
        check("附件读取关闭即删除副本",!Files.exists(path));
        var secondStorage=storage(secrets,runtimeB,"database");var secondFiles=files(runtimeB,secondStorage);
        try(var opened=secondFiles.openReadable(ACTOR,id)){check("更换空runtime仍可读取附件",Arrays.equals(BODY,Files.readAllBytes(opened.path())));}
        var legacy=new StorageReference("local","","","",id,false,"","");
        check("旧local引用明确拒绝",denied(()->secondStorage.open(legacy,BODY.length,hash(BODY)),400,"VALIDATION_FAILED"));
        check("旧local默认后端明确拒绝",denied(()->storage(secrets,runtimeB,"local"),400,"VALIDATION_FAILED"));
        check("附件元数据错误摘要拒绝",denied(()->secondStorage.open(StorageReference.database(id),BODY.length,"0".repeat(64)),502,"FILE_INTEGRITY_FAILED"));
        check("附件元数据错误大小拒绝",denied(()->secondStorage.open(StorageReference.database(id),BODY.length+1,hash(BODY)),502,"FILE_INTEGRITY_FAILED"));
        var missing=new LinkedHashMap<>(support.map(files.entry(id)));missing.remove("storage");missing.put("id","missing-storage");
        check("领域文件缺失storage明确拒绝",denied(()->context.getBean(FileData.class).createFile("missing-storage",ACTOR.userId(),"",missing),400,"VALIDATION_FAILED"));
    }

    private static void resource(String id,String type){assets.createResource(id,ACTOR.userId(),id,Map.of("id",id,"name",id,"type",type,"status","DRAFT","config",Map.of()));}
    private static ExecutionScope scope(String id,String run){return new ExecutionScope(ACTOR,run,id,Map.of(id,assets.getResource(id).data()));}
    private static byte[] zip(Map<String,byte[]> entries) throws Exception {var output=new ByteArrayOutputStream();try(var zip=new ZipOutputStream(output)){for(var entry:entries.entrySet()){zip.putNextEntry(new ZipEntry(entry.getKey()));zip.write(entry.getValue());zip.closeEntry();}}return output.toByteArray();}

    private static void skills() throws Exception {
        String id="acceptance-skill";resource(id,"SKILL");
        byte[] manifest="---\nname: acceptance-skill\ndescription: database acceptance fixture\n---\nRead resources from this skill.\n".getBytes(StandardCharsets.UTF_8);
        byte[] binary={0,(byte)255,4,3,0,2};byte[] text="文本资源\n".getBytes(StandardCharsets.UTF_8);
        byte[] original=zip(Map.of("fixture/SKILL.md",manifest,"fixture/data/info.txt",text,"fixture/data/binary.bin",binary));
        var service=new SkillService(assets,access,content,files,audit);var imported=service.importZip(ACTOR,original,Map.of("resourceId",id));
        check("Skill原ZIP下载逐字节一致",Arrays.equals(original,service.packageBytes(ACTOR,id)));
        String version=text(map(imported.get("version")),"id");
        check("Skill文本和二进制存入数据库",Arrays.equals(binary,content.require("skill",version+"/data/binary.bin"))&&Arrays.equals(text,content.require("skill",version+"/data/info.txt")));
        var databaseOnly=new SkillService(assets,access,content,files,audit);
        var repository=databaseOnly.repository(scope(id,"acceptance-skill-run"));var skill=repository.getAllSkills().getFirst();
        Path origin=skill.getOriginDir().orElseThrow();
        check("DB-only Skill原生originDir包含文本",Arrays.equals(text,Files.readAllBytes(origin.resolve("data/info.txt"))));
        check("DB-only Skill原生originDir保留二进制",Arrays.equals(binary,Files.readAllBytes(origin.resolve("data/binary.bin"))));
        check("Skill原生manifest源自数据库",Arrays.equals(manifest,Files.readAllBytes(origin.resolve("SKILL.md"))));
        files.cleanupWorkingDirectory("acceptance-skill-run");check("Run清理删除Skill临时正文",!Files.exists(origin));
        byte[] bad=zip(Map.of("SKILL.md",manifest,"../escape.bin",binary));
        check("Skill非法路径导入拒绝",denied(()->service.importZip(ACTOR,bad,Map.of("resourceId",id)),422,"VALIDATION_FAILED"));
        check("Skill导入无永久runtime包",!Files.exists(runtimeA.resolve("skills")));
    }

    private static void scripts() throws Exception {
        String id="acceptance-script";resource(id,"SCRIPT");var service=new ScriptService(assets,access,files,content,audit);
        byte[] source="import json,sys\nargs=json.loads(sys.argv[1])\nprint(json.dumps({'echo':args['value']}))\n".getBytes(StandardCharsets.UTF_8);
        var schema=Map.of("type","object","properties",Map.of("value",Map.of("type","string")),"required",List.of("value"),"additionalProperties",false);
        var uploaded=service.createVersion(ACTOR,id,source,Map.of("interpreter","python3","argumentsSchema",schema));var version=map(uploaded.get("version"));
        check("Script上传保存数据库正文",Arrays.equals(source,content.require("script",text(version,"path"))));
        var dbOnly=new ScriptService(assets,access,files,content,audit);
        var result=dbOnly.execute(scope(id,"acceptance-script-run"),id,Map.of("scriptVersionId",version.get("id"),"timeoutSeconds",10),Map.of("value","database-only"));
        check("DB-only Script真实解释器执行","database-only".equals(result.get("echo")));
        Path entry;try(var lease=dbOnly.materialize(version)){entry=lease.entry();check("stdio入口物化来自数据库",Arrays.equals(source,Files.readAllBytes(entry)));}
        check("stdio入口句柄关闭删除脚本",!Files.exists(entry));
        var incorrect=new LinkedHashMap<>(version);incorrect.put("sha256","0".repeat(64));
        check("stdio入口元数据错误摘要拒绝",denied(()->dbOnly.materialize(incorrect),409,"SCRIPT_INTEGRITY_FAILED"));
        var missing=new LinkedHashMap<>(version);missing.put("path","missing/main.py");
        check("stdio入口缺失正文拒绝",denied(()->dbOnly.materialize(missing),404,"CONTENT_NOT_FOUND"));
        var failSource="import sys\nsys.exit(7)\n".getBytes(StandardCharsets.UTF_8);var failVersion=map(service.createVersion(ACTOR,id,failSource,Map.of("interpreter","python3","argumentsSchema",schema)).get("version"));
        check("Script执行失败报告真实错误",denied(()->dbOnly.execute(scope(id,"acceptance-script-failed"),id,Map.of("scriptVersionId",failVersion.get("id")),Map.of("value","x")),502,"SCRIPT_FAILED"));
        try(var listing=Files.list(Path.of(System.getProperty("java.io.tmpdir")))){check("成功与失败执行均释放脚本临时入口",listing.noneMatch(p->p.getFileName().toString().startsWith("platform-script-")));}
        files.cleanupWorkingDirectory("acceptance-script-run");files.cleanupWorkingDirectory("acceptance-script-failed");
        check("脚本执行无永久runtime脚本",!Files.exists(runtimeA.resolve("scripts")));
    }

    private static void archives() throws Exception {
        var operations=context.getBean(OperationsData.class);
        operations.createAudit("acceptance-audit",ACTOR.userId(),"",Map.of("action","ACCEPTANCE","timestamp","2020-01-01T00:00:00Z","details",Map.of()));
        var audit=new ManagementAudit(new OperationAuditService(new AuditChainService(operations,support,context.getBean(org.springframework.transaction.PlatformTransactionManager.class)),support));
        var retention=new RetentionService(operations,context.getBean(RuntimeData.class),context.getBean(FileData.class),context.getBean(KnowledgeData.class),support,content,context.getBean(ObjectMapper.class),audit,0,0,0,0,1);
        try {
            var first=retention.archive(ACTOR).get(30,TimeUnit.SECONDS);check("归档真实旧审计写入成功",first.archived()==1&&first.failed()==0);
            var metadata=operations.listArchives().getFirst();String key=text(metadata.data(),"path");byte[] bytes=content.require("archive",key);
            check("归档正文存数据库且摘要一致",hash(bytes).equals(metadata.data().get("sha256"))&&new String(bytes,StandardCharsets.UTF_8).contains("acceptance-audit"));
            var second=retention.archive(ACTOR).get(30,TimeUnit.SECONDS);check("已有归档清单从数据库核验正文",second.existing()==1&&second.failed()==0);
            check("归档无runtime本地json文件",!Files.exists(runtimeA.resolve("archives"))&&!Files.exists(runtimeB.resolve("archives")));
        }finally{retention.close();}
    }
}
