package com.shenzhenenergy.newplatform.assets;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.capabilities.AttachmentModelConnections;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.operations.AuditChainService;
import com.shenzhenenergy.newplatform.operations.OperationAuditService;
import com.shenzhenenergy.newplatform.persistence.access.AccessData;
import com.shenzhenenergy.newplatform.persistence.access.AccessMapper;
import com.shenzhenenergy.newplatform.persistence.assets.AssetData;
import com.shenzhenenergy.newplatform.persistence.identity.IdentityData;
import com.shenzhenenergy.newplatform.persistence.identity.IdentityMapper;
import com.shenzhenenergy.newplatform.persistence.operations.AuditHeadRow;
import com.shenzhenenergy.newplatform.persistence.operations.AuditRow;
import com.shenzhenenergy.newplatform.persistence.operations.OperationsData;
import com.shenzhenenergy.newplatform.persistence.operations.OperationsMapper;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import com.shenzhenenergy.newplatform.persistence.shared.TransactionMapper;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

/**
 * 真实资源发布入口配合内存持久化、审计和权限替身，不连接业务库或模型。
 */
public final class AttachmentModelResourceProbe {
    private static final String EMBEDDING = "system-attachment-embedding";
    private static final String VISION = "system-attachment-vision";
    private static final Actor ADMIN = actor("admin", true);
    private static int checks;

    public static void main(String[] args) throws Exception {
        idempotencyAndVersions();
        protectedManagementAndOrdinaryModels();
        identitiesAndDisabledState();
        concurrentInitialization();
        System.out.println("ATTACHMENT_MODEL_RESOURCES_PASSED checks=" + checks);
    }

    private static void idempotencyAndVersions() {
        Fixture f = new Fixture();
        equal(EMBEDDING, ensure(f.resources, ADMIN, EMBEDDING, config("EMBEDDING")), "返回真实固定资源ID");
        var first = f.assets.getResource(EMBEDDING);
        equal(ADMIN.userId(), first.ownerId(), "执行管理员为创建者");
        equal("PUBLISHED", first.data().get("status"), "首次创建并发布");
        equal(1L, Values.number(first.data(), "publishedVersion", 0), "首次版本");
        equal(2, f.audits.size(), "创建与发布走既有审计");
        ensure(f.resources, ADMIN, EMBEDDING, config("EMBEDDING"));
        equal(first.version(), f.assets.getResource(EMBEDDING).version(), "相同配置不保存草稿");
        equal(1, f.assets.versions.size(), "相同配置不发版");
        equal(2, f.audits.size(), "相同配置不重复审计");
        var next = new LinkedHashMap<>(config("EMBEDDING"));
        next.put("model", "embedding-v2");
        ensure(f.resources, ADMIN, EMBEDDING, next);
        equal(2L, Values.number(f.assets.getResource(EMBEDDING).data(), "publishedVersion", 0), "非秘密配置变化正常增版");
        equal("embedding-v1", Values.object(f.assets.versions.get(EMBEDDING + ":1").data(), "config").get("model"), "历史版本不可变");
        equal(4, f.audits.size(), "更新与发布走既有审计");
        for (String field : List.of("apiKey", "credentialRef", "headers")) {
            var secret = new LinkedHashMap<>(next);
            secret.put(field, "synthetic-private-value");
            rejects("VALIDATION_FAILED", () -> ensure(f.resources, ADMIN, EMBEDDING, secret));
        }
        equal(false, f.assets.rows.toString().contains("synthetic-private-value"), "秘密不入资源");
        equal(false, f.assets.versions.toString().contains("synthetic-private-value"), "秘密不入发布快照");
        equal(false, f.audits.stream().anyMatch(row -> row.hashBodyJson.contains("synthetic-private-value")), "秘密不入审计");
        Fixture vision = new Fixture();
        var firstConnection = new AttachmentModelConnections("", "", "", "https://vision.invalid/v1", "vision-model", "synthetic-first-key", 16384);
        var nextConnection = new AttachmentModelConnections("", "", "", "https://vision.invalid/v1", "vision-model", "synthetic-next-key", 16384);
        ensure(vision.resources, ADMIN, VISION, firstConnection.resourceConfig(VISION));
        ensure(vision.resources, ADMIN, VISION, nextConnection.resourceConfig(VISION));
        equal(1, vision.assets.versions.size(), "轮换key及Integer配置回读不增版");
        equal(16384L, Values.object(vision.assets.getResource(VISION).data(), "config").get("maxTokens"), "输出上限按类型化Long持久化");
        equal(false, vision.audits.stream().anyMatch(row -> row.hashBodyJson.contains("synthetic-first-key") || row.hashBodyJson.contains("synthetic-next-key")), "轮换前后key不入审计");
    }

    private static void protectedManagementAndOrdinaryModels() {
        Fixture f = new Fixture();
        ensure(f.resources, ADMIN, EMBEDDING, config("EMBEDDING"));
        rejects("NOT_FOUND", () -> f.resources.get(ADMIN, EMBEDDING, true));
        equal(EMBEDDING, f.resources.get(ADMIN, EMBEDDING).get("id"), "通用资源引用可读取固定模型");
        rejects("ATTACHMENT_MODEL_MANAGED", () -> f.resources.create(ADMIN, Map.of("id", EMBEDDING)));
        rejects("ATTACHMENT_MODEL_MANAGED", () -> f.resources.update(ADMIN, EMBEDDING, Map.of("config", config("VISION"))));
        rejects("ATTACHMENT_MODEL_MANAGED", () -> f.resources.publish(ADMIN, EMBEDDING));
        rejects("ATTACHMENT_MODEL_MANAGED", () -> f.resources.delete(ADMIN, EMBEDDING));
        var ordinary = f.resources.create(ADMIN, Map.of("type", "MODEL", "name", "普通模型", "ownerOrgId", "", "config", config("EMBEDDING")));
        String id = Values.text(ordinary, "id");
        equal(false, EMBEDDING.equals(id) || VISION.equals(id), "普通模型保持独立ID");
        f.resources.publish(ADMIN, id);
        f.resources.update(ADMIN, id, Map.of("name", "普通模型更新"));
        equal("普通模型更新", f.resources.get(ADMIN, id, true).get("name"), "资源目录链接可读取普通模型");
        f.resources.publish(ADMIN, id);
        equal(2L, Values.number(f.resources.get(ADMIN, id), "publishedVersion", 0), "普通发布不受影响");
    }

    private static void identitiesAndDisabledState() {
        Fixture f = new Fixture();
        rejects("ATTACHMENT_MODEL_ADMIN_ONLY", () -> ensure(f.resources, actor("admin", false), EMBEDDING, config("EMBEDDING")));
        rejects("VALIDATION_FAILED", () -> ensure(f.resources, ADMIN, "ordinary", config("EMBEDDING")));
        rejects("VALIDATION_FAILED", () -> ensure(f.resources, ADMIN, EMBEDDING, config("VISION")));
        ensure(f.resources, ADMIN, EMBEDDING, config("EMBEDDING"));
        ensure(f.resources, actor("another-admin", true), EMBEDDING, config("EMBEDDING"));
        equal(ADMIN.userId(), f.assets.getResource(EMBEDDING).ownerId(), "不同管理员复用且保留首次创建者");
        rejects("ATTACHMENT_MODEL_ADMIN_ONLY", () -> f.resources.disable(actor("admin", false), EMBEDDING));
        f.resources.disable(ADMIN, EMBEDDING);
        rejects("RESOURCE_DISABLED", () -> ensure(f.resources, ADMIN, EMBEDDING, config("EMBEDDING")));
        equal("DISABLED", f.assets.getResource(EMBEDDING).data().get("status"), "自动初始化不解除停用");
        equal(1, f.assets.versions.size(), "停用后不发新版本");
        rejects("ATTACHMENT_MODEL_ADMIN_ONLY", () -> f.resources.publish(actor("admin", false), EMBEDDING));
        rejects("VERSION_CONFLICT", () -> f.resources.publish(ADMIN, EMBEDDING, 0L));
        f.resources.publish(actor("another-admin", true), EMBEDDING);
        equal("PUBLISHED", f.assets.getResource(EMBEDDING).data().get("status"), "管理员经原发布入口显式恢复");
        equal(1, f.assets.versions.size(), "显式恢复不产生空模型版本");
        equal("RESOURCE_ENABLED", f.audits.getLast().actionCode, "显式恢复有独立状态审计");
        ensure(f.resources, ADMIN, EMBEDDING, config("EMBEDDING"));
        equal(1, f.assets.versions.size(), "恢复后自动任务复用既有版本");
        f.resources.disable(ADMIN, EMBEDDING);
        var tampered = new LinkedHashMap<>(f.assets.getResource(EMBEDDING).data());
        tampered.put("config", Map.of("baseUrl", "https://tampered.invalid", "model", "other", "capabilities", List.of("EMBEDDING")));
        f.assets.saveResource(EMBEDDING, ADMIN.userId(), EMBEDDING, tampered);
        rejects("ATTACHMENT_MODEL_CONFLICT", () -> f.resources.publish(ADMIN, EMBEDDING));
        equal("DISABLED", f.assets.getResource(EMBEDDING).data().get("status"), "快照不一致不能借恢复改服务地址");
        Fixture collision = new Fixture();
        collision.assets.createResource(EMBEDDING, ADMIN.userId(), EMBEDDING, Map.of("type", "MODEL", "description", "普通历史模型", "config", config("EMBEDDING")));
        rejects("ATTACHMENT_MODEL_CONFLICT", () -> ensure(collision.resources, ADMIN, EMBEDDING, config("EMBEDDING")));
        equal("普通历史模型", collision.assets.getResource(EMBEDDING).data().get("description"), "固定ID冲突不抢占已有普通模型");
    }

    private static void concurrentInitialization() throws Exception {
        Fixture f = new Fixture();
        var ready = new CountDownLatch(2);
        var go = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = new ArrayList<java.util.concurrent.Future<String>>();
            for (int i = 0; i < 2; i++)
                tasks.add(executor.submit(() -> {
                    ready.countDown();
                    go.await();
                    return ensure(f.resources, ADMIN, EMBEDDING, config("EMBEDDING"));
                }));
            ready.await();
            go.countDown();
            for (var task : tasks) equal(EMBEDDING, task.get(), "并行任务取得同一资源");
        }
        equal(1, f.assets.rows.size(), "并行首次创建只写一个资源");
        equal(1, f.assets.versions.size(), "并行首次创建只发布一次");
        equal(2, f.audits.size(), "并行只记录一次创建与发布");
    }

    private static Map<String, Object> config(String capability) {
        return Map.of("baseUrl", "https://model.invalid/v1",
                "model", capability.toLowerCase() + "-v1", "capabilities", List.of(capability));
    }

    private static Actor actor(String id, boolean admin) {
        return new Actor(id, id, List.of(), List.of(), List.of(), admin, Map.of(), "", "");
    }

    private static String ensure(ResourceService service, Actor actor, String id, Map<String, Object> config) {
        try {
            return (String) ResourceService.class.getMethod("ensureAttachmentModel", Actor.class, String.class, Map.class).invoke(service, actor, id, config);
        } catch (InvocationTargetException error) {
            if (error.getCause() instanceof RuntimeException cause) throw cause;
            throw new AssertionError(error.getCause());
        } catch (ReflectiveOperationException error) {
            throw new AssertionError("缺少固定附件模型发布入口", error);
        }
    }

    private static void rejects(String code, Runnable work) {
        try {
            work.run();
            throw new AssertionError("expected " + code);
        } catch (ApiException error) {
            equal(code, error.code(), "业务拒绝码");
        }
    }

    private static void equal(Object expected, Object actual, String label) {
        checks++;
        if (!java.util.Objects.equals(expected, actual))
            throw new AssertionError(label + " expected=" + expected + " actual=" + actual);
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, java.lang.reflect.InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler);
    }

    private static final class Fixture {
        final Assets assets = new Assets();
        final List<AuditRow> audits = new ArrayList<>();
        final ResourceService resources;
        AuditHeadRow head;

        Fixture() {
            PlatformTransactionManager manager = new PlatformTransactionManager() {
                public TransactionStatus getTransaction(TransactionDefinition definition) {
                    return new SimpleTransactionStatus();
                }

                public void commit(TransactionStatus status) {
                }

                public void rollback(TransactionStatus status) {
                }
            };
            var support = new PersistenceSupport(new ObjectMapper(), proxy(TransactionMapper.class, (p, m, a) -> null), new TransactionTemplate(manager));
            var operations = new OperationsData(proxy(OperationsMapper.class, (p, m, a) -> switch (m.getName()) {
                case "findAuditHead" -> head;
                case "chainedAuditCount" -> (long) audits.size();
                case "findAudit" -> audits.stream().filter(row -> row.id.equals(a[0])).findFirst().orElse(null);
                case "insertAudit" -> {
                    audits.add((AuditRow) a[0]);
                    yield 1;
                }
                case "insertAuditHead", "updateAuditHead" -> {
                    head = (AuditHeadRow) a[0];
                    yield 1;
                }
                case "auditOrganizations" -> List.of();
                default -> throw new AssertionError("意外审计调用 " + m.getName());
            }), support);
            var access = new AccessService(null, assets, null, null) {
                public boolean can(Actor actor, String id, String action) {
                    return actor.admin();
                }

                @Override
                public Map<String, List<String>> actionsForResources(Actor actor, List<RecordDocument> resources) {
                    var actions = new LinkedHashMap<String, List<String>>();
                    for (var resource : resources)
                        actions.put(resource.id(), actor.admin() ? List.of("USE", "VIEW", "EDIT", "PUBLISH", "ASSIGN") : List.of());
                    return actions;
                }

                public void require(Actor actor, String id, String action) {
                    if (!actor.admin()) throw new ApiException(403, "PERMISSION_DENIED", "fixture denied");
                }

                public void validatePublicationGraph(Actor actor, String id, Map<String, Object> candidate) {
                    equal(List.of(), Values.strings(candidate, "bindings"), "模型发布保留依赖校验");
                }
            };
            var identities = new IdentityData(proxy(IdentityMapper.class, (p, m, a) -> null), support);
            var grants = new AccessData(proxy(AccessMapper.class, (p, m, a) -> null), support);
            var audit = new OperationAuditService(new AuditChainService(operations, support, manager), support);
            resources = new ResourceService(assets, grants, identities, access, null, audit, new AgentAvatarService(assets, null, access), null);
        }
    }

    private static final class Assets extends AssetData {
        final Map<String, RecordDocument> rows = new LinkedHashMap<>();
        final Map<String, RecordDocument> versions = new LinkedHashMap<>();

        Assets() {
            super(null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        }

        public synchronized <T> T locked(String key, Supplier<T> work) {
            TransactionSynchronizationManager.initSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(true);
            try {
                T result = work.get();
                TransactionSynchronizationManager.getSynchronizations().forEach(sync -> sync.beforeCommit(false));
                return result;
            } finally {
                TransactionSynchronizationManager.clear();
            }
        }

        public Optional<RecordDocument> findResource(String id) {
            return Optional.ofNullable(rows.get(id));
        }

        public Optional<RecordDocument> findResourceVersion(String id) {
            return Optional.ofNullable(versions.get(id));
        }

        public RecordDocument createResource(String id, String owner, String resource, Map<String, Object> data) {
            if (rows.containsKey(id)) throw new AssertionError("重复创建");
            return saveResource(id, owner, resource, data);
        }

        public RecordDocument saveResource(String id, String owner, String resource, Map<String, Object> data) {
            var old = rows.get(id);
            var row = new RecordDocument("resource", id, owner, resource, new LinkedHashMap<>(data), old == null ? 1 : old.version() + 1, "", "");
            rows.put(id, row);
            return row;
        }

        public RecordDocument createResourceVersion(String id, String owner, String resource, Map<String, Object> data) {
            if (versions.containsKey(id)) throw new AssertionError("覆盖不可变版本");
            var row = new RecordDocument("resource-version", id, owner, resource, new LinkedHashMap<>(data), 1, "", "");
            versions.put(id, row);
            return row;
        }
    }
}
