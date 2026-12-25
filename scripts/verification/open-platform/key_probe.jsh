import com.fasterxml.jackson.databind.*;
import com.shenzhenenergy.newplatform.core.*;
import com.shenzhenenergy.newplatform.identity.*;
import com.shenzhenenergy.newplatform.openapi.*;
import com.shenzhenenergy.newplatform.runtime.*;
import com.shenzhenenergy.newplatform.operations.*;
import java.util.*;
import java.time.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;
import java.net.URI;
import org.springframework.http.*;
import org.springframework.http.codec.*;
import org.springframework.http.server.reactive.*;
import org.springframework.core.io.buffer.*;
import org.springframework.util.*;
import org.springframework.web.server.*;
import org.springframework.web.server.adapter.*;
import org.springframework.web.server.session.*;
import org.springframework.web.server.i18n.*;
import org.springframework.web.reactive.function.client.*;
import org.springframework.transaction.*;
import org.springframework.transaction.support.*;
import org.reactivestreams.*;
import reactor.core.publisher.*;

// 所有Key和业务记录仅存在JShell内存，不写数据库、磁盘secret或共享target。
class MemoryRecords extends RecordStore {
    final Map<String,RecordDocument> rows=new java.util.concurrent.ConcurrentHashMap<>();
    volatile boolean failAudit;
    MemoryRecords(){super(null,new ObjectMapper(),null);}
    public Optional<RecordDocument> find(String kind,String id){return Optional.ofNullable(rows.get(kind+":"+id));}
    public RecordDocument get(String kind,String id){return find(kind,id).orElseThrow(()->new ApiException(404,"NOT_FOUND","probe missing record"));}
    public List<RecordDocument> list(String kind){return rows.values().stream().filter(r->kind.equals(r.kind())).toList();}
    public RecordDocument create(String kind,String id,String owner,String resource,Map<String,Object> data){if(failAudit&&kind.equals("api-key-audit"))throw new IllegalStateException("synthetic audit failure");if(find(kind,id).isPresent())throw new ApiException(409,"CONFLICT","probe duplicate");return save(kind,id,owner,resource,data);}
    public RecordDocument save(String kind,String id,String owner,String resource,Map<String,Object> data){String now=Instant.now().toString();var old=find(kind,id);var row=new RecordDocument(kind,id,owner,resource,new LinkedHashMap<>(data),old.map(r->r.version()+1).orElse(1L),old.map(RecordDocument::createdAt).orElse(now),now);rows.put(kind+":"+id,row);return row;}
    public void delete(String kind,String id){rows.remove(kind+":"+id);}
    public synchronized <T>T locked(String key,Supplier<T> work){return work.get();}
}
class ProbeTransactions implements PlatformTransactionManager {
    int propagation;
    public TransactionStatus getTransaction(TransactionDefinition definition){propagation=definition.getPropagationBehavior();return new SimpleTransactionStatus();}
    public void commit(TransactionStatus status){}
    public void rollback(TransactionStatus status){}
}
class ProbeRequest extends AbstractServerHttpRequest {
    ProbeRequest(String method,String path,String secret){super(HttpMethod.valueOf(method),URI.create("http://localhost"+path),"",headers(secret));}
    static HttpHeaders headers(String secret){var h=new HttpHeaders();if(secret!=null)h.setBearerAuth(secret);return h;}
    protected MultiValueMap<String,org.springframework.http.HttpCookie> initCookies(){return new LinkedMultiValueMap<>();}
    protected SslInfo initSslInfo(){return null;}
    public <T>T getNativeRequest(){return null;}
    public Flux<DataBuffer> getBody(){return Flux.empty();}
}
class ProbeResponse extends AbstractServerHttpResponse {
    final StringBuilder body=new StringBuilder();
    ProbeResponse(){super(new DefaultDataBufferFactory());}
    public <T>T getNativeResponse(){return null;}
    protected void applyStatusCode(){}
    protected void applyHeaders(){}
    protected void applyCookies(){}
    protected Mono<Void> writeWithInternal(Publisher<? extends DataBuffer> publisher){return Flux.from(publisher).doOnNext(b->{body.append(b.toString(java.nio.charset.StandardCharsets.UTF_8));DataBufferUtils.release(b);}).then();}
    protected Mono<Void> writeAndFlushWithInternal(Publisher<? extends Publisher<? extends DataBuffer>> publisher){return Flux.from(publisher).concatMap(this::writeWithInternal).then();}
}
var passed=new AtomicInteger();
var failed=new AtomicInteger();
void check(boolean condition,String name){if(!condition)throw new AssertionError(name);passed.incrementAndGet();System.out.println("PASS "+name);}
boolean rejects(Runnable work,String code){try{work.run();return false;}catch(ApiException error){return code.equals(error.code());}}
ServerWebExchange exchange(String method,String path,String secret,ProbeResponse response){return new DefaultServerWebExchange(new ProbeRequest(method,path,secret),response,new DefaultWebSessionManager(),ServerCodecConfigurer.create(),new AcceptHeaderLocaleContextResolver());}
void resource(MemoryRecords records,String id,List<String> bindings){var data=new LinkedHashMap<String,Object>();data.put("id",id);data.put("name",id);data.put("type","MODEL");data.put("status","PUBLISHED");data.put("publishedVersion",1);data.put("bindings",bindings);data.put("config",Map.of("model","synthetic-model","priceVersion","fixture-v1"));records.create("resource",id,"admin",id,data);records.create("resource-version",id+":1","admin",id,data);}
String observeSequence(String... frames){var response=new ProbeResponse();response.getHeaders().setContentType(MediaType.TEXT_EVENT_STREAM);var code=new AtomicReference<String>("");var observer=new ApiKeyResponseObserver(response,new ObjectMapper(),code);observer.writeAndFlushWith(Flux.fromArray(frames).map(frame->Mono.just(response.bufferFactory().wrap(("data:"+frame+"\n\n").getBytes(java.nio.charset.StandardCharsets.UTF_8))))).block();return code.get();}
void probe() throws Exception {
    var records=new MemoryRecords();var json=new ObjectMapper();var transactions=new ProbeTransactions();var keys=new ApiKeyService(records);var identities=new IdentityService(records,"mock","","",WebClient.builder(),"","",null,keys);var access=new AccessService(records,identities);var audits=new ApiKeyAuditService(records,keys,transactions);
    records.create("organization","parent",null,null,Map.of("id","parent","parentId",""));records.create("organization","child",null,null,Map.of("id","child","parentId","parent"));
    records.create("user","admin","admin",null,Map.of("name","admin","enabled",true,"roles",List.of("ADMIN"),"orgIds",List.of("parent")));
    records.create("user","user","user",null,Map.of("name","user","enabled",true,"roles",List.of("USER"),"orgIds",List.of("child")));
    Actor admin=identities.actor("admin"),user=identities.actor("user");resource(records,"model",List.of("dependency"));resource(records,"dependency",List.of());resource(records,"unbound",List.of());
    records.create("resource-bundle","bundle","admin",null,Map.of("name","bundle","resourceIds",List.of("model")));
    var allScopes=ApiKeyScopes.catalog().stream().map(ApiKeyScopes.Scope::id).toList();
    var created=keys.create(admin,Map.of("name","synthetic key","ownerOrgId","parent","apiScopes",allScopes,"bundleIds",List.of("bundle")));
    String id=created.get("id").toString(),secret=created.get("secret").toString();Actor key=identities.authenticate(secret).withRequest("request-origin");
    check(key.userId().equals("api-key:"+id)&&key.apiKeyId().equals(id)&&!key.admin()&&key.roles().isEmpty(),"key-independent-service-identity");
    check(!records.get("platform-api-key",id).data().containsKey("secret")&&!records.get("platform-api-key",id).data().toString().contains(secret),"secret-not-persisted");
    check(keys.list(admin).stream().noneMatch(d->d.containsKey("secret")||d.containsKey("secretDigest")),"list-redacts-secret-and-digest");
    check(rejects(()->keys.create(user,Map.of()),"PERMISSION_DENIED")&&rejects(()->keys.list(key),"PERMISSION_DENIED"),"manager-admin-only");
    check(rejects(()->identities.login(Map.of("userId",key.userId())),"UNAUTHENTICATED"),"mock-login-cannot-impersonate-key");
    var login=identities.login(Map.of("userId","user"));check(identities.authenticate(login.get("token").toString()).userId().equals("user"),"legacy-browser-token-preserved");
    // 合成历史污染会话只存在内存；不表示实际数据库中发现此类记录。
    String historicalToken=identities.issueToken(key,"synthetic historical service session").get("token").toString();
    check(rejects(()->identities.authenticate(historicalToken),"API_KEY_INVALID"),"synthetic-service-login-session-rejected");
    check(access.can(key,"model","USE")&&!access.can(key,"model","VIEW")&&!access.can(key,"model","EDIT")&&!access.can(key,"unbound","USE"),"key-only-bundle-member-use");
    check(identities.current(key).requestId().equals("request-origin"),"refresh-preserves-origin-request");
    check(rejects(()->access.diagnosticScope(key,"probe","model"),"PERMISSION_DENIED"),"draft-debug-denied");
    keys.requireEndpoint(key,"POST","/api/tools/model/invoke");keys.requireEndpoint(key,"POST","/api/knowledge-spaces/model/search");keys.requireEndpoint(key,"POST","/api/graphs/model/query");check(true,"all-resource-interfaces-accepted");
    keys.requireEndpoint(key,"GET","/api/api-keys");keys.requireEndpoint(key,"POST","/api/resources");keys.requireEndpoint(key,"GET","/api/resources/model/versions");check(true,"method-path-does-not-revoke-key");
    var scope=access.scope(key,"probe-run","model");access.requireUse(scope,"dependency");check(!access.can(key,"dependency","USE"),"published-dependency-use-without-direct-grant");
    check(access.currentScope(scope).actor().requestId().equals("request-origin"),"dependency-scope-keeps-request-id");
    records.create("resource-bundle-grant","org-grant","admin",null,Map.of("bundleId","bundle","subjectType","ORG","subjectId","parent","orgScope","SELF","actions",List.of("USE")));
    check(!access.can(user,"model","USE"),"organization-self-does-not-include-child");
    var grant=records.get("resource-bundle-grant","org-grant");var gd=new LinkedHashMap<>(grant.data());gd.put("orgScope","SUBTREE");records.save(grant.kind(),grant.id(),grant.ownerId(),null,gd);
    check(access.can(user,"model","USE")&&access.sources(user,"model").stream().anyMatch(d->"RESOURCE_BUNDLE".equals(d.get("type"))),"organization-subtree-bundle-grant-and-source");
    records.create("resource-grant","direct","admin","model",Map.of("resourceId","model","subjectType","USER","subjectId","user","actions",List.of("USE")));
    records.save("resource-bundle","bundle","admin",null,Map.of("name","bundle","resourceIds",List.of()));
    check(!access.can(key,"model","USE")&&access.can(user,"model","USE"),"member-removal-key-denied-direct-grant-remains");
    check(rejects(()->access.requireUse(scope,"dependency"),"PERMISSION_DENIED"),"asynchronous-member-revocation-effective");
    records.save("resource-bundle","bundle","admin",null,Map.of("name","bundle","resourceIds",List.of("model")));
    var second=keys.create(admin,Map.of("name","second","ownerOrgId","parent","apiScopes",allScopes,"bundleIds",List.of("bundle")));Actor other=keys.authenticate(second.get("secret").toString());
    check(rejects(()->access.requireOwner(key,other.userId()),"PERMISSION_DENIED")&&rejects(()->access.requireOwner(key,user.userId()),"PERMISSION_DENIED"),"key-session-and-file-owner-isolation");
    keys.update(admin,id,Map.of("enabled",false));check(rejects(()->identities.actor(key.userId()),"API_KEY_DISABLED")&&keys.identify(secret).orElseThrow().equals(id),"disabled-identity-rejected-but-auditable");
    keys.update(admin,id,Map.of("enabled",true,"expiresAt","2000-01-01T00:00:00Z"));check(rejects(()->keys.authenticate(secret),"API_KEY_EXPIRED"),"expired-key-rejected");keys.update(admin,id,Map.of("expiresAt",""));
    var rotated=keys.rotate(admin,id);String newSecret=rotated.get("secret").toString();check(!newSecret.equals(secret)&&rejects(()->keys.authenticate(secret),"API_KEY_INVALID")&&keys.authenticate(newSecret).apiKeyId().equals(id),"rotation-invalidates-old-secret");
    check(rejects(()->identities.authenticate(historicalToken),"API_KEY_INVALID"),"synthetic-service-session-cannot-bypass-rotation");
    keys.update(admin,id,Map.of("apiScopes",List.of("resources:read")));keys.requireEndpoint(key,"POST","/api/sessions/one/runs");check(true,"legacy-scope-update-does-not-revoke-key");keys.update(admin,id,Map.of("apiScopes",allScopes));
    var usage=new UsageService(records,identities,new AuditChainService(records,transactions));
    records.create("runtime-run","probe-run",key.userId(),"model",Map.of("id","probe-run","resourceId","model","apiKeyId",id,"requestId","request-origin","status","COMPLETED","acceptedAt",Instant.now().toString()));
    String call=usage.begin(scope,"model","CHAT",11,5);usage.success(call,Map.of("prompt_tokens",11,"completion_tokens",5,"total_tokens",16));var ledger=records.get("runtime-usage",call).data();
    check(id.equals(ledger.get("apiKeyId"))&&"request-origin".equals(ledger.get("requestId"))&&"probe-run".equals(ledger.get("runId")),"ledger-key-request-run-correlation");
    check("model".equals(ledger.get("modelName"))&&"synthetic-model".equals(ledger.get("model"))&&((Number)ledger.get("modelVersion")).longValue()==1,"ledger-freezes-model-identity-version");
    check("SETTLED".equals(ledger.get("status"))&&((Number)ledger.get("totalTokens")).longValue()==16,"provider-actual-tokens-settled");
    String unknown=usage.begin(scope,"model","CHAT",1,1);usage.failed(unknown,"SYNTHETIC_FAILURE");
    audits.record(id,"request-origin","trace","POST","/api/sessions/one/runs",200,"",3,Instant.now().toString(),false);
    check(transactions.propagation==TransactionDefinition.PROPAGATION_REQUIRES_NEW,"api-audit-independent-transaction");
    var report=audits.query(admin,Map.of("keyId",id));var items=(List<Map<String,Object>>)report.get("items");var summary=(Map<String,Object>)report.get("summary");var calls=(List<Map<String,Object>>)items.getFirst().get("modelUsage");
    check(((List<?>)items.getFirst().get("runs")).size()==1&&calls.size()==2,"audit-request-links-run-and-ledger");
    check(((Number)summary.get("totalTokens")).longValue()==16&&((Number)summary.get("unknownModelCalls")).longValue()==1&&Boolean.FALSE.equals(summary.get("tokenTotalsKnown")),"unknown-not-counted-as-known-zero");
    check(calls.stream().anyMatch(d->"UNKNOWN".equals(d.get("status"))&&d.get("totalTokens")==null),"unknown-detail-token-null");
    check(((List<?>)audits.query(admin,Map.of("keyId",id,"interface","/api/not-match")).get("items")).isEmpty(),"audit-interface-filter");
    records.failAudit=true;audits.record(id,"request-failed","trace","GET","/api/runs",200,"",1,Instant.now().toString(),false);records.failAudit=false;check(true,"audit-storage-failure-does-not-throw");
    var response=new ProbeResponse();response.setStatusCode(HttpStatus.BAD_REQUEST);response.getHeaders().setContentType(MediaType.APPLICATION_JSON);var observedCode=new AtomicReference<String>("");var observer=new ApiKeyResponseObserver(response,json,observedCode);String body="{\"code\":\"VALIDATION_FAILED\",\"message\":\"safe\"}";observer.writeWith(Mono.just(response.bufferFactory().wrap(body.getBytes(java.nio.charset.StandardCharsets.UTF_8)))).block();
    check("VALIDATION_FAILED".equals(observedCode.get())&&body.equals(response.body.toString())&&response.getStatusCode().value()==400,"http400-code-observed-without-response-mutation");
    var sse=new ProbeResponse();sse.getHeaders().setContentType(MediaType.TEXT_EVENT_STREAM);var sseCode=new AtomicReference<String>("");var sseObserver=new ApiKeyResponseObserver(sse,json,sseCode);String first="data:{\"type\":\"tool.failed\",\"payload\":{\"code\":\"TOOL_FAILED\"}}\n\n";sseObserver.writeAndFlushWith(Flux.just(Mono.just(sse.bufferFactory().wrap(first.substring(0,12).getBytes())),Mono.just(sse.bufferFactory().wrap(first.substring(12).getBytes())))).block();check("TOOL_FAILED".equals(sseCode.get())&&first.equals(sse.body.toString()),"sse-tool-failure-observed-across-buffers");
    String quotaFailure="{\"type\":\"failure\",\"payload\":{\"code\":\"QUOTA_EXCEEDED\"}}",terminalFailure="{\"type\":\"terminal\",\"payload\":{\"status\":\"FAILED\"}}";
    check("QUOTA_EXCEEDED".equals(observeSequence(quotaFailure,terminalFailure)),"sse-terminal-fallback-preserves-business-code");
    check("QUOTA_EXCEEDED".equals(observeSequence(terminalFailure,quotaFailure)),"sse-business-code-replaces-earlier-generic-fallback");
    check("SSE_EXECUTION_FAILED".equals(observeSequence(terminalFailure)),"sse-terminal-only-still-has-failure-fallback");
    var filter=new AuthenticationFilter(identities,json,keys,audits);var allResponse=new ProbeResponse();var allExchange=exchange("GET","/api/api-keys",newSecret,allResponse);var routeActor=new AtomicReference<Actor>();filter.filter(allExchange,e->{routeActor.set(identities.require(e));return e.getResponse().setComplete();}).block();
    check(routeActor.get()!=null&&routeActor.get().apiKeyId().equals(id),"filter-all-route-reaches-handler");
    long until=System.nanoTime()+Duration.ofSeconds(3).toNanos();while(records.list("api-key-audit").size()<2&&System.nanoTime()<until)Thread.sleep(10);check(records.list("api-key-audit").stream().anyMatch(r->"SUCCEEDED".equals(r.data().get("outcome"))),"filter-accepted-request-audited");
    var okayResponse=new ProbeResponse();var okayExchange=exchange("GET","/api/resources",newSecret,okayResponse);var requestActor=new AtomicReference<Actor>();filter.filter(okayExchange,e->{requestActor.set(identities.require(e));return e.getResponse().setComplete();}).block();check(requestActor.get().apiKeyId().equals(id)&&requestActor.get().requestId().equals(okayResponse.getHeaders().getFirst("X-Request-Id")),"filter-propagates-server-request-id");
    var historicalResponse=new ProbeResponse();filter.filter(exchange("GET","/api/resources",historicalToken,historicalResponse),e->Mono.error(new AssertionError("historical-service-session-reached-handler"))).block();check(historicalResponse.getStatusCode().value()==401,"filter-rejects-synthetic-historical-service-session");
    records.create("resource-bundle","removed-bundle","admin",null,Map.of("name","removed","resourceIds",List.of("model")));var detached=keys.create(admin,Map.of("name","detached","ownerOrgId","parent","apiScopes",allScopes,"bundleIds",List.of("removed-bundle")));String detachedId=detached.get("id").toString();records.delete("resource-bundle","removed-bundle");
    keys.update(admin,detachedId,Map.of("enabled",false));var detachedUpdate=keys.update(admin,detachedId,Map.of("enabled",true,"name","renamed detached","expiresAt","2100-01-01T00:00:00Z"));check("renamed detached".equals(detachedUpdate.get("name"))&&Boolean.TRUE.equals(detachedUpdate.get("enabled"))&&List.of("removed-bundle").equals(detachedUpdate.get("bundleIds")),"partial-key-maintenance-allows-deleted-bundle-reference");
    check(!access.can(keys.authenticate(detached.get("secret").toString()),"model","USE"),"deleted-bundle-still-grants-no-resource-use");
    check(rejects(()->keys.update(admin,detachedId,Map.of("bundleIds",List.of("removed-bundle"))),"NOT_FOUND"),"explicit-bundle-update-validates-all-references");
    check(List.of().equals(keys.update(admin,detachedId,Map.of("bundleIds",List.of())).get("bundleIds")),"explicit-empty-bundles-removes-deleted-reference");
    check(rejects(()->keys.create(admin,Map.of("name","invalid bundle","ownerOrgId","parent","bundleIds",List.of("removed-bundle"))),"NOT_FOUND"),"key-create-rejects-missing-bundle");
    keys.revoke(admin,id);check(rejects(()->keys.authenticate(newSecret),"API_KEY_REVOKED")&&keys.identify(newSecret).isPresent()&&rejects(()->keys.update(admin,id,Map.of("enabled",true)),"API_KEY_REVOKED"),"revoked-key-tombstone-not-restorable");
}
try{probe();}catch(Throwable error){failed.incrementAndGet();System.out.println("FAIL key-backend-probe "+error.getClass().getSimpleName()+": "+error.getMessage());error.printStackTrace(System.out);}
System.out.println("KEY_BACKEND_RESULT passed="+passed.get()+" failed="+failed.get());
/exit
