// 任务自有的合成接口与构建产物预览；不连接业务后端、不保存真实凭证。
import {createServer} from 'node:http'
import {readFile} from 'node:fs/promises'
import {extname, resolve} from 'node:path'

const root=resolve('web/dist'), at=new Date().toISOString()
let connectors = [{
 id: 'investment',
 code: 'investment',
 name: '投资管理系统',
 enabled: true,
 version: 1,
 verifyUrl: 'https://gims.example.invalid/internal/sso/agent/verify-ticket',
 timeoutSeconds: 10,
 organizationBindingMode: 'EXISTING_ORG',
 rootOrgId: 'synthetic-root',
 rootOrgName: '合成集团组织'
}]
let entries=[{id:'investment',connectorId:'investment',enabled:true,version:1,credentialLocation:'QUERY',credentialName:'ticket',defaultTarget:'/workbench',targetAllowlist:['/workbench','/agents/*']}]
const organizations=[{id:'synthetic-root',name:'合成集团组织',parentId:'',type:'COMPANY',enabled:true,path:[{id:'synthetic-root',name:'合成集团组织'}],hasChildren:false}]
const events=[{id:'synthetic-event',createdAt:at,connectorId:'investment',entryCode:'investment',userId:'synthetic-user',outcome:'SUCCESS',errorCode:'',durationMs:35,requestId:'synthetic-request',traceId:'synthetic-trace'}]
const changes=[{id:'synthetic-change',createdAt:at,actorId:'synthetic-admin',entityType:'CONNECTOR',entityId:'investment',before:{enabled:false},after:{enabled:true}}]
const actor={userId:'synthetic-admin',displayName:'合成管理员',orgIds:[],roles:[],capabilities:[],platformAdmin:true,roleNames:{},apiKeyId:'',requestId:''}
const server=createServer(async(req,res)=>{
 try{
  const url=new URL(req.url,'http://localhost'), path=url.pathname
  const json=(value,status=200)=>{res.writeHead(status,{'Content-Type':'application/json'});res.end(JSON.stringify(value))}
  if(path.startsWith('/api/')){
   let mode={};try{mode=JSON.parse(await readFile(resolve('.cache/external-auth-preview-mode.json'),'utf8'))}catch{}
   if(mode.delay&&path.startsWith('/api/admin/auth/'))await new Promise(r=>setTimeout(r,mode.delay))
   if(mode.error&&path.startsWith('/api/admin/auth/'))return json({code:'SYNTHETIC_FAILURE',message:'合成接口暂不可用',traceId:'synthetic-trace'},503)
   if(path==='/api/auth/me')return json({...actor,platformAdmin:!mode.member})
   if(path==='/api/navigation')return json({catalog:[{id:'auth-integrations',to:'/auth-integrations',label:'认证接入管理',icon:'ShieldCheck',groupId:'management',groupLabel:'管理与服务'}],menuIds:['auth-integrations']})
   if (path === '/api/admin/auth/metadata') return json({
    businessSystems: [{
     id: 'investment',
     name: '投资管理系统'
    }, {id: 'other', name: '合成待接入系统'}].map(item => ({
     ...item,
     configured: connectors.some(c => c.id === item.id)
    })), protocol: 'TICKET_VERIFY'
   })
   if(path==='/api/identity/organizations/lookup')return json(organizations)
   const paged=items=>({items,total:items.length,page:1,pageSize:20,totalPages:1})
   if(path==='/api/identity/organizations')return json(paged(organizations))
   if (path === '/api/admin/auth/root-organizations') return json(paged(organizations.filter(item => !item.parentId && (!url.searchParams.get('q') || (item.name + ' ' + item.id).includes(url.searchParams.get('q')))).map(({
                                                                                                                                                                                                                              id,
                                                                                                                                                                                                                              name
                                                                                                                                                                                                                             }) => ({
    id,
    name
   }))))
   if(req.method==='PUT'){
    const buffers=[];for await(const chunk of req)buffers.push(chunk);const body=JSON.parse(Buffer.concat(buffers).toString())
    if(mode.saveError)return json({code:'VALIDATION_FAILED',message:'合成保存失败，请检查配置',traceId:'synthetic-trace'},400)
    const target=path.includes('/connectors/')?connectors:entries;const index=target.findIndex(item=>item.id===body.id);body.version=(body.version||0)+1
    if(index>=0)target[index]=body;else target.push(body);return json(body)
   }
   if(path==='/api/admin/auth/connectors')return json(paged(connectors))
   if(path==='/api/admin/auth/entries')return json(paged(entries))
   if(path==='/api/admin/auth/login-events')return json(paged(events))
   if(path==='/api/admin/auth/config-events')return json(paged(changes))
   return json({code:'SYNTHETIC_NOT_FOUND',message:'合成路由不存在'},404)
  }
  let file=resolve(root,`.${decodeURIComponent(path)}`)
  if(!file.startsWith(root+'/'))file=resolve(root,'index.html')
  let bytes;try{bytes=await readFile(file)}catch{file=resolve(root,'index.html');bytes=await readFile(file)}
  res.writeHead(200,{'Content-Type':({'.html':'text/html','.js':'application/javascript','.css':'text/css','.svg':'image/svg+xml'}[extname(file)]||'application/octet-stream')});res.end(bytes)
 }catch{res.writeHead(500);res.end('synthetic fixture error')}
})
server.listen(0,'127.0.0.1',()=>console.log(`EXTERNAL_AUTH_PREVIEW http://127.0.0.1:${server.address().port}/auth-integrations`))
