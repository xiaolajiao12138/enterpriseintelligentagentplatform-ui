#!/usr/bin/env python3
"""隔离编译当前CapabilityService并调用生产校验方法，不运行Maven、不修改服务构建产物。"""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import uuid
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[3]
output = ROOT / 'evidence/gaps' / ('resources-loader-production-' + uuid.uuid4().hex[:8])
output.mkdir()
classes = output / 'classes'
classes.mkdir()
production = ROOT / 'server/src/main/java/com/shenzhenenergy/newplatform/capabilities/CapabilityService.java'
source_hash = hashlib.sha256(production.read_bytes()).hexdigest()
# 使用当前运行JAR记录的精确依赖版本和已有应用类，仅把本次生产类编译到独立证据目录。
cached = {}
for jar in (ROOT / '.cache/m2').rglob('*.jar'):
    cached.setdefault(jar.name, jar)
with ZipFile(ROOT / 'runtime/app/newplatform-server-1.0.0.jar') as artifact:
    names = [name.rsplit('/', 1)[1] for name in artifact.namelist() if name.startswith('BOOT-INF/lib/') and name.endswith('.jar')]
    dependencies = []
    for name in names:
        dependency = cached.get(name)
        if dependency is None:
            # Boot打包辅助依赖可能没有独立Maven缓存，仅提取到本轮证据目录，不改缓存或运行目录。
            dependency = output / 'lib' / name
            dependency.parent.mkdir(exist_ok=True)
            dependency.write_bytes(artifact.read('BOOT-INF/lib/' + name))
        dependencies.append(dependency)
jdk = Path('/Users/star/Library/Java/JavaVirtualMachines/graalvm-jdk-21.0.7/Contents/Home')
compile_command = [str(jdk / 'bin/javac'), '-J-Djava.io.tmpdir=' + str(output), '-proc:none', '-sourcepath', '', '-d', str(classes), '-cp', os.pathsep.join(map(str, [ROOT / 'server/target/classes', *dependencies])), str(production)]
compiled = subprocess.run(compile_command, cwd=ROOT, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=40)
(output / 'compile.log').write_text(compiled.stdout)
if compiled.returncode:
    (output / 'result.json').write_text(json.dumps({'status': 'FAILED', 'compileCommand': compile_command, 'compileExitCode': compiled.returncode, 'sourceHash': source_hash}, ensure_ascii=False, indent=2))
    print(compiled.stdout)
    raise SystemExit(1)
source = output / 'loader.jsh'
source.write_text('''import java.net.*;
import java.nio.file.*;
import java.util.*;
import com.shenzhenenergy.newplatform.capabilities.CapabilityService;
import com.shenzhenenergy.newplatform.core.ApiException;
{
  var original=Thread.currentThread().getContextClassLoader();
  int passed=0;
  var actual=Path.of(CapabilityService.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
  if(!actual.equals(Path.of(System.getProperty("resources.production.classes")).toRealPath()))throw new AssertionError("stale CapabilityService loaded");
  System.out.println("PASS current-production-class-origin");passed++;
  try(var invisible=new URLClassLoader(new URL[0],null)) {
    Thread.currentThread().setContextClassLoader(invisible);
    var local=Map.<String,Object>of("type","object","required",List.of("value"),"properties",Map.of("value",Map.of("$ref","#/$defs/text")),"$defs",Map.of("text",Map.of("type","string")));
    try{CapabilityService.validateOutputSchema(Map.of("outputSchema",local));System.out.println("PASS production-local-ref-with-invisible-tccl");passed++;}
    catch(ApiException error){System.out.println("FAIL production-local-ref-with-invisible-tccl code="+error.code());}
    var remotes=List.of(Map.<String,Object>of("$ref","https://example.test/forbidden"),Map.<String,Object>of("properties",Map.of("value",Map.of("$ref","https://example.test/forbidden"))));
    int index=0;
    for(var remote:remotes){
      boolean rejected=false;
      try{CapabilityService.validateOutputSchema(Map.of("outputSchema",remote));}
      catch(ApiException error){rejected=error.status()==422&&"VALIDATION_FAILED".equals(error.code())&&error.getMessage().contains("仅支持文档内引用");}
      if(!rejected)throw new AssertionError("remote ref accepted");
      System.out.println("PASS production-remote-ref-rejected-"+index++);passed++;
    }
    if(Thread.currentThread().getContextClassLoader()!=invisible)throw new AssertionError("production modified thread TCCL");
    System.out.println("PASS production-preserves-invisible-tccl");passed++;
  } finally {Thread.currentThread().setContextClassLoader(original);}
  if(passed!=5)throw new AssertionError("production verification incomplete");
  System.out.println("RESOURCES_PRODUCTION_SCHEMA_PASS 5");
}
/exit
''')
command = [str(jdk / 'bin/jshell'), '-J-Djava.io.tmpdir=' + str(output), '-R-Djava.io.tmpdir=' + str(output), '-J-Djava.util.prefs.userRoot=' + str(output / 'prefs'), '-R-Djava.util.prefs.userRoot=' + str(output / 'prefs'), '-R-Dresources.production.classes=' + str(classes), '--class-path', os.pathsep.join(map(str, [classes, ROOT / 'server/target/classes', *dependencies])), '--feedback', 'concise', str(source)]
result = subprocess.run(command, cwd=ROOT, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=40)
(output / 'command.log').write_text(result.stdout)
passed = result.returncode == 0 and 'RESOURCES_PRODUCTION_SCHEMA_PASS 5' in result.stdout and '\nFAIL ' not in result.stdout and 'Error:' not in result.stdout and hashlib.sha256(production.read_bytes()).hexdigest() == source_hash
(output / 'result.json').write_text(json.dumps({'status': 'PASS' if passed else 'FAILED', 'compileCommand': compile_command, 'compileExitCode': compiled.returncode, 'command': command, 'cwd': str(ROOT), 'exitCode': result.returncode, 'sourceHash': source_hash, 'scope': 'Current production CapabilityService.validateOutputSchema with invisible TCCL; isolated javac output only; service/JAR not changed'}, ensure_ascii=False, indent=2))
print('RESOURCES_PRODUCTION_EVIDENCE', output.relative_to(ROOT))
print(result.stdout)
if not passed:
    raise SystemExit(1)
