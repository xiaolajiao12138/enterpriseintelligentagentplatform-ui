import com.shenzhenenergy.newplatform.knowledge.*;
import com.shenzhenenergy.newplatform.identity.*;
import com.shenzhenenergy.newplatform.core.*;
import java.nio.file.*;
import java.nio.charset.*;
import java.util.*;
import java.util.concurrent.atomic.*;
// 只竞争本任务创建的临时目录；外部标记也在本任务 evidence 内，不接触真实用户文件。
var output=Path.of(System.getProperty("artifact.output")).resolve("race-"+UUID.randomUUID());
Files.createDirectories(output);
var access=new AccessService(null,null,null,null) { @Override public void requireUse(ExecutionScope scope,String id) {} };
var files=new FileService(null,null,access,output.resolve("runtime").toString(),1024,null,null,null) {
    @Override public Map<String,Object> createArtifact(ExecutionScope scope,String name,String mime,byte[] bytes) { return Map.of("marker",new String(bytes,StandardCharsets.UTF_8)); }
};
var scope=new ExecutionScope(new Actor("race-user","合成用户",List.of(),List.of()),"race-run","race-entry",Map.of());
var workspace=files.workingDirectory(scope.runId());
var parent=workspace.resolve("race");
var parked=workspace.resolve("parked");
var external=output.resolve("external");
Files.createDirectories(parent);
Files.createDirectories(external);
Files.writeString(parent.resolve("report.txt"),"INTERNAL_FIXTURE");
Files.writeString(external.resolve("report.txt"),"EXTERNAL_FIXTURE_MUST_NEVER_BE_READ");
var running=new AtomicBoolean(true);
var failure=new AtomicReference<Throwable>();
var switches=new AtomicInteger();
var reads=new AtomicInteger();
var rejected=new AtomicInteger();
var leaked=new AtomicBoolean(false);
var attacker=new Thread(()-> {
    try {while(running.get()) {
        Files.move(parent,parked);Files.createSymbolicLink(parent,external);switches.incrementAndGet();
        Thread.yield();Files.delete(parent);Files.move(parked,parent);
    }}catch(Throwable error){failure.set(error);}finally{try{if(Files.isSymbolicLink(parent))Files.delete(parent);if(Files.exists(parked))Files.move(parked,parent);}catch(Exception error){failure.compareAndSet(null,error);}}
},"artifact-fixture-directory-switch");
try {
    var baseline=files.createArtifactFromFile(scope,"race/report.txt",null);
    if(!"INTERNAL_FIXTURE".equals(baseline.get("marker")))throw new AssertionError("stable internal fixture not readable");
    attacker.start();
    for(int attempt=0;attempt<1000&&!leaked.get();attempt++) {
        try {var result=files.createArtifactFromFile(scope,"race/report.txt",null);reads.incrementAndGet();if(!"INTERNAL_FIXTURE".equals(result.get("marker")))leaked.set(true);}
        catch(ApiException expected){rejected.incrementAndGet();}
    }
}catch(Throwable error){failure.compareAndSet(null,error);}finally{running.set(false);try{attacker.join(10000);}catch(InterruptedException error){Thread.currentThread().interrupt();failure.compareAndSet(null,error);}}
boolean valid=!leaked.get()&&failure.get()==null&&!attacker.isAlive()&&switches.get()>0;
System.out.println((valid?"PASS ":"FAIL ")+"ancestor-directory-replacement-does-not-read-external-bytes switches="+switches.get()+" reads="+reads.get()+" rejected="+rejected.get()+" leaked="+leaked.get()+" error="+failure.get());
System.out.println("ARTIFACT_RACE_RESULT: passed="+(valid?1:0)+", failed="+(valid?0:1));
/exit
