#!/usr/bin/env python3
"""仅补两用户并发凭证/身份/脚本成果隔离及MCP停用拒绝，不修改账号或应用源码。"""
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import hashlib,json,secrets,subprocess,threading,time
import acceptance as suite

LOCK=threading.RLock();SAVE=suite.save


def save():
    """并发HTTP回调共用证据目录时串行写报告，凭证值始终只留在内存及授权秘密API。"""
    with LOCK:SAVE()


suite.save=save
suite.PREFIX+='-isolation'
suite.LIMITATIONS=['官方SDK合成协议fixture；普通SCRIPT无凭证注入接口，仅Stdio MCP固定脚本支持environmentRefs。未改变账号组织、角色或启用状态。']


def grant(admin,resource,user):
    """仅为本任务新建资源授予USE，不改账号权限投影或其他资源授权。"""
    return admin.request('POST','/api/resource-grants',{'resourceId':resource['id'],'subjectType':'USER','subjectId':user,'actions':['USE']})


def concurrently(clients,resources,arguments):
    """两个独立cookie客户端在屏障后同时调用，真实重叠由下游起止时间证明。"""
    barrier=threading.Barrier(2)
    def call(index):
        barrier.wait(timeout=10);return clients[index].invoke(resources[index],arguments[index])
    with ThreadPoolExecutor(max_workers=2) as pool:
        futures=[pool.submit(call,index) for index in range(2)]
        return [future.result(timeout=45) for future in futures]


def mcp_pair(admin,clients,actors,refs,fingerprints,script_version,transport):
    """分别验证HTTP/SSE凭证头与Stdio固定脚本环境引用；只保存匹配布尔值。"""
    resources=[]
    for index,client in enumerate(clients):
        location='env' if transport=='STDIO' else 'header'
        config={'transport':transport,'readOnly':True,'timeoutSeconds':10,'allowedTools':['fixture_isolation'],
            'identityMapping':{'userId':{'in':location,'name':'ACCEPT_CAP_USER' if location=='env' else 'x-fixture-user'},
                'orgIds':{'in':location,'name':'ACCEPT_CAP_ORGS' if location=='env' else 'x-fixture-orgs'}}}
        if transport=='STDIO':config.update({'scriptVersionId':script_version,'environmentRefs':{'ACCEPT_CAP_CREDENTIAL':refs[index]}})
        else:config.update({'url':'http://127.0.0.1:'+('19095/sse' if transport=='SSE' else '19094/mcp'),'credentialRef':refs[index]})
        resource=admin.create('MCP','isolation-'+transport.lower()+'-'+client.user,config,publish=False)
        discovered=admin.request('POST','/api/mcp-connections/'+resource['id']+'/discover',{})
        suite.check('isolation-'+transport+'-'+client.user+'-official-discovery',any(t['name']=='fixture_isolation' for t in discovered['tools']))
        resource=admin.publish(resource);grant(admin,resource,client.user);resources.append(resource)
    markers=[suite.PREFIX+'-'+transport+'-'+client.user for client in clients]
    events=concurrently(clients,resources,[{'toolName':'fixture_isolation','arguments':{'marker':marker,'milliseconds':750}} for marker in markers])
    calls=[]
    for index,stream in enumerate(events):
        result=suite.succeeded('isolation-'+transport+'-'+clients[index].user+'-call',stream)
        answer=json.loads(result['result']['content'][0]['text']);identity=answer['identity'];matched=identity.get('credentialFingerprint')==fingerprints[index]
        no_cross=identity.get('credentialFingerprint')!=fingerprints[1-index]
        suite.check('isolation-'+transport+'-'+clients[index].user+'-trusted-identity-and-own-credential',
            answer['marker']==markers[index] and identity['userId']==actors[index]['userId'] and json.loads(identity['orgIds'])==actors[index]['orgIds'] and matched and no_cross,
            {'userId':identity['userId'],'orgIds':json.loads(identity['orgIds']),'credentialRef':refs[index],'credentialMatched':matched,'otherCredentialMatched':not no_cross})
        calls.append({'userId':clients[index].user,'runId':stream[0]['runId'],'marker':answer['marker'],'sessionTag':answer['sessionTag'],'processId':answer['pid'],'startedAt':answer['startedAt'],'finishedAt':answer['finishedAt']})
    overlap=min(c['finishedAt'] for c in calls)-max(c['startedAt'] for c in calls)
    suite.check('isolation-'+transport+'-two-users-overlap-and-separate-sessions',overlap>0 and calls[0]['sessionTag']!=calls[1]['sessionTag'] and (transport!='STDIO' or calls[0]['processId']!=calls[1]['processId']),{'overlapMillis':overlap,'calls':calls})
    disabled=admin.request('POST','/api/resources/'+resources[0]['id']+'/disable',{});marker=suite.PREFIX+'-disabled-'+transport
    rejection=clients[0].request('POST','/api/tools/'+resources[0]['id']+'/invoke',{'arguments':{'toolName':'fixture_isolation','arguments':{'marker':marker,'milliseconds':1}}},expected=(403,409))
    no_call=marker not in (suite.FIXTURE/'events.jsonl').read_text()
    suite.check('isolation-'+transport+'-disabled-refuses-before-downstream',disabled['status']=='DISABLED' and rejection.get('code') in ('PERMISSION_DENIED','RESOURCE_DISABLED') and no_call,{'code':rejection.get('code'),'resourceId':resources[0]['id'],'downstreamCalled':not no_call})
    remaining=suite.succeeded('isolation-'+transport+'-other-connection-still-enabled',clients[1].invoke(resources[1],{'toolName':'fixture_isolation','arguments':{'marker':suite.PREFIX+'-enabled-'+transport,'milliseconds':1}}))
    answer=json.loads(remaining['result']['content'][0]['text'])
    suite.check('isolation-'+transport+'-other-credential-unchanged',answer['identity']['credentialFingerprint']==fingerprints[1])


def script_pair(admin,clients,runtime_keys):
    """同一已发布普通脚本并发生成不同成果，验证工作目录、环境与用户文件访问隔离。"""
    resource=admin.create('SCRIPT','concurrent-shared-script',{'timeoutSeconds':5},publish=False)
    code=(suite.FIXTURE/'concurrent_script.py').read_bytes()
    version=admin.multipart('/api/scripts/'+resource['id']+'/versions','concurrent.py',code,{'metadata':{'interpreter':'python3','argumentsSchema':{'type':'object','required':['marker'],'properties':{'marker':{'type':'string'}},'additionalProperties':False}}})['version']
    resource=admin.publish(resource)
    for client in clients:grant(admin,resource,client.user)
    markers=[suite.PREFIX+'-script-'+client.user for client in clients]
    events=concurrently(clients,[resource,resource],[{'marker':marker} for marker in markers]);calls=[];files=[]
    for index,stream in enumerate(events):
        result=suite.succeeded('script-concurrent-'+clients[index].user+'-call',stream);file=result['artifacts'][0]
        content=clients[index].request('GET','/api/files/'+file['id']+'/download',binary=True)
        # macOS系统Python会从空环境派生SDKROOT等工具链变量；按实际空环境基线区分，保留所有变量名证据。
        unexpected=set(result['unexpectedEnvironmentKeys'])-runtime_keys
        suite.check('script-concurrent-'+clients[index].user+'-own-output-clean-environment',result['marker']==markers[index] and content.decode()==markers[index] and result['scriptVersionId']==version['id'] and not result['credentialPresent'] and not unexpected and file['runId']==stream[0]['runId'],{'runId':stream[0]['runId'],'fileId':file['id'],'credentialPresent':result['credentialPresent'],'runtimeAddedEnvironmentKeys':sorted(set(result['unexpectedEnvironmentKeys'])&runtime_keys),'unexpectedEnvironmentKeys':sorted(unexpected)})
        calls.append({key:result[key] for key in ('startedAt','finishedAt','pid','workingDirectory')});files.append(file)
    overlap=min(c['finishedAt'] for c in calls)-max(c['startedAt'] for c in calls)
    suite.check('script-concurrent-overlap-distinct-process-workdir-artifact',overlap>0 and calls[0]['pid']!=calls[1]['pid'] and calls[0]['workingDirectory']!=calls[1]['workingDirectory'] and files[0]['id']!=files[1]['id'],{'overlapMillis':overlap,'calls':calls})
    for index,client in enumerate(clients):
        denied=client.request('GET','/api/files/'+files[1-index]['id']+'/download',expected=(403,))
        suite.check('script-concurrent-'+client.user+'-other-user-file-refused',denied.get('code')=='PERMISSION_DENIED')


def main():
    """每项只写本任务合成资源/引用，所有输出均排除凭证值和指纹。"""
    suite.save();admin=suite.Client('http://127.0.0.1:18080');admin.login()
    clients=[suite.Client(admin.base,user) for user in ('builder','bob')];actors=[client.login() for client in clients]
    baseline_command=['/usr/bin/env','-i','PATH=/usr/bin:/bin','/usr/bin/python3','-c','import json,os;print(json.dumps(sorted(os.environ)))']
    baseline=subprocess.run(baseline_command,capture_output=True,text=True,timeout=10);runtime_keys=set(json.loads(baseline.stdout))
    suite.check('script-empty-environment-python-runtime-baseline',baseline.returncode==0,{'command':baseline_command,'exitCode':baseline.returncode,'environmentKeys':sorted(runtime_keys)})
    for path in [suite.ROOT/'server/target/newplatform-server-1.0.0.jar',Path(__file__).resolve()]:
        digest=hashlib.sha256()
        with path.open('rb') as stream:
            for chunk in iter(lambda:stream.read(1024*1024),b''):digest.update(chunk)
        suite.CODE_STATE[str(path.relative_to(suite.ROOT))]=digest.hexdigest()
    refs=[];fingerprints=[]
    for client in clients:
        reference=suite.PREFIX+'.'+client.user;value=secrets.token_urlsafe(24)
        admin.request('POST','/api/credentials',{'name':reference,'value':value});refs.append('FILE:'+reference)
        fingerprints.append(hashlib.sha256(('Bearer '+value).encode()).hexdigest())
    stdio=admin.create('SCRIPT','concurrent-managed-stdio',publish=False)
    code=('require('+json.dumps(str(suite.FIXTURE/'mcp_fixture.cjs'))+').stdioMain();\n').encode()
    version=admin.multipart('/api/scripts/'+stdio['id']+'/versions','mcp.js',code,{'metadata':{'interpreter':'node','argumentsSchema':{'type':'object'}}})['version'];admin.publish(stdio)
    try:
        for transport in ('STREAMABLE_HTTP','SSE','STDIO'):mcp_pair(admin,clients,actors,refs,fingerprints,version['id'],transport)
        script_pair(admin,clients,runtime_keys)
    except Exception as error:
        if not suite.CHECKS or suite.CHECKS[-1]['status']!='FAIL':suite.CHECKS.append({'name':'isolation-execution','status':'FAIL','details':{'errorType':type(error).__name__,'reason':str(error)}})
        print('ISOLATION_EXECUTION_FAILED '+type(error).__name__,flush=True)
    suite.save();failed=sum(check['status']=='FAIL' for check in suite.CHECKS)
    print('CAPABILITY_ISOLATION_'+('FAILED' if failed else 'PASSED')+': checks='+str(len(suite.CHECKS))+', failed='+str(failed)+', evidence='+str(suite.OUT),flush=True)
    return 1 if failed else 0


if __name__=='__main__':raise SystemExit(main())
