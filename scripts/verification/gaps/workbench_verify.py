#!/usr/bin/env python3
"""隔离编译运行链与附件契约源码并运行JShell/前端探针，不写共享target、数据库或服务状态。"""
from pathlib import Path
import hashlib
import json
import os
import re
import subprocess


def main():
    """核对退出码、命名成功标记及断言计数，避免JShell和本机Python包装器的空跑伪成功。"""
    root=Path(__file__).resolve().parents[3]
    output=root/'evidence/gaps/workbench'
    output.mkdir(parents=True,exist_ok=True)
    environment=dict(os.environ,TMPDIR=str(root/'runtime/tmp'))
    java=Path('/Users/star/Library/Java/JavaVirtualMachines/graalvm-jdk-21.0.7/Contents/Home/bin')
    classes=output/'classes'
    classes.mkdir(exist_ok=True)
    dependencies=(root/'evidence/environment/dependencies.classpath').read_text().strip()
    classpath=str(root/'server/target/classes')+os.pathsep+dependencies
    sources=[root/'server/src/main/java/com/shenzhenenergy/newplatform/runtime'/name for name in ('PromptTemplate.java','AgentExecution.java','RunService.java','WorkflowEngine.java')]
    # 附件串行化契约读取知识负责人的当前源码，隔离编译不写共享target。
    sources += [root/'server/src/main/java/com/shenzhenenergy/newplatform/knowledge'/name for name in ('FileService.java','PersonalFileCatalog.java')]
    maintained=sources+[root/'web/src/views'/name for name in ('WorkbenchView.vue','WorkflowView.vue','SchedulesView.vue')]+[root/'web/src/components/SchemaInputForm.vue',root/'web/src/lib/schemaInput.mjs']
    record={'sourceSha256':{str(path.relative_to(root)):hashlib.sha256(path.read_bytes()).hexdigest() for path in maintained},'checks':[]}
    jshell=[str(java/'jshell'),'-J-Djava.io.tmpdir='+str(root/'runtime/tmp'),'-R-Djava.io.tmpdir='+str(root/'runtime/tmp'),'-J-Djava.util.prefs.userRoot='+str(output/'prefs'),'--feedback','concise','--class-path',str(classes)+os.pathsep+classpath]
    commands=[('compile',[str(java/'javac'),'--release','21','-proc:none','-classpath',classpath,'-d',str(classes),*[str(path) for path in sources]]),('runtime',jshell+[str(root/'scripts/verification/gaps/workbench_runtime.jsh')]),('attachments',jshell+[str(root/'scripts/verification/gaps/workbench_attachment.jsh')]),('frontend',['node','scripts/verification/gaps/workbench_frontend.mjs']),('types',[str(root/'web/node_modules/.bin/vue-tsc'),'--noEmit','-p','web/tsconfig.json'])]
    valid=True
    for name,command in commands:
        result=subprocess.run(command,cwd=root,env=environment,capture_output=True,text=True,timeout=110)
        text=result.stdout+result.stderr
        (output/(name+'.log')).write_text(text)
        passed=result.returncode==0
        if name=='compile':passed=passed and all((classes/'com/shenzhenenergy/newplatform'/path.parent.name/(path.stem+'.class')).is_file() for path in sources)
        if name in ('runtime','attachments'):
            marker='WORKBENCH_RUNTIME_RESULT' if name=='runtime' else 'WORKBENCH_ATTACHMENT_RESULT'
            match=re.search(marker+r' passed=(\d+) failed=(\d+)',text)
            passed=passed and bool(match) and int(match[1])>=(33 if name=='runtime' else 9) and int(match[2])==0 and len(re.findall(r'^PASS ',text,re.M))==int(match[1]) and not re.search(r'(?m)^Error:|\|\s+Error:|^FAIL |Exception|错误:',text)
        if name=='frontend':
            match=re.search(r'WORKBENCH_FRONTEND_PASSED checks=(\d+)',text)
            passed=passed and bool(match) and int(match[1])>=58 and len(re.findall(r'^PASS ',text,re.M))==int(match[1]) and 'FAIL' not in text
        record['checks'].append({'name':name,'command':command,'cwd':str(root),'exitCode':result.returncode,'passed':bool(passed)})
        print(('PASS ' if passed else 'FAIL ')+name)
        valid=valid and passed
        if name=='compile' and not passed:break
    # 验证执行期间相关源码必须保持同一状态，否则不能将结果交付为冻结证据。
    stable=all(hashlib.sha256((root/path).read_bytes()).hexdigest()==digest for path,digest in record['sourceSha256'].items())
    record['sourcesUnchanged']=stable
    valid=valid and stable
    record['exitCode']=0 if valid else 1
    (output/'verification-result.json').write_text(json.dumps(record,indent=2)+'\n')
    print('WORKBENCH_VERIFICATION_'+('PASSED' if valid else 'FAILED'))
    return record['exitCode']


if __name__=='__main__':raise SystemExit(main())
