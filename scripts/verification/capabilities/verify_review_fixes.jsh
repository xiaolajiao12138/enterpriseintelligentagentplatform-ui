import com.shenzhenenergy.newplatform.capabilities.*;
import com.shenzhenenergy.newplatform.core.*;
import com.shenzhenenergy.newplatform.core.persistence.*;
import com.shenzhenenergy.newplatform.identity.*;
import com.shenzhenenergy.newplatform.knowledge.*;
import com.shenzhenenergy.newplatform.runtime.UsageService;
import com.fasterxml.jackson.databind.*;
import io.agentscope.core.tool.mcp.*;
import java.nio.file.*;
import java.nio.charset.*;
import java.security.*;
import java.lang.reflect.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.springframework.transaction.*;
import org.springframework.transaction.support.*;
import org.springframework.web.reactive.function.client.WebClient;
// 直接调用当前生产类；数据库边界仅以接口动态代理提供合成只读记录，不连接数据库。
var passed = new AtomicInteger();
var failed = new AtomicInteger();
void verify(String name,Runnable action) { try { action.run(); passed.incrementAndGet(); System.out.println("PASS "+name); } catch(Throwable error) { failed.incrementAndGet(); System.out.println("FAIL "+name+" "+error.getClass().getSimpleName()+": "+error.getMessage()); } }
void require(boolean condition,String reason) { if(!condition)throw new AssertionError(reason); }
Object invoke(Method method,Object target,Object... values) { try { method.setAccessible(true); return method.invoke(target,values); } catch(InvocationTargetException e) { if(e.getCause() instanceof RuntimeException r)throw r; throw new RuntimeException(e.getCause()); } catch(Exception e) { throw new RuntimeException(e); } }
Method method(Class<?> type,String name,Class<?>... parameters) { try { return type.getDeclaredMethod(name,parameters); } catch(Exception e) { throw new RuntimeException(e); } }
var root=Path.of(System.getProperty("user.dir"));
var output=Path.of(System.getProperty("cap.output")).toAbsolutePath();
var json=new ObjectMapper();
var actor=new Actor("probe-user","合成调用者",List.of("probe-org"),List.of());
var scope=new ExecutionScope(actor,"probe-run-"+System.nanoTime(),"probe-script",Map.of());
var secrets=new SecretService(output.toString(),json);
var httpService=new CapabilityService(null,new CapabilityHttpClient(secrets),null,null,null,null,List.of(new CurrentIdentityJavaQueryTool()));
var httpMethod=method(CapabilityService.class,"http",ExecutionScope.class,Map.class,Map.class);
verify("http-template-before-uri-encoded-path",()->{
    var config=new LinkedHashMap<String,Object>();config.put("readOnly",true);config.put("url","http://127.0.0.1:19090/query/{department}");config.put("inputSchema",Map.of("type","object","properties",Map.of("department",Map.of("type","string")),"required",List.of("department")));config.put("parameterMapping",Map.of("department",Map.of("in","path","name","department")));
    var result=(Map<?,?>)invoke(httpMethod,httpService,scope,config,Map.of("department","投研/分析 ?"));
    require("投研/分析 ?".equals(((Map<?,?>)result.get("data")).get("data") instanceof Map<?,?> data?data.get("department"):null),"path value was not encoded and restored");
});
verify("http-unresolved-template-rejected",()->{
    try { invoke(httpMethod,httpService,scope,Map.of("readOnly",true,"url","http://127.0.0.1:19090/query/{missing}","inputSchema",Map.of("type","object")),Map.of());throw new AssertionError("unresolved template accepted"); } catch(ApiException e) { require("VALIDATION_FAILED".equals(e.code()),"wrong code"); }
});
verify("java-query-catalog-real-handler",()->require(httpService.javaTools().stream().anyMatch(tool->"current_identity".equals(tool.get("handlerId"))),"handler missing"));
verify("java-query-current-trusted-identity",()->{
    var result=(Map<?,?>)invoke(method(CapabilityService.class,"javaQuery",ExecutionScope.class,Map.class,Map.class),httpService,scope,Map.of("handlerId","current_identity"),Map.of());require("probe-user".equals(result.get("userId"))&&List.of("probe-org").equals(result.get("orgIds")),"not scope identity");
});
verify("java-query-unknown-handler-fails",()->{
    try{invoke(method(CapabilityService.class,"javaQuery",ExecutionScope.class,Map.class,Map.class),httpService,scope,Map.of("handlerId","java.lang.Runtime"),Map.of());throw new AssertionError("arbitrary handler allowed");}catch(ApiException e){require("TOOL_NOT_FOUND".equals(e.code()),"wrong error");}
});
var rows=new ConcurrentHashMap<String,RecordRow>();
var mapper=(RecordMapper)java.lang.reflect.Proxy.newProxyInstance(RecordMapper.class.getClassLoader(),new Class<?>[]{RecordMapper.class},(proxy,called,values)->{if(called.getName().equals("find"))return rows.get(values[0]+":"+values[1]);if(called.getName().equals("list"))return List.of();throw new UnsupportedOperationException("write/other mapper call forbidden: "+called.getName());});
var store=new RecordStore(mapper,json,null);
var fileService=new FileService(null,null,output.resolve("runtime").toString(),64L*1024*1024);
var scripts=new ScriptService(store,null,fileService,output.resolve("runtime").toString());
var mcp=new McpService(store,null,secrets,scripts);
verify("mcp-arguments-trusted-overwrite",()->{
    var identity=Map.of("userId",Map.of("in","arguments","name","user_id"),"orgIds",Map.of("in","arguments","name","org_ids"));
    var result=(Map<?,?>)invoke(method(McpService.class,"trustedArguments",Map.class,Actor.class,Map.class),mcp,Map.of("identityMapping",identity),actor,Map.of("user_id","forged","org_ids",List.of("forged")));
    require("probe-user".equals(result.get("user_id"))&&List.of("probe-org").equals(result.get("org_ids")),"identity was not overwritten");
});
for(String transport:List.of("STREAMABLE_HTTP","SSE")) verify("mcp-"+transport+"-trusted-header",()->{
    var config=new LinkedHashMap<String,Object>();config.put("transport",transport);config.put("url",transport.equals("SSE")?"http://127.0.0.1:19092/sse":"http://127.0.0.1:19091/mcp");config.put("timeoutSeconds",5);config.put("headers",Map.of("X-Fixture-User","forged"));config.put("identityMapping",Map.of("userId",Map.of("in","header","name","x-fixture-user"),"orgIds",Map.of("in","header","name","x-fixture-orgs")));
    try(var client=(McpClientWrapper)invoke(method(McpService.class,"client",String.class,Map.class,Actor.class),mcp,"probe-http",config,actor)){client.initialize().block(Duration.ofSeconds(5));var result=client.callTool("fixture_identity",Map.of()).block(Duration.ofSeconds(5));var raw=json.valueToTree(result);var answer=json.readTree(raw.at("/content/0/text").asText());require(answer.at("/identity/userId").asText().equals("probe-user"),"header spoofed");require(answer.at("/identity/orgIds").asText().equals("[\"probe-org\"]"),"org header missing");}catch(Exception e){throw new RuntimeException(e);}
});
var scriptPath=output.resolve("runtime/scripts/script-v1/main.py");
Files.createDirectories(scriptPath.getParent());
Files.copy(root.resolve("runtime/fixtures/capabilities/review_script.py"),scriptPath,StandardCopyOption.REPLACE_EXISTING);
var version=new LinkedHashMap<String,Object>();
version.putAll(Map.of("id","script-v1","resourceId","probe-script","path","script-v1/main.py","sha256",HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(scriptPath))),"interpreter","python3","argumentsSchema",Map.of("type","object","properties",Map.of("mode",Map.of("type","string")))));
var row=new RecordRow();
row.kind="script-version";row.id="script-v1";row.resourceId="probe-script";row.ownerId="probe-user";row.payload=json.writeValueAsString(version);row.statusCd="VALID";row.version=1;row.createdAt=java.sql.Timestamp.from(Instant.now());row.updatedAt=row.createdAt;
rows.put("script-version:script-v1",row);
for(String stream:List.of("stdout","stderr")) verify("script-"+stream+"-output-limit-during-run",()->{
    long start=System.nanoTime();try{scripts.execute(scope,"probe-script",Map.of("scriptVersionId","script-v1","timeoutSeconds",8),Map.of("mode",stream));throw new AssertionError("over limit accepted");}catch(ApiException e){require("OUTPUT_LIMIT".equals(e.code()),"wrong error: "+e.code());require((System.nanoTime()-start)/1_000_000<3000,"limit applied after script exit");}
});
verify("script-normal-json",()->require(Boolean.TRUE.equals(scripts.execute(scope,"probe-script",Map.of("scriptVersionId","script-v1","timeoutSeconds",3),Map.of("mode","normal")).get("ok")),"normal output failed"));
verify("script-timeout-preserved",()->{
    try{scripts.execute(scope,"probe-script",Map.of("scriptVersionId","script-v1","timeoutSeconds",1),Map.of("mode","timeout"));throw new AssertionError("timeout accepted");}catch(ApiException e){require("TIMEOUT".equals(e.code()),"wrong error: "+e.code());}
});
verify("script-cancel-preserved",()->{
    var executor=Executors.newSingleThreadExecutor();var result=new CompletableFuture<String>();var worker=new AtomicReference<Thread>();try{executor.execute(()->{worker.set(Thread.currentThread());try{scripts.execute(scope,"probe-script",Map.of("scriptVersionId","script-v1","timeoutSeconds",8),Map.of("mode","timeout"));result.complete("SUCCESS");}catch(ApiException e){result.complete(e.code());}});while(worker.get()==null)Thread.onSpinWait();Thread.sleep(200);worker.get().interrupt();require("CANCELLED".equals(result.get(3,TimeUnit.SECONDS)),"cancel code lost");}catch(Exception e){throw new RuntimeException(e);}finally{executor.shutdownNow();}
});
verify("script-success-failure-clean-workdirs",()->{try(var children=Files.list(output.resolve("runtime/workspaces").resolve(scope.runId()))){require(children.findAny().isEmpty(),"script workdir left behind");}catch(Exception e){throw new RuntimeException(e);}});
var stdioPath=output.resolve("runtime/scripts/stdio-v1/main.js");
Files.createDirectories(stdioPath.getParent());
Files.writeString(stdioPath,"require("+json.writeValueAsString(root.resolve("runtime/fixtures/capabilities/mcp_fixture.cjs").toString())+").stdioMain();\n");
var stdioVersion=Map.<String,Object>of("id","stdio-v1","resourceId","probe-mcp-script","path","stdio-v1/main.js","sha256",HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(stdioPath))),"interpreter","node");
var stdioRow=new RecordRow();
stdioRow.kind="script-version";stdioRow.id="stdio-v1";stdioRow.resourceId="probe-mcp-script";stdioRow.ownerId="probe-user";stdioRow.payload=json.writeValueAsString(stdioVersion);stdioRow.statusCd="VALID";stdioRow.version=1;stdioRow.createdAt=row.createdAt;stdioRow.updatedAt=row.updatedAt;
rows.put("script-version:stdio-v1",stdioRow);
verify("mcp-STDIO-trusted-environment",()->{
    var config=Map.<String,Object>of("transport","STDIO","scriptVersionId","stdio-v1","timeoutSeconds",5,"identityMapping",Map.of("userId",Map.of("in","env","name","ACCEPT_CAP_USER"),"orgIds",Map.of("in","env","name","ACCEPT_CAP_ORGS")));
    try(var client=(McpClientWrapper)invoke(method(McpService.class,"client",String.class,Map.class,Actor.class),mcp,"probe-stdio",config,actor)){client.initialize().block(Duration.ofSeconds(5));var result=client.callTool("fixture_identity",Map.of()).block(Duration.ofSeconds(5));var raw=json.valueToTree(result);var answer=json.readTree(raw.at("/content/0/text").asText());require(answer.at("/identity/userId").asText().equals("probe-user"),"stdio user missing");require(answer.at("/identity/orgIds").asText().equals("[\"probe-org\"]"),"stdio org missing");}catch(Exception e){throw new RuntimeException(e);}
});
// 在真实Access/CapabilityService之间保留旧Run Actor，只有存储中的组织变更；个人授权持续存在。
RecordRow projection(String kind,String id,String owner,String resource,Map<String,Object> data) {try{var value=new RecordRow();value.kind=kind;value.id=id;value.ownerId=owner;value.resourceId=resource;value.payload=json.writeValueAsString(data);value.statusCd="VALID";value.version=1;value.createdAt=java.sql.Timestamp.from(Instant.now());value.updatedAt=value.createdAt;return value;}catch(Exception error){throw new RuntimeException(error);}}
var scopeRows=new ConcurrentHashMap<String,RecordRow>();
var scopeMapper=(RecordMapper)java.lang.reflect.Proxy.newProxyInstance(RecordMapper.class.getClassLoader(),new Class<?>[]{RecordMapper.class},(proxy,called,values)->{return switch(called.getName()){case "find"->scopeRows.get(values[0]+":"+values[1]);case "list"->scopeRows.values().stream().filter(value->value.kind.equals(values[0])).toList();case "lock"->null;case "insert"->{var value=(RecordRow)values[0];value.statusCd="VALID";value.version=1;value.createdAt=java.sql.Timestamp.from(Instant.now());value.updatedAt=value.createdAt;scopeRows.put(value.kind+":"+value.id,value);yield 1;}default->throw new UnsupportedOperationException("unsupported in-memory fixture call: "+called.getName());};});
var transactionManager=(PlatformTransactionManager)java.lang.reflect.Proxy.newProxyInstance(PlatformTransactionManager.class.getClassLoader(),new Class<?>[]{PlatformTransactionManager.class},(proxy,called,values)->called.getName().equals("getTransaction")?new SimpleTransactionStatus():null);
var scopeStore=new RecordStore(scopeMapper,json,new TransactionTemplate(transactionManager));
scopeRows.put("user:transfer-user",projection("user","transfer-user","transfer-user","",Map.of("name","调岗验收用户","enabled",true,"orgIds",List.of("after-org"),"roles",List.of("USER"))));
var entry=Map.<String,Object>of("id","transfer-entry","type","AGENT","status","PUBLISHED","publishedVersion",1,"bindings",List.of("transfer-java","transfer-http","transfer-mcp"));
var javaResource=Map.<String,Object>of("id","transfer-java","type","TOOL","status","PUBLISHED","publishedVersion",1,"config",Map.of("kind","JAVA","handlerId","current_identity"));
var httpConfig=Map.<String,Object>of("kind","HTTP","readOnly",true,"method","POST","url","http://127.0.0.1:19090/query/synthetic","inputSchema",Map.of("type","object"),"identityMapping",Map.of("orgIds",Map.of("in","body","name","org_ids")));
var httpResource=Map.<String,Object>of("id","transfer-http","type","TOOL","status","PUBLISHED","publishedVersion",1,"config",httpConfig);
var mcpConfig=Map.<String,Object>of("transport","STREAMABLE_HTTP","url","http://127.0.0.1:19091/mcp","readOnly",true,"timeoutSeconds",5,"allowedTools",List.of("fixture_identity"),"tools",List.of(Map.of("name","fixture_identity","inputSchema",Map.of("type","object"))),"identityMapping",Map.of("orgIds",Map.of("in","header","name","x-fixture-orgs")));
var mcpResource=Map.<String,Object>of("id","transfer-mcp","type","MCP","status","PUBLISHED","publishedVersion",1,"config",mcpConfig);
for(var resource:List.of(entry,javaResource,httpResource,mcpResource)){String id=resource.get("id").toString();scopeRows.put("resource:"+id,projection("resource",id,"resource-owner",id,resource));scopeRows.put("resource-version:"+id+":1",projection("resource-version",id+":1","resource-owner",id,resource));}
scopeRows.put("resource-grant:personal",projection("resource-grant","personal","resource-owner","transfer-entry",Map.of("resourceId","transfer-entry","subjectType","USER","subjectId","transfer-user","actions",List.of("USE"))));
var scopeIdentities=new IdentityService(scopeStore,"mock","","",WebClient.builder(),"","",secrets);
var scopeAccess=new AccessService(scopeStore,scopeIdentities);
var scopeMcp=new McpService(scopeStore,scopeAccess,secrets,scripts);
var scopeCapabilities=new CapabilityService(scopeAccess,new CapabilityHttpClient(secrets),scripts,null,scopeMcp,new UsageService(scopeStore,scopeIdentities,new com.shenzhenenergy.newplatform.operations.AuditChainService(scopeStore,transactionManager)),List.of(new CurrentIdentityJavaQueryTool()));
var oldActor=new Actor("transfer-user","调岗验收用户",List.of("before-org"),List.of("USER"));
var oldScope=new ExecutionScope(oldActor,"transfer-probe","transfer-entry",Map.of("transfer-entry",entry,"transfer-java",javaResource,"transfer-http",httpResource,"transfer-mcp",mcpResource));
verify("old-run-personal-grant-current-java-organization",()->{var result=scopeCapabilities.invoke(oldScope,"transfer-java",Map.of());require(List.of("after-org").equals(result.get("orgIds")),"Java injected old Run org");require(List.of("before-org").equals(oldScope.actor().orgIds()),"probe did not preserve old snapshot");});
verify("old-run-personal-grant-current-http-organization",()->{var result=scopeCapabilities.invoke(oldScope,"transfer-http",Map.of());var body=json.valueToTree(result).at("/data/data/body/org_ids");require(body.isArray()&&body.get(0).asText().equals("after-org"),"HTTP injected old Run org");});
verify("old-run-personal-grant-current-mcp-organization",()->{var result=scopeCapabilities.invoke(oldScope,"transfer-mcp",Map.of("toolName","fixture_identity","arguments",Map.of()));try{var answer=json.readTree(json.valueToTree(result).at("/result/content/0/text").asText());require("[\"after-org\"]".equals(answer.at("/identity/orgIds").asText()),"MCP injected old Run org");}catch(Exception error){throw new RuntimeException(error);}});
// 格式探针直接调用真实发布前校验；坏文本、截断容器和MP3帧不得进入FileService。
var audioMethod=method(ModelService.class,"verifiedAudioMime",byte[].class,boolean.class);
var modelService=new ModelService(null,null,null,null,null);
var wav=new byte[684];
var wavBuffer=java.nio.ByteBuffer.wrap(wav).order(java.nio.ByteOrder.LITTLE_ENDIAN);
wavBuffer.put("RIFF".getBytes()).putInt(wav.length-8).put("WAVEfmt ".getBytes()).putInt(16).putShort((short)1).putShort((short)1).putInt(16000).putInt(32000).putShort((short)2).putShort((short)16).put("data".getBytes()).putInt(wav.length-44);
var mp3=Files.readAllBytes(root.resolve("runtime/fixtures/capabilities/tone.mp3"));
void rejectAudio(byte[] value,boolean dashscope){try{invoke(audioMethod,modelService,value,dashscope);throw new AssertionError("bad audio accepted");}catch(ApiException e){require("MODEL_OUTPUT_INVALID".equals(e.code()),"wrong audio error: "+e.code());}}
verify("tts-error-text-rejected",()->rejectAudio("{\"error\":\"not audio\"}".getBytes(),false));
verify("tts-truncated-wav-rejected",()->rejectAudio(Arrays.copyOf(wav,wav.length-7),false));
verify("tts-truncated-mp3-rejected",()->rejectAudio(Arrays.copyOf(mp3,mp3.length-16),false));
verify("tts-complete-wav-accepted",()->require("audio/wav".equals(invoke(audioMethod,modelService,wav.clone(),false)),"WAV rejected"));
verify("tts-complete-mp3-accepted",()->require("audio/mpeg".equals(invoke(audioMethod,modelService,mp3.clone(),false)),"MP3 rejected"));
verify("tts-dashscope-stream-wav-normalized",()->{var b=wav.clone();var v=java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN);v.putInt(4,2147483583).putInt(40,2147483547);require("audio/wav".equals(invoke(audioMethod,modelService,b,true)),"stream WAV rejected");require(v.getInt(4)==b.length-8&&v.getInt(40)==b.length-44,"unknown lengths not normalized");});
verify("tts-stream-placeholder-unconfigured-rejected",()->{var b=wav.clone();java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(4,2147483583).putInt(40,2147483547);rejectAudio(b,false);});
verify("tts-invalid-pcm-alignment-rejected",()->{var b=wav.clone();java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN).putShort(32,(short)1);rejectAudio(b,false);});
System.out.println("CAPABILITY_REVIEW_FIXES_RESULT: passed="+passed.get()+", failed="+failed.get());
/exit
