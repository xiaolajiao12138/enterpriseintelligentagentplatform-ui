package com.shenzhenenergy.newplatform.openapi;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.PageRequest;
import com.shenzhenenergy.newplatform.core.PageResult;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.persistence.access.AccessData;
import com.shenzhenenergy.newplatform.persistence.identity.IdentityData;
import com.shenzhenenergy.newplatform.persistence.openapi.ApiKeyFilter;
import com.shenzhenenergy.newplatform.persistence.openapi.OpenApiData;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 平台Key只保存摘要与展示前缀，服务身份不复用创建者的登录权限。 */
@Service
public class ApiKeyService {
    private static final String KIND="platform-api-key", PREFIX="api-key:";
    private final OpenApiData store;private final IdentityData identity;private final AccessData access;private final AccessService permissions;

    /**
     * Key、人员与资源包分别走明确领域存储，摘要和资源绑定不进入通用JSON表。
     */
    public ApiKeyService(OpenApiData store,IdentityData identity,AccessData access,@org.springframework.context.annotation.Lazy AccessService permissions){this.store=store;this.identity=identity;this.access=access;this.permissions=permissions;}
    /** 令牌显式携带非秘密ID，轮换/停用后仍可识别并记录失败请求。 */
    public static boolean keyToken(String token){return token!=null&&token.startsWith("npk_");}
    /** 仅在数据库存在该Key时返回可审计标识，不保存或回显令牌。 */
    public Optional<String> identify(String token){
        if(!keyToken(token))return Optional.empty();int split=token.indexOf('.');if(split<5)return Optional.empty();String id=token.substring(4,split);
        if(!id.matches("[0-9a-f-]{36}"))return Optional.empty();return store.findApiKey(id).map(RecordDocument::id);
    }
    /** 认证完整secret摘要，旧secret与随机伪造secret都不能获得服务身份。 */
    public Actor authenticate(String token){
        String id=identify(token).orElseThrow(()->new ApiException(401,"API_KEY_INVALID","API Key无效"));Map<String,Object> key=store.getApiKey(id).data();
        if(!MessageDigest.isEqual(digest(token).getBytes(StandardCharsets.US_ASCII),Values.text(key,"secretDigest").getBytes(StandardCharsets.US_ASCII)))throw new ApiException(401,"API_KEY_INVALID","API Key无效");
        return actor(id);
    }
    /** 每次恢复服务身份都核验有效性；组织只用于计量归属，不授予组织权限。 */
    public Actor actor(String id){
        Map<String,Object> key=store.getApiKey(id).data();String status=status(key);
        if("REVOKED".equals(status))throw new ApiException(401,"API_KEY_REVOKED","API Key已吊销");
        if("DISABLED".equals(status))throw new ApiException(403,"API_KEY_DISABLED","API Key已停用");
        if("EXPIRED".equals(status))throw new ApiException(401,"API_KEY_EXPIRED","API Key已过期");
        String org=Values.text(key,"ownerOrgId");return new Actor(PREFIX+id,Values.text(key,"name"),org.isBlank()?List.of():List.of(org),List.of(),id, "");
    }

    /**
     * 兼容认证过滤器和异步执行中的旧调用点，只重新核验Key当前状态。
     * API Key不再按HTTP method/path配置范围；具体资源是否存在、已发布且仍在绑定包中，
     * 统一由AccessService在资源入口和执行范围内判断。
     */
    public void requireEndpoint(Actor actor, String method, String path) {
        if (actor.apiKey()) actor(actor.apiKeyId());
    }
    /** 管理员列表只返回安全元数据，包含吊销墓碑以便追踪历史调用。 */
    public List<Map<String,Object>> list(Actor actor){manager(actor);return store.listApiKeys().stream().map(this::view).toList();}
    /** 管理员按q/name及status/state筛选Key；权限检查先于SQL分页，结果仍只含安全元数据。 */
    public Object list(Actor actor,Map<String,String> filters,PageRequest page){
        manager(actor);String status=optional(filters.get("status"));if(status==null)status=optional(filters.get("state"));if("ALL".equals(status))status=null;
        ApiKeyFilter filter=new ApiKeyFilter(optional(filters.get("q")),optional(filters.get("name")),status,java.sql.Timestamp.from(Instant.now()));
        List<Map<String,Object>> items=store.queryApiKeys(filter,page).stream().map(this::view).toList();
        return page==null?items:PageResult.of(page,items,store.countApiKeys(filter));
    }
    /** 创建secret只在本次响应展示一次，不进入普通列表或日志。 */
    public Map<String,Object> create(Actor actor,Map<String,Object> body){
        manager(actor);String id=Values.id();Map<String,Object> data=validated(actor,body,new LinkedHashMap<>());String now=Instant.now().toString();
        data.put("id",id);data.put("createdBy",actor.userId());data.put("createdAt",now);data.put("updatedAt",now);String secret=secret(id);credential(data,secret);
        Map<String,Object> response=view(store.createApiKey(id,actor.userId(),null,data));response.put("secret",secret);return response;
    }
    /** 部分更新受版本保护；吊销不可通过更新恢复。 */
    public Map<String,Object> update(Actor actor,String id,Map<String,Object> body){manager(actor);return store.locked(KIND+":"+id,()->{
        RecordDocument previous=store.getApiKey(id);notRevoked(previous.data());version(body,previous);Map<String,Object> data=validated(actor,body,previous.data());data.put("updatedAt",Instant.now().toString());return view(store.saveApiKey(id,previous.ownerId(),null,data));
    });
    }

    /** 轮换立即使旧摘要失效，保留当前启停、资源绑定及有效期。 */
    public Map<String,Object> rotate(Actor actor,String id){manager(actor);return store.locked(KIND+":"+id,()->{
        RecordDocument previous=store.getApiKey(id);notRevoked(previous.data());Map<String,Object> data=new LinkedHashMap<>(previous.data());String secret=secret(id);credential(data,secret);data.put("updatedAt",Instant.now().toString());Map<String,Object> response=view(store.saveApiKey(id,previous.ownerId(),null,data));response.put("secret",secret);return response;
    });}
    /** 吊销保留Key墓碑，后续原secret的拒绝也能进入调用审计。 */
    public Map<String,Object> revoke(Actor actor,String id){manager(actor);return store.locked(KIND+":"+id,()->{
        RecordDocument previous=store.getApiKey(id);Map<String,Object> data=new LinkedHashMap<>(previous.data());data.put("enabled",false);data.putIfAbsent("revokedAt",Instant.now().toString());data.put("updatedAt",Instant.now().toString());return view(store.saveApiKey(id,previous.ownerId(),null,data));
    });
    }

    /**
     * 删除API Key并隐藏管理列表记录；底层保留墓碑、关系和调用审计以便追溯。
     */
    public Map<String, Object> delete(Actor actor, String id) {
        manager(actor);
        if (!store.deleteApiKey(id)) throw new ApiException(404, "NOT_FOUND", "API Key不存在或已删除");
        return Map.of("id", id, "deleted",true);
    }
    /** 管理授权重新读取真实用户状态，不接受Key或创建者角色继承。 */
    public void manager(Actor actor){
        if(actor.apiKey())throw new ApiException(403,"PERMISSION_DENIED","仅平台管理员可管理API Key");
        Map<String,Object> user=identity.getUser(actor.userId()).data();if(!Values.bool(user,"enabled",false)||!Values.bool(user,"platformAdmin",false))throw new ApiException(403,"PERMISSION_DENIED","仅平台管理员可管理API Key");
    }
    private Map<String,Object> validated(Actor actor,Map<String,Object> body,Map<String,Object> previous){
        Map<String,Object> data=new LinkedHashMap<>(previous);for(String field:List.of("name","ownerOrgId","description","expiresAt","enabled","apiScopes","bundleIds"))if(body.containsKey(field))data.put(field,body.get(field));
        String name=Values.text(data,"name").trim();if(name.isEmpty()||name.length()>160)throw invalid("名称需为1至160字");data.put("name",name);
        String org=Values.text(data,"ownerOrgId");if(org.isBlank())throw invalid("请选择所属组织");identity.getOrganization(org);
        String expires=Values.text(data,"expiresAt");if(!expires.isBlank())try{expires=Instant.parse(expires).toString();}catch(Exception error){throw invalid("expiresAt必须为ISO8601时间");}data.put("expiresAt",expires);
        if(data.containsKey("enabled")&&!(data.get("enabled") instanceof Boolean))throw invalid("enabled必须为布尔值");data.putIfAbsent("enabled",true);data.put("description",Values.text(data, "description"));
        // 保留历史apiScopes字段以兼容旧记录和迁移数据，但它不再参与API Key运行时准入。
        List<String> scopes = Values.strings(data, "apiScopes").stream().distinct().toList();
        data.put("apiScopes",scopes);
        List<String> bundles=Values.strings(data,"bundleIds").stream().distinct().toList();
        // 省略绑定字段的局部维护保留历史引用；显式替换绑定时仍逐项校验存在性。
        boolean expandsAudience=!org.equals(Values.text(previous,"ownerOrgId"))||(!"ACTIVE".equals(status(previous))&&"ACTIVE".equals(status(data)));
        for(String bundle:bundles)if(expandsAudience||!Values.strings(previous,"bundleIds").contains(bundle)){
            var definition = access.getResourceBundle(bundle);
            permissions.requireBundleTransfer(actor, definition, List.of("USE"), "ORG", org);
        }
        data.put("bundleIds",bundles);return data;
    }
    private Map<String,Object> view(RecordDocument row){Map<String,Object> response=new LinkedHashMap<>();for(String field:List.of("id","name","ownerOrgId","description","expiresAt","enabled","apiScopes","bundleIds","createdBy","createdAt","updatedAt","secretPrefix","revokedAt"))if(row.data().containsKey(field))response.put(field,row.data().get(field));response.put("status",status(row.data()));response.put("recordVersion",row.version());return response;}
    private String status(Map<String,Object> key){if(!Values.text(key,"revokedAt").isBlank())return "REVOKED";if(!Values.bool(key,"enabled",false))return "DISABLED";String expires=Values.text(key,"expiresAt");if(!expires.isBlank()&&!Instant.parse(expires).isAfter(Instant.now()))return "EXPIRED";return "ACTIVE";}
    private void notRevoked(Map<String,Object> key){if("REVOKED".equals(status(key)))throw new ApiException(409,"API_KEY_REVOKED","已吊销Key不能恢复或轮换");}
    private void version(Map<String,Object> body,RecordDocument row){if(body.containsKey("recordVersion")&&Values.number(body,"recordVersion",0)!=row.version())throw new ApiException(409,"VERSION_CONFLICT","API Key已更新，请刷新后保存");}
    private String secret(String id){byte[] bytes=new byte[32];new SecureRandom().nextBytes(bytes);return "npk_"+id+"."+Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);}
    private void credential(Map<String,Object> data,String secret){data.put("secretDigest",digest(secret));data.put("secretPrefix",secret.substring(0,secret.indexOf('.')+7)+"…");}
    private String digest(String value){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}catch(NoSuchAlgorithmException error){throw new IllegalStateException("SHA-256不可用",error);}}
    private ApiException invalid(String message){return new ApiException(400,"VALIDATION_FAILED",message);}
    private String optional(String value){return value==null||value.isBlank()?null:value;}
}
