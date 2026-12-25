#!/usr/bin/env python3
"""通过真实HTTP接口验证身份、授权、发布与原生Agent流式链路，不新增测试类。"""
from pathlib import Path
import urllib.request, urllib.error, http.cookiejar, json, uuid, sys, time

ROOT=Path(__file__).resolve().parents[2]
OUT=ROOT/'evidence/acceptance/platform'
OUT.mkdir(parents=True,exist_ok=True)
BASE='http://127.0.0.1:18080/api'
results=[]
state={}

class Client:
    """各身份使用独立Cookie容器，防止验收脚本自身共享登录态。"""
    def __init__(self,user=None):
        self.opener=urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))
        if user:self.call('POST','/auth/login',{'userId':user})
    def call(self,method,path,body=None,expected=200,headers=None):
        req=urllib.request.Request(BASE+path,data=None if body is None else json.dumps(body).encode(),method=method,headers={'Content-Type':'application/json',**(headers or {})})
        try:
            response=self.opener.open(req,timeout=180);code=response.status;raw=response.read().decode()
        except urllib.error.HTTPError as error:code=error.code;raw=error.read().decode()
        assert code==expected,f'{method} {path}: expected {expected}, got {code}: {raw[:500]}'
        if 'data:' in raw and (raw.startswith('id:') or raw.startswith('event:') or raw.startswith('data:')):
            return [json.loads(line[5:].strip()) for line in raw.splitlines() if line.startswith('data:')]
        return json.loads(raw) if raw else None

def check(name,condition,detail=''):
    assert condition,name+': '+detail
    results.append({'name':name,'status':'PASS','detail':detail})
    print('PASS',name,flush=True)

def resource(client,type_,name,config,bindings=None):
    obj=client.call('POST','/resources',{'type':type_,'name':'验收-'+name,'config':config,'bindings':bindings or []})
    return client.call('POST','/resources/'+obj['id']+'/publish',{})

def grant(client,id_,type_,subject,scope='SELF',actions=None):
    return client.call('POST','/resource-grants',{'resourceId':id_,'subjectType':type_,'subjectId':subject,'orgScope':scope,'actions':actions or ['USE']})

def main():
    unauth=Client();health=unauth.call('GET','/health')
    check('health_uses_isolated_schema',health['schema']=='newplatform')
    unauth.call('GET','/resources',expected=401,headers={'X-User-Id':'admin'})
    check('forged_user_header_rejected',True)
    admin=Client('admin');alice=Client('carol');bob=Client('bob');builder=Client('builder')
    model=resource(admin,'MODEL','真实聊天模型',{'baseUrl':'https://aiapi.sec.com.cn/ms-p56hcv4q','model':'DeepSeek-V4-FLASH','credentialRef':'model.chat.apiKey','capabilities':['CHAT'],'maxTokens':256,'timeoutSeconds':120})
    state['modelId']=model['id']
    agent=resource(admin,'AGENT','集团知识助手',{'modelId':model['id'],'systemPrompt':'你是用于平台功能验收的助手。简洁回答。','maxSteps':4})
    aid=agent['id'];state['agentId']=aid
    org=grant(admin,aid,'ORG','group')
    alice.call('GET','/resources/'+aid,expected=403)
    check('org_self_does_not_cover_descendants',True)
    check('org_self_covers_direct_member',builder.call('GET','/resources/'+aid)['id']==aid)
    sub=grant(admin,aid,'ORG','company-a','SUBTREE')
    visible=alice.call('GET','/resources/'+aid)
    check('subtree_user_gets_only_use_metadata','config' not in visible and visible['actions']==['USE'])
    bob.call('GET','/resources/'+aid,expected=403)
    alice.call('GET','/resources/'+model['id'],expected=403)
    alice.call('GET','/resources/'+aid+'/versions',expected=403)
    check('dependency_configuration_and_versions_not_granted',True)
    individual=grant(admin,aid,'USER','carol')
    admin.call('DELETE','/resource-grants/'+sub['id'])
    check('grant_union_preserves_personal_access',alice.call('GET','/resources/'+aid)['id']==aid)
    try:
        admin.call('PUT','/identity/users/carol',{'orgIds':['dept-b']})
        check('personal_grant_survives_transfer',alice.call('GET','/resources/'+aid)['id']==aid)
        admin.call('DELETE','/resource-grants/'+individual['id'])
        alice.call('GET','/resources/'+aid,expected=403)
        grant(admin,aid,'ORG','company-a','SUBTREE')
        alice.call('GET','/resources/'+aid,expected=403)
        check('organization_grant_follows_membership',True)
    finally:admin.call('PUT','/identity/users/carol',{'orgIds':['dept-a'],'enabled':True})
    fav=alice.call('POST','/resources/'+aid+'/favorite',{'favorite':True})
    check('favorite_is_persisted',fav['favorite'] and alice.call('GET','/resources/'+aid)['favorite'])
    latest=admin.call('PUT','/resources/'+aid,{'config':{'modelId':model['id'],'systemPrompt':'这是未发布草稿。','maxSteps':4}})
    check('draft_does_not_change_published_version',latest['publishedVersion']==1 and latest['hasUnpublishedChanges'])
    versions=admin.call('GET','/resources/'+aid+'/versions')
    check('published_snapshot_immutable','未发布' not in versions[0]['config']['systemPrompt'])
    session=alice.call('POST','/sessions',{'title':'真实模型端到端验收','agentId':aid});sid=session['id'];state['sessionId']=sid
    req={'resourceId':aid,'input':'请只回复：平台验收通过。','attachmentIds':[],'clientRequestId':str(uuid.uuid4())}
    started=time.monotonic();events=alice.call('POST','/sessions/'+sid+'/runs',req)
    types=[e['type'] for e in events];term=[e for e in events if e['type'] in ('terminal','run.completed','run.failed','run.cancelled','run.interrupted')]
    state['runId']=events[0]['runId'];state['runDurationSeconds']=round(time.monotonic()-started,2)
    (OUT/'real-chat-events.json').write_text(json.dumps(events,ensure_ascii=False,indent=2))
    check('real_agentscope_run_completed',bool(term) and term[-1]['payload']['status'] in ('COMPLETED','SUCCEEDED'),str(term[-1]['payload'] if term else types))
    check('native_stream_has_incremental_text','message.delta' in types)
    replay=alice.call('GET','/runs/'+state['runId']+'/events?after=0')
    check('sse_replay_does_not_reexecute',[e['sequence'] for e in replay]==[e['sequence'] for e in events])
    same=alice.call('POST','/sessions/'+sid+'/runs',req)
    check('run_client_request_idempotent',same[0]['runId']==state['runId'])
    admin.call('GET','/sessions/'+sid+'/messages',expected=403)
    bob.call('GET','/runs/'+state['runId'],expected=403)
    check('admin_and_peer_cannot_read_private_session',True)
    usage=alice.call('GET','/operations/usage')
    check('real_model_usage_recorded',any(u.get('runId')==state['runId'] for u in usage))
    admin.call('POST','/resources/'+aid+'/disable',{})
    alice.call('GET','/resources/'+aid,expected=403)
    check('disabled_resource_cannot_be_used',True)
    admin.call('POST','/resources/'+aid+'/publish',{})
    admin.call('PUT','/identity/users/carol',{'enabled':False})
    try:
        alice.call('GET','/auth/me',expected=403)
        check('disabled_user_session_rejected',True)
    finally:admin.call('PUT','/identity/users/carol',{'enabled':True})
    bearer=alice.call('POST','/auth/tokens',{'name':'合成开放API验收'})['token']
    external=Client();me=external.call('GET','/auth/me',headers={'Authorization':'Bearer '+bearer})
    check('application_bearer_uses_same_actor',me['userId']=='carol')
    (OUT/'seed-resources.json').write_text(json.dumps(state,ensure_ascii=False,indent=2))

if __name__=='__main__':
    code=0
    try:main()
    except Exception as error:
        code=1;results.append({'name':'execution','status':'FAIL','detail':str(error)});print('PLATFORM_ACCEPTANCE_FAILED',str(error),flush=True)
    (OUT/'report.json').write_text(json.dumps({'checks':results,'state':state,'status':'PASS' if not code else 'FAIL'},ensure_ascii=False,indent=2))
    if not code:print('PLATFORM_ACCEPTANCE_PASSED',len(results))
    sys.exit(code)
