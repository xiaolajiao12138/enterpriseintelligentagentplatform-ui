#!/usr/bin/env python3
"""通过真实平台API验收能力，协议fixture与真实提供商结论分别记录；不保存凭证或模型正文。"""
from pathlib import Path
import argparse
import csv
import hashlib
import http.cookiejar
import io
import json
import wave
import time
import urllib.error
import urllib.request
import uuid
import zipfile
import xml.etree.ElementTree as ET

ROOT=Path(__file__).resolve().parents[3]
STAMP=time.strftime('%Y%m%d-%H%M%S')+'-'+uuid.uuid4().hex[:6]
PREFIX='accept-cap-'+STAMP
OUT=ROOT/'evidence/acceptance/capabilities'/STAMP
FIXTURE=ROOT/'runtime/fixtures/capabilities'
CHECKS=[]
REQUESTS=[]
RESOURCES=[]
CODE_STATE={}
LIMITATIONS=['fixture模型只验证协议及文件，不代表真实模型质量；真实提供商结果以本次实际检查项为准']


def save():
    """只保存断言、合成资源ID和协议元信息，不落cookie、凭证、签名URL或完整模型响应。"""
    OUT.mkdir(parents=True,exist_ok=True)
    report={'prefix':PREFIX,'checks':CHECKS,'requests':REQUESTS,'resources':RESOURCES,'limitations':LIMITATIONS,'codeState':CODE_STATE,
            'passed':sum(c['status']=='PASS' for c in CHECKS),'failed':sum(c['status']=='FAIL' for c in CHECKS)}
    (OUT/'result.json').write_text(json.dumps(report,ensure_ascii=False,indent=2)+'\n')


def check(name,condition,details=None):
    """以实际证据记录每项验收，失败立即结束当前组。"""
    CHECKS.append({'name':name,'status':'PASS' if condition else 'FAIL','details':details or {}});save()
    print(('PASS ' if condition else 'FAIL ')+name,flush=True)
    if not condition:raise AssertionError(name)


class Client:
    """每个合成用户的认证cookie仅保存于内存。"""
    def __init__(self,base,user='admin'):
        self.base=base.rstrip('/');self.user=user
        self.opener=urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))

    def request(self,method,path,body=None,content_type='application/json',expected=(200,),binary=False):
        """请求平台；只记录响应状态、字节数与SSE事件类型。"""
        assert path.startswith('/api/') and self.base=='http://127.0.0.1:18080'
        data=body if isinstance(body,bytes) else None if body is None else json.dumps(body,ensure_ascii=False).encode()
        request=urllib.request.Request(self.base+path,data=data,method=method,headers={'Content-Type':content_type,'Accept':'*/*'})
        try:response=self.opener.open(request,timeout=180)
        except urllib.error.HTTPError as error:response=error
        mime=response.headers.get('Content-Type','');status=response.code;started=time.monotonic()
        info={'method':method,'path':path,'status':status,'contentType':mime,'user':self.user}
        if 'text/event-stream' in mime:
            # 按行立即消费网络事件，证据只保存到达时间与增量长度，不保存模型全文。
            result=[];events=[];size=0
            for line in response:
                size+=len(line)
                if not line.startswith(b'data:'):continue
                event=json.loads(line[5:].strip());result.append(event);payload=event.get('payload',{})
                events.append({'type':event.get('type'),'sequence':event.get('sequence'),'status':payload.get('status'),'code':payload.get('code'),'arrivalMillis':round((time.monotonic()-started)*1000),'deltaChars':len(payload.get('delta',''))})
            info.update({'bytes':size,'events':events})
        else:
            raw=response.read();info['bytes']=len(raw)
            result=raw if binary else json.loads(raw) if raw else None
        REQUESTS.append(info);save()
        if status not in expected:
            code=result.get('code','UNKNOWN') if isinstance(result,dict) else 'NON_JSON'
            raise RuntimeError(method+' '+path+' HTTP '+str(status)+' code='+str(code))
        return result

    def login(self):
        """只使用开发验收用户，拒绝在日志中输出会话cookie。"""
        actor=self.request('POST','/api/auth/login',{'userId':self.user})
        check('login-'+self.user,actor.get('userId')==self.user)
        return actor

    def multipart(self,path,file_name,content,fields,mime='application/octet-stream'):
        """上传固定合成文件及JSON元数据，不接受任意URL。"""
        boundary='accept-cap-'+uuid.uuid4().hex;body=bytearray()
        for key,value in fields.items():
            text=value if isinstance(value,str) else json.dumps(value,ensure_ascii=False)
            body.extend(('--'+boundary+'\r\nContent-Disposition: form-data; name="'+key+'"\r\n\r\n'+text+'\r\n').encode())
        body.extend(('--'+boundary+'\r\nContent-Disposition: form-data; name="file"; filename="'+file_name+'"\r\nContent-Type: '+mime+'\r\n\r\n').encode());body.extend(content);body.extend(('\r\n--'+boundary+'--\r\n').encode())
        return self.request('POST',path,bytes(body),'multipart/form-data; boundary='+boundary)

    def create(self,kind,suffix,config=None,bindings=None,publish=True):
        """创建名称固定accept-cap前缀的资源，保留ID供主代理复核。"""
        resource=self.request('POST','/api/resources',{'type':kind,'name':PREFIX+'-'+suffix,'description':'合成能力验收 '+suffix,'config':config or {},'bindings':bindings or [],'ownerOrgId':'group'})
        RESOURCES.append({'id':resource['id'],'type':kind,'name':resource['name']});save()
        return self.publish(resource) if publish else resource

    def publish(self,resource):
        """仅发布本脚本创建的合成资源。"""
        assert any(r['id']==resource['id'] for r in RESOURCES)
        return self.request('POST','/api/resources/'+resource['id']+'/publish',{})

    def invoke(self,resource,arguments):
        """调用同一标准能力入口，返回真实SSE事件用于断言。"""
        return self.request('POST','/api/tools/'+resource['id']+'/invoke',{'arguments':arguments})


def payloads(events):
    """只选能力结果，不把受理事件误判为执行成功。"""
    return [e['payload'] for e in events if e.get('type')=='capability.result']


def succeeded(name,events):
    """必须具有真实结果与成功终态；事件序号严格递增。"""
    term=[e for e in events if e.get('type')=='terminal']
    sequence=[e.get('sequence') for e in events]
    check(name,bool(payloads(events)) and bool(term) and term[-1]['payload']['status']=='SUCCEEDED' and sequence==list(range(1,len(events)+1)),{'eventTypes':[e.get('type') for e in events]})
    return payloads(events)[-1]


def failed(name,events,code):
    """失败必须有稳定错误码和FAILED终态。"""
    failures=[e['payload'] for e in events if e.get('type')=='failure'];terms=[e['payload'] for e in events if e.get('type')=='terminal']
    check(name,bool(failures) and failures[-1].get('code')==code and bool(terms) and terms[-1].get('status')=='FAILED',{'codes':[f.get('code') for f in failures]})


def http_and_java(client,actor):
    """验收真实HTTP受控参数、可信身份、错误语义以及编译注册Java查询。"""
    config={'kind':'HTTP','readOnly':True,'method':'POST','url':'http://127.0.0.1:19090/query/{department}','timeoutSeconds':5,
            'inputSchema':{'type':'object','required':['department','q'],'properties':{'department':{'type':'string'},'q':{'type':'string'},'user_id':{'type':'string'},'org_ids':{'type':'array','items':{'type':'string'}}},'additionalProperties':False},
            'parameterMapping':{'department':{'in':'path'},'q':{'in':'query'},'user_id':{'in':'body'},'org_ids':{'in':'query'}},
            'identityMapping':{'userId':{'in':'body','name':'user_id'},'orgIds':{'in':'query','name':'org_ids'}},'outputMapping':{'answer':'/data'}}
    tool=client.create('TOOL','http-query',config)
    answer=succeeded('http-query-real-request',client.invoke(tool,{'department':'投研/分析 ?','q':'研发 & 风电','user_id':'forged','org_ids':['forged']}))['answer']
    check('http-path-query-json-trusted-identity',answer['department']=='投研/分析 ?' and answer['query']['q']=='研发 & 风电' and answer['body']['user_id']==actor['userId'] and json.loads(answer['query']['org_ids'])==actor['orgIds'] and answer['serverTrace'])
    failed('http-schema-rejects-invalid-input',client.invoke(tool,{'department':12,'q':'synthetic'}),'VALIDATION_FAILED')
    for route,code in [('empty','NO_DATA'),('failure','DOWNSTREAM_UNAVAILABLE'),('invalid-json','DOWNSTREAM_RESPONSE_INVALID'),('slow','TIMEOUT')]:
        probe=client.create('TOOL','http-'+route,{'kind':'HTTP','readOnly':True,'url':'http://127.0.0.1:19090/'+route,'timeoutSeconds':1,'inputSchema':{'type':'object'}})
        failed('http-'+route+'-semantic',client.invoke(probe,{}),code)
    catalog=client.request('GET','/api/java-tools');check('java-maintainer-catalog',any(t.get('handlerId')=='current_identity' and t.get('inputSchema',{}).get('type')=='object' for t in catalog))
    java=client.create('TOOL','java-current-identity',{'kind':'JAVA','handlerId':'current_identity','readOnly':True})
    result=succeeded('java-handler-real-scope',client.invoke(java,{}));check('java-handler-trusted-user',result['userId']==actor['userId'] and result['orgIds']==actor['orgIds'])
    failed('java-handler-rejects-model-identity',client.invoke(java,{'userId':'forged'}),'VALIDATION_FAILED')


def script_capability(client):
    """固定脚本通过真实上传、发布、执行、成果持久化与下载接口验收。"""
    script=client.create('SCRIPT','report-script',publish=False)
    metadata=json.loads((ROOT/'scripts/capabilities/report-metadata.json').read_text())
    version=client.multipart('/api/scripts/'+script['id']+'/versions','report.py',(ROOT/'scripts/capabilities/report.py').read_bytes(),{'metadata':metadata})['version']
    check('script-upload-real-immutable-hash',version['sha256']==hashlib.sha256((ROOT/'scripts/capabilities/report.py').read_bytes()).hexdigest())
    script=client.publish(script)
    result=succeeded('script-real-csv-html-docx',client.invoke(script,{'title':'合成报告 <&>','rows':[{'项目':'风电','数值':'=1+1'},{'项目':'光伏 <&>','数值':20}]}))
    artifacts=result.get('artifacts',[]);check('script-three-persisted-artifacts',len(artifacts)==3)
    for file in artifacts:
        data=client.request('GET','/api/files/'+file['id']+'/download',binary=True);target=OUT/('download-'+file['id']+Path(file['name']).suffix);target.write_bytes(data)
        check('script-download-'+Path(file['name']).suffix,hashlib.sha256(data).hexdigest()==file['sha256'] and len(data)==file['size'])
        if file['name'].endswith('.csv'):check('script-csv-formula-is-text',list(csv.reader(io.StringIO(data.decode('utf-8-sig'))))[1][1]=="'=1+1")
        if file['name'].endswith('.html'):check('script-html-escaped','光伏 &lt;&amp;&gt;' in data.decode())
        if file['name'].endswith('.docx'):
            with zipfile.ZipFile(io.BytesIO(data)) as archive:
                for name in archive.namelist():
                    if name.endswith('.xml') or name.endswith('.rels'):ET.fromstring(archive.read(name))
                check('script-docx-real-ooxml','word/document.xml' in archive.namelist() and '风电' in archive.read('word/document.xml').decode())
    failed('script-schema-before-process',client.invoke(script,{'rows':'invalid'}),'VALIDATION_FAILED')
    wrapper=client.create('TOOL','script-query-wrapper',{'kind':'SCRIPT','readOnly':True,'scriptId':script['id']})
    succeeded('script-tool-bound-published-resource',client.invoke(wrapper,{'title':'绑定脚本合成报告','rows':[]}))
    limited=client.create('SCRIPT','bounded-output',{'timeoutSeconds':8},publish=False)
    client.multipart('/api/scripts/'+limited['id']+'/versions','review_script.py',(FIXTURE/'review_script.py').read_bytes(),{'metadata':{'interpreter':'python3','argumentsSchema':{'type':'object','properties':{'mode':{'type':'string'}}}}})
    limited=client.publish(limited)
    for stream in ('stdout','stderr'):
        start=time.monotonic();events=client.invoke(limited,{'mode':stream});failed('script-'+stream+'-early-output-limit',events,'OUTPUT_LIMIT');check('script-'+stream+'-terminated-before-exit',time.monotonic()-start<3)


def skill_capability(client):
    """完整原包、二进制和文本附属资源保真，并通过原生Harness实际加载。"""
    data=io.BytesIO()
    with zipfile.ZipFile(data,'w',zipfile.ZIP_DEFLATED) as package:
        package.writestr('accept_cap_skill/SKILL.md','---\nname: accept_cap_skill\ndescription: 合成Skill完整资源和原生加载验收\n---\nACCEPT_CAP_SKILL_PRIMARY\n请读取 references/proof.txt 中的合成校验标记。\n')
        package.writestr('accept_cap_skill/references/proof.txt','ACCEPT_CAP_RESOURCE_OK\n仅用于协议验收。\n')
        package.writestr('accept_cap_skill/assets/template.bin',b'\x00\xff\x10ACCEPT_CAP_BINARY\x00')
    original=data.getvalue();(OUT/'synthetic-skill.zip').write_bytes(original)
    skill=client.create('SKILL','complete-native-skill',publish=False)
    imported=client.multipart('/api/skills/import','skill.zip',original,{'metadata':{'resourceId':skill['id']}})
    hashes=imported['version']['hashes'];check('skill-complete-resource-hashes',len(hashes)==3 and hashes['assets/template.bin']==hashlib.sha256(b'\x00\xff\x10ACCEPT_CAP_BINARY\x00').hexdigest())
    skill=client.publish(skill);download=client.request('GET','/api/skills/'+skill['id']+'/package',binary=True)
    check('skill-original-zip-byte-exact',download==original and hashlib.sha256(download).hexdigest()==imported['version']['zipSha256'])
    invalid=io.BytesIO()
    with zipfile.ZipFile(invalid,'w') as package:package.writestr('../outside.txt','synthetic');package.writestr('SKILL.md','bad')
    # 复用multipart构造但捕获明确HTTP拒绝，不把失败包写入资源目录。
    try:client.multipart('/api/skills/import','invalid.zip',invalid.getvalue(),{'metadata':{'resourceId':skill['id']}});check('skill-path-traversal-rejected',False)
    except RuntimeError as error:check('skill-path-traversal-rejected','HTTP 422 code=VALIDATION_FAILED' in str(error))
    # 仅保存显式授权的合成非秘密键，不把任何真实提供商凭证发送给本地fixture。
    client.request('POST','/api/credentials',{'name':'accept.cap.fixture','value':'fixture-only-no-secret'})
    model=client.create('MODEL','native-skill-fixture-model',{'baseUrl':'http://127.0.0.1:19090/v1','model':'fixture-skill','credentialRef':'accept.cap.fixture','capabilities':['CHAT'],'maxTokens':256,'timeoutSeconds':20})
    agent=client.create('AGENT','native-skill-agent',{'modelId':model['id'],'systemPrompt':'请使用原生Skill加载器读取accept_cap_skill的正文和附属资源，再回答校验结果。','maxSteps':6},[skill['id']])
    session=client.request('POST','/api/sessions',{'title':PREFIX+'-native-skill','agentId':agent['id']})
    events=client.request('POST','/api/sessions/'+session['id']+'/runs',{'resourceId':agent['id'],'input':'加载验收Skill并读取其引用资源。','attachmentIds':[],'clientRequestId':str(uuid.uuid4()),'debug':False})
    terms=[e['payload'] for e in events if e.get('type') in ('terminal','run.completed','run.failed','run.cancelled','run.interrupted')];combined=json.dumps(events,ensure_ascii=False)
    check('skill-harness-native-load-completed',bool(terms) and terms[-1].get('status') in ('SUCCEEDED','COMPLETED') and 'ACCEPT_CAP_NATIVE_SKILL_LOADED' in combined,{'eventTypes':[e.get('type') for e in events],'terminal':terms[-1].get('status') if terms else None})


def mcp_capability(client,actor):
    """全部连接均使用官方SDK fixture，真实发现和调用，逐传输核对可信身份。"""
    stdio=client.create('SCRIPT','mcp-managed-stdio',publish=False)
    code=('require('+json.dumps(str(FIXTURE/'mcp_fixture.cjs'))+').stdioMain();\n').encode()
    version=client.multipart('/api/scripts/'+stdio['id']+'/versions','mcp.js',code,{'metadata':{'interpreter':'node','argumentsSchema':{'type':'object'}}})['version']
    client.publish(stdio)
    for transport in ('STREAMABLE_HTTP','SSE','STDIO'):
        destination='env' if transport=='STDIO' else 'header'
        config={'transport':transport,'readOnly':True,'timeoutSeconds':5,'allowedTools':['fixture_echo','fixture_slow','fixture_identity'],'identityMapping':{'userId':{'in':destination,'name':'ACCEPT_CAP_USER' if transport=='STDIO' else 'x-fixture-user'},'orgIds':{'in':destination,'name':'ACCEPT_CAP_ORGS' if transport=='STDIO' else 'x-fixture-orgs'}}}
        if transport=='STDIO':config['scriptVersionId']=version['id']
        else:config['url']='http://127.0.0.1:'+('19092/sse' if transport=='SSE' else '19091/mcp')
        resource=client.create('MCP','mcp-'+transport.lower(),config,publish=False)
        discovered=client.request('POST','/api/mcp-connections/'+resource['id']+'/discover',{})
        check('mcp-'+transport+'-official-discovery',{'fixture_echo','fixture_slow','fixture_identity'}<=set(t['name'] for t in discovered['tools']))
        resource=client.publish(resource)
        result=succeeded('mcp-'+transport+'-real-call',client.invoke(resource,{'toolName':'fixture_echo','arguments':{'value':'合成查询'}}))
        answer=json.loads(result['result']['content'][0]['text']);check('mcp-'+transport+'-result-protocol',answer['echo']=='合成查询' and answer['fixture'] and answer['transport']==transport)
        result=succeeded('mcp-'+transport+'-identity-call',client.invoke(resource,{'toolName':'fixture_identity','arguments':{}}))
        identity=json.loads(result['result']['content'][0]['text'])['identity'];check('mcp-'+transport+'-trusted-identity',identity['userId']==actor['userId'] and json.loads(identity['orgIds'])==actor['orgIds'])
        failed('mcp-'+transport+'-allowlist',client.invoke(resource,{'toolName':'not_allowed','arguments':{}}),'PERMISSION_DENIED')
        failed('mcp-'+transport+'-schema',client.invoke(resource,{'toolName':'fixture_echo','arguments':{'value':123}}),'VALIDATION_FAILED')
        current=client.request('GET','/api/resources/'+resource['id']);config=current['config'];config['timeoutSeconds']=1
        client.request('PUT','/api/resources/'+resource['id'],{'config':config});resource=client.publish(resource)
        failed('mcp-'+transport+'-timeout',client.invoke(resource,{'toolName':'fixture_slow','arguments':{'milliseconds':5000}}),'TIMEOUT')


def model_capability(client,real,native_only=False,speech_only=False):
    """模型协议fixture与真实六能力分别验收，语音使用同次合成的真实短句。"""
    if not real:
        config={'baseUrl':'http://127.0.0.1:19090/v1','model':'fixture-six-capabilities','capabilities':['CHAT','VISION','EMBEDDING','RERANK','ASR','TTS'],'rerankProtocol':'COHERE','timeoutSeconds':15,'maxTokens':32}
        model=client.create('MODEL','fixture-six-capabilities',config)
        events=client.request('POST','/api/models/'+model['id']+'/check',{})
        succeeded('fixture-six-model-protocols-streamed',events)
        completed={p.get('capability') for p in payloads(events) if p.get('status')=='PASSED'}
        check('fixture-six-capabilities-reported',completed==set(config['capabilities']),{'passedCapabilities':sorted(completed),'kind':'protocol-fixture'})
        for payload in payloads(events):
            if payload.get('capability')=='TTS' and payload.get('status')=='PASSED':
                file=payload['result']['file'];audio=client.request('GET','/api/files/'+file['id']+'/download',binary=True);(OUT/'fixture-tts.mp3').write_bytes(audio)
                check('fixture-tts-real-audio-bytes',len(audio)>1000 and audio[:2] in (b'\xff\xf3',b'\xff\xfb',b'\xff\xf2') and file['sha256']==hashlib.sha256(audio).hexdigest())
        tei=client.create('MODEL','fixture-tei-rerank',{**config,'capabilities':['RERANK'],'rerankProtocol':'TEI'})
        succeeded('fixture-tei-rerank-native-array',client.request('POST','/api/models/'+tei['id']+'/check',{}))
        return
    dashscope={'credentialRef':'FILE:model.embedding.apiKey','timeoutSeconds':90}
    for suffix,config in [('real-chat',{'baseUrl':'https://aiapi.sec.com.cn/ms-p56hcv4q','chatPath':'/v1/chat/completions','model':'DeepSeek-V4-FLASH','credentialRef':'FILE:model.chat.apiKey','capabilities':['CHAT'],'maxTokens':32,'timeoutSeconds':90}),('real-embedding',{**dashscope,'baseUrl':'https://dashscope.aliyuncs.com/compatible-mode/v1','model':'text-embedding-v3','capabilities':['EMBEDDING']}),('real-vision',{**dashscope,'baseUrl':'https://dashscope.aliyuncs.com/compatible-mode/v1','model':'qwen3-vl-plus','capabilities':['VISION'],'maxTokens':64}),('real-rerank',{**dashscope,'baseUrl':'https://dashscope.aliyuncs.com/api/v1','model':'gte-rerank-v2','capabilities':['RERANK'],'rerankProtocol':'DASHSCOPE'})]:
        if speech_only:continue
        if native_only and suffix in ('real-chat','real-embedding'):continue
        model=client.create('MODEL',suffix,config)
        events=client.request('POST','/api/models/'+model['id']+'/check',{});succeeded(suffix+'-provider-through-platform',events)
        passed=[p for p in payloads(events) if p.get('status')=='PASSED']
        delta_chars=sum(len(p.get('delta','')) for p in payloads(events));capability=config['capabilities'][0]
        check(suffix+'-real-provider-reported',len(passed)==1 and (delta_chars>0 if capability in ('CHAT','VISION') else bool(passed[0].get('result',{}).get('results')) if capability=='RERANK' else True),{'kind':'real-provider','capability':capability,'dimensions':passed[0].get('result',{}).get('dimensions') if passed else None,'streamedDeltaChars':delta_chars,'modelId':model['id']})
    tts=client.create('MODEL','real-tts',{**dashscope,'baseUrl':'https://dashscope.aliyuncs.com/api/v1','model':'qwen3-tts-flash','capabilities':['TTS'],'ttsProtocol':'DASHSCOPE','voice':'Cherry'})
    result=succeeded('real-tts-provider-through-platform',client.request('POST','/api/voice/synthesize',{'modelId':tts['id'],'text':'能力验收。','voice':'Cherry'}))
    file=result['file'];audio=client.request('GET','/api/files/'+file['id']+'/download',binary=True);audio_path=OUT/'real-tts.wav';audio_path.write_bytes(audio)
    with wave.open(io.BytesIO(audio),'rb') as reader:
        frames=reader.readframes(reader.getnframes());duration=len(frames)/reader.getframerate()/reader.getnchannels()/reader.getsampwidth()
    check('real-tts-platform-persisted-audio',len(audio)>1000 and audio[:4]==b'RIFF' and file['sha256']==hashlib.sha256(audio).hexdigest() and duration>0,{'kind':'real-provider','capability':'TTS','fileId':file['id'],'bytes':len(audio),'sha256':file['sha256'],'durationSeconds':round(duration,3),'audioPath':str(audio_path),'modelId':tts['id'],'voice':'Cherry'})
    check('real-tts-only-platform-file-reference',set(result)=={'file','mimeType'} and 'dashscope-result' not in json.dumps(result),{'fileId':file['id']})
    asr=client.create('MODEL','real-asr',{**dashscope,'baseUrl':'https://dashscope.aliyuncs.com/compatible-mode/v1','model':'qwen3-asr-flash','capabilities':['ASR'],'asrProtocol':'DASHSCOPE_CHAT_AUDIO','maxTokens':64})
    events=client.multipart('/api/voice/transcribe','synthetic-phrase.wav',audio,{'modelId':asr['id']},'audio/wav');succeeded('real-asr-provider-through-platform',events)
    chunks=payloads(events);text=''.join(p.get('delta',p.get('text','')) for p in chunks)
    check('real-asr-recognized-synthetic-phrase-streamed',all(p.get('partial') is True for p in chunks) and '能力' in text,{'kind':'real-provider','capability':'ASR','modelId':asr['id'],'chunks':len(chunks),'nonemptyChunks':sum(bool(p.get('delta')) for p in chunks),'recognizedSyntheticPhrase':True})


def tts_audio_integrity(client):
    """200响应的损坏音频不能发布文件或结算成功；正常WAV/MP3与提供商流头继续可用。"""
    client.request('POST','/api/credentials',{'name':'accept.cap.fixture','value':'fixture-only-no-secret'})
    for kind in ('invalid-text','truncated-wav','truncated-mp3','valid-wav','valid-mp3','dashscope-stream-wav'):
        config={'baseUrl':'http://127.0.0.1:19093/v1','model':kind,'capabilities':['TTS'],'timeoutSeconds':10}
        if kind=='dashscope-stream-wav':config.update({'ttsProtocol':'DASHSCOPE','credentialRef':'accept.cap.fixture'})
        model=client.create('MODEL','audio-'+kind,config)
        events=client.request('POST','/api/voice/synthesize',{'modelId':model['id'],'text':'合成格式检查','voice':'Cherry'});run_id=events[0]['runId']
        if kind in ('invalid-text','truncated-wav','truncated-mp3'):
            failed('tts-'+kind+'-MODEL_OUTPUT_INVALID',events,'MODEL_OUTPUT_INVALID')
            files=client.request('GET','/api/files');ledger=client.request('GET','/api/operations/usage');calls=[u for u in ledger if u.get('runId')==run_id]
            check('tts-'+kind+'-no-file-no-success',not payloads(events) and not any(f.get('runId')==run_id for f in files) and len(calls)==1 and calls[0].get('outcome')=='FAILED',{'runId':run_id,'outcomes':[u.get('outcome') for u in calls]})
        else:
            result=succeeded('tts-'+kind+'-valid-audio',events);file=result['file'];data=client.request('GET','/api/files/'+file['id']+'/download',binary=True)
            check('tts-'+kind+'-persisted-hash',file['sha256']==hashlib.sha256(data).hexdigest())
            if kind=='dashscope-stream-wav':
                headers=json.loads((FIXTURE/'tts-download-headers.json').read_text())
                check('tts-dashscope-stream-header-normalized-no-credential',int.from_bytes(data[4:8],'little')==len(data)-8 and int.from_bytes(data[40:44],'little')==len(data)-44 and headers['authorizationPresent'] is False)


def main():
    """只有主代理确认后端就绪后运行；每组失败保留真实证据并继续独立组。"""
    parser=argparse.ArgumentParser();parser.add_argument('--group',choices=['all','http','scripts','skills','mcp','model-fixture','model-real','model-native','model-speech','model-audio'],default='all');args=parser.parse_args()
    # 固定本轮验收的维护源码和构建包摘要，供主代理与启动记录交叉核对。
    for path in [*sorted((ROOT/'server/src/main/java/com/shenzhenenergy/newplatform/capabilities').glob('*.java')),ROOT/'server/target/newplatform-server-1.0.0.jar',Path(__file__).resolve()]:
        if not path.is_file():continue
        digest=hashlib.sha256()
        with path.open('rb') as stream:
            for chunk in iter(lambda:stream.read(1024*1024),b''):digest.update(chunk)
        CODE_STATE[str(path.relative_to(ROOT))]=digest.hexdigest()
    save();client=Client('http://127.0.0.1:18080');actor=client.login()
    groups={'http':lambda:http_and_java(client,actor),'scripts':lambda:script_capability(client),'skills':lambda:skill_capability(client),'mcp':lambda:mcp_capability(client,actor),'model-fixture':lambda:model_capability(client,False),'model-real':lambda:model_capability(client,True)}
    if args.group=='model-native':groups={'model-native':lambda:model_capability(client,True,True)}
    if args.group=='model-speech':groups={'model-speech':lambda:model_capability(client,True,speech_only=True)}
    if args.group=='model-audio':groups={'model-audio':lambda:tts_audio_integrity(client)}
    for name,action in groups.items():
        if args.group not in ('all',name):continue
        try:action()
        except Exception as error:
            if not CHECKS or CHECKS[-1]['status']!='FAIL':CHECKS.append({'name':name+'-execution','status':'FAIL','details':{'errorType':type(error).__name__,'reason':str(error)}})
            print('GROUP_FAILED '+name+' '+type(error).__name__+' '+str(error),flush=True);save()
    save();failed_count=sum(c['status']=='FAIL' for c in CHECKS)
    print('CAPABILITY_API_ACCEPTANCE_'+('FAILED' if failed_count else 'PASSED')+': checks='+str(len(CHECKS))+', failed='+str(failed_count)+', evidence='+str(OUT),flush=True)
    return 1 if failed_count else 0


if __name__=='__main__':raise SystemExit(main())
