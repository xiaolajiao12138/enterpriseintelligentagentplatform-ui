package com.shenzhenenergy.newplatform.persistence.assets;

import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;

/** 资源关系模型的封闭类型行；每个成员只对应一张明确业务表。 */
public final class AssetRows {
    private AssetRows() {}
    /** asset_resource 的类型化列。 */
    public static class Resource extends DomainRow {
        /** 记录外层资源关联值，与目录主键独立保存，保留历史空关联。 */
        public String recordResourceId;
        public String resourceType;
        public String ownerPrincipalId;
        public String ownerOrgId;
        public String lifecycleStatus;
        public String publishedRevisionId;
        public Long publishedVersion;
    }
    /** asset_revision 的类型化列。 */
    public static class Revision extends DomainRow {
        public String resourceId;
        public String resourceType;
        public String ownerPrincipalId;
        public Boolean diagnostic;
        public String revisionKind;
        public Long publishedVersion;
        public String sourceStatus;
        public String name;
        public String description;
        public String category;
        public String emoji;
        public String versionNotes;
        public String ownerOrgId;
        /** 区分未传、显式 null、空串与非空值，保留后续编辑的缺省语义。 */
        public String ownerOrgFieldState;
        /** 仅保存业务接受的纯空白组织原串；真实组织标识仍写入 ownerOrgId 外键。 */
        public String ownerOrgLiteral;
        public String definitionHash;
        public java.sql.Timestamp publishedAt;
        public String publishedAtValue;
    }
    /** asset_revision_tag 的类型化列。 */
    public static class RevisionTag extends DomainRow {
        public String revisionId;
        public String tag;
        public Integer ordinal;
    }
    /** asset_dependency 的类型化列。 */
    public static class Dependency extends DomainRow {
        public String revisionId;
        public String targetResourceId;
        public String targetRevisionId;
        public Long targetPublishedVersion;
        public String bindingRole;
        public String bindingKey;
        public String bindingSource;
        public Integer ordinal;
    }
    /** script_package 的类型化列。 */
    public static class ScriptPackage extends DomainRow {
        public String resourceId;
        public String relativePath;
        public String sha256;
        public String interpreter;
        public String argumentsSchema;
        public String uploadedBy;
        public String contentCreatedAt;
    }
    /** script_argument 的类型化列。 */
    public static class ScriptArgument extends DomainRow {
        public String packageId;
        public Integer ordinal;
        public String argumentName;
    }
    /** skill_package 的类型化列。 */
    public static class SkillPackage extends DomainRow {
        public String resourceId;
        public String nativeSkillId;
        public String skillName;
        public String description;
        public String relativeRoot;
        public String zipSha256;
        public String uploadedBy;
    }
    /** skill_package_file 的类型化列。 */
    public static class SkillPackageFile extends DomainRow {
        public String packageId;
        public String relativePath;
        public String sha256;
        public Long sizeBytes;
    }
    /** model_capability 的类型化列。 */
    public static class ModelCapability extends DomainRow {
        public String revisionId;
        public String capability;
        public Integer ordinal;
    }
    /** mcp_tool 的类型化列。 */
    public static class McpTool extends DomainRow {
        public String revisionId;
        public String toolName;
        public String description;
        public String title;
        public String inputSchema;
        public String outputSchema;
        public String annotations;
        public String metadata;
        public Integer ordinal;
    }
    /** mcp_allowed_tool 的类型化列。 */
    public static class McpAllowedTool extends DomainRow {
        public String revisionId;
        public String toolName;
        public Integer ordinal;
    }
    /** workflow_node 的类型化列。 */
    public static class WorkflowNode extends DomainRow {
        public String revisionId;
        public String nodeId;
        public String nodeType;
        public String name;
        public Integer ordinal;
        public String targetResourceId;
        public String targetBindingKey;
        public String overrideModelId;
        public String promptTemplate;
        public Integer timeoutSeconds;
        public String inputSchema;
        public String outputSchema;
        public String resultSchema;
        public String inputMapping;
        public String argumentMapping;
        public String conditionExpression;
        public String formSchema;
        public String layout;
        public String queryExpression;
        public String inputExpression;
        public String topKExpression;
        public String startIdExpression;
        public String endIdExpression;
        public String maxDepthExpression;
        public String resourceParameterId;
        public String agentResourceId;
        public String skillResourceId;
        public String toolResourceId;
        public String knowledgeResourceId;
        public String graphResourceId;
        public String humanPrompt;
        public String humanFields;
        public String humanOptions;
        public String humanExpiresAt;
        public Integer humanTimeoutSeconds;
        public String humanSchema;
        public String strategy;
        public String expressionLeft;
        public String expressionRight;
        public String expressionOp;
        public String nodeFields;
        public String configFields;
        public String blankConfigReferences;
    }
    /** workflow_edge 的类型化列。 */
    public static class WorkflowEdge extends DomainRow {
        public String revisionId;
        public String edgeId;
        public String sourceNodeId;
        public String targetNodeId;
        public Integer ordinal;
        public String conditionExpression;
        public String layout;
        public String edgeFields;
    }
    /** agent_definition 的类型化列。 */
    public static class AgentDefinition extends DomainRow {
        public String revisionId;
        public String modelResourceId;
        public String agentRole;
        public String avatarFileId;
        public String systemPrompt;
        public Integer maxSteps;
        public String replyStyle;
        public String reasoningEffort;
        public String inputSchema;
        public String outputSchema;
        public String promptVariables;
        public Integer timeoutSeconds;
        public String configuredFields;
        public String blankReferences;
    }
    /** model_definition 的类型化列。 */
    public static class ModelDefinition extends DomainRow {
        public String revisionId;
        public String provider;
        public String protocol;
        public String baseUrl;
        public String providerModel;
        public String credentialRef;
        public Long maxTokens;
        public Long contextWindow;
        public Double temperature;
        public Integer dimension;
        public Integer timeoutSeconds;
        public String rerankProtocol;
        public String asrProtocol;
        public String ttsProtocol;
        public String priceVersion;
        public String providerOptions;
        public String supportedReasoningEfforts;
        public String headers;
        public String credentialPrefix;
        public String rerankPath;
        public String asrPath;
        public String ttsPath;
        public String visionPath;
        public String chatPath;
        public String voice;
        public String language;
        public String systemPrompt;
        public Integer maxSteps;
        public String replyStyle;
        public String reasoningEffort;
        public String inputSchema;
        public String outputSchema;
        public String promptVariables;
        public String configuredFields;
        public String blankReferences;
    }
    /** tool_definition 的类型化列。 */
    public static class ToolDefinition extends DomainRow {
        public String revisionId;
        public String toolKind;
        public String url;
        public String httpMethod;
        public String credentialRef;
        public Integer timeoutSeconds;
        public Boolean readOnly;
        public String scriptResourceId;
        public String httpRequestResourceId;
        public String javaToolName;
        public String headers;
        public String inputSchema;
        public String outputSchema;
        public String outputMapping;
        public String argumentsSchema;
        public String identityMapping;
        public String parameterMapping;
        public String body;
        public String credentialPrefix;
        public String policyType;
        public String configuredFields;
        public String blankReferences;
    }
    /** http_request_definition 的类型化列；JSON仅保存参数、映射及响应契约。 */
    public static class HttpRequestDefinition extends DomainRow {
        public String revisionId;
        public String httpMethod;
        public String url;
        public Integer timeoutSeconds;
        public String bodyEncoding;
        public String headers;
        public String body;
        public String inputSchema;
        public String parameterMapping;
        public String outputMapping;
        public String outputSchema;
        public String responseType;
        public String successStatusCodes;
        public String successCondition;
        public String authMode;
        public Boolean readOnly;
        public String configuredFields;
        public String blankReferences;
    }
    /** script_definition 的类型化列。 */
    public static class ScriptDefinition extends DomainRow {
        public String revisionId;
        public String packageId;
        public String argumentsSchema;
        public Integer timeoutSeconds;
        public String scriptId;
        public String kind;
        public Boolean readOnly;
        public String configuredFields;
        public String blankReferences;
    }
    /** skill_definition 的类型化列。 */
    public static class SkillDefinition extends DomainRow {
        public String revisionId;
        public String packageId;
        public String nativeSkillId;
        public String description;
        public String configuredFields;
        public String blankReferences;
    }
    /** mcp_definition 的类型化列。 */
    public static class McpDefinition extends DomainRow {
        public String revisionId;
        public String transport;
        public String endpointUrl;
        public String credentialRef;
        public Boolean readOnly;
        public Integer timeoutSeconds;
        public String scriptPackageId;
        public String headers;
        public String identityMapping;
        public String credentialPrefix;
        public String arguments;
        public String environmentRefs;
        public String protocolVersions;
        public String configuredFields;
        public String blankReferences;
    }
    /** workflow_definition 的类型化列。 */
    public static class WorkflowDefinition extends DomainRow {
        public String revisionId;
        public String inputSchema;
        public String contextVariables;
        public Integer maxParallel;
        public String viewport;
        public String configuredFields;
        public String blankReferences;
    }
    /** knowledge_base_definition 的类型化列。 */
    public static class KnowledgeBaseDefinition extends DomainRow {
        public String revisionId;
        public String policyResourceId;
        public String policyType;
        public String projectId;
        public String vectorMode;
        public String vectorType;
        public String customVectorEndpoint;
        public String customVectorCredentialRef;
        public String embeddingModelId;
        public String rerankModelId;
        public String visionModelId;
        public String ocrModelId;
        public Integer chunkSize;
        public Integer chunkOverlap;
        public String chunkStrategy;
        public Integer parentChunkSize;
        public String vectorEndpoint;
        public String vectorCredentialRef;
        public String retrievalMode;
        public String parserOptions;
        public Boolean keywordFallback;
        public Integer ocrMaxPages;
        public String configuredFields;
        public String blankReferences;
    }
    /** graph_definition 的类型化列。 */
    public static class GraphDefinition extends DomainRow {
        public String revisionId;
        public String modelResourceId;
        public String extractionModelId;
        public String knowledgeResourceId;
        public String configuredFields;
        public String blankReferences;
    }
}
