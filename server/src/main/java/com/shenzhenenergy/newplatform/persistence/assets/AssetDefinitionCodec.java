package com.shenzhenenergy.newplatform.persistence.assets;

import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import com.shenzhenenergy.newplatform.core.Values;
import java.util.*;

/** 明确配置键与类型列之间的双向装配；JSON仅用于Schema和指定协议/画布字段。 */
final class AssetDefinitionCodec {
    private final PersistenceSupport support;
    AssetDefinitionCodec(PersistenceSupport support){this.support=support;}
    AssetRows.AgentDefinition agentDefinition(String revisionId,Map<String,Object> config){
        var row=new AssetRows.AgentDefinition();row.revisionId=revisionId;
        if(config.get("agentRole")!=null)row.agentRole=String.valueOf(config.get("agentRole"));
        if(config.get("avatarFileId")!=null)row.avatarFileId=emptyReference(config.get("avatarFileId"));
        if(config.get("modelId")!=null)row.modelResourceId=emptyReference(config.get("modelId"));
        if(config.get("systemPrompt")!=null)row.systemPrompt=String.valueOf(config.get("systemPrompt"));
        if(config.get("maxSteps")!=null)row.maxSteps=((Number)config.get("maxSteps")).intValue();
        if(config.get("replyStyle")!=null)row.replyStyle=String.valueOf(config.get("replyStyle"));
        if(config.get("reasoningEffort")!=null)row.reasoningEffort=String.valueOf(config.get("reasoningEffort"));
        if(config.get("inputSchema")!=null)row.inputSchema=support.json(config.get("inputSchema"));
        if(config.get("outputSchema")!=null)row.outputSchema=support.json(config.get("outputSchema"));
        if(config.get("promptVariables")!=null)row.promptVariables=support.json(config.get("promptVariables"));
        if(config.get("timeoutSeconds")!=null)row.timeoutSeconds=((Number)config.get("timeoutSeconds")).intValue();
        row.configuredFields=support.json(new ArrayList<>(config.keySet()));row.blankReferences=support.json(config.entrySet().stream().filter(e->"".equals(e.getValue())).map(Map.Entry::getKey).toList());
        return row;
    }
    Map<String,Object> config(AssetRows.AgentDefinition row){
        var config=new LinkedHashMap<String,Object>();if(row==null)return config;for(Object field:support.list(row.configuredFields))config.put(String.valueOf(field),null);for(Object field:support.list(row.blankReferences))config.put(String.valueOf(field),"");
        if(row.agentRole!=null)config.put("agentRole",row.agentRole);
        if(row.avatarFileId!=null)config.put("avatarFileId",row.avatarFileId);
        if(row.modelResourceId!=null)config.put("modelId",row.modelResourceId);
        if(row.systemPrompt!=null)config.put("systemPrompt",row.systemPrompt);
        if(row.maxSteps!=null)config.put("maxSteps",row.maxSteps);
        if(row.replyStyle!=null)config.put("replyStyle",row.replyStyle);
        if(row.reasoningEffort!=null)config.put("reasoningEffort",row.reasoningEffort);
        if(row.inputSchema!=null)config.put("inputSchema",support.value(row.inputSchema));
        if(row.outputSchema!=null)config.put("outputSchema",support.value(row.outputSchema));
        if(row.promptVariables!=null)config.put("promptVariables",support.value(row.promptVariables));
        if(row.timeoutSeconds!=null)config.put("timeoutSeconds",row.timeoutSeconds);
        return config;
    }
    AssetRows.ModelDefinition modelDefinition(String revisionId,Map<String,Object> config){
        var row=new AssetRows.ModelDefinition();row.revisionId=revisionId;
        if(config.get("provider")!=null)row.provider=String.valueOf(config.get("provider"));
        if(config.get("protocol")!=null)row.protocol=String.valueOf(config.get("protocol"));
        if(config.get("baseUrl")!=null)row.baseUrl=String.valueOf(config.get("baseUrl"));
        if(config.get("model")!=null)row.providerModel=String.valueOf(config.get("model"));
        if(config.get("credentialRef")!=null)row.credentialRef=String.valueOf(config.get("credentialRef"));
        if(config.get("maxTokens")!=null)row.maxTokens=((Number)config.get("maxTokens")).longValue();
        if(config.get("contextWindow")!=null)row.contextWindow=((Number)config.get("contextWindow")).longValue();
        if(config.get("temperature")!=null)row.temperature=((Number)config.get("temperature")).doubleValue();
        if(config.get("dimension")!=null)row.dimension=((Number)config.get("dimension")).intValue();
        if(config.get("timeoutSeconds")!=null)row.timeoutSeconds=((Number)config.get("timeoutSeconds")).intValue();
        if(config.get("rerankProtocol")!=null)row.rerankProtocol=String.valueOf(config.get("rerankProtocol"));
        if(config.get("asrProtocol")!=null)row.asrProtocol=String.valueOf(config.get("asrProtocol"));
        if(config.get("ttsProtocol")!=null)row.ttsProtocol=String.valueOf(config.get("ttsProtocol"));
        if(config.get("priceVersion")!=null)row.priceVersion=String.valueOf(config.get("priceVersion"));
        if(config.get("providerOptions")!=null)row.providerOptions=support.json(config.get("providerOptions"));
        if(config.get("supportedReasoningEfforts")!=null)row.supportedReasoningEfforts=support.json(config.get("supportedReasoningEfforts"));
        if(config.get("headers")!=null)row.headers=support.json(config.get("headers"));
        if(config.get("credentialPrefix")!=null)row.credentialPrefix=String.valueOf(config.get("credentialPrefix"));
        if(config.get("rerankPath")!=null)row.rerankPath=String.valueOf(config.get("rerankPath"));
        if(config.get("asrPath")!=null)row.asrPath=String.valueOf(config.get("asrPath"));
        if(config.get("ttsPath")!=null)row.ttsPath=String.valueOf(config.get("ttsPath"));
        if(config.get("visionPath")!=null)row.visionPath=String.valueOf(config.get("visionPath"));
        if(config.get("chatPath")!=null)row.chatPath=String.valueOf(config.get("chatPath"));
        if(config.get("voice")!=null)row.voice=String.valueOf(config.get("voice"));
        if(config.get("language")!=null)row.language=String.valueOf(config.get("language"));
        if(config.get("systemPrompt")!=null)row.systemPrompt=String.valueOf(config.get("systemPrompt"));
        if(config.get("maxSteps")!=null)row.maxSteps=((Number)config.get("maxSteps")).intValue();
        if(config.get("replyStyle")!=null)row.replyStyle=String.valueOf(config.get("replyStyle"));
        if(config.get("reasoningEffort")!=null)row.reasoningEffort=String.valueOf(config.get("reasoningEffort"));
        if(config.get("inputSchema")!=null)row.inputSchema=support.json(config.get("inputSchema"));
        if(config.get("outputSchema")!=null)row.outputSchema=support.json(config.get("outputSchema"));
        if(config.get("promptVariables")!=null)row.promptVariables=support.json(config.get("promptVariables"));
        row.configuredFields=support.json(new ArrayList<>(config.keySet()));row.blankReferences=support.json(config.entrySet().stream().filter(e->"".equals(e.getValue())).map(Map.Entry::getKey).toList());
        return row;
    }
    Map<String,Object> config(AssetRows.ModelDefinition row){
        var config=new LinkedHashMap<String,Object>();if(row==null)return config;for(Object field:support.list(row.configuredFields))config.put(String.valueOf(field),null);for(Object field:support.list(row.blankReferences))config.put(String.valueOf(field),"");
        if(row.provider!=null)config.put("provider",row.provider);
        if(row.protocol!=null)config.put("protocol",row.protocol);
        if(row.baseUrl!=null)config.put("baseUrl",row.baseUrl);
        if(row.providerModel!=null)config.put("model",row.providerModel);
        if(row.credentialRef!=null)config.put("credentialRef",row.credentialRef);
        if(row.maxTokens!=null)config.put("maxTokens",row.maxTokens);
        if(row.contextWindow!=null)config.put("contextWindow",row.contextWindow);
        if(row.temperature!=null)config.put("temperature",row.temperature);
        if(row.dimension!=null)config.put("dimension",row.dimension);
        if(row.timeoutSeconds!=null)config.put("timeoutSeconds",row.timeoutSeconds);
        if(row.rerankProtocol!=null)config.put("rerankProtocol",row.rerankProtocol);
        if(row.asrProtocol!=null)config.put("asrProtocol",row.asrProtocol);
        if(row.ttsProtocol!=null)config.put("ttsProtocol",row.ttsProtocol);
        if(row.priceVersion!=null)config.put("priceVersion",row.priceVersion);
        if(row.providerOptions!=null)config.put("providerOptions",support.value(row.providerOptions));
        if(row.supportedReasoningEfforts!=null)config.put("supportedReasoningEfforts",support.value(row.supportedReasoningEfforts));
        if(row.headers!=null)config.put("headers",support.value(row.headers));
        if(row.credentialPrefix!=null)config.put("credentialPrefix",row.credentialPrefix);
        if(row.rerankPath!=null)config.put("rerankPath",row.rerankPath);
        if(row.asrPath!=null)config.put("asrPath",row.asrPath);
        if(row.ttsPath!=null)config.put("ttsPath",row.ttsPath);
        if(row.visionPath!=null)config.put("visionPath",row.visionPath);
        if(row.chatPath!=null)config.put("chatPath",row.chatPath);
        if(row.voice!=null)config.put("voice",row.voice);
        if(row.language!=null)config.put("language",row.language);
        if(row.systemPrompt!=null)config.put("systemPrompt",row.systemPrompt);
        if(row.maxSteps!=null)config.put("maxSteps",row.maxSteps);
        if(row.replyStyle!=null)config.put("replyStyle",row.replyStyle);
        if(row.reasoningEffort!=null)config.put("reasoningEffort",row.reasoningEffort);
        if(row.inputSchema!=null)config.put("inputSchema",support.value(row.inputSchema));
        if(row.outputSchema!=null)config.put("outputSchema",support.value(row.outputSchema));
        if(row.promptVariables!=null)config.put("promptVariables",support.value(row.promptVariables));
        return config;
    }
    AssetRows.ToolDefinition toolDefinition(String revisionId,Map<String,Object> config){
        var row=new AssetRows.ToolDefinition();row.revisionId=revisionId;
        if(config.get("kind")!=null)row.toolKind=String.valueOf(config.get("kind"));
        if(config.get("url")!=null)row.url=String.valueOf(config.get("url"));
        if(config.get("method")!=null)row.httpMethod=String.valueOf(config.get("method"));
        if(config.get("credentialRef")!=null)row.credentialRef=String.valueOf(config.get("credentialRef"));
        if(config.get("timeoutSeconds")!=null)row.timeoutSeconds=((Number)config.get("timeoutSeconds")).intValue();
        if(config.get("readOnly")!=null)row.readOnly=Values.bool(config,"readOnly",false);
        if(config.get("scriptId")!=null)row.scriptResourceId=emptyReference(config.get("scriptId"));
        if(config.get("httpRequestId")!=null)row.httpRequestResourceId=emptyReference(config.get("httpRequestId"));
        if(config.get("handlerId")!=null)row.javaToolName=String.valueOf(config.get("handlerId"));
        if(config.get("headers")!=null)row.headers=support.json(config.get("headers"));
        if(config.get("inputSchema")!=null)row.inputSchema=support.json(config.get("inputSchema"));
        if(config.get("outputSchema")!=null)row.outputSchema=support.json(config.get("outputSchema"));
        if(config.get("outputMapping")!=null)row.outputMapping=support.json(config.get("outputMapping"));
        if(config.get("argumentsSchema")!=null)row.argumentsSchema=support.json(config.get("argumentsSchema"));
        if(config.get("identityMapping")!=null)row.identityMapping=support.json(config.get("identityMapping"));
        if(config.get("parameterMapping")!=null)row.parameterMapping=support.json(config.get("parameterMapping"));
        if(config.get("body")!=null)row.body=support.json(config.get("body"));
        if(config.get("credentialPrefix")!=null)row.credentialPrefix=String.valueOf(config.get("credentialPrefix"));
        if (config.get("policyType") != null) row.policyType = String.valueOf(config.get("policyType"));
        row.configuredFields=support.json(new ArrayList<>(config.keySet()));row.blankReferences=support.json(config.entrySet().stream().filter(e->"".equals(e.getValue())).map(Map.Entry::getKey).toList());
        return row;
    }
    Map<String,Object> config(AssetRows.ToolDefinition row){
        var config=new LinkedHashMap<String,Object>();if(row==null)return config;for(Object field:support.list(row.configuredFields))config.put(String.valueOf(field),null);for(Object field:support.list(row.blankReferences))config.put(String.valueOf(field),"");
        if(row.toolKind!=null)config.put("kind",row.toolKind);
        if(row.url!=null)config.put("url",row.url);
        if(row.httpMethod!=null)config.put("method",row.httpMethod);
        if(row.credentialRef!=null)config.put("credentialRef",row.credentialRef);
        if(row.timeoutSeconds!=null)config.put("timeoutSeconds",row.timeoutSeconds);
        if(row.readOnly!=null)config.put("readOnly",row.readOnly);
        if(row.scriptResourceId!=null)config.put("scriptId",row.scriptResourceId);
        if(row.httpRequestResourceId!=null)config.put("httpRequestId",row.httpRequestResourceId);
        if(row.javaToolName!=null)config.put("handlerId",row.javaToolName);
        if(row.headers!=null)config.put("headers",support.value(row.headers));
        if(row.inputSchema!=null)config.put("inputSchema",support.value(row.inputSchema));
        if(row.outputSchema!=null)config.put("outputSchema",support.value(row.outputSchema));
        if(row.outputMapping!=null)config.put("outputMapping",support.value(row.outputMapping));
        if(row.argumentsSchema!=null)config.put("argumentsSchema",support.value(row.argumentsSchema));
        if(row.identityMapping!=null)config.put("identityMapping",support.value(row.identityMapping));
        if(row.parameterMapping!=null)config.put("parameterMapping",support.value(row.parameterMapping));
        if(row.body!=null)config.put("body",support.value(row.body));
        if(row.credentialPrefix!=null)config.put("credentialPrefix",row.credentialPrefix);
        if (row.policyType != null) config.put("policyType", row.policyType);
        return config;
    }
    AssetRows.HttpRequestDefinition httpRequestDefinition(String revisionId,Map<String,Object> config){
        var row=new AssetRows.HttpRequestDefinition();row.revisionId=revisionId;
        if(config.get("method")!=null)row.httpMethod=String.valueOf(config.get("method"));
        if(config.get("url")!=null)row.url=String.valueOf(config.get("url"));
        if(config.get("timeoutSeconds")!=null)row.timeoutSeconds=((Number)config.get("timeoutSeconds")).intValue();
        if(config.get("bodyEncoding")!=null)row.bodyEncoding=String.valueOf(config.get("bodyEncoding"));
        if(config.get("headers")!=null)row.headers=support.json(config.get("headers"));
        if(config.get("body")!=null)row.body=support.json(config.get("body"));
        if(config.get("inputSchema")!=null)row.inputSchema=support.json(config.get("inputSchema"));
        if(config.get("parameterMapping")!=null)row.parameterMapping=support.json(config.get("parameterMapping"));
        if(config.get("outputMapping")!=null)row.outputMapping=support.json(config.get("outputMapping"));
        if(config.get("outputSchema")!=null)row.outputSchema=support.json(config.get("outputSchema"));
        if(config.get("responseType")!=null)row.responseType=String.valueOf(config.get("responseType"));
        if(config.get("successStatusCodes")!=null)row.successStatusCodes=support.json(config.get("successStatusCodes"));
        if(config.get("successCondition")!=null)row.successCondition=support.json(config.get("successCondition"));
        if(config.get("authMode")!=null)row.authMode=String.valueOf(config.get("authMode"));
        if(config.get("readOnly")!=null)row.readOnly=Values.bool(config,"readOnly",false);
        row.configuredFields=support.json(new ArrayList<>(config.keySet()));row.blankReferences=support.json(config.entrySet().stream().filter(e->"".equals(e.getValue())).map(Map.Entry::getKey).toList());
        return row;
    }
    Map<String,Object> config(AssetRows.HttpRequestDefinition row){
        var config=new LinkedHashMap<String,Object>();if(row==null)return config;for(Object field:support.list(row.configuredFields))config.put(String.valueOf(field),null);for(Object field:support.list(row.blankReferences))config.put(String.valueOf(field),"");
        if(row.httpMethod!=null)config.put("method",row.httpMethod);
        if(row.url!=null)config.put("url",row.url);
        if(row.timeoutSeconds!=null)config.put("timeoutSeconds",row.timeoutSeconds);
        if(row.bodyEncoding!=null)config.put("bodyEncoding",row.bodyEncoding);
        if(row.headers!=null)config.put("headers",support.value(row.headers));
        if(row.body!=null)config.put("body",support.value(row.body));
        if(row.inputSchema!=null)config.put("inputSchema",support.value(row.inputSchema));
        if(row.parameterMapping!=null)config.put("parameterMapping",support.value(row.parameterMapping));
        if(row.outputMapping!=null)config.put("outputMapping",support.value(row.outputMapping));
        if(row.outputSchema!=null)config.put("outputSchema",support.value(row.outputSchema));
        if(row.responseType!=null)config.put("responseType",row.responseType);
        if(row.successStatusCodes!=null)config.put("successStatusCodes",support.value(row.successStatusCodes));
        if(row.successCondition!=null)config.put("successCondition",support.value(row.successCondition));
        if(row.authMode!=null)config.put("authMode",row.authMode);
        if(row.readOnly!=null)config.put("readOnly",row.readOnly);
        return config;
    }
    AssetRows.ScriptDefinition scriptDefinition(String revisionId,Map<String,Object> config){
        var row=new AssetRows.ScriptDefinition();row.revisionId=revisionId;
        if(config.get("scriptVersionId")!=null)row.packageId=emptyReference(config.get("scriptVersionId"));
        if(config.get("argumentsSchema")!=null)row.argumentsSchema=support.json(config.get("argumentsSchema"));
        if(config.get("timeoutSeconds")!=null)row.timeoutSeconds=((Number)config.get("timeoutSeconds")).intValue();
        if(config.get("scriptId")!=null)row.scriptId=String.valueOf(config.get("scriptId"));
        if(config.get("kind")!=null)row.kind=String.valueOf(config.get("kind"));
        if(config.get("readOnly")!=null)row.readOnly=Values.bool(config,"readOnly",false);
        row.configuredFields=support.json(new ArrayList<>(config.keySet()));row.blankReferences=support.json(config.entrySet().stream().filter(e->"".equals(e.getValue())).map(Map.Entry::getKey).toList());
        return row;
    }
    Map<String,Object> config(AssetRows.ScriptDefinition row){
        var config=new LinkedHashMap<String,Object>();if(row==null)return config;for(Object field:support.list(row.configuredFields))config.put(String.valueOf(field),null);for(Object field:support.list(row.blankReferences))config.put(String.valueOf(field),"");
        if(row.packageId!=null)config.put("scriptVersionId",row.packageId);
        if(row.argumentsSchema!=null)config.put("argumentsSchema",support.value(row.argumentsSchema));
        if(row.timeoutSeconds!=null)config.put("timeoutSeconds",row.timeoutSeconds);
        if(row.scriptId!=null)config.put("scriptId",row.scriptId);
        if(row.kind!=null)config.put("kind",row.kind);
        if(row.readOnly!=null)config.put("readOnly",row.readOnly);
        return config;
    }
    AssetRows.SkillDefinition skillDefinition(String revisionId,Map<String,Object> config){
        var row=new AssetRows.SkillDefinition();row.revisionId=revisionId;
        if(config.get("skillVersionId")!=null)row.packageId=emptyReference(config.get("skillVersionId"));
        if(config.get("skillId")!=null)row.nativeSkillId=String.valueOf(config.get("skillId"));
        if(config.get("description")!=null)row.description=String.valueOf(config.get("description"));
        row.configuredFields=support.json(new ArrayList<>(config.keySet()));row.blankReferences=support.json(config.entrySet().stream().filter(e->"".equals(e.getValue())).map(Map.Entry::getKey).toList());
        return row;
    }
    Map<String,Object> config(AssetRows.SkillDefinition row){
        var config=new LinkedHashMap<String,Object>();if(row==null)return config;for(Object field:support.list(row.configuredFields))config.put(String.valueOf(field),null);for(Object field:support.list(row.blankReferences))config.put(String.valueOf(field),"");
        if(row.packageId!=null)config.put("skillVersionId",row.packageId);
        if(row.nativeSkillId!=null)config.put("skillId",row.nativeSkillId);
        if(row.description!=null)config.put("description",row.description);
        return config;
    }
    AssetRows.McpDefinition mcpDefinition(String revisionId,Map<String,Object> config){
        var row=new AssetRows.McpDefinition();row.revisionId=revisionId;
        if(config.get("transport")!=null)row.transport=String.valueOf(config.get("transport"));
        if(config.get("url")!=null)row.endpointUrl=String.valueOf(config.get("url"));
        if(config.get("credentialRef")!=null)row.credentialRef=String.valueOf(config.get("credentialRef"));
        if(config.get("readOnly")!=null)row.readOnly=Values.bool(config,"readOnly",false);
        if(config.get("timeoutSeconds")!=null)row.timeoutSeconds=((Number)config.get("timeoutSeconds")).intValue();
        if(config.get("scriptVersionId")!=null)row.scriptPackageId=emptyReference(config.get("scriptVersionId"));
        if(config.get("headers")!=null)row.headers=support.json(config.get("headers"));
        if(config.get("identityMapping")!=null)row.identityMapping=support.json(config.get("identityMapping"));
        if(config.get("credentialPrefix")!=null)row.credentialPrefix=String.valueOf(config.get("credentialPrefix"));
        if(config.get("arguments")!=null)row.arguments=support.json(config.get("arguments"));
        if(config.get("environmentRefs")!=null)row.environmentRefs=support.json(config.get("environmentRefs"));
        if(config.get("protocolVersions")!=null)row.protocolVersions=support.json(config.get("protocolVersions"));
        row.configuredFields=support.json(new ArrayList<>(config.keySet()));row.blankReferences=support.json(config.entrySet().stream().filter(e->"".equals(e.getValue())).map(Map.Entry::getKey).toList());
        return row;
    }
    Map<String,Object> config(AssetRows.McpDefinition row){
        var config=new LinkedHashMap<String,Object>();if(row==null)return config;for(Object field:support.list(row.configuredFields))config.put(String.valueOf(field),null);for(Object field:support.list(row.blankReferences))config.put(String.valueOf(field),"");
        if(row.transport!=null)config.put("transport",row.transport);
        if(row.endpointUrl!=null)config.put("url",row.endpointUrl);
        if(row.credentialRef!=null)config.put("credentialRef",row.credentialRef);
        if(row.readOnly!=null)config.put("readOnly",row.readOnly);
        if(row.timeoutSeconds!=null)config.put("timeoutSeconds",row.timeoutSeconds);
        if(row.scriptPackageId!=null)config.put("scriptVersionId",row.scriptPackageId);
        if(row.headers!=null)config.put("headers",support.value(row.headers));
        if(row.identityMapping!=null)config.put("identityMapping",support.value(row.identityMapping));
        if(row.credentialPrefix!=null)config.put("credentialPrefix",row.credentialPrefix);
        if(row.arguments!=null)config.put("arguments",support.value(row.arguments));
        if(row.environmentRefs!=null)config.put("environmentRefs",support.value(row.environmentRefs));
        if(row.protocolVersions!=null)config.put("protocolVersions",support.value(row.protocolVersions));
        return config;
    }
    AssetRows.WorkflowDefinition workflowDefinition(String revisionId,Map<String,Object> config){
        var row=new AssetRows.WorkflowDefinition();row.revisionId=revisionId;
        if(config.get("inputSchema")!=null)row.inputSchema=support.json(config.get("inputSchema"));
        if(config.get("contextVariables")!=null)row.contextVariables=support.json(config.get("contextVariables"));
        if(config.get("maxParallel")!=null)row.maxParallel=((Number)config.get("maxParallel")).intValue();
        if(config.get("viewport")!=null)row.viewport=support.json(config.get("viewport"));
        row.configuredFields=support.json(new ArrayList<>(config.keySet()));row.blankReferences=support.json(config.entrySet().stream().filter(e->"".equals(e.getValue())).map(Map.Entry::getKey).toList());
        return row;
    }
    Map<String,Object> config(AssetRows.WorkflowDefinition row){
        var config=new LinkedHashMap<String,Object>();if(row==null)return config;for(Object field:support.list(row.configuredFields))config.put(String.valueOf(field),null);for(Object field:support.list(row.blankReferences))config.put(String.valueOf(field),"");
        if(row.inputSchema!=null)config.put("inputSchema",support.value(row.inputSchema));
        if(row.contextVariables!=null)config.put("contextVariables",support.value(row.contextVariables));
        if(row.maxParallel!=null)config.put("maxParallel",row.maxParallel);
        if(row.viewport!=null)config.put("viewport",support.value(row.viewport));
        return config;
    }
    AssetRows.KnowledgeBaseDefinition knowledgeBaseDefinition(String revisionId,Map<String,Object> config){
        var row=new AssetRows.KnowledgeBaseDefinition();row.revisionId=revisionId;
        if (config.get("policyResourceId") != null)
            row.policyResourceId = emptyReference(config.get("policyResourceId"));
        if (config.get("policyType") != null) row.policyType = String.valueOf(config.get("policyType"));
        if (config.get("projectId") != null) row.projectId = emptyReference(config.get("projectId"));
        if (config.get("vectorMode") != null) row.vectorMode = String.valueOf(config.get("vectorMode"));
        if (config.get("vectorType") != null) row.vectorType = String.valueOf(config.get("vectorType"));
        if (config.get("vectorUrl") != null) row.customVectorEndpoint = String.valueOf(config.get("vectorUrl"));
        if (config.get("vectorCredentialRef") != null)
            row.customVectorCredentialRef = String.valueOf(config.get("vectorCredentialRef"));
        if(config.get("embeddingModelId")!=null)row.embeddingModelId=emptyReference(config.get("embeddingModelId"));
        if(config.get("rerankModelId")!=null)row.rerankModelId=emptyReference(config.get("rerankModelId"));
        if(config.get("visionModelId")!=null)row.visionModelId=emptyReference(config.get("visionModelId"));
        if(config.get("ocrModelId")!=null)row.ocrModelId=emptyReference(config.get("ocrModelId"));
        if(config.get("chunkSize")!=null)row.chunkSize=((Number)config.get("chunkSize")).intValue();
        if(config.get("chunkOverlap")!=null)row.chunkOverlap=((Number)config.get("chunkOverlap")).intValue();
        if (config.get("chunkStrategy") != null) row.chunkStrategy = String.valueOf(config.get("chunkStrategy"));
        if (config.get("parentChunkSize") != null)
            row.parentChunkSize = ((Number) config.get("parentChunkSize")).intValue();
        if(config.get("qdrantUrl")!=null)row.vectorEndpoint=String.valueOf(config.get("qdrantUrl"));
        if(config.get("qdrantCredentialRef")!=null)row.vectorCredentialRef=String.valueOf(config.get("qdrantCredentialRef"));
        if(config.get("retrievalMode")!=null)row.retrievalMode=String.valueOf(config.get("retrievalMode"));
        if(config.get("parserOptions")!=null)row.parserOptions=support.json(config.get("parserOptions"));
        if(config.get("keywordFallback")!=null)row.keywordFallback=Values.bool(config,"keywordFallback",false);
        if(config.get("ocrMaxPages")!=null)row.ocrMaxPages=((Number)config.get("ocrMaxPages")).intValue();
        row.configuredFields=support.json(new ArrayList<>(config.keySet()));row.blankReferences=support.json(config.entrySet().stream().filter(e->"".equals(e.getValue())).map(Map.Entry::getKey).toList());
        return row;
    }
    Map<String,Object> config(AssetRows.KnowledgeBaseDefinition row){
        var config=new LinkedHashMap<String,Object>();if(row==null)return config;for(Object field:support.list(row.configuredFields))config.put(String.valueOf(field),null);for(Object field:support.list(row.blankReferences))config.put(String.valueOf(field),"");
        if (row.policyResourceId != null) config.put("policyResourceId", row.policyResourceId);
        if (row.policyType != null) config.put("policyType", row.policyType);
        if (row.projectId != null) config.put("projectId", row.projectId);
        if (row.vectorMode != null) config.put("vectorMode", row.vectorMode);
        if (row.vectorType != null) config.put("vectorType", row.vectorType);
        if (row.customVectorEndpoint != null) config.put("vectorUrl", row.customVectorEndpoint);
        if (row.customVectorCredentialRef != null) config.put("vectorCredentialRef", row.customVectorCredentialRef);
        if(row.embeddingModelId!=null)config.put("embeddingModelId",row.embeddingModelId);
        if(row.rerankModelId!=null)config.put("rerankModelId",row.rerankModelId);
        if(row.visionModelId!=null)config.put("visionModelId",row.visionModelId);
        if(row.ocrModelId!=null)config.put("ocrModelId",row.ocrModelId);
        if(row.chunkSize!=null)config.put("chunkSize",row.chunkSize);
        if(row.chunkOverlap!=null)config.put("chunkOverlap",row.chunkOverlap);
        if (row.chunkStrategy != null) config.put("chunkStrategy", row.chunkStrategy);
        if (row.parentChunkSize != null) config.put("parentChunkSize", row.parentChunkSize);
        if(row.vectorEndpoint!=null)config.put("qdrantUrl",row.vectorEndpoint);
        if(row.vectorCredentialRef!=null)config.put("qdrantCredentialRef",row.vectorCredentialRef);
        if(row.retrievalMode!=null)config.put("retrievalMode",row.retrievalMode);
        if(row.parserOptions!=null)config.put("parserOptions",support.value(row.parserOptions));
        if(row.keywordFallback!=null)config.put("keywordFallback",row.keywordFallback);
        if(row.ocrMaxPages!=null)config.put("ocrMaxPages",row.ocrMaxPages);
        return config;
    }
    AssetRows.GraphDefinition graphDefinition(String revisionId,Map<String,Object> config){
        var row=new AssetRows.GraphDefinition();row.revisionId=revisionId;
        if(config.get("modelId")!=null)row.modelResourceId=emptyReference(config.get("modelId"));
        if(config.get("extractionModelId")!=null)row.extractionModelId=emptyReference(config.get("extractionModelId"));
        if(config.get("knowledgeId")!=null)row.knowledgeResourceId=emptyReference(config.get("knowledgeId"));
        row.configuredFields=support.json(new ArrayList<>(config.keySet()));row.blankReferences=support.json(config.entrySet().stream().filter(e->"".equals(e.getValue())).map(Map.Entry::getKey).toList());
        return row;
    }
    Map<String,Object> config(AssetRows.GraphDefinition row){
        var config=new LinkedHashMap<String,Object>();if(row==null)return config;for(Object field:support.list(row.configuredFields))config.put(String.valueOf(field),null);for(Object field:support.list(row.blankReferences))config.put(String.valueOf(field),"");
        if(row.modelResourceId!=null)config.put("modelId",row.modelResourceId);
        if(row.extractionModelId!=null)config.put("extractionModelId",row.extractionModelId);
        if(row.knowledgeResourceId!=null)config.put("knowledgeId",row.knowledgeResourceId);
        return config;
    }
    private static String emptyReference(Object value){String text=String.valueOf(value);return text.isBlank()?null:text;}
}
