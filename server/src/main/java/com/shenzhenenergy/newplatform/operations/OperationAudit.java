package com.shenzhenenergy.newplatform.operations;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.Actor;

import java.util.List;

/**
 * 操作时的治理事实。各入口只从已校验的本地业务记录填写明确字段。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonPropertyOrder({"schemaVersion", "outcome"})
public record OperationAudit(int schemaVersion, String actorName, Target target, List<Change> changes,
                             List<String> changedFields, List<Dependency> dependencies, Assignment assignment,
                             BundleChange bundles, List<Audience> affectedAudiences, Maintenance maintenance,
                             String outcome, String errorCode) {
    public static OperationAudit success(Actor actor, Target target) {
        return new OperationAudit(1, actor.displayName(), target, null, null, null, null, null, null, null, "SUCCEEDED", null);
    }

    public OperationAudit withChanges(List<Change> changes, List<String> changedFields) {
        return new OperationAudit(schemaVersion, actorName, target, changes, changedFields, dependencies, assignment,
                bundles, affectedAudiences, maintenance, outcome, errorCode);
    }

    public OperationAudit withDependencies(List<Dependency> dependencies) {
        return new OperationAudit(schemaVersion, actorName, target, changes, changedFields, dependencies, assignment,
                bundles, affectedAudiences, maintenance, outcome, errorCode);
    }

    public OperationAudit withAssignment(Assignment assignment) {
        return new OperationAudit(schemaVersion, actorName, target, changes, changedFields, dependencies, assignment,
                bundles, affectedAudiences, maintenance, outcome, errorCode);
    }

    public OperationAudit withBundles(BundleChange bundles, List<Audience> affectedAudiences) {
        return new OperationAudit(schemaVersion, actorName, target, changes, changedFields, dependencies, assignment,
                bundles, affectedAudiences, maintenance, outcome, errorCode);
    }

    public OperationAudit withMaintenance(Maintenance maintenance) {
        return new OperationAudit(schemaVersion, actorName, target, changes, changedFields, dependencies, assignment,
                bundles, affectedAudiences, maintenance, outcome, errorCode);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Target(String type, String id, String name, Long recordVersion, Long publishedVersion,
                         String nameSource) {
        public static Target resource(RecordDocument resource) {
            var data = resource.data();
            long published = Values.number(data, "publishedVersion", 0);
            return new Target(Values.text(data, "type"), resource.id(), Values.text(data, "name"),
                    resource.version(), published > 0 ? published : null, null);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Change(String field, String before, String after) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Dependency(String id, String type, String name, Long publishedVersion) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Resource(String id, String type, String name) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Menu(String id, String name) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Bundle(String id, String name, Long version, List<String> actions, List<Resource> resources,
                         List<Menu> menus) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Subject(String type, String id, String name) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Assignment(String source, String relationshipId, Subject subject, String orgScope,
                             List<Bundle> bundles, List<String> capabilities) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record BundleChange(List<Bundle> before, List<Bundle> after, List<Resource> addedResources,
                               List<Resource> removedResources, List<Menu> addedMenus, List<Menu> removedMenus) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Audience(String source, String relationshipId, Subject subject, String orgScope, String roleId,
                           String roleName, String bundleId, List<String> actions) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Maintenance(String packageVersionId, Integer toolCount) {
    }
}
