#!/usr/bin/env python3
"""服务更新后显式运行的HTTP验收；独立本地模型fixture只保存布尔断言，不记录提示词或凭证。"""
from pathlib import Path
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import argparse
import http.cookiejar
import json
import os
import threading
import time
import urllib.error
import urllib.request
import uuid

ROOT=Path(__file__).resolve().parents[3]
OUT=ROOT/'evidence/gaps/workbench'
FACTS=[]


class Provider(BaseHTTPRequestHandler):
    """仅本次验收使用的OpenAI流式协议fixture，原生AgentScope仍执行完整HTTP调用。"""
    def log_message(self,*args):
        """禁止HTTP访问日志意外记录请求正文或认证头。"""
        return

    def do_POST(self):
        """检查装配值后立即丢弃原始消息，仅返回固定结构化流式结果。"""
        body=json.loads(self.rfile.read(int(self.headers.get('Content-Length','0'))))
        system='\n'.join(str(item.get('content','')) for item in body.get('messages',[]) if item.get('role')=='system')
        FACTS.append({'effortHigh':body.get('reasoning_effort')=='high','streamEnabled':body.get('stream') is True,
                      'templateExplicit': '模板|经营月报|经营月报|华南|2|默认值' in system,
                      'wholeInput': '"topic":"经营月报"' in system and '"count":2' in system,
                      'replyStyle':'回复风格：简洁' in system,
                      'jsonInstruction':'请严格输出符合以下JSON Schema的JSON：' in system})
        plain=body.get('model')=='workbench-plain-output'
        if plain:FACTS[-1]['plainInput']=any('普通文本任务' in str(item.get('content','')) for item in body.get('messages',[]) if item.get('role')=='user')
        self.send_response(200);self.send_header('Content-Type','text/event-stream');self.end_headers()
        chunks=('普通文本','回复') if plain else ('{"ok":', '"wrong"}' if body.get('model')=='workbench-bad-output' else 'true}')
        for text in chunks:
            chunk={'id':'workbench-fixture','object':'chat.completion.chunk','created':int(time.time()),'model':'workbench-fixture','choices':[{'index':0,'delta':{'role':'assistant','content':text},'finish_reason':None}]}
            self.wfile.write(('data: '+json.dumps(chunk)+'\n\n').encode());self.wfile.flush();time.sleep(.02)
        chunk={'id':'workbench-fixture','object':'chat.completion.chunk','created':int(time.time()),'model':'workbench-fixture','choices':[{'index':0,'delta':{},'finish_reason':'stop'}],'usage':{'prompt_tokens':20,'completion_tokens':5,'total_tokens':25}}
        self.wfile.write(('data: '+json.dumps(chunk)+'\n\ndata: [DONE]\n\n').encode());self.wfile.flush()


class Client:
    """隔离登录Cookie，仅与指定本地平台通信，不输出凭证。"""
    def __init__(self,base,user):
        self.base=base.rstrip('/')+'/api'
        self.opener=urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))
        self.call('POST','/auth/login',{'userId':user})

    def call(self,method,path,data=None,expected=200):
        """保留标准错误和SSE事件，用于核对真实受理、流式输出与终态。"""
        request=urllib.request.Request(self.base+path,method=method,data=None if data is None else json.dumps(data).encode(),headers={'Content-Type':'application/json'})
        try:
            with self.opener.open(request,timeout=75) as response:status=response.status;content=response.read().decode();kind=response.headers.get('Content-Type','')
        except urllib.error.HTTPError as error:status=error.code;content=error.read().decode();kind=error.headers.get('Content-Type','')
        allowed=expected if isinstance(expected,tuple) else (expected,)
        if status not in allowed:raise AssertionError(f'{method} {path}: HTTP {status}, expected {allowed}')
        if 'text/event-stream' in kind:return [json.loads(line[5:].strip()) for line in content.splitlines() if line.startswith('data:') and line[5:].strip()!='[DONE]']
        return json.loads(content) if content else None


def main():
    """只在显式--run-http授权后创建验收资源；保留ID，结束时只关闭本脚本启动的fixture。"""
    parser=argparse.ArgumentParser()
    parser.add_argument('--run-http',action='store_true')
    parser.add_argument('--base-url',default='http://127.0.0.1:18080')
    parser.add_argument('--fixture-port',type=int,default=19096)
    args=parser.parse_args()
    if not args.run_http:print('WORKBENCH_HTTP_NOT_RUN: service rebuild/start and DB fixture authorization required; use --run-http');return 0
    OUT.mkdir(parents=True,exist_ok=True);os.environ['TMPDIR']=str(ROOT/'runtime/tmp')
    fixture=ThreadingHTTPServer(('127.0.0.1',args.fixture_port),Provider)
    thread=threading.Thread(target=fixture.serve_forever,daemon=True);thread.start()
    checks=[];state={};exit_code=0;failure=None
    def check(name,value):
        checks.append({'name':name,'passed':bool(value)});print(('PASS ' if value else 'FAIL ')+name,flush=True)
        if not value:raise AssertionError(name)
    try:
        admin=Client(args.base_url,'admin');user=Client(args.base_url,'carol')
        suffix=uuid.uuid4().hex[:8]
        def resource(type_,name,config):
            value=admin.call('POST','/resources',{'type':type_,'name':f'补齐验收-{suffix}-{name}','description':'工作台补齐隔离验收','config':config,'bindings':[]})
            value=admin.call('POST','/resources/'+value['id']+'/publish',{})
            state[name]=value['id'];return value
        model=resource('MODEL','model',{'baseUrl':f'http://127.0.0.1:{args.fixture_port}/v1','model':'workbench-fixture','capabilities':['CHAT'],'supportedReasoningEfforts':['low','medium','high'],'maxTokens':128,'timeoutSeconds':20})
        schema={'type':'object','required':['topic','count'],'additionalProperties':False,'properties':{'topic':{'type':'string','title':'月报主题','minLength':1},'count':{'type':'integer','title':'期数','minimum':1}}}
        config={'modelId':model['id'],'inputSchema':schema,'systemPrompt':'模板|{{input.topic}}|{{topic}}|{{region}}|{{count}}|{{fallback}}|{{input}}','promptVariables':{'region':'华南','count':99,'fallback':'默认值'},'replyStyle':'简洁','reasoningEffort':'high','outputSchema':{'type':'object','required':['ok'],'properties':{'ok':{'type':'boolean'}}},'maxSteps':2}
        agent=resource('AGENT','agent',config)
        admin.call('POST','/resource-grants',{'resourceId':agent['id'],'subjectType':'USER','subjectId':'carol','actions':['USE']})
        public=user.call('GET','/resources/'+agent['id'])
        check('use-view-has-published-input-schema',public.get('invocation',{}).get('inputSchema')==schema)
        check('use-view-does-not-expose-prompt-or-dependencies','config' not in public and 'bindings' not in public)
        session=user.call('POST','/sessions',{'title':'工作台结构化验收','agentId':agent['id']});state['sessionId']=session['id']
        def run(client,resource_id,input_,debug=False,expected=200):
            selected=session if client is user else client.call('POST','/sessions',{'title':'补齐调试验收','agentId':resource_id})
            return client.call('POST','/sessions/'+selected['id']+'/runs',{'resourceId':resource_id,'input':input_,'clientRequestId':str(uuid.uuid4()),'attachmentIds':[],'debug':debug},expected)
        before=len(user.call('GET','/runs'))
        invalid=run(user,agent['id'],'{"topic":"月报","count":1,"extra":true}',expected=422)
        check('unknown-input-field-standard-error',invalid.get('code')=='VALIDATION_FAILED')
        check('invalid-input-not-queued',len(user.call('GET','/runs'))==before and len(FACTS)==0)
        events=run(user,agent['id'],'{"topic":"经营月报","count":2}')
        state['runId']=events[0]['runId']
        check('structured-run-streams-deltas',any(item['type']=='message.delta' for item in events))
        snapshot=user.call('GET','/runs/'+state['runId'])
        check('structured-run-validates-output-schema',snapshot['status']=='COMPLETED' and snapshot['result'].get('data')=={'ok':True})
        check('native-provider-body-is-correct',len(FACTS)==1 and all(FACTS[0].values()))
        missing=run(user,'unknown-explicit-resource','原样输入',expected=(403,404))
        check('unknown-explicit-resource-never-falls-back',missing.get('code') in ('NOT_FOUND','PERMISSION_DENIED','RESOURCE_NOT_FOUND'))
        bad_model=resource('MODEL','badModel',{'baseUrl':f'http://127.0.0.1:{args.fixture_port}/v1','model':'workbench-bad-output','capabilities':['CHAT'],'supportedReasoningEfforts':['high'],'maxTokens':128})
        bad_agent=resource('AGENT','badAgent',{**config,'modelId':bad_model['id']})
        bad_events=run(admin,bad_agent['id'],'{"topic":"经营月报","count":2}')
        bad_run=admin.call('GET','/runs/'+bad_events[0]['runId'])
        check('model-schema-mismatch-uses-model-output-error',bad_run['status']=='FAILED' and bad_run.get('errorCode')=='MODEL_OUTPUT_INVALID')
        # ResourceEditor的空Schema默认值和旧资源省略值均须保留普通文本运行。
        plain_model=resource('MODEL','plainModel',{'baseUrl':f'http://127.0.0.1:{args.fixture_port}/v1','model':'workbench-plain-output','capabilities':['CHAT'],'maxTokens':128})
        plain_config={'modelId':plain_model['id'],'systemPrompt':'按普通文本回复','maxSteps':2}
        plain_agent=resource('AGENT','plainAgent',plain_config)
        plain_events=run(admin,plain_agent['id'],'普通文本任务')
        plain_run=admin.call('GET','/runs/'+plain_events[0]['runId'])
        check('omitted-output-schema-streams-plain-response',plain_run['status']=='COMPLETED' and plain_run['result'].get('text')=='普通文本回复' and 'data' not in plain_run['result'] and any(item['type']=='message.delta' for item in plain_events))
        check('omitted-output-schema-keeps-plain-provider-contract',FACTS[-1]['plainInput'] and not FACTS[-1]['jsonInstruction'])
        empty_agent=resource('AGENT','emptyOutputAgent',{**plain_config,'outputSchema':{}})
        empty_events=run(admin,empty_agent['id'],'普通文本任务')
        empty_run=admin.call('GET','/runs/'+empty_events[0]['runId'])
        check('empty-output-schema-streams-plain-response',empty_run['status']=='COMPLETED' and empty_run['result'].get('text')=='普通文本回复' and 'data' not in empty_run['result'])
        check('empty-output-schema-does-not-force-json-prompt',FACTS[-1]['plainInput'] and not FACTS[-1]['jsonInstruction'])
        admin.call('PUT','/resources/'+plain_agent['id'],{'description':'普通文本Agent仅改元数据','config':{**plain_config,'outputSchema':{}}})
        admin.call('POST','/resources/'+plain_agent['id']+'/publish',{})
        edited_events=run(admin,plain_agent['id'],'普通文本任务')
        edited_run=admin.call('GET','/runs/'+edited_events[0]['runId'])
        check('metadata-edit-with-empty-output-schema-retains-plain-agent',edited_run['status']=='COMPLETED' and edited_run['result'].get('text')=='普通文本回复' and 'data' not in edited_run['result'] and not FACTS[-1]['jsonInstruction'])
        draft_schema={'type':'object','required':['draftOnly'],'properties':{'draftOnly':{'type':'string'}}}
        admin.call('PUT','/resources/'+agent['id'],{'config':{**config,'inputSchema':draft_schema}})
        check('normal-invocation-remains-published-schema',user.call('GET','/resources/'+agent['id'])['invocation']['inputSchema']==schema)
        draft_events=run(admin,agent['id'],'{"draftOnly":"ok"}',debug=True)
        check('authorized-debug-uses-draft-schema',any(item['type']=='run.completed' for item in draft_events))
        node_input={'type':'object','required':['topic'],'properties':{'topic':{'type':'string'}}}
        workflow=resource('WORKFLOW','workflow',{'nodes':[{'id':'start','type':'START','config':{},'inputMap':{}},{'id':'end','type':'END','config':{},'inputMap':{'region':'${context.region}','count':'${context.count}','topic':'${input.topic}'}}],'edges':[{'id':'edge','source':'start','target':'end'}],'inputSchema':node_input,'contextVariables':{'region':'华南','count':3},'maxParallel':2})
        wf_events=run(admin,workflow['id'],'{"topic":"月报"}')
        state['workflowRunId']=wf_events[0]['runId']
        wf=admin.call('GET','/runs/'+state['workflowRunId'])
        check('workflow-context-mapping-executes',wf['status']=='COMPLETED' and wf['result']=={'region':'华南','count':3,'topic':'月报'})
        legacy=resource('WORKFLOW','legacyWorkflow',{'nodes':[{'id':'start','type':'START','config':{}},{'id':'context','type':'PARALLEL','config':{}},{'id':'end','type':'END','config':{},'inputMap':{'text':'${context.output.input.topic}'}}],'edges':[{'source':'start','target':'context'},{'source':'context','target':'end'}]})
        legacy_events=run(admin,legacy['id'],'{"topic":"旧节点"}')
        legacy_run=admin.call('GET','/runs/'+legacy_events[0]['runId'])
        check('legacy-context-node-short-reference-executes',legacy_run['status']=='COMPLETED' and legacy_run['result']=={'text':'旧节点'})
        plans=[('DAILY',{'kind':'CRON','cron':'0 0 9 * * *'}),('WEEKLY',{'kind':'CRON','cron':'0 0 9 * * 1'}),('MONTHLY',{'kind':'CRON','cron':'0 0 9 1 * *'}),('HOURS',{'kind':'INTERVAL','intervalSeconds':7200})]
        state['scheduleIds']=[]
        for name,plan in plans:
            saved=admin.call('POST','/schedules',{'name':'工作台向导验收-'+suffix+'-'+name,'resourceId':workflow['id'],'parameters':{'topic':'月报'},'enabled':False,'timeZone':'Asia/Shanghai','misfirePolicy':'SKIP','overlapPolicy':'SKIP',**plan})
            state['scheduleIds'].append(saved['id']);check('schedule-contract-'+name,saved['kind']==plan['kind'] and bool(saved.get('nextAt')))
        trigger=admin.call('POST','/schedules/'+state['scheduleIds'][0]+'/trigger',{'clientRequestId':str(uuid.uuid4())})
        for _ in range(100):
            triggers=admin.call('GET','/schedules/'+state['scheduleIds'][0]+'/triggers');current=next((item for item in triggers if item['id']==trigger['id']),{})
            if current.get('status') in ('COMPLETED','FAILED','CANCELLED','INTERRUPTED'):break
            time.sleep(.1)
        check('schedule-trigger-reaches-real-terminal',current.get('status')=='COMPLETED' and bool(current.get('runId')))
        check('fixture-never-stores-prompt',all(all(isinstance(value,bool) for value in fact.values()) for fact in FACTS))
    except Exception as error:exit_code=1;failure=f'{type(error).__name__}: {error}';print('WORKBENCH_HTTP_ERROR '+failure)
    finally:
        fixture.shutdown();fixture.server_close()
        (OUT/'http-result.json').write_text(json.dumps({'command':'/usr/bin/python3 scripts/verification/gaps/workbench_http.py --run-http --base-url '+args.base_url,'exitCode':exit_code,'checks':checks,'state':state,'providerAssertions':FACTS,'error':failure},ensure_ascii=False,indent=2)+'\n')
    print('WORKBENCH_HTTP_'+('PASSED' if exit_code==0 else 'FAILED')+' checks='+str(len(checks)))
    return exit_code


if __name__=='__main__':raise SystemExit(main())
