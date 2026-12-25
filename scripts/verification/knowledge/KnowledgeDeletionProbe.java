import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.assets.ResourceService;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.identity.IdentityService;
import com.shenzhenenergy.newplatform.operations.OperationAuditService;
import com.shenzhenenergy.newplatform.persistence.access.AccessData;
import com.shenzhenenergy.newplatform.persistence.access.AccessMapper;
import com.shenzhenenergy.newplatform.persistence.assets.AssetData;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/** 使用真实资源删除和权限服务，资源与授权数据均为合成数据。 */
public class KnowledgeDeletionProbe {
    public static void main(String[] args) {
        var assets = new Assets();
        assets.add("mine", "owner", "KNOWLEDGE", "DRAFT");
        assets.add("shared", "owner", "KNOWLEDGE", "PUBLISHED");
        assets.add("disabled", "owner", "KNOWLEDGE", "DISABLED");
        assets.add("tool", "owner", "TOOL", "PUBLISHED");

        Actor owner = actor("owner", false), editor = actor("editor", false), admin = actor("admin", true);
        var identity = new IdentityService(null, null, null, null, "disabled", "") {
            @Override
            public Actor current(Actor supplied) {
                return supplied.userId().equals(editor.userId()) ? editor : supplied;
            }
        };
        var mapper = (AccessMapper) Proxy.newProxyInstance(AccessMapper.class.getClassLoader(), new Class<?>[]{AccessMapper.class},
                (proxy, method, arguments) -> {
                    if (!method.getName().equals("matchingBundleActions")) throw new AssertionError(method.getName());
                    return editor.userId().equals(arguments[0]) && "EDIT".equals(arguments[3])
                            ? List.of(Map.of("type", "DIRECT_BUNDLE", "action", "EDIT")) : List.of();
                });
        var bundles = new AccessData(mapper, null);
        var access = new AccessService(bundles, assets, null, identity);
        var audit = new OperationAuditService(null, new PersistenceSupport(new ObjectMapper(), null, null));
        var resources = new ResourceService(assets, bundles, null, access, null, audit, null, null);

        check(access.can(editor, "shared", "EDIT"), "他人的知识库仍可按资源包授权编辑");
        denied(() -> resources.delete(editor, "shared"), "仅有 EDIT 的普通用户");
        denied(() -> resources.delete(actor("editor", true), "shared"), "当前管理员资格已撤销的用户");
        denied(() -> resources.delete(actor("api-key:fixture", false), "shared"), "API Key");
        check(assets.findResource("shared").isPresent() && assets.auditCallbacks == 0, "拒绝请求不删除资源、不登记删除成功审计");

        resources.delete(owner, "mine");
        check(assets.findResource("mine").isEmpty(), "普通登录用户可以删除自己的知识库草稿");
        resources.delete(admin, "shared");
        check(assets.findResource("shared").isEmpty(), "平台管理员可以删除他人已发布的知识库");
        resources.delete(admin, "disabled");
        check(assets.findResource("disabled").isEmpty(), "平台管理员可以删除已停用的知识库");
        resources.delete(editor, "tool");
        check(assets.findResource("tool").isEmpty(), "其他资源类型沿用既有 EDIT 删除权限");
        check(assets.auditCallbacks == 4, "成功删除登记事务提交前的审计回调");
        System.out.println("PASS 知识库删除权限与资源删除回归，共 10 项检查");
    }

    private static Actor actor(String id, boolean platformAdmin) {
        return new Actor(id, id, List.of(), List.of(), List.of(), platformAdmin, Map.of(), "", "");
    }

    private static void denied(Runnable delete, String scenario) {
        try {
            delete.run();
        } catch (ApiException e) {
            check(e.status() == 403 && "PERMISSION_DENIED".equals(e.code()), scenario + "返回 403 PERMISSION_DENIED");
            return;
        }
        throw new AssertionError(scenario + "应被拒绝删除知识库");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class Assets extends AssetData {
        private final Map<String, RecordDocument> rows = new HashMap<>();
        private int auditCallbacks;

        Assets() {
            super(null, null, null, null, null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null, null, null, null);
        }

        void add(String id, String owner, String type, String status) {
            var data = Map.<String, Object>of("type", type, "name", id, "status", status);
            rows.put(id, new RecordDocument("resource", id, owner, id, data, 1, "", ""));
        }

        @Override
        public Optional<RecordDocument> findResource(String id) {
            return Optional.ofNullable(rows.get(id));
        }

        @Override
        public void deleteResource(String id) {
            rows.remove(id);
        }

        @Override
        public <T> T locked(String key, Supplier<T> work) {
            TransactionSynchronizationManager.initSynchronization();
            try {
                T result = work.get();
                auditCallbacks += TransactionSynchronizationManager.getSynchronizations().size();
                return result;
            } finally {
                TransactionSynchronizationManager.clearSynchronization();
            }
        }
    }
}
