// 所有数据仅在内存RecordStore，命名空间明确标记为gap-governance。
int checks=0;
void check(String name,boolean condition){if(!condition)throw new AssertionError(name);checks++;System.out.println("PASS "+name);}
ExecutionScope scope(Actor actor,String model){return new ExecutionScope(actor,"gap-governance-run-"+UUID.randomUUID(),model,Map.of(model,Map.of("publishedVersion",1,"config",Map.of())));}
Map<String,Object> rule(Map<String,Object> me,String id){return ((List<Map<String,Object>>)me.get("quotas")).stream().filter(item->id.equals(item.get("id"))).findFirst().orElseThrow();}
long used(Map<String,Object> rule,String field){return Values.number(Values.object(rule,"consumed"),field,-1);}
void probe() throws Exception {
    var store=new RecordStore();var identities=new IdentityService(store);var chain=new AuditChainService(store,new Manager());var usage=new UsageService(store,identities,chain);var queries=new OperationsQueryService(store,usage);
    // 对当前控制器源码创建真实Spring CGLIB代理，覆盖@Validated类不可final的约束。
    var proxyFactory=new ProxyFactory(new OperationsQueryController(identities,queries,chain));proxyFactory.setProxyTargetClass(true);
    check("validated-controller-supports-real-cglib-proxy",OperationsQueryController.class.getAnnotation(Validated.class)!=null&&proxyFactory.getProxy(OperationsQueryController.class.getClassLoader()) instanceof OperationsQueryController);
    store.create("organization","gap-governance-root",null,null,Map.of("parentId",""));store.create("organization","gap-governance-child",null,null,Map.of("parentId","gap-governance-root"));
    store.create("user","gap-governance-alice",null,null,Map.of("orgIds",List.of("gap-governance-root"),"roles",List.of("ADMIN")));
    store.create("user","gap-governance-bob",null,null,Map.of("orgIds",List.of("gap-governance-child"),"roles",List.of("USER")));
    store.create("user","gap-governance-carol",null,null,Map.of("orgIds",List.of("gap-governance-other"),"roles",List.of("USER")));
    Actor alice=identities.actor("gap-governance-alice"),bob=identities.actor("gap-governance-bob"),carol=identities.actor("gap-governance-carol");
    String model="gap-governance-model";
    usage.quota(alice,Map.of("id","gap-governance-user","subjectType","USER","subjectId",alice.userId(),"modelId",model,"period","MONTH","maxTokens",1000));
    usage.quota(alice,Map.of("id","gap-governance-org","subjectType","ORG","subjectId","gap-governance-root","orgScope","SUBTREE","modelId",model,"period","MONTH","maxTokens",1000));
    usage.quota(alice,Map.of("id","gap-governance-global","subjectType","GLOBAL","modelId",model,"period","MONTH","maxTokens",1000));
    usage.quota(alice,Map.of("id","gap-governance-other-user","subjectType","USER","subjectId",bob.userId(),"modelId",model,"period","MONTH","maxTokens",1000));
    String a=usage.begin(scope(alice,model),model,"CHAT",8,2);usage.success(a,Map.of("total_tokens",10));
    String b=usage.begin(scope(bob,model),model,"CHAT",5,2);usage.failed(b,"SYNTHETIC_NO_USAGE");
    String c=usage.begin(scope(carol,model),model,"CHAT",2,1);usage.success(c,Map.of("total_tokens",3));
    store.create("runtime-usage","gap-governance-old-active",alice.userId(),model,Map.of("id","gap-governance-old-active","userId",alice.userId(),"orgIds",alice.orgIds(),"modelId",model,"capability","CHAT","status","RESERVED","reservedTokens",4,"startedAt","2000-01-01T00:00:00Z"));
    var me=usage.me(alice);
    check("admin-personal-quotas-do-not-expand-to-other-users",((List<?>)me.get("quotas")).size()==3);
    check("personal-ledger-only-owner",((List<Map<String,Object>>)me.get("usage")).stream().allMatch(row->alice.userId().equals(row.get("userId"))));
    check("user-quota-only-own-tokens",used(rule(me,"gap-governance-user"),"tokens")==10);
    check("subtree-shared-org-includes-unknown-reservation",used(rule(me,"gap-governance-org"),"tokens")==17);
    check("global-shared-total-includes-other-organizations",used(rule(me,"gap-governance-global"),"tokens")==20);
    check("unknown-count-visible-without-other-user-items",used(rule(me,"gap-governance-org"),"unknownCalls")==1&&!rule(me,"gap-governance-org").containsKey("usage"));
    check("concurrent-reservations-cross-utc-period",used(rule(me,"gap-governance-org"),"concurrent")==1);
    check("utc-month-boundaries",String.valueOf(rule(me,"gap-governance-org").get("periodStart")).endsWith("T00:00:00Z")&&"UTC".equals(me.get("timezone")));
    usage.quota(alice,Map.of("id","gap-governance-warn","subjectType","USER","subjectId",alice.userId(),"modelId","gap-governance-warn-model","period","TOTAL","maxCalls",0,"enforcement","WARN"));
    usage.begin(scope(alice,"gap-governance-warn-model"),"gap-governance-warn-model","CHAT",1,1);usage.begin(scope(alice,"gap-governance-warn-model"),"gap-governance-warn-model","CHAT",1,1);
    check("warn-over-limit-continues-real-ledger",store.list("runtime-usage").stream().filter(row->"gap-governance-warn-model".equals(row.resourceId())).count()==2);
    check("warn-notification-deduplicated",store.list("runtime-notification").stream().filter(row->"gap-governance-warn".equals(row.data().get("quotaId"))).count()==1);
    usage.quota(alice,Map.of("id","gap-governance-block","subjectType","USER","subjectId",alice.userId(),"modelId","gap-governance-block-model","period","TOTAL","maxCalls",0));
    boolean denied=false;try{usage.begin(scope(alice,"gap-governance-block-model"),"gap-governance-block-model","CHAT",0,0);}catch(ApiException error){denied=error.status()==429;}
    check("legacy-default-block-denies",denied&&store.list("runtime-usage").stream().noneMatch(row->"gap-governance-block-model".equals(row.resourceId())));
    usage.quota(alice,Map.of("id","gap-governance-block","subjectType","USER","subjectId",alice.userId(),"modelId","gap-governance-block-model","period","TOTAL","maxCalls",0,"enabled",false));
    String disabled=usage.begin(scope(alice,"gap-governance-block-model"),"gap-governance-block-model","CHAT",0,0);
    check("disabled-skips-enforcement-and-preserves-rule",store.find("runtime-usage",disabled).isPresent()&&store.find("runtime-quota","gap-governance-block").isPresent());
    var raw=new LinkedHashMap<String,Object>(Map.of("id","gap-governance-trace","userId",bob.userId(),"resourceId","gap-governance-resource","status","COMPLETED","acceptedAt","2026-01-01T00:00:00Z","finishedAt","2026-01-01T00:00:01Z","input","PRIVATE_SENTINEL","result",Map.of("body","PRIVATE_SENTINEL"),"events",List.of("PRIVATE_SENTINEL")));
    store.create("runtime-run","gap-governance-trace",bob.userId(),"gap-governance-resource",raw);
    var all=OperationsQueryService.Filter.of(Map.of());var traces=queries.traces(alice,all);
    check("admin-cross-user-only-metadata",traces.size()==1&&!traces.toString().contains("PRIVATE_SENTINEL")&&!traces.getFirst().containsKey("input")&&!traces.getFirst().containsKey("result")&&!traces.getFirst().containsKey("events"));
    check("ordinary-user-no-other-runs",queries.traces(carol,all).isEmpty());
    check("trace-user-org-resource-time-status-filters",queries.traces(alice,OperationsQueryService.Filter.of(Map.of("userId",bob.userId(),"orgId","gap-governance-child","resourceId","gap-governance-resource","from","2026-01-01","to","2026-01-02","status","COMPLETED"))).size()==1);
    check("exclusive-end-time",queries.traces(alice,OperationsQueryService.Filter.of(Map.of("to","2026-01-01"))).isEmpty());
    usage.audit(scope(bob,"gap-governance-mcp"),"CAPABILITY_FAILED","gap-governance-mcp",Map.of("resourceType","MCP","toolName","actual.lookup","errorCode","MCP_TOOL_ERROR","durationMs",21,"input","PRIVATE_SENTINEL","result","PRIVATE_SENTINEL"));
    var mcps=queries.audits(alice,OperationsQueryService.Filter.of(Map.of("module","MCP","action","CAPABILITY_FAILED","userId",bob.userId())),true);
    check("mcp-real-name-code-duration-metadata",mcps.size()==1&&"actual.lookup".equals(mcps.getFirst().get("toolName"))&&"MCP_TOOL_ERROR".equals(mcps.getFirst().get("errorCode"))&&Long.parseLong(String.valueOf(mcps.getFirst().get("durationMs")))==21);
    check("audit-excludes-payload-bodies",!mcps.toString().contains("PRIVATE_SENTINEL"));
    check("csv-respects-user-scope-and-filters",queries.csv(carol,all).lines().count()==1&&queries.csv(alice,OperationsQueryService.Filter.of(Map.of("module","MCP"))).contains("actual.lookup"));
    check("csv-formula-escaping",OperationsQueryService.csvCell("=SUM(1,2)").startsWith("\"'=")&&OperationsQueryService.csvCell("\t@x").startsWith("\"'"));
    store.create("runtime-audit","gap-governance-legacy",alice.userId(),null,Map.of("id","gap-governance-legacy","userId",alice.userId(),"timestamp","2020-01-01T00:00:00Z","details",Map.of("input","PRIVATE_SENTINEL")));
    check("historical-record-not-claimed-verified",Values.number(chain.verify(alice),"legacyUnverifiedRecords",0)==1&&"LEGACY_UNVERIFIED".equals(queries.audits(alice,OperationsQueryService.Filter.of(Map.of("to","2020-01-02")),false).getFirst().get("chainStatus")));
    var pool=Executors.newFixedThreadPool(8);var jobs=new ArrayList<Future<?>>();try{for(int i=0;i<32;i++){final int n=i;jobs.add(pool.submit(()->chain.append("gap-governance-chain-"+n,alice.userId(),null,Map.of("id","gap-governance-chain-"+n,"userId",alice.userId(),"timestamp",Instant.now().toString()))));}for(var job:jobs)job.get();}finally{pool.shutdownNow();}
    var verification=chain.verify(alice);check("concurrent-append-continuous-sequence-and-head","CONSISTENT".equals(verification.get("status"))&&Values.number(verification,"chainedRecords",0)==33);
    var snapshot=store.list("runtime-audit").stream().map(row->new LinkedHashMap<String,Object>(row.data())).map(row->(Map<String,Object>)row).toList();var head=store.get("operations-audit-head","global").data();
    var modified=new ArrayList<>(snapshot);var changed=new LinkedHashMap<>(modified.getFirst());changed.put("userId","synthetic modified");modified.set(0,changed);check("modified-record-detected","INCONSISTENT".equals(AuditChainService.verifySnapshot(modified,head).get("status")));
    var missing=new ArrayList<>(snapshot);missing.removeIf(row->row.containsKey("chain")&&Values.number(Values.object(row,"chain"),"sequence",0)==12);check("missing-middle-record-detected","INCONSISTENT".equals(AuditChainService.verifySnapshot(missing,head).get("status")));
    var tail=new ArrayList<>(snapshot);tail.removeIf(row->row.containsKey("chain")&&Values.number(Values.object(row,"chain"),"sequence",0)==33);check("missing-tail-head-mismatch-detected","INCONSISTENT".equals(AuditChainService.verifySnapshot(tail,head).get("status")));
    check("missing-head-detected","INCONSISTENT".equals(AuditChainService.verifySnapshot(snapshot,Map.of()).get("status")));
    var wrongHead=new LinkedHashMap<>(head);wrongHead.put("hash","bad");check("modified-head-detected","INCONSISTENT".equals(AuditChainService.verifySnapshot(snapshot,wrongHead).get("status")));
    var original=store.list("runtime-audit").stream().filter(item->item.data().containsKey("chain")).findFirst().orElseThrow();
    store.rows.put("runtime-audit:"+original.id(),new RecordDocument(original.kind(),original.id(),"synthetic-owner-change",original.resourceId(),original.data(),original.version(),original.createdAt(),original.updatedAt()));
    check("storage-owner-modification-detected","INCONSISTENT".equals(chain.verify(alice).get("status")));store.rows.put("runtime-audit:"+original.id(),original);
    var guardStore=new RecordStore();var guardChain=new AuditChainService(guardStore,new Manager());guardChain.append("gap-governance-protected",alice.userId(),model,Map.of("id","spoof","userId","spoof","chain",Map.of("sequence",999)));
    var guarded=guardStore.get("runtime-audit","gap-governance-protected");check("sequence-and-storage-identity-not-user-writable",Values.number(Values.object(guarded.data(),"chain"),"sequence",0)==1&&alice.userId().equals(guarded.data().get("userId"))&&guardChain.verify(alice).get("status").equals("CONSISTENT"));
    store.failAudit=true;usage.audit(scope(alice,model),"SYNTHETIC_FAILURE",model,Map.of());check("audit-write-failure-does-not-throw-to-business",true);store.failAudit=false;
    boolean adminOnly=false;try{chain.verify(bob);}catch(ApiException error){adminOnly=error.status()==403;}check("chain-verification-admin-only",adminOnly);
    var total=queries.overview(alice,OperationsQueryService.Filter.of(Map.of("range","30D")));check("overview-real-ledger-success-and-unknown",Values.number(Values.object(total,"summary"),"knownTokens",-1)==13&&Values.number(Values.object(total,"summary"),"unknownCalls",-1)==1);
    boolean invalid=false;try{queries.overview(alice,OperationsQueryService.Filter.of(Map.of("range","CUSTOM","from","2026-02-02","to","2026-01-01")));}catch(ApiException error){invalid=error.status()==400;}check("invalid-window-explicit-validation",invalid);
    store.create("runtime-usage","gap-governance-old-usage",bob.userId(),"gap-governance-old-model",Map.of("id","gap-governance-old-usage","runId","gap-governance-trace","userId",bob.userId(),"orgIds",bob.orgIds(),"modelId","gap-governance-old-model","status","SETTLED","outcome","SUCCEEDED","totalTokens",5,"startedAt","2026-01-01T12:00:00Z"));
    var custom=queries.overview(alice,OperationsQueryService.Filter.of(Map.of("range","CUSTOM","from","2026-01-01","to","2026-01-03")));
    check("custom-window-controls-real-data",Values.number(Values.object(custom,"summary"),"knownTokens",-1)==5&&Values.number(Values.object(custom,"summary"),"calls",-1)==1&&((List<?>)custom.get("trend")).size()==2);
    System.out.println("GOVERNANCE_PURE_PASSED checks="+checks);
}
try{probe();}catch(Throwable error){System.out.println("FAIL "+error);error.printStackTrace(System.out);}
/exit
