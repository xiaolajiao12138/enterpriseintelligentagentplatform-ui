import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.concurrent.locks.*;
import java.util.function.*;
import java.lang.reflect.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.*;
import com.shenzhenenergy.newplatform.identity.*;
import com.shenzhenenergy.newplatform.runtime.*;
import com.shenzhenenergy.newplatform.knowledge.*;
import com.shenzhenenergy.newplatform.knowledge.storage.*;

// 只替换持久投影与事务锁，实际执行当前RunService、FileService和个人文件删除生产方法。
class AttachmentStore extends RecordStore {
    final ConcurrentMap<String,RecordDocument> rows=new ConcurrentHashMap<>();
    final ConcurrentMap<String,ReentrantLock> locks=new ConcurrentHashMap<>();
    final ThreadLocal<LinkedHashMap<String,ReentrantLock>> transaction=new ThreadLocal<>();
    final List<String> lockRequests=new CopyOnWriteArrayList<>();
    final AtomicBoolean referencesUnderFileLock=new AtomicBoolean(true);
    CountDownLatch acceptAtFileLock,allowFileLock,runInserted,allowRunCommit,deleteAtFileLock;
    AttachmentStore(){super(null,new ObjectMapper(),null);}
    public Optional<RecordDocument> find(String kind,String id){return Optional.ofNullable(rows.get(kind+":"+id));}
    public RecordDocument get(String kind,String id){return find(kind,id).orElseThrow(()->new ApiException(404,"NOT_FOUND","记录不存在或已删除"));}
    public List<RecordDocument> list(String kind){return rows.values().stream().filter(row->kind.equals(row.kind())).toList();}
    public RecordDocument create(String kind,String id,String owner,String resource,Map<String,Object> data){
        if(find(kind,id).isPresent())throw new ApiException(409,"CONFLICT","重复记录");
        if(Set.of("runtime-run","runtime-message","runtime-event").contains(kind)&&"accept-before-delete".equals(Thread.currentThread().getName()))referencesUnderFileLock.compareAndSet(true,transaction.get().containsKey("personal-files:alice"));
        RecordDocument result=save(kind,id,owner,resource,data);
        if("runtime-run".equals(kind)&&"accept-before-delete".equals(Thread.currentThread().getName())){runInserted.countDown();await(allowRunCommit);}
        return result;
    }
    public RecordDocument save(String kind,String id,String owner,String resource,Map<String,Object> data){var row=new RecordDocument(kind,id,owner,resource,new LinkedHashMap<>(data),1,"now","now");rows.put(kind+":"+id,row);return row;}
    public void delete(String kind,String id){rows.remove(kind+":"+id);}
    public <T>T locked(String key,Supplier<T> action){
        LinkedHashMap<String,ReentrantLock> held=transaction.get();boolean outer=held==null;
        if(outer){held=new LinkedHashMap<>();transaction.set(held);}
        lockRequests.add(key);
        try{
            if(!held.containsKey(key)){
                if(key.startsWith("personal-files:")&&"accept-after-delete".equals(Thread.currentThread().getName())){acceptAtFileLock.countDown();await(allowFileLock);}
                if(key.startsWith("personal-files:")&&"delete-after-accept".equals(Thread.currentThread().getName()))deleteAtFileLock.countDown();
                ReentrantLock lock=locks.computeIfAbsent(key,ignored->new ReentrantLock());lock.lock();held.put(key,lock);
            }
            return action.get();
        }finally{if(outer){var reverse=new ArrayList<>(held.values());Collections.reverse(reverse);reverse.forEach(ReentrantLock::unlock);transaction.remove();}}
    }
    static void await(CountDownLatch latch){try{if(!latch.await(8,TimeUnit.SECONDS))throw new IllegalStateException("fixture latch timed out");}catch(InterruptedException error){Thread.currentThread().interrupt();throw new IllegalStateException(error);}}
}

// 使用固定可用Skill快照，避免本探针启动模型、工具、数据库或远端鉴权。
class AttachmentAccess extends AccessService {
    final AtomicInteger scopes=new AtomicInteger();
    AttachmentAccess(RecordStore store){super(store,null);}
    public ExecutionScope scope(Actor actor,String runId,String resourceId){scopes.incrementAndGet();return new ExecutionScope(actor,runId,resourceId,Map.of(resourceId,Map.of("id",resourceId,"type","SKILL","config",Map.of())));}
    public void requireUse(ExecutionScope scope,String resourceId){}
}

// 附件受理只允许读元数据；任何真实文件读取都会立即让探针失败。
class AttachmentStorage extends FileStorageService {
    final AtomicInteger reads=new AtomicInteger();
    AttachmentStorage(){super("evidence/gaps/workbench/attachment-fixture");}
    public MaterializedFile open(StorageReference reference,long size,String sha){reads.incrementAndGet();throw new AssertionError("附件受理不得读取对象存储");}
}

void queuedSession(RunService service,AttachmentStore store,Actor actor,String id)throws ReflectiveOperationException{
    store.create("runtime-session",id,actor.userId(),"entry",Map.of("id",id,"agentId","entry"));
    Class<?> type=Class.forName("com.shenzhenenergy.newplatform.runtime.RunService$SessionQueue");var constructor=type.getDeclaredConstructor();constructor.setAccessible(true);Object queue=constructor.newInstance();
    var current=type.getDeclaredField("current");current.setAccessible(true);current.set(queue,"fixture-blocks-dispatch");
    var queues=RunService.class.getDeclaredField("queues");queues.setAccessible(true);((Map<String,Object>)queues.get(service)).put(id,queue);
}
void file(AttachmentStore store,String id){var value=new KnowledgeTypes.FileEntry(id,id+".txt",1,"text/plain","synthetic","alice","","UPLOAD","now",StorageReference.local(id));store.create("file",id,"alice","",store.map(value));}
int passed=0;
int failed=0;
void check(String name,boolean value){if(value){passed++;System.out.println("PASS "+name);}else{failed++;System.out.println("FAIL "+name);}}
{
    var store=new AttachmentStore();var access=new AttachmentAccess(store);var storage=new AttachmentStorage();
    var files=new FileService(store,access,"evidence/gaps/workbench/attachment-fixture",1024,storage);var catalog=new PersonalFileCatalog(store,access);
    var actor=new Actor("alice","Alice",List.of(),List.of());var service=new RunService(store,access,null,null,null,null,files,1,8);
    queuedSession(service,store,actor,"delete-first");file(store,"delete-first-file");
    store.acceptAtFileLock=new CountDownLatch(1);store.allowFileLock=new CountDownLatch(1);
    var deletionWins=new CompletableFuture<Integer>();
    Thread.ofPlatform().name("accept-after-delete").start(()->{try{service.start(actor,"delete-first","entry","任务",List.of("delete-first-file"),"delete-first-request");deletionWins.complete(200);}catch(ApiException failure){deletionWins.complete(failure.status());}catch(Throwable failure){deletionWins.completeExceptionally(failure);}});
    AttachmentStore.await(store.acceptAtFileLock);
    catalog.remove(actor,"delete-first-file");store.allowFileLock.countDown();
    check("deleted-before-reference-recheck-rejects-404",deletionWins.get(8,TimeUnit.SECONDS)==404);
    check("deleted-attachment-never-creates-run-message-or-event",store.list("runtime-run").isEmpty()&&store.list("runtime-message").isEmpty()&&store.list("runtime-event").isEmpty());
    queuedSession(service,store,actor,"accept-first");file(store,"accept-first-file");
    store.runInserted=new CountDownLatch(1);store.allowRunCommit=new CountDownLatch(1);store.deleteAtFileLock=new CountDownLatch(1);
    var acceptanceWins=new CompletableFuture<Map<String,Object>>();var deletionAfterAcceptance=new CompletableFuture<Map<String,Object>>();
    Thread.ofPlatform().name("accept-before-delete").start(()->{try{acceptanceWins.complete(service.start(actor,"accept-first","entry","任务",List.of("accept-first-file"),"accept-first-request"));}catch(Throwable failure){acceptanceWins.completeExceptionally(failure);}});
    AttachmentStore.await(store.runInserted);
    Thread.ofPlatform().name("delete-after-accept").start(()->{try{deletionAfterAcceptance.complete(catalog.remove(actor,"accept-first-file"));}catch(Throwable failure){deletionAfterAcceptance.completeExceptionally(failure);}});
    AttachmentStore.await(store.deleteAtFileLock);
    check("file-deletion-waits-for-reference-transaction",!deletionAfterAcceptance.isDone());
    store.allowRunCommit.countDown();
    var accepted=acceptanceWins.get(8,TimeUnit.SECONDS);var removed=deletionAfterAcceptance.get(8,TimeUnit.SECONDS);
    check("accepted-reference-keeps-original-file",Boolean.TRUE.equals(removed.get("retainedForReferences"))&&store.find("file","accept-first-file").isPresent()&&Values.strings(store.get("runtime-run",accepted.get("id").toString()).data(),"attachmentIds").equals(List.of("accept-first-file")));
    check("run-message-and-accepted-event-share-file-lock",store.referencesUnderFileLock.get()&&store.list("runtime-message").size()==1&&store.list("runtime-event").size()==1);
    int scopes=access.scopes.get(),locks=store.lockRequests.size();
    var repeated=service.start(actor,"accept-first","missing-resource","different input",List.of("never-existed"),"accept-first-request");
    check("idempotent-run-lookup-does-not-revalidate-new-attachments",accepted.get("id").equals(repeated.get("id"))&&access.scopes.get()==scopes&&store.lockRequests.subList(locks,store.lockRequests.size()).stream().noneMatch(key->key.startsWith("personal-files:"))&&store.list("runtime-run").size()==1);
    queuedSession(service,store,actor,"no-files");locks=store.lockRequests.size();
    var noFiles=service.start(actor,"no-files","entry","无附件任务",List.of(),"no-files-request");
    check("empty-attachments-run-still-accepted",noFiles.get("status").equals("QUEUED")&&Values.strings(noFiles,"attachmentIds").isEmpty());
    check("empty-attachments-do-not-acquire-file-gate",store.lockRequests.subList(locks,store.lockRequests.size()).stream().noneMatch(key->key.startsWith("personal-files:")));
    check("attachment-acceptance-does-not-read-local-or-s3-objects",storage.reads.get()==0);
    var workers=RunService.class.getDeclaredField("workers");workers.setAccessible(true);((reactor.core.scheduler.Scheduler)workers.get(service)).dispose();
    System.out.println("WORKBENCH_ATTACHMENT_RESULT passed="+passed+" failed="+failed);
}
/exit
