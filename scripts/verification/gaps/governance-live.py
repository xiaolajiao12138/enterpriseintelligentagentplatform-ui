#!/usr/bin/env python3
"""启动后执行的PG9.2及HTTP验收；只新增gap-governance记录，不改既有人/全局配额/主审计链。"""
from pathlib import Path, PurePosixPath
import argparse
import hashlib
import http.cookiejar
import json
import os
import re
import shutil
import stat
import subprocess
import urllib.error
import urllib.parse
import urllib.request
import uuid
import zipfile

ROOT = Path(__file__).resolve().parents[3]
JDK = Path('/Users/star/Library/Java/JavaVirtualMachines/graalvm-jdk-21.0.7/Contents/Home')


def client():
    """每个主体持有独立CookieJar，凭证不写证据或日志。"""
    return urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))


def request(opener, base, path, body=None):
    """返回真实状态和正文；不打印认证Cookie。"""
    req = urllib.request.Request(base + '/api' + path, data=None if body is None else json.dumps(body).encode(), headers={} if body is None else {'Content-Type':'application/json'})
    try:
        with opener.open(req, timeout=30) as response:
            text = response.read().decode('utf-8-sig')
            return response.status, text if 'text/csv' in response.headers.get('content-type','') else json.loads(text)
    except urllib.error.HTTPError as error:
        return error.code, json.loads(error.read().decode())


def extract_classpath(artifact, output):
    """仅从已构建Boot JAR提取应用类和依赖到本轮证据目录，拒绝路径穿越、链接和重名覆盖。"""
    destination=output/'classpath';destination.mkdir()
    classes=destination/'classes';classes.mkdir()
    libraries={};seen=set();class_count=0
    with zipfile.ZipFile(artifact) as archive:
        for entry in archive.infolist():
            name=entry.filename
            if entry.is_dir() or not name.startswith(('BOOT-INF/classes/','BOOT-INF/lib/')):
                continue
            parts=PurePosixPath(name).parts
            assert not PurePosixPath(name).is_absolute() and '..' not in parts and '\\' not in name and '\0' not in entry.orig_filename, 'Boot JAR包含不安全路径'
            assert not stat.S_ISLNK(entry.external_attr >> 16), 'Boot JAR不允许符号链接'
            if parts[:2]==('BOOT-INF','lib'):
                assert len(parts)==3 and parts[2].endswith('.jar'), 'Boot JAR依赖路径无效'
                target=destination/'lib'/parts[2]
            else:
                target=classes.joinpath(*parts[2:]);class_count+=int(name.endswith('.class'))
            assert target.resolve().is_relative_to(destination.resolve()) and str(target) not in seen, 'Boot JAR路径越界或重复'
            seen.add(str(target));target.parent.mkdir(parents=True,exist_ok=True)
            with archive.open(entry) as source,target.open('xb') as sink:
                shutil.copyfileobj(source,sink)
            if parts[:2]==('BOOT-INF','lib'):
                libraries[name]=target
        assert libraries and class_count, 'Boot JAR缺少应用类或运行依赖'
        # 遵循Boot打包的依赖顺序，不按缓存文件名猜测版本或装配顺序。
        if 'BOOT-INF/classpath.idx' in archive.namelist():
            order=[]
            for line in archive.read('BOOT-INF/classpath.idx').decode('utf-8').splitlines():
                item=re.fullmatch(r'- "(BOOT-INF/lib/[^"\\]+\.jar)"',line)
                assert item and item.group(1) in libraries, 'Boot classpath索引引用无效'
                order.append(item.group(1))
            assert len(order)==len(set(order)) and set(order)==set(libraries), 'Boot classpath索引与依赖不一致'
        else:
            order=list(libraries)
    classpath=[classes,*[libraries[name] for name in order]]
    metadata={'artifact':str(artifact),'artifactSha256':hashlib.sha256(artifact.read_bytes()).hexdigest(),'applicationClassCount':class_count,'libraryCount':len(libraries),'classpath':[str(path) for path in classpath]}
    (output/'classpath.json').write_text(json.dumps(metadata,ensure_ascii=False,indent=2))
    return classpath


def main():
    """先检查模拟身份模式，再执行新增合成数据；证据保留且不进行自动清理删除。"""
    parser=argparse.ArgumentParser();parser.add_argument('--base-url',default='http://127.0.0.1:18080');args=parser.parse_args()
    assert all(os.environ.get(key) for key in ['GOVERNANCE_DB_URL','GOVERNANCE_DB_USER','GOVERNANCE_DB_PASSWORD']), '需要环境变量GOVERNANCE_DB_URL/USER/PASSWORD，禁止把凭证写入脚本'
    assert request(client(),args.base_url,'/auth/mode')[1]['mode']=='mock', '仅允许明确模拟身份环境'
    output=ROOT/'evidence/gaps'/('governance-live-'+uuid.uuid4().hex[:8]);output.mkdir(parents=True)
    # 启动端与远程执行端均隔离Java偏好缓存，避免JShell写入用户目录。
    preferences=output/'preferences';preferences.mkdir()
    classpath=extract_classpath(ROOT/'server/target/newplatform-server-1.0.0.jar',output)
    fixture=output/'fixture.json'
    command=[str(JDK/'bin/jshell'),'-J-Djava.io.tmpdir='+str(output),'-R-Djava.io.tmpdir='+str(output),'-J-Djava.util.prefs.userRoot='+str(preferences),'-R-Djava.util.prefs.userRoot='+str(preferences),'-J-Djava.util.prefs.systemRoot='+str(preferences),'-R-Djava.util.prefs.systemRoot='+str(preferences),'-R-Dgovernance.fixture='+str(fixture),'--class-path',os.pathsep.join(map(str,classpath)),'--feedback','concise',str(ROOT/'scripts/verification/gaps/governance-live.jsh')]
    execution=subprocess.run(command,cwd=ROOT,env=dict(os.environ,TMPDIR=str(output)),stdout=subprocess.PIPE,stderr=subprocess.STDOUT,text=True,timeout=150)
    (output/'jshell.log').write_text(execution.stdout)
    jsh_checks=re.findall(r'^PASS (.+)$',execution.stdout,re.M)
    marker=re.search(r'^GOVERNANCE_LIVE_JSH_PASSED checks=(\d+)$',execution.stdout,re.M)
    # 预期故障注入会打印完整异常栈；只将明确失败行和编译诊断判为失败，仍要求完整成功计数。
    diagnostics=re.search(r'(^FAIL |^(?:\|\s*)?(?:Error:|错误:|Exception |unresolved))',execution.stdout,re.M)
    assert execution.returncode==0 and marker and len(jsh_checks)==int(marker.group(1)) and len(jsh_checks)>=9 and not diagnostics, 'JShell未完成，见允许证据目录日志'
    data=json.loads(fixture.read_text());checks=[]
    def check(name,condition):
        assert condition,name
        checks.append(name);print('PASS',name)
    admin,member,outside=client(),client(),client()
    for opener,key in [(admin,'adminId'),(member,'memberId'),(outside,'outsideId')]:check('login-'+key,request(opener,args.base_url,'/auth/login',{'userId':data[key]})[0]==200)
    base={'resourceId':data['resourceId'],'from':'2026-01-01','to':'2026-01-02'}
    qs='?'+urllib.parse.urlencode(base)
    status,traces=request(admin,args.base_url,'/operations/traces'+qs)
    check('admin-traces-cross-user-metadata',status==200 and len(traces)==2 and 'SYNTHETIC_PRIVATE_BODY' not in json.dumps(traces) and all(not any(key in row for key in ['input','result','events','resources']) for row in traces))
    check('ordinary-owner-traces',len(request(member,args.base_url,'/operations/traces'+qs)[1])==1)
    check('unrelated-user-no-traces',request(outside,args.base_url,'/operations/traces'+qs)[1]==[])
    check('user-org-status-trace-filter',len(request(admin,args.base_url,'/operations/traces?'+urllib.parse.urlencode({**base,'userId':data['memberId'],'orgId':data['childId'],'status':'COMPLETED'}))[1])==1)
    check('time-upper-exclusive',request(admin,args.base_url,'/operations/traces?'+urllib.parse.urlencode({'resourceId':data['resourceId'],'to':'2026-01-01'}))[1]==[])
    status,me=request(admin,args.base_url,'/me/usage');rule=next(row for row in me['quotas'] if row['id']==data['quotaId'])
    check('admin-personal-only-own-usage',status==200 and all(row['userId']==data['adminId'] for row in me['usage']))
    check('personal-org-shared-actual-total',rule['consumed']['tokens']==15 and rule['consumed']['calls']==2 and rule['timezone']=='UTC' and 'usage' not in rule)
    check('personal-no-other-user-quota',all(row.get('subjectType')!='USER' or row.get('subjectId')==data['adminId'] for row in me['quotas']))
    audit_qs='?'+urllib.parse.urlencode({**base,'userId':data['memberId'],'module':'MCP','action':'CAPABILITY_FAILED'})
    status,audits=request(admin,args.base_url,'/operations/audit-records'+audit_qs)
    check('audit-filters-metadata-and-legacy-label',status==200 and len(audits)==1 and audits[0]['chainStatus']=='LEGACY_UNVERIFIED' and 'SYNTHETIC_PRIVATE_BODY' not in json.dumps(audits))
    status,csv=request(admin,args.base_url,'/operations/audit-records.csv'+audit_qs)
    check('csv-same-filter-no-private-body',status==200 and len(csv.splitlines())==2 and 'SYNTHETIC_PRIVATE_BODY' not in csv and 'synthetic.metadata-probe' in csv)
    check('mcp-name-error-duration-fields',request(admin,args.base_url,'/operations/mcp-calls'+audit_qs)[1][0]['durationMs']==17)
    status,overview=request(admin,args.base_url,'/operations/overview?'+urllib.parse.urlencode({**base,'range':'CUSTOM'}))
    check('custom-overview-actual-tokens',status==200 and overview['summary']['knownTokens']==15 and overview['summary']['calls']==2 and overview['summary']['successRate']==1)
    check('ordinary-cannot-check-global-chain',request(member,args.base_url,'/operations/audit-integrity')[0]==403)
    evidence={'command':command,'cwd':str(ROOT),'jshellExitCode':execution.returncode,'jshellChecks':jsh_checks,'jshellPassed':len(jsh_checks),'checks':checks,'passed':len(checks),'fixture':data,'limitations':['HTTP审计样例为明确标记的合成历史记录，不代表实际MCP调用；真实MCP另由能力验收覆盖','未自动删除合成记录，避免破坏审计或清理其他任务']}
    (output/'result.json').write_text(json.dumps(evidence,ensure_ascii=False,indent=2));print('GOVERNANCE_LIVE_PASSED',len(checks),output)


if __name__=='__main__':
    main()
