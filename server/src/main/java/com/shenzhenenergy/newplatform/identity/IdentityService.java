package com.shenzhenenergy.newplatform.identity;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.openapi.ApiKeyService;
import com.shenzhenenergy.newplatform.persistence.identity.IdentityData;
import com.shenzhenenergy.newplatform.persistence.role.RoleData;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ServerWebExchange;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 以用户中心资料装配身份，保留 star 本地管理员兼容入口。
 */
@Service
public class IdentityService {
    public static final String COOKIE = "NP_SESSION";
    private final IdentityData store;
    private final RoleData roles;
    private final UserHubService userhub;
    private final ApiKeyService apiKeys;
    private final String mode;
    private final String bootstrapAdminId;

    public IdentityService(IdentityData store, RoleData roles, UserHubService userhub, ApiKeyService apiKeys,
                           @Value("${platform.identity-mode:simulated}") String mode,
                           @Value("${platform.bootstrap-admin-user-id:}") String bootstrapAdminId) {
        if (!Set.of("simulated", "disabled").contains(mode))
            throw new IllegalArgumentException("identity-mode必须为simulated或disabled");
        this.store = store;
        this.roles = roles;
        this.userhub = userhub;
        this.apiKeys = apiKeys;
        this.mode = mode;
        this.bootstrapAdminId = bootstrapAdminId;
    }

    public Actor require(ServerWebExchange exchange) {
        Actor actor = exchange.getAttribute("newplatform.actor");
        if (actor == null) throw new ApiException(401, "UNAUTHENTICATED", "请先登录");
        return actor;
    }

    static Actor requireHuman(Actor actor) {
        if (actor.apiKey()) throw new ApiException(403, "PERMISSION_DENIED", "API Key不能访问身份目录或身份管理接口");
        return actor;
    }

    /**
     * 组织、人员和身份管理入口只接受真人会话，不把 API Key 当作目录主体。
     */
    public Actor requireHuman(ServerWebExchange exchange) {
        return requireHuman(require(exchange));
    }

    /** 每个受保护请求读取本地当前状态与平台权限，不按旧IAM时间阈值联网刷新。 */
    public Actor actor(String userId) {
        if (userId.startsWith("api-key:")) return apiKeys.actor(userId.substring(8));
        Map<String, Object> data = store.findUser(userId)
                .orElseThrow(() -> new ApiException(401, "UNAUTHENTICATED", "真实人员尚未同步或不存在")).data();
        if (!Values.bool(data, "enabled", false))
            throw new ApiException(403, "USER_DISABLED", "人员当前不可用，请刷新人员状态");
        if("AUTH_CONNECTOR".equals(data.get("profileSource"))&&!Values.bool(data,"externalAuthAvailable",false))
            throw new ApiException(403,"AUTH_CONNECTOR_DISABLED","外部认证用户来源已停用");
        Map<String, String> names = new LinkedHashMap<>();
        Values.object(data, "roleNames").forEach((key, value) -> names.put(key, String.valueOf(value)));
        return new Actor(userId, Values.text(data, "name", userId), Values.strings(data, "orgIds"),
                Values.strings(data, "roles"), Values.strings(data, "capabilities"),
                Values.bool(data, "platformAdmin", false), names, "", "");
    }

    /**
     * 后台新执行刷新人员可用性；star 在本地校验，Key 使用独立服务身份校验。
     */
    public Actor freshActor(String userId) {
        if (!userId.startsWith("api-key:")) userhub.requireAvailableUser(userId);
        return actor(userId);
    }

    /**
     * 内置计划只引用平台已有的本地管理员主体，无需创建登录会话。
     */
    public String ensureLocalScheduleOwner() {
        String id = UserHubService.LOCAL_ADMIN_ID;
        if (store.findUser(id).isEmpty()) userhub.requireAvailableUser(id);
        return id;
    }

    /**
     * 内部执行沿用本地管理员首次引导和撤权历史，每次重新校验有效角色。
     */
    public Actor localAdministrator() {
        return localAdministrator("内置计划所属管理员已无执行权限");
    }

    Actor localAdministrator(String forbiddenMessage) {
        String id = UserHubService.LOCAL_ADMIN_ID;
        userhub.requireAvailableUser(id);
        roles.bootstrapAdmin(id);
        Actor actor = actor(id);
        if (!actor.admin()) throw new ApiException(403, "PERMISSION_DENIED", forbiddenMessage);
        return actor;
    }

    /**
     * 撤权和管理范围计算需要读取当前组织，不能因此创建登录会话或联网。
     */
    public List<String> subjectOrganizations(String userId) {
        return Values.strings(store.getUser(userId).data(), "orgIds");
    }

    /** 会话只保存随机令牌摘要；API Key仍走自己的secret及当前状态校验。 */
    public Actor authenticate(String token) {
        if (token == null || token.isBlank()) throw new ApiException(401, "UNAUTHENTICATED", "请先登录");
        if (ApiKeyService.keyToken(token)) return apiKeys.authenticate(token);
        RecordDocument session = store.findLoginSession(digest(token))
                .orElseThrow(() -> new ApiException(401, "SESSION_EXPIRED", "登录已失效"));
        if(!Values.bool(session.data(),"authSourceEnabled",true))throw new ApiException(401,"SESSION_EXPIRED","登录来源已停用，请重新登录");
        String userId = Values.text(session.data(), "userId");
        if (userId.startsWith("api-key:"))
            throw new ApiException(401, "API_KEY_INVALID", "服务身份必须使用平台API Key凭证");
        if (!Instant.parse(Values.text(session.data(), "expiresAt")).isAfter(Instant.now()))
            throw new ApiException(401, "SESSION_EXPIRED", "登录已过期");
        return actor(userId);
    }

    public Actor current(Actor supplied) {
        return actor(supplied.userId()).withRequest(supplied.requestId());
    }

    /** 兼容旧调用点；接口范围已取消，资源服务仍负责实际资源校验。 */
    public void requireApiKeyEndpoint(Actor actor, String method, String path) {
        if (actor.apiKey()) apiKeys.requireEndpoint(actor, method, path);
    }

    /**
     * 确认真实账号或本地 star 并校验临时密码后签发模拟会话。
     */
    public Map<String, Object> login(Map<String, Object> request) {
        if (!"simulated".equals(mode)) throw new ApiException(503, "LOGIN_DISABLED", "当前登录入口已停用");
        for (String field : List.of("userId", "userName"))
            if (request.get(field) != null && !(request.get(field) instanceof String))
                throw new ApiException(400, "VALIDATION_FAILED", "登录标识必须是字符串");
        if (!(request.get("password") instanceof String password) || password.isBlank())
            throw new ApiException(400, "VALIDATION_FAILED", "请输入登录密码，密码必须是非空字符串");
        Map<String, Object> profile = userhub.loginUser(Values.text(request, "userId"), Values.text(request, "userName"));
        String userName = Values.text(profile, "userName");
        // TODO: 临时写死密码为用户名 + agent，后续替换为正式密码校验或统一认证。
        if (userName.isBlank() || !(userName + "agent").equals(password))
            throw new ApiException(401, "INVALID_CREDENTIALS", "用户名或密码错误");
        String id = Values.text(profile, "id");
        if (Values.strings(profile, "roles").isEmpty()) roles.assignDefaultMember(id);
        // 本地 star 和显式配置的真实ID仅引导一次，撤销历史由角色存储校验。
        if (UserHubService.LOCAL_ADMIN_ID.equals(id) || (!bootstrapAdminId.isBlank() && bootstrapAdminId.equals(id))) {
            roles.bootstrapAdmin(id);
        }
        Actor selected = actor(id);
        return Map.of("actor", selected, "token", createBrowserSession(selected, Duration.ofHours(8)));
    }

    String createBrowserSession(Actor actor, Duration lifetime) {
        String token = newToken();
        store.createLoginSession(digest(token), actor.userId(), null, Map.of(
                "userId", actor.userId(), "expiresAt", Instant.now().plus(lifetime).toString(), "kind", "BROWSER"));
        return token;
    }

    public void logout(String token) {
        if (token != null && !token.isBlank()) store.deleteLoginSession(digest(token));
    }

    public Map<String, Object> issueToken(Actor actor, String name) {
        String token = newToken();
        String key = digest(token);
        store.createLoginSession(key, actor.userId(), null,
                Map.of("userId", actor.userId(), "name", name, "kind", "APPLICATION",
                        "expiresAt", Instant.now().plus(Duration.ofDays(30)).toString()));
        return Map.of("id", key, "token", token, "expiresInDays", 30);
    }

    /**
     * 登录页不公开全员资料，也不返回旧固定模拟账号列表。
     */
    public Map<String, Object> mode() {
        return Map.of("mode", mode, "users", List.of());
    }

    public String identityMode() {
        return mode;
    }

    public String newToken() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public String digest(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }
}
