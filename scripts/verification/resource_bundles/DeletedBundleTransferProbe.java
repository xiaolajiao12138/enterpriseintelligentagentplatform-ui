package com.shenzhenenergy.newplatform.assets;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.identity.IdentityService;
import com.shenzhenenergy.newplatform.identity.NavigationService;
import com.shenzhenenergy.newplatform.identity.RoleService;
import com.shenzhenenergy.newplatform.identity.UserHubService;
import com.shenzhenenergy.newplatform.openapi.ApiKeyService;
import com.shenzhenenergy.newplatform.operations.AuditChainService;
import com.shenzhenenergy.newplatform.operations.OperationAuditService;
import com.shenzhenenergy.newplatform.persistence.access.*;
import com.shenzhenenergy.newplatform.persistence.assets.*;
import com.shenzhenenergy.newplatform.persistence.identity.*;
import com.shenzhenenergy.newplatform.persistence.openapi.*;
import com.shenzhenenergy.newplatform.persistence.operations.*;
import com.shenzhenenergy.newplatform.persistence.role.*;
import com.shenzhenenergy.newplatform.persistence.shared.*;
import com.shenzhenenergy.newplatform.runtime.UsageService;
import java.lang.reflect.Proxy;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.SmartTransactionObject;
import org.springframework.transaction.support.TransactionTemplate;

/** Exercises real bundle grant services with synthetic Mapper and resource records. */
public final class DeletedBundleTransferProbe {
    private static int checks;
    private static final List<String> failures = new ArrayList<>();

    public static void main(String[] args) {
        scenario("mixed live and deleted members allow single grant", () -> mixed(false));
        scenario("mixed live and deleted members allow batch grant", () -> mixed(true));
        scenario("role assignment transfers a mixed package", DeletedBundleTransferProbe::roleGrant);
        scenario("existing role expansion transfers only live package members", DeletedBundleTransferProbe::roleExpansion);
        scenario("API Key creation binds a mixed package", DeletedBundleTransferProbe::keyGrant);
        scenario("live member still requires ASSIGN", DeletedBundleTransferProbe::deniedAssign);
        scenario("menu does not bypass ASSIGN for live members", DeletedBundleTransferProbe::menuNoAssign);
        scenario("package transfer still checks target scope", DeletedBundleTransferProbe::outOfScope);
        scenario("disabled live member cannot receive USE", DeletedBundleTransferProbe::disabledUse);
        scenario("published live agent cannot transfer a deleted dependency", DeletedBundleTransferProbe::deletedDependency);
        scenario("all deleted members without menu reject with empty code", () -> empty(false));
        scenario("all deleted members with menu allow USE", () -> empty(true));
        scenario("menu-only package rejects resource actions", DeletedBundleTransferProbe::menuActionsRejected);
        scenario("deleted member view exposes safe cleanup metadata", DeletedBundleTransferProbe::cleanupMetadata);
        scenario("bundle create update delete preserve configuration snapshots", DeletedBundleTransferProbe::bundleLifecycle);
        scenario("direct and empty role revocations retain relation snapshots", DeletedBundleTransferProbe::revocationSnapshots);
        scenario("role assignment reads one coherent bundle snapshot", DeletedBundleTransferProbe::coherentBundleSnapshot);
        scenario("role rename reuses the same bundle snapshot before and after", DeletedBundleTransferProbe::roleRenameSnapshot);
        if (!failures.isEmpty()) {
            System.out.println("DELETED_BUNDLE_TRANSFER_FAILED checks=" + checks + " failed_cases=" + failures.size());
            throw new AssertionError(String.join("; ", failures));
        }
        System.out.println("DELETED_BUNDLE_TRANSFER_PASSED checks=" + checks + " database=IN_MEMORY service=NOT_STARTED");
    }

    private static void mixed(boolean batch) {
        Fixture f = new Fixture(List.of("live", "deleted"), List.of("live"), false, true);
        if (batch) {
            Map<String,Object> result = f.service.grantBatch(f.actor, Map.of(
                    "bundleId", "bundle", "subjectType", "ORG", "subjectIds", List.of("org"),
                    "orgScope", "SELF", "actions", List.of("USE")));
            equal(1, result.get("count"), "batch grant persisted");
        } else {
            Map<String,Object> result = f.service.grant(f.actor, Map.of(
                    "bundleId", "bundle", "subjectType", "ORG", "subjectId", "org",
                    "orgScope", "SELF", "actions", List.of("USE")));
            equal("bundle", result.get("bundleId"), "single grant persisted");
        }
        equal(1, f.grants.size(), "one grant was stored");
        equal(List.of("live", "deleted"), f.bundleData(), "historical bundle membership is preserved");
        equal(1, f.auditRows.size(), "successful bundle grant has an audit event");
        equal("RESOURCE_BUNDLE_GRANTED", f.auditRows.values().iterator().next().actionCode, "audit records the successful grant action");
    }

    private static void deniedAssign() {
        Fixture f = new Fixture(List.of("live", "deleted"), List.of("live"), false, false);
        rejects(403, "PERMISSION_DENIED", () -> f.service.grant(f.actor, Map.of(
                "bundleId", "bundle", "subjectType", "ORG", "subjectId", "org",
                "orgScope", "SELF", "actions", List.of("USE"))), "valid resource lacks ASSIGN");
        equal(0, f.grants.size(), "denied grant not stored");
        equal(0, f.auditRows.size(), "denied grant has no success audit");
    }

    private static Map<String, Object> operation(Fixture f, int index) {
        return Values.object(f.support.object(new ArrayList<>(f.auditRows.values()).get(index).details), "operation");
    }

    private static void bundleLifecycle() {
        Fixture f = new Fixture(List.of(), List.of("live", "next"), false, true);
        var created = f.service.create(f.admin, Map.of("name", "Initial bundle", "resourceIds", List.of("live"), "menuIds", List.of("workbench")));
        String id = Values.text(created, "id");
        var initial = operation(f, 0);
        equal("Initial bundle", Values.object(initial, "target").get("name"), "create snapshots bundle name");
        var createdBundle = f.support.map(((List<?>) Values.object(initial, "bundles").get("after")).getFirst());
        equal("Resource live", f.support.map(((List<?>) createdBundle.get("resources")).getFirst()).get("name"), "create reads resource name from local record");
        equal("默认聊天", f.support.map(((List<?>) createdBundle.get("menus")).getFirst()).get("name"), "menu snapshot uses shared catalog name");
        for (String source : List.of("DIRECT_BUNDLE", "PLATFORM_ROLE", "API_KEY_BUNDLE"))
            f.audiences.add(Map.of("source", source, "id", "relationship-" + source, "bundleId", id, "subjectType", "ORG", "subjectId", "org", "subjectName", "Synthetic org", "orgScope", "SUBTREE", "action", "USE"));
        f.service.update(f.admin, id, Map.of("recordVersion", 1, "name", "Renamed bundle", "resourceIds", List.of("next"), "menuIds", List.of("knowledge")));
        var updated = operation(f, 1);
        var diff = Values.object(updated, "bundles");
        equal("live", f.support.map(((List<?>) diff.get("removedResources")).getFirst()).get("id"), "update records removed resource");
        equal("next", f.support.map(((List<?>) diff.get("addedResources")).getFirst()).get("id"), "update records added resource");
        equal(3, ((List<?>) updated.get("affectedAudiences")).size(), "update snapshots all three relationship sources");
        equal(List.of("name", "resourceIds", "menuIds"), updated.get("changedFields"), "update only records changed safe fields");
        f.service.delete(f.admin, id);
        var deleted = operation(f, 2);
        equal("Renamed bundle", Values.object(deleted, "target").get("name"), "delete retains pre-delete name");
        equal(0, ((List<?>) Values.object(deleted, "bundles").get("after")).size(), "delete records empty after state");
        equal(3, ((List<?>) deleted.get("affectedAudiences")).size(), "delete retains affected relations before removal");
        equal("Initial bundle", Values.object(operation(f, 0), "target").get("name"), "later rename and deletion do not rewrite create snapshot");
        Fixture cleaned = new Fixture(List.of("live", "deleted"), List.of("live"), false, true);
        cleaned.service.update(cleaned.admin, "bundle", Map.of("recordVersion", 1, "name", "Cleaned bundle", "resourceIds", List.of("live")));
        var removed = (List<?>) Values.object(operation(cleaned, 0), "bundles").get("removedResources");
        equal("Deleted deleted", cleaned.support.map(removed.getFirst()).get("name"), "maintenance retains removed cleaned-member name");
    }

    private static void revocationSnapshots() {
        Fixture f = new Fixture(List.of("live", "deleted"), List.of("live"), false, true);
        var grant = f.service.grant(f.admin, Map.of("bundleId", "bundle", "subjectType", "ORG", "subjectId", "org", "orgScope", "SUBTREE", "actions", List.of("USE")));
        f.service.revoke(f.admin, Values.text(grant, "id"));
        var direct = Values.object(operation(f, 1), "assignment");
        equal(grant.get("id"), direct.get("relationshipId"), "direct revoke retains deleted relationship ID");
        equal("Synthetic org", Values.object(direct, "subject").get("name"), "direct revoke reads local subject name");
        var bundle = f.support.map(((List<?>) direct.get("bundles")).getFirst());
        equal(List.of("live"), ((List<?>) bundle.get("resources")).stream().map(f.support::map).map(resource -> resource.get("id")).toList(), "revoke excludes cleaned resources from current authorization config");
        var roleGrant = f.roles.assign(f.admin, Map.of("roleId", "role", "subjectType", "ORG", "subjectId", "org"));
        f.roleBundlesAvailable = false;
        f.roles.revoke(f.admin, Values.text(roleGrant, "id"));
        var role = operation(f, 3);
        equal("Synthetic role", Values.object(role, "target").get("name"), "empty role revoke keeps role name");
        equal(roleGrant.get("id"), Values.object(role, "assignment").get("relationshipId"), "empty role revoke keeps assignment ID");
        equal(List.of(), Values.object(role, "assignment").get("bundles"), "empty effective role still supports revoke audit");
    }

    private static void coherentBundleSnapshot() {
        Fixture f = new Fixture(List.of("live"), List.of("live", "next"), false, true);
        f.mutateAtSnapshot = 1;
        f.roles.assign(f.admin, Map.of("roleId", "role", "subjectType", "ORG", "subjectId", "org"));
        var assignment = Values.object(operation(f, 0), "assignment");
        var bundle = f.support.map(((List<?>) assignment.get("bundles")).getFirst());
        equal("Concurrent bundle", bundle.get("name"), "bundle name comes from the same statement as members");
        equal(2, bundle.get("version"), "bundle version comes from the same statement as members");
        equal("next", f.support.map(((List<?>) bundle.get("resources")).getFirst()).get("id"), "members match concurrent committed bundle state");
        equal("knowledge", f.support.map(((List<?>) bundle.get("menus")).getFirst()).get("id"), "menus match the same bundle state");
        equal(1, f.bundleSnapshotReads, "assignment reads metadata resources and menus once");
    }

    private static void roleRenameSnapshot() {
        Fixture f = new Fixture(List.of("live"), List.of("live", "next"), false, true);
        f.mutateAtSnapshot = 2;
        f.roles.save(f.admin, "role", Map.of("code", f.role.code, "name", "Renamed role", "enabled", true,
                "recordVersion", f.role.version, "capabilities", List.of(), "bundles", List.of(Map.of("bundleId", "bundle", "actions", List.of("USE")))));
        var diff = Values.object(operation(f, 0), "bundles");
        equal(diff.get("before"), diff.get("after"), "role rename compares common bundle state");
        equal(List.of(), diff.get("addedResources"), "role rename does not attribute concurrent bundle additions");
        equal(List.of(), diff.get("removedResources"), "role rename does not attribute concurrent bundle removals");
        equal(1, f.bundleSnapshotReads, "role save shares a single snapshot before and after");
    }

    private static void roleGrant() {
        Fixture f = new Fixture(List.of("live", "deleted"), List.of("live"), false, true);
        Map<String,Object> result = f.roles.assign(f.admin, Map.of("roleId", "role", "subjectType", "ORG", "subjectId", "org", "orgScope", "SELF"));
        equal("role", result.get("roleId"), "role assignment persisted");
        equal(1, f.roleAssignments.size(), "one role assignment stored");
        equal(List.of("live", "deleted"), f.bundleData(), "role transfer retains historical members");
        equal(1, f.auditRows.size(), "successful role assignment has an audit event");
    }

    private static void keyGrant() {
        Fixture f = new Fixture(List.of("live", "deleted"), List.of("live"), false, true);
        Map<String,Object> result = f.apiKeys.create(f.admin, Map.of("name", "synthetic-key", "ownerOrgId", "org",
                "apiScopes", List.of("resources:read"), "bundleIds", List.of("bundle"), "enabled", true));
        equal(List.of("bundle"), result.get("bundleIds"), "Key binding persisted");
        equal(1, f.apiKeyRows.size(), "one API Key stored");
        equal(List.of("live", "deleted"), f.bundleData(), "Key transfer retains historical members");
    }

    private static void roleExpansion() {
        Fixture f = new Fixture(List.of("live", "deleted"), List.of("live"), false, true);
        f.roles.assign(f.admin, Map.of("roleId", "role", "subjectType", "ORG", "subjectId", "org", "orgScope", "SELF"));
        Map<String,Object> result = f.roles.save(f.admin, "role", Map.of(
                "code", f.role.code, "name", f.role.name, "enabled", true, "recordVersion", f.role.version,
                "capabilities", List.of(), "bundles", List.of(Map.of("bundleId", "bundle", "actions", List.of("USE", "VIEW")))));
        @SuppressWarnings("unchecked") List<Map<String,Object>> bindings = (List<Map<String,Object>>) result.get("bundles");
        equal(List.of("USE", "VIEW"), bindings.getFirst().get("actions"), "expanded role actions persisted");
        equal(1, f.roleAssignments.size(), "existing role audience retained");
        equal(List.of("live", "deleted"), f.bundleData(), "role expansion retains historical members");
        equal(2, f.auditRows.size(), "assignment and expansion both have success audit events");
    }

    private static void menuActionsRejected() {
        for (List<String> actions : List.of(List.of("VIEW"), List.of("EDIT"), List.of("PUBLISH"), List.of("ASSIGN"), List.of("USE", "VIEW"))) {
            Fixture f = new Fixture(List.of("deleted"), List.of(), true, true);
            rejects(400, "VALIDATION_FAILED", () -> f.service.grant(f.actor, Map.of(
                    "bundleId", "bundle", "subjectType", "ORG", "subjectId", "org",
                    "orgScope", "SELF", "actions", actions)), "menu-only actions " + actions + " are rejected");
            equal(0, f.grants.size(), "invalid menu actions leave no grant");
            equal(0, f.auditRows.size(), "invalid menu actions leave no success audit");
        }
    }

    private static void menuNoAssign() {
        Fixture f = new Fixture(List.of("live", "deleted"), List.of("live"), true, false);
        rejects(403, "PERMISSION_DENIED", () -> f.service.grant(f.actor, Map.of(
                "bundleId", "bundle", "subjectType", "ORG", "subjectId", "org",
                "orgScope", "SELF", "actions", List.of("USE"))), "menu does not replace ASSIGN");
        equal(0, f.grants.size(), "grant without ASSIGN not stored");
        equal(0, f.auditRows.size(), "denied menu package grant has no success audit");
    }

    private static void outOfScope() {
        Fixture f = new Fixture(List.of("live", "deleted"), List.of("live"), false, true);
        f.actor = new Actor("allocator", "Allocator", List.of("outside-org"), List.of(), List.of("AUTHORIZATION_ASSIGN"), false, Map.of(), "", "");
        rejects(403, "PERMISSION_DENIED", () -> f.service.grant(f.actor, Map.of(
                "bundleId", "bundle", "subjectType", "ORG", "subjectId", "org",
                "orgScope", "SELF", "actions", List.of("USE"))), "organization outside actor scope");
        equal(0, f.grants.size(), "out-of-scope grant not stored");
        equal(0, f.auditRows.size(), "out-of-scope grant has no success audit");
    }

    private static void disabledUse() {
        Fixture f = new Fixture(List.of("live"), List.of("live"), false, true);
        f.resources.get("live").document.data().put("status", "DISABLED");
        rejects(409, "RESOURCE_DISABLED", () -> f.service.grant(f.actor, Map.of(
                "bundleId", "bundle", "subjectType", "ORG", "subjectId", "org",
                "orgScope", "SELF", "actions", List.of("USE"))), "disabled resource cannot be used");
        equal(0, f.grants.size(), "disabled USE grant not stored");
        equal(0, f.auditRows.size(), "disabled USE grant has no success audit");
    }

    private static void cleanupMetadata() {
        Fixture f = new Fixture(List.of("deleted"), List.of(), false, true);
        Map<String,Object> row = f.service.list(f.actor).getFirst();
        @SuppressWarnings("unchecked") List<Map<String,Object>> cleaned = (List<Map<String,Object>>) row.get("cleanedResources");
        equal(List.of("deleted"), row.get("unavailableResourceIds"), "unavailable IDs retained");
        equal(Set.of("id", "name", "type"), cleaned.getFirst().keySet(), "only safe identifying fields exposed");
        equal("Deleted deleted", cleaned.getFirst().get("name"), "deleted label available for cleanup");
    }

    private static void deletedDependency() {
        Fixture f = new Fixture(List.of("live", "deleted"), List.of("live"), false, true);
        f.resources.get("live").document.data().put("bindings", List.of("deleted"));
        rejects(409, "DEPENDENCY_UNAVAILABLE", () -> f.service.grant(f.actor, Map.of(
                "bundleId", "bundle", "subjectType", "ORG", "subjectId", "org",
                "orgScope", "SELF", "actions", List.of("USE"))), "deleted dependency is explicitly rejected");
        equal(0, f.grants.size(), "deleted dependency leaves no grant");
        equal(0, f.auditRows.size(), "deleted dependency has no success audit");
    }

    private static void empty(boolean hasMenu) {
        Fixture f = new Fixture(List.of("deleted"), List.of(), hasMenu, true);
        if (hasMenu) {
            Map<String,Object> result = f.service.grant(f.actor, Map.of(
                    "bundleId", "bundle", "subjectType", "ORG", "subjectId", "org",
                    "orgScope", "SELF", "actions", List.of("USE")));
            equal("bundle", result.get("bundleId"), "menu package grant persisted");
            equal(1, f.grants.size(), "menu package was granted");
        } else {
            rejects(409, "RESOURCE_BUNDLE_EMPTY", () -> f.service.grant(f.actor, Map.of(
                    "bundleId", "bundle", "subjectType", "ORG", "subjectId", "org",
                    "orgScope", "SELF", "actions", List.of("USE"))), "empty package is rejected");
            equal(0, f.grants.size(), "empty package grant not stored");
            equal(0, f.auditRows.size(), "empty package has no success audit");
        }
        equal(List.of("deleted"), f.bundleData(), "deleted membership remains historical");
    }

    private static void scenario(String label, Runnable work) {
        try { work.run(); System.out.println("PASS " + label); }
        catch (Throwable error) { failures.add(label + ": " + error); System.out.println("FAIL " + label + ": " + error); }
    }

    private static void equal(Object expected, Object actual, String label) {
        checks++;
        if (!Objects.equals(expected, actual)) throw new AssertionError(label + " expected=" + expected + " actual=" + actual);
    }

    private static void rejects(int status, String code, Runnable work, String label) {
        checks++;
        try { work.run(); }
        catch (ApiException error) {
            if (error.status() != status || !error.code().equals(code))
                throw new AssertionError(label + " expected=" + status + "/" + code + " actual=" + error.status() + "/" + error.code());
            return;
        }
        throw new AssertionError(label + " did not reject");
    }

    private static final class Fixture {
        Actor actor = new Actor("allocator", "Allocator", List.of("org"), List.of(), List.of("AUTHORIZATION_ASSIGN"), false, Map.of(), "", "");
        final Actor admin = new Actor("admin", "Admin", List.of("org"), List.of(), List.of(), true, Map.of(), "", "");
        final ObjectMapper json = new ObjectMapper();
        final NoopTransactions transactions = new NoopTransactions();
        final PersistenceSupport support;
        ResourceBundleRow bundle = new ResourceBundleRow();
        final OrganizationRow organization = new OrganizationRow();
        final Map<String,ResourceDocument> resources = new LinkedHashMap<>();
        final List<String> memberIds;
        final Set<String> activeMembers;
        final boolean hasMenu;
        final boolean assignable;
        final List<String> currentMenus = new ArrayList<>();
        final List<Map<String, Object>> audiences = new ArrayList<>();
        boolean roleBundlesAvailable = true;
        int bundleSnapshotReads, mutateAtSnapshot;
        final Map<String,BundleGrantRow> grants = new LinkedHashMap<>();
        final Map<String,List<BundleGrantActionRow>> grantActions = new LinkedHashMap<>();
        final Map<String,ApiKeyRow> apiKeyRows = new LinkedHashMap<>();
        final Map<String,List<ApiKeyBundleRow>> apiKeyBundles = new LinkedHashMap<>();
        final Map<String,List<ApiKeyScopeRow>> apiKeyScopes = new LinkedHashMap<>();
        final RoleRow role = new RoleRow();
        final List<String> currentRoleActions = new ArrayList<>(List.of("USE"));
        final Map<String,RoleAssignmentRow> roleAssignments = new LinkedHashMap<>();
        final Map<String,AuditRow> auditRows = new LinkedHashMap<>();
        final Map<String,List<AuditOrgRow>> auditOrganizations = new LinkedHashMap<>();
        AuditHeadRow auditHead;
        final AccessMapper accessMapper;
        final AccessData accessData;
        final IdentityData identityData;
        final AssetData assets;
        final AccessService access;
        final ResourceBundleService service;
        final RoleService roles;
        final BundleMenuData bundleMenus;
        final ApiKeyService apiKeys;
        final UsageService usage;

        Fixture(List<String> memberIds, List<String> activeMembers, boolean hasMenu, boolean assignable) {
            this.memberIds = new ArrayList<>(memberIds);
            this.activeMembers = Set.copyOf(activeMembers);
            this.hasMenu = hasMenu;
            this.assignable = assignable;
            if (hasMenu) currentMenus.add("workbench");
            support = new PersistenceSupport(json, mapper(TransactionMapper.class, (method, args) -> null), new TransactionTemplate(transactions));
            support.initialize(bundle); bundle.id = "bundle"; bundle.createdBy = actor.userId(); bundle.name = "Synthetic bundle";
            support.initialize(role); role.id = "role"; role.name = "Synthetic role"; role.code = "SYNTHETIC"; role.enabled = true;
            support.initialize(organization); organization.id = "org"; organization.name = "Synthetic org"; organization.enabled = true; organization.directoryPresent = true; organization.syncedAt = Timestamp.from(Instant.now());
            for (String id : activeMembers) {
                Map<String,Object> data = new LinkedHashMap<>(); data.put("id", id); data.put("name", "Resource " + id); data.put("status", "ENABLED"); data.put("publishedVersion", 1); data.put("bindings", List.of());
                resources.put(id, new ResourceDocument(new RecordDocument("resource", id, assignable ? actor.userId() : "someone-else", id, data, 1, Instant.now().toString(), Instant.now().toString())));
            }
            accessMapper = mapper(AccessMapper.class, this::accessCall);
            accessData = new AccessData(accessMapper, support);
            IdentityMapper identityMapper = mapper(IdentityMapper.class, this::identityCall);
            identityData = new IdentityData(identityMapper, support);
            OpenApiData openApiData = new OpenApiData(mapper(OpenApiMapper.class, this::openApiCall), support, identityData);
            bundleMenus = new BundleMenuData(mapper(BundleMenuMapper.class, this::menuCall), support);
            OperationsData operations = new OperationsData(mapper(OperationsMapper.class, this::operationsCall), support);
            usage = new UsageService(null, null, new AuditChainService(operations, support, transactions), operations, null);
            assets = assetData();
            IdentityService identities = new IdentityService(identityData, null, null, null, "disabled", "") {
                @Override public Actor current(Actor supplied) { return supplied; }
            };
            access = new AccessService(accessData, assets, null, identities);
            RoleData roleData = new RoleData(mapper(RoleMapper.class, this::roleCall), support);
            var snapshots = new AuthorizationAuditSnapshots(accessData);
            var operationAudit = new OperationAuditService(new AuditChainService(operations, support, transactions), support);
            roles = new RoleService(roleData, accessData, bundleMenus, identityData, new UserHubService(identityData, null, null), access, operationAudit, snapshots);
            apiKeys = new ApiKeyService(openApiData, identityData, accessData, access);
            service = new ResourceBundleService(accessData, assets, identityData, new UserHubService(identityData, null, null) {
                @Override public void requireAvailableUser(String id) { }
            }, null, access, operationAudit, bundleMenus, new NavigationService(bundleMenus, identities, accessData), null, snapshots);
        }

        List<String> bundleData() { return accessData.getResourceBundle("bundle").data().containsKey("resourceIds")
                ? com.shenzhenenergy.newplatform.core.Values.strings(accessData.getResourceBundle("bundle").data(), "resourceIds") : List.of(); }

        private Object accessCall(String method, Object[] args) {
            return switch (method) {
                case "findResourceBundle" -> Objects.equals(bundle.id, args[0]) ? bundle : null;
                case "insertResourceBundle", "updateResourceBundle" -> { bundle = (ResourceBundleRow) args[0]; yield 1; }
                case "deleteResourceBundle" -> { bundle.statusCd = "DELETED"; bundle.version++; yield 1; }
                case "clearBundleItems" -> { memberIds.clear(); yield 1; }
                case "restoreBundleItem" -> 0;
                case "insertBundleItem" -> { memberIds.add(((BundleItemRow) args[0]).resourceId); yield 1; }
                case "listBundleItems", "listBundleSnapshotItems" -> memberRows();
                case "findBundleGrant" -> grants.get(args[0]);
                case "insertBundleGrant" -> { BundleGrantRow row = (BundleGrantRow) args[0]; grants.put(row.id, row); yield 1; }
                case "updateBundleGrant" -> { BundleGrantRow row = (BundleGrantRow) args[0]; grants.put(row.id, row); yield 1; }
                case "clearBundleGrantActions" -> { grantActions.put((String) args[0], new ArrayList<>()); yield 0; }
                case "restoreBundleGrantAction" -> 0;
                case "insertBundleGrantAction" -> { BundleGrantActionRow row = (BundleGrantActionRow) args[0]; grantActions.computeIfAbsent(row.grantId, ignored -> new ArrayList<>()).add(row); yield 1; }
                case "listBundleGrantActions" -> grantActions.getOrDefault(args[0], List.of());
                case "deleteBundleGrant" -> { grants.get(args[0]).statusCd = "DELETED"; yield 1; }
                case "bundleGrantsFor" -> grants.values().stream().filter(grant -> "VALID".equals(grant.statusCd) && grant.bundleId.equals(args[0])).toList();
                case "bundleAudiences" -> List.of();
                case "auditBundleAudiences" -> List.copyOf(audiences);
                case "isDescendant" -> Objects.equals(args[0], args[1]);
                case "matchingBundleActions" -> assignable && activeMembers.contains(args[2])
                        ? List.of(Map.of("type", "RESOURCE_BUNDLE", "id", "bundle", "bundleId", "bundle", "action", args[3] == null ? "ASSIGN" : args[3])) : List.of();
                case "activeBundleResourceIds" -> memberIds.stream().filter(activeMembers::contains).toList();
                case "auditBundleResources" -> auditBundleRows();
                case "cleanedBundleResources" -> memberIds.stream().filter(id -> !activeMembers.contains(id)).map(id -> Map.<String,Object>of("id", id, "name", "Deleted " + id, "type", "TOOL")).toList();
                case "hasBundleMenus" -> !currentMenus.isEmpty();
                case "manageableBundles" -> List.of(bundle);
                case "accessibleResourceIds" -> memberIds.stream().filter(activeMembers::contains).toList();
                default -> defaultValue(method);
            };
        }

        private List<BundleItemRow> memberRows() {
            List<BundleItemRow> rows = new ArrayList<>();
            for (String id : memberIds) { BundleItemRow row = new BundleItemRow(); row.bundleId = "bundle"; row.resourceId = id; row.statusCd = "VALID"; rows.add(row); }
            return rows;
        }

        private List<BundleAuditResourceRow> auditBundleRows() {
            bundleSnapshotReads++;
            if (mutateAtSnapshot == bundleSnapshotReads) {
                bundle.name = "Concurrent bundle"; bundle.version++;
                memberIds.clear(); memberIds.add("next"); currentMenus.clear(); currentMenus.add("knowledge");
            }
            var rows = new ArrayList<BundleAuditResourceRow>();
            var metadata = new BundleAuditResourceRow(); metadata.bundleId = bundle.id; metadata.bundleName = bundle.name; metadata.bundleVersion = bundle.version; metadata.memberKind = "BUNDLE"; rows.add(metadata);
            for (String id : memberIds) {
                var row = new BundleAuditResourceRow(); row.bundleId = bundle.id; row.memberKind = "RESOURCE"; row.id = id;
                row.type = "TOOL"; row.name = (activeMembers.contains(id) ? "Resource " : "Deleted ") + id; row.active = activeMembers.contains(id); rows.add(row);
            }
            for (String id : currentMenus) { var row = new BundleAuditResourceRow(); row.bundleId = bundle.id; row.memberKind = "MENU"; row.id = id; rows.add(row); }
            return rows;
        }

        private Object identityCall(String method, Object[] args) {
            return switch (method) {
                case "findOrganization" -> "org".equals(args[0]) ? organization : null;
                case "findUser" -> user((String) args[0]);
                case "findPrincipal" -> null;
                case "insertPrincipal" -> 1;
                case "isDescendant" -> Objects.equals(args[0], args[1]);
                default -> defaultValue(method);
            };
        }

        private Object openApiCall(String method, Object[] args) {
            return switch (method) {
                case "findApiKey" -> apiKeyRows.get(args[0]);
                case "insertApiKey", "updateApiKey" -> { ApiKeyRow row = (ApiKeyRow) args[0]; apiKeyRows.put(row.id, row); yield 1; }
                case "clearApiKeyScopes" -> { apiKeyScopes.put((String) args[0], new ArrayList<>()); yield 0; }
                case "restoreApiKeyScope" -> 0;
                case "insertApiKeyScope" -> { ApiKeyScopeRow row = (ApiKeyScopeRow) args[0]; apiKeyScopes.computeIfAbsent(row.keyId, ignored -> new ArrayList<>()).add(row); yield 1; }
                case "listApiKeyScopes" -> apiKeyScopes.getOrDefault(args[0], List.of());
                case "clearApiKeyBundles" -> { apiKeyBundles.put((String) args[0], new ArrayList<>()); yield 0; }
                case "restoreApiKeyBundle" -> 0;
                case "insertApiKeyBundle" -> { ApiKeyBundleRow row = (ApiKeyBundleRow) args[0]; apiKeyBundles.computeIfAbsent(row.keyId, ignored -> new ArrayList<>()).add(row); yield 1; }
                case "listApiKeyBundles" -> apiKeyBundles.getOrDefault(args[0], List.of());
                default -> defaultValue(method);
            };
        }

        private Object menuCall(String method, Object[] args) {
            return switch (method) {
                case "forBundles" -> currentMenus.stream().map(id -> { var row = new BundleMenuRow(); row.bundleId = bundle.id; row.menuId = id; return row; }).toList();
                case "clear" -> { currentMenus.clear(); yield 1; }
                case "restore" -> 0;
                case "insert" -> { currentMenus.add(((BundleMenuRow) args[0]).menuId); yield 1; }
                default -> defaultValue(method);
            };
        }

        private Object operationsCall(String method, Object[] args) {
            return switch (method) {
                case "findAudit" -> auditRows.get(args[0]);
                case "insertAudit" -> { AuditRow row = (AuditRow) args[0]; auditRows.put(row.id, row); yield 1; }
                case "auditOrganizations" -> auditOrganizations.getOrDefault(args[0], List.of());
                case "insertAuditOrganization" -> { AuditOrgRow row = (AuditOrgRow) args[0]; auditOrganizations.computeIfAbsent(row.auditId, ignored -> new ArrayList<>()).add(row); yield 1; }
                case "findAuditHead" -> "global".equals(args[0]) ? auditHead : null;
                case "insertAuditHead", "updateAuditHead" -> { auditHead = (AuditHeadRow) args[0]; yield 1; }
                case "chainedAuditCount" -> (long) auditRows.size();
                case "runExists" -> false;
                default -> defaultValue(method);
            };
        }

        private UserRow user(String id) {
            UserRow row = new UserRow(); support.initialize(row); row.id = id; row.enabled = true;
            row.platformAdmin = "admin".equals(id); row.profileSyncedAt = Timestamp.from(Instant.now()); return row;
        }

        private Object roleCall(String method, Object[] args) {
            return switch (method) {
                case "find" -> "role".equals(args[0]) ? role : null;
                case "capabilities" -> List.of();
                case "bundles" -> roleBundlesAvailable ? List.of(Map.of("bundleId", bundle.id, "bundleName", bundle.name)) : List.of();
                case "actions" -> List.copyOf(currentRoleActions);
                case "codeExists" -> false;
                case "update", "clearCapabilities", "clearBundles", "bundle" -> 1;
                case "clearActions" -> { currentRoleActions.clear(); yield 0; }
                case "action" -> { currentRoleActions.add((String) args[2]); yield 1; }
                case "assigned" -> false;
                case "assign" -> { RoleAssignmentRow row = (RoleAssignmentRow) args[0]; roleAssignments.put(row.id, row); yield 1; }
                case "assignments" -> List.copyOf(roleAssignments.values());
                case "assignment" -> roleAssignments.get(args[0]);
                case "revoke" -> { roleAssignments.get(args[0]).statusCd = "DELETED"; yield 1; }
                default -> defaultValue(method);
            };
        }

        private AssetData assetData() {
            return new AssetData(null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null) {
                @Override public Optional<RecordDocument> findResource(String id) { ResourceDocument row = resources.get(id); return row == null ? Optional.empty() : Optional.of(row.document); }
                @Override public RecordDocument getResource(String id) { return findResource(id).orElseThrow(() -> new ApiException(404, "NOT_FOUND", "记录不存在或已删除")); }
                @Override public RecordDocument getResourceVersion(String id) { return getResource(id.substring(0, id.lastIndexOf(':'))); }
            };
        }

        private static <T> T mapper(Class<T> type, MapperCall call) {
            return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> call.invoke(method.getName(), args == null ? new Object[0] : args)));
        }

        private static Object defaultValue(String method) {
            throw new AssertionError("Unexpected synthetic Mapper method: " + method);
        }
    }

    private interface MapperCall { Object invoke(String method, Object[] args); }
    private record ResourceDocument(RecordDocument document) { }

    private static final class NoopTransactions extends AbstractPlatformTransactionManager {
        private static final class Tx implements SmartTransactionObject {
            boolean active; boolean rollbackOnly;
            @Override public boolean isRollbackOnly() { return rollbackOnly; }
            @Override public void flush() { }
        }
        @Override protected Object doGetTransaction() { return new Tx(); }
        @Override protected boolean isExistingTransaction(Object tx) { return ((Tx) tx).active; }
        @Override protected void doBegin(Object tx, TransactionDefinition definition) { ((Tx) tx).active = true; }
        @Override protected void doCommit(DefaultTransactionStatus status) { }
        @Override protected void doRollback(DefaultTransactionStatus status) { }
        @Override protected void doSetRollbackOnly(DefaultTransactionStatus status) { ((Tx) status.getTransaction()).rollbackOnly = true; }
        @Override protected void doCleanupAfterCompletion(Object tx) { ((Tx) tx).active = false; }
    }
}
