// 资源列表只读剖析：加载真实Mapper和Service，不启动Boot、调度任务或业务写入。
import java.nio.file.*;
import java.util.*;
import java.sql.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.*;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.executor.statement.StatementHandler;
import org.apache.ibatis.executor.parameter.*;
import org.apache.ibatis.scripting.defaults.DefaultParameterHandler;
import org.apache.ibatis.mapping.*;
import org.apache.ibatis.session.*;
import org.apache.ibatis.plugin.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.reactive.function.client.WebClient;
import com.shenzhenenergy.newplatform.persistence.shared.*;
import com.shenzhenenergy.newplatform.persistence.identity.*;
import com.shenzhenenergy.newplatform.persistence.assets.*;
import com.shenzhenenergy.newplatform.persistence.access.*;
import com.shenzhenenergy.newplatform.identity.*;
import com.shenzhenenergy.newplatform.assets.*;

/** 仅统计Mapper标识、次数和耗时，不记录参数、SQL结果或用户正文。 */
@Intercepts({@Signature(type=Executor.class,method="query",args={MappedStatement.class,Object.class,RowBounds.class,ResultHandler.class}),@Signature(type=StatementHandler.class,method="prepare",args={Connection.class,Integer.class})})
class ResourceQueryCounter implements Interceptor {
    boolean enabled=false;
    long statements=0;
    final Map<String,long[]> counts=new TreeMap<>();
    public Object intercept(Invocation call)throws Throwable {
        if(!enabled)return call.proceed();
        if(call.getTarget() instanceof StatementHandler){statements++;return call.proceed();}
        String id=((MappedStatement)call.getArgs()[0]).getId();long start=System.nanoTime();
        try{return call.proceed();}finally{long elapsed=System.nanoTime()-start;long[] value=counts.computeIfAbsent(id,key->new long[3]);value[0]++;value[1]+=elapsed;value[2]=Math.max(value[2],elapsed);}
    }
}

try {
    var environment=System.getenv();var json=new ObjectMapper().findAndRegisterModules();
    var poolConfig=new HikariConfig();poolConfig.setJdbcUrl(environment.get("NEWPLATFORM_DB_URL"));poolConfig.setUsername(environment.get("NEWPLATFORM_DB_USER"));poolConfig.setPassword(environment.get("NEWPLATFORM_DB_PASSWORD"));poolConfig.setMaximumPoolSize(2);poolConfig.setMinimumIdle(1);poolConfig.setReadOnly(true);poolConfig.setConnectionInitSql("SET default_transaction_read_only=on");
    var pool=new HikariDataSource(poolConfig);
    try {
        var counter=new ResourceQueryCounter();
        var config=new org.apache.ibatis.session.Configuration(new Environment("resource-read-profile",new SpringManagedTransactionFactory(),pool));config.setMapUnderscoreToCamelCase(true);config.addInterceptor(counter);
        try(var paths=Files.walk(Path.of("server/target/classes/mapper"))){for(var file:paths.filter(p->p.toString().endsWith(".xml")&&!p.toString().contains("/migration/")).sorted().toList())try(var input=Files.newInputStream(file)){new XMLMapperBuilder(input,config,file.toString(),config.getSqlFragments()).parse();}}
        var sql=new SqlSessionTemplate(new SqlSessionFactoryBuilder().build(config));
        var transactions=new TransactionTemplate(new DataSourceTransactionManager(pool));
        var support=new PersistenceSupport(json,sql.getMapper(TransactionMapper.class),transactions);
        var identityData=new IdentityData(sql.getMapper(IdentityMapper.class),support);
        var accessData=new AccessData(sql.getMapper(AccessMapper.class),support);
        var constructor=AssetData.class.getConstructors()[0];Object[] arguments=Arrays.stream(constructor.getParameterTypes()).map(type->type.equals(PersistenceSupport.class)?support:sql.getMapper(type)).toArray();var assets=(AssetData)constructor.newInstance(arguments);
        var identities=new IdentityService(identityData,new com.shenzhenenergy.newplatform.persistence.role.RoleData(sql.getMapper(com.shenzhenenergy.newplatform.persistence.role.RoleMapper.class),support),"mock","","",WebClient.builder(),"","",null,null);
        var access=new AccessService(accessData,assets,null,identities);
        var resources=new ResourceService(assets,accessData,identityData,access,null,null);
        var actor=identities.actor("admin");
        var result=new LinkedHashMap<String,Object>();
        try(var connection=pool.getConnection();var statement=connection.createStatement();var rows=statement.executeQuery("SELECT current_database(),current_schema(),current_setting('server_version_num'),current_setting('default_transaction_read_only')")){rows.next();result.put("database",rows.getString(1));result.put("schema",rows.getString(2));result.put("versionNum",rows.getString(3));result.put("databaseReadOnly",rows.getString(4));}
        counter.enabled=true;long start=System.nanoTime();var values=resources.list(actor,null,"ASSIGN");long duration=System.nanoTime()-start;counter.enabled=false;
        result.put("resourceCount",values.size());result.put("durationMs",duration/1_000_000.0);result.put("preparedStatements",counter.statements);
        var statements=new ArrayList<Map<String,Object>>();counter.counts.forEach((id,count)->statements.add(Map.of("mapper",id,"calls",count[0],"totalMs",count[1]/1_000_000.0,"maxMs",count[2]/1_000_000.0)));statements.sort(Comparator.comparingDouble(row->-((Number)row.get("totalMs")).doubleValue()));result.put("mapperQueries",statements);
        // 执行真实权限SQL的参数化EXPLAIN，计划只包含结构、行数和缓冲信息。
        var parameters=new HashMap<String,Object>();parameters.put("userId",actor.userId());parameters.put("orgIds",actor.orgIds());parameters.put("action","ASSIGN");parameters.put("admin",actor.admin());parameters.put("builder",actor.roles().contains("BUILDER"));parameters.put("allocator",actor.roles().contains("ALLOCATOR"));parameters.put("keyId","");
        var mapped=config.getMappedStatement("com.shenzhenenergy.newplatform.persistence.access.AccessMapper.accessibleResourceIds");var bound=mapped.getBoundSql(parameters);var plan=new ArrayList<String>();
        try(var connection=pool.getConnection();var statement=connection.prepareStatement("EXPLAIN (ANALYZE,BUFFERS) "+bound.getSql())){new DefaultParameterHandler(mapped,parameters,bound).setParameters(statement);try(var rows=statement.executeQuery()){while(rows.next())plan.add(rows.getString(1));}}result.put("permissionQueryPlan",plan);
        String label=environment.getOrDefault("NEWPLATFORM_PROFILE_LABEL","before");if(!Set.of("before","after").contains(label))throw new IllegalArgumentException("profile label");
        Path output=Path.of("evidence/resources-performance/sql-"+label+".json");Files.createDirectories(output.getParent());Files.writeString(output,json.writerWithDefaultPrettyPrinter().writeValueAsString(result));
        System.out.println("RESOURCE_PROFILE_PASSED label="+label+" resources="+values.size()+" statements="+counter.statements+" durationMs="+duration/1_000_000.0);
    } finally {pool.close();}
} catch(Throwable failure) {System.out.println("RESOURCE_PROFILE_FAILED type="+failure.getClass().getName());failure.printStackTrace();}
/exit
