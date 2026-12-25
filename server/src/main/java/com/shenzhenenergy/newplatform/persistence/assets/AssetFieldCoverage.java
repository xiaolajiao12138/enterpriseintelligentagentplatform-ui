package com.shenzhenenergy.newplatform.persistence.assets;

import java.util.*;

/** 类型字段覆盖清单；专用Schema/映射内部JSON不作为整配置兜底。 */
final class AssetFieldCoverage {
    private AssetFieldCoverage() {}
    static Set<String> allowed(String type){return switch(type){
        case "AGENT" -> Set.of("agentRole","avatarFileId","modelId","systemPrompt","maxSteps","replyStyle","reasoningEffort","inputSchema","outputSchema","promptVariables","timeoutSeconds");
        case "MODEL" -> Set.of("provider","protocol","baseUrl","model","credentialRef","maxTokens","contextWindow","temperature","dimension","timeoutSeconds","rerankProtocol","asrProtocol","ttsProtocol","priceVersion","providerOptions","supportedReasoningEfforts","headers","credentialPrefix","rerankPath","asrPath","ttsPath","visionPath","chatPath","voice","language","systemPrompt","maxSteps","replyStyle","reasoningEffort","inputSchema","outputSchema","promptVariables","capabilities");
        case "TOOL" ->
                Set.of("kind", "url", "method", "credentialRef", "timeoutSeconds", "readOnly", "scriptId", "httpRequestId", "handlerId", "headers", "inputSchema", "outputSchema", "outputMapping", "argumentsSchema", "identityMapping", "parameterMapping", "body", "credentialPrefix", "policyType");
        case "HTTP_REQUEST" -> Set.of("method", "url", "timeoutSeconds", "bodyEncoding", "headers", "body", "inputSchema", "parameterMapping", "outputMapping", "outputSchema", "responseType", "successStatusCodes", "successCondition", "authMode", "readOnly");
        case "SCRIPT" -> Set.of("scriptVersionId","argumentsSchema","timeoutSeconds","scriptId","kind","readOnly");
        case "SKILL" -> Set.of("skillVersionId","skillId","description");
        case "MCP" -> Set.of("transport","url","credentialRef","readOnly","timeoutSeconds","scriptVersionId","headers","identityMapping","credentialPrefix","arguments","environmentRefs","protocolVersions","tools","allowedTools");
        case "WORKFLOW" -> Set.of("inputSchema","contextVariables","maxParallel","viewport","nodes","edges");
        case "KNOWLEDGE" ->
                Set.of("policyResourceId", "policyType", "projectId", "vectorMode", "vectorType", "vectorUrl", "vectorCredentialRef", "embeddingModelId", "rerankModelId", "visionModelId", "ocrModelId", "chunkSize", "chunkOverlap", "chunkStrategy", "parentChunkSize", "qdrantUrl", "qdrantCredentialRef", "retrievalMode", "parserOptions", "keywordFallback", "ocrMaxPages");
        case "GRAPH" -> Set.of("modelId","extractionModelId","knowledgeId");
        default -> Set.of();
    };}
}
