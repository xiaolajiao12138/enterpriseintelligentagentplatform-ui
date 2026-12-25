#!/usr/bin/python3
"""使用当前源码及已有打包依赖进行隔离授权回归，不连接业务数据库。"""
from pathlib import Path
import os, subprocess, zipfile, hashlib, json, re, sys
ROOT=Path(__file__).resolve().parents[3]
OUT=Path('/tmp/newplatform-authorization-checks')
JAVA=Path('/Users/star/Library/Java/JavaVirtualMachines/graalvm-jdk-21.0.7/Contents/Home/bin')
phase=sys.argv[1] if len(sys.argv)>1 else 'green'
probe=Path(__file__).with_name('database.jsh' if phase.startswith('database') else 'verify.jsh')
work=OUT/phase;work.mkdir(parents=True,exist_ok=True)
libs=OUT/'libraries';libs.mkdir(exist_ok=True)
with zipfile.ZipFile(ROOT/'server/target/newplatform-server-1.0.0.jar') as jar:
 for f in jar.namelist():
  if f.startswith('BOOT-INF/lib/') and f.endswith('.jar'):
   p=libs/Path(f).name
   if not p.exists():p.write_bytes(jar.read(f))
classes=work/'classes';classes.mkdir(exist_ok=True)
cp=os.pathsep.join([str(classes),*[str(p) for p in sorted(libs.glob('*.jar'))]])
sources=sorted((ROOT/'server/src/main/java').rglob('*.java'))
inputs=sources+list((ROOT/'server/src/main/resources/mapper').rglob('*.xml'))+list((ROOT/'db/002_relational').rglob('*.sql'))+[probe]
hashes={str(p.relative_to(ROOT)):hashlib.sha256(p.read_bytes()).hexdigest() for p in inputs}
cmd=[str(JAVA/'javac'),'--release','21','-proc:none','-encoding','UTF-8','-cp',cp,'-d',str(classes),*[str(p) for p in sources]]
r=subprocess.run(cmd,cwd=ROOT,capture_output=True,text=True)
(work/'compile.log').write_text(r.stdout+r.stderr)
record={'compileCommand':cmd,'compileExit':r.returncode,'sourceSha256':hashes}
if r.returncode:
 print(r.stderr[-5000:]);(work/'result.json').write_text(json.dumps(record,indent=2));sys.exit(1)
cmd=[str(JAVA/'jshell'),'--class-path',cp,'-R-Dauthorization.root='+str(ROOT),str(probe)]
env=dict(os.environ);env['JAVA_TOOL_OPTIONS']='-Djava.util.prefs.userRoot='+str(work/'preferences')
r=subprocess.run(cmd,cwd=ROOT,env=env,capture_output=True,text=True,timeout=150)
log=r.stdout+r.stderr;(work/'probe.log').write_text(log)
marker=re.search(r'AUTHORIZATION_RESULT passed=(\d+) failed=(\d+)',log)
passed=len(re.findall(r'^PASS ',log,re.M));failed=len(re.findall(r'^FAIL ',log,re.M))
stable=all(hashlib.sha256(p.read_bytes()).hexdigest()==hashes[str(p.relative_to(ROOT))] for p in inputs)
expected=len(re.findall(r'^\s*verify\(',probe.read_text(),re.M))+(1 if phase.startswith('database') else 0)
valid=bool(passed+failed==expected and expected>0 and marker and int(marker[1])==passed and int(marker[2])==failed and failed==0 and r.returncode==0 and stable and not re.search(r'\|  Error:|^错误:',log))
record.update(command=cmd,processExit=r.returncode,passed=passed,failed=failed,stable=stable,valid=valid)
(work/'result.json').write_text(json.dumps(record,ensure_ascii=False,indent=2))
print('\n'.join(l for l in log.splitlines() if l.startswith(('PASS ','FAIL ','AUTHORIZATION_RESULT'))))
if not marker or failed:print(log[-12000:])
print('AUTHORIZATION_WRAPPER '+('PASS' if valid else 'FAIL')+' '+str(work/'result.json'))
sys.exit(0 if valid else 1)
