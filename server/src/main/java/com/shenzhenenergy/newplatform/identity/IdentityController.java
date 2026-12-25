package com.shenzhenenergy.newplatform.identity;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.PageRequest;
import com.shenzhenenergy.newplatform.core.PageResult;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.SecretService;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.operations.ManagementAudit;
import com.shenzhenenergy.newplatform.operations.OperationAudit;
import com.shenzhenenergy.newplatform.persistence.identity.IdentityData;
import com.shenzhenenergy.newplatform.persistence.identity.IdentityListFilter;
import com.shenzhenenergy.newplatform.persistence.identity.OrganizationListFilter;
import org.springframework.http.ResponseCookie;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 临时登录、真实组织人员目录及显式同步入口，平台授权由对应领域管理。
 */
@RestController @RequestMapping("/api")
public class IdentityController {
    private final IdentityService identities;
    private final IdentityData store;
    private final SecretService secrets;
    private final AccessService access;
    private final UserHubService userhub;
    private final ManagementAudit audit;
    /** 注入身份、组织投影和秘密管理。 */
    public IdentityController(IdentityService identities, IdentityData store, SecretService secrets, AccessService access, UserHubService userhub, ManagementAudit audit) {
        this.identities = identities;
        this.store = store;
        this.secrets = secrets;
        this.access = access;
        this.userhub = userhub;
        this.audit = audit;
    }
    /** 健康接口检查真实schema，不回显连接密码。 */
    @GetMapping("/health") public Mono<Map<String,Object>> health(){return io(()->Map.of("status","UP","application","newplatform","schema",store.currentSchema(),"identityMode",identities.identityMode()));}
    /** 登录页显示当前身份模式。 */
    @GetMapping("/auth/mode") public Mono<Map<String,Object>> mode(){return io(identities::mode);}

    /**
     * 登录成功设置HttpOnly cookie，响应不包含浏览器会话token；API Key不能借此切换真人身份。
     */
    @PostMapping("/auth/login")
    public Mono<Object> login(@RequestBody Map<String, Object> body, ServerWebExchange exchange) {
        Actor current = exchange.getAttribute("newplatform.actor");
        if (current != null && current.apiKey())
            throw new ApiException(403, "PERMISSION_DENIED", "API Key不能调用真人登录接口");
        return io(() -> {
            Map<String, Object> result = identities.login(body);
            exchange.getResponse().addCookie(ResponseCookie.from(IdentityService.COOKIE, String.valueOf(result.get("token"))).httpOnly(true).sameSite("Lax").path("/").maxAge(Duration.ofHours(8)).build());
            return result.get("actor");
        });
    }
    /** 注销仅当前令牌。 */
    @PostMapping("/auth/logout") public Mono<Map<String,Object>> logout(ServerWebExchange exchange){return io(()->{identities.logout(AuthenticationFilter.token(exchange));exchange.getResponse().addCookie(ResponseCookie.from(IdentityService.COOKIE,"").httpOnly(true).sameSite("Lax").path("/").maxAge(Duration.ZERO).build());return Map.of("loggedOut",true);});}
    /** 返回过滤器已认证的当前身份。 */
    @GetMapping("/auth/me") public Actor me(ServerWebExchange exchange){return identities.require(exchange);}
    /** 创建受当前用户权限约束的应用调用令牌。 */
    @PostMapping("/auth/tokens")
    public Mono<Map<String, Object>> token(@RequestBody Map<String, Object> body, ServerWebExchange exchange) {
        Actor actor = identities.require(exchange);
        if (actor.apiKey()) throw new ApiException(403, "PERMISSION_DENIED", "API Key不能再签发登录令牌");
        return io(() -> identities.issueToken(actor, Values.text(body, "name","应用调用")));
    }

    /**
     * 默认读取许可范围顶层森林；指定parentId仅读直属层，文本搜索限许可子树。
     */
    @GetMapping("/identity/organizations")
    public Mono<PageResult<Map<String, Object>>> organizations(ServerWebExchange exchange, @RequestParam(required = false) Integer page, @RequestParam(required = false) Integer pageSize, @RequestParam(required = false) String q, @RequestParam(required = false) String parentId) {
        Actor actor = identities.requireHuman(exchange);
        PageRequest request = new PageRequest(page == null ? 1 : page, pageSize == null ? 13 : pageSize);
        OrganizationListFilter filter = new OrganizationListFilter(optional(q), optional(parentId), actor.admin() ? null : actor.orgIds());
        return io(() -> {
            if (filter.parentId() != null) access.requireOrganizationScope(actor, filter.parentId());
            List<Map<String, Object>> items = store.queryOrganizations(filter, request).stream().map(RecordDocument::data).toList();
            return PageResult.of(request, items, store.countOrganizations(filter));
        });
    }

    /**
     * 回显只批量读取指定的本地有效组织，包含其真实路径，不触发全目录或远端查询。
     */
    @GetMapping("/identity/organizations/lookup")
    public Mono<List<Map<String, Object>>> lookupOrganizations(@RequestParam String ids, ServerWebExchange exchange) {
        Actor actor = identities.requireHuman(exchange);
        List<String> selected = Arrays.stream(ids.split(",", -1)).filter(id -> !id.isBlank()).distinct().toList();
        if (selected.size() > 100 || selected.stream().anyMatch(id -> id.length() > 240 || !id.equals(id.strip())))
            throw new ApiException(400, "VALIDATION_FAILED", "每次最多回显100个组织ID，ID须为有效字符串");
        return io(() -> {
            selected.forEach(id -> access.requireOrganizationScope(actor, id));
            return store.organizationsByIds(selected).stream().map(RecordDocument::data).toList();
        });
    }

    /**
     * 在当前身份的许可组织范围查询人员；显式userhub模式查询并回写上游同一页。
     */
    @GetMapping("/identity/users")
    public Mono<Object> users(ServerWebExchange exchange, @RequestParam(required = false) Integer page, @RequestParam(required = false) Integer pageSize, @RequestParam(required = false) String q, @RequestParam(required = false) String orgId, @RequestParam(required = false) String role, @RequestParam(required = false) String status, @RequestParam(required = false) Boolean enabled, @RequestParam(defaultValue = "local") String source, @RequestParam(required = false) String searchBy) {
        Actor actor = identities.require(exchange);
        PageRequest request = PageRequest.optional(page, pageSize);
        if (!Set.of("local", "userhub").contains(source))
            throw new ApiException(400, "VALIDATION_FAILED", "人员来源须为local或userhub");
        if ("userhub".equals(source)) {
            if (optional(role) != null || optional(status) != null || enabled != null)
                throw new ApiException(400, "VALIDATION_FAILED", "用户中心查询不支持平台角色或本地状态筛选");
            PageRequest selected = request == null ? new PageRequest(1, 20) : request;
            return io(() -> audit.record(actor, "USER_DIRECTORY_SYNC", "USER_DIRECTORY", null, () -> {
                IdentityService.requireHuman(actor);
                if (optional(orgId) != null) access.requireOrganizationScope(actor, orgId);
                return userhub.searchUsers(selected, q, searchBy, orgId, actor.admin() ? null : actor.orgIds());
            }));
        }
        IdentityService.requireHuman(actor);
        Boolean selectedEnabled=enabled!=null?enabled:"ENABLED".equals(status)?Boolean.TRUE:"DISABLED".equals(status)?Boolean.FALSE:null;
        IdentityListFilter filter = new IdentityListFilter(optional(q), optional(orgId), optional(role), selectedEnabled, actor.admin() ? null : actor.orgIds());
        return io(() -> {
            if (filter.orgId() != null) access.requireOrganizationScope(actor, filter.orgId());
            List<Map<String, Object>> items = store.queryUsers(filter, request).stream().map(RecordDocument::data).toList();
            return request == null ? items : PageResult.of(request, items, store.countUsers(filter));
        });
    }

    /**
     * 名称回显仅按所需ID读取本地已同步人员，不逐条请求用户中心。
     */
    @GetMapping("/identity/users/lookup")
    public Mono<List<Map<String, Object>>> lookup(@RequestParam String ids, ServerWebExchange exchange) {
        identities.requireHuman(exchange);
        List<String> selected = Arrays.stream(ids.split(",", -1)).filter(id -> !id.isBlank()).distinct().toList();
        if (selected.size() > 100 || selected.stream().anyMatch(id -> id.length() > 240))
            throw new ApiException(400, "VALIDATION_FAILED", "每次最多回显100个人员ID");
        return io(() -> selected.stream().map(store::findUser).flatMap(Optional::stream).map(RecordDocument::data).toList());
    }

    @PostMapping("/identity/users/{id}/refresh")
    public Mono<Map<String, Object>> refreshUser(@PathVariable String id, ServerWebExchange exchange) {
        Actor actor = identities.require(exchange);
        return io(() -> audit.record(actor, "USER_REFRESH", "USER", id, () -> {
                    IdentityService.requireHuman(actor);
                    return userhub.refreshUser(id);
                },
                result -> new OperationAudit.Target("USER", Values.text(result, "id"), Values.text(result, "name"), null, null, "BUSINESS_RECORD")));
    }

    @PostMapping("/identity/users/sync")
    public Mono<Map<String, Object>> syncUsers(ServerWebExchange exchange) {
        Actor actor = identities.require(exchange);
        String batchId = exchange.getRequiredAttribute("requestId");
        String traceId = exchange.getRequiredAttribute("traceId");
        return io(() -> audit.record(actor, "USER_DIRECTORY_FULL_SYNC", "USER_DIRECTORY_SYNC_BATCH", batchId, () -> {
            IdentityService.requireHuman(actor);
            admin(actor);
            return userhub.syncAllUsers(batchId, traceId);
        }, result -> new OperationAudit.Target("USER_DIRECTORY_SYNC_BATCH", batchId, "人员目录全量同步", null, null, "SYSTEM_TASK")));
    }

    /**
     * 人工全量同步与夜间任务使用同一事务规则。
     */
    @PostMapping("/identity/organizations/sync")
    public Mono<Map<String, Object>> syncOrganizations(ServerWebExchange exchange) {
        Actor actor = identities.require(exchange);
        return io(() -> audit.record(actor, "ORGANIZATION_SYNC", "ORGANIZATION_DIRECTORY", null, () -> {
            IdentityService.requireHuman(actor);
            admin(actor);
            return userhub.syncDepartments();
        }, result -> new OperationAudit.Target("ORGANIZATION_SYNC_BATCH", Values.text(result, "batchId"), "组织目录同步批次", null, null, "SYSTEM_TASK")));
    }

    @GetMapping("/identity/users/{id}/access")
    public Mono<Map<String, Object>> userAccess(@PathVariable String id, ServerWebExchange exchange) {
        Actor actor = identities.requireHuman(exchange);
        return io(() -> access.subjectPermissions(actor,id));}
    /** 凭证列表只返回引用名。 */
    @GetMapping("/credentials") public Mono<List<String>> credentials(ServerWebExchange exchange){Actor a=identities.require(exchange);return io(()->{admin(a);return secrets.names();});}
    /** 管理员保存独立数据库密文，不将秘密存进资源JSON。 */
    @PostMapping("/credentials")
    public Mono<Map<String, Object>> credential(@RequestBody Map<String, Object> body, ServerWebExchange exchange) {
        Actor actor = identities.require(exchange);
        return io(() -> audit.record(actor, "CREDENTIAL_SAVED", "CREDENTIAL", null, () -> {
            admin(actor);
            String name = Values.text(body, "name");
            secrets.save(name, Values.text(body, "value"));
            return Map.of("credentialRef", "DB:" + name, "saved", true);
        }));
    }
    private void admin(Actor actor){if(!actor.admin())throw new ApiException(403,"PERMISSION_DENIED","需要平台管理权限");}
    private String optional(String value){return value==null||value.isBlank()?null:value;}
    private <T>Mono<T> io(Supplier<T> work){return Mono.fromCallable(work::get).subscribeOn(Schedulers.boundedElastic());}
}
