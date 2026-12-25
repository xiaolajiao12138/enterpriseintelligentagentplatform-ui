package com.shenzhenenergy.newplatform.identity.externalauth;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.persistence.externalauth.AuthConnectorRow;
import com.shenzhenenergy.newplatform.persistence.externalauth.AuthEntryRow;
import com.shenzhenenergy.newplatform.persistence.externalauth.ExternalAuthData;
import com.shenzhenenergy.newplatform.persistence.identity.IdentityData;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 管理员边界校验配置；业务请求无法指定校验地址、凭证或适配器。 */
@Service
public class AuthConfigurationService {
    private static final Set<String> CODE_FIELDS = Set.of("httpMethod", "serviceAuth", "credentialRef", "authHeader", "authPrefix", "adapterType", "requestLocation", "ticketField", "requestFields", "responseMapping", "boundExternalOrgId");
    private final ExternalAuthData data;
    private final IdentityData identities;
    private final BusinessAuthAdapterRegistry adapters;

    public AuthConfigurationService(ExternalAuthData data, IdentityData identities, BusinessAuthAdapterRegistry adapters) {
        this.data = data;
        this.identities = identities;
        this.adapters = adapters;
    }
    public static void admin(Actor actor) {
        if(actor.apiKey()||!actor.admin())throw new ApiException(403,"PERMISSION_DENIED","仅平台管理员可管理认证接入和查看登录审计");
    }

    public Map<String, Object> metadata(Actor actor) {
        admin(actor);
        return Map.of("businessSystems", data.businessSystems(), "protocol", "TICKET_VERIFY");
    }
    public Map<String,Object> saveConnector(Actor actor,String id,Map<String,Object> body) {
        admin(actor);
        code(id);
        if (body.keySet().stream().anyMatch(CODE_FIELDS::contains))
            throw invalid("鉴权及协议参数由业务接入代码维护，请刷新页面后重试");
        AuthConnectorRow row = new AuthConnectorRow();
        row.id = id;
        row.code = id;
        row.name=text(body,"name",160);row.enabled=bool(body,"enabled");row.verifyUrl=text(body,"verifyUrl",2000);
        URI uri;
        try{uri=URI.create(row.verifyUrl);}catch(IllegalArgumentException error){throw invalid("校验接口地址无效");}
        boolean local=Set.of("localhost","127.0.0.1","[::1]").contains(uri.getHost()==null?"":uri.getHost());
        if(uri.getHost()==null||uri.getUserInfo()!=null||uri.getRawQuery()!=null||uri.getFragment()!=null||!("https".equals(uri.getScheme())||local&&"http".equals(uri.getScheme())))throw invalid("校验地址须为HTTPS且不含用户信息、查询参数或片段；仅本机联调允许HTTP");
        long timeout=Values.number(body,"timeoutSeconds",10);if(timeout<1||timeout>30)throw invalid("超时须为1至30秒");row.timeoutSeconds=(int)timeout;
        row.organizationBindingMode = body.containsKey("organizationBindingMode") ? choice(body, "organizationBindingMode", Set.of("EXISTING_ORG", "NEW_ROOT")) : "NEW_ROOT";
        String requestedRoot="EXISTING_ORG".equals(row.organizationBindingMode)?text(body,"rootOrgId",240):"";
        return data.locked("configuration",()->data.locked("connector:"+id,()->{
            if (data.businessSystem(id) == null) throw invalid("请从已登记的业务系统中选择，不能新增业务标识");
            if (row.enabled) adapters.require(id);
            AuthConnectorRow old=data.connector(id);version(old==null?null:old.version,body);
            row.rootOrgId=old==null?"ext-org:"+Values.id():old.rootOrgId;
            if("EXISTING_ORG".equals(row.organizationBindingMode))row.rootOrgId=requestedRoot;
            else if(old!=null&&!old.organizationBindingMode.equals(row.organizationBindingMode))row.rootOrgId="ext-org:"+Values.id();
            if (old != null && data.organizationMappings(id) > 0 && (!old.rootOrgId.equals(row.rootOrgId) || !old.organizationBindingMode.equals(row.organizationBindingMode)))
                throw invalid("该连接器已有组织映射，不能直接修改根绑定");
            if(row.enabled&&data.rootBindings(row.rootOrgId,id)>0)throw new ApiException(409,"AUTH_ORGANIZATION_BINDING_CONFLICT","此顶级组织已绑定其他启用连接器");
            if("EXISTING_ORG".equals(row.organizationBindingMode))requireRoot(row.rootOrgId);
            else if(old==null||!old.rootOrgId.equals(row.rootOrgId)) {
                identities.createOrganization(row.rootOrgId,null,null,Map.of("name",row.name,"type","EXTERNAL_SYSTEM","parentId","","enabled",true,"directoryPresent",true,"directorySource","AUTH_CONNECTOR","syncedAt",Instant.now().toString()));
            }
            data.saveConnector(row,old,actor.userId());return data.connectorView(row);
        }));
    }
    public Map<String,Object> saveEntry(Actor actor,String id,Map<String,Object> body) {
        admin(actor);code(id);AuthEntryRow row=new AuthEntryRow();row.id=id;
        row.connectorId=text(body,"connectorId",80);row.enabled=bool(body,"enabled");row.credentialLocation=choice(body,"credentialLocation",Set.of("QUERY","HEADER","COOKIE","FORM","JSON"));
        row.credentialName=text(body,"credentialName",80);name(row.credentialName);
        if("QUERY".equals(row.credentialLocation)&&"target".equals(row.credentialName))throw invalid("target是站内目标保留参数，不能用作查询票据字段");
        if("NP_SESSION".equalsIgnoreCase(row.credentialName))throw invalid("平台会话不能作为外部票据");
        row.defaultTarget=text(body,"defaultTarget",500);target(row.defaultTarget);
        List<String> allowed=Values.strings(body,"targetAllowlist");
        if(allowed.isEmpty()||allowed.size()>30)throw invalid("目标白名单须有1至30项");
        for(String pattern:allowed)target(pattern.endsWith("/*")?pattern.substring(0,pattern.length()-2):pattern);
        row.targetAllowlistJson=data.json(allowed);
        if(!allowedTarget(row,row.defaultTarget))throw invalid("默认目标必须属于站内白名单");
        return data.locked("configuration",()->{
            AuthConnectorRow connector=data.connector(row.connectorId);
            if(connector==null||!"VALID".equals(connector.statusCd))throw invalid("认证连接器不存在");
            AuthEntryRow old=data.entry(id);version(old==null?null:old.version,body);
            if(old!=null&&!old.connectorId.equals(row.connectorId))throw invalid("既有入口不能切换业务系统，请新建入口");
            data.saveEntry(row,old,actor.userId());return data.entryView(row);
        });
    }
    public void requireRoot(String id) {
        RecordDocument org=identities.findOrganization(id).orElseThrow(()->new ApiException(409,"AUTH_ORGANIZATION_BINDING_INVALID","绑定顶级组织不存在或已停用"));
        if(!Values.text(org.data(),"parentId").isEmpty())throw new ApiException(409,"AUTH_ORGANIZATION_BINDING_INVALID","只能绑定已有顶级组织");
    }
    public boolean allowedTarget(AuthEntryRow entry,String value) {
        target(value);return data.list(entry.targetAllowlistJson).stream().map(String::valueOf).anyMatch(pattern->pattern.equals(value)||pattern.endsWith("/*")&&value.startsWith(pattern.substring(0,pattern.length()-1)));
    }
    public static void target(String value) {
        if(value==null||!value.matches("/[A-Za-z0-9_/-]*")||value.contains("//")||value.equals("/api")||value.startsWith("/api/")||value.equals("/auth")||value.startsWith("/auth/"))throw invalid("目标必须为不含查询参数的站内页面路径");
    }
    private static void version(Long old,Map<String,Object> body) {
        if(old!=null&&Values.number(body,"version",-1)!=old)throw new ApiException(409,"VERSION_CONFLICT","配置已变化，请刷新后重试");
    }
    private static String choice(Map<String,Object> body,String key,Set<String> values){String value=text(body,key,80);if(!values.contains(value))throw invalid(key+"取值不支持");return value;}
    private static boolean bool(Map<String,Object> body,String key){if(!(body.get(key) instanceof Boolean value))throw invalid(key+"必须为布尔值");return value;}
    private static String text(Map<String,Object> body,String key,int max){String value=optional(body,key,max);if(value.isBlank()||!value.equals(value.strip()))throw invalid(key+"不能为空或带首尾空白");return value;}
    private static String optional(Map<String,Object> body,String key,int max){Object raw=body.get(key);if(raw==null)return "";if(!(raw instanceof String value)||value.length()>max||value.indexOf('\r')>=0||value.indexOf('\n')>=0)throw invalid(key+"格式无效");return value;}
    private static void code(String code){if(!code.matches("[a-z][a-z0-9-]{0,79}"))throw invalid("业务标识须为小写字母、数字或短横线");}
    private static void name(String value){if(!value.matches("[A-Za-z_][A-Za-z0-9_-]{0,79}"))throw invalid("参数名称无效");}
    private static ApiException invalid(String message){return new ApiException(400,"VALIDATION_FAILED",message);}
}
