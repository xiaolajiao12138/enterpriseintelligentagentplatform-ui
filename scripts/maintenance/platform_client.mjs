// 平台维护脚本复用同源API；Cookie只保存在内存，证据不包含凭证或模型正文。
import assert from 'node:assert/strict'

export class PlatformClient {
  /** 创建独立维护身份客户端，仅连接本任务后端。 */
  constructor(userId='admin'){this.userId=userId;this.cookie='';this.base='http://127.0.0.1:18080/api';this.requests=[]}
  /** 请求JSON、上传或SSE；只记录状态及事件类型，返回值供内存断言使用。 */
  async request(route,method='GET',body,expected=[200]){
    assert.ok(route.startsWith('/')&&!route.startsWith('//'))
    assert.ok(!route.includes('c2a7d1ed-0538-4aee-bbe5-8b067f2779ba'),'保护原用户会话')
    const headers={},form=body instanceof FormData
    if(this.cookie)headers.cookie=this.cookie
    if(body!==undefined&&!form)headers['content-type']='application/json'
    const started=Date.now(),response=await fetch(this.base+route,{method,headers,body:body===undefined?undefined:form?body:JSON.stringify(body),signal:AbortSignal.timeout(240000)})
    const cookie=response.headers.get('set-cookie');if(cookie)this.cookie=cookie.split(';')[0]
    const record={route,method,status:response.status};this.requests.push(record)
    if(!expected.includes(response.status)){
      let code='UNKNOWN';try{code=(await response.json()).code||code}catch{}
      throw new Error(`${method} ${route} HTTP ${response.status} ${code}`)
    }
    if(response.headers.get('content-type')?.includes('text/event-stream')){
      record.events=[];const events=[];let buffer='';const decoder=new TextDecoder()
      for await(const chunk of response.body){buffer+=decoder.decode(chunk,{stream:true});let end
        while((end=buffer.indexOf('\n'))>=0){const line=buffer.slice(0,end).replace(/\r$/,'');buffer=buffer.slice(end+1);if(line.startsWith('data:')){const raw=line.slice(5).trim();if(!raw||raw==='[DONE]')continue;const event=JSON.parse(raw);events.push(event);record.events.push({type:event.type,status:event.payload?.status,code:event.payload?.code,toolName:event.payload?.toolName||event.payload?.name,arrivalMs:Date.now()-started})}}
      }
      record.durationMs=Date.now()-started;return events
    }
    record.durationMs=Date.now()-started
    const text=await response.text();return text?JSON.parse(text):undefined
  }
  /** 登录指定的现有mock身份，不持久化登录令牌。 */
  async login(){const actor=await this.request('/auth/login','POST',{userId:this.userId});assert.equal(actor.userId,this.userId);return actor}
  /** 撤销本脚本自己的登录会话。 */
  async logout(){if(this.cookie){await this.request('/auth/logout','POST');this.cookie=''}}
  /** 上传固定本地文件并传入JSON元数据，不接受远程代码来源。 */
  async multipart(route,filename,content,metadata,mime='application/octet-stream'){
    const form=new FormData();form.set('file',new Blob([content],{type:mime}),filename);form.set('metadata',JSON.stringify(metadata));return this.request(route,'POST',form)
  }
}

/** 要求实际执行成功终态，拒绝把受理或空结果当成可用。 */
export function capabilityResult(events){assert.ok(!events.some(event=>event.type==='failure'),JSON.stringify(events.filter(event=>event.type==='failure').map(event=>({type:event.type,code:event.payload?.code,message:event.payload?.message}))));assert.equal(events.filter(event=>event.type==='terminal').at(-1)?.payload?.status,'SUCCEEDED');return events.findLast(event=>event.type==='capability.result')?.payload}
