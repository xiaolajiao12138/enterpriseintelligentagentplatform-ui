package com.shenzhenenergy.newplatform.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.PageRequest;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.identity.ExecutionScope;
import com.shenzhenenergy.newplatform.identity.IdentityService;
import com.shenzhenenergy.newplatform.identity.UserHubService;
import com.shenzhenenergy.newplatform.operations.AuditChainService;
import com.shenzhenenergy.newplatform.operations.ManagementAudit;
import com.shenzhenenergy.newplatform.operations.OperationAuditService;
import com.shenzhenenergy.newplatform.persistence.assets.AssetData;
import com.shenzhenenergy.newplatform.persistence.operations.OperationsData;
import com.shenzhenenergy.newplatform.persistence.operations.OperationsMapper;
import com.shenzhenenergy.newplatform.persistence.operations.AuditHeadRow;
import com.shenzhenenergy.newplatform.persistence.operations.AuditRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeData;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeMapper;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.*;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import com.shenzhenenergy.newplatform.persistence.shared.TransactionMapper;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.session.Configuration;
import org.springframework.core.env.StandardEnvironment;

import java.lang.reflect.Proxy;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.nio.file.Files;
import java.nio.file.Path;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.core.env.MapPropertySource;

/** 自动化服务与类型化持久化的合成探针，不连接数据库或业务HTTP。 */
public final class SystemScheduleProbe {
    private static final String INVESTMENT = "system-investment-attachments", METAL = "system-metal-attachments";
    private static final Actor ADMIN = actor("star", true), OTHER_ADMIN = actor("admin-2", true), USER = actor("user", false);
    private static int checks;

    public static void main(String[] args) throws Exception {
        boolean memoryOnly = args.length == 1 && "--memory-only".equals(args[0]);
        try (Fixture f = new Fixture()) {
            f.service.initialize();
            equal(2, f.service.list(ADMIN).size(), "启动持久化两个内置计划");
            equal(2, f.service.list(OTHER_ADMIN).size(), "其他人类管理员也可查看内置计划");
            equal(0, f.service.list(USER).size(), "普通人员看不到内置计划");
            equal(0, f.service.list(actor("api-key:key", true)).size(), "API Key不继承管理员可见性");
            equal(1, ((List<?>)f.service.list(ADMIN, null, "投资")).size(), "管理员文本筛选");
            equal(0, ((List<?>)f.service.list(USER, null, "投资")).size(), "普通人员文本筛选不泄漏");
            var adminPage = (ScheduleService.SchedulePage)f.service.list(OTHER_ADMIN, new PageRequest(1,1), "");
            equal(2L, adminPage.total(), "管理员分页总数");
            equal(1, adminPage.items().size(), "管理员仅读取本页");
            equal(0L, ((ScheduleService.SchedulePage)f.service.list(USER, new PageRequest(1,13), "投资")).total(), "普通人员分页汇总不泄漏");
            var schedule = f.service.get(ADMIN, INVESTMENT);
            equal("HTTP", schedule.get("targetType"), "显式HTTP类型");
            equal(true, schedule.get("systemManaged"), "系统管理标记");
            equal("0 0 1 * * *", schedule.get("cron"), "每天01点");
            equal("Asia/Shanghai", schedule.get("timeZone"), "固定上海时区");
            equal(true, schedule.get("enabled"), "默认启用");
            equal(null, schedule.get("resourceId"), "不虚构入口资源");
            String next = schedule.get("nextAt").toString();
            f.service.initialize();
            equal(2, f.rows.size(), "重复初始化不重复创建");
            equal(next, f.service.get(ADMIN, INVESTMENT).get("nextAt"), "重启保留nextAt");
            denied(() -> f.service.get(USER, INVESTMENT), 403, "PERMISSION_DENIED");
            denied(() -> f.service.triggers(USER, INVESTMENT), 403, "PERMISSION_DENIED");
            denied(() -> f.service.triggers(USER, INVESTMENT, new PageRequest(1, 13), ""), 403, "PERMISSION_DENIED");
            denied(() -> f.service.trigger(USER, INVESTMENT, "request"), 403, "PERMISSION_DENIED");
            denied(() -> f.service.get(actor("api-key:key", true), INVESTMENT), 403, "PERMISSION_DENIED");
            denied(() -> f.service.trigger(actor("api-key:key", true), INVESTMENT, "key-request"), 403, "PERMISSION_DENIED");
            denied(() -> f.service.save(ADMIN, INVESTMENT, Map.of("enabled", false)), 409, "SYSTEM_SCHEDULE_IMMUTABLE");
            denied(() -> f.service.delete(ADMIN, METAL), 409, "SYSTEM_SCHEDULE_IMMUTABLE");
            equal(1L, f.rows.get(INVESTMENT).version, "拒绝编辑未写入计划");
            for (var request : List.of(Map.<String,Object>of("targetType", "HTTP"), Map.<String,Object>of("systemManaged", true),
                    Map.<String,Object>of("ownerId", "star"), Map.<String,Object>of("id", INVESTMENT))) {
                denied(() -> f.service.save(USER, null, request), 400, "VALIDATION_FAILED");
            }
        }
        sqlVisibility();
        ordinarySchedules();
        ordinaryTerminal();
        nightlyDirectoryAudit();
        recovery();
        skippedTerminals();
        manualAdmissionAudit();
        investmentManualPrincipal();
        if (!memoryOnly) httpDoesNotBlockRun();
        duplicateAdmission();
        httpOutcomes();
        System.out.println("SYSTEM_SCHEDULE_PASSED checks=" + checks + " database=NOT_CONNECTED http="
                + (memoryOnly ? "SYNTHETIC_ONLY" : "SYNTHETIC_AND_LOOPBACK"));
    }

    private static void sqlVisibility() throws Exception {
        Configuration config = new Configuration();
        String mapper = "server/src/main/resources/mapper/runtime/RuntimeMapper.xml";
        try (var input = Files.newInputStream(Path.of(mapper))) {
            new XMLMapperBuilder(input, config, mapper, config.getSqlFragments()).parse();
        }
        var query = new ListQuery("star", "投资", new PageRequest(1,13));
        for (String statement : List.of("pageSchedules", "countSchedules", "scheduleSummary")) {
            var mapped = config.getMappedStatement(RuntimeMapper.class.getName() + "." + statement);
            String member = mapped.getBoundSql(query).getSql();
            equal(true, member.contains("system_managed=FALSE AND owner_principal_id=?"), statement + "普通筛选固定本人且排除系统");
            equal(false, member.contains("system_managed=TRUE"), statement + "普通人员无系统分支");
            query.includeSystemSchedules = true;
            String admin = mapped.getBoundSql(query).getSql();
            equal(true, admin.contains("OR (system_managed=TRUE AND target_type='HTTP')"), statement + "管理员追加内置计划");
            query.includeSystemSchedules = false;
        }
    }

    private static void recovery() throws Exception {
        try (Fixture f = new Fixture()) {
            f.service.initialize();
            for (String status : List.of("CLAIMED", "RUNNING", "QUEUED")) {
                var data = new LinkedHashMap<String,Object>();
                data.put("targetType", "HTTP"); data.put("status", status); data.put("scheduledAt", Instant.now().toString());
                data.put("createdAt", Instant.now().toString());
                f.data.createScheduleTrigger("restart-" + status, "star", INVESTMENT, data);
            }
            f.service.initialize();
            for (var trigger : f.service.triggers(ADMIN, INVESTMENT)) {
                equal("INTERRUPTED", trigger.get("status"), "重启中断HTTP " + trigger.get("id"));
                equal("SERVICE_RESTART", trigger.get("reason"), "重启原因");
                equal(false, trigger.containsKey("runId"), "HTTP恢复不虚构Run");
                equal(true, trigger.containsKey("finishedAt"), "恢复保存结束时间");
                var event = f.awaitAudit(trigger.get("id").toString());
                equal("FAILED", Values.object(Values.object(event, "details"), "operation").get("outcome"), "中断任务审计失败结果");
                equal("SERVICE_RESTART", Values.object(Values.object(event, "details"), "operation").get("errorCode"), "中断任务审计安全码");
            }
            f.service.initialize();
            equal(3, f.auditEvents.size(), "已中断终态不会在重复初始化时再次审计");
            f.service.tick();
            equal(0, f.freshCalls.get(), "重启不自动重放遗留HTTP");
        }
    }

    private static void ordinarySchedules() throws Exception {
        try (Fixture f = new Fixture()) {
            f.service.initialize();
            var request = Map.<String,Object>of("name", "个人计划", "resourceId", "agent-1", "kind", "CRON", "cron", "0 0 2 * * *", "enabled", false);
            var saved = f.service.save(USER, null, request);
            String id = saved.get("id").toString();
            equal("RUN", saved.get("targetType"), "原Agent计划默认RUN类型");
            equal(false, saved.get("systemManaged"), "原Agent计划非内置");
            equal("agent-1", saved.get("resourceId"), "保持资源入口");
            equal(1, f.service.list(USER).size(), "普通人员只看自己计划");
            equal(2, f.service.list(OTHER_ADMIN).size(), "管理员不越权查看他人普通计划");
            denied(() -> f.service.get(OTHER_ADMIN, id), 403, "PERMISSION_DENIED");
            equal("更新", f.service.save(USER, id, Map.of("name", "更新", "targetType", "RUN", "systemManaged", false)).get("name"), "普通计划允许回传类型标记并编辑");
            equal("RUN", f.service.previewCreation(USER, request).get("targetType"), "对话式创建预览兼容");
            equal("RUN", f.service.saveCreation(USER, request, 1).get("targetType"), "对话式创建保存兼容");
        }
    }

    private static void duplicateAdmission() throws Exception {
        try (Fixture f = new Fixture()) {
            f.service.initialize(); f.blockHttp = true;
            var accepted = f.service.trigger(ADMIN, INVESTMENT, "same-request");
            equal(true, f.started.await(5, TimeUnit.SECONDS), "后台执行已进入HTTP客户端");
            String triggerId = accepted.get("id").toString();
            equal("RUNNING", f.data.getScheduleTrigger(triggerId).data().get("status"), "外部调用前持久推进RUNNING");
            equal(0L, f.countAction("SCHEDULE_TRIGGER_COMPLETED"), "手动触发在途不提前记录完成");
            equal(1L, f.countAction("SCHEDULE_TRIGGER_ACCEPTED"), "新手动请求只记录一次受理");
            for (int i=0; i<20; i++) equal(triggerId, f.service.trigger(ADMIN, INVESTMENT, "same-request").get("id"), "相同请求复用触发ID");
            equal(1L, f.countAction("SCHEDULE_TRIGGER_ACCEPTED"), "在途重复请求不重复记录受理");
            equal("SKIPPED_OVERLAP",f.service.trigger(ADMIN, INVESTMENT,"other-request").get("status"),"不同手工请求重叠同样跳过");
            equal(1L, f.countAction("SCHEDULE_TRIGGER_SKIPPED_OVERLAP"), "手动重叠只记录跳过终态");
            equal(1L, f.countAction("SCHEDULE_TRIGGER_ACCEPTED"), "跳过请求不伪装成功受理");
            var current = f.data.getSchedule(INVESTMENT);
            var schedule = new LinkedHashMap<>(current.data()); schedule.put("nextAt", Instant.now().minusSeconds(1).toString());
            f.data.saveSchedule(INVESTMENT, "star", null, schedule);
            f.service.tick();
            equal(1, f.httpCalls.get(), "重复请求及tick只执行一次HTTP");
            equal(true, f.service.triggers(ADMIN, INVESTMENT).stream().anyMatch(t -> "SKIPPED_OVERLAP".equals(t.get("status"))), "定时与手工重叠落账跳过");
            f.release.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while ("RUNNING".equals(f.data.getScheduleTrigger(triggerId).data().get("status")) && System.nanoTime()<deadline) Thread.sleep(10);
            var terminal = f.data.getScheduleTrigger(triggerId).data();
            equal("FAILED", terminal.get("status"), "内部异常明确失败");
            equal(false, terminal.containsKey("runId"), "HTTP无RunID");
            equal("内部HTTP执行失败，请检查服务诊断", terminal.get("summary"), "不公开内部异常正文");
            equal(0, f.freshCalls.get(), "调度层不重复刷新HTTP执行身份");
            equal(1, f.httpCalls.get(), "重复请求实际HTTP分支只调用一次");
            var event = f.awaitAudit(triggerId);
            equal("SCHEDULE_TRIGGER_FAILED", Values.object(Values.object(event, "details"), "operation").get("errorCode"), "内部异常只审计稳定错误码");
            equal(false, new ObjectMapper().writeValueAsString(event).contains("probe-credential-not-to-leak"), "审计不保存原始异常正文");
        }
    }

    private static void investmentManualPrincipal() throws Exception {
        try (Fixture f = new Fixture()) {
            f.service.initialize();
            var accepted = f.service.trigger(OTHER_ADMIN, INVESTMENT, "manual-principal");
            String triggerId = accepted.get("id").toString();
            equal(OTHER_ADMIN.userId(), f.data.getScheduleTrigger(triggerId).ownerId(), "投资手动触发记录真实发起人");
            equal(triggerId, f.service.trigger(OTHER_ADMIN, INVESTMENT, "manual-principal").get("id"), "同一发起人幂等重放");
            var other = f.service.trigger(ADMIN, INVESTMENT, "manual-principal");
            equal(false, triggerId.equals(other.get("id")), "不同发起人的请求键隔离");
            equal(ADMIN.userId(), f.data.getScheduleTrigger(other.get("id").toString()).ownerId(), "第二位发起人的执行归属独立");
            equal("star", f.data.getSchedule(INVESTMENT).ownerId(), "内置计划保留系统所有者");
        }
    }

    private static void skippedTerminals() throws Exception {
        for (String status : List.of("SKIPPED_MISFIRE", "SKIPPED_OVERLAP", "SKIPPED_QUEUE_FULL")) try (Fixture f = new Fixture()) {
            f.service.initialize();
            var current = f.data.getSchedule(INVESTMENT);
            var schedule = new LinkedHashMap<>(current.data());
            schedule.put("nextAt", Instant.now().minusSeconds(30).toString());
            schedule.put("misfirePolicy", "SKIPPED_MISFIRE".equals(status) ? "SKIP" : "COALESCE");
            schedule.put("overlapPolicy", "SKIPPED_QUEUE_FULL".equals(status) ? "QUEUE" : "SKIP");
            schedule.put("maxQueued", 1);
            f.data.saveSchedule(INVESTMENT, "star", null, schedule);
            if (!"SKIPPED_MISFIRE".equals(status)) {
                f.data.createScheduleTrigger("active", "star", INVESTMENT,
                        Map.of("targetType", "HTTP", "status", "RUNNING", "scheduledAt", Instant.now().toString()));
                if ("SKIPPED_QUEUE_FULL".equals(status))
                    f.data.createScheduleTrigger("queued", "star", INVESTMENT,
                            Map.of("targetType", "HTTP", "status", "QUEUED", "scheduledAt", Instant.now().toString()));
            }
            f.service.tick();
            var skipped = f.service.triggers(ADMIN, INVESTMENT).stream().filter(row -> status.equals(row.get("status"))).findFirst().orElseThrow();
            String id = skipped.get("id").toString();
            var event = f.awaitAudit(id);
            equal("SCHEDULE_TRIGGER_" + status, event.get("action"), "按已提交策略跳过类型审计");
            equal("system:schedule", event.get("userId"), "自动跳过明确系统来源");
            equal(id, event.get("resourceId"), "跳过终态关联触发ID");
            equal(1, f.auditEvents.size(), "跳过只记录一条终态");
            equal(0, f.httpCalls.get(), "跳过不执行内部HTTP");
            equal(0, f.auditBeforeBusinessExit.get(), "跳过业务事务退出后审计");
            equal(0, f.auditBeforeTerminal.get(), "跳过终态先落账再审计");
            f.service.tick();
            equal(1, f.auditEvents.size(), "后续tick不重复记录已跳过终态");
        }
    }

    private static void manualAdmissionAudit() throws Exception {
        try (Fixture f = new Fixture()) {
            f.service.initialize(); f.success = true;
            var first = f.service.trigger(ADMIN.withRequest("human-request"), METAL, "idempotent-request");
            String id = first.get("id").toString();
            f.awaitAudit(id);
            equal(1L, f.countAction("SCHEDULE_TRIGGER_ACCEPTED"), "首次人工领取才记录成功受理");
            var accepted = f.auditEvents.stream().filter(event -> "SCHEDULE_TRIGGER_ACCEPTED".equals(event.get("action"))).findFirst().orElseThrow();
            equal("star", accepted.get("userId"), "人工受理保留真实操作人");
            equal("human-request", accepted.get("requestId"), "人工受理保留原请求ID");
            equal(id, accepted.get("resourceId"), "受理关联真实触发ID");
            for (int i = 0; i < 20; i++)
                equal("SUCCEEDED", f.service.trigger(ADMIN, METAL, "idempotent-request").get("status"), "重复请求返回既有终态");
            equal(1L, f.countAction("SCHEDULE_TRIGGER_ACCEPTED"), "既有终态不重复记录受理");
            equal(1L, f.countAction("SCHEDULE_TRIGGER_COMPLETED"), "既有终态不重复记录完成");
            equal(1, f.httpCalls.get(), "重复终态请求不重放HTTP");
        }
    }

    private static void ordinaryTerminal() throws Exception {
        for (String status : List.of("COMPLETED", "FAILED", "CANCELLED", "INTERRUPTED")) try (Fixture f = new Fixture()) {
            f.service.initialize();
            var schedule = f.service.save(USER, null, Map.of("resourceId", "agent-1", "kind", "CRON", "cron", "0 0 2 * * *", "enabled", false));
            var run = new RunRow();
            run.id = "ordinary-run"; run.ownerPrincipalId = "user"; run.entryResourceId = "agent-1";
            run.runStatus = status; run.statusCd = "VALID"; run.version = 1;
            run.createdAt = run.updatedAt = run.acceptedAt = Timestamp.from(Instant.now());
            if (!"COMPLETED".equals(status)) run.errorCode = "SYNTHETIC_RUN_TERMINAL";
            f.runRows.put(run.id, run);
            f.data.createScheduleTrigger("ordinary-trigger", "user", schedule.get("id").toString(),
                    Map.of("targetType", "RUN", "status", "RUNNING", "runId", run.id, "scheduledAt", Instant.now().toString()));
            f.service.tick();
            equal(status, f.data.getScheduleTrigger("ordinary-trigger").data().get("status"), "普通Run真实终态回写触发账本");
            var event = f.awaitAudit("ordinary-trigger");
            equal("CANCELLED".equals(status) ? "SCHEDULE_TRIGGER_CANCELLED" : "SCHEDULE_TRIGGER_COMPLETED", event.get("action"), "普通Run终态动作");
            var operation = Values.object(Values.object(event, "details"), "operation");
            equal(List.of("FAILED", "INTERRUPTED").contains(status) ? "FAILED" : "SUCCEEDED", operation.get("outcome"), "普通Run终态结果");
            equal(run.id, f.data.getScheduleTrigger("ordinary-trigger").data().get("runId"), "审计不替换原Run关联");
            f.service.tick();
            equal(1, f.auditEvents.size(), "普通Run终态只记录一次");
            equal(0, f.auditBeforeBusinessExit.get(), "普通Run终态事务退出后审计");
            equal(0, f.auditBeforeTerminal.get(), "普通Run终态先保存后审计");
        }
    }

    private static void nightlyDirectoryAudit() throws Exception {
        for (boolean success : List.of(true, false)) try (Fixture f = new Fixture()) {
            var directory = new UserHubService(null, null, f.audit) {
                @Override public Map<String,Object> syncDepartments() {
                    if (!success) throw new ApiException(502, "SYNTHETIC_DIRECTORY_FAILURE", "probe-directory-private-error");
                    return Map.of("batchId", "nightly-batch", "count", 1);
                }
            };
            directory.nightlyDepartments();
            equal(1, f.auditEvents.size(), "夜间目录任务记录实际结果");
            var event = f.auditEvents.getFirst();
            equal("system:directory-sync", event.get("userId"), "夜间目录不冒充本地管理员");
            equal("ORGANIZATION_SYNC_COMPLETED", event.get("action"), "夜间目录完成动作");
            equal(true, java.util.UUID.fromString(event.get("requestId").toString()) != null, "夜间任务有独立可关联ID");
            var operation = Values.object(Values.object(event, "details"), "operation");
            equal(success ? "SUCCEEDED" : "FAILED", operation.get("outcome"), "夜间目录真实结果");
            if (success) equal("nightly-batch", Values.object(operation, "target").get("id"), "成功目录任务关联实际同步批次");
            else equal("SYNTHETIC_DIRECTORY_FAILURE", operation.get("errorCode"), "失败目录任务仅保留稳定码");
            equal(false, new ObjectMapper().writeValueAsString(event).contains("probe-directory-private-error"), "目录审计不保存异常正文");
        }
    }

    private static void httpDoesNotBlockRun() throws Exception {
        try (Fixture f = new Fixture(true)) {
            f.service.initialize();
            Instant due=Instant.now().minusSeconds(1);
            for(String id:List.of(INVESTMENT,METAL)) {
                var current=f.data.getSchedule(id);var data=new LinkedHashMap<>(current.data());data.put("nextAt",due.toString());
                f.data.saveSchedule(id,"star",null,data);
            }
            f.service.tick();
            equal(true,f.httpBothEntered.await(5,TimeUnit.SECONDS),"两个真实回环HTTP同时在途");
            equal(2,f.httpInFlight.get(),"两个HTTP均等待响应");
            var ordinary=f.service.save(USER,null,Map.of("resourceId","agent-1","kind","CRON","cron","0 0 2 * * *","enabled",false));
            long started=System.nanoTime();
            f.service.trigger(USER,ordinary.get("id").toString(),"run-during-http");
            equal(true,f.runEntered.await(1,TimeUnit.SECONDS),"双HTTP在途时普通RUN及时进入startScheduled");
            long elapsed=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started);
            equal(true,f.actualRunMethod.get(),"观察到真实RunService.startScheduled调用栈");
            equal(2,f.httpInFlight.get(),"普通RUN进入时HTTP尚未释放");
            equal(1,f.freshCalls.get(),"仅普通RUN刷新一次身份，HTTP在controller边界校验");
            System.out.println("HTTP_RUN_ISOLATION_PASSED activeHttp="+f.httpInFlight.get()+" runAdmissionMs="+elapsed+" runThread="+f.runThread);
        }
    }

    private static void httpOutcomes() throws Exception {
        for (boolean success : List.of(true,false)) try (Fixture f = new Fixture()) {
            f.service.initialize(); f.success=success; f.safeFailure=!success;
            String id=f.service.trigger(ADMIN,METAL,"outcome").get("id").toString();
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            while(List.of("CLAIMED","RUNNING").contains(f.data.getScheduleTrigger(id).data().get("status"))&&System.nanoTime()<deadline)Thread.sleep(10);
            var result=f.data.getScheduleTrigger(id).data();
            equal(success?"SUCCEEDED":"FAILED",result.get("status"),"HTTP正常终态");
            equal(success?"合成HTTP已完成":"合成安全原因",result.get("summary"),"HTTP安全摘要");
            equal(true,result.containsKey("startedAt")&&result.containsKey("finishedAt"),"HTTP起止时间");
            equal(false,result.containsKey("runId"),"HTTP不产生RunID");
            equal(1,f.httpCalls.get(),"HTTP只调用一次");
            var event=f.awaitAudit(id);
            equal("system:schedule",event.get("userId"),"终态审计使用系统任务来源");
            equal(id,event.get("requestId"),"终态以真实触发ID关联");
            equal("SCHEDULE_TRIGGER_COMPLETED",event.get("action"),"真实完成事件");
            var operation=Values.object(Values.object(event,"details"),"operation");
            equal(success?"SUCCEEDED":"FAILED",operation.get("outcome"),"审计与已提交终态一致");
            equal("计划调度任务",operation.get("actorName"),"不会把系统执行冒充人员操作");
            if(success)equal(id,Values.object(operation,"target").get("id"),"成功对象为真实触发ID");
            else equal("SYNTHETIC_FAILURE",operation.get("errorCode"),"安全失败码保留");
            equal(0,f.auditBeforeBusinessExit.get(),"业务事务退出后才写审计");
            equal(0,f.auditBeforeTerminal.get(),"终态保存后才写审计");
            equal(false,new ObjectMapper().writeValueAsString(event).contains("合成安全原因"),"审计不复制HTTP摘要");
        }
    }

    private static Actor actor(String id, boolean admin) {
        return new Actor(id, id, List.of(), List.of(), List.of(), admin, Map.of(), "", "");
    }

    private static void equal(Object expected, Object actual, String message) {
        checks++;
        if (!Objects.equals(expected, actual)) throw new AssertionError(message + " expected=" + expected + " actual=" + actual);
    }

    private static void denied(Runnable work, int status, String code) {
        try { work.run(); } catch (ApiException failure) {
            equal(status, failure.status(), "拒绝状态"); equal(code, failure.code(), "拒绝错误码"); return;
        }
        throw new AssertionError("应拒绝 " + code);
    }

    private static final class Fixture implements AutoCloseable {
        final Map<String,ScheduleRow> rows = new ConcurrentHashMap<>();
        final Map<String,ScheduleTriggerRow> triggers = new ConcurrentHashMap<>();
        final Map<String,RunRow> runRows = new ConcurrentHashMap<>();
        final Map<String,AuditRow> auditRows = new ConcurrentHashMap<>();
        final List<Map<String,Object>> auditEvents = new CopyOnWriteArrayList<>();
        final AtomicInteger auditBeforeBusinessExit = new AtomicInteger(), auditBeforeTerminal = new AtomicInteger();
        final ThreadLocal<Integer> businessDepth = ThreadLocal.withInitial(() -> 0);
        AuditHeadRow auditHead;
        final RuntimeData data;
        final ScheduleService service;
        final ManagementAudit audit;
        final RunService realRuns;
        final AtomicInteger freshCalls = new AtomicInteger();
        final AtomicInteger httpCalls = new AtomicInteger();
        final CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        final CountDownLatch httpBothEntered=new CountDownLatch(2),httpFinished=new CountDownLatch(2),runEntered=new CountDownLatch(1);
        final AtomicInteger httpInFlight=new AtomicInteger();
        final AtomicBoolean actualRunMethod=new AtomicBoolean();
        HttpServer server;
        ExecutorService serverWorkers;
        volatile String runThread;
        volatile boolean blockHttp;
        volatile boolean success, safeFailure;

        Fixture() throws Exception {this(false);}

        Fixture(boolean realHttp) throws Exception {
            TransactionTemplate tx = new TransactionTemplate() {
                @Override public synchronized <T> T execute(TransactionCallback<T> action) {
                    businessDepth.set(businessDepth.get() + 1);
                    try { return action.doInTransaction(new SimpleTransactionStatus()); }
                    finally { businessDepth.set(businessDepth.get() - 1); }
                }
            };
            TransactionMapper locks = (TransactionMapper) Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{TransactionMapper.class}, (p,m,a) -> null);
            PersistenceSupport support = new PersistenceSupport(new ObjectMapper(), locks, tx);
            AssetData assets = new AssetData(support, null, null, null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null, null, null, null, null) {
                @Override public Map<String,String> resolveSnapshots(Map<String,Map<String,Object>> snapshots) {
                    return Map.of("agent-1", "agent-revision-1");
                }
            };
            RuntimeMapper mapper = (RuntimeMapper) Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{RuntimeMapper.class}, (p,m,a) -> {
                switch (m.getName()) {
                    case "findSchedule": return rows.get(a[0]);
                    case "findScheduleTrigger": return triggers.get(a[0]);
                    case "insertSchedule": case "updateSchedule": {
                        var row = (ScheduleRow)a[0]; rows.put(row.id, row); return 1;
                    }
                    case "insertScheduleTrigger": case "updateScheduleTrigger": {
                        var row = (ScheduleTriggerRow)a[0]; triggers.put(row.id, row); return 1;
                    }
                    case "listSchedulesByOwner": return rows.values().stream().filter(r -> r.ownerPrincipalId.equals(a[0])).toList();
                    case "pageSchedules": return schedules((ListQuery)a[0]);
                    case "scheduleSummary": {
                        var query = (ListQuery)a[0]; var all = new ListQuery(query.owner, query.q, null);
                        all.includeSystemSchedules=query.includeSystemSchedules; var matching=schedules(all);
                        var summary=new ScheduleSummaryRow();summary.total=matching.size();summary.enabled=matching.stream().filter(r->r.enabled).count();
                        summary.disabled=summary.total-summary.enabled;return summary;
                    }
                    case "listSchedulesForTick": return rows.values().stream().filter(r -> Boolean.TRUE.equals(r.enabled)&&r.nextAt!=null&&!r.nextAt.after((Timestamp)a[0])).toList();
                    case "listTriggersBySchedule": return triggers.values().stream().filter(r -> r.scheduleId.equals(a[0])).toList();
                    case "listActiveTriggers": return triggers.values().stream().filter(r -> List.of("CLAIMED","RUNNING","QUEUED").contains(r.triggerStatus)).toList();
                    case "findRun": {
                        if (runRows.containsKey(a[0])) return runRows.get(a[0]);
                        throw new AssertionError("HTTP调度和恢复不应查询虚构Run");
                    }
                    case "findSession": {
                        actualRunMethod.set(java.util.Arrays.stream(Thread.currentThread().getStackTrace())
                                .anyMatch(frame->frame.getClassName().equals(RunService.class.getName())&&frame.getMethodName().equals("startScheduled")));
                        runThread=Thread.currentThread().getName();runEntered.countDown();
                        throw new ApiException(409,"SYNTHETIC_RUN_BOUNDARY","合成Run入口已观察，不调用模型");
                    }
                    default:
                        if (m.getReturnType() == List.class) return List.of();
                        if (m.getReturnType() == int.class) return 1;
                        if (m.getReturnType() == long.class) return 0L;
                        return null;
                }
            });
            data = new RuntimeData(mapper, support, assets);
            IdentityService identity = new IdentityService(null, null, null, null, "simulated", "") {
                @Override public Actor current(Actor actor) { return actor; }
                @Override public Actor freshActor(String userId) { freshCalls.incrementAndGet();return "user".equals(userId)?USER:ADMIN; }
                public Actor localAdministrator() { freshCalls.incrementAndGet();return ADMIN; }
                public String ensureLocalScheduleOwner() { return "star"; }
            };
            AccessService access = new AccessService(null, null, null, identity) {
                @Override public void requireOwner(Actor actor, String owner) {
                    if (!actor.userId().equals(owner)) throw new ApiException(403, "PERMISSION_DENIED", "无权访问");
                }
                @Override public ExecutionScope scope(Actor actor, String request, String resource) {
                    if("agent-1".equals(resource))return new ExecutionScope(actor,request,resource,Map.of(resource,Map.of("publishedVersion",1L)));
                    throw new AssertionError("伪造字段应在读取入口之前拒绝");
                }
                @Override public void requireUse(ExecutionScope scope,String targetId) {
                    if(!"agent-1".equals(targetId))throw new AssertionError("意外的普通RUN入口");
                }
            };
            InternalScheduleHttpClient client;
            if(realHttp) {
                server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);serverWorkers=Executors.newFixedThreadPool(2);server.setExecutor(serverWorkers);
                var environment=new StandardEnvironment();environment.getPropertySources().addFirst(new MapPropertySource("schedule-probe",Map.of("local.server.port",server.getAddress().getPort())));
                client=new InternalScheduleHttpClient(environment,new ObjectMapper());
                InternalScheduleHttpClient actualClient=client;
                server.createContext(InternalScheduleHttpClient.PATH,exchange->{
                    String id=exchange.getRequestURI().getPath().substring(InternalScheduleHttpClient.PATH.length());
                    actualClient.consume(id,exchange.getRequestHeaders().getFirst(InternalScheduleHttpClient.TRIGGER_HEADER),exchange.getRequestHeaders().getFirst(InternalScheduleHttpClient.TICKET_HEADER));
                    httpInFlight.incrementAndGet();httpBothEntered.countDown();
                    try {
                        if(!release.await(10,TimeUnit.SECONDS))throw new AssertionError("探针未释放真实HTTP响应");
                        byte[] body="{\"successful\":true,\"summary\":\"loopback completed\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                        exchange.getResponseHeaders().add("Content-Type","application/json");exchange.sendResponseHeaders(200,body.length);exchange.getResponseBody().write(body);
                    }catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
                    finally{exchange.close();httpInFlight.decrementAndGet();httpFinished.countDown();}
                });
                server.start();
            }else client=new InternalScheduleHttpClient(new StandardEnvironment(),new ObjectMapper()) {
                @Override public String execute(String scheduleId,String triggerId) {
                    httpCalls.incrementAndGet();started.countDown();
                    if(blockHttp)try{if(!release.await(5,TimeUnit.SECONDS))throw new AssertionError("探针未释放合成HTTP");}
                    catch(InterruptedException interrupted){throw new AssertionError(interrupted);}
                    if(success)return "合成HTTP已完成";
                    if(safeFailure)throw new ApiException(502,"SYNTHETIC_FAILURE","合成安全原因");
                    throw new IllegalStateException("Authorization=probe-credential-not-to-leak");
                }
            };
            realRuns=realHttp?new RunService(data,access,identity,null,null,null,null,1,8):null;
            PlatformTransactionManager manager = new PlatformTransactionManager() {
                public TransactionStatus getTransaction(TransactionDefinition definition) { return new SimpleTransactionStatus(); }
                public void commit(TransactionStatus status) { }
                public void rollback(TransactionStatus status) { }
            };
            PersistenceSupport auditSupport = new PersistenceSupport(new ObjectMapper(), locks, new TransactionTemplate(manager));
            OperationsMapper auditMapper = (OperationsMapper) Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{OperationsMapper.class}, (p,m,a) -> {
                return switch (m.getName()) {
                    case "findAudit" -> auditRows.get(a[0]);
                    case "insertAudit" -> {
                        var row = (AuditRow)a[0];
                        if (businessDepth.get() > 0) auditBeforeBusinessExit.incrementAndGet();
                        var trigger = triggers.get(row.resourceRef == null || row.resourceRef.isBlank() ? row.requestId : row.resourceRef);
                        if (row.actionCode.startsWith("SCHEDULE_TRIGGER") && !"SCHEDULE_TRIGGER_ACCEPTED".equals(row.actionCode)
                                && (trigger == null || List.of("CLAIMED", "RUNNING", "QUEUED").contains(trigger.triggerStatus)))
                            auditBeforeTerminal.incrementAndGet();
                        auditRows.put(row.id, row); auditEvents.add(auditSupport.object(row.hashBodyJson)); yield 1;
                    }
                    case "auditOrganizations" -> List.of();
                    case "findAuditHead" -> auditHead;
                    case "chainedAuditCount" -> (long)auditRows.size();
                    case "insertAuditHead", "updateAuditHead" -> { auditHead = (AuditHeadRow)a[0]; yield 1; }
                    default -> throw new AssertionError("意外审计Mapper方法 " + m.getName());
                };
            });
            var operations = new OperationsData(auditMapper, auditSupport);
            audit = new ManagementAudit(new OperationAuditService(new AuditChainService(operations, auditSupport, manager), auditSupport));
            service = new ScheduleService(data, identity, access, realRuns, assets, client, null, audit);
        }

        Map<String,Object> awaitAudit(String triggerId) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            do {
                var event = auditEvents.stream().filter(row -> triggerId.equals(row.get("requestId"))).findFirst();
                if (event.isPresent()) return event.get();
                Thread.sleep(10);
            } while (System.nanoTime() < deadline);
            throw new AssertionError("未找到触发终态审计 " + triggerId);
        }

        long countAction(String action) { return auditEvents.stream().filter(event -> action.equals(event.get("action"))).count(); }

        private List<ScheduleRow> schedules(ListQuery query) throws ReflectiveOperationException {
            boolean includeSystem;
            try { includeSystem = ListQuery.class.getField("includeSystemSchedules").getBoolean(query); }
            catch (NoSuchFieldException missing) { includeSystem = false; }
            var result = new ArrayList<ScheduleRow>();
            for (var row : rows.values()) {
                boolean system;
                try { system = Boolean.TRUE.equals(ScheduleRow.class.getField("systemManaged").get(row)); }
                catch (NoSuchFieldException missing) { system = false; }
                if ((system ? includeSystem : row.ownerPrincipalId.equals(query.owner))
                        &&(query.q.isEmpty()||(row.id+" "+row.name).contains(query.q))) result.add(row);
            }
            return result.stream().skip(query.offset).limit(query.limit==null?Long.MAX_VALUE:query.limit).toList();
        }

        @Override public void close() {
            release.countDown();
            if(server!=null)try{httpFinished.await(5,TimeUnit.SECONDS);}catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
            service.close();if(realRuns!=null)realRuns.shutdown();
            if(server!=null)server.stop(0);if(serverWorkers!=null)serverWorkers.shutdownNow();
        }
    }
}
