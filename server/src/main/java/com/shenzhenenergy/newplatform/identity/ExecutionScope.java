package com.shenzhenenergy.newplatform.identity;
import java.util.Map;
/** 仅由服务端建立的入口和依赖快照；调用接口不得反序列化该对象作为授权依据。 */
public record ExecutionScope(Actor actor, String runId, String entryResourceId,
                             Map<String, Map<String, Object>> resources,
                             KnowledgeAuthorization knowledgeAuthorization,
                             String projectKnowledgeResourceId,
                             boolean thinkingEnabled) {
    /**
     * 未指定深度思考选项的调用默认开启。
     */
    public ExecutionScope(Actor actor, String runId, String entryResourceId, Map<String, Map<String, Object>> resources,
                          KnowledgeAuthorization knowledgeAuthorization, String projectKnowledgeResourceId) {
        this(actor, runId, entryResourceId, resources, knowledgeAuthorization, projectKnowledgeResourceId, true);
    }
    /**
     * 当前项目仅收窄知识工具范围，不改写发布依赖或授权集合。
     */
    public ExecutionScope(Actor actor, String runId, String entryResourceId, Map<String, Map<String, Object>> resources,
                          KnowledgeAuthorization knowledgeAuthorization) {
        this(actor, runId, entryResourceId, resources, knowledgeAuthorization, "");
    }
    /**
     * 保留既有非Run调用方的构造签名；缺省不授予项目知识范围。
     */
    public ExecutionScope(Actor actor, String runId, String entryResourceId, Map<String, Map<String, Object>> resources) {
        this(actor, runId, entryResourceId, resources, KnowledgeAuthorization.none(), "");
    }
}
