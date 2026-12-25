import java.util.*;
import java.util.concurrent.atomic.*;
import java.util.concurrent.*;
import java.lang.reflect.*;
import java.nio.file.*;
import java.nio.charset.*;
import java.net.*;
import java.util.regex.*;
import com.sun.net.httpserver.*;
import com.fasterxml.jackson.databind.*;
import com.shenzhenenergy.newplatform.core.*;
import com.shenzhenenergy.newplatform.identity.*;
import com.shenzhenenergy.newplatform.knowledge.*;
import com.shenzhenenergy.newplatform.capabilities.*;
import com.shenzhenenergy.newplatform.persistence.shared.*;
import com.shenzhenenergy.newplatform.persistence.assets.*;
import com.shenzhenenergy.newplatform.persistence.knowledge.*;
import org.springframework.web.reactive.function.client.*;
import org.springframework.beans.factory.annotation.*;
import org.springframework.core.env.*;
import org.springframework.transaction.support.*;
interface Check { void run() throws Exception; }
var passed=new AtomicInteger();var failed=new AtomicInteger();
void require(boolean value,String message){if(!value)throw new AssertionError(message);}
void verify(String name,Check check){try{check.run();passed.incrementAndGet();System.out.println("PASS "+name);}catch(Throwable error){failed.incrementAndGet();System.out.println("FAIL "+name+" "+error.getClass().getSimpleName()+": "+error.getMessage());}}
@SuppressWarnings("unchecked") Map<String,Object> map(Object value){return (Map<String,Object>)value;}
Object invoke(Object target,String name,Class<?>[] types,Object... args)throws Exception{var method=target.getClass().getDeclaredMethod(name,types);method.setAccessible(true);try{return method.invoke(target,args);}catch(InvocationTargetException error){if(error.getCause() instanceof Exception exception)throw exception;throw error;}}
var json=new ObjectMapper();
var requests=new CopyOnWriteArrayList<Map<String,Object>>();
var central=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
var legacy=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
void handler(HttpServer server,String target){server.createContext("/",exchange->{try{requests.add(Map.of("target",target,"method",exchange.getRequestMethod(),"uri",exchange.getRequestURI().toString(),"body",new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8),"credential",Objects.requireNonNullElse(exchange.getRequestHeaders().getFirst("api-key"),"")));var reply=Map.of("status","ok","result",List.of(Map.of("id","chunk","score",0.9)));byte[] body=json.writeValueAsBytes(reply);exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,body.length);exchange.getResponseBody().write(body);}finally{exchange.close();}});server.start();}
handler(central,"central");handler(legacy,"legacy");
String centralUrl="http://127.0.0.1:"+central.getAddress().getPort();
String legacyUrl="http://127.0.0.1:"+legacy.getAddress().getPort();
class FixtureAccess extends AccessService {
 boolean denied=false;FixtureAccess(){super(null,null,null,null);}
 @Override public void requireUse(ExecutionScope scope,String id){if(denied)throw new ApiException(403,"PERMISSION_DENIED","fixture denied");}
 @Override public void require(Actor actor,String id,String action){if(denied)throw new ApiException(403,"PERMISSION_DENIED","fixture denied");}
 @Override public boolean can(Actor actor,String id,String action){return !denied;}
}
var access=new FixtureAccess();
var actor=new Actor("fixture-owner","合成用户",List.of("fixture-org"),List.of());
var secrets=new SecretService(null,""){@Override public String resolve(String reference){if(reference.isBlank())return "";if(!reference.equals("DB:fixture-qdrant"))throw new AssertionError("unexpected credential reference");return "SYNTHETIC_QDRANT_KEY";}};
var vectors=new QdrantGateway(WebClient.builder(),secrets);
var models=new ModelService(null,null,null,null,null){@Override public List<List<Double>> embed(ExecutionScope scope,String id,List<String> texts){return texts.stream().map(text->List.of(0.1,0.2)).toList();}};
Map<String,Object> resourceConfig(){return new LinkedHashMap<>(Map.of("embeddingModelId","model","qdrantCredentialRef","DB:fixture-qdrant","keywordFallback",false,"chunkSize",1000,"chunkOverlap",150));}
RecordDocument record(String kind,String id,Map<String,Object> data){return new RecordDocument(kind,id,"fixture-owner","kb",data,1,"now","now");}
var cleaned=new CopyOnWriteArrayList<String>();
var documentRow=new AtomicReference<KnowledgeRows.DocumentRow>();
var generationRow=new AtomicReference<KnowledgeRows.GenerationRow>();
var chunkRows=new AtomicReference<List<KnowledgeRows.ChunkRow>>(List.of());
var transactions=new TransactionTemplate(){@Override public <T>T execute(TransactionCallback<T> callback){return callback.doInTransaction(new SimpleTransactionStatus());}};
var transactionMapper=(TransactionMapper)java.lang.reflect.Proxy.newProxyInstance(TransactionMapper.class.getClassLoader(),new Class<?>[]{TransactionMapper.class},(proxy,method,args)->{if(method.getName().equals("lock"))return null;throw new AssertionError("unexpected transaction call");});
var support=new PersistenceSupport(json,transactionMapper,transactions);
var mapper=(KnowledgeMapper)java.lang.reflect.Proxy.newProxyInstance(KnowledgeMapper.class.getClassLoader(),new Class<?>[]{KnowledgeMapper.class},(proxy,method,args)->switch(method.getName()){
 case "listDocuments" -> documentRow.get()==null?List.of():List.of(documentRow.get());
 case "findDocument" -> documentRow.get();
 case "findDocumentVersionByNumber" -> null;
 case "findGeneration" -> generationRow.get();
 case "listChunks" -> chunkRows.get();
 case "listGenerations" -> {var query=(KnowledgeRows.Query)args[0];cleaned.add(query.collectionName+"@"+query.vectorEndpoint);yield List.of();}
 default -> throw new AssertionError("unexpected data call: "+method.getName());
});
var data=new KnowledgeData(mapper,support,null);
var assetConfig=new AtomicReference<Map<String,Object>>(resourceConfig());
var assets=new AssetData(null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null){
 @Override public RecordDocument getResource(String id){return record("RESOURCE",id,Map.of("type","KNOWLEDGE","publishedVersion",1,"config",assetConfig.get()));}
 @Override public Optional<RecordDocument> findResource(String id){return Optional.of(record("RESOURCE",id,Map.of("publishedVersion",1)));}
};
var services=new ArrayList<KnowledgeService>();
KnowledgeService service(String endpoint)throws Exception{
 var properties=new MutablePropertySources();properties.addFirst(new MapPropertySource("fixture",Map.of("platform.knowledge.qdrant-url",endpoint)));
 var resolver=new PropertySourcesPropertyResolver(properties);
 var constructor=KnowledgeService.class.getConstructors()[0];var arguments=new Object[constructor.getParameterCount()];int integers=0;
 for(int i=0;i<arguments.length;i++){
  Class<?> type=constructor.getParameterTypes()[i];
  if(type==int.class)arguments[i]=integers++==0?1:4;
  else if(type==String.class){var annotation=constructor.getParameters()[i].getAnnotation(Value.class);arguments[i]=annotation==null?endpoint:resolver.resolveRequiredPlaceholders(annotation.value());}
  else if(type==AccessService.class)arguments[i]=access;
  else if(type==AssetData.class)arguments[i]=assets;
  else if(type==KnowledgeData.class)arguments[i]=data;
  else if(type==ModelService.class)arguments[i]=models;
  else if(type==QdrantGateway.class)arguments[i]=vectors;
  else if(type==PersistenceSupport.class)arguments[i]=support;
 }
 var value=(KnowledgeService)constructor.newInstance(arguments);services.add(value);return value;
}
ExecutionScope scope(Map<String,Object> config){return new ExecutionScope(actor,"fixture-run","kb",Map.of("kb",Map.of("type","KNOWLEDGE","config",config),"model",Map.of("publishedVersion",1)));}
Map<String,Object> effective(KnowledgeService service,Map<String,Object> config)throws Exception{return map(invoke(service,"config",new Class<?>[]{ExecutionScope.class,String.class},scope(config),"kb"));}
void initialized(DomainRow row){row.statusCd="VALID";row.version=1;row.createdAt=java.sql.Timestamp.from(java.time.Instant.now());row.updatedAt=row.createdAt;}
void indexed(String endpoint){
 var generation=new KnowledgeRows.GenerationRow();initialized(generation);generation.id=data.generationId("doc","generation");generation.documentId="doc";generation.originalGenerationId="generation";generation.sourceVersion=1L;generation.collectionName="newplatform_k_fixture_doc_generation";generation.embeddingModelId="model";generation.embeddingModelVersion=1L;generation.chunkCount=1;generation.chunkSize=1000;generation.chunkOverlap=150;generation.parserOptionsJson="{\"ocrModelId\":\"\"}";generation.vectorEndpoint=endpoint;generation.vectorCredentialRef="DB:fixture-qdrant";generationRow.set(generation);
 var document=new KnowledgeRows.DocumentRow();initialized(document);document.id="doc";document.knowledgeResourceId="kb";document.ownerPrincipalId="fixture-owner";document.name="合成文档";document.sourceVersion=1L;document.activeGenerationId=generation.id;document.currentIndexActive=true;document.documentIndexSettingsPresent=true;documentRow.set(document);
 var chunk=new KnowledgeRows.ChunkRow();initialized(chunk);chunk.id="chunk";chunk.knowledgeResourceId="kb";chunk.ownerPrincipalId="fixture-owner";chunk.documentId="doc";chunk.documentVersion=1L;chunk.generationId=generation.id;chunk.fileId="fixture-file";chunk.content="合成知识正文";chunkRows.set(List.of(chunk));
}
void apiError(String code,Check action)throws Exception{try{action.run();throw new AssertionError("expected "+code);}catch(ApiException error){require(error.code().equals(code),"unexpected code: "+error.code());}}
var configured=service(centralUrl);
verify("configuration-file-default-and-environment-override-resolve",()->{
 String source=Files.readString(Path.of(System.getProperty("knowledge.root"),"server/src/main/resources/application.yml"));
 var match=Pattern.compile("(?m)^  knowledge:\\s*\\n(?:    #.*\\n)*    qdrant-url: (.+)$").matcher(source);
 require(match.find(),"knowledge server configuration missing");
 var values=new LinkedHashMap<String,Object>();values.put("platform.knowledge.qdrant-url",match.group(1).strip());values.put("platform.memory.qdrant-url",centralUrl);
 var properties=new MutablePropertySources();properties.addFirst(new MapPropertySource("fixture",values));var resolver=new PropertySourcesPropertyResolver(properties);
 require(centralUrl.equals(resolver.resolveRequiredPlaceholders("${platform.knowledge.qdrant-url}")),"default server not reused");
 values.put("NEWPLATFORM_KNOWLEDGE_QDRANT_URL",legacyUrl);require(legacyUrl.equals(resolver.resolveRequiredPlaceholders("${platform.knowledge.qdrant-url}")),"environment override ignored");
 values.put("NEWPLATFORM_KNOWLEDGE_QDRANT_URL","");require("".equals(resolver.resolveRequiredPlaceholders("${platform.knowledge.qdrant-url}")),"explicit blank replaced by default");
});
verify("server-address-used-when-resource-omits-url",()->{var config=resourceConfig();require(centralUrl.equals(effective(configured,config).get("qdrantUrl")),"missing centralized address");require(!config.containsKey("qdrantUrl"),"resource mutated");});
verify("legacy-resource-url-cannot-override-server",()->{var config=resourceConfig();config.put("qdrantUrl",legacyUrl);var before=new LinkedHashMap<>(config);require(centralUrl.equals(effective(configured,config).get("qdrantUrl")),"resource address won");require(config.equals(before),"published configuration mutated");});
verify("blank-server-address-does-not-fall-back-to-resource",()->{var config=resourceConfig();config.put("qdrantUrl",legacyUrl);require("".equals(effective(service(""),config).get("qdrantUrl")),"legacy address used as fallback");});
verify("real-search-without-resource-url-reaches-central-service",()->{indexed(centralUrl);requests.clear();var result=configured.search(scope(resourceConfig()),"kb","知识",3);require("VECTOR".equals(result.get("mode")),"vector search skipped");require(((List<?>)result.get("items")).size()==1,"actual chunk missing");require(requests.size()==1&&"central".equals(requests.getFirst().get("target")),"wrong search endpoint");require("SYNTHETIC_QDRANT_KEY".equals(requests.getFirst().get("credential")),"existing credential reference lost");});
verify("real-search-ignores-legacy-resource-url",()->{indexed(centralUrl);var config=resourceConfig();config.put("qdrantUrl",legacyUrl);requests.clear();configured.search(scope(config),"kb","知识",3);require(requests.size()==1&&"central".equals(requests.getFirst().get("target")),"legacy service contacted");});
verify("endpoint-change-requires-rebuild-before-old-search",()->{indexed(legacyUrl);var config=resourceConfig();config.put("qdrantUrl",legacyUrl);requests.clear();apiError("INDEX_REBUILD_REQUIRED",()->configured.search(scope(config),"kb","知识",3));require(requests.isEmpty(),"old index queried after server address change");});
verify("trailing-slash-does-not-force-rebuild",()->{indexed(centralUrl+"/");requests.clear();configured.search(scope(resourceConfig()),"kb","知识",3);require(requests.size()==1&&"central".equals(requests.getFirst().get("target")),"normalized current server not used");});
verify("statistics-use-server-address-without-resource-url",()->{indexed(centralUrl);assetConfig.set(resourceConfig());var stats=configured.statistics(actor,"kb");require(Boolean.FALSE.equals(stats.get("rebuildRequired")),"current server index misclassified");});
verify("statistics-detect-server-address-change",()->{indexed(legacyUrl);var config=resourceConfig();config.put("qdrantUrl",legacyUrl);assetConfig.set(config);require(Boolean.TRUE.equals(configured.statistics(actor,"kb").get("rebuildRequired")),"server drift hidden by resource URL");});
verify("statistics-ignore-equivalent-trailing-slash",()->{indexed(centralUrl+"/");assetConfig.set(resourceConfig());require(Boolean.FALSE.equals(configured.statistics(actor,"kb").get("rebuildRequired")),"equivalent endpoint misclassified");});
verify("real-search-accepts-equivalent-scheme-case",()->{indexed(centralUrl.replace("http:","HTTP:"));requests.clear();configured.search(scope(resourceConfig()),"kb","知识",3);require(requests.size()==1&&"central".equals(requests.getFirst().get("target")),"equivalent scheme blocked current service");});
verify("statistics-ignore-equivalent-host-case",()->{indexed("http://QDRANT.example:6333");assetConfig.set(resourceConfig());require(Boolean.FALSE.equals(service("http://qdrant.example:6333").statistics(actor,"kb").get("rebuildRequired")),"host case requires rebuild");});
verify("statistics-ignore-equivalent-default-ports",()->{assetConfig.set(resourceConfig());for(String scheme:List.of("http","https")){indexed(scheme+"://qdrant.example:"+(scheme.equals("http")?80:443)+"/");require(Boolean.FALSE.equals(service(scheme+"://qdrant.example").statistics(actor,"kb").get("rebuildRequired")),scheme+" default port requires rebuild");}});
verify("statistics-preserve-distinct-endpoint-components",()->{assetConfig.set(resourceConfig());for(var endpoints:List.of(List.of("http://qdrant.example:6333","http://qdrant.example:6334"),List.of("http://qdrant.example/proxy-a","http://qdrant.example/proxy-b"),List.of("http://qdrant.example/Proxy","http://qdrant.example/proxy"),List.of("http://qdrant.example/a%2Fb","http://qdrant.example/a/b"),List.of("http://qdrant.example?tenant=a","http://qdrant.example?tenant=b"))){indexed(endpoints.get(0));require(Boolean.TRUE.equals(service(endpoints.get(1)).statistics(actor,"kb").get("rebuildRequired")),"distinct endpoint accepted: "+endpoints);}});
verify("missing-server-dependency-remains-explicit",()->{indexed(centralUrl);requests.clear();apiError("DEPENDENCY_NOT_CONFIGURED",()->service("").search(scope(resourceConfig()),"kb","知识",3));require(requests.isEmpty(),"unconfigured server contacted");});
verify("permission-denial-remains-before-network",()->{requests.clear();access.denied=true;try{apiError("PERMISSION_DENIED",()->configured.search(scope(resourceConfig()),"kb","知识",3));require(requests.isEmpty(),"denied request contacted vector service");}finally{access.denied=false;}});
verify("cleanup-keeps-frozen-endpoint-and-collection",()->{requests.clear();String collection="newplatform_k_fixture_old_generation";invoke(configured,"deleteIndexes",new Class<?>[]{Map.class},Map.of("indexes",List.of(Map.of("collection",collection,"config",Map.of("qdrantUrl",legacyUrl)))));require(requests.size()==1&&"legacy".equals(requests.getFirst().get("target"))&&"DELETE".equals(requests.getFirst().get("method")),"cleanup redirected to current server");require(cleaned.contains(collection+"@"+legacyUrl),"generation cleanup metadata lost");});
System.out.println("KNOWLEDGE_CONFIG_RESULT: passed="+passed.get()+", failed="+failed.get());
for(var service:services)service.close();
central.stop(0);legacy.stop(0);
/exit
