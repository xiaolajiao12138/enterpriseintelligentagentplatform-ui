package com.shenzhenenergy.newplatform.operations;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.PageRequest;
import com.shenzhenenergy.newplatform.core.PageResult;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.persistence.operations.AuditRow;
import com.shenzhenenergy.newplatform.persistence.operations.OperationsData;
import com.shenzhenenergy.newplatform.persistence.operations.OperationsFilter;
import com.shenzhenenergy.newplatform.persistence.operations.OperationsMapper;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.session.Configuration;

/** 当前真实查询服务与Mapper的无服务回归；只使用合成审计和内存Mapper，不访问数据库。 */
public final class OperationsAuditQueryProbe {
    private static int checks;
    private static final String DEFAULT_COLUMNS="id,timestamp,module,action,userId,resourceId,runId,status,toolName,errorCode,errorType,durationMs,chainStatus";
    private static final OperationsQueryService.Filter ALL=OperationsQueryService.Filter.of(Map.of());

    public static void main(String[] args)throws Exception {
        newSnapshotsAndAudienceScope();
        correlationOutcomesAndMcp();
        legacyFactsAndImmutableNames();
        pagingAndExportBatches();
        sqlContracts();
        System.out.println("OPERATIONS_AUDIT_QUERY_PASSED checks="+checks+" database=NOT_CONNECTED services=NOT_STARTED sql=BOUND_SQL_ONLY");
    }

    private static void newSnapshotsAndAudienceScope(){
        Fixture fixture=new Fixture();
        Map<String,Object> operation=operation();
        fixture.add("new","owner","RESOURCE_BUNDLE_UPDATED","bundle",Map.of("operation",operation,"privatePrompt","不得输出"));
        fixture.add("other","someone-else","RESOURCE_CREATED","private",Map.of("operation",Map.of("schemaVersion",1,"actorName","其他人")));
        List<Map<String,Object>> rows=fixture.service.audits(actor(false),ALL,false);
        equal(1,rows.size(),"普通用户列表仅本人");
        Map<String,Object> row=rows.getFirst(),summary=map(row.get("summary"));
        equal("=操作人",summary.get("actorName"),"摘要使用操作时人员名");
        equal("原包名",map(summary.get("target")).get("name"),"摘要使用历史对象名");
        equal(2,summary.get("resourceCount"),"摘要按资源ID去重");
        check(!row.containsKey("operation")&&!map(row.get("details")).containsKey("operation"),"列表不携带完整操作对象");
        check(!row.toString().contains("受影响人员")&&!row.toString().contains("不得输出"),"列表不泄露连带受众和未建模正文");
        Map<String,Object> detail=fixture.service.audit(actor(false),"new"),visible=map(detail.get("operation"));
        equal(summary,detail.get("summary"),"列表和详情使用相同摘要");
        check(!visible.containsKey("affectedAudiences"),"普通用户详情省略连带受众");
        equal("本次分配受众",map(map(visible.get("assignment")).get("subject")).get("name"),"直接分配受众仍可见");
        check(!visible.containsKey("prompt"),"类型模型移除未建模根字段");
        equal(1,((List<?>)map(fixture.service.audit(actor(true),"new").get("operation")).get("affectedAudiences")).size(),"管理员详情包含连带受众");
        notFound(()->fixture.service.audit(actor(false),"other"),"越权详情隐藏存在性");
        notFound(()->fixture.service.audit(actor(false),"missing"),"缺失详情返回相同404");
        equal(2,fixture.service.audits(actor(true),ALL,false).size(),"管理员保留跨用户范围");
        String standard=fixture.service.csv(actor(false),ALL);
        equal("\uFEFF"+DEFAULT_COLUMNS,standard.split("\r\n")[0],"默认CSV列完全兼容");
        check(!standard.contains("原包名")&&!standard.contains("受影响人员"),"默认导出不添加明细");
        String ordinary=fixture.service.csv(actor(false),ALL,true),admin=fixture.service.csv(actor(true),ALL,true);
        check(!ordinary.split("\r\n")[0].contains("affectedAudiences")&&!ordinary.contains("受影响人员"),"普通用户CSV省略连带受众列和值");
        check(admin.contains("affectedAudiences")&&admin.contains("受影响人员"),"管理员CSV包含完整受影响关系");
        check(ordinary.contains("资源一")&&ordinary.contains("资源二")&&ordinary.contains("菜单一")&&ordinary.contains("USE"),"明细CSV保留逐包资源菜单和动作");
        check(ordinary.contains("本次分配受众")&&ordinary.contains("SUBTREE")&&ordinary.contains("关系一"),"明细CSV保留本次受众范围和关系");
        check(ordinary.contains("\"'=操作人\""),"明细名称防公式注入");
        equal("\"a\"\"b,c\r\nd\"",OperationsQueryService.csvCell("a\"b,c\r\nd"),"CSV引号逗号换行转义");
        for(String value:List.of("=x","+x","-x","@x","  =x","\ttext","\rtext"))check(OperationsQueryService.csvCell(value).startsWith("\"'"),"公式与控制符防护 "+value.replace("\r","CR"));
        equal(0,fixture.publishedQueries,"新事件不查询当前或历史名称");
    }

    private static void legacyFactsAndImmutableNames(){
        Fixture fixture=new Fixture();
        fixture.add("grant","owner","RESOURCE_BUNDLE_GRANTED","old-bundle",Map.of("subjectType","ORG","subjectId","old-org","orgScope","SUBTREE","actions",List.of("USE"),"grantId","old-grant"));
        fixture.add("revoke","owner","RESOURCE_BUNDLE_GRANT_REVOKED","old-bundle",Map.of("grantId","old-grant"));
        fixture.add("role","owner","ROLE_ASSIGNED","old-role",Map.of("subjectType","USER","subjectId","old-user","orgScope","SELF"));
        fixture.add("publish","owner","RESOURCE_PUBLISHED","old-agent",Map.of("publishedVersion",3));
        fixture.add("duplicate","owner","RESOURCE_PUBLISHED","ambiguous-agent",Map.of("publishedVersion",3));
        fixture.add("missing-name","owner","RESOURCE_PUBLISHED","missing-agent",Map.of("publishedVersion",4));
        fixture.published("old-agent",3,"AGENT","不可变旧名称");
        List<Map<String,Object>> rows=fixture.service.audits(actor(false),ALL,false);
        equal(1,fixture.publishedQueries,"本页历史发布名称只查询一次");
        equal(3,fixture.lastPublishedRefs.size(),"历史发布定位键按精确版本批量读取");
        Map<String,Object> grant=fixture.service.audit(actor(false),"grant"),assignment=map(map(grant.get("operation")).get("assignment"));
        equal("old-org",map(assignment.get("subject")).get("id"),"历史受众ID保留");
        equal("DIRECT",assignment.get("source"),"直接包来源按动作解释");
        equal("SUBTREE",assignment.get("orgScope"),"历史组织范围保留");
        check(!map(grant.get("summary")).containsValue(0),"未知资源数量不伪造为0");
        check(!map(map(grant.get("summary")).get("target")).containsKey("name"),"历史包不借用当前名称");
        equal("old-grant",map(map(fixture.service.audit(actor(false),"revoke").get("operation")).get("assignment")).get("relationshipId"),"历史撤销保留关系ID");
        equal("ROLE",map(map(fixture.service.audit(actor(false),"role").get("operation")).get("assignment")).get("source"),"历史角色来源正确");
        Map<String,Object> published=map(map(find(rows,"publish").get("summary")).get("target"));
        equal("不可变旧名称",published.get("name"),"历史发布精确名称");
        equal("PUBLISHED_VERSION",published.get("nameSource"),"历史发布来源显式标注");
        for(String id:List.of("duplicate","missing-name"))check(!map(map(find(rows,id).get("summary")).get("target")).containsKey("name"),"历史缺失或歧义不补造名称 "+id);
        equal("LEGACY_UNVERIFIED",find(rows,"publish").get("chainStatus"),"历史摘要验证状态不变");
        check(fixture.service.csv(actor(false),ALL,true).contains("PUBLISHED_VERSION"),"历史CSV同样标注名称来源");
    }

    private static void correlationOutcomesAndMcp(){
        Fixture fixture=new Fixture();
        var recorded=OperationAudit.success(actor(false),new OperationAudit.Target("GRAPH","graph-1","图谱",1L,null,null));
        var encoded=fixture.support.json(Map.of("operation",fixture.support.map(recorded)));
        check(encoded.startsWith("{\"operation\":{\"schemaVersion\":1,\"outcome\":\"SUCCEEDED\""),
                "v1 结果采用 PostgreSQL 9.2 筛选使用的固定前缀");
        for(String outcome:List.of("SUCCEEDED","DENIED","FAILED"))fixture.add(outcome,"owner","RESOURCE_UPDATED","resource",Map.of("operation",Map.of("schemaVersion",1,"outcome",outcome)));
        fixture.add("legacy-failed","owner","RUN_FAILED","resource",Map.of());fixture.add("legacy-success","owner","RUN_SUCCEEDED","resource",Map.of());fixture.add("legacy-recorded","owner","RESOURCE_UPDATED","resource",Map.of());
        List<Map<String,Object>> rows=fixture.service.audits(actor(false),ALL,false);
        for(String outcome:List.of("SUCCEEDED","DENIED","FAILED")){
            Map<String,Object> row=find(rows,outcome),detail=fixture.service.audit(actor(false),outcome);
            equal(outcome,row.get("status"),"同名动作使用v1结果状态 "+outcome);equal(outcome,detail.get("status"),"详情使用v1结果状态 "+outcome);
            equal("request-"+outcome,row.get("requestId"),"列表保留请求关联ID");equal("key-"+outcome,detail.get("apiKeyId"),"详情保留Key关联ID");
        }
        equal("FAILED",find(rows,"legacy-failed").get("status"),"旧失败后缀状态兼容");equal("SUCCEEDED",find(rows,"legacy-success").get("status"),"旧成功后缀状态兼容");equal("RECORDED",find(rows,"legacy-recorded").get("status"),"旧无结果事件不补造成功");
        String standard=fixture.service.csv(actor(false),ALL),detailed=fixture.service.csv(actor(false),ALL,true);
        equal("\uFEFF"+DEFAULT_COLUMNS,standard.split("\r\n")[0],"增加诊断关联不改变默认CSV列");
        for(String line:standard.split("\r\n"))for(String outcome:List.of("SUCCEEDED","DENIED","FAILED"))if(line.startsWith("\""+outcome+"\","))equal("\""+outcome+"\"",line.split(",")[7],"默认CSV状态使用v1结果 "+outcome);
        check(detailed.split("\r\n")[0].startsWith("\uFEFF"+DEFAULT_COLUMNS+",requestId,apiKeyId,"),"明细CSV追加请求和Key关联列");check(detailed.contains("request-FAILED")&&detailed.contains("key-FAILED"),"明细CSV保留诊断关联值");
        fixture.add("capability","owner","CAPABILITY_FAILED","mcp",Map.of("toolName","原能力"));fixture.rows.getLast().module="MCP";
        fixture.add("maintenance","owner","MCP_TOOLS_DISCOVERED","mcp",Map.of("operation",Map.of("schemaVersion",1,"outcome","SUCCEEDED")));fixture.rows.getLast().module="MCP";
        fixture.add("non-mcp-capability","owner","CAPABILITY_SUCCEEDED","tool",Map.of());
        List<Map<String,Object>> calls=fixture.service.audits(actor(false),ALL,true);equal(List.of("capability"),calls.stream().map(row->row.get("id")).toList(),"MCP调用保留module和CAPABILITY前缀口径，排除发现维护事件");
    }

    private static void pagingAndExportBatches(){
        Fixture fixture=new Fixture();
        for(int i=0;i<205;i++)fixture.add(String.format("event-%03d",i),"owner","RESOURCE_PUBLISHED","agent",Map.of("publishedVersion",1));
        fixture.published("agent",1,"AGENT","历史智能体");
        Object response=fixture.service.audits(actor(false),ALL,false,new PageRequest(2,10));
        check(response instanceof PageResult<?>,"分页响应保持既有包装");PageResult<?> page=(PageResult<?>)response;
        equal(10,page.items().size(),"分页只投影一页");equal(205L,page.total(),"分页总数沿用主体条件");
        equal(1,fixture.publishedQueries,"分页只有一次批量历史查询");equal(1,fixture.lastPublishedRefs.size(),"同页同版本去重");
        fixture.publishedQueries=0;equal(205,fixture.service.audits(actor(false),ALL,false).size(),"无分页兼容遍历所有游标页");equal(2,fixture.publishedQueries,"无分页历史补全每批一次且不装载当前资源");
        fixture.publishedQueries=0;String csv=fixture.service.csv(actor(false),ALL,true);equal(206,csv.split("\r\n").length,"CSV完整跨越200条游标边界");equal(2,fixture.publishedQueries,"明细CSV逐页批量补全");
        fixture.publishedQueries=0;fixture.service.csv(actor(false),ALL);equal(0,fixture.publishedQueries,"兼容CSV无需名称补全查询");
    }

    private static void sqlContracts()throws Exception {
        Configuration config=new Configuration();config.setMapUnderscoreToCamelCase(true);config.addMapper(OperationsMapper.class);
        Path xml=Path.of("server/src/main/resources/mapper/operations/OperationsMapper.xml");try(InputStream input=Files.newInputStream(xml)){new XMLMapperBuilder(input,config,xml.toString(),config.getSqlFragments()).parse();}
        OperationsFilter filter=new OperationsFilter();filter.auditId="record";filter.principalId="owner";
        String sql=config.getMappedStatement(OperationsMapper.class.getName()+".queryAudits").getBoundSql(filter).getSql().replaceAll("\\s+"," ");
        check(sql.contains("a.id=?")&&sql.contains("a.actor_ref=?")&&sql.contains("LIMIT ?"),"详情SQL在限量前约束ID和本人");
        filter.mcpOnly=true;filter.status="FAILED";
        for(String statement:List.of("queryAudits","countAudits")){
            String filtered=config.getMappedStatement(OperationsMapper.class.getName()+"."+statement).getBoundSql(filter).getSql().replaceAll("\\s+"," ");
            check(filtered.contains("a.module='MCP' AND LEFT(a.action_code,11)='CAPABILITY_'"),"MCP查询及总数保留原能力动作口径 "+statement);
            check(filtered.contains("CASE WHEN a.action_code LIKE '%FAILED'")&&!filtered.contains("::json")&&!filtered.contains("FOR UPDATE"),"SQL保持PG9.2无JSON运算和只读边界；状态筛选仍是旧后缀口径 "+statement);
        }
        for(List<OperationsData.PublishedAuditRef> refs:List.of(List.<OperationsData.PublishedAuditRef>of(),List.of(new OperationsData.PublishedAuditRef("agent",3)))){
            String published=config.getMappedStatement(OperationsMapper.class.getName()+".publishedAuditTargets").getBoundSql(Map.of("versions",refs)).getSql().replaceAll("\\s+"," ");
            check(published.contains("revision_kind='PUBLISHED'")&&published.contains("HAVING COUNT(*)=1"),"名称只读取唯一不可变发布版本");
            check(!published.contains("definition")&&!published.contains("asset_resource"),"历史查询不装载配置或当前对象");
            check(refs.isEmpty()?published.contains("1=0"):published.contains("(resource_id,published_version) IN"),"空集合拒绝全表读取且非空精确匹配");
        }
    }

    private static Map<String,Object> operation(){
        Map<String,Object> resource1=Map.of("id","r1","type","KNOWLEDGE_BASE","name","资源一"),resource2=Map.of("id","r2","type","AGENT","name","资源二");
        Map<String,Object> bundle=Map.of("id","bundle","name","原包名","version",2,"actions",List.of("USE"),"resources",List.of(resource1,resource2),"menus",List.of(Map.of("id","menu1","name","菜单一")));
        Map<String,Object> result=new LinkedHashMap<>();result.put("schemaVersion",1);result.put("actorName","=操作人");result.put("target",Map.of("type","RESOURCE_BUNDLE","id","bundle","name","原包名","recordVersion",2,"nameSource","SNAPSHOT"));
        result.put("assignment",Map.of("source","DIRECT","relationshipId","关系一","subject",Map.of("type","ORG","id","org","name","本次分配受众"),"orgScope","SUBTREE","bundles",List.of(bundle,bundle),"capabilities",List.of("RESOURCE_CREATE")));
        result.put("affectedAudiences",List.of(Map.of("source","ROLE","relationshipId","affected","subject",Map.of("type","USER","id","affected-user","name","受影响人员"),"orgScope","SELF","roleId","role","roleName","角色","bundleId","bundle","actions",List.of("USE"))));
        result.put("changes",List.of(Map.of("field","name","before","旧名","after","原包名")));result.put("changedFields",List.of("name"));result.put("outcome","SUCCEEDED");result.put("prompt","不得输出");return result;
    }

    private static final class Fixture {
        final PersistenceSupport support=new PersistenceSupport(new ObjectMapper(),null,null);
        final List<AuditRow> rows=new ArrayList<>();final List<OperationsData.PublishedAuditTarget> published=new ArrayList<>();
        int publishedQueries;List<OperationsData.PublishedAuditRef> lastPublishedRefs=List.of();
        final OperationsMapper mapper=(OperationsMapper)Proxy.newProxyInstance(OperationsMapper.class.getClassLoader(),new Class<?>[]{OperationsMapper.class},(proxy,method,args)->switch(method.getName()){
            case "queryAudits"->selected((OperationsFilter)args[0],true);
            case "countAudits"->(long)selected((OperationsFilter)args[0],false).size();
            case "auditOrganizations"->List.of();
            case "publishedAuditTargets"->{publishedQueries++;lastPublishedRefs=((List<?>)args[0]).stream().map(OperationsData.PublishedAuditRef.class::cast).toList();yield published.stream().filter(row->lastPublishedRefs.contains(new OperationsData.PublishedAuditRef(row.resourceId,row.publishedVersion))).toList();}
            default->throw new AssertionError("未经授权的Mapper调用："+method.getName());
        });
        final OperationsQueryService service=new OperationsQueryService(new OperationsData(mapper,support),mapper,support,null);
        void add(String id,String actor,String action,String resource,Map<String,Object> details){
            AuditRow row=new AuditRow();row.id=id;row.actorRef=actor;row.resourceRef=resource;row.actionCode=action;row.module="RESOURCE";row.requestId="request-"+id;row.apiKeyId="key-"+id;row.details=support.json(details);row.occurredAt=Timestamp.from(Instant.parse("2026-11-23T00:00:00Z"));row.createdAt=row.updatedAt=row.occurredAt;row.statusCd="VALID";row.version=1;row.bodyFieldMask=(1<<11)-1;rows.add(row);
        }
        void published(String id,long version,String type,String name){var row=new OperationsData.PublishedAuditTarget();row.resourceId=id;row.publishedVersion=version;row.type=type;row.name=name;published.add(row);}
        List<AuditRow> selected(OperationsFilter filter,boolean page){
            var stream=rows.stream().filter(row->filter.principalId==null||filter.principalId.equals(row.actorRef)).filter(row->filter.auditId==null||filter.auditId.equals(row.id))
                    .filter(row->!filter.mcpOnly||"MCP".equals(row.module)&&row.actionCode.startsWith("CAPABILITY_"))
                    .filter(row->filter.beforeAt==null||row.occurredAt.before(filter.beforeAt)||row.occurredAt.equals(filter.beforeAt)&&row.id.compareTo(filter.beforeId)<0)
                    .sorted(Comparator.comparing((AuditRow row)->row.occurredAt).thenComparing(row->row.id).reversed());
            if(page)stream=stream.skip(filter.offset).limit(filter.limit);return stream.toList();
        }
    }
    private static Actor actor(boolean admin){return new Actor("owner","现在的名称",List.of(),List.of(),List.of(),admin,Map.of(),"","");}
    private static Map<String,Object> find(List<Map<String,Object>> rows,String id){return rows.stream().filter(row->id.equals(row.get("id"))).findFirst().orElseThrow();}
    @SuppressWarnings("unchecked") private static Map<String,Object> map(Object value){return (Map<String,Object>)value;}
    private static void notFound(Runnable work,String message){try{work.run();throw new AssertionError(message);}catch(ApiException expected){equal(404,expected.status(),message);equal("NOT_FOUND",expected.code(),message+"错误码");}}
    private static void check(boolean value,String message){checks++;if(!value)throw new AssertionError(message);}
    private static void equal(Object expected,Object actual,String message){check(Objects.equals(expected,actual),message+" expected="+expected+" actual="+actual);}
}
