#!/usr/bin/env python3
"""隔离编译三份获授权生产源码并执行JShell定向探针，不写共享target或数据库。"""
from pathlib import Path
import hashlib
import json
import os
import re
import subprocess
import sys
import zipfile


def main():
    """保留命令、退出码、源码hash和命名PASS计数，拒绝JShell空跑或诊断伪成功。"""
    root=Path(__file__).resolve().parents[3]
    phase=sys.argv[1] if len(sys.argv)>1 else 'current'
    assert phase in ('baseline','current')
    output=root/'evidence/acceptance/capabilities/review-fixes'/phase
    output.mkdir(parents=True,exist_ok=True)
    java=Path('/Users/star/Library/Java/JavaVirtualMachines/graalvm-jdk-21.0.7/Contents/Home/bin')
    dependencies=(root/'evidence/environment/dependencies.classpath').read_text().strip()
    sources=[root/'server/src/main/java/com/shenzhenenergy/newplatform/capabilities'/name for name in ('CapabilityService.java','McpService.java','ScriptService.java','CapabilityController.java','JavaQueryTool.java','CurrentIdentityJavaQueryTool.java','CapabilitySupport.java','ModelService.java')]
    sources.append(root/'server/src/main/java/com/shenzhenenergy/newplatform/identity/AccessService.java')
    classes=output/'classes';classes.mkdir(exist_ok=True)
    # 主代理可能已清空共享target/classes；从最近真实构建的jar隔离读取支撑类，不触碰共享构建目录。
    support=output/'support-classes';support.mkdir(exist_ok=True)
    with zipfile.ZipFile(root/'server/target/newplatform-server-1.0.0.jar') as archive:
        for info in archive.infolist():
            if info.filename.startswith('BOOT-INF/classes/') and info.filename.endswith('.class'):
                target=support/info.filename[len('BOOT-INF/classes/'):]
                assert support in target.parents
                target.parent.mkdir(parents=True,exist_ok=True);target.write_bytes(archive.read(info))
    classpath=str(support)+os.pathsep+dependencies
    compile_command=[str(java/'javac'),'--release','21','-proc:none','-classpath',classpath,'-d',str(classes),*[str(p) for p in sources]]
    compiled=subprocess.run(compile_command,cwd=root,capture_output=True,text=True)
    (output/'compile.log').write_text(compiled.stdout+compiled.stderr)
    if compiled.returncode:print('CAPABILITY_REVIEW_FIXES_COMPILE_FAILED: see '+str(output/'compile.log'));return compiled.returncode
    command=[str(java/'jshell'),'--class-path',str(classes)+os.pathsep+classpath,'-R-Dcap.output='+str(output),str(root/'scripts/verification/capabilities/verify_review_fixes.jsh')]
    environment=dict(os.environ);environment['PATH']='/usr/bin:/bin:/opt/homebrew/bin:'+environment.get('PATH','')
    result=subprocess.run(command,cwd=root,env=environment,capture_output=True,text=True,timeout=100)
    combined=result.stdout+result.stderr
    (output/'probe.log').write_text(combined)
    matched=re.search(r'CAPABILITY_REVIEW_FIXES_RESULT: passed=(\d+), failed=(\d+)',combined)
    passed=len(re.findall(r'^PASS ',combined,re.M));failed=len(re.findall(r'^FAIL ',combined,re.M))
    valid=result.returncode==0 and matched and int(matched[1])==passed and int(matched[2])==failed and failed==0 and passed>=26 and not re.search(r'(?m)^Error:|\|  Error:|^错误:',combined)
    record={'phase':phase,'compileCommand':compile_command,'compileExit':compiled.returncode,'command':command,'processExit':result.returncode,'passed':passed,'failed':failed,'valid':bool(valid),'sourceSha256':{str(p.relative_to(root)):hashlib.sha256(p.read_bytes()).hexdigest() for p in sources}}
    (output/'result.json').write_text(json.dumps(record,indent=2)+'\n')
    for line in combined.splitlines():
        if line.startswith(('PASS ','FAIL ','CAPABILITY_REVIEW_FIXES_RESULT:')):print(line)
    print('CAPABILITY_REVIEW_FIXES_WRAPPER_'+('PASSED' if valid else 'FAILED'))
    return 0 if valid else 1


if __name__=='__main__':raise SystemExit(main())
