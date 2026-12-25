// 资源批量读取回归：真实PG9.2只读事务内对照旧单条读取及权限判断，不启动服务或后台任务。
import java.nio.file.*;
import java.util.*;
import java.sql.*;
import java.lang.reflect.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.*;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.reactive.function.client.WebClient;
import com.shenzhenenergy.newplatform.core.*;
import com.shenzhenenergy.newplatform.persistence.shared.*;
import com.shenzhenenergy.newplatform.persistence.identity.*;
import com.shenzhenenergy.newplatform.persistence.assets.*;
import com.shenzhenenergy.newplatform.persistence.access.*;
import com.shenzhenenergy.newplatform.persistence.openapi.*;
import com.shenzhenenergy.newplatform.identity.*;
import com.shenzhenenergy.newplatform.assets.*;
import com.shenzhenenergy.newplatform.openapi.*;

/** 断言仅输出固定标签和计数，不落盘资源配置、提示词、Key或人员资料。 */
class ResourceBatchChecks {
    int passed=0;
    void check(boolean value,String label){if(!value)throw new IllegalStateException(label);passed++;}
}

try {
    var env=System.getenv();var json=new ObjectMapper().findAndRegisterModules();var checks=new ResourceBatchChecks();
    var poolConfig=new HikariConfig();poolConfig.setJdbcUrl(env.get("NEWPLATFORM_DB_URL"));poolConfig.setUsername(env.get("NEWPLATFORM_DB_USER"));poolConfig.setPassword(env.get("NEWPLATFORM_DB_PASSWORD"));poolConfig.setMaximumPoolSize(1);poolConfig.setMinimumIdle(1);poolConfig.setReadOnly(true);poolConfig.setConnectionInitSql("SET default_transaction_read_only=on");
    var pool=new HikariDataSource(poolConfig);
    try {
        var config=new org.apache.ibatis.session.Configuration(new Environment("resource-batch-verify",new SpringManagedTransactionFactory(),pool));config.setMapUnderscoreToCamelCase(true);
        try(var files=Files.walk(Path.of("server/target/classes/mapper"))){for(var file:files.filter(p->p.toString().endsWith(".xml")&&!p.toString().contains("/migration/")).sorted().toList())try(var input=Files.newInputStream(file)){new XMLMapperBuilder(input,config,file.toString(),config.getSqlFragments()).parse();}}
        var sql=new SqlSessionTemplate(new SqlSessionFactoryBuilder().build(config));var transactions=new TransactionTemplate(new DataSourceTransactionManager(pool));transactions.setReadOnly(true);transactions.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);transactions.setTimeout(180);
        var support=new PersistenceSupport(json,sql.getMapper(TransactionMapper.class),transactions);var identity=new IdentityData(sql.getMapper(IdentityMapper.class),support);var grants=new AccessData(sql.getMapper(AccessMapper.class),support);var open=new OpenApiData(sql.getMapper(OpenApiMapper.class),support,identity);var keys=new ApiKeyService(open,identity,grants);
        var constructor=AssetData.class.getConstructors()[0];Object[] arguments=Arrays.stream(constructor.getParameterTypes()).map(type->type.equals(PersistenceSupport.class)?support:sql.getMapper(type)).toArray();var assets=(AssetData)constructor.newInstance(arguments);
        var identities=new IdentityService(identity,new com.shenzhenenergy.newplatform.persistence.role.RoleData(sql.getMapper(com.shenzhenenergy.newplatform.persistence.role.RoleMapper.class),support),"mock","","",WebClient.builder(),"","",null,keys);var access=new AccessService(grants,assets,null,identities);var resources=new ResourceService(assets,grants,identity,access,null,null);
        var oldView=ResourceService.class.getDeclaredMethod("view",Actor.class,RecordDocument.class,boolean.class);oldView.setAccessible(true);
        var report=transactions.execute(status->{
            var result=new LinkedHashMap<String,Object>();var oldResources=assets.listResources();var entries=assets.listResourceEntries(null,null);checks.check(oldResources.size()==entries.size(),"catalog-count");
            int publishedCount=0;Set<String> types=new TreeSet<>();
            for(int i=0;i<entries.size();i++){
                var entry=entries.get(i);var old=oldResources.get(i);types.add(Values.text(old.data(),"type"));checks.check(old.equals(entry.resource()),"draft-projection-and-order");
                var published=assets.findResourceVersion(old.id()+":"+Values.number(old.data(),"publishedVersion",0));checks.check(published.equals(entry.published()),"published-projection-and-fallback");if(published.isPresent())publishedCount++;
            }
            checks.check(types.size()==9,"all-nine-types");checks.check(assets.listResourceEntries(null,List.of()).isEmpty(),"empty-resource-list");
            for(String type:types){var selected=assets.listResourceEntries(type,null).stream().map(ResourceListEntry::resource).toList();checks.check(selected.equals(oldResources.stream().filter(r->type.equals(Values.text(r.data(),"type"))).toList()),"type-filter-and-order");}
            var authors=identity.userNamesByIds(oldResources.stream().map(RecordDocument::ownerId).filter(id->id!=null&&!id.isBlank()).distinct().toList());
            for(var owner:oldResources.stream().map(RecordDocument::ownerId).filter(id->id!=null&&!id.isBlank()).distinct().toList())checks.check(authors.getOrDefault(owner,owner).equals(identity.findUser(owner).map(r->Values.text(r.data(),"name",owner)).orElse(owner)),"author-display-name");
            var users=identity.listUsers().stream().filter(u->Values.bool(u.data(),"enabled",false)).toList();Set<String> selectedUsers=new LinkedHashSet<>();
            for(String id:List.of("admin","builder","alice","bob"))if(users.stream().anyMatch(u->id.equals(u.id())))selectedUsers.add(id);
            // 每种真实角色/组织组合选取一个身份，覆盖无角色、建设者、分配者及组织继承场景。
            Set<String> profiles=new HashSet<>();for(var user:users){String profile=Values.strings(user.data(),"roles")+"/"+Values.strings(user.data(),"orgIds");if(profiles.add(profile))selectedUsers.add(user.id());}
            var actions=List.of("USE","VIEW","EDIT","PUBLISH","ASSIGN");int actionComparisons=0,viewComparisons=0;
            for(String userId:selectedUsers){
                var actor=identities.actor(userId);var batch=access.actionsForResources(actor,oldResources);
                for(var resource:oldResources)for(String action:actions){checks.check(access.can(actor,resource.id(),action)==batch.get(resource.id()).contains(action),"permission-parity");actionComparisons++;}
                for(String action:actions){
                    var ids=access.accessibleResourceIds(actor,action);var expected=new ArrayList<Map<String,Object>>();
                    for(var resource:assets.listResources(null,ids))try{expected.add((Map<String,Object>)oldView.invoke(resources,actor,resource,"USE".equals(action)));}catch(ReflectiveOperationException error){throw new IllegalStateException("old-view-invocation",error);}
                    var actual=resources.list(actor,null,action);checks.check(json.valueToTree(expected).equals(json.valueToTree(actual)),"list-response-parity");viewComparisons+=actual.size();
                    if("USE".equals(action))for(var row:actual)checks.check(!row.containsKey("config")&&!row.containsKey("bindings")&&!row.containsKey("explicitBindings")&&!row.containsKey("bindingVersions"),"use-list-redaction");
                }
                var favoriteIds=oldResources.stream().map(r->userId+":"+r.id()).toList();var favorites=grants.favoritesByIds(favoriteIds);for(String id:favoriteIds)checks.check(favorites.getOrDefault(id,false)==grants.findFavorite(id).map(r->Values.bool(r.data(),"enabled",false)).orElse(false),"favorite-id-parity");
            }
            int activeKeys=0,rejectedKeys=0;
            for(var key:open.listApiKeys()){
                Actor actor;try{actor=keys.actor(key.id());}catch(ApiException rejected){rejectedKeys++;continue;}
                var batch=access.actionsForResources(actor,oldResources);for(var resource:oldResources)for(String action:actions){checks.check(access.can(actor,resource.id(),action)==batch.get(resource.id()).contains(action),"key-permission-parity");actionComparisons++;}activeKeys++;
            }
            checks.check(config.getMappedStatementNames().stream().noneMatch(name->name.startsWith("com.shenzhenenergy.newplatform.migration.")),"legacy-mapper-excluded");
            result.put("resourceCount",oldResources.size());result.put("publishedCount",publishedCount);result.put("types",types);result.put("userProfiles",selectedUsers.size());result.put("permissionComparisons",actionComparisons);result.put("listItemsCompared",viewComparisons);result.put("activeKeysCompared",activeKeys);result.put("inactiveKeysSkipped",rejectedKeys);result.put("assertions",checks.passed);result.put("status","PASS");return result;
        });
        Path out=Path.of("evidence/resources-performance/batch-parity.json");Files.writeString(out,json.writerWithDefaultPrettyPrinter().writeValueAsString(report));System.out.println("RESOURCE_BATCH_PARITY_PASSED assertions="+checks.passed);
    } finally {pool.close();}
} catch(Throwable failure){System.out.println("RESOURCE_BATCH_PARITY_FAILED type="+failure.getClass().getName());failure.printStackTrace();}
/exit
