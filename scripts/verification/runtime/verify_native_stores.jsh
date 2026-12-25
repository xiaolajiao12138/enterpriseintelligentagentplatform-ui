import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.*;
import com.shenzhenenergy.newplatform.core.persistence.*;
import com.shenzhenenergy.newplatform.runtime.*;
import io.agentscope.core.state.*;
import io.agentscope.core.state.legacy.ToolkitState;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.postgresql.ds.PGSimpleDataSource;
import org.mybatis.spring.*;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

// 只初始化真实Mapper及短事务，不启动Boot、调度器或任何运行恢复逻辑。
var passed = new AtomicInteger();
var failed = new AtomicInteger();
void require(boolean condition,String name) { if(!condition)throw new AssertionError(name);passed.incrementAndGet();System.out.println("PASS "+name); }

void nativeProbe() throws Exception {
    var ds = new PGSimpleDataSource();
    ds.setURL(System.getenv("NATIVE_STORE_DB_URL"));
    ds.setUser(System.getenv("NATIVE_STORE_DB_USER"));
    ds.setPassword(System.getenv("NATIVE_STORE_DB_PASSWORD"));
    ds.setCurrentSchema("newplatform");
    // 精确版本与schema不符即停止，禁止在其他数据库或旧schema继续写入。
    try(var connection=ds.getConnection()) {
        String version=connection.getMetaData().getDatabaseProductVersion();
        require(version.startsWith("9.2.4"),"postgresql-exact-9.2.4");
        try(var statement=connection.createStatement();var rows=statement.executeQuery("SELECT current_schema()")) {
            rows.next();require("newplatform".equals(rows.getString(1)),"database-schema-newplatform");
        }
        System.out.println("DATABASE_VERSION="+version);
    }
    var config=new org.apache.ibatis.session.Configuration();
    config.setMapUnderscoreToCamelCase(true);
    var factory=new SqlSessionFactoryBean();
    factory.setDataSource(ds);factory.setConfiguration(config);
    factory.setMapperLocations(new FileSystemResource("server/src/main/resources/mapper/core/RecordMapper.xml"));
    var sessions=new SqlSessionTemplate(factory.getObject());
    var mapper=sessions.getMapper(RecordMapper.class);
    var records=new RecordStore(mapper,new ObjectMapper(),new TransactionTemplate(new DataSourceTransactionManager(ds)));
    require("newplatform".equals(records.currentSchema()),"real-mapper-xml-loaded");
    var states=new PgAgentStateStore(records);
    var files=new PgNativeBaseStore(records);
    String prefix="accept-run-native-"+UUID.randomUUID();
    String user=prefix+"-user",session=prefix+"-session";
    var first=new ToolkitState(List.of("first"));
    var second=new ToolkitState(List.of("second"));
    System.out.println("NAMESPACE="+prefix);
    require(states.supportsVersioning(),"agent-versioning-supported");
    var missing=states.getVersioned(user,session,"single",ToolkitState.class);
    require(missing.value()==null&&missing.version()==0,"agent-missing-value-version-zero");
    require(states.saveIfVersion(user,session,"single",first,0)==1,"agent-first-save-cas-zero");
    require(states.saveIfVersion(user,session,"single",second,0)==AgentStateStore.UNVERSIONED&&states.get(user,session,"single",ToolkitState.class).orElseThrow().equals(first),"agent-cas-conflict-preserves-state");
    require(states.saveIfVersion(user,session,"single",second,1)==2,"agent-cas-update-version-two");
    // 八个独立连接在同一持久版本竞争，真实PG事务锁下必须仅有一位赢家。
    var pool=Executors.newFixedThreadPool(8);
    var ready=new CountDownLatch(8);var start=new CountDownLatch(1);
    var futures=new ArrayList<Future<Long>>();
    try {
        for(int i=0;i<8;i++)futures.add(pool.submit(()->{ready.countDown();start.await();return states.saveIfVersion(user,session,"single",first,2);}));
        if(!ready.await(10,TimeUnit.SECONDS))throw new AssertionError("agent concurrency ready timeout");
        start.countDown();int winners=0;for(var future:futures)if(future.get(20,TimeUnit.SECONDS)==3)winners++;
        require(winners==1&&states.getVersioned(user,session,"single",ToolkitState.class).version()==3,"agent-eight-way-cas-one-winner");
    } finally { start.countDown();pool.shutdownNow(); }
    states.save(user,session,"list",List.of(first,second,first));
    require(states.getList(user,session,"list",ToolkitState.class).equals(List.of(first,second,first)),"agent-list-full-roundtrip");
    states.save(user,session,"list",List.of(second));
    require(states.getList(user,session,"list",ToolkitState.class).equals(List.of(second)),"agent-list-shortening-removes-tail");
    states.save(user,session,"list",List.<ToolkitState>of());
    require(states.getList(user,session,"list",ToolkitState.class).isEmpty(),"agent-list-empty-replacement");
    states.save(null,session,"single",first);states.save("null",session,"single",second);
    require(states.get(null,session,"single",ToolkitState.class).orElseThrow().equals(first)&&states.get("null",session,"single",ToolkitState.class).orElseThrow().equals(second),"agent-null-user-isolated-from-string-null");
    states.save(user+":a",session,"tuple",first);states.save(user,"a:"+session,"tuple",second);
    require(states.get(user+":a",session,"tuple",ToolkitState.class).orElseThrow().equals(first)&&states.get(user,"a:"+session,"tuple",ToolkitState.class).orElseThrow().equals(second),"agent-user-session-tuple-isolation");
    require(states.exists(user,session)&&states.listSessionIds(user).contains(session)&&states.listSessionIds(null).contains(session),"agent-session-exists-and-enumeration");
    states.delete(user,session,"single");
    require(states.get(user,session,"single",ToolkitState.class).isEmpty()&&states.getVersioned(user,session,"single",ToolkitState.class).version()==0,"agent-delete-hides-state");
    require(states.saveIfVersion(user,session,"single",second,0)==1,"agent-delete-then-recreate");
    var reopened=new PgAgentStateStore(new RecordStore(mapper,new ObjectMapper(),new TransactionTemplate(new DataSourceTransactionManager(ds))));
    require(reopened.get(user,session,"single",ToolkitState.class).orElseThrow().equals(second),"agent-new-adapter-persists-state");
    states.delete(user,session);
    require(!states.exists(user,session)&&!states.listSessionIds(user).contains(session)&&states.get(null,session,"single",ToolkitState.class).isPresent(),"agent-session-delete-retains-other-users");
    List<String> ns=List.of(prefix,"namespace"),other=List.of(prefix+":namespace");
    Map<String,Object> value=Map.of("text","原生持久文件","size",6);
    require(files.get(ns,"a")==null,"base-missing-null");
    require(files.putIfVersion(ns,"a",value,0)&&files.get(ns,"a").version()==1&&files.get(ns,"a").value().equals(value),"base-first-save-and-roundtrip");
    require(!files.putIfVersion(ns,"a",Map.of("text","forbidden"),0)&&files.get(ns,"a").value().equals(value),"base-cas-conflict-preserves-value");
    pool=Executors.newFixedThreadPool(8);var baseReady=new CountDownLatch(8);var baseStart=new CountDownLatch(1);var baseFutures=new ArrayList<Future<Boolean>>();
    try {
        for(int i=0;i<8;i++)baseFutures.add(pool.submit(()->{baseReady.countDown();baseStart.await();return files.putIfVersion(ns,"a",value,1);}));
        if(!baseReady.await(10,TimeUnit.SECONDS))throw new AssertionError("base concurrency ready timeout");
        baseStart.countDown();int winners=0;for(var future:baseFutures)if(future.get(20,TimeUnit.SECONDS))winners++;
        require(winners==1&&files.get(ns,"a").version()==2,"base-eight-way-cas-one-winner");
    } finally {baseStart.countDown();pool.shutdownNow();}
    files.put(other,"a",Map.of("text","other"));files.put(List.of(prefix,"name","space"),"a",Map.of("text","tuple"));
    require(files.get(other,"a").value().get("text").equals("other")&&files.get(ns,"a").value().equals(value)&&files.search(List.of(prefix),20,0).isEmpty(),"base-complete-namespace-tuple-isolation");
    for(String key:List.of("d","b","c"))files.put(ns,key,Map.of("text",key));
    require(files.search(ns,2,1).stream().map(item->item.key()).toList().equals(List.of("b","c")),"base-stable-sorted-pagination");
    require(files.search(ns,0,0).isEmpty()&&files.search(ns,5,99).isEmpty(),"base-empty-and-out-of-range-page");
    boolean rejected=false;try{files.search(ns,-1,0);}catch(IllegalArgumentException expected){rejected=true;}
    require(rejected,"base-negative-page-rejected");
    files.delete(ns,"a");require(files.get(ns,"a")==null&&files.get(other,"a")!=null,"base-delete-only-exact-namespace");
    require(files.putIfVersion(ns,"a",value,0)&&files.get(ns,"a").version()==1,"base-delete-then-recreate");
    require(new PgNativeBaseStore(records).get(ns,"a").value().equals(value),"base-new-adapter-persists-value");
}

try {nativeProbe();} catch(Throwable error) {failed.incrementAndGet();System.out.println("FAIL native-store-probe "+error.getClass().getSimpleName()+": "+error.getMessage());error.printStackTrace(System.out);}
System.out.println("RUNTIME_NATIVE_STORE_RESULT passed="+passed.get()+" failed="+failed.get());
/exit
