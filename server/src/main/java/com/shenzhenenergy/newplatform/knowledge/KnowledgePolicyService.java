package com.shenzhenenergy.newplatform.knowledge;

import com.shenzhenenergy.newplatform.assets.ResourceService;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.identity.KnowledgeAuthorization;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 知识库策略资源目录和项目策略入口；策略协议只由平台代码决定。
 */
@Service
public class KnowledgePolicyService {
    private final ResourceService resources;
    private final InvestmentProjectAuthorizationClient projects;

    public KnowledgePolicyService(@Lazy ResourceService resources, InvestmentProjectAuthorizationClient projects) {
        this.resources = resources;
        this.projects = projects;
    }

    /**
     * 仅返回当前主体有USE且已发布的策略资源。
     */
    public List<Map<String, Object>> options(Actor actor) {
        return resources.knowledgePolicyOptions(actor);
    }

    /**
     * 选择项目策略时先校验策略资源，再以当前维护者查询项目候选。
     */
    public ProjectCandidates projects(Actor actor, String policyResourceId) {
        resources.requireKnowledgePolicy(actor, policyResourceId, KnowledgePolicy.INVESTMENT_PROJECT_V1);
        ProjectAuthorization authorization = projects.list(actor);
        return new ProjectCandidates(authorization, projects.getProjectCodeAll(authorization.allowedProjectIds()));
    }

    /**
     * 为一次 Run 建立唯一项目授权快照；没有项目策略的普通智能体不调用投资平台。
     */
    public KnowledgeAuthorization forRun(Actor actor, Map<String, Map<String, Object>> resourceSnapshots) {
        return authorization(resourceSnapshots, () -> projects.list(actor));
    }

    KnowledgeAuthorization forScheduledInvestmentIndex(Map<String, Map<String, Object>> resourceSnapshots) {
        return authorization(resourceSnapshots, projects::listForScheduledInvestment);
    }

    private KnowledgeAuthorization authorization(Map<String, Map<String, Object>> resourceSnapshots,
                                                 Supplier<ProjectAuthorization> authorizeProjects) {
        boolean investmentProject = resourceSnapshots.values().stream()
                .filter(resource -> "KNOWLEDGE".equals(Values.text(resource, "type")))
                .map(resource -> Values.object(resource, "config"))
                .anyMatch(config -> KnowledgePolicy.resolve(config) == KnowledgePolicy.INVESTMENT_PROJECT_V1);
        if (!investmentProject) return KnowledgeAuthorization.none();
        ProjectAuthorization authorization = authorizeProjects.get();
        return new KnowledgeAuthorization(true, authorization.allowedProjectIds(), authorization.evaluatedAt());
    }

    /**
     * 保存时再次校验项目归属；调用方不能把页面候选当成长期授权。
     */
    public void requireProject(Actor actor, Map<String, Object> config) {
        requireProject(actor, config, null);
    }

    /**
     * 附件同步复用本轮服务端读取的 GIMS 授权，策略资源仍按执行主体校验。
     */
    public void requireProject(Actor actor, Map<String, Object> config, ProjectAuthorization projectScope) {
        if (!KnowledgePolicy.configured(config)) return;
        KnowledgePolicy policy = KnowledgePolicy.resolve(config);
        resources.requireKnowledgePolicy(actor, Values.text(config, "policyResourceId"), policy);
        if (policy != KnowledgePolicy.INVESTMENT_PROJECT_V1) return;
        String projectId = Values.text(config, "projectId").trim();
        if (projectId.isEmpty()) throw new ApiException(400, "VALIDATION_FAILED", "项目策略必须绑定一个项目");
        var authorization = projectScope == null ? projects.list(actor) : projectScope;
        if (!authorization.allows(projectId))
            throw new ApiException(403, "PROJECT_PERMISSION_DENIED", "当前用户没有该投资项目权限");
    }

    /**
     * 当前用户可绑定的项目编号及其 GIMS 展示名称。
     */
    public record ProjectCandidates(ProjectAuthorization authorization, List<ProjectCode> projects) {
        public ProjectCandidates {
            projects = List.copyOf(projects == null ? List.of() : projects);
        }
    }
}
