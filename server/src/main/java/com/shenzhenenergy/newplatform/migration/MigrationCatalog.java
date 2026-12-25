package com.shenzhenenergy.newplatform.migration;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** 已批准的封闭源类别、依赖顺序与目标表白名单；只供离线迁移使用。 */
final class MigrationCatalog {
    static final List<String> KINDS = List.of(
            "organization", "user", "login-session", "script-version", "skill-version",
            "resource", "resource-version", "resource-bundle", "resource-grant", "resource-bundle-grant", "resource-favorite", "platform-api-key",
            "runtime-quota", "runtime-session", "runtime-run",
            "file", "file-write-job", "file-folder", "file-personal-entry", "knowledge-document", "knowledge-document-version",
            "knowledge-chunk", "knowledge-job", "graph-source", "graph-entity", "graph-relation", "graph-version", "graph-extraction",
            "memory", "memory-audit", "memory-vector-job", "runtime-message", "runtime-event", "runtime-interaction", "runtime-agent-state",
            "runtime-native-file", "runtime-schedule", "runtime-schedule-trigger", "runtime-notification", "runtime-usage",
            "api-key-audit", "runtime-audit", "operations-audit-head", "retention-policy", "retention-archive");
    // 只保留这六个精确命名空间，禁止将gap-前缀解释成可忽略类别。
    static final List<String> RETAINED = List.of("gap-governance-44393960-audit", "gap-governance-44393960-head",
            "gap-governance-b1a4b8bd-audit", "gap-governance-b1a4b8bd-head", "gap-governance-business", "retention-probe-other");
    static final Set<String> TABLES = Set.of(
            "iam_principal", "iam_org", "iam_user", "iam_user_org", "iam_user_role", "iam_login_session",
            "asset_resource", "asset_revision", "asset_dependency", "asset_revision_tag", "asset_favorite",
            "agent_definition", "model_definition", "model_capability", "tool_definition", "script_definition", "script_package", "script_argument",
            "skill_definition", "skill_package", "skill_package_file", "mcp_definition", "mcp_tool", "mcp_allowed_tool",
            "workflow_definition", "workflow_node", "workflow_edge", "knowledge_base_definition", "graph_definition",
            "auth_resource_bundle", "auth_bundle_item", "auth_resource_grant", "auth_resource_grant_action", "auth_bundle_grant", "auth_bundle_grant_action",
            "open_api_key", "open_api_key_scope", "open_api_key_bundle", "open_api_request", "chat_session", "chat_message",
            "runtime_run", "runtime_run_attachment", "runtime_run_resource", "runtime_node_run", "runtime_event", "runtime_interaction",
            "native_agent_state", "native_agent_state_item", "native_store_entry", "auto_schedule", "auto_schedule_resource", "auto_trigger", "auto_trigger_resource", "user_notification",
            "file_object", "file_write_job", "file_folder", "file_personal_entry", "kb_document", "kb_document_version", "kb_index_generation", "kb_chunk", "kb_job",
            "graph_source", "graph_source_snapshot", "graph_entity", "graph_entity_version", "graph_entity_source", "graph_relation", "graph_relation_version", "graph_relation_source", "graph_extraction", "graph_extraction_source",
            "personal_memory", "memory_tag", "memory_vector_job", "memory_audit", "meter_model_call", "meter_call_org", "meter_call_quota", "meter_quota_rule",
            "ops_audit_event", "ops_audit_org", "ops_audit_chain_head", "ops_retention_policy", "ops_archive");
    static final Map<String, List<String>> ANCHORS = anchors();

    private static Map<String, List<String>> anchors() {
        return Map.ofEntries(
                Map.entry("organization", List.of("iam_org")), Map.entry("user", List.of("iam_user")),
                Map.entry("login-session", List.of("iam_login_session")), Map.entry("platform-api-key", List.of("open_api_key")),
                Map.entry("script-version", List.of("script_package")), Map.entry("skill-version", List.of("skill_package")),
                Map.entry("resource", List.of("asset_resource")), Map.entry("resource-version", List.of("asset_revision")),
                Map.entry("resource-bundle", List.of("auth_resource_bundle")), Map.entry("resource-grant", List.of("auth_resource_grant")),
                Map.entry("resource-bundle-grant", List.of("auth_bundle_grant")), Map.entry("resource-favorite", List.of("asset_favorite")),
                Map.entry("file", List.of("file_object")), Map.entry("file-write-job", List.of("file_write_job")),
                Map.entry("file-folder", List.of("file_folder")), Map.entry("file-personal-entry", List.of("file_personal_entry")),
                Map.entry("knowledge-document", List.of("kb_document")), Map.entry("knowledge-document-version", List.of("kb_document_version")),
                Map.entry("knowledge-chunk", List.of("kb_chunk")), Map.entry("knowledge-job", List.of("kb_job")),
                Map.entry("graph-source", List.of("graph_source")), Map.entry("graph-entity", List.of("graph_entity")),
                Map.entry("graph-relation", List.of("graph_relation")), Map.entry("graph-version", List.of("graph_entity_version", "graph_relation_version")),
                Map.entry("graph-extraction", List.of("graph_extraction")), Map.entry("memory", List.of("personal_memory")),
                Map.entry("memory-audit", List.of("memory_audit")), Map.entry("memory-vector-job", List.of("memory_vector_job")),
                Map.entry("runtime-session", List.of("chat_session")), Map.entry("runtime-run", List.of("runtime_run")),
                Map.entry("runtime-message", List.of("chat_message")), Map.entry("runtime-event", List.of("runtime_event")),
                Map.entry("runtime-interaction", List.of("runtime_interaction")), Map.entry("runtime-agent-state", List.of("native_agent_state")),
                Map.entry("runtime-native-file", List.of("native_store_entry")), Map.entry("runtime-schedule", List.of("auto_schedule")),
                Map.entry("runtime-schedule-trigger", List.of("auto_trigger")), Map.entry("runtime-quota", List.of("meter_quota_rule")),
                Map.entry("runtime-usage", List.of("meter_model_call")), Map.entry("runtime-notification", List.of("user_notification")),
                Map.entry("api-key-audit", List.of("open_api_request")), Map.entry("runtime-audit", List.of("ops_audit_event")),
                Map.entry("operations-audit-head", List.of("ops_audit_chain_head")), Map.entry("retention-policy", List.of("ops_retention_policy")),
                Map.entry("retention-archive", List.of("ops_archive")));
    }

    private MigrationCatalog() {}
}
