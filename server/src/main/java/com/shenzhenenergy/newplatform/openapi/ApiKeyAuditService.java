package com.shenzhenenergy.newplatform.openapi;

import com.shenzhenenergy.newplatform.core.*;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.persistence.openapi.OpenApiData;
import com.shenzhenenergy.newplatform.persistence.openapi.ApiRequestFilter;
import java.time.*;
import java.util.*;
import org.slf4j.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** API调用审计是独立事务旁路，只存安全元信息并联查实际模型账本。 */
@Service
public class ApiKeyAuditService {
    private static final Logger LOG=LoggerFactory.getLogger(ApiKeyAuditService.class);
    private final OpenApiData store;private final ApiKeyService keys;private final TransactionTemplate independent;
    /** 显式REQUIRES_NEW避免审计写入失败污染业务事务。 */
    public ApiKeyAuditService(OpenApiData store,ApiKeyService keys,PlatformTransactionManager transactions){this.store=store;this.keys=keys;this.independent=new TransactionTemplate(transactions);this.independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);}
    /** 保存已识别Key的请求终态，不接收请求正文、响应正文或任何凭证。 */
    public void record(String keyId,String requestId,String traceId,String method,String path,int status,String code,long durationMs,String timestamp,boolean businessCancelled,boolean requestCancelled){
        // 订阅断开使用499与HTTP200业务取消区分；已有HTTP错误或业务错误码优先保留失败语义。
        int auditedStatus=requestCancelled&&status<400&&code.isBlank()?499:status;
        String outcome=status==401||status==403?"DENIED":!code.isBlank()||status>=400&&!(requestCancelled&&status==499)?"FAILED":businessCancelled||requestCancelled?"CANCELLED":"SUCCESS";
        try{independent.execute(tx->{String id=Values.id();Map<String,Object> data=new LinkedHashMap<>();data.put("id",id);data.put("keyId",keyId);data.put("requestId",requestId);data.put("traceId",traceId);data.put("method",method);data.put("path",path);data.put("status",auditedStatus);data.put("errorCode",code);data.put("durationMs",durationMs);data.put("timestamp",timestamp);data.put("outcome",outcome);store.createApiRequest(id,"api-key:"+keyId,null,data);return null;});}
        catch(RuntimeException error){LOG.warn("API Key旁路审计失败 keyId={} requestId={} traceId={} method={} errorType={} reason={}",keyId,requestId,traceId,method,error.getClass().getSimpleName(),error.getMessage(),error);}
    }
    /** SQL筛选请求并按调用主表聚合；接口、Run和模型调用不会因多组织关系倍增。 */
    public Map<String,Object> query(Actor actor,Map<String,String> filters){return query(actor,filters,null);}
    /** 按filters查询审计；page只分页明细，summary和models仍汇总全部匹配请求。 */
    public Map<String,Object> query(Actor actor,Map<String,String> filters,PageRequest page){
        keys.manager(actor);Instant from=time(filters,"from"),to=time(filters,"to");if(from!=null&&to!=null&&!from.isBefore(to))throw invalid("from必须早于to");
        ApiRequestFilter filter=new ApiRequestFilter();filter.from=from==null?null:java.sql.Timestamp.from(from);filter.to=to==null?null:java.sql.Timestamp.from(to);
        filter.keyId=optional(filters.get("keyId"));filter.path=first(filters,"interface","path","endpoint");filter.method=optional(filters.get("method"));filter.requestId=optional(filters.get("requestId"));filter.q=optional(filters.get("q"));filter.model=first(filters,"modelId","model");
        String status=optional(filters.get("status"));if(status!=null){if(status.matches("[1-5][0-9]{2}"))filter.httpStatus=Integer.valueOf(status);else if(Set.of("SUCCESS","FAILED","DENIED","CANCELLED").contains(status))filter.outcome=status;else throw invalid("status需为HTTP状态码或调用结果");}
        List<Map<String,Object>> items=new ArrayList<>();
        for(RecordDocument request:store.queryRequests(filter,page)){
            Map<String,Object> item=new LinkedHashMap<>(request.data());String key=Values.text(item,"keyId"),requestId=Values.text(item,"requestId");
            item.put("keyName",store.findApiKey(key).map(row->Values.text(row.data(),"name",key)).orElse(key));
            item.put("runs",store.requestRuns(key,requestId));item.put("modelUsage",store.requestUsage(key,requestId));items.add(item);
        }
        Map<String,Object> summary=new LinkedHashMap<>(store.usageSummary(filter));summary.putAll(store.requestSummary(filter));
        summary.put("modelCalls",summary.remove("calls"));summary.put("settledModelCalls",summary.remove("settledCalls"));summary.put("unknownModelCalls",summary.remove("unknownCalls"));summary.put("reservedModelCalls",summary.remove("reservedCalls"));
        Map<String,Object> result=new LinkedHashMap<>();result.put("items",items);result.put("summary",summary);result.put("models",store.modelSummary(filter));
        // 请求汇总已执行同条件COUNT，复用其总数，避免将明细页长度误报为全部请求数。
        if(page!=null){PageResult<Map<String,Object>> paged=PageResult.of(page,items,((Number)summary.get("requests")).longValue());result.put("total",paged.total());result.put("page",paged.page());result.put("pageSize",paged.pageSize());result.put("totalPages",paged.totalPages());}
        return result;
    }
    private String first(Map<String,String> filters,String... names){for(String name:names){String value=optional(filters.get(name));if(value!=null)return value;}return null;}
    private String optional(String value){return value==null||value.isBlank()?null:value;}
    private Instant time(Map<String,String> filters,String key){String value=filters.get(key);if(value==null||value.isBlank())return null;try{return Instant.parse(value);}catch(Exception error){throw invalid(key+"需为ISO8601时间");}}
    private ApiException invalid(String message){return new ApiException(400,"VALIDATION_FAILED",message);}
}
