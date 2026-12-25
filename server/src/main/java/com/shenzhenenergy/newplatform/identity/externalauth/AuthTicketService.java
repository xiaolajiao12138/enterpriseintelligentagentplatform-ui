package com.shenzhenenergy.newplatform.identity.externalauth;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.identity.IdentityService;
import com.shenzhenenergy.newplatform.persistence.externalauth.AuthConnectorRow;
import com.shenzhenenergy.newplatform.persistence.externalauth.AuthEntryRow;
import com.shenzhenenergy.newplatform.persistence.externalauth.AuthLoginEventRow;
import com.shenzhenenergy.newplatform.persistence.externalauth.ExternalAuthData;
import com.shenzhenenergy.newplatform.persistence.externalauth.ExternalIdentityRow;
import com.shenzhenenergy.newplatform.persistence.externalauth.ExternalOrgRow;
import com.shenzhenenergy.newplatform.persistence.identity.IdentityData;
import com.shenzhenenergy.newplatform.persistence.role.RoleData;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 业务标识→业务适配器→统一用户组织→本地短事务→平台独立会话。 */
@Service
public class AuthTicketService {
    private final ExternalAuthData data;
    private final IdentityData users;
    private final IdentityService identities;
    private final RoleData roles;
    private final AuthConfigurationService configuration;
    private final BusinessAuthAdapterRegistry adapters;

    public AuthTicketService(ExternalAuthData data, IdentityData users, IdentityService identities, RoleData roles, AuthConfigurationService configuration, BusinessAuthAdapterRegistry adapters) {
        this.data = data;
        this.users = users;
        this.identities = identities;
        this.roles = roles;
        this.configuration = configuration;
        this.adapters = adapters;
    }
    public record Context(AuthEntryRow entry,AuthConnectorRow connector,String target) {}
    public record LoginResult(String token,String target) {}
    public Context resolve(String code,String requestedTarget) {
        if(!code.matches("[a-z][a-z0-9-]{0,79}"))throw new ApiException(404,"AUTH_ENTRY_NOT_FOUND","认证入口不存在");
        AuthEntryRow entry=data.entry(code);AuthConnectorRow connector=entry==null?null:data.connector(entry.connectorId);
        if(entry==null||connector==null)throw new ApiException(404,"AUTH_ENTRY_NOT_FOUND","认证入口不存在");
        if(!entry.enabled||!connector.enabled||!"VALID".equals(entry.statusCd)||!"VALID".equals(connector.statusCd))throw new ApiException(403,"AUTH_CONNECTOR_DISABLED","认证入口或连接器已停用");
        String target=requestedTarget==null?entry.defaultTarget:requestedTarget;
        if(!configuration.allowedTarget(entry,target))throw new ApiException(400,"AUTH_TARGET_INVALID","目标页面不在入口白名单内");
        return new Context(entry,connector,target);
    }
    /** 已有有效平台会话沿用，不根据新链接静默切换身份。 */
    public LoginResult reuse(Context context,String token,String requestId,String traceId,long started) {
        if(token==null||token.isBlank())return null;
        Actor actor;
        try{actor=identities.authenticate(token);}catch(ApiException error){if(error.status()==401)return null;throw error;}
        if(actor.apiKey())throw new ApiException(403,"PERMISSION_DENIED","API Key不能建立浏览器身份");
        data.locked("event:"+requestId,()->{event(context.entry.id,context.connector.id,actor.userId(),identities.digest(token),"REUSED","",requestId,traceId,started);return null;});
        return new LoginResult(null,context.target);
    }
    public LoginResult login(Context context,String ticket,String requestId,String traceId,long started) {
        if(ticket==null||ticket.isBlank()||ticket.length()>8192||ticket.chars().anyMatch(Character::isISOControl))throw new ApiException(401,"AUTH_TICKET_INVALID","登录票据缺失或格式无效");
        BusinessAuthAdapter adapter = adapters.require(context.connector.code);
        boolean investmentCookie = InvestmentAuthAdapter.usesCookieSession(context.connector);
        if (investmentCookie && !("HEADER".equals(context.entry.credentialLocation) && "Cookie".equalsIgnoreCase(context.entry.credentialName))) {
            throw new ApiException(409, "AUTH_CONFIGURATION_CHANGED", "投资 Cookie 认证入口须配置 HEADER 和 Cookie 请求头");
        }
        // 远端鉴权在事务外完成，后续落库只接收统一且已校验的内部类型。
        ExternalAuthResult verified=adapter.verify(context.connector,new BusinessAuthAdapter.AuthAttempt(context.entry.id,requestId),ticket);
        return data.locked("connector:"+context.connector.id,()->{
            AuthConnectorRow current=data.connector(context.connector.id);AuthEntryRow entry=data.entry(context.entry.id);
            if(current.version!=context.connector.version||entry.version!=context.entry.version||!current.enabled||!entry.enabled)throw new ApiException(409,"AUTH_CONFIGURATION_CHANGED","认证配置已变化，请重新进入");
            configuration.requireRoot(current.rootOrgId);
            ExternalOrgRow root = data.rootOrganization(current.id, current.rootOrgId);
            if (root != null && (!"VALID".equals(root.statusCd) || !root.externalOrgId.equals(verified.organizationPaths().getFirst().path().getFirst().id())))
                throw new ApiException(403, "AUTH_ORGANIZATION_BINDING_INVALID", "外部根组织与首次认证确定的根不一致");
            if (!investmentCookie) {
                data.claimTicket(current.id, identities.digest(ticket), verified.expiresAt());
            }
            List<String> currentOrgs=organizations(current,verified.organizationPaths());
            ExternalIdentityRow mapping=data.identity(current.id,verified.subject().id());
            if(mapping!=null&&(!mapping.enabled||!"VALID".equals(mapping.statusCd)))throw new ApiException(403,"AUTH_IDENTITY_DISABLED","外部身份映射已停用");
            String userId=mapping==null?"ext-user:"+Values.id():mapping.platformUserId;
            RecordDocument old=users.findUser(userId).orElse(null);
            if(mapping!=null&&old==null)throw new ApiException(403,"AUTH_PLATFORM_USER_DISABLED","平台用户已删除或不可用");
            if(old!=null&&!Values.bool(old.data(),"enabled",false))throw new ApiException(403,"AUTH_PLATFORM_USER_DISABLED","平台用户已停用");
            String at=Instant.now().toString();Map<String,Object> profile=new LinkedHashMap<>();
            profile.put("lastLoginConnectorCode",current.code);profile.put("lastLoginEntryCode",entry.id);profile.put("lastLoginAt",at);
            if(old==null||"AUTH_CONNECTOR".equals(old.data().get("profileSource"))) {
                profile.put("profileSource","AUTH_CONNECTOR");profile.put("name",verified.subject().displayName());profile.put("userName",verified.subject().loginName());profile.put("enabled",true);profile.put("orgIds",currentOrgs);
            }
            if(old==null)users.createUser(userId,userId,null,profile);else users.saveUser(userId,userId,null,profile);
            ExternalIdentityRow identity=new ExternalIdentityRow();identity.id=mapping==null?Values.id():mapping.id;
            identity.connectorId=current.id;identity.externalSubjectId=verified.subject().id();identity.platformUserId=userId;identity.enabled=true;identity.lastLoginAt=Timestamp.from(Instant.now());
            data.saveIdentity(identity,mapping);
            if(old==null)roles.assignDefaultMember(userId);
            else if (mapping != null && mapping.pendingFirstLogin && Values.strings(old.data(), "roles").isEmpty()) {
                roles.assignInitialDefaultMember(userId);
            }
            String token=identities.newToken(),sessionId=identities.digest(token);
            users.createLoginSession(sessionId,userId,null,Map.of("userId",userId,"kind","BROWSER","expiresAt",Instant.now().plus(Duration.ofHours(8)).toString(),"authConnectorId",current.id,"authEntryId",entry.id,"externalIdentityId",identity.id));
            event(entry.id,current.id,userId,sessionId,"SUCCESS","",requestId,traceId,started);
            return new LoginResult(token,context.target);
        });
    }
    private List<String> organizations(AuthConnectorRow connector,List<ExternalAuthResult.OrganizationPath> paths) {
        List<String> result=new ArrayList<>();
        for(var chain:paths.stream().sorted(java.util.Comparator.comparing(ExternalAuthResult.OrganizationPath::primary).reversed()).toList()) {
            String parent=null;
            for(var node:chain.path()) {
                ExternalOrgRow mapping=data.organization(connector.id,node.id());String local;
                if(parent==null) local=connector.rootOrgId;
                else local=mapping==null?"ext-org:"+Values.id():mapping.platformOrgId;
                if(mapping!=null&&(!"VALID".equals(mapping.statusCd)||!local.equals(mapping.platformOrgId)))throw new ApiException(409,"AUTH_ORGANIZATION_BINDING_INVALID","外部组织映射不可用");
                if(parent!=null) {
                    Map<String,Object> profile=Map.of("name",node.name(),"type","DEPARTMENT","parentId",parent,"enabled",true,"directoryPresent",true,"directorySource","AUTH_CONNECTOR","syncedAt",Instant.now().toString());
                    if(mapping==null)users.createOrganization(local,null,null,profile);
                    else {
                        RecordDocument old=users.findOrganization(local).orElseThrow(()->new ApiException(403,"AUTH_ORGANIZATION_INVALID","平台组织已停用，不能通过外部登录恢复"));
                        if(!"AUTH_CONNECTOR".equals(old.data().get("directorySource")))throw new ApiException(409,"AUTH_ORGANIZATION_BINDING_INVALID","外部子组织不能覆盖用户中心组织");
                        users.saveOrganization(local,null,null,profile);
                    }
                }
                if(mapping==null){ExternalOrgRow next=new ExternalOrgRow();next.id=Values.id();next.connectorId=connector.id;next.externalOrgId=node.id();next.platformOrgId=local;data.saveOrganization(next);}
                parent=local;
            }
            result.add(parent);
        }
        return result.stream().distinct().toList();
    }
    public void failure(String entry,String requestId,String traceId,long started,String code) {
        String safeEntry=entry.matches("[a-z][a-z0-9-]{0,79}")?entry:"unknown";
        data.locked("event:"+requestId,()->{AuthEntryRow found=data.entry(safeEntry);event(safeEntry,found==null?null:found.connectorId,null,null,"FAILED",code,requestId,traceId,started);return null;});
    }
    private void event(String entry,String connector,String user,String session,String outcome,String code,String requestId,String traceId,long started) {
        AuthLoginEventRow row=new AuthLoginEventRow();row.entryCode=entry;row.connectorId=connector;row.userId=user;row.sessionId=session;row.outcome=outcome;row.errorCode=code;row.requestId=requestId;row.traceId=traceId;row.durationMs=Duration.ofNanos(System.nanoTime()-started).toMillis();data.loginEvent(row);
    }
}
