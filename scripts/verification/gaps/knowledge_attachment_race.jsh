import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.*;
import com.shenzhenenergy.newplatform.core.persistence.*;
import com.shenzhenenergy.newplatform.identity.*;
import com.shenzhenenergy.newplatform.knowledge.*;
import com.shenzhenenergy.newplatform.knowledge.storage.*;
import com.shenzhenenergy.newplatform.runtime.*;
import org.mybatis.spring.*;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.reactive.function.client.WebClient;
import java.nio.file.*;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;

/** 只针对唯一合成主体执行生产附件方法，使用真实MyBatis、事务和PG advisory lock。 */
class KnowledgeAttachmentRace {
    static final ObjectMapper JSON = new ObjectMapper();
    static final List<String> PASSED = new ArrayList<>();
    static final List<Map<String,Object>> SCENARIOS = new ArrayList<>();
    static String prefix;
    static Path output;

    /** 可控交错点只安排线程顺序，不替换生产数据库锁或缓存行为。 */
    static final class Gate {
        final String phase;
        final CountDownLatch reached = new CountDownLatch(1), release = new CountDownLatch(1);
        Gate(String phase) { this.phase = phase; }
        void pause() { reached.countDown(); await(release); }
    }

    /** 包装真实事务仅记录backend PID和协调交错，所有投影与锁仍由生产RecordStore及XML执行。 */
    static final class ObservedStore extends RecordStore {
        final PGSimpleDataSource ds;
        final TransactionTemplate transactions;
        final ConcurrentMap<String,Gate> gates = new ConcurrentHashMap<>();
        final ConcurrentMap<String,Integer> pids = new ConcurrentHashMap<>();
        final ConcurrentMap<String,List<String>> keys = new ConcurrentHashMap<>();
        ObservedStore(RecordMapper mapper, PGSimpleDataSource ds, TransactionTemplate transactions) {
            super(mapper, JSON, transactions); this.ds = ds; this.transactions = transactions;
        }
        @Override public <T> T locked(String key, Supplier<T> work) {
            return transactions.execute(status -> {
                String thread = Thread.currentThread().getName();
                var connection = DataSourceUtils.getConnection(ds);
                try (var statement = connection.prepareStatement("SELECT pg_backend_pid()" ); var result = statement.executeQuery()) {
                    result.next(); pids.put(thread, result.getInt(1));
                } catch (SQLException failure) { throw new IllegalStateException("无法读取合成事务backend PID", failure); }
                keys.computeIfAbsent(thread, ignored -> new CopyOnWriteArrayList<>()).add(key);
                Gate gate = gates.get(thread + "|" + key);
                if (gate != null && gate.phase.equals("BEFORE")) gate.pause();
                return super.locked(key, () -> {
                    T result = work.get();
                    if (gate != null && gate.phase.equals("AFTER")) gate.pause();
                    return result;
                });
            });
        }
    }

    /** 使用真实本地存储；受理事务内若发生文件读取则直接令验收失败。 */
    static final class CheckedStorage extends FileStorageService {
        final AtomicInteger opens = new AtomicInteger();
        CheckedStorage(String directory) { super(directory); }
        @Override public MaterializedFile open(StorageReference reference, long size, String sha) {
            if (TransactionSynchronizationManager.isActualTransactionActive()) throw new AssertionError("事务内不得读取附件对象");
            opens.incrementAndGet(); return super.open(reference, size, sha);
        }
    }

    /** 将生产服务与唯一合成账号装配到真实数据库，不启动Spring应用或模型执行器。 */
    static final class Fixture {
        final PGSimpleDataSource ds;
        final ObservedStore store;
        final IdentityService identities;
        final AccessService access;
        final CheckedStorage storage;
        final FileService files;
        final PersonalFileCatalog catalog;
        final RunService runs;
        final Actor owner, viewer;
        final String ownerId, viewerId, entry;
        Fixture(PGSimpleDataSource ds, Path xml, String tag) throws Exception {
            this.ds = ds;
            var factory = new SqlSessionFactoryBean(); factory.setDataSource(ds);
            var configuration = new org.apache.ibatis.session.Configuration(); configuration.setMapUnderscoreToCamelCase(true);
            factory.setConfiguration(configuration); factory.setMapperLocations(new FileSystemResource(xml));
            var mapper = new SqlSessionTemplate(factory.getObject()).getMapper(RecordMapper.class);
            var transactions = new TransactionTemplate(new DataSourceTransactionManager(ds));
            store = new ObservedStore(mapper, ds, transactions);
            identities = new IdentityService(store, "mock", "", "", WebClient.builder(), "", "", null);
            access = new AccessService(store, identities);
            ownerId = prefix + "-" + tag + "-owner"; viewerId = prefix + "-" + tag + "-viewer";
            for (String user : List.of(ownerId, viewerId)) store.create("user", user, user, "", Map.of("id",user,"name",user,"roles",List.of("USER"),"orgIds",List.of(),"enabled",true,"source","SYNTHETIC_VERIFICATION"));
            owner = identities.actor(ownerId); viewer = identities.actor(viewerId);
            entry = prefix + "-" + tag + "-skill";
            var resource = Map.<String,Object>of("id",entry,"name","合成附件受理探针","type","SKILL","status","PUBLISHED","publishedVersion",1,"config",Map.of(),"bindings",List.of());
            store.create("resource",entry,ownerId,"",resource); store.create("resource-version",entry+":1",ownerId,entry,resource);
            store.create("resource-grant",prefix+"-"+tag+"-skill-grant",ownerId,entry,Map.of("resourceId",entry,"subjectType","USER","subjectId",viewerId,"actions",List.of("USE")));
            String directory = output.resolve(tag + "-files").toString(); storage = new CheckedStorage(directory);
            files = new FileService(store,access,directory,1024,storage); catalog = new PersonalFileCatalog(store,access);
            runs = new RunService(store,access,identities,null,null,null,files,1,16);
            check(tag+"-mybatis-default-session-cache",factory.getObject().getConfiguration().getLocalCacheScope().name().equals("SESSION"));
        }
        String upload(String label) { return String.valueOf(files.upload(owner,prefix+"-"+label+".txt",("synthetic "+label).getBytes(java.nio.charset.StandardCharsets.UTF_8)).get("id")); }
        String session(Actor actor) throws Exception {
            String id = String.valueOf(runs.createSession(actor,"合成附件竞态验收",entry).get("id"));
            // 仅阻止本探针Run进入模型执行；生产start/accept、授权、引用及事件写入路径保持不变。
            Class<?> type = Class.forName("com.shenzhenenergy.newplatform.runtime.RunService$SessionQueue");
            var constructor = type.getDeclaredConstructor(); constructor.setAccessible(true); Object queue = constructor.newInstance();
            var current = type.getDeclaredField("current"); current.setAccessible(true); current.set(queue,prefix+"-dispatch-blocker");
            var queues = RunService.class.getDeclaredField("queues"); queues.setAccessible(true); ((Map<String,Object>)queues.get(runs)).put(id,queue);
            return id;
        }
        Map<String,Object> accept(Actor actor,String session,String file,String request) { return runs.start(actor,session,entry,"合成附件事务验收",List.of(file),request); }
        long count(String kind,String session) { return store.list(kind).stream().filter(row -> session.equals(Values.text(row.data(),"sessionId"))).count(); }
        long events(String run) { return store.list("runtime-event").stream().filter(row -> run.equals(row.resourceId())).count(); }
        void close() throws Exception { var field = RunService.class.getDeclaredField("workers"); field.setAccessible(true); ((reactor.core.scheduler.Scheduler)field.get(runs)).dispose(); }
    }

    static void check(String name, boolean passed) { if (!passed) throw new AssertionError(name); PASSED.add(name); System.out.println("PASS "+name); }
    static void await(CountDownLatch latch) { try { if (!latch.await(12,TimeUnit.SECONDS)) throw new AssertionError("合成交错点等待超时"); } catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new IllegalStateException("合成交错被中断",failure); } }
    static int status(Supplier<?> action) { try { action.get(); return 200; } catch (ApiException failure) { return failure.status(); } }
    static boolean waitForPgBlock(Fixture fixture,String thread) throws Exception {
        long deadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
        while (System.nanoTime()<deadline) {
            Integer pid=fixture.store.pids.get(thread);
            if (pid!=null) try (var connection=fixture.ds.getConnection(); var statement=connection.prepareStatement("SELECT COUNT(*) FROM pg_locks WHERE pid=? AND locktype='advisory' AND NOT granted")) {
                statement.setInt(1,pid); try (var result=statement.executeQuery()) { result.next(); if(result.getInt(1)>0)return true; }
            }
            Thread.sleep(25);
        }
        return false;
    }
    static <T> CompletableFuture<T> thread(String name,Supplier<T> work) {
        var result=new CompletableFuture<T>(); Thread.ofPlatform().name(name).start(()->{try{result.complete(work.get());}catch(Throwable failure){result.completeExceptionally(failure);}}); return result;
    }

    /** 显式复现A已读owner、B删除提交、A拿锁重读的MyBatis一级缓存窗口。 */
    static void deletionWindow(Fixture fixture,boolean control) throws Exception {
        String label=control?"control-cache-window":"fixed-cache-window", file=fixture.upload(label), session=fixture.session(fixture.owner), thread=prefix+"-"+label;
        long eventsBefore=fixture.store.list("runtime-event").stream().filter(row->fixture.ownerId.equals(row.ownerId())).count();
        var gate=new Gate("BEFORE"); fixture.store.gates.put(thread+"|personal-files:"+fixture.ownerId,gate);
        CompletableFuture<Integer> accepted=null;
        try {
            accepted=thread(thread,()->status(()->fixture.accept(fixture.owner,session,file,label))); await(gate.reached);
            var removed=fixture.catalog.remove(fixture.owner,file);
            check(label+"-delete-committed-before-owner-lock",Boolean.FALSE.equals(removed.get("retainedForReferences"))&&fixture.store.find("file",file).isEmpty());
            gate.release.countDown(); int code=accepted.get(15,TimeUnit.SECONDS); long runCount=fixture.count("runtime-run",session);
            if(control)check("control-old-xml-reproduces-stale-file-reference",code==200&&runCount==1&&fixture.store.find("file",file).isEmpty());
            else {
                check("fixed-recheck-rejects-deleted-file-404",code==404);
                check("fixed-deletion-window-leaves-no-run-message-event",runCount==0&&fixture.count("runtime-message",session)==0&&fixture.store.list("runtime-event").stream().filter(row->fixture.ownerId.equals(row.ownerId())).count()==eventsBefore);
            }
            SCENARIOS.add(Map.of("name",label,"fileId",file,"sessionId",session,"status",code,"runCount",runCount,"fileStillVisible",fixture.store.find("file",file).isPresent()));
        } finally { gate.release.countDown(); if(accepted!=null&&!accepted.isDone())accepted.get(15,TimeUnit.SECONDS); }
    }

    static void sequential(Fixture fixture) throws Exception {
        String removed=fixture.upload("sequential-delete"), session=fixture.session(fixture.owner);
        fixture.catalog.remove(fixture.owner,removed);
        check("delete-before-start-rejects-404",status(()->fixture.accept(fixture.owner,session,removed,"sequential-delete"))==404&&fixture.count("runtime-run",session)==0&&fixture.count("runtime-message",session)==0);
        String retained=fixture.upload("sequential-reference"), acceptedSession=fixture.session(fixture.owner);
        var accepted=fixture.accept(fixture.owner,acceptedSession,retained,"sequential-reference"); var deleted=fixture.catalog.remove(fixture.owner,retained);
        check("reference-before-delete-retains-original",Boolean.TRUE.equals(deleted.get("retainedForReferences"))&&fixture.store.find("file",retained).isPresent());
        check("reference-before-delete-hides-personal-entry",Values.text(fixture.catalog.metadata(fixture.files.entry(retained)),"lifecycle").equals("DELETED")&&fixture.files.list(fixture.owner).stream().noneMatch(item->retained.equals(item.get("id"))));
        int before=fixture.storage.opens.get();
        try(var source=fixture.files.openReadable(fixture.owner,retained)){check("retained-original-real-bytes-readable",Files.readString(source.path()).equals("synthetic sequential-reference"));}
        var retry=fixture.runs.start(fixture.owner,acceptedSession,"missing-resource","changed",List.of("missing-file"),"sequential-reference");
        check("idempotent-retry-after-hide-keeps-same-run",accepted.get("id").equals(retry.get("id"))&&fixture.count("runtime-run",acceptedSession)==1&&fixture.count("runtime-message",acceptedSession)==1&&fixture.events(String.valueOf(accepted.get("id")))==1&&fixture.storage.opens.get()==before+1);
    }

    /** 受理已写引用但未提交时，让真实删除事务等待同一PG用户锁。 */
    static void referenceWins(Fixture fixture) throws Exception {
        String file=fixture.upload("reference-wins"), session=fixture.session(fixture.owner), acceptThread=prefix+"-reference-first", deleteThread=prefix+"-delete-second";
        var gate=new Gate("AFTER"); fixture.store.gates.put(acceptThread+"|runtime:session:"+session,gate);
        CompletableFuture<Map<String,Object>> accepted=null,deleted=null;
        try {
            accepted=thread(acceptThread,()->fixture.accept(fixture.owner,session,file,"reference-first")); await(gate.reached);
            check("uncommitted-reference-not-visible-to-other-connection",fixture.count("runtime-run",session)==0);
            deleted=thread(deleteThread,()->fixture.catalog.remove(fixture.owner,file));
            check("deletion-waits-on-real-pg-advisory-lock",waitForPgBlock(fixture,deleteThread)&&!deleted.isDone());
            gate.release.countDown(); var run=accepted.get(15,TimeUnit.SECONDS); var removed=deleted.get(15,TimeUnit.SECONDS);
            check("concurrent-reference-first-retains-original",Boolean.TRUE.equals(removed.get("retainedForReferences"))&&fixture.store.find("file",file).isPresent()&&Values.strings(fixture.store.get("runtime-run",String.valueOf(run.get("id"))).data(),"attachmentIds").equals(List.of(file)));
            check("concurrent-run-message-event-committed-together",fixture.count("runtime-run",session)==1&&fixture.count("runtime-message",session)==1&&fixture.events(String.valueOf(run.get("id")))==1);
            SCENARIOS.add(Map.of("name","reference-first","fileId",file,"sessionId",session,"runId",run.get("id"),"realPgWaitObserved",true));
        } finally { gate.release.countDown(); if(accepted!=null&&!accepted.isDone())accepted.get(15,TimeUnit.SECONDS); if(deleted!=null&&!deleted.isDone())deleted.get(15,TimeUnit.SECONDS); }
    }

    static void crossOwner(Fixture fixture) throws Exception {
        String file=fixture.upload("cross-owner"), kb=prefix+"-knowledge-view", doc=prefix+"-knowledge-doc";
        fixture.store.create("resource",kb,fixture.ownerId,"",Map.of("id",kb,"type","KNOWLEDGE","status","PUBLISHED","publishedVersion",1));
        fixture.store.create("knowledge-document",doc,fixture.ownerId,kb,Map.of("id",doc,"fileId",file,"sourceVersion",1));
        fixture.store.create("resource-grant",prefix+"-knowledge-view-grant",fixture.ownerId,kb,Map.of("resourceId",kb,"subjectType","USER","subjectId",fixture.viewerId,"actions",List.of("VIEW")));
        check("cross-owner-has-real-view-without-knowledge-use",fixture.access.can(fixture.viewer,kb,"VIEW")&&!fixture.access.can(fixture.viewer,kb,"USE"));
        String session=fixture.session(fixture.viewer), holdThread=prefix+"-owner-holder", acceptThread=prefix+"-viewer-accept";
        var gate=new Gate("AFTER"); fixture.store.gates.put(holdThread+"|personal-files:"+fixture.ownerId,gate);
        CompletableFuture<Void> held=null; CompletableFuture<Map<String,Object>> accepted=null;
        try {
            held=thread(holdThread,()->fixture.store.locked("personal-files:"+fixture.ownerId,()->null)); await(gate.reached);
            accepted=thread(acceptThread,()->fixture.accept(fixture.viewer,session,file,"cross-owner"));
            check("cross-owner-acceptance-waits-on-real-owner-lock",waitForPgBlock(fixture,acceptThread)&&!accepted.isDone());
            var keys=fixture.store.keys.get(acceptThread);check("cross-owner-locks-file-owner-not-run-author",keys.contains("personal-files:"+fixture.ownerId)&&!keys.contains("personal-files:"+fixture.viewerId));
            gate.release.countDown(); held.get(15,TimeUnit.SECONDS);var run=accepted.get(15,TimeUnit.SECONDS);var removed=fixture.catalog.remove(fixture.owner,file);
            check("cross-owner-view-authorized-run-keeps-hidden-original",Boolean.TRUE.equals(removed.get("retainedForReferences"))&&fixture.store.find("file",file).isPresent()&&Values.strings(fixture.store.get("runtime-run",String.valueOf(run.get("id"))).data(),"attachmentIds").equals(List.of(file)));
            try(var source=fixture.files.openReadable(fixture.viewer,file)){check("cross-owner-view-still-reads-retained-real-original",Files.readString(source.path()).equals("synthetic cross-owner"));}
            var retry=fixture.runs.start(fixture.viewer,session,fixture.entry,"retry",List.of(file),"cross-owner");check("cross-owner-idempotent-retry-after-personal-hide",run.get("id").equals(retry.get("id"))&&fixture.count("runtime-run",session)==1);
            SCENARIOS.add(Map.of("name","cross-owner-view","fileId",file,"sessionId",session,"runId",run.get("id"),"realPgWaitObserved",true));
        } finally { gate.release.countDown(); if(held!=null&&!held.isDone())held.get(15,TimeUnit.SECONDS); if(accepted!=null&&!accepted.isDone())accepted.get(15,TimeUnit.SECONDS); }
    }

    /** 入口仅从环境读取凭证，结果仅保存合成标识、数据库版本及断言摘要。 */
    public static void main(String[] args) throws Exception {
        output=Path.of(System.getProperty("knowledge.race.output")); prefix="gap-knowledge-race-"+UUID.randomUUID().toString().substring(0,8);
        var ds=new PGSimpleDataSource();ds.setURL(System.getenv("KNOWLEDGE_RACE_DB_URL"));ds.setUser(System.getenv("KNOWLEDGE_RACE_DB_USER"));ds.setPassword(System.getenv("KNOWLEDGE_RACE_DB_PASSWORD"));ds.setCurrentSchema(System.getenv("KNOWLEDGE_RACE_SCHEMA"));ds.setConnectTimeout(10);ds.setSocketTimeout(25);
        String version;
        try(var connection=ds.getConnection()){version=connection.getMetaData().getDatabaseProductVersion();check("real-postgresql-exact-9.2.4",version.startsWith("9.2.4"));}
        Fixture fixed=null,control=null;
        try {
            fixed=new Fixture(ds,output.resolve("production-RecordMapper.xml"),"fixed");check("schema-is-newplatform",fixed.store.currentSchema().equals("newplatform"));
            control=new Fixture(ds,output.resolve("control-RecordMapper.xml"),"control");
            deletionWindow(control,true); sequential(fixed); deletionWindow(fixed,false); referenceWins(fixed); crossOwner(fixed);
            check("attachment-acceptance-performed-no-storage-reads",fixed.storage.opens.get()==2&&control.storage.opens.get()==0);
            Files.writeString(output.resolve("assertions.json"),JSON.writerWithDefaultPrettyPrinter().writeValueAsString(Map.of("prefix",prefix,"postgresqlVersion",version,"schema",fixed.store.currentSchema(),"passed",PASSED.size(),"checks",PASSED,"scenarios",SCENARIOS,"noCleanup",true,"boundary","生产FileService/PersonalFileCatalog/RunService和真实MyBatis/PG事务；只阻止合成Run的后台模型调度；未启动或重启服务")));
            System.out.println("KNOWLEDGE_ATTACHMENT_RACE_PASSED checks="+PASSED.size());
        } finally { if(fixed!=null)fixed.close();if(control!=null)control.close(); }
    }
}
