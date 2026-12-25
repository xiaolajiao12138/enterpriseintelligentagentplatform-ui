package com.shenzhenenergy.newplatform.identity;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.PageRequest;
import com.shenzhenenergy.newplatform.core.PageResult;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.operations.ManagementAudit;
import com.shenzhenenergy.newplatform.operations.OperationAudit;
import com.shenzhenenergy.newplatform.persistence.identity.IdentityData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 用户中心提供真实资料；star 是唯一保留的本地管理员，远端查询不持有事务。
 */
@Service
public class UserHubService {
    static final String LOCAL_ADMIN_ID = "star";
    private static final Logger LOG = LoggerFactory.getLogger(UserHubService.class);
    private static final String DIRECTORY_LOCK = "identity:userhub-directory";
    private static final int FULL_SYNC_PAGE_SIZE = 100;
    private static final Set<String> SEARCH_FIELDS = Set.of("displayName", "userName", "workNo", "userId");
    private final IdentityData store;
    private final UserHubClient client;
    private final ManagementAudit audit;

    public UserHubService(IdentityData store, UserHubClient client, ManagementAudit audit) {
        this.store = store;
        this.client = client;
        this.audit = audit;
    }

    /**
     * 除保留管理员的精确查询外，按上游分页回写并返回同一页。
     */
    public PageResult<Map<String, Object>> searchUsers(PageRequest page, String q, String searchBy, String orgId) {
        return searchUsers(page, q, searchBy, orgId, null);
    }

    private static boolean missingId(Object value) {
        return value == null || value instanceof String id && id.isBlank();
    }

    /**
     * scopeRoots仅接收服务端身份范围；null为全范围，空或失效范围不向上游请求全员。
     * 显式orgId须由调用入口先校验许可范围。
     */
    public PageResult<Map<String, Object>> searchUsers(PageRequest page, String q, String searchBy, String orgId, List<String> scopeRoots) {
        String field = searchBy == null || searchBy.isBlank() ? "displayName" : searchBy;
        if (!SEARCH_FIELDS.contains(field))
            throw new ApiException(400, "VALIDATION_FAILED", "查人字段须为姓名、账号、工号或用户ID");
        Map<String, Object> query = new LinkedHashMap<>();
        query.put("page", page.page());
        query.put("size", page.pageSize());
        if (q != null && !q.isBlank()) query.put(field, q.strip());
        String organization = orgId == null || orgId.isBlank() ? null : identifier(orgId, "orgId");
        if (("userId".equals(field) || "userName".equals(field)) && LOCAL_ADMIN_ID.equals(query.get(field))) {
            if (organization != null || scopeRoots != null) return PageResult.of(page, List.of(), 0);
            return PageResult.of(page, page.page() == 1 ? List.of(localAdminUser()) : List.of(), 1);
        }
        Set<String> departments = null;
        if (organization != null || scopeRoots != null) {
            departments = new TreeSet<>();
            for (String root : organization != null ? List.of(organization) : new LinkedHashSet<>(scopeRoots))
                departments.addAll(store.organizationSubtreeIds(root));
            if (departments.isEmpty()) return PageResult.of(page, List.of(), 0);
            query.put("departmentIds", String.join(",", departments));
        }
        UserHubClient.UserPage result = client.users(query);
        if (departments != null) for (Map<String, Object> user : result.items()) {
            if (!(user.get("departmentIds") instanceof String department) || !departments.contains(department))
                throw invalid("用户中心人员页含查询组织范围外或缺少所属部门的人员");
        }
        return PageResult.of(page, synchronizeUsers(result.items()), result.total());
    }

    /**
     * 严格二选一；只有保留的 star 使用本地资料，其余账号须精确查真实人员。
     */
    public Map<String, Object> loginUser(String userId, String userName) {
        boolean byId = userId != null && !userId.isBlank();
        boolean byName = userName != null && !userName.isBlank();
        if (byId == byName) throw new ApiException(400, "VALIDATION_FAILED", "请提供真实用户ID或用户账号中的一项");
        if (byId) return refreshUser(userId);
        String account = userName.strip();
        if (LOCAL_ADMIN_ID.equals(account)) return refreshUser(LOCAL_ADMIN_ID);
        UserHubClient.UserPage result = client.users(Map.of("userName", account, "page", 1, "size", 2));
        if (result.total() == 0 && result.items().isEmpty())
            throw new ApiException(404, "USERHUB_USER_UNAVAILABLE", "用户中心未找到该有效账号");
        if (result.total() != 1 || result.items().size() != 1 || !account.equals(result.items().getFirst().get("userName")))
            throw new ApiException(409, "USERHUB_USER_AMBIGUOUS", "账号查询未得到唯一精确匹配，请使用真实用户ID");
        return synchronizeUsers(result.items()).getFirst();
    }

    /**
     * 新增人员授权与后台新执行的显式刷新入口，普通请求不触发远端查询。
     */
    public void requireAvailableUser(String userId) {
        refreshUser(userId);
    }

    /**
     * 时间戳仅表示本地初始化；已初始化资料不重写，墓碑仍由存储层拒绝恢复。
     */
    private Map<String, Object> localAdminUser() {
        return store.locked("user:" + LOCAL_ADMIN_ID, () -> store.findUser(LOCAL_ADMIN_ID).orElseGet(() -> {
            String at = Instant.now().toString();
            return store.saveUser(LOCAL_ADMIN_ID, LOCAL_ADMIN_ID, null,
                    Map.of("profileSource","LOCAL","id", LOCAL_ADMIN_ID, "userName", LOCAL_ADMIN_ID, "name", "平台管理员",
                            "enabled", true, "orgIds", List.of(), "profileSyncedAt", at, "membershipSyncedAt", at));
        }).data());
    }

    /**
     * 只有指定ID的精确查无才停用这个本地人员，分页缺席不改变其他人员。
     */
    public Map<String, Object> refreshUser(String userId) {
        String id = identifier(userId, "userId");
        Map<String,Object> local=store.findUser(id).map(RecordDocument::data).orElse(Map.of());
        if("AUTH_CONNECTOR".equals(local.get("profileSource"))) {
            if(!Values.bool(local,"enabled",false)||!Values.bool(local,"externalAuthAvailable",false))throw new ApiException(403,"USER_DISABLED","外部认证用户或来源当前不可用");
            return local;
        }
        if (LOCAL_ADMIN_ID.equals(id)) {
            Map<String, Object> profile = localAdminUser();
            if (!Values.bool(profile, "enabled", false))
                throw new ApiException(403, "USER_DISABLED", "本地管理员已停用");
            return profile;
        }
        UserHubClient.UserPage result = client.users(Map.of("userId", id, "page", 1, "size", 2));
        if (result.items().isEmpty() && result.total() == 0) {
            store.findUser(id).ifPresent(previous -> store.saveUser(id, id, null, Map.of("enabled", false)));
            throw new ApiException(404, "USERHUB_USER_UNAVAILABLE", "用户中心未找到该有效人员");
        }
        if (result.total() != 1 || result.items().size() != 1 || !id.equals(userId(result.items().getFirst())))
            throw invalid("按用户ID查询未返回唯一对应人员");
        return synchronizeUsers(result.items()).getFirst();
    }

    /**
     * 已确认无筛选即完整目录；整批合法且非空后更新，并标记本批缺席部门。
     */
    public Map<String, Object> syncDepartments() {
        String batch = UUID.randomUUID().toString();
        String at = Instant.now().toString();
        Map<String, Map<String, Object>> departments = new LinkedHashMap<>();
        for (Map<String, Object> source : client.departments(Map.of())) {
            String id = identifier(normalizeDepartmentId(source.get("id")), "queryDepartment.id");
            Map<String, Object> department = department(id, source, batch, at);
            if (departments.putIfAbsent(id, department) != null)
                throw invalid("部门全量数据含重复ID");
        }
        if (departments.isEmpty()) throw invalid("完整部门目录为空，本次保留现有目录");
        validateTree(departments, departments.keySet(), null, null);
        store.locked(DIRECTORY_LOCK, () -> {
            saveDepartments(departments);
            store.markMissingOrganizations(batch);
            return null;
        });
        return Map.of("batchId", batch, "syncedAt", at, "count", departments.size());
    }

    /**
     * 固定夜间同步与人工同步使用同一流程，失败只记录安全错误码。
     */
    @Scheduled(cron = "${platform.userhub.department-sync-cron:0 0 2 * * *}", zone = "${platform.userhub.department-sync-zone:Asia/Shanghai}")
    public void nightlyDepartments() {
        Actor task = new Actor("system:directory-sync", "组织目录同步任务", List.of(), List.of())
                .withRequest(UUID.randomUUID().toString());
        try {
            Map<String, Object> result = audit.record(task, "ORGANIZATION_SYNC_COMPLETED", "ORGANIZATION_DIRECTORY", null,
                    this::syncDepartments, value -> new OperationAudit.Target("ORGANIZATION_SYNC_BATCH",
                            Values.text(value, "batchId"), "组织目录同步批次", null, null, "SYSTEM_TASK"));
            LOG.info("部门目录同步成功 batch={} count={}", result.get("batchId"), result.get("count"));
        } catch (RuntimeException error) {
            LOG.warn("部门目录同步失败 code={}", error instanceof ApiException api ? api.code() : "DIRECTORY_SYNC_FAILED");
        }
    }

    /**
     * 逐页复用人员回写事务。上游人员页没有快照游标，发现分页漂移时保留已提交结果。
     */
    public Map<String, Object> syncAllUsers(String batchId, String traceId) {
        long started = System.nanoTime();
        long total = -1;
        long scannedCount = 0;
        int page = 1;
        int committedCount = 0;
        int skippedDeletedUserCount = 0;
        int skippedDeletedDepartmentUserCount = 0;
        int skippedUnavailableDepartmentUserCount = 0;
        Set<String> seenUserIds = new HashSet<>();
        LOG.info("userhub_full_sync outcome=STARTED batchId={} requestId={} traceId={} pageSize={}",
                batchId, batchId, traceId, FULL_SYNC_PAGE_SIZE);
        try {
            for (; ; page++) {
                UserHubClient.UserPage result = client.users(Map.of("page", page, "size", FULL_SYNC_PAGE_SIZE));
                if (page == 1) total = result.total();
                if (total != result.total() || result.items().size() != Math.min(FULL_SYNC_PAGE_SIZE, total - scannedCount)) {
                    throw invalid("全量同步期间用户中心总数或分页条数变化，请重新执行全量同步");
                }
                // 分页按上游记录推进，只有具有目录主键的记录才能写回平台。
                var identifiableUsers = result.items().stream()
                        .filter(user -> !missingId(user.get("userId")) || !missingId(user.get("id"))).toList();
                UserSyncPage synced = synchronizeUsers(identifiableUsers, seenUserIds);
                committedCount += identifiableUsers.size() - synced.skippedDeletedUsers()
                        - synced.skippedDeletedDepartmentUsers() - synced.skippedUnavailableDepartmentUsers();
                skippedDeletedUserCount += synced.skippedDeletedUsers();
                skippedDeletedDepartmentUserCount += synced.skippedDeletedDepartmentUsers();
                skippedUnavailableDepartmentUserCount += synced.skippedUnavailableDepartmentUsers();
                scannedCount += result.items().size();
                LOG.info("userhub_full_sync_page outcome=COMMITTED batchId={} requestId={} traceId={} page={} count={} skippedCount={}"
                                + " skippedDeletedUserCount={} skippedDeletedDepartmentUserCount={} skippedUnavailableDepartmentUserCount={} total={}",
                        batchId, batchId, traceId, page, committedCount, scannedCount - committedCount,
                        skippedDeletedUserCount, skippedDeletedDepartmentUserCount, skippedUnavailableDepartmentUserCount, total);
                if (scannedCount == total) break;
            }
            long skippedCount = scannedCount - committedCount;
            if (total > 0 && seenUserIds.isEmpty()) {
                throw invalid("用户中心人员分页的全部记录均缺少 userId 和 id");
            }
            LOG.info("userhub_full_sync outcome={} batchId={} requestId={} traceId={} pages={} count={} skippedCount={}"
                            + " skippedDeletedUserCount={} skippedDeletedDepartmentUserCount={} skippedUnavailableDepartmentUserCount={} total={} durationMs={}",
                    skippedCount == 0 ? "SUCCESS" : "SUCCESS_WITH_SKIPS", batchId, batchId, traceId, page,
                    committedCount, skippedCount, skippedDeletedUserCount, skippedDeletedDepartmentUserCount,
                    skippedUnavailableDepartmentUserCount, total, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            return Map.of("batchId", batchId, "syncedAt", Instant.now().toString(), "count", committedCount,
                    "skippedCount", skippedCount, "skippedDeletedUserCount", skippedDeletedUserCount,
                    "skippedDeletedDepartmentUserCount", skippedDeletedDepartmentUserCount,
                    "skippedUnavailableDepartmentUserCount", skippedUnavailableDepartmentUserCount, "total", total, "pages", page);
        } catch (RuntimeException error) {
            String errorCode = error instanceof ApiException api ? api.code() : "INTERNAL_ERROR";
            String detail = "USERHUB_INVALID_RESPONSE".equals(errorCode) ? error.getMessage() : "";
            LOG.warn("userhub_full_sync outcome=FAILED batchId={} requestId={} traceId={} failedPage={} committedCount={} skippedCount={}"
                            + " skippedDeletedUserCount={} skippedDeletedDepartmentUserCount={} skippedUnavailableDepartmentUserCount={} errorCode={} detail={} durationMs={}",
                    batchId, batchId, traceId, page, committedCount, scannedCount - committedCount,
                    skippedDeletedUserCount, skippedDeletedDepartmentUserCount, skippedUnavailableDepartmentUserCount, errorCode, detail,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            throw error;
        }
    }

    private List<Map<String, Object>> synchronizeUsers(List<Map<String, Object>> sources) {
        return synchronizeUsers(sources, null).items();
    }

    private UserSyncPage synchronizeUsers(List<Map<String, Object>> sources, Set<String> seenUserIds) {
        if (sources.isEmpty()) return new UserSyncPage(List.of(), 0, 0, 0);
        boolean fullSync = seenUserIds != null;
        String at = Instant.now().toString();
        Map<String, Map<String, Object>> users = new LinkedHashMap<>();
        for (Map<String, Object> source : sources) {
            String id = userId(source);
            if (users.putIfAbsent(id, source) != null) throw invalid("同一用户页含重复ID");
            if (fullSync && seenUserIds.contains(id))
                throw invalid("全量同步期间用户中心跨页返回重复人员，请重新执行全量同步");
        }
        List<String> pageUserIds = List.copyOf(users.keySet());
        Set<String> deletedUsers = fullSync ? store.deletedDirectoryUsers(pageUserIds) : Set.of();
        users.keySet().removeAll(deletedUsers);
        Set<String> needed = new LinkedHashSet<>();
        users.replaceAll((id, source) -> {
            var profile = user(id, source, at, fullSync);
            needed.addAll(Values.strings(profile, "orgIds"));
            return profile;
        });
        Map<String, DepartmentSkipReason> blockedDepartments = fullSync ? new LinkedHashMap<>() : null;
        Map<String, Map<String, Object>> departments = missingDepartments(needed, at, blockedDepartments);
        int skippedDeletedDepartmentUsers = 0;
        int skippedUnavailableDepartmentUsers = 0;
        if (fullSync && !blockedDepartments.isEmpty()) {
            var profiles = users.values().iterator();
            while (profiles.hasNext()) {
                var orgIds = Values.strings(profiles.next(), "orgIds");
                if (orgIds.isEmpty()) continue;
                var reason = blockedDepartments.get(orgIds.getFirst());
                if (reason == null) continue;
                profiles.remove();
                if (reason == DepartmentSkipReason.DELETED) skippedDeletedDepartmentUsers++;
                else skippedUnavailableDepartmentUsers++;
            }
        }
        // 与夜间全量共用部门目录事务锁，防止补查写入和全量缺席标记互相覆盖。
        var savedUsers = users.isEmpty() ? List.<Map<String, Object>>of() : store.locked(DIRECTORY_LOCK, () -> {
            saveDepartments(departments);
            List<String> sortedUserIds = users.keySet().stream().sorted().toList();
            if (fullSync) {
                for (String id : sortedUserIds) store.saveDirectoryUser(id, users.get(id));
                return List.<Map<String, Object>>of();
            }
            Map<String, Map<String, Object>> saved = new LinkedHashMap<>();
            for (String id : sortedUserIds) {
                saved.put(id, store.saveUser(id, id, null, users.get(id)).data());
            }
            return users.keySet().stream().map(saved::get).toList();
        });
        if (fullSync) seenUserIds.addAll(pageUserIds);
        return new UserSyncPage(savedUsers, deletedUsers.size(), skippedDeletedDepartmentUsers, skippedUnavailableDepartmentUsers);
    }

    private Map<String, Map<String, Object>> missingDepartments(Set<String> ids, String at,
                                                                Map<String, DepartmentSkipReason> blockedDepartments) {
        Map<String, Map<String, Object>> result = new LinkedHashMap<>();
        Map<String, IdentityData.DirectoryOrganization> localDepartments = new LinkedHashMap<>();
        if (blockedDepartments != null) {
            store.deletedDirectoryBranches(List.copyOf(ids)).forEach(id -> blockedDepartments.put(id, DepartmentSkipReason.DELETED));
        }
        ArrayDeque<String> pending = new ArrayDeque<>(ids);
        String batch = "lookup:" + UUID.randomUUID();
        while (!pending.isEmpty()) {
            String id = pending.removeFirst();
            if (localDepartments.containsKey(id) || (blockedDepartments != null && blockedDepartments.containsKey(id)))
                continue;
            var existing = store.directoryOrganization(id);
            localDepartments.put(id, existing);
            if (existing.synchronizedEntry()) {
                // 全量同步也核对本地已同步部门的祖先，缺失时仍使用真实上游补查。
                if (blockedDepartments != null && !existing.parentId().isBlank()) pending.addLast(existing.parentId());
                continue;
            }
            if (blockedDepartments != null && existing.deleted()) {
                blockedDepartments.put(id, DepartmentSkipReason.DELETED);
                continue;
            }
            Map<String, Object> matched = null;
            for (Map<String, Object> source : client.departments(Map.of("id", id))) {
                if (id.equals(normalizeDepartmentId(source.get("id")))) {
                    if (matched != null) throw invalid("部门补查返回重复ID");
                    matched = department(id, source, batch, at);
                }
            }
            if (matched == null) {
                if (blockedDepartments == null)
                    throw new ApiException(502, "USERHUB_DEPARTMENT_UNAVAILABLE", "用户所属部门或其祖先未能完整取得");
                blockedDepartments.put(id, DepartmentSkipReason.UNAVAILABLE);
                continue;
            }
            result.put(id, matched);
            String parent = Values.text(matched, "parentId");
            if (!parent.isBlank()) pending.addLast(parent);
        }
        Set<String> roots = blockedDepartments == null ? result.keySet() : ids;
        validateTree(result, roots, localDepartments, blockedDepartments);
        if (blockedDepartments != null) result.keySet().removeAll(blockedDepartments.keySet());
        return result;
    }

    private void validateTree(Map<String, Map<String, Object>> departments, Set<String> roots,
                              Map<String, IdentityData.DirectoryOrganization> localDepartments,
                              Map<String, DepartmentSkipReason> blockedDepartments) {
        Set<String> finished = new HashSet<>();
        for (String start : roots) {
            Set<String> path = new LinkedHashSet<>();
            String id = start;
            while (!id.isBlank() && !finished.contains(id) && (blockedDepartments == null || !blockedDepartments.containsKey(id))) {
                if (!path.add(id)) throw invalid("部门父关系存在环");
                Map<String, Object> row = departments.get(id);
                if (row == null && localDepartments != null) {
                    var existing = localDepartments.computeIfAbsent(id, store::directoryOrganization);
                    if (existing.synchronizedEntry()) {
                        id = existing.parentId();
                        continue;
                    }
                }
                if (row == null) throw invalid("部门目录缺少真实父节点");
                id = Values.text(row, "parentId");
            }
            if (blockedDepartments != null) {
                var reason = blockedDepartments.get(id);
                if (reason != null) path.forEach(branchId -> blockedDepartments.put(branchId, reason));
            }
            finished.addAll(path);
        }
    }

    private void saveDepartments(Map<String, Map<String, Object>> departments) {
        for (String id : departments.keySet().stream().sorted().toList())
            store.saveOrganization(id, null, null, departments.get(id));
    }

    private Map<String, Object> user(String id, Map<String, Object> source, String at, boolean fullSync) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", id);
        for (String field : List.of("userName", "workNo", "phone", "email", "telPhone", "sex", "state", "companyIds", "companyNames", "positionIds", "positionNames"))
            copyText(source, data, field);
        copyInteger(source, data, "deleted");
        if (source.containsKey("displayName") && source.get("displayName") != null) {
            copyText(source, data, "displayName");
            data.put("name", data.remove("displayName"));
        } else if (!fullSync && store.findUser(id).isEmpty()) {
            data.put("name", Values.text(data, "userName", id));
        }
        // 用户已确认此接口只返回有效人员，state/deleted为空不能据此停用。
        data.put("enabled", true);
        data.put("profileSyncedAt", at);
        if (source.containsKey("departmentIds") && source.get("departmentIds") != null) {
            if (!(source.get("departmentIds") instanceof String department)) throw invalid("departmentIds必须是字符串");
            if (department.contains(",")) throw invalid("当前接入约定仅支持一个所属部门");
            data.put("orgIds", department.isBlank() ? List.of() : List.of(identifier(department, "selectPageQuery.departmentIds")));
            data.put("membershipSyncedAt", at);
        }
        return data;
    }

    private String userId(Map<String, Object> source) {
        String primary = source.get("userId") == null ? "id" : "userId";
        String id = identifier(source.get(primary), "selectPageQuery." + primary);
        if (source.get("id") != null && !id.equals(source.get("id"))) throw invalid("用户id与userId不一致");
        if (LOCAL_ADMIN_ID.equals(id)) throw invalid("用户中心返回了平台保留的本地管理员ID");
        return id;
    }

    private Map<String, Object> department(String id, Map<String, Object> source, String batch, String at) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", id);
        if (!(source.get("name") instanceof String name) || name.isBlank()) throw invalid("部门名称缺失");
        data.put("name", name);
        Object parent = normalizeDepartmentId(source.get("parentId"));
        data.put("parentId", parent == null || "".equals(parent) ? "" : identifier(parent, "queryDepartment.parentId"));
        data.put("type", "DEPARTMENT");
        if (source.containsKey("companyId")) {
            Object companyId = normalizeDepartmentId(source.get("companyId"));
            if (companyId != null && !(companyId instanceof String))
                throw invalid("queryDepartment.companyId 必须为字符串、Long 整数或 null");
            data.put("companyId", companyId);
        }
        for (String field : List.of("code", "companyName", "parentName", "description", "fullName", "state"))
            copyText(source, data, field);
        for (String field : List.of("level", "isLeaf", "deleted")) copyInteger(source, data, field);
        data.put("enabled", !"0".equals(data.get("state")) && !Long.valueOf(1).equals(data.get("deleted")));
        data.put("directoryPresent", true);
        data.put("syncedAt", at);
        data.put("syncBatch", batch);
        return data;
    }

    private Object normalizeDepartmentId(Object value) {
        Long number = UserHubClient.integer(value);
        return number == null ? value : number.toString();
    }

    private void copyText(Map<String, Object> source, Map<String, Object> target, String field) {
        if (!source.containsKey(field)) return;
        Object value = source.get(field);
        if (value != null && !(value instanceof String)) throw invalid(field + "必须是字符串或null");
        target.put(field, value);
    }

    private void copyInteger(Map<String, Object> source, Map<String, Object> target, String field) {
        if (!source.containsKey(field)) return;
        Object value = source.get(field);
        if (value == null) target.put(field, null);
        else if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long)
            target.put(field, ((Number) value).longValue());
        else throw invalid(field + "必须是整数或null");
    }

    private String identifier(Object value, String field) {
        if (value == null) throw invalid(field + " 缺少目录 ID");
        if (!(value instanceof String id)) throw invalid(field + " 目录 ID 类型无效");
        if (id.isBlank() || !id.equals(id.strip()) || id.length() > 240)
            throw invalid(field + " 目录 ID 长度或空白格式无效");
        if (id.startsWith("api-key:") || id.startsWith("system:"))
            throw invalid(field + " 目录 ID 使用保留前缀");
        return id;
    }

    private enum DepartmentSkipReason {DELETED, UNAVAILABLE}

    private record UserSyncPage(List<Map<String, Object>> items, int skippedDeletedUsers,
                                int skippedDeletedDepartmentUsers, int skippedUnavailableDepartmentUsers) {
    }

    private ApiException invalid(String message) {
        return new ApiException(502, "USERHUB_INVALID_RESPONSE", message);
    }
}
