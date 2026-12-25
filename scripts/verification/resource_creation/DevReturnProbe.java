package com.shenzhenenergy.newplatform.runtime;

import com.shenzhenenergy.newplatform.capabilities.CapabilityService;
import com.shenzhenenergy.newplatform.core.*;
import com.shenzhenenergy.newplatform.identity.*;
import com.shenzhenenergy.newplatform.knowledge.FileService;
import com.shenzhenenergy.newplatform.knowledge.KnowledgeService;
import com.shenzhenenergy.newplatform.persistence.assets.AssetData;
import com.shenzhenenergy.newplatform.persistence.identity.*;
import com.shenzhenenergy.newplatform.persistence.knowledge.*;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.*;
import com.shenzhenenergy.newplatform.persistence.runtime.*;
import com.shenzhenenergy.newplatform.persistence.runtime.CreationRows.*;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.EventRow;
import com.shenzhenenergy.newplatform.persistence.shared.*;
import java.lang.reflect.Proxy;
import java.nio.file.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.transaction.*;
import org.springframework.transaction.support.*;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

public final class DevReturnProbe {
    private static int checks;
    private static final List<Map<String,Object>> histories=new ArrayList<>();
    private static final Actor OWNER=CreationProbe.OWNER;
    private static void check(boolean condition,String label) {
        if(!condition)throw new AssertionError(label);
        checks++;System.out.println("PASS "+label);
    }
    private static void rejects(String code,Runnable work) {
        try{work.run();throw new AssertionError("expected "+code);}
        catch(ApiException failure){check(code.equals(failure.code()),"当前边界拒绝 "+code);}
    }
    private static String json(Object value) {
        try{return CreationProbe.JSON.writeValueAsString(value);}
        catch(Exception failure){throw new IllegalStateException(failure);}
    }

    static final class IdentityGate extends IdentityService {
        String rejection="",rejectAfterNextLookup="";
        int lookups;
        IdentityGate(){super(null,null,null,null,"disabled","");}
        public Actor actor(String userId) {
            lookups++;
            if(!rejection.isBlank())throw new ApiException("IAM_SYNC_STALE".equals(rejection)?503:403,rejection,"合成身份门拒绝");
            if(!rejectAfterNextLookup.isBlank()){rejection=rejectAfterNextLookup;rejectAfterNextLookup="";}
            return OWNER;
        }
        public Actor current(Actor actor){return actor(actor.userId());}
    }
    static final class CurrentAccess extends AccessService {
        final IdentityGate identity;
        boolean visible=true;
        CurrentAccess(IdentityGate identity){super(null,null,null,identity);this.identity=identity;}
        public boolean can(Actor actor,String id,String action){identity.current(actor);return visible;}
        public void requireCapability(Actor actor,String capability) {
            var current=identity.current(actor);
            if(!current.capable(capability))throw new ApiException(403,"PERMISSION_DENIED","合成资格拒绝");
        }
        public ExecutionScope scope(Actor actor,String run,String resource){return new ExecutionScope(identity.current(actor),run,resource,Map.of());}
        public void requireUse(ExecutionScope scope,String resource){identity.current(scope.actor());}
    }
    static final class NoFiles extends FileService {
        final List<String> cleaned=new ArrayList<>();
        NoFiles(){super(null,null,null,"evidence/resource-creation/dev-return-01/no-files",1,null,null,null);}
        public void cleanupWorkingDirectory(String runId){cleaned.add(runId);}
    }
    static final class Fixture implements AutoCloseable {
        final CreationProbe.Memory memory=new CreationProbe.Memory();
        final IdentityGate identity=new IdentityGate();
        final CurrentAccess access=new CurrentAccess(identity);
        final CreationProbe.Resources resources=new CreationProbe.Resources();
        final NoFiles files=new NoFiles();
        final RuntimeData records;
        final CreationData data;
        final KnowledgeService knowledge;
        final CreationActions actions;
        final RunService runs;
        final CreationService creation;
        int knowledgeReads,knowledgeWrites;
        boolean failKnowledgeRead;
        Fixture(boolean suppressDispatch) throws Exception {
            var manager=new PlatformTransactionManager() {
                public TransactionStatus getTransaction(TransactionDefinition definition){return new SimpleTransactionStatus();}
                public void commit(TransactionStatus status){}
                public void rollback(TransactionStatus status){}
            };
            var support=new PersistenceSupport(CreationProbe.JSON,mapper(TransactionMapper.class),new TransactionTemplate(manager));
            var arguments=new Object[AssetData.class.getConstructors()[0].getParameterCount()];arguments[0]=support;
            var assets=(AssetData)AssetData.class.getConstructors()[0].newInstance(arguments);
            records=new RuntimeData(mapper(RuntimeMapper.class),support,assets);
            data=new CreationData(mapper(CreationMapper.class),support);
            var knowledgeData=new KnowledgeData(mapper(KnowledgeMapper.class),support,assets);
            knowledge=new KnowledgeService(support,assets,knowledgeData,access,identity,null,null,null,null,null,1,1,null,null);
            var capability=new CapabilityService(access,null,null,null,null,null,List.of());
            actions=new CreationActions(new CreationResourceActions(resources,capability,access,null),null,
                    new CreationKnowledgeActions(knowledge),null,resources,access,capability,
                    new IdentityData(mapper(IdentityMapper.class),support),null);
            runs=new RunService(records,access,identity,null,null,null,files,1,32);
            if(suppressDispatch) {
                var field=RunService.class.getDeclaredField("workers");field.setAccessible(true);
                ((Scheduler)field.get(runs)).dispose();field.set(runs,new CreationProbe.NoDispatch());
            }
            creation=new CreationService(data,records,runs,identity,access,null,actions,CreationProbe.JSON,null);
            var factory=new DefaultListableBeanFactory();factory.registerSingleton("creation",creation);
            runs.creationServices(factory.getBeanProvider(CreationService.class));
            records.createSession("return-session",OWNER.userId(),"fixture-model",Map.of("id","return-session","createdAt",Instant.now().toString()));
        }
        @SuppressWarnings("unchecked") <T>T mapper(Class<T> type) {
            return (T)Proxy.newProxyInstance(type.getClassLoader(),new Class<?>[]{type},(proxy,method,arguments)->{
                if(type==KnowledgeMapper.class) {
                    if(method.getName().startsWith("find")) {
                        knowledgeReads++;
                        if(failKnowledgeRead)throw new ApiException(503,"FIXTURE_KNOWLEDGE_UNAVAILABLE","合成存储故障");
                    }
                    if(method.getName().startsWith("insert")||method.getName().startsWith("update")||method.getName().startsWith("delete"))knowledgeWrites++;
                }
                if("listEventsAfter".equals(method.getName())) {
                    String runId=arguments[0].toString();long after=((Number)arguments[1]).longValue();
                    return memory.table(EventRow.class).values().stream().map(row->(EventRow)row)
                            .filter(row->runId.equals(row.runId)&&row.sequence>after)
                            .sorted(Comparator.comparingLong(row->row.sequence)).map(memory::copy).toList();
                }
                return memory.invoke(proxy,method,arguments);
            });
        }
        void run(String id,String status,Map<String,Object> result) {
            var value=new LinkedHashMap<String,Object>();value.put("sessionId","return-session");value.put("resourceId","fixture-model");
            value.put("clientRequestId","key-"+id);value.put("executionMode",CreationProtocol.MODE);value.put("status",status);
            value.put("acceptedAt",Instant.now().toString());value.put("result",result);value.put("resources",Map.of());value.put("nodes",Map.of());
            records.createRun(id,OWNER.userId(),"fixture-model",value);
        }
        String partial(String id) {
            run(id,"WAITING_INPUT",Map.of());
            runs.enqueueCreation(id);
            var scope=new ExecutionScope(OWNER,id,"fixture-model",Map.of());
            var proposed=creation.propose(scope,CreationProbe.plan());String proposalId=UsageService.text(proposed,"proposalId");
            CreationProbe.invoke(creation,"preview",new Class<?>[]{Actor.class,ProposalRow.class},OWNER,data.get(proposalId));
            var proposal=data.get(proposalId);
            creation.action(OWNER,proposalId,CreationProbe.action(proposal,"confirm_create","confirm-"+id));
            var result=AgentExecution.object(CreationProbe.invoke(creation,"executeBatch",new Class<?>[]{ExecutionScope.class,String.class},scope,proposalId));
            check(resources.saves==1&&"PARTIAL".equals(AgentExecution.object(result.get("creation")).get("phase")),"终结前存在已保存成功步骤");
            var previous=records.getRun(id);var active=new LinkedHashMap<>(previous.data());active.put("status","RUNNING");records.saveRun(id,previous.ownerId(),previous.resourceId(),active);
            return proposalId;
        }
        void finish(String id,String status){CreationProbe.invoke(runs,"finish",new Class<?>[]{String.class,String.class,Map.class,String.class},id,status,Map.of(),"identity-finished");}
        void release(String id){CreationProbe.invoke(runs,"release",new Class<?>[]{String.class},id);}
        Object queue() throws Exception {
            var field=RunService.class.getDeclaredField("queues");field.setAccessible(true);
            return ((Map<?,?>)field.get(runs)).get("return-session");
        }
        String queueCurrent() throws Exception {
            var queue=queue();var field=queue.getClass().getDeclaredField("current");field.setAccessible(true);
            return Objects.toString(field.get(queue),"");
        }
        List<ServerSentEvent<Map<String,Object>>> replay(long after) {
            var controller=new AgUiController(identity,runs,creation);
            @SuppressWarnings("unchecked") var frames=(Flux<ServerSentEvent<Map<String,Object>>>)CreationProbe.invoke(controller,"events",new Class<?>[]{Actor.class,String.class,long.class},OWNER,"history",after);
            return frames.collectList().block(Duration.ofSeconds(5));
        }
        public void close() throws Exception {
            knowledge.close();var field=RunService.class.getDeclaredField("workers");field.setAccessible(true);((Scheduler)field.get(runs)).dispose();
        }
    }

    private static void finalization(String code,String ending) throws Exception {
        try(var fixture=new Fixture(true)) {
            String proposalId=fixture.partial("active");
            var successful=fixture.data.steps(proposalId).stream().filter(step->"SUCCEEDED".equals(step.stepStatus)).findFirst().orElseThrow();
            String original=json(successful);int saves=fixture.resources.saves;
            if(!"INTERRUPTED".equals(ending)){fixture.run("next","QUEUED",Map.of());fixture.runs.enqueueCreation("next");}
            if("CANCELLED".equals(ending)) {
                fixture.identity.rejectAfterNextLookup=code;
                fixture.runs.cancel(OWNER,"active");
            } else {
                fixture.identity.rejection=code;int before=fixture.identity.lookups;
                if("INTERRUPTED".equals(ending))fixture.runs.interruptPreviousProcess();else fixture.finish("active",ending);
                check(fixture.identity.lookups==before,"权威终结不查询登录身份 "+code+"/"+ending);
                fixture.release("active");
                if("INTERRUPTED".equals(ending)){fixture.run("next","QUEUED",Map.of());fixture.runs.enqueueCreation("next");}
            }
            var run=fixture.records.getRun("active");
            check(ending.equals(run.data().get("status")),"Run落终态 "+code+"/"+ending);
            var creation=AgentExecution.object(AgentExecution.object(run.data().get("result")).get("creation"));
            check(UsageService.strings(creation.get("allowedActions")).isEmpty()&&Boolean.TRUE.equals(creation.get("canContinue")),"终态回执只读且保留剩余项");
            check(((List<?>)creation.get("steps")).stream().map(AgentExecution::object).noneMatch(step->step.containsKey("navigation")||step.containsKey("currentProcessing")),"权威回执不持久化当前导航/处理投影");
            check(json(fixture.data.steps(proposalId).stream().filter(step->successful.stepKey.equals(step.stepKey)).findFirst().orElseThrow()).equals(original),"成功步骤含版本/IDs逐字不变");
            check(fixture.resources.saves==saves,"终结不重复保存领域资源");
            long events=fixture.records.listEventsAfter("active",0,500).stream().filter(event->UsageService.text(event.data(),"type").equals("run."+ending.toLowerCase(Locale.ROOT))).count();
            check(events==1,"仅保存一次匹配终态事件");
            var resultBefore=json(run.data().get("result"));fixture.finish("active",ending);
            check(resultBefore.equals(json(fixture.records.getRun("active").data().get("result")))&&fixture.records.listEventsAfter("active",0,500).stream().filter(event->UsageService.text(event.data(),"type").equals("run."+ending.toLowerCase(Locale.ROOT))).count()==1,"终结幂等且不重写回执");
            check("next".equals(fixture.queueCurrent())&&fixture.files.cleaned.contains("active"),"原队列占位释放并可调度后继");
            rejects(code,()->fixture.runs.run(OWNER,"active"));
            rejects(code,()->fixture.creation.get(OWNER,proposalId));
            var step=CreationPlan.parse(CreationProbe.plan()).steps().getFirst();
            rejects(code,()->fixture.actions.prepare(OWNER,step,Map.of()).get());
            check(fixture.resources.saves==saves,"身份拒绝后新副作用为零");
        }
    }

    private static void workerFailure(String code) throws Exception {
        try(var fixture=new Fixture(true)) {
            String proposalId=fixture.partial("worker-active");String original=json(fixture.data.steps(proposalId).stream().filter(step->"SUCCEEDED".equals(step.stepStatus)).findFirst().orElseThrow());
            fixture.run("worker-next","QUEUED",Map.of());fixture.runs.enqueueCreation("worker-next");fixture.identity.rejection=code;
            var field=RunService.class.getDeclaredField("workers");field.setAccessible(true);field.set(fixture.runs,Schedulers.immediate());
            CreationProbe.invoke(fixture.runs,"execute",new Class<?>[]{String.class},"worker-active");
            check("FAILED".equals(fixture.records.getRun("worker-active").data().get("status"))&&code.equals(fixture.records.getRun("worker-active").data().get("errorCode")),"生产worker身份拒绝后保存真实失败 "+code);
            check("FAILED".equals(fixture.records.getRun("worker-next").data().get("status"))&&fixture.queueCurrent().isBlank(),"生产doFinally释放原队列并收口后继 "+code);
            check(fixture.files.cleaned.containsAll(List.of("worker-active","worker-next")),"生产worker执行释放清理 "+code);
            check(fixture.resources.saves==1&&original.equals(json(fixture.data.steps(proposalId).stream().filter(step->"SUCCEEDED".equals(step.stepStatus)).findFirst().orElseThrow())),"worker拒绝保留成功回执且不重建 "+code);
        }
    }

    private static void seedKnowledge(Fixture fixture,String scenario) {
        if("DOCUMENT_MISSING".equals(scenario))return;
        var document=new DocumentRow();document.id="document-original";document.version=1;document.statusCd="DOCUMENT_DELETED".equals(scenario)?"DELETED":"VALID";
        document.createdAt=Timestamp.from(Instant.now());document.updatedAt=document.createdAt;document.sourceCreatedAt=document.createdAt;
        document.ownerPrincipalId=OWNER.userId();document.knowledgeResourceId="fixture-knowledge";document.sourceVersion=1L;document.documentStatus="INDEXING";document.latestJobId="job-original";
        fixture.memory.table(DocumentRow.class).put(document.id,document);
        if("JOB_MISSING".equals(scenario))return;
        var job=new JobRow();job.id="job-original";job.version=1;job.statusCd="JOB_DELETED".equals(scenario)?"DELETED":"VALID";
        job.createdAt=document.createdAt;job.updatedAt=document.createdAt;job.sourceCreatedAt=document.createdAt;job.updatedStageAt=document.createdAt;
        job.ownerPrincipalId=OWNER.userId();job.knowledgeResourceId=document.knowledgeResourceId;job.documentId=document.id;job.sourceDocumentId=document.id;job.jobStatus="RUNNING";job.stage="PARSE";
        fixture.memory.table(JobRow.class).put(job.id,job);
    }
    private static Map<String,Object> receipt() {
        return Map.of("stepKey","material","status","SUCCEEDED","resourceType","KNOWLEDGE","targetId","fixture-knowledge",
                "documentId","document-original","jobId","job-original","result",Map.of("processingStatus","QUEUED","notice","材料与入库任务已提交"),
                "currentProcessing",Map.of("documentStatus","STALE_INDEXED","jobStatus","STALE_SUCCEEDED"),"navigation",Map.of("path","/stale-navigation"));
    }
    private static Map<String,Object> projectedStep(Map<String,Object> run) {
        var creation=AgentExecution.object(AgentExecution.object(run.get("result")).get("creation"));
        return AgentExecution.object(((List<?>)creation.get("steps")).getFirst());
    }
    private static void assertHistory(Map<String,Object> run,String availability,String label) {
        check("COMPLETED".equals(run.get("status")),label+"：Run历史仍完成");
        var step=projectedStep(run);var processing=AgentExecution.object(step.get("currentProcessing"));
        check("SUCCEEDED".equals(step.get("status"))&&"fixture-knowledge".equals(step.get("targetId"))&&"document-original".equals(step.get("documentId"))&&"job-original".equals(step.get("jobId"))&&receipt().get("result").equals(step.get("result")),label+"：原成功回执与三种ID保留");
        check(availability.equals(processing.get("availability")),label+"：当前可选状态为 "+availability);
        if(!"AVAILABLE".equals(availability))check(!processing.containsKey("jobStatus")&&!processing.containsValue("STALE_SUCCEEDED")&&!UsageService.text(processing,"notice").isBlank(),label+"：不冒充处理成功且有安全说明");
    }
    private static void history(String scenario,String availability) throws Exception {
        try(var fixture=new Fixture(false)) {
            seedKnowledge(fixture,scenario);fixture.access.visible=!"NOT_VISIBLE".equals(scenario);
            var creation=Map.<String,Object>of("proposalId","history-proposal","steps",List.of(receipt()),"allowedActions",List.of());
            fixture.run("history","RUNNING",Map.of("creation",creation));fixture.runs.emit("history","creation.state",creation);
            var old=fixture.records.getRun("history");var complete=new LinkedHashMap<>(old.data());complete.put("status","COMPLETED");fixture.records.saveRun(old.id(),old.ownerId(),old.resourceId(),complete);
            fixture.runs.emit("history","run.completed",Map.of("status","COMPLETED","result",Map.of("creation",creation)));
            String original=json(fixture.records.getRun("history").data());
            var detail=fixture.runs.run(OWNER,"history");
            assertHistory(detail,availability,scenario+"详情");histories.add(detail);
            assertHistory(fixture.runs.runs(OWNER).getFirst(),availability,scenario+"列表");
            var page=(PageResult<?>)fixture.runs.runs(OWNER,new PageRequest(1,10),null,null,"return-session",null,null);
            assertHistory(AgentExecution.object(page.items().getFirst()),availability,scenario+"分页列表");
            var frames=fixture.replay(0);check(frames.size()==2,scenario+"：生产AG-UI流回放完整");
            var state=frames.getFirst().data();var terminal=frames.getLast().data();
            assertHistory(Map.of("status","COMPLETED","result",AgentExecution.object(state.get("snapshot"))),availability,scenario+"STATE_SNAPSHOT");
            assertHistory(Map.of("status","COMPLETED","result",terminal.get("result")),availability,scenario+"RUN_FINISHED");
            check(fixture.replay(1).size()==1,scenario+"：原游标仅重放终态");
            check(original.equals(json(fixture.records.getRun("history").data()))&&fixture.knowledgeWrites==0&&fixture.resources.saves==0,scenario+"：投影不改历史/不重建文档或job");
            if("NOT_VISIBLE".equals(scenario))check(fixture.knowledgeReads==0&&!AgentExecution.object(projectedStep(fixture.runs.run(OWNER,"history")).get("navigation")).containsKey("path"),"无VIEW不查询文档/job且无配置链接");
            if("AVAILABLE".equals(availability)) {
                var processing=AgentExecution.object(projectedStep(fixture.runs.run(OWNER,"history")).get("currentProcessing"));
                check("INDEXING".equals(processing.get("documentStatus"))&&"RUNNING".equals(processing.get("jobStatus")),"可见时返回真实当前状态，不覆盖历史QUEUED");
            }
            fixture.failKnowledgeRead=true;fixture.access.visible=true;
            rejects("FIXTURE_KNOWLEDGE_UNAVAILABLE",()->fixture.runs.run(OWNER,"history"));
            rejects("FIXTURE_KNOWLEDGE_UNAVAILABLE",()->fixture.runs.runs(OWNER));
            rejects("FIXTURE_KNOWLEDGE_UNAVAILABLE",()->fixture.replay(0));
        }
    }
    public static void main(String[] arguments) throws Exception {
        String suite=arguments.length==0?"all":arguments[0];
        if(Set.of("all","dr01").contains(suite))for(String code:List.of("USER_DISABLED","IAM_SYNC_STALE")) {
            for(String ending:List.of("COMPLETED","FAILED","CANCELLED","INTERRUPTED"))finalization(code,ending);
            workerFailure(code);
        }
        if(Set.of("all","dr02").contains(suite)) {
            history("DOCUMENT_MISSING","DOCUMENT_UNAVAILABLE");history("DOCUMENT_DELETED","DOCUMENT_UNAVAILABLE");
            history("JOB_MISSING","JOB_UNAVAILABLE");history("JOB_DELETED","JOB_UNAVAILABLE");
            history("NOT_VISIBLE","NOT_VISIBLE");history("AVAILABLE","AVAILABLE");
        }
        check(checks>0,"指定回归套件实际执行");
        if(!histories.isEmpty()) {
            var directory=Path.of(System.getProperty("creation.return.evidence","evidence/resource-creation/dev-return-01"));
            Files.createDirectories(directory);Files.writeString(directory.resolve("history-projections.json"),json(histories));
        }
        System.out.println("DEV_RETURN_REGRESSION_PASSED checks="+checks+" suite="+suite+" MAPPERS=IN_MEMORY TRANSACTIONS=NO_OP IDENTITY=CONTROLLED_GATE RESOURCES=IN_MEMORY SQL=NOT_EXECUTED SERVICES=NOT_STARTED PAID_CALLS=NONE");
    }
}
