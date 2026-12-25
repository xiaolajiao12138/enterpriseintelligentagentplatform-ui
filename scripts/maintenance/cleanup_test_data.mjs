// 按已存在的精确清单直接清理测试数据；不再盘点、备份或运行验收。
import fs from 'node:fs'
import path from 'node:path'
import assert from 'node:assert/strict'
import {execFileSync} from 'node:child_process'
import {PlatformClient} from './platform_client.mjs'

const root=path.resolve(import.meta.dirname,'../..'),out=path.join(root,'evidence/usable-resources')
const resources=JSON.parse(fs.readFileSync(path.join(out,'inventory/resource-candidates.json'),'utf8'))
const metadata=JSON.parse(fs.readFileSync(path.join(out,'inventory/nonasset-candidates.json'),'utf8'))
const rows=metadata.confirmedCandidates,protectedIds=new Set(resources.protectedIds)
const report={status:'RUNNING',deleted:[],alreadyDeleted:[],failed:[],metadata:[]},clients=new Map()
const save=()=>fs.writeFileSync(path.join(out,'cleanup-result.json'),JSON.stringify(report,null,2)+'\n')
const selected=entity=>rows.filter(row=>row.entity===entity)

/** 按记录所属用户调用既有平台API，不改变原有身份权限边界。 */
async function actor(id='admin'){if(!clients.has(id)){const client=new PlatformClient(id);await client.login();clients.set(id,client)}return clients.get(id)}
/** 删除已经确定来源的业务对象；已删除对象直接跳过，其他失败如实记录。 */
async function remove(entity,row,route,user='admin'){
  assert.ok(!protectedIds.has(row.id)&&row.id!==metadata.protectedSessionId,'禁止清理保护对象')
  if(row.statusCd==='DELETED'){report.alreadyDeleted.push({entity,id:row.id});return}
  try{const client=await actor(user);const response=await client.request(route,'DELETE',undefined,[200,404]);const record=client.requests.at(-1);report[record.status===404?'alreadyDeleted':'deleted'].push({entity,id:row.id,...(response?.retainedForReferences?{retainedForReferences:true}:{})})}
  catch(error){report.failed.push({entity,id:row.id,error:error.message})}
  save()
}

/** 仅将白名单实体的精确ID带入运维SQL；不触碰审计、用量、消息或旧平台。 */
function ids(entity){const values=selected(entity).map(row=>row.id);for(const id of values)assert.match(id,/^[A-Za-z0-9_.:-]+$/);return values.length?values.map(id=>"'"+id+"'").join(','):"NULL"}
function update(table,condition,extra=''){
  return `WITH changed AS (UPDATE newplatform.${table} SET status_cd='DELETED',row_version=row_version+1,updated_at=CURRENT_TIMESTAMP${extra} WHERE status_cd='VALID' AND (${condition}) RETURNING 1) SELECT '${table}',count(*) FROM changed;\n`
}

if(!process.argv.includes('--apply')){console.log('仅支持按已有清单清理，执行请传--apply');process.exit(0)}
try{
  // 先停止计划，删除会话入口会由平台自行取消未完成Run。
  for(const row of selected('auto_schedule'))await remove('auto_schedule',row,'/schedules/'+row.id,row.owner)
  console.log('TEST_SCHEDULES_REMOVED')
  for(const row of selected('chat_session'))await remove('chat_session',row,'/sessions/'+row.id,row.owner)
  // 文档删除调用平台持久补偿任务清理向量，不直接修改外部索引。
  for(const row of selected('kb_document'))await remove('kb_document',row,'/knowledge-spaces/'+row.resourceId+'/documents/'+row.id)
  for(const row of selected('file_object'))await remove('file_object',row,'/files/'+row.id,row.owner)
  for(const row of selected('auth_resource_bundle'))await remove('auth_resource_bundle',row,'/resource-bundles/'+row.id)
  for(const row of selected('open_api_key'))await remove('open_api_key',row,'/api-keys/'+row.id)
  for(const row of resources.candidates)await remove('asset_resource',row,'/resources/'+row.id)
  // 无删除API的测试账号、额度规则与已撤销Key元数据使用精确ID逻辑清理。
  const users=ids('iam_user'),orgs=ids('iam_org'),keys=ids('open_api_key'),quotas=ids('meter_quota_rule')
  for(const id of ['admin','alice','bob','carol','builder','group','company-a','dept-a','company-b','dept-b'])assert.ok(!selected('iam_user').concat(selected('iam_org')).some(row=>row.id===id))
  let sql='BEGIN;\nSET LOCAL statement_timeout=30000;\n'
  sql+=update('meter_quota_rule',`id IN (${quotas})`,',enabled=FALSE')
  sql+=update('open_api_key_scope',`key_id IN (${keys})`)
  sql+=update('open_api_key_bundle',`key_id IN (${keys})`)
  sql+=update('open_api_key',`id IN (${keys})`,',enabled=FALSE,revoked_at=COALESCE(revoked_at,CURRENT_TIMESTAMP)')
  sql+=update('iam_login_session',`user_id IN (${users})`)
  sql+=update('iam_user_role',`user_id IN (${users})`)
  sql+=update('iam_user_org',`user_id IN (${users})`)
  sql+=update('iam_user',`id IN (${users})`,',enabled=FALSE')
  sql+=update('iam_org',`id IN (${orgs})`)
  sql+=update('iam_principal',`id IN (${users}) OR id IN (SELECT principal_id FROM newplatform.open_api_key WHERE id IN (${keys}))`)
  sql+='COMMIT;\n'
  report.metadata=execFileSync('docker',['exec','-i','newplatform-pg924','psql','-X','-U','postgres','-d','postgres','-At','-v','ON_ERROR_STOP=1'],{input:sql,encoding:'utf8',timeout:60000}).trim().split('\n').filter(line=>line.includes('|'))
  report.status=report.failed.length?'PARTIAL':'COMPLETED';save()
  console.log(JSON.stringify({marker:'TEST_DATA_CLEANUP_FINISHED',status:report.status,deleted:report.deleted.length,alreadyDeleted:report.alreadyDeleted.length,failed:report.failed.length,metadata:report.metadata}))
}catch(error){report.status='FAILED';report.error=error.message;save();console.error(error.message);process.exitCode=1}
finally{for(const client of clients.values())await client.logout().catch(()=>{})}
