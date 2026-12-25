// 导入维护人员编写的真实业务工具与Skill，通过原平台版本发布，不写通用表或伪造执行结果。
import fs from 'node:fs'
import path from 'node:path'
import assert from 'node:assert/strict'
import {execFileSync} from 'node:child_process'
import {createHash} from 'node:crypto'
import {PlatformClient} from './platform_client.mjs'

const root=path.resolve(import.meta.dirname,'../..'),out=path.join(root,'evidence/usable-resources')
fs.mkdirSync(out,{recursive:true})
const statePath=path.join(out,'created-resources.json'),state=fs.existsSync(statePath)?JSON.parse(fs.readFileSync(statePath,'utf8')):{resources:{},versions:{},checks:[]}
const client=new PlatformClient()
// 原子保存导入状态；响应丢失时按唯一业务名称恢复，不重复新增同名资源。
function save(){const temporary=statePath+'.tmp';fs.writeFileSync(temporary,JSON.stringify(state,null,2)+'\n');fs.renameSync(temporary,statePath)}
async function resource(key,type,name,description,config={},bindings=[],publish=true){
  if(!state.resources[key]){const matches=(await client.request('/resources?action=VIEW')).filter(row=>row.type===type&&row.name===name);assert.ok(matches.length<=1,'存在同名资源，停止重复导入');if(matches.length)assert.equal(matches[0].description,description,'同名资源不属于本次导入');const row=matches[0]||await client.request('/resources','POST',{type,name,description,config,explicitBindings:bindings,ownerOrgId:'group',category:'业务应用',tags:type==='AGENT'?['业务助手']:[],emoji:({AGENT:'✨',TOOL:'🔧',SKILL:'📘',SCRIPT:'🧮',MODEL:'🧠'})[type]});state.resources[key]={id:row.id,type,name};save()}
  let row=await client.request('/resources/'+state.resources[key].id);assert.equal(row.name,name,'资源已被编辑时停止自动覆盖')
  if(publish&&row.publishedVersion<1)row=await client.request('/resources/'+row.id+'/publish','POST',{})
  state.resources[key].publishedVersion=row.publishedVersion;save();return row
}
async function script(key,name,description,filename,schema){
  let row=await resource(key,'SCRIPT',name,description,{timeoutSeconds:15},[],false)
  const bytes=fs.readFileSync(path.join(root,'business-tools',filename)),sha=createHash('sha256').update(bytes).digest('hex')
  if(!state.versions[key]){const imported=await client.multipart('/scripts/'+row.id+'/versions',filename,bytes,{interpreter:'python3',argumentsSchema:schema,argumentOrder:[]});state.versions[key]={id:imported.version.id,sha256:sha};save()}
  assert.equal(state.versions[key].sha256,sha,'脚本已修改，需显式维护新发布版本')
  row=await client.request('/resources/'+row.id);if(row.publishedVersion<1)row=await client.request('/resources/'+row.id+'/publish','POST',{})
  state.resources[key].publishedVersion=row.publishedVersion;save();return row
}
async function skill(key,name,description,directory){
  const row=await resource(key,'SKILL',name,description,{},[],false)
  if(!state.versions[key]){
    const packages=path.join(out,'packages');fs.mkdirSync(packages,{recursive:true})
    const zip=path.join(packages,directory+'.zip')
    execFileSync('/usr/bin/python3',['-m','zipfile','-c',zip,'SKILL.md','references'],{cwd:path.join(root,'business-skills',directory),env:{...process.env,PYTHONDONTWRITEBYTECODE:'1'}})
    const imported=await client.multipart('/skills/import',directory+'.zip',fs.readFileSync(zip),{resourceId:row.id},'application/zip')
    state.versions[key]={id:imported.version.id,sha256:imported.version.zipSha256};save()
  }
  const current=await client.request('/resources/'+row.id);if(current.publishedVersion<1)await client.request('/resources/'+row.id+'/publish','POST',{})
  state.resources[key].publishedVersion=1;save();return row
}

if(!process.argv.includes('--apply')){console.log('计划：发布1个真实聊天模型、2个计算脚本、3个工具、3个Skill、4个智能体，以及一个集团USE资源包。执行需传--apply。');process.exit(0)}
try{
  await client.login()
  const schemas=JSON.parse(fs.readFileSync(path.join(root,'business-tools/schemas.json'),'utf8'))
  assert.ok(schemas.energy_metrics&&schemas.investment_analysis,'缺少已审查业务参数Schema')
  const existingModel=await client.request('/resources/0d082793-aa86-4284-b830-78a0f5eafcb5')
  const model=await resource('chatModel','MODEL','集团业务对话 · DeepSeek V4','面向投资测算、能源分析与会议整理的真实对话模型。',{...existingModel.config,maxTokens:4096,temperature:0.15,timeoutSeconds:180})
  const energyScript=await script('energyScript','能源指标计算脚本','按用户输入真实计算发电量、容量因子、碳排与能量单位转换。','energy_metrics.py',schemas.energy_metrics)
  const investmentScript=await script('investmentScript','项目现金流计算脚本','采用年末现金流口径计算NPV、IRR和投资回收期，不依赖外部服务。','investment_analysis.py',schemas.investment_analysis)
  const energy=await resource('energyTool','TOOL','能源指标计算','计算发电量、容量因子、碳排和能量单位换算；operation为generation/capacity_factor/emissions/convert，碳因子必须由用户提供。',{kind:'SCRIPT',readOnly:true,scriptId:energyScript.id,timeoutSeconds:15})
  const investment=await resource('investmentTool','TOOL','投资现金流测算','输入initial_investment、annual_cash_flows、discount_rate(小数)，可选salvage_value、unit，返回NPV、可判定的IRR、回收期和分期折现。',{kind:'SCRIPT',readOnly:true,scriptId:investmentScript.id,timeoutSeconds:15})
  const identity=await resource('identityTool','TOOL','当前用户与组织查询','读取当前调用者的真实用户标识、组织与角色，不接受模型指定其他身份。',{kind:'JAVA',handlerId:'current_identity',readOnly:true})
  const energySkill=await skill('energySkill','能源经营分析','补齐单位和统计口径，调用真实能源指标工具，并解释计算结果与数据缺口。','energy-analysis')
  const investmentSkill=await skill('investmentSkill','项目投资分析','基于用户现金流调用真实测算，说明投资假设、NPV、IRR及回收期。','investment-analysis')
  const meetingSkill=await skill('meetingSkill','会议纪要整理','根据用户提供的会议材料整理摘要、决议、行动项与待确认问题，不编造人员和期限。','meeting-minutes')
  const common='你是深圳能源集团业务助手。只将用户材料和真实工具结果作为事实，未接入企业业务数据库，不编造项目编码、实时经营数据或已完成的业务操作。回答使用简洁中文。使用已绑定Skill时先通过原生load_skill_through_path加载完整Skill ID，按其规则处理。涉及数据不足时明确需要补充的字段；不得把示例数字当成真实项目数据。'
  const investmentAgent=await resource('investmentAgent','AGENT','项目投资测算助手','分析项目现金流，计算净现值、内部收益率和投资回收期。',{agentRole:'SUB',modelId:model.id,maxSteps:12,systemPrompt:common+' 你专门处理项目投资测算。涉及定量结论时必须实际调用“投资现金流测算”工具，优先使用TOOL资源，不以心算替代。贴现率10%须转换为0.1，金额单位保持一致，未明确现金流时先追问。展示采用的参数和工具计算值，并说明残值与回收期口径。'},[investment.id,investmentSkill.id])
  const energyAgent=await resource('energyAgent','AGENT','能源指标分析助手','计算发电量、容量因子、减排量并转换能量单位。',{agentRole:'SUB',modelId:model.id,maxSteps:12,systemPrompt:common+' 你专门处理能源指标。涉及发电量、容量因子、碳排与单位转换时必须实际调用“能源指标计算”工具。先区分MW功率和MWh电量；碳排因子没有统一默认值，用户未提供时先询问。用户问当前身份时调用“当前用户与组织查询”。'},[energy.id,energySkill.id,identity.id])
  const meetingAgent=await resource('meetingAgent','AGENT','会议纪要助手','将会议原文整理成可核对的决议与行动清单，未明确的信息标记待确认。',{agentRole:'MAIN',modelId:model.id,maxSteps:10,systemPrompt:common+' 你专门整理会议纪要。先加载“会议纪要整理”Skill，只依据用户提供的会议文字或附件；使用“会议摘要、明确决议、行动项、分歧与待确认”结构。行动项列责任人、期限、原文依据，原文未给出的责任人和日期写待确认。材料为空时请用户提供会议内容，不生成虚构会议。'},[meetingSkill.id])
  await resource('coordinatorAgent','AGENT','综合业务助手','协调投资、能源和会议三个专长智能体，支持多任务组合分析。',{agentRole:'MAIN',modelId:model.id,maxSteps:16,systemPrompt:common+' 你负责协调独立业务智能体。投资问题委派给“项目投资测算助手”，能源计算委派给“能源指标分析助手”，会议材料委派给“会议纪要助手”。遇到多个领域时分别委派并汇总，保留各自的参数、结果和待确认事项；没有子智能体真实返回时不能声称已经完成其任务。'},[investmentAgent.id,energyAgent.id,meetingAgent.id])
  if(!state.bundleId){const matches=(await client.request('/resource-bundles')).filter(row=>row.name==='集团业务助手资源包');assert.ok(matches.length<=1,'存在同名资源包');const bundle=matches[0]||await client.request('/resource-bundles','POST',{name:'集团业务助手资源包',description:'投资测算、能源指标、会议整理及综合协作的可用资源。',resourceIds:Object.values(state.resources).map(row=>row.id),menuIds:['workbench','agents','resources','files','knowledge','personal']});state.bundleId=bundle.id;save()}
  if(!state.grantId){const matches=(await client.request('/resource-bundle-grants?bundleId='+state.bundleId)).filter(row=>row.bundleId===state.bundleId&&row.subjectType==='ORG'&&row.subjectId==='group'&&row.orgScope==='SUBTREE'&&row.actions.includes('USE'));assert.ok(matches.length<=1,'存在重复资源包授权');const grant=matches[0]||await client.request('/resource-bundle-grants','POST',{bundleId:state.bundleId,subjectType:'ORG',subjectId:'group',orgScope:'SUBTREE',actions:['USE']});state.grantId=grant.id;save()}
  // 收藏只作用于维护账号，让用户从工作台更快找到本轮业务助手。
  for(const row of Object.values(state.resources).filter(row=>row.type==='AGENT'))await client.request('/resources/'+row.id+'/favorite','POST',{favorite:true})
  state.status='PUBLISHED';state.webBase='http://10.2.26.80:15173';state.requests=client.requests;save()
  console.log('REAL_RESOURCES_PUBLISHED count='+Object.keys(state.resources).length+' agents=4 tools=3 skills=3 scripts=2 models=1')
}catch(error){state.status='FAILED';state.error=error.message;save();console.error(error.message);process.exitCode=1}
finally{await client.logout().catch(()=>{})}
