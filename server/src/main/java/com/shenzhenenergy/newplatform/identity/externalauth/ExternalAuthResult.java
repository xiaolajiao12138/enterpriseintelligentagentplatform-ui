package com.shenzhenenergy.newplatform.identity.externalauth;

import com.shenzhenenergy.newplatform.core.ApiException;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 适配器输出的唯一内部类型。只在外部响应进入时校验一次，不传递原始响应。 */
public record ExternalAuthResult(Subject subject,List<OrganizationPath> organizationPaths,Instant expiresAt) {
    public record Subject(String id,String loginName,String displayName) {}
    public record Organization(String id,String name,String parentId) {}
    public record OrganizationPath(boolean primary,String currentOrgId,List<Organization> path) {}

    public static ExternalAuthResult parse(Map<String,Object> response) {
        if(!"1".equals(response.get("schemaVersion")))throw invalid();
        if(!(response.get("valid") instanceof Boolean))throw invalid();
        if(!Boolean.TRUE.equals(response.get("valid"))) {
            String code="AUTH_USER_DISABLED".equals(response.get("errorCode"))?"AUTH_USER_DISABLED":"AUTH_TICKET_INVALID";
            throw new ApiException(401,code,"业务系统未确认有效登录，请从业务系统重新进入");
        }
        Subject subject = subject(map(response.get("subject")));
        Instant verified=instant(response.get("verifiedAt")),expires=instant(response.get("expiresAt")),now=Instant.now();
        if(!expires.isAfter(now)||!expires.isAfter(verified)||verified.isAfter(now.plusSeconds(60)))
            throw new ApiException(401,"AUTH_TICKET_INVALID","认证结果已过期或时间无效");
        return identity(subject, response.get("organizationPaths"), expires);
    }

    /**
     * 实时核验的外部会话沿用用户与组织校验，结果没有一次性票据的过期时间。
     */
    static ExternalAuthResult parseVerifiedSession(Map<?, ?> user, List<?> paths) {
        return identity(subject(user), paths, null);
    }

    private static Subject subject(Map<?, ?> user) {
        if (!(user.get("enabled") instanceof Boolean)) throw invalid();
        if (!Boolean.TRUE.equals(user.get("enabled")))
            throw new ApiException(403, "AUTH_USER_DISABLED", "业务系统用户当前不可用");
        return new Subject(text(user, "id", 240), text(user, "loginName", 160), text(user, "displayName", 160));
    }

    private static ExternalAuthResult identity(Subject subject, Object organizationPaths, Instant expiresAt) {
        if (!(organizationPaths instanceof List<?> paths) || paths.isEmpty())
            throw new ApiException(502,"AUTH_ORGANIZATION_REQUIRED","业务系统未返回完整组织链");
        if(paths.size()>20)throw organizationInvalid();
        List<OrganizationPath> result=new ArrayList<>();Map<String,Organization> known=new LinkedHashMap<>();
        java.util.Set<String> currents=new java.util.HashSet<>();String root=null;int primaries=0;
        for(Object rawPath:paths) {
            Map<?,?> item=map(rawPath);String current=text(item,"currentOrgId",240);
            if(!(item.get("primary") instanceof Boolean primary)||!currents.add(current))throw organizationInvalid();
            if(primary)primaries++;
            if(!(item.get("path") instanceof List<?> nodes)||nodes.isEmpty()||nodes.size()>64)throw organizationInvalid();
            List<Organization> chain=new ArrayList<>();java.util.Set<String> visited=new java.util.HashSet<>();String parent="0";
            for(Object rawNode:nodes) {
                Map<?,?> node=map(rawNode);
                Organization org=new Organization(text(node,"id",240),text(node,"name",160),text(node,"parentId",240));
                if(!Boolean.TRUE.equals(node.get("enabled"))||"0".equals(org.id())||!parent.equals(org.parentId())||!visited.add(org.id()))throw organizationInvalid();
                Organization old=known.putIfAbsent(org.id(),org);
                if(old!=null&&!old.equals(org))throw organizationInvalid();
                chain.add(org);parent=org.id();
            }
            String thisRoot=chain.getFirst().id();
            if(root!=null&&!root.equals(thisRoot)||!parent.equals(current))throw organizationInvalid();
            root=thisRoot;result.add(new OrganizationPath(primary,current,List.copyOf(chain)));
        }
        if(primaries!=1)throw organizationInvalid();
        return new ExternalAuthResult(subject, List.copyOf(result),expiresAt);
    }
    private static Instant instant(Object value) {
        if(!(value instanceof String text))throw invalid();
        try{return Instant.parse(text);}catch(DateTimeParseException error){throw invalid();
        }
    }

    static Map<?, ?> map(Object value) {
        if (value instanceof Map<?, ?> map) return map;
        throw invalid(); }
    private static String text(Map<?,?> map,String key,int max) {
        if(!(map.get(key) instanceof String value)||value.isBlank()||!value.equals(value.strip())||value.length()>max||value.chars().anyMatch(Character::isISOControl))throw invalid();
        return value;
    }

    static ApiException invalid() {
        return new ApiException(502, "AUTH_RESPONSE_INVALID", "业务系统认证响应不符合约定");
    }

    static ApiException organizationInvalid() {
        return new ApiException(502, "AUTH_ORGANIZATION_INVALID", "业务系统组织链断裂、重复、停用或存在冲突"); }
}
