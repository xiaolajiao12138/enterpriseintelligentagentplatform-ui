#!/usr/bin/env python3
"""低量合成探测已授权DashScope凭证的原生重排与语音协议，只保存状态与能力元信息。"""
from pathlib import Path
import base64
import hashlib
import json
import urllib.error
import urllib.parse
import urllib.request

ROOT=Path(__file__).resolve().parents[3]
OUT=ROOT/'evidence/acceptance/capabilities/provider-protocols'


def request(url,body,key):
    """秘密只从内存进入Authorization，远端响应及音频签名URL不打印、不保存。"""
    message=urllib.request.Request(url,data=json.dumps(body,ensure_ascii=False).encode(),headers={'Authorization':'Bearer '+key,'Content-Type':'application/json'},method='POST')
    try:
        with urllib.request.urlopen(message,timeout=60) as response:return response.code,json.load(response)
    except urllib.error.HTTPError as error:
        try:value=json.load(error)
        except Exception:value={}
        return error.code,{'code':value.get('code',value.get('error',{}).get('code','UNKNOWN'))}


def main():
    """每种能力最多一条合成调用；本探测不等于平台已支持提供商原生协议。"""
    OUT.mkdir(parents=True,exist_ok=True)
    values=json.loads((ROOT/'runtime/config/discovered-secrets.json').read_text())
    key=values.get('credentials',values)['model.embedding.apiKey'];report=[]
    status,response=request('https://dashscope.aliyuncs.com/api/v1/services/rerank/text-rerank/text-rerank',{'model':'gte-rerank-v2','input':{'query':'风电','documents':['风力发电','会议纪要']},'parameters':{'top_n':1,'return_documents':False}},key)
    rows=response.get('output',{}).get('results',[])
    report.append({'capability':'RERANK','model':'gte-rerank-v2','status':status,'success':status==200 and bool(rows),'results':len(rows),'providerCode':response.get('code'),'platformProtocol':'requires DASHSCOPE native output.results adapter'})
    (OUT/'result.json').write_text(json.dumps({'source':'real-provider-direct-low-volume','platformVerified':False,'checks':report},ensure_ascii=False,indent=2)+'\n')
    status,response=request('https://dashscope.aliyuncs.com/api/v1/services/aigc/multimodal-generation/generation',{'model':'qwen3-tts-flash','input':{'text':'能力验收。','voice':'Cherry','language_type':'Chinese'}},key)
    audio_url=response.get('output',{}).get('audio',{}).get('url');audio=None
    summary={'capability':'TTS','model':'qwen3-tts-flash','status':status,'success':status==200 and bool(audio_url),'providerCode':response.get('code'),'platformProtocol':'requires DASHSCOPE native audio URL adapter'}
    report.append(summary)
    (OUT/'result.json').write_text(json.dumps({'source':'real-provider-direct-low-volume','platformVerified':False,'checks':report},ensure_ascii=False,indent=2)+'\n')
    if status==200 and audio_url:
        # 下载提供商对本次合成音频返回的URL；不转发Authorization，也不记录签名URL。
        with urllib.request.urlopen(audio_url,timeout=60) as response:audio=response.read(4*1024*1024)
        (OUT/'real-tts.wav').write_bytes(audio);summary.update({'audioBytes':len(audio),'audioSha256':hashlib.sha256(audio).hexdigest(),'waveHeader':audio[:4]==b'RIFF'})
    if audio:
        status,response=request('https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions',{'model':'qwen3-asr-flash','messages':[{'role':'user','content':[{'type':'input_audio','input_audio':{'data':'data:audio/wav;base64,'+base64.b64encode(audio).decode(),'format':'wav'}}]}],'stream':False},key)
        choices=response.get('choices',[]);text=choices[0].get('message',{}).get('content','') if choices else ''
        report.append({'capability':'ASR','model':'qwen3-asr-flash','status':status,'success':status==200 and bool(text),'recognizedSyntheticPhrase':'能力' in str(text),'providerCode':response.get('code'),'platformProtocol':'requires OpenAI chat input_audio adapter, current platform uses multipart transcriptions'})
    else:report.append({'capability':'ASR','success':False,'notExecuted':'TTS未提供合成语音，避免用静音冒充识别效果'})
    (OUT/'result.json').write_text(json.dumps({'source':'real-provider-direct-low-volume','platformVerified':False,'checks':report},ensure_ascii=False,indent=2)+'\n')
    for value in report:print(json.dumps(value,ensure_ascii=False))
    print('CAPABILITY_PROVIDER_PROTOCOL_PROBE_COMPLETED')
    return 0 if len(report)==3 and all(value.get('success') for value in report) else 1


if __name__=='__main__':raise SystemExit(main())
