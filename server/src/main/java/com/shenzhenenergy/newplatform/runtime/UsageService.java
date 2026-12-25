package com.shenzhenenergy.newplatform.runtime;

import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeData;
import com.shenzhenenergy.newplatform.persistence.assets.AssetData;
import com.shenzhenenergy.newplatform.persistence.operations.OperationsData;

import com.shenzhenenergy.newplatform.core.*;
import com.shenzhenenergy.newplatform.identity.*;
import com.shenzhenenergy.newplatform.operations.AuditChainService;
import java.time.*;
import java.util.*;
import org.springframework.stereotype.Service;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 模型逐次调用账本与配额预留；外部请求始终在数据库事务之外执行。 */
@Service
public final class UsageService {
    private static final Logger LOG=LoggerFactory.getLogger(UsageService.class);
    private final RuntimeData records;private final IdentityService identities;private final AuditChainService auditChain;private final OperationsData operations;private final AssetData assets;

    /** 注入运行计量、不可变资产、旁路审计和当前可信身份来源。 */
    public UsageService(RuntimeData records,IdentityService identities,AuditChainService auditChain,OperationsData operations,AssetData assets) { this.records=records;this.identities=identities;this.auditChain=auditChain;this.operations=operations;this.assets=assets; }

    /** 按调用预留次数、并发和可知 token 上界，返回后才能向提供商发送请求；负上界表示估算。 */
    public String begin(ExecutionScope scope,String modelId,String capability,long inputUpperBound,long outputUpperBound) {
        // IAM刷新可能联网，必须在配额锁外获取本轮不可变身份快照。
        final Actor accountingActor=identities.current(scope.actor());
        if(accountingActor.apiKey()&&records.findRun(scope.runId()).isPresent())identities.requireApiKeyEndpoint(accountingActor,"POST","/api/sessions/_/runs");
        List<QuotaExceeded> warnings=new ArrayList<>();
        try{String callId=records.locked("runtime:quota-accounting",()-> {
            String id=Values.id(), now=Instant.now().toString();
            long reserve=Math.max(0,inputUpperBound)+Math.max(0,outputUpperBound);
            List<RecordDocument> applicable=records.listApplicableQuotas(accountingActor.userId(),accountingActor.orgIds(),modelId,capability,true);
            for(RecordDocument quota:applicable) {
                Map<String,Object> q=quota.data(),consumed=consumed(q);
                // SQL独立计算跨周期并发及当前UTC账期，组织使用EXISTS避免一调用多次汇总。
                checkLimit(q,"maxCalls",num(consumed,"calls",0)+1,warnings);
                checkLimit(q,"maxConcurrent",num(consumed,"concurrent",0)+1,warnings);
                checkLimit(q,"maxTokens",num(consumed,"tokens",0)+reserve,warnings);
            }
            Map<String,Object> data=new LinkedHashMap<>();
            data.put("id",id); data.put("callId",id);data.put("runId",scope.runId());data.put("userId",accountingActor.userId());
            data.put("apiKeyId",accountingActor.apiKeyId());data.put("requestId",scope.actor().requestId());
            data.put("orgIds",accountingActor.orgIds());data.put("modelId",modelId);data.put("capability",capability);
            Map<String,Object> model=scope.resources().getOrDefault(modelId,Map.of());
            // 名称和提供商模型标识冻结在当次账本，后续草稿编辑不会改写历史计量。
            data.put("modelName",Values.text(model,"name",modelId));data.put("model",Values.text(Values.object(model,"config"),"model"));
            data.put("modelRevisionId",assets.resolveSnapshot(modelId,model));data.put("modelVersion",model.getOrDefault("publishedVersion",0));data.put("priceVersion",AgentExecution.object(model.get("config")).getOrDefault("priceVersion","UNCONFIGURED"));
            data.put("status","RESERVED");data.put("startedAt",now);data.put("reservedTokens",reserve);
            data.put("tokenBoundVerified",inputUpperBound>=0&&outputUpperBound>=0);
            data.put("tokenEnforcement",inputUpperBound>=0&&outputUpperBound>=0?"VERIFIED_UPPER_BOUND":"ESTIMATED");
            data.put("inputUpperBound",inputUpperBound);data.put("outputUpperBound",outputUpperBound);
            data.put("quotaIds",applicable.stream().map(RecordDocument::id).toList());
            records.createUsage(id,accountingActor.userId(),modelId,data);
            return id;
        });
            // 仅告警模式仍完成真实预留，通知在计量事务提交后旁路去重写入。
            warnings.forEach(limit->quotaNotification(accountingActor,scope.runId(),limit));return callId;
        }catch(QuotaExceeded error){
            // 额度事务已回滚后独立保存旁路告警，原始429始终继续抛出。
            quotaNotification(accountingActor,scope.runId(),error);throw error;
        }
    }

    /** 幂等结算提供商原始用量；缺失用量进入 UNKNOWN 并保留 token 预留。 */
    public void success(String callId,Map<String,Object> rawUsage) { finish(callId,rawUsage,null); }

    /** 调用失败时释放并发槽，未知实际消耗的 token 仍保留待核对。 */
    public void failed(String callId,String errorCode) { finish(callId,Map.of(),errorCode); }

    /** 已收到部分用量后发生取消/失败时，仍使用实际用量结算并保留真实结果状态。 */
    public void settle(String callId,Map<String,Object> rawUsage,String errorCode){finish(callId,rawUsage,errorCode);}

    /** 记录诊断元信息；过滤凭证与完整提示正文，不影响业务主流程结果。 */
    public void audit(ExecutionScope scope,String action,String resourceId,Map<String,Object> details) {
        try{
            String id=Values.id();
            Map<String,Object> data=new LinkedHashMap<>();data.put("id",id);data.put("userId",scope.actor().userId());data.put("orgIds",scope.actor().orgIds());
            data.put("runId",scope.runId());data.put("action",action);data.put("resourceId",resourceId);
            data.put("apiKeyId",scope.actor().apiKeyId());data.put("requestId",scope.actor().requestId());
            Map<String,Object> resource=scope.resources().getOrDefault(resourceId,Map.of());
            String module=text(details,"resourceType",text(resource,"type",text(details,"type",action.startsWith("RESOURCE_")?"RESOURCE":"RUNTIME")));
            data.put("module",module);data.put("timestamp",Instant.now().toString());data.put("details",auditDetails(details));
            auditChain.append(id,scope.actor().userId(),resourceId,data);
        }
        catch(RuntimeException error){LOG.warn("旁路审计保存失败 runId={} resourceId={} action={} errorType={} reason={}",scope.runId(),resourceId,action,error.getClass().getSimpleName(),error.getMessage(),error);}
    }

    /** 获取本人账本；管理员可查看无正文的全平台计量记录。 */
    public List<Map<String,Object>> usage(Actor actor) { return usageRows(actor).stream().map(this::usageView).toList(); }

    /** 页面用量先应用原管理员/本人边界及文本条件，再单次SQL读取一页。 */
    public Object usage(Actor actor,PageRequest page,String q){
        if(page==null&&(q==null||q.isBlank()))return usage(actor);
        var query=new com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.ListQuery(actor.admin()?null:actor.userId(),q,page);
        List<Map<String,Object>> items=records.pageUsages(query).stream().map(this::usageView).toList();
        return page==null?items:PageResult.of(page,items,records.countUsages(query));
    }

    /** 获取诊断审计，管理员权限不延伸到会话正文。 */
    public List<Map<String,Object>> audits(Actor actor) { return operations.listAuditsForActor(actor.userId(),actor.admin()).stream().map(this::auditView).toList(); }

    /** 审计页面复用原投影与身份边界，不读取其他页后在Java中截取。 */
    public Object audits(Actor actor,PageRequest page,String q){
        if(page==null&&(q==null||q.isBlank()))return audits(actor);
        var query=new com.shenzhenenergy.newplatform.persistence.operations.OperationsFilter();
        query.principalId=actor.admin()?null:actor.userId();query.q=q;query.limit=page==null?null:page.pageSize();query.offset=page==null?0:page.offset();
        List<Map<String,Object>> items=operations.queryAudits(query).stream().map(this::auditView).toList();
        return page==null?items:PageResult.of(page,items,operations.countAudits(query));
    }

    private Map<String,Object> usageView(RecordDocument row){return pick(row.data(),List.of("id","callId","runId","apiKeyId","requestId","userId","orgIds","modelId","modelName","model","capability","modelVersion","priceVersion","status","outcome","startedAt","finishedAt","durationMs","inputTokens","outputTokens","totalTokens","reservedTokens","tokenBoundVerified","tokenEnforcement","errorCode"));}
    private Map<String,Object> auditView(RecordDocument row){Map<String,Object> d=row.data();Map<String,Object> result=pick(d,List.of("id","userId","orgIds","runId","action","resourceId","module","timestamp","chain"));result.put("details",auditDetails(Values.object(d,"details")));return result;}

    /** 专用个人投影无管理员扩权：本人明细和适用USER/ORG/GLOBAL规则的共享聚合分开返回。 */
    public Map<String,Object> me(Actor actor){return me(actor,null,null);}

    /** 个人中心仅分页本人明细；usage保留数组，显式分页另附usagePagination且配额汇总不受影响。 */
    public Map<String,Object> me(Actor actor,PageRequest page,String textQuery){
        Actor current=identities.actor(actor.userId());
        return records.locked("runtime:quota-accounting",()->{
            List<Map<String,Object>> rules=new ArrayList<>();
            ZonedDateTime now=ZonedDateTime.now(ZoneOffset.UTC);
            for(var row:records.listApplicableQuotas(current.userId(),current.orgIds(),null,null,true)){
                Map<String,Object> q=row.data();
                Map<String,Object> rule=pick(q,List.of("id","subjectType","subjectId","orgScope","period","modelId","capability","maxCalls","maxConcurrent","maxTokens","enabled","enforcement"));rule.putIfAbsent("enforcement","BLOCK");
                Map<String,Object> consumed=consumed(q);
                rule.put("consumed",consumed);rule.put("shared",!"USER".equals(text(q,"subjectType","USER")));rule.put("timezone","UTC");
                String kind=text(q,"period","DAY");rule.put("periodStart","TOTAL".equals(kind)?"":("MONTH".equals(kind)?now.withDayOfMonth(1).toLocalDate():now.toLocalDate()).atStartOfDay(ZoneOffset.UTC).toInstant().toString());
                rule.put("periodEnd","TOTAL".equals(kind)?"":("MONTH".equals(kind)?now.withDayOfMonth(1).plusMonths(1).toLocalDate():now.plusDays(1).toLocalDate()).atStartOfDay(ZoneOffset.UTC).toInstant().toString());
                rules.add(rule);
            }
            // 共享组织聚合不附带其他用户ID或调用明细；管理员本人页遵守相同边界。
            Actor personal=new Actor(current.userId(),current.displayName(),current.orgIds(),List.of());
            Object detail=usage(personal,page,textQuery);
            Map<String,Object> result=new LinkedHashMap<>();result.put("userId",current.userId());result.put("timezone","UTC");result.put("asOf",now.toInstant().toString());result.put("quotas",rules);
            if(detail instanceof PageResult<?> details){result.put("usage",details.items());result.put("usagePagination",Map.of("total",details.total(),"page",details.page(),"pageSize",details.pageSize(),"totalPages",details.totalPages()));}
            else result.put("usage",detail);
            return result;
        });
    }

    /** 获取适用配额及管理列表。 */
    public List<Map<String,Object>> quotas(Actor actor) {
        return (actor.admin()?records.listQuotas():records.listApplicableQuotas(actor.userId(),actor.orgIds(),null,null,false)).stream().map(RecordDocument::data).toList();
    }

    /** 配额页面先在SQL执行适用主体与组织匹配，再按文本计数及分页。 */
    public Object quotas(Actor actor,PageRequest page,String q){
        if(page==null&&(q==null||q.isBlank()))return quotas(actor);
        var query=new com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.ListQuery(actor.userId(),q,page);query.admin=actor.admin();query.orgs=actor.orgIds();
        List<Map<String,Object>> items=records.pageQuotas(query).stream().map(RecordDocument::data).toList();
        return page==null?items:PageResult.of(page,items,records.countQuotas(query));
    }

    /** 管理员维护硬配额，未配置的额度字段不形成限制。 */
    public Map<String,Object> quota(Actor actor,Map<String,Object> request) {
        if(!actor.admin()) throw new ApiException(403,"PERMISSION_DENIED","仅管理员可维护配额");
        String type=text(request,"subjectType","USER");
        if(!Set.of("USER","ORG","GLOBAL").contains(type)) throw new ApiException(400,"VALIDATION_FAILED","配额主体类型无效");
        String period=text(request,"period","DAY");
        if(!Set.of("DAY","MONTH","TOTAL").contains(period)) throw new ApiException(400,"VALIDATION_FAILED","配额周期无效");
        String enforcement=text(request,"enforcement","BLOCK");if(!Set.of("BLOCK","WARN").contains(enforcement))throw new ApiException(400,"VALIDATION_FAILED","配额执行模式无效");
        for(String k:List.of("maxCalls","maxConcurrent","maxTokens")) if(request.containsKey(k)&&num(request,k,-1)<0) throw new ApiException(400,"VALIDATION_FAILED",k+"不能为负");
        Map<String,Object> data=new LinkedHashMap<>(request);String id=text(request,"id",Values.id());
        String orgScope=text(request,"orgScope","SELF");if(!Set.of("SELF","SUBTREE").contains(orgScope))throw new ApiException(400,"VALIDATION_FAILED","组织配额覆盖范围无效");
        data.put("id",id);data.put("subjectType",type);data.put("period",period);data.put("orgScope",orgScope);data.put("enabled",Values.bool(request,"enabled",true));data.put("enforcement",enforcement);
        return records.locked("runtime:quota-accounting",()->records.saveQuota(id,actor.userId(),null,data).data());
    }

    private void finish(String id,Map<String,Object> raw,String error) {
        records.locked("runtime:quota-accounting",()-> {
            RecordDocument record=records.getUsage(id);Map<String,Object> d=new LinkedHashMap<>(record.data());
            if(!"RESERVED".equals(d.get("status"))) return null;
            Map<String,Object> usage=raw==null?Map.of():raw;
            if(usage.get("usage") instanceof Map<?,?> nested) usage=cast(nested);
            long input=num(usage,"prompt_tokens",num(usage,"input_tokens",num(usage,"inputTokens",-1)));
            long output=num(usage,"completion_tokens",num(usage,"output_tokens",num(usage,"outputTokens",-1)));
            long total=num(usage,"total_tokens",num(usage,"totalTokens",input>=0&&output>=0?input+output:-1));
            boolean known=total>=0;
            d.put("status",known?"SETTLED":"UNKNOWN");d.put("outcome",error==null?"SUCCEEDED":"FAILED");
            d.put("finishedAt",Instant.now().toString());d.put("durationMs",Duration.between(Instant.parse(text(d,"startedAt")),Instant.now()).toMillis());
            d.put("inputTokens",input);d.put("outputTokens",output);d.put("totalTokens",total);
            d.put("rawUsage",safe(usage));d.put("errorCode",error==null?"":error);
            if(known)d.put("reservedTokens",0);
            records.saveUsage(id,record.ownerId(),record.resourceId(),d);
            return null;
        });
    }

    private List<RecordDocument> usageRows(Actor actor){
        List<RecordDocument> rows=new ArrayList<>();
        // 旧列表接口保持完整结果，数据库按主体条件分页读取，不加载其他用户账本。
        for(int offset=0;;offset+=500){List<RecordDocument> page=records.queryUsages(actor.admin()?null:actor.userId(),null,null,null,null,500,offset);rows.addAll(page);if(page.size()<500)return rows;}
    }
    private Map<String,Object> consumed(Map<String,Object> quota){
        ZonedDateTime now=ZonedDateTime.now(ZoneOffset.UTC);String period=text(quota,"period","DAY"),type=text(quota,"subjectType","USER");
        Instant from="TOTAL".equals(period)?null:("MONTH".equals(period)?now.withDayOfMonth(1).toLocalDate():now.toLocalDate()).atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant to="TOTAL".equals(period)?null:("MONTH".equals(period)?now.withDayOfMonth(1).plusMonths(1).toLocalDate():now.plusDays(1).toLocalDate()).atStartOfDay(ZoneOffset.UTC).toInstant();
        return records.aggregateQuota("USER".equals(type)?text(quota,"subjectId"):null,"ORG".equals(type)?List.of(text(quota,"subjectId")):null,"SUBTREE".equals(text(quota,"orgScope")),text(quota,"modelId"),text(quota,"capability"),from,to);
    }
    private void checkLimit(Map<String,Object> q,String field,long amount,List<QuotaExceeded> warnings) {
        if(q.containsKey(field)&&amount>num(q,field,Long.MAX_VALUE)){QuotaExceeded exceeded=new QuotaExceeded(q,field);if(exceeded.warning)warnings.add(exceeded);else throw exceeded;}
    }
    private void quotaNotification(Actor actor,String runId,QuotaExceeded limit){
        try{
            String id=PgAgentStateStore.key(actor.userId(),"quota-alert",limit.quotaId,limit.periodKey);
            records.locked("runtime:quota-notification:"+id,()->{
                if(records.findNotification(id).isEmpty())records.createNotification(id,actor.userId(),runId,
                        Map.of("id",id,"runId",runId,"title",limit.warning?"配额阈值告警":"配额已到上限","content",limit.getMessage(),"read",false,
                                "createdAt",Instant.now().toString(),"quotaId",limit.quotaId,"period",limit.periodKey));
                return null;
            });
        }catch(RuntimeException error){LOG.warn("配额告警保存失败 runId={} userId={} quotaId={} errorType={} reason={}",runId,actor.userId(),limit.quotaId,error.getClass().getSimpleName(),error.getMessage(),error);}
    }
    /** 内部错误只携带配额诊断元信息，用于回滚后按用户、配额和账期去重告警。 */
    private static final class QuotaExceeded extends ApiException{
        private final String quotaId;private final String periodKey;private final boolean warning;
        private QuotaExceeded(Map<String,Object> quota,String field){
            super(429,"QUOTA_EXCEEDED",("WARN".equals(text(quota,"enforcement"))?"超过配额告警阈值：":"已达到配额：")+field);quotaId=text(quota,"id");warning="WARN".equals(text(quota,"enforcement"));
            ZonedDateTime now=ZonedDateTime.now(ZoneOffset.UTC);
            periodKey=switch(text(quota,"period","DAY")){case "TOTAL"->"TOTAL";case "MONTH"->now.getYear()+"-"+now.getMonthValue();default->now.toLocalDate().toString();};
        }
    }
    static String text(Map<String,Object> m,String key) { return text(m,key,""); }
    static String text(Map<String,Object> m,String key,String fallback) { Object v=m.get(key);return v==null?fallback:v.toString(); }
    static long num(Map<String,Object> m,String key,long fallback) {Object v=m.get(key);return v instanceof Number n?n.longValue():fallback;}
    @SuppressWarnings("unchecked") static Map<String,Object> cast(Map<?,?> m){return (Map<String,Object>)m;}
    static List<String> strings(Object v) {return v instanceof Collection<?> c?c.stream().map(Object::toString).toList():List.of();}
    private static Map<String,Object> pick(Map<String,Object> source,List<String> fields){Map<String,Object> result=new LinkedHashMap<>();for(String key:fields)if(source.containsKey(key))result.put(key,source.get(key));return result;}
    private static Map<String,Object> auditDetails(Map<String,Object> source){return pick(source,List.of("durationMs","errorCode","errorType","toolName","resourceType","type","version","publishedVersion","bindingIds","grantId","subjectType","subjectId","actions","orgScope"));}
    private Object safe(Object v) {
        if(v instanceof Map<?,?> m) {Map<String,Object> out=new LinkedHashMap<>();m.forEach((k,val)-> {String key=k.toString();if(!key.toLowerCase(Locale.ROOT).matches(".*(password|secret|authorization|cookie|apikey|api_key|credential|prompt|response|content).*"))out.put(key,safe(val));});return out;}
        if(v instanceof Collection<?> c)return c.stream().map(this::safe).toList();
        return v;
    }
}
