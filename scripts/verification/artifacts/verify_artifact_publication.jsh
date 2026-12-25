import com.shenzhenenergy.newplatform.runtime.*;
import com.shenzhenenergy.newplatform.capabilities.*;
import com.shenzhenenergy.newplatform.knowledge.*;
import com.shenzhenenergy.newplatform.identity.*;
import java.util.*;
import java.util.function.*;
import java.util.concurrent.atomic.*;
import java.nio.file.*;
import java.nio.charset.*;
import java.security.*;
import java.time.*;
import java.lang.reflect.*;
import java.io.*;
import java.util.concurrent.*;
import com.fasterxml.jackson.databind.*;
import com.shenzhenenergy.newplatform.core.*;
import com.shenzhenenergy.newplatform.persistence.files.*;
import com.shenzhenenergy.newplatform.persistence.shared.*;
import com.shenzhenenergy.newplatform.persistence.storage.*;
import com.shenzhenenergy.newplatform.persistence.assets.*;
import com.shenzhenenergy.newplatform.persistence.runtime.*;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.*;
import com.shenzhenenergy.newplatform.knowledge.storage.*;
import io.agentscope.core.tool.*;
import io.agentscope.core.message.*;
import org.springframework.transaction.*;
import org.springframework.transaction.support.*;
interface Check { void run() throws Exception; }
var passed = new AtomicInteger();
var failed = new AtomicInteger();
void verify(String name, Check action) { try { action.run(); passed.incrementAndGet(); System.out.println("PASS " + name); } catch(Throwable error) { failed.incrementAndGet(); System.out.println("FAIL " + name + " " + error.getClass().getSimpleName() + ": " + error.getMessage()); } }
void require(boolean condition, String reason) { if(!condition) throw new AssertionError(reason); }
void api(Class<?> type, String name, Class<?>... parameters) { try { type.getMethod(name, parameters); } catch(Exception error) { throw new AssertionError("missing " + type.getSimpleName() + "." + name + Arrays.toString(parameters)); } }
verify("file-publication-api", () -> api(FileService.class, "createArtifactFromFile", ExecutionScope.class, String.class, String.class));
verify("script-artifact-events-api", () -> api(ScriptService.class, "execute", ExecutionScope.class, String.class, Map.class, Map.class, BiConsumer.class));
verify("capability-artifact-events-api", () -> api(CapabilityService.class, "invoke", ExecutionScope.class, String.class, Map.class, BiConsumer.class));
verify("agent-capability-events-api", () -> api(CapabilityService.class, "tools", ExecutionScope.class, BiConsumer.class));
var scope = new ExecutionScope(new Actor("artifact-user", "合成用户", List.of(), List.of()), "artifact-run", "artifact-agent", Map.of());
var artifact = new PersonalCapabilityTools(null, null, null).tools(scope, (type, payload) -> {}).stream().filter(tool -> tool.getName().equals("create_artifact")).findFirst().orElseThrow();
verify("tool-declares-filePath", () -> require(((Map<?,?>)artifact.getParameters().get("properties")).containsKey("filePath"), "filePath absent from schema"));
verify("tool-file-mode-schema-allows-omitted-name-content", () -> RuntimeSchema.validate(Map.of("filePath", "reports/report.pdf"), artifact.getParameters(), "input"));
// 数据库和权限是显式合成边界；真实 FileData/ContentData/存储、格式检查和工具动作仍直接执行。
var output = Path.of(System.getProperty("artifact.output")).toAbsolutePath();
var fixtureRoot = output.resolve("fixtures-"+UUID.randomUUID());
var json = new ObjectMapper();
String hash(byte[] bytes) { try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); } catch(Exception error) { throw new RuntimeException(error); } }
<T> T proxy(Class<T> type, InvocationHandler handler) { return type.cast(java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler)); }
Object call(Method method, Object target, Object... args) { try { return method.invoke(target,args); } catch(InvocationTargetException error) { if(error.getCause() instanceof RuntimeException runtime) throw runtime; if(error.getCause() instanceof Error fatal) throw fatal; throw new RuntimeException(error.getCause()); } catch(Exception error) { throw new RuntimeException(error); } }
Method method(Class<?> type,String name,Class<?>... parameters) { try { return type.getMethod(name,parameters); } catch(Exception error) { throw new AssertionError("missing "+type.getSimpleName()+"."+name); } }
@SuppressWarnings("unchecked") Map<String,Object> map(Object value) { return (Map<String,Object>)value; }
void reject(Check action) throws Exception { try { action.run(); throw new AssertionError("invalid input accepted"); } catch(ApiException expected) { require(expected.status()>=400,"not a failure response"); } }
var transaction = proxy(PlatformTransactionManager.class, (p,m,a) -> m.getName().equals("getTransaction") ? new SimpleTransactionStatus() : null);
var transactionMapper = proxy(TransactionMapper.class,(p,m,a) -> null);
var support = new PersistenceSupport(json,transactionMapper,new TransactionTemplate(transaction));
var fileRows = new ConcurrentHashMap<String,FileRow>();
var jobRows = new ConcurrentHashMap<String,FileWriteJobRow>();
var contentRows = new ConcurrentHashMap<String,ContentRow>();
var failStorage = new AtomicBoolean(false);
var failMetadata = new AtomicBoolean(false);
var fileMapper = proxy(FileMapper.class,(p,m,a) -> switch(m.getName()) {
    case "findFile" -> fileRows.get(a[0]); case "findFileWriteJob" -> jobRows.get(a[0]);
    case "insertFile","updateFile" -> { if(failMetadata.get())throw new ApiException(503,"FIXTURE_METADATA_FAILED","合成元数据保存失败");var row=(FileRow)a[0];fileRows.put(row.id,row);yield 1; }
    case "insertFileWriteJob","updateFileWriteJob" -> { var row=(FileWriteJobRow)a[0];jobRows.put(row.id,row);yield 1; }
    case "hasRun" -> true; case "findPersonalEntry" -> null;
    default -> throw new UnsupportedOperationException("unexpected FileMapper call: "+m.getName());
});
var contentMapper = proxy(ContentMapper.class,(p,m,a) -> switch(m.getName()) {
    case "findContent" -> contentRows.get(a[0]+":"+a[1]);
    case "insertContent" -> {var row=(ContentRow)a[0];if(failStorage.get()&&"file".equals(row.category))throw new ApiException(503,"FIXTURE_STORAGE_FAILED","合成正文保存失败");contentRows.put(row.category+":"+row.contentKey,row);yield 1;}
    default -> throw new UnsupportedOperationException("unexpected ContentMapper call: "+m.getName());
});
var data = new FileData(fileMapper,support);
var content = new ContentData(contentMapper,support);
class FixtureAccess extends AccessService {
    boolean deny=false;
    FixtureAccess() { super(null,null,null,null); }
    @Override public ExecutionScope currentScope(ExecutionScope supplied) { return new ExecutionScope(new Actor("trusted-artifact-user","可信合成用户",List.of(),List.of()),supplied.runId(),supplied.entryResourceId(),supplied.resources()); }
    @Override public void requireUse(ExecutionScope current,String id) { if(deny||(!current.entryResourceId().equals(id)&&!current.resources().containsKey(id)))throw new ApiException(403,"PERMISSION_DENIED","合成权限拒绝"); }
}
var access = new FixtureAccess();
var catalog = new PersonalFileCatalog(data,support,access,null,null,null) { @Override public List<String> references(KnowledgeTypes.FileEntry file) { return List.of("ARTIFACT"); } };
var storage = new FileStorageService(content,null,fixtureRoot.resolve("runtime").toString(),"database","","","","",true,"","");
var files = new FileService(data,support,access,fixtureRoot.resolve("runtime").toString(),64L*1024*1024,storage,catalog,null);
var current = new ExecutionScope(new Actor("untrusted-old-user","过期身份",List.of(),List.of()),"artifact-run","artifact-agent",Map.of());
var events = new CopyOnWriteArrayList<Map<String,Object>>();
BiConsumer<String,Map<String,Object>> sink = (type,payload) -> { if(type.equals("artifact.ready")){var file=map(payload.get("file"));require(data.findFile(file.get("id").toString()).isPresent(),"event emitted before metadata saved");require("SUCCEEDED".equals(data.getFileWriteJob(file.get("id").toString()).data().get("status")),"event emitted before durable success");}events.add(Map.of("runId",current.runId(),"sequence",events.size()+1L,"type",type,"payload",payload)); };
AgentTool artifactTool(FileService service) { return new PersonalCapabilityTools(access,null,service).tools(current,sink).stream().filter(tool->tool.getName().equals("create_artifact")).findFirst().orElseThrow(); }
Map<String,Object> tool(AgentTool target,Map<String,Object> input) throws Exception {var result=target.callAsync(ToolCallParam.builder().input(input).build()).block(Duration.ofSeconds(10));require(result!=null&&result.getState()==ToolResultState.SUCCESS,"tool did not return SUCCESS");return json.readValue(((TextBlock)result.getOutput().get(0)).getText(),Map.class); }
var create = artifactTool(files);
Map<String,Object> publish(FileService service,String path,String name) { return map(call(method(FileService.class,"createArtifactFromFile",ExecutionScope.class,String.class,String.class),service,access.currentScope(current),path,name)); }
byte[] bytes(Map<String,Object> file) { return content.require("file",file.get("id").toString()); }
void sameBytes(Map<String,Object> file,byte[] expected) {require(Arrays.equals(expected,bytes(file)),"persisted bytes changed");require(hash(expected).equals(file.get("sha256")),"SHA-256 mismatch");require(((Number)file.get("size")).longValue()==expected.length,"size mismatch");}
var workspace = files.workingDirectory(current.runId());
var fixtures = fixtureRoot.resolve("documents");
Files.createDirectories(fixtures);
byte[] pdf;
try(var document=new org.apache.pdfbox.pdmodel.PDDocument();var buffer=new ByteArrayOutputStream()) {document.addPage(new org.apache.pdfbox.pdmodel.PDPage());document.save(buffer);pdf=buffer.toByteArray();}
byte[] docx;
try(var document=new org.apache.poi.xwpf.usermodel.XWPFDocument();var buffer=new ByteArrayOutputStream()) {document.createParagraph().createRun().setText("Artifact publication verification");document.write(buffer);docx=buffer.toByteArray();}
byte[] xlsx;
try(var document=new org.apache.poi.xssf.usermodel.XSSFWorkbook();var buffer=new ByteArrayOutputStream()) {document.createSheet("Report").createRow(0).createCell(0).setCellValue("Artifact publication verification");document.write(buffer);xlsx=buffer.toByteArray();}
byte[] pptx;
try(var document=new org.apache.poi.xslf.usermodel.XMLSlideShow();var buffer=new ByteArrayOutputStream()) {document.createSlide().createTextBox().setText("Artifact publication verification");document.write(buffer);pptx=buffer.toByteArray();}
Files.createDirectories(workspace.resolve("reports"));
for(var entry:Map.of("pdf",pdf,"docx",docx,"xlsx",xlsx,"pptx",pptx).entrySet()) {Files.write(workspace.resolve("reports/report."+entry.getKey()),entry.getValue());Files.write(fixtures.resolve("report."+entry.getKey()),entry.getValue());}
verify("text-modes-remain-compatible", () -> {
    for(var format:Map.of("txt","text/plain","markdown","text/markdown","html","text/html","csv","text/csv","json","application/json").entrySet()) {events.clear();String body=format.getKey().equals("json")?"{\"ok\":true}":"真实文本成果";var file=map(tool(create,Map.of("name","../../report.pdf","content",body,"format",format.getKey())).get("file"));sameBytes(file,body.getBytes(StandardCharsets.UTF_8));require(format.getValue().equals(file.get("mimeType")),"text MIME changed");require(file.get("name").equals("report."+(format.getKey().equals("markdown")?"md":format.getKey())),"text suffix changed");require(events.size()==1,"expected one saved artifact event");}
});
verify("text-inferred-markdown-and-default-txt", () -> {require("readme.md".equals(map(tool(create,Map.of("name","readme.md","content","# 文本")).get("file")).get("name")),"markdown inference changed");require("report.txt".equals(map(tool(create,Map.of("name","report","content","text")).get("file")).get("name")),"txt default changed");});
verify("file-mode-real-pdf-and-office-bytes-mime", () -> {
    var types=Map.of("pdf","application/pdf","docx","application/vnd.openxmlformats-officedocument.wordprocessingml.document","xlsx","application/vnd.openxmlformats-officedocument.spreadsheetml.sheet","pptx","application/vnd.openxmlformats-officedocument.presentationml.presentation");
    for(var type:types.entrySet()) {events.clear();var file=map(tool(create,Map.of("filePath","reports/report."+type.getKey())).get("file"));sameBytes(file,Files.readAllBytes(fixtures.resolve("report."+type.getKey())));require(type.getValue().equals(file.get("mimeType")),"binary MIME wrong: "+file.get("mimeType"));require(file.get("name").equals("report."+type.getKey()),"source filename lost");require(events.size()==1&&json.readValue(json.writeValueAsString(map(events.get(0).get("payload")).get("file")),Map.class).equals(file),"event payload differs from returned saved file");}
});
verify("file-mode-name-preserves-source-extension", () -> {for(String extension:List.of("pdf","docx","xlsx","pptx")){var file=map(tool(create,Map.of("filePath","reports/report."+extension,"name","../../改名.json")).get("file"));require(file.get("name").equals("改名."+extension),"source extension changed");}});
verify("file-mode-owner-run-are-server-scope", () -> {var file=map(tool(create,Map.of("filePath","reports/report.pdf")).get("file"));var row=fileRows.get(file.get("id"));require("trusted-artifact-user".equals(row.ownerPrincipalId),"tool did not use refreshed identity");require(current.runId().equals(row.runId),"run not from scope");require(file.get("downloadUrl").equals("/api/files/"+file.get("id")+"/download"),"download URL not program-owned");});
verify("content-filePath-mutually-exclusive", () -> {events.clear();reject(()->tool(create,Map.of("name","fake.pdf","content","fake","filePath","reports/report.pdf")));require(events.isEmpty(),"ambiguous mode emitted event");});
verify("file-mode-rejects-format", () -> {events.clear();reject(()->tool(create,Map.of("filePath","reports/report.pdf","format","txt")));require(events.isEmpty(),"binary format override emitted event");});
verify("missing-mode-and-text-name-rejected", () -> {events.clear();reject(()->tool(create,Map.of("name","empty")));reject(()->tool(create,Map.of("content","text")));require(events.isEmpty(),"invalid request emitted event");});
verify("identity-run-storage-fields-rejected", () -> {for(String field:List.of("ownerId","userId","runId","mimeType","storage")){events.clear();var input=new LinkedHashMap<String,Object>(Map.of("filePath","reports/report.pdf"));input.put(field,"forged");reject(()->tool(create,input));require(events.isEmpty(),"identity override emitted event");}});
verify("invalid-json-and-fake-binary-text-format-rejected", () -> {events.clear();reject(()->tool(create,Map.of("name","a.json","content","not json","format","json")));reject(()->tool(create,Map.of("name","a.pdf","content","fake PDF","format","pdf")));require(events.isEmpty(),"invalid text emitted event");});
verify("absolute-traversal-other-run-and-missing-paths-rejected", () -> {Files.write(files.workingDirectory("other-artifact-run").resolve("secret.pdf"),pdf);Files.createDirectories(workspace.resolve("empty-dir"));for(String path:List.of(workspace.resolve("reports/report.pdf").toString(),"../other-artifact-run/secret.pdf","reports/../../other-artifact-run/secret.pdf","reports/missing.pdf","empty-dir","","reports/report.pdf\u0000")){int before=fileRows.size();reject(()->publish(files,path,null));require(fileRows.size()==before,"invalid path persisted data: "+path);}});
verify("leaf-and-ancestor-symlinks-rejected", () -> {Files.createSymbolicLink(workspace.resolve("linked.pdf"),workspace.resolve("reports/report.pdf"));Files.createSymbolicLink(workspace.resolve("linked-dir"),workspace.resolve("reports"));for(String path:List.of("linked.pdf","linked-dir/report.pdf")){reject(()->publish(files,path,null));}});
verify("workspace-run-symlink-rejected", () -> {Path root=fixtureRoot.resolve("linked-runtime");Files.createDirectories(root.resolve("workspaces"));Files.createSymbolicLink(root.resolve("workspaces").resolve(current.runId()),workspace);var linked=new FileService(data,support,access,root.toString(),64L*1024*1024,storage,catalog,null);reject(()->publish(linked,"reports/report.pdf",null));});
verify("platform-maxBytes-bound-applies-before-storage", () -> {var tiny=new FileService(data,support,access,fixtureRoot.resolve("runtime").toString(),pdf.length-1,storage,catalog,null);int before=jobRows.size();reject(()->publish(tiny,"reports/report.pdf",null));require(jobRows.size()==before,"platform overflow reached storage");});
verify("32MiB-file-bound-applies-before-storage", () -> {Path huge=workspace.resolve("huge.pdf");try(var file=new RandomAccessFile(huge.toFile(),"rw")){file.setLength(32L*1024*1024+1);}int before=jobRows.size();reject(()->publish(files,"huge.pdf",null));require(jobRows.size()==before,"32MiB overflow reached storage");});
verify("existing-format-validation-rejects-corrupt-pdf-office", () -> {for(String extension:List.of("pdf","docx","xlsx","pptx")){Files.writeString(workspace.resolve("bad."+extension),"fake binary");events.clear();reject(()->tool(create,Map.of("filePath","bad."+extension)));require(events.isEmpty(),"corrupt document emitted event");}});
verify("storage-failure-emits-no-ready", () -> {events.clear();failStorage.set(true);try{reject(()->tool(create,Map.of("filePath","reports/report.pdf")));require(events.isEmpty(),"storage failure emitted event");require(jobRows.values().stream().anyMatch(row->"FAILED".equals(row.jobStatus)),"failed write not recorded");}finally{failStorage.set(false);}});
verify("metadata-failure-emits-no-ready", () -> {events.clear();failMetadata.set(true);try{reject(()->tool(create,Map.of("filePath","reports/report.pdf")));require(events.isEmpty(),"metadata failure emitted event");}finally{failMetadata.set(false);}});
verify("use-permission-denial-emits-no-ready", () -> {events.clear();access.deny=true;try{reject(()->tool(create,Map.of("filePath","reports/report.pdf")));require(events.isEmpty(),"permission denial emitted event");}finally{access.deny=false;}});
// 固定脚本来自合成 ContentMapper 记录，版本/Schema/哈希由真实服务解析；实际执行 /usr/bin/python3。
var scriptRows = new ConcurrentHashMap<String,AssetRows.ScriptPackage>();
var scriptMapper = proxy(ScriptPackageMapper.class,(p,m,a) -> {if(m.getName().equals("find"))return scriptRows.get(a[0]);throw new UnsupportedOperationException("unexpected ScriptPackageMapper call: "+m.getName());});
var argumentMapper = proxy(ScriptArgumentMapper.class,(p,m,a) -> {if(m.getName().equals("list"))return List.of();throw new UnsupportedOperationException("unexpected ScriptArgumentMapper call: "+m.getName());});
var assetConstructor = AssetData.class.getConstructors()[0];
var assetArguments = new Object[assetConstructor.getParameterCount()];
for(int index=0;index<assetArguments.length;index++) {Class<?> type=assetConstructor.getParameterTypes()[index];if(type==PersistenceSupport.class)assetArguments[index]=support;else if(type==ScriptPackageMapper.class)assetArguments[index]=scriptMapper;else if(type==ScriptArgumentMapper.class)assetArguments[index]=argumentMapper;}
var assets = (AssetData)assetConstructor.newInstance(assetArguments);
var scriptSource = String.join("\n", "import json,pathlib,sys,os", "args=json.loads(sys.argv[1]); mode=args.get('mode','good')", "fixtures=pathlib.Path("+json.writeValueAsString(fixtures.toString())+")", "if mode=='exit': sys.exit(7)", "pathlib.Path('report.pdf').write_bytes((fixtures/'report.pdf').read_bytes())", "pathlib.Path('report.docx').write_bytes((fixtures/'report.docx').read_bytes())", "items=[{'path':'report.pdf'},{'path':'report.docx'}]", "if mode=='invalid': pathlib.Path('bad.pdf').write_text('fake binary'); items=[{'path':'bad.pdf'}]", "if mode=='missing': items=[{'path':'missing.pdf'}]", "if mode=='traversal': items=[{'path':'../outside.pdf'}]", "if mode=='symlink': os.symlink('report.pdf','link.pdf'); items=[{'path':'link.pdf'}]", "if mode=='ancestor': os.symlink(str(fixtures),'linkdir'); items=[{'path':'linkdir/report.pdf'}]", "if mode=='large':", "    with open('huge.pdf','wb') as f: f.truncate(32*1024*1024+1)", "    items=[{'path':'huge.pdf'}]", "if mode=='partial': items=[{'path':'report.pdf'},{'path':'missing.pdf'}]", "print(json.dumps({'ok':True,'artifacts':items}))", "");
Files.writeString(fixtures.resolve("fixed.py"),scriptSource);
var scriptVersion = new AssetRows.ScriptPackage();
scriptVersion.id="artifact-script-v1";scriptVersion.resourceId="artifact-script";scriptVersion.relativePath="artifact-script-v1/main.py";scriptVersion.sha256=hash(scriptSource.getBytes(StandardCharsets.UTF_8));scriptVersion.interpreter="/usr/bin/python3";scriptVersion.argumentsSchema=json.writeValueAsString(Map.of("type","object","properties",Map.of("mode",Map.of("type","string")),"additionalProperties",false));scriptVersion.uploadedBy="trusted-artifact-user";
support.initialize(scriptVersion);
scriptRows.put(scriptVersion.id,scriptVersion);
content.create("script",scriptVersion.relativePath,scriptSource.getBytes(StandardCharsets.UTF_8));
var scripts = new ScriptService(assets,access,files,content,null);
var scriptConfig = Map.<String,Object>of("scriptVersionId",scriptVersion.id,"argumentsSchema",json.readValue(scriptVersion.argumentsSchema,Map.class),"timeoutSeconds",5);
var scriptResource = Map.<String,Object>of("id","artifact-script","type","SCRIPT","name","合成固定脚本","config",scriptConfig);
var toolResource = Map.<String,Object>of("id","artifact-script-tool","type","TOOL","name","合成脚本工具","config",Map.of("kind","SCRIPT","scriptId","artifact-script"));
var capabilityScope = new ExecutionScope(access.currentScope(current).actor(),current.runId(),current.entryResourceId(),Map.of("artifact-script",scriptResource,"artifact-script-tool",toolResource));
Map<String,Object> script(String mode) {return map(call(method(ScriptService.class,"execute",ExecutionScope.class,String.class,Map.class,Map.class,BiConsumer.class),scripts,capabilityScope,"artifact-script",scriptConfig,Map.of("mode",mode),sink));}
verify("script-real-python-artifacts-saved-before-events", () -> {events.clear();var result=script("good");var artifacts=(List<?>)result.get("artifacts");require(artifacts.size()==2&&events.size()==2,"script artifacts/events missing");sameBytes(map(artifacts.get(0)),pdf);sameBytes(map(artifacts.get(1)),docx);require("application/pdf".equals(map(artifacts.get(0)).get("mimeType")),"script PDF without mimeType must use detected MIME");require("application/vnd.openxmlformats-officedocument.wordprocessingml.document".equals(map(artifacts.get(1)).get("mimeType")),"script DOCX without mimeType must use detected MIME");require(scriptVersion.id.equals(result.get("scriptVersionId")),"version provenance lost");});
verify("script-old-signature-still-saves-without-events", () -> {events.clear();var result=scripts.execute(capabilityScope,"artifact-script",scriptConfig,Map.of("mode","good"));require(((List<?>)result.get("artifacts")).size()==2&&events.isEmpty(),"debug signature lost compatibility");});
verify("script-failure-invalid-output-emits-no-ready", () -> {for(String mode:List.of("exit","invalid","missing","traversal","symlink","ancestor","large")){events.clear();reject(()->script(mode));require(events.isEmpty(),"failed script mode emitted event: "+mode);}});
verify("script-storage-failure-emits-no-ready", () -> {events.clear();failStorage.set(true);try{reject(()->script("good"));require(events.isEmpty(),"script storage failure emitted event");}finally{failStorage.set(false);}});
verify("script-keeps-earlier-publication-when-later-item-fails", () -> {events.clear();reject(()->script("partial"));require(events.size()==1,"saved first item event lost or duplicated");sameBytes(map(map(events.get(0).get("payload")).get("file")),pdf);});
verify("script-failure-and-success-clean-only-local-working-dirs", () -> {try(var children=Files.list(workspace)){require(children.noneMatch(path->path.getFileName().toString().startsWith("script-")),"script working directory left behind");}require(Files.isRegularFile(workspace.resolve("reports/report.pdf")),"unrelated run fixture removed");});
var usage = new UsageService(null,null,null,null,null);
var capabilities = new CapabilityService(access,null,scripts,null,null,usage,List.of());
Map<String,Object> capability(String id) {return map(call(method(CapabilityService.class,"invoke",ExecutionScope.class,String.class,Map.class,BiConsumer.class),capabilities,capabilityScope,id,Map.of("mode","good"),sink));}
verify("capability-direct-script-events-forwarded", () -> {events.clear();var result=capability("artifact-script");require(events.size()==2&&((List<?>)result.get("artifacts")).size()==2,"direct script callback dropped");});
verify("capability-tool-script-events-forwarded", () -> {events.clear();capability("artifact-script-tool");require(events.size()==2,"TOOL->SCRIPT callback dropped");});
verify("agent-tool-call-forwards-real-script-events", () -> {events.clear();var tools=(List<AgentTool>)call(method(CapabilityService.class,"tools",ExecutionScope.class,BiConsumer.class),capabilities,capabilityScope,sink);var target=tools.stream().filter(item->item.getName().equals("cap_artifactscript")).findFirst().orElseThrow();tool(target,Map.of("mode","good"));require(events.size()==2,"AgentTool callback dropped");});
verify("capability-old-signatures-remain-compatible", () -> {events.clear();require(((List<?>)capabilities.invoke(capabilityScope,"artifact-script",Map.of("mode","good")).get("artifacts")).size()==2,"old invoke broken");require(capabilities.tools(capabilityScope).size()==2,"old tools broken");require(events.isEmpty(),"old signatures published to unexpected sink");});
verify("real-agent-assembly-supplies-publication-sink-before-model-call", () -> {
    events.clear();var received=new AtomicReference<BiConsumer<String,Map<String,Object>>>();
    var gate=new CapabilityService(access,null,scripts,null,null,usage,List.of()) {
        @Override public List<AgentTool> tools(ExecutionScope scope,BiConsumer<String,Map<String,Object>> callback) {
            received.set(callback);var tools=super.tools(scope,callback);var target=tools.stream().filter(item->item.getName().equals("cap_artifactscript")).findFirst().orElseThrow();
            try {tool(target,Map.of("mode","good"));}catch(Exception error){throw new RuntimeException(error);}
            throw new ApiException(409,"FIXTURE_STOP_BEFORE_MODEL","已验证工具装配，阻止后续模型请求");
        }
    };
    var agentResources=new LinkedHashMap<String,Map<String,Object>>(capabilityScope.resources());agentResources.put("artifact-agent",Map.of("id","artifact-agent","type","AGENT","config",Map.of("modelId","fixture-model")));agentResources.put("fixture-model",Map.of("id","fixture-model","type","MODEL","config",Map.of("baseUrl","http://fixture.invalid/v1","model","fixture-model")));
    var agentScope=new ExecutionScope(capabilityScope.actor(),current.runId(),current.entryResourceId(),agentResources);
    var secrets=new SecretService(content,"") { @Override public String resolve(String reference) { return "fixture"; } };
    var agents=new AgentExecution(access,gate,null,files,secrets,usage,null,null,null,null,new AgentModelHttpTransport(org.springframework.web.reactive.function.client.WebClient.builder()));
    try {agents.execute(agentScope,"artifact-agent","fixture-session","生成报告",List.of(),false,sink).block(Duration.ofSeconds(15));throw new AssertionError("pre-model gate was not reached");}catch(ApiException expected){require(expected.code().equals("FIXTURE_STOP_BEFORE_MODEL"),"agent stopped before testing sink: "+expected.code());}
    require(received.get()==sink&&events.size()==2,"AgentExecution did not supply original publication sink");
});
verify("workflow-tool-node-forwards-real-script-events", () -> {events.clear();var config=Map.<String,Object>of("nodes",List.of(Map.of("id","start","type","START"),Map.of("id","produce","type","TOOL","inputMap",Map.of("mode","good"),"config",Map.of("resourceId","artifact-script")),Map.of("id","end","type","END","inputMap",Map.of("input","${nodes.produce.output}"))),"edges",List.of(Map.of("source","start","target","produce"),Map.of("source","produce","target","end")));var engine=new WorkflowEngine(null,capabilities,null,access);var result=engine.execute(capabilityScope,config,"{}",new ConcurrentHashMap<>(),state->{},sink,(id,cfg)->Optional.empty()).block(Duration.ofSeconds(15));require(result!=null&&!result.waiting(),"workflow did not finish");require(events.stream().filter(event->event.get("type").equals("artifact.ready")).count()==2,"workflow artifact events dropped");});
// 从刚才真实发布的引用建立合成只读历史行，真实 RuntimeData/ChatHistoryService 做投影。
var emitted = events.stream().filter(event->event.get("type").equals("artifact.ready")).toList();
var historyMessage = new MessageRow();
historyMessage.id="artifact-assistant-message";historyMessage.ownerPrincipalId="trusted-artifact-user";historyMessage.sessionId="artifact-session";historyMessage.runId=current.runId();historyMessage.role="assistant";historyMessage.content="已生成真实成果";support.initialize(historyMessage);historyMessage.sentAt=historyMessage.createdAt;
var historyEvents = new ArrayList<EventRow>();
for(var event:emitted) {var row=new EventRow();row.runId=current.runId();row.sequence=((Number)event.get("sequence")).longValue();row.eventType="artifact.ready";row.eventData=json.writeValueAsString(event.get("payload"));historyEvents.add(row);}
var runtimeMapper = proxy(RuntimeMapper.class,(p,m,a) -> switch(m.getName()) {case "chatRuns","chatAttachments" -> List.of();case "listMessagesBySession" -> List.of(historyMessage);case "chatArtifacts" -> historyEvents;default -> throw new UnsupportedOperationException("unexpected RuntimeMapper call: "+m.getName());});
var runtime = new RuntimeData(runtimeMapper,support,assets);
var history = new ChatHistoryService(runtime,files);
verify("published-events-reusable-by-real-history-projection", () -> {var messages=history.messages(access.currentScope(current).actor(),"artifact-session");require(messages.size()==1,"history assistant missing");var artifacts=(List<?>)messages.get(0).get("artifacts");require(artifacts.size()==2,"history lost published artifacts");for(Object item:artifacts){var file=map(item);require(file.containsKey("id")&&file.containsKey("mimeType")&&file.containsKey("size"),"history file metadata missing");}Files.writeString(output.resolve("history.json"),json.writeValueAsString(messages));Files.writeString(output.resolve("events.json"),json.writeValueAsString(emitted));});
var reader = Class.forName("com.shenzhenenergy.newplatform.knowledge.RunArtifactReader").getDeclaredMethod("read",Path.class,Path.class,int.class);
reader.setAccessible(true);
verify("fixed-reader-rejects-parent-directory-link", () -> {
    Path link=workspace.resolve("reader-link");Files.createSymbolicLink(link,fixtures);
    try {reject(()->call(reader,null,workspace,Path.of("reader-link/report.pdf"),1024*1024));}
    finally {Files.deleteIfExists(link);}
});
verify("fixed-reader-rejects-nonregular-file-without-blocking", () -> {
    Path fifo=workspace.resolve("reader-fifo");var process=new ProcessBuilder("/usr/bin/mkfifo",fifo.toString()).start();
    require(process.waitFor(5,TimeUnit.SECONDS)&&process.exitValue()==0,"FIFO fixture creation failed");
    long start=System.nanoTime();
    try {reject(()->call(reader,null,workspace,Path.of("reader-fifo"),1024));require(System.nanoTime()-start<TimeUnit.SECONDS.toNanos(5),"nonregular file read blocked");}
    finally {Files.deleteIfExists(fifo);}
});
System.out.println("ARTIFACT_PUBLICATION_RESULT: passed=" + passed.get() + ", failed=" + failed.get());
/exit
