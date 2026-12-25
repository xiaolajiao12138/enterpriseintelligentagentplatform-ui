package com.shenzhenenergy.newplatform.operations;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.PageRequest;
import com.shenzhenenergy.newplatform.core.PageResult;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.persistence.operations.OperationsData;
import com.shenzhenenergy.newplatform.persistence.operations.OperationsFilter;
import com.shenzhenenergy.newplatform.persistence.operations.OperationsMapper;
import com.shenzhenenergy.newplatform.persistence.operations.TraceRow;
import com.shenzhenenergy.newplatform.persistence.operations.UsageAggregateRow;
import com.shenzhenenergy.newplatform.persistence.operations.UsageRow;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** 治理只读投影：SQL筛选、分页和聚合，只输出白名单诊断元数据。 */
@Service
public final class OperationsQueryService {
    private final OperationsData data;
    private final OperationsMapper mapper;
    private final PersistenceSupport support;
    private final AccessService access;
    /** 直接复用治理与计量关系模型，不读取消息、模型提示或供应商原始响应。 */
    public OperationsQueryService(OperationsData data, OperationsMapper mapper, PersistenceSupport support, AccessService access) {
        this.data = data;
        this.mapper = mapper;
        this.support = support;
        this.access = access;
    }

    /** 时间按UTC解释；to为排他上界，未传时间的追踪与审计保留全历史。 */
    public record Filter(String userId,String orgId,String from,String to,String resourceId,String status,String action,String module,String range,String q){
        /** 只解析既有查询契约；客户端条件无法扩大服务端主体范围。 */
        public static Filter of(Map<String,String> values){return new Filter(values.getOrDefault("userId",""),values.getOrDefault("orgId",""),values.getOrDefault("from",""),values.getOrDefault("to",""),values.getOrDefault("resourceId",""),values.getOrDefault("status",""),values.getOrDefault("action",""),values.getOrDefault("module",""),values.getOrDefault("range","DAY"),values.getOrDefault("q",""));}
    }

    /** 运行筛选及分页在SQL内完成，只装配本次已筛出的元数据。 */
    public List<Map<String,Object>> traces(Actor actor,Filter filter){
        OperationsFilter query=query(actor,filter,window(filter,false));List<Map<String,Object>> result=new ArrayList<>();
        while(true){List<TraceRow> page=mapper.queryTraces(query);
            for(TraceRow row:page)result.add(traceView(row));
            if(page.size()<query.limit)return result;TraceRow last=page.get(page.size()-1);query.beforeAt=last.acceptedAt;query.beforeId=last.id;}
    }

    private static OperationsData.PublishedAuditRef publishedAuditRef(RecordDocument source) {
        Map<String, Object> details = Values.object(source.data(), "details");
        Object version = details.get("publishedVersion");
        String id = Values.text(source.data(), "resourceId");
        return "RESOURCE_PUBLISHED".equals(Values.text(source.data(), "action")) && !id.isBlank() && version instanceof Number number && number.longValue() > 0
                ? new OperationsData.PublishedAuditRef(id, number.longValue()) : null;
    }

    /** 用量白名单查询沿用既有NULL转-1的接口语义，数据库不将未知量伪造为零。 */
    public List<Map<String,Object>> ledger(Actor actor,Filter filter){
        OperationsFilter query=query(actor,filter,window(filter,false));List<Map<String,Object>> result=new ArrayList<>();
        while(true){List<UsageRow> page=mapper.queryUsage(query);for(UsageRow row:page)result.add(usageView(row));
            if(page.size()<query.limit)return result;UsageRow last=page.get(page.size()-1);query.beforeAt=last.startedAt;query.beforeId=last.id;}
    }

    /** 页面追踪按原权限和筛选条件计数，只读取本次LIMIT/OFFSET窗口。 */
    public Object traces(Actor actor,Filter filter,PageRequest page){
        if(page==null)return traces(actor,filter);
        OperationsFilter query=query(actor,filter,window(filter,false));query.limit=page.pageSize();query.offset=page.offset();
        List<Map<String,Object>> items=mapper.queryTraces(query).stream().map(this::traceView).toList();
        return PageResult.of(page,items,mapper.countTraces(query));
    }

    /**
     * 历史只投影原来存在的字段；不读取当前包、角色、人员或组织名称。
     */
    private static Map<String, Object> legacyOperation(RecordDocument source, Map<OperationsData.PublishedAuditRef, OperationsData.PublishedAuditTarget> names) {
        Map<String, Object> body = source.data(), details = Values.object(body, "details"), result = new LinkedHashMap<>(), target = new LinkedHashMap<>();
        String action = Values.text(body, "action");
        if (body.containsKey("resourceId")) target.put("id", body.get("resourceId"));
        if (action.startsWith("RESOURCE_BUNDLE_")) target.put("type", "RESOURCE_BUNDLE");
        else if (action.startsWith("ROLE_")) target.put("type", "ROLE");
        else if (details.containsKey("resourceType")) target.put("type", details.get("resourceType"));
        else if (details.containsKey("type")) target.put("type", details.get("type"));
        if (details.containsKey("version")) target.put("recordVersion", details.get("version"));
        if (details.containsKey("publishedVersion")) target.put("publishedVersion", details.get("publishedVersion"));
        OperationsData.PublishedAuditRef reference = publishedAuditRef(source);
        OperationsData.PublishedAuditTarget published = reference == null ? null : names.get(reference);
        if (published != null) {
            if (published.name != null) {
                target.put("name", published.name);
                target.put("nameSource", "PUBLISHED_VERSION");
            }
            if (published.type != null) target.put("type", published.type);
        }
        if (!target.isEmpty()) result.put("target", target);
        String assignmentSource = switch (action) {
            case "RESOURCE_BUNDLE_GRANTED", "RESOURCE_BUNDLE_GRANT_REVOKED" -> "DIRECT";
            case "ROLE_ASSIGNED", "ROLE_ASSIGNMENT_REVOKED" -> "ROLE";
            default -> null;
        };
        if (assignmentSource != null) {
            Map<String, Object> assignment = new LinkedHashMap<>(), subject = new LinkedHashMap<>();
            assignment.put("source", assignmentSource);
            if (details.containsKey("subjectType")) subject.put("type", details.get("subjectType"));
            if (details.containsKey("subjectId")) subject.put("id", details.get("subjectId"));
            if (!subject.isEmpty()) assignment.put("subject", subject);
            if (details.containsKey("orgScope")) assignment.put("orgScope", details.get("orgScope"));
            String relationshipKey = "DIRECT".equals(assignmentSource) ? "grantId" : "assignmentId";
            if (details.containsKey(relationshipKey)) assignment.put("relationshipId", details.get(relationshipKey));
            if ("DIRECT".equals(assignmentSource) && details.containsKey("actions")) {
                Map<String, Object> bundle = new LinkedHashMap<>();
                if (body.containsKey("resourceId")) bundle.put("id", body.get("resourceId"));
                bundle.put("actions", details.get("actions"));
                assignment.put("bundles", List.of(bundle));
            }
            result.put("assignment", assignment);
        }
        if (action.endsWith("FAILED")) result.put("outcome", "FAILED");
        else if (action.endsWith("SUCCEEDED")) result.put("outcome", "SUCCEEDED");
        if (details.containsKey("errorCode")) result.put("errorCode", details.get("errorCode"));
        return result;
    }

    private static Map<String, Object> summary(RecordDocument source, Map<String, Object> operation) {
        Map<String, Object> assignment = Values.object(operation, "assignment"), result = new LinkedHashMap<>();
        result.put("actorName", operation.get("actorName"));
        result.put("target", operation.get("target"));
        result.put("subject", assignment.get("subject"));
        result.put("source", assignment.get("source"));
        result.put("orgScope", assignment.get("orgScope"));
        result.put("resourceCount", resourceCount(source, operation));
        result.put("outcome", operation.get("outcome"));
        result.put("errorCode", operation.get("errorCode"));
        return result;
    }

    /** 页面账本对调用主表计数，组织条件使用EXISTS以免重复分页。 */
    public Object ledger(Actor actor,Filter filter,PageRequest page){
        if(page==null)return ledger(actor,filter);
        OperationsFilter query=query(actor,filter,window(filter,false));query.limit=page.pageSize();query.offset=page.offset();
        List<Map<String,Object>> items=mapper.queryUsage(query).stream().map(this::usageView).toList();
        return PageResult.of(page,items,mapper.countUsage(query));
    }

    private static Integer resourceCount(RecordDocument source, Map<String, Object> operation) {
        Object bundles = Values.object(operation, "assignment").get("bundles");
        if (bundles == null) {
            Map<String, Object> changes = Values.object(operation, "bundles");
            bundles = changes.get(Values.text(source.data(), "action").endsWith("DELETED") ? "before" : "after");
        }
        if (!(bundles instanceof List<?> list)) return null;
        var ids = new LinkedHashSet<String>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> bundle) || !(bundle.get("resources") instanceof List<?> resources))
                return null;
            for (Object value : resources)
                if (value instanceof Map<?, ?> resource && resource.get("id") != null)
                    ids.add(resource.get("id").toString());
        }
        return ids.size();
    }

    /** 身份、组织、动作、模块与时间在SQL筛选；绝不把hash_body_json透传到HTTP。 */
    public List<Map<String,Object>> audits(Actor actor,Filter filter,boolean mcpOnly){
        OperationsFilter query=query(actor,filter,window(filter,false));query.mcpOnly=mcpOnly;List<Map<String,Object>> result=new ArrayList<>();
        while(true){List<RecordDocument> page=data.queryAudits(query);
            Map<OperationsData.PublishedAuditRef, OperationsData.PublishedAuditTarget> names = publishedAuditTargets(page);
            for (RecordDocument source : page) result.add(auditView(source, operation(source, actor, names)));
            if(page.size()<query.limit)return result;RecordDocument last=page.get(page.size()-1);query.beforeAt=Timestamp.from(Instant.parse(Values.text(last.data(),"timestamp")).truncatedTo(ChronoUnit.MICROS));query.beforeId=last.id();}
    }
    private Map<String,Object> usageView(UsageRow row){Map<String,Object> item=support.map(row);item.put("orgIds",mapper.callOrganizations(row.id));item.put("startedAt",support.instant(row.startedAt));if(row.finishedAt==null)item.remove("finishedAt");else item.put("finishedAt",support.instant(row.finishedAt));
                item.put("inputTokens",row.inputTokens==null?-1L:row.inputTokens);item.put("outputTokens",row.outputTokens==null?-1L:row.outputTokens);item.put("totalTokens",row.totalTokens==null?-1L:row.totalTokens);return item;}

    /** 页面审计及MCP日志共享原白名单投影与筛选，计数不受页面偏移影响。 */
    public Object audits(Actor actor,Filter filter,boolean mcpOnly,PageRequest page){
        if(page==null)return audits(actor,filter,mcpOnly);
        OperationsFilter query=query(actor,filter,window(filter,false));query.mcpOnly=mcpOnly;query.limit=page.pageSize();query.offset=page.offset();
        List<RecordDocument> sources = data.queryAudits(query);
        Map<OperationsData.PublishedAuditRef, OperationsData.PublishedAuditTarget> names = publishedAuditTargets(sources);
        List<Map<String, Object>> items = sources.stream().map(source -> auditView(source, operation(source, actor, names))).toList();
        return PageResult.of(page,items,mapper.countAudits(query));
    }

    /**
     * 不存在与无权读取统一返回404；主体约束在装配和校验证据前由SQL执行。
     */
    public Map<String, Object> audit(Actor actor, String id) {
        OperationsFilter query = new OperationsFilter();
        query.principalId = actor.admin() ? null : actor.userId();
        query.auditId = id;
        query.limit = 1;
        List<RecordDocument> records = data.queryAudits(query);
        if (records.isEmpty()) throw new ApiException(404, "NOT_FOUND", "审计记录不存在或无权查看");
        RecordDocument source = records.getFirst();
        Map<String, Object> operation = operation(source, actor, publishedAuditTargets(records));
        Map<String, Object> result = auditView(source, operation);
        result.put("operation", operation);
        return result;
    }

    private Map<String,Object> traceView(TraceRow row){Map<String,Object> item=new LinkedHashMap<>();item.put("id",row.id);item.put("runId",row.id);item.put("sessionId",row.sessionId);item.put("resourceId",row.resourceId);item.put("status",row.status);item.put("sequence",row.sequence);item.put("userId",row.userId);
                item.put("acceptedAt",support.instant(row.acceptedAt));item.put("createdAt",support.instant(row.acceptedAt));item.put("updatedAt",support.instant(row.updatedAt));putTime(item,"startedAt",row.startedAt);putTime(item,"finishedAt",row.finishedAt);if(row.errorCode!=null)item.put("errorCode",row.errorCode);
                boolean snapshot=mapper.runHasUsage(row.id);item.put("orgIds",snapshot?mapper.runOrganizations(row.id):mapper.userOrganizations(row.userId));item.put("orgIdsSource",snapshot?"CALL_SNAPSHOT":"CURRENT_MEMBERSHIP");
                if(row.finishedAt!=null)item.put("durationMs",Math.max(0,Duration.between((row.startedAt==null?row.acceptedAt:row.startedAt).toInstant(),row.finishedAt.toInstant()).toMillis()));return item;
    }

    private Map<String, Object> auditView(RecordDocument source, Map<String, Object> operation) {
        Map<String, Object> body = source.data(), details = Values.object(body, "details");
        Map<String, Object> row = pick(body, List.of("id", "userId", "orgIds", "runId", "requestId", "apiKeyId", "action", "resourceId", "module", "timestamp","chain"));
                row.putIfAbsent("module",Values.text(details,"resourceType",Values.text(details,"type","RUNTIME")));
        row.put("details", pick(details, List.of("durationMs", "errorCode", "errorType", "toolName", "resourceType", "type", "version", "publishedVersion", "bindingIds", "grantId", "assignmentId", "subjectType", "subjectId", "actions", "orgScope")));
                row.put("toolName",Values.text(details,"toolName"));row.put("errorCode",Values.text(details,"errorCode"));row.put("errorType",Values.text(details,"errorType"));row.put("durationMs",details.get("durationMs"));
        Map<String, Object> recorded = Values.object(details, "operation");
        String outcome = Values.text(recorded, "outcome"), legacyStatus = Values.text(body, "action").endsWith("FAILED") ? "FAILED" : Values.text(body, "action").endsWith("SUCCEEDED") ? "SUCCEEDED" : "RECORDED";
        row.put("status", Values.number(recorded, "schemaVersion", 0) == 1 && List.of("SUCCEEDED", "DENIED", "FAILED").contains(outcome) ? outcome : legacyStatus);
        row.put("chainStatus", body.containsKey("chain") ? "CHAINED" : "LEGACY_UNVERIFIED");
        row.put("summary", summary(source, operation));return row;}

    /** CSV与审计列表完全共用身份和筛选条件，并防止表格公式执行。 */
    public String csv(Actor actor, Filter filter) {
        return csv(actor, filter, false);
    }

    /**
     * 默认列保持原顺序；明细只序列化同一权限投影的类型化字段，逐页读取避免另存全量明细列表。
     */
    public String csv(Actor actor, Filter filter, boolean includeDetails) {
        List<String> columns = new ArrayList<>(List.of("id", "timestamp", "module", "action", "userId", "resourceId", "runId", "status", "toolName", "errorCode", "errorType", "durationMs", "chainStatus"));
        if (includeDetails) {
            columns.addAll(List.of("requestId", "apiKeyId", "actorName", "targetType", "targetId", "targetName", "targetRecordVersion", "targetPublishedVersion", "targetNameSource", "subjectType", "subjectId", "subjectName", "assignmentSource", "relationshipId", "orgScope", "resourceCount", "outcome", "operationErrorCode", "changes", "changedFields", "dependencies", "assignmentBundles", "capabilities", "bundlesBefore", "bundlesAfter", "addedResources", "removedResources", "addedMenus", "removedMenus"));
            if (actor.admin()) columns.add("affectedAudiences");
            columns.add("maintenance");
        }
        StringBuilder result = new StringBuilder("\uFEFF").append(String.join(",", columns)).append("\r\n");
        OperationsFilter query = query(actor, filter, window(filter, false));
        while (true) {
            List<RecordDocument> page = data.queryAudits(query);
            var names = includeDetails ? publishedAuditTargets(page) : Map.<OperationsData.PublishedAuditRef, OperationsData.PublishedAuditTarget>of();
            for (RecordDocument source : page) {
                Map<String, Object> operation = operation(source, actor, names);
                Map<String, Object> row = auditView(source, operation);
                if (includeDetails) row.putAll(csvDetails(source, operation));
                result.append(String.join(",", columns.stream().map(key -> csvCell(row.get(key))).toList())).append("\r\n");
            }
            if (page.size() < query.limit) return result.toString();
            RecordDocument last = page.getLast();
            query.beforeAt = Timestamp.from(Instant.parse(Values.text(last.data(), "timestamp")).truncatedTo(ChronoUnit.MICROS));
            query.beforeId = last.id();
        }
    }

    /**
     * 一页最多一次批量名称查询，缓存仅限本页；无分页兼容入口也按200条推进。
     */
    private Map<OperationsData.PublishedAuditRef, OperationsData.PublishedAuditTarget> publishedAuditTargets(List<RecordDocument> records) {
        List<OperationsData.PublishedAuditRef> versions = records.stream().filter(source -> !Values.object(source.data(), "details").containsKey("operation"))
                .map(OperationsQueryService::publishedAuditRef).filter(java.util.Objects::nonNull).distinct().toList();
        return data.publishedAuditTargets(versions);
    }

    /**
     * 所有读取路径先恢复明确模型，再统一移除普通用户不可见的连带受众。
     */
    private Map<String, Object> operation(RecordDocument source, Actor actor, Map<OperationsData.PublishedAuditRef, OperationsData.PublishedAuditTarget> names) {
        Map<String, Object> details = Values.object(source.data(), "details"), result;
        if (details.containsKey("operation")) {
            result = support.map(support.convert(details.get("operation"), OperationAudit.class));
        } else result = legacyOperation(source, names);
        if (!actor.admin()) result.remove("affectedAudiences");
        return result;
    }

    private Map<String, Object> csvDetails(RecordDocument source, Map<String, Object> operation) {
        Map<String, Object> target = Values.object(operation, "target"), assignment = Values.object(operation, "assignment"), subject = Values.object(assignment, "subject"), bundles = Values.object(operation, "bundles"), result = new LinkedHashMap<>();
        result.put("actorName", operation.get("actorName"));
        for (String key : List.of("type", "id", "name", "recordVersion", "publishedVersion", "nameSource"))
            result.put("target" + Character.toUpperCase(key.charAt(0)) + key.substring(1), target.get(key));
        for (String key : List.of("type", "id", "name"))
            result.put("subject" + Character.toUpperCase(key.charAt(0)) + key.substring(1), subject.get(key));
        result.put("assignmentSource", assignment.get("source"));
        result.put("relationshipId", assignment.get("relationshipId"));
        result.put("orgScope", assignment.get("orgScope"));
        result.put("resourceCount", resourceCount(source, operation));
        result.put("outcome", operation.get("outcome"));
        result.put("operationErrorCode", operation.get("errorCode"));
        for (String key : List.of("changes", "changedFields", "dependencies", "affectedAudiences", "maintenance"))
            result.put(key, jsonColumn(operation.get(key)));
        result.put("assignmentBundles", jsonColumn(assignment.get("bundles")));
        result.put("capabilities", jsonColumn(assignment.get("capabilities")));
        result.put("bundlesBefore", jsonColumn(bundles.get("before")));
        result.put("bundlesAfter", jsonColumn(bundles.get("after")));
        for (String key : List.of("addedResources", "removedResources", "addedMenus", "removedMenus"))
            result.put(key, jsonColumn(bundles.get(key)));
        return result;
    }

    private String jsonColumn(Object value) {
        return value == null ? null : support.json(value);}

    /** 概览直接按调用主表汇总，不受列表分页或多组织关系行数影响。 */
    public Map<String,Object> overview(Actor actor,Filter filter){
        Window window=window(filter,true);OperationsFilter query=query(actor,filter,window);UsageAggregateRow totals=mapper.usageSummary(query);
        Map<String,Map<String,Object>> days=new TreeMap<>();if(Duration.between(window.from(),window.to()).toDays()<=366)for(LocalDate day=window.from().atZone(ZoneOffset.UTC).toLocalDate();day.atStartOfDay(ZoneOffset.UTC).toInstant().isBefore(window.to());day=day.plusDays(1))days.put(day.toString(),bucket(day.toString()));
        for(UsageAggregateRow row:mapper.usageTrend(query))days.put(row.label,aggregate(row));
        Map<String,Object> summary=new LinkedHashMap<>();summary.put("calls",totals.calls);summary.put("succeeded",totals.succeeded);summary.put("failed",totals.failed);summary.put("knownTokens",totals.tokens);summary.put("reservedTokens",totals.reservedTokens);summary.put("unknownCalls",totals.unknownCalls);summary.put("successRate",totals.succeeded+totals.failed==0?null:(double)totals.succeeded/(totals.succeeded+totals.failed));summary.put("costStatus",totals.configuredPrices>0?"NOT_CALCULATED":"PRICE_NOT_CONFIGURED");
        return Map.of("from",window.from().toString(),"to",window.to().toString(),"timezone","UTC","summary",summary,"trend",new ArrayList<>(days.values()),"modelRanking",mapper.usageRanking(query).stream().map(OperationsQueryService::aggregate).toList());
    }
    private static Map<String,Object> aggregate(UsageAggregateRow row){Map<String,Object> result=bucket(row.label);result.put("calls",row.calls);result.put("tokens",row.tokens);result.put("reservedTokens",row.reservedTokens);result.put("succeeded",row.succeeded);result.put("failed",row.failed);return result;}
    private static Map<String,Object> bucket(String label){Map<String,Object> row=new LinkedHashMap<>();row.put("label",label);for(String key:List.of("calls","tokens","reservedTokens","succeeded","failed"))row.put(key,0L);return row;}

    private OperationsFilter query(Actor actor, Filter filter, Window window) {
        if (filter.orgId() != null && !filter.orgId().isBlank()) access.requireOrganizationScope(actor, filter.orgId());
        OperationsFilter query = new OperationsFilter();
        query.principalId = actor.admin() ? null : actor.userId();
        query.userId = filter.userId();
        query.orgId = filter.orgId();
        query.resourceId = filter.resourceId();
        query.status = filter.status();
        query.action = filter.action();
        query.module = filter.module();
        query.q = filter.q() == null ? "" : filter.q().trim();
        query.from = window.from() == null ? null : Timestamp.from(window.from());
        query.to = window.to() == null ? null : Timestamp.from(window.to());
        return query;
    }
    private void putTime(Map<String,Object> data,String key,Timestamp value){if(value!=null)data.put(key,support.instant(value));}
    private static Window window(Filter filter,boolean overview){
        try{Instant from=filter.from().isBlank()?null:parseTime(filter.from()),to=filter.to().isBlank()?null:parseTime(filter.to());
            if(overview){if("CUSTOM".equals(filter.range())){if(from==null||to==null)throw new IllegalArgumentException();}else{int days=switch(filter.range()){case "DAY"->1;case "7D"->7;case "30D"->30;default->throw new IllegalArgumentException();};to=LocalDate.now(ZoneOffset.UTC).plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();from=to.minus(Duration.ofDays(days));}}
            if(from!=null&&to!=null&&!to.isAfter(from))throw new IllegalArgumentException();return new Window(from,to);
        }catch(RuntimeException error){throw new ApiException(400,"VALIDATION_FAILED","时间范围无效，请使用UTC ISO时间或日期，结束时间必须晚于开始时间");}}
    private static Instant parseTime(String value){return value.length()==10?LocalDate.parse(value).atStartOfDay(ZoneOffset.UTC).toInstant():Instant.parse(value);}
    private static Map<String,Object> pick(Map<String,Object> source,List<String> fields){Map<String,Object> result=new LinkedHashMap<>();for(String key:fields)if(source.containsKey(key))result.put(key,source.get(key));return result;}
    /** 单元格始终加双引号，公式前缀及前导控制符转成普通文本。 */
    public static String csvCell(Object value){String text=value==null?"":String.valueOf(value);String clean=text.stripLeading();if(!clean.isEmpty()&&("=+-@".indexOf(clean.charAt(0))>=0||!text.isEmpty()&&Character.isISOControl(text.charAt(0))))text="'"+text;return "\""+text.replace("\"","\"\"")+"\"";}
    /** 仅保存已经验证的UTC范围，不承载业务数据。 */
    private record Window(Instant from,Instant to){}
}
